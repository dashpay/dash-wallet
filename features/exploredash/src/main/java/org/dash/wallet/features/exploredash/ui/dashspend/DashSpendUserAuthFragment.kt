/*
 * Copyright 2023 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.dash.wallet.features.exploredash.ui.dashspend

import android.os.Build
import android.os.Bundle
import android.util.Patterns
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.enter_amount.NumericKeyboardView
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.KeyboardUtil
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.databinding.FragmentDashSpendUserAuthBinding
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelaySignInError
import org.dash.wallet.features.exploredash.repository.RetryWait
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import org.slf4j.LoggerFactory
import retrofit2.HttpException

@AndroidEntryPoint
class DashSpendUserAuthFragment : Fragment(R.layout.fragment_dash_spend_user_auth) {
    companion object {
        private val log = LoggerFactory.getLogger(DashSpendUserAuthFragment::class.java)
        private const val PENDING_SUCCESS = "pending_success"

        /**
         * Whether an editor action submits the form. The on-screen keyboard's action key calls the
         * listener once, with no event. A hardware Enter calls it with IME_ACTION_NEXT for
         * ACTION_DOWN, again for each auto-repeat while the key is held, and for ACTION_UP, and
         * the ACTION_UP is not delivered for every press, so submit on the first ACTION_DOWN only.
         */
        internal fun isSubmitEditorAction(actionId: Int, event: KeyEvent?): Boolean {
            if (actionId != EditorInfo.IME_ACTION_NEXT) {
                return false
            }
            return event == null || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
        }

        /**
         * Whether the navigation that follows an accepted email or code can run now. Navigation
         * drops a navigate() call once the FragmentManager has saved its state (the app went to
         * the background while the request was in flight), and this screen must not navigate
         * while another destination, such as a dialog, is on top of it. In both cases the
         * navigation waits until this screen is resumed and is the current destination again.
         */
        internal fun canNavigateOnSuccess(
            resumed: Boolean,
            stateSaved: Boolean,
            currentDestination: String?,
            thisScreen: String
        ): Boolean = resumed && !stateSaved && currentDestination == thisScreen
    }

    private val binding by viewBinding(FragmentDashSpendUserAuthBinding::bind)
    private val viewModel by exploreViewModels<DashSpendViewModel>()
    private val args by navArgs<DashSpendUserAuthFragmentArgs>()

    // Set from continueAction() until a request fails, so overlapping submissions (the Continue
    // button and the keyboard's action key) send one request. resendCode() holds it too while a new
    // code is being sent, so a code is never checked at the same time. A success leaves it set: this view
    // is being replaced, and a second sign-in would stack a second code screen. onViewCreated()
    // resets it, to busy only while a success is still waiting to navigate.
    private var requestInFlight = false

    // The email or code was accepted and the navigation to the next screen has not run yet: it was
    // dropped while the app was in the background or a dialog was on top. Kept in the saved state
    // and retried whenever this view resumes or the current destination changes.
    private var pendingSuccess = false

    enum class AuthType(
        @StringRes val screenTitle: Int,
        @StringRes val textInputHint: Int
    ) {
        CREATE_ACCOUNT(R.string.create_ctx_spend_account, R.string.email),
        SIGN_IN(R.string.log_in_to_ctxspend_account, R.string.email),
        OTP(R.string.enter_verification_code, R.string.password)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingSuccess = savedInstanceState?.getBoolean(PENDING_SUCCESS) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(PENDING_SUCCESS, pendingSuccess)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // A new view starts idle unless a success is waiting to navigate: a request cancelled with
        // the previous view never cleared the flag.
        requestInFlight = pendingSuccess
        binding.titleBar.setNavigationOnClickListener {
            hideKeyboard()
            findNavController().popBackStack()
        }
        binding.continueButton.isEnabled = false

        val authType = args.authType
        binding.title.setText(authType.screenTitle)
        binding.inputWrapper.setHint(authType.textInputHint)
        binding.descLabel.setText(
            when (authType) {
                AuthType.OTP -> R.string.verification_check_email
                else -> args.service.disclaimer
            }
        )

        binding.input.doOnTextChanged { text, _, _, _ ->
            binding.inputWrapper.isErrorEnabled = false
            binding.inputErrorTv.isVisible = false

            if (authType != AuthType.OTP) {
                binding.continueButton.isEnabled = isEmail(text)
            } else {
                binding.continueButton.isEnabled = !text.isNullOrEmpty()
            }
        }

        binding.input.setOnEditorActionListener { _, actionId, event ->
            when (actionId) {
                EditorInfo.IME_ACTION_NEXT -> {
                    if (isSubmitEditorAction(actionId, event)) {
                        continueAction()
                    }
                    true
                }
                else -> false
            }
        }

        binding.continueButton.setOnClickListener {
            hideKeyboard()
            continueAction()
        }

        when (authType) {
            AuthType.SIGN_IN,
            AuthType.CREATE_ACCOUNT -> {
                binding.bottomCard.isVisible = false
                // View-scoped so the delayed showKeyboard() can't read the binding after
                // onDestroyView().
                viewLifecycleOwner.lifecycleScope.launch {
                    delay(100)
                    showKeyboard()
                }
                binding.input.showSoftInputOnFocus = true

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    binding.input.setAutofillHints(View.AUTOFILL_HINT_EMAIL_ADDRESS)
                }
            }
            AuthType.OTP -> {
                binding.bottomCard.isVisible = true
                binding.input.showSoftInputOnFocus = false
                binding.input.requestFocus()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    binding.input.setAutofillHints("")
                }

                if (args.service == GiftCardProviderType.CardsRelay) {
                    binding.resendCodeButton.isVisible = true
                    binding.resendCodeButton.setOnClickListener { resendCode(args.service) }
                }
            }
            else -> {}
        }

        binding.keyboardView.onKeyboardActionListener = keyboardActionListener

        if (pendingSuccess) {
            showLoading()
        }
        // Runs a held success navigation once this screen can navigate again: on every resume (back
        // from the background) and on every destination change while resumed (a dialog closed).
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                findNavController().currentBackStackEntryFlow.collect { navigateOnSuccessIfPending() }
            }
        }
    }

    private val keyboardActionListener = object : NumericKeyboardView.OnKeyboardActionListener {
        var value = StringBuilder()

        fun refreshValue() {
            value.clear()
            value.append(binding.input.text.toString())
        }

        override fun onNumber(number: Int) {
            refreshValue()
            value.append(number)
            applyNewValue(value.toString())
        }

        override fun onBack(longClick: Boolean) {
            refreshValue()
            if (longClick) {
                value.clear()
            } else if (value.isNotEmpty()) {
                value.deleteCharAt(value.length - 1)
            }
            applyNewValue(value.toString())
        }

        override fun onFunction() {}
    }

    private fun applyNewValue(value: String) {
        binding.input.setText(value)
        binding.input.setSelection(value.length)
    }

    private fun continueAction() {
        if (requestInFlight) {
            return
        }
        requestInFlight = true
        showLoading()
        val input = binding.input.text.toString()
        when (args.authType) {
            AuthType.SIGN_IN -> authUser(args.service, input, true)
            AuthType.CREATE_ACCOUNT -> authUser(args.service, input, false)
            AuthType.OTP -> verifyEmail(args.service, input)
            else -> {}
        }
    }

    private fun showLoading() {
        binding.continueButton.text = ""
        binding.continueButtonLoading.isVisible = true
        binding.continueButton.isClickable = false
    }

    private fun hideLoading() {
        binding.continueButton.setText(R.string.button_continue)
        binding.continueButtonLoading.isGone = true
        binding.continueButton.isClickable = true
        requestInFlight = false
    }

    private fun authUser(provider: GiftCardProviderType, email: String, isSignIn: Boolean) {
        // View-scoped: the sign-in call can outlive the view if the user backs out while it is in
        // flight, and the error/loading handling below touches the binding.
        viewLifecycleOwner.lifecycleScope.launch {
            var errorMessage: String

            try {
                val success = if (isSignIn) {
                    viewModel.signIn(provider, email)
                } else {
                    viewModel.signUp(provider, email)
                }

                if (success) {
                    // Stay busy: this screen is being replaced (see requestInFlight).
                    pendingSuccess = true
                    navigateOnSuccessIfPending()
                    return@launch
                } else {
                    errorMessage = getString(R.string.login_error_title, provider.name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(
                    "DashSpend: error during signup/login to ${provider.name}: ${e::class.simpleName} - ${e.message}",
                    e
                )

                val signInError = signInErrorOf(provider, e)
                val message = when {
                    signInError != null -> signInErrorMessage(signInError, provider, isCodeStep = false)
                    // CardsRelay's own text is not for display; its other refusals get the generic message
                    provider == GiftCardProviderType.CardsRelay -> getString(R.string.login_error_title, provider.name)
                    e is HttpException -> e.response()?.errorBody()?.string()
                    else -> e.message ?: e::class.simpleName
                }
                errorMessage = message ?: getString(R.string.error)
            }

            hideLoading()
            viewModel.logEvent(AnalyticsConstants.DashSpend.UNSUCCESSFUL_LOGIN)
            binding.inputWrapper.isErrorEnabled = true
            binding.inputErrorTv.isVisible = true
            binding.inputErrorTv.text = errorMessage
        }
    }

    private fun verifyEmail(provider: GiftCardProviderType, code: String) {
        // View-scoped for the same reason as authUser().
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val success = viewModel.verifyEmail(provider, code)
                if (success) {
                    viewModel.logEvent(AnalyticsConstants.DashSpend.SUCCESSFUL_LOGIN)
                    hideKeyboard()
                    // Stay busy: this screen is being replaced (see requestInFlight).
                    pendingSuccess = true
                    navigateOnSuccessIfPending()
                    return@launch
                } else {
                    // A non-exception failure means the code was accepted but the backend returned
                    // no usable tokens - a server anomaly, not a wrong code.
                    viewModel.logEvent(AnalyticsConstants.DashSpend.UNSUCCESSFUL_LOGIN)
                    showVerifyError(getString(R.string.loading_error))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(
                    "DashSpend: verify code failed for ${provider.name}: ${e::class.simpleName} - ${e.message}",
                    e
                )
                viewModel.logEvent(AnalyticsConstants.DashSpend.UNSUCCESSFUL_LOGIN)
                val signInError = signInErrorOf(provider, e)
                if (signInError != null) {
                    showVerifyError(signInErrorMessage(signInError, provider, isCodeStep = true))
                } else {
                    // Only a genuine rejection of the entered code (HTTP 400) is the user's fault;
                    // transient/server/transport errors get a generic message instead of "wrong code".
                    val isInvalidCode = e is CTXSpendException && e.errorCode == 400
                    showVerifyError(getString(if (isInvalidCode) R.string.invaild_code else R.string.loading_error))
                }
            }
            hideLoading()
        }
    }

    /** Navigates to the screen after an accepted email or code, or holds it (see [pendingSuccess]). */
    private fun navigateOnSuccessIfPending() {
        if (!pendingSuccess) {
            return
        }
        val navController = findNavController()
        val currentDestination = (navController.currentDestination as? FragmentNavigator.Destination)?.className
        if (!canNavigateOnSuccess(isResumed, parentFragmentManager.isStateSaved, currentDestination, javaClass.name)) {
            log.info("DashSpend: holding the navigation after a successful {} until the screen resumes", args.authType)
            return
        }
        pendingSuccess = false
        val provider = args.service
        val directions = when (args.authType) {
            AuthType.OTP -> {
                // Navigate based on the provider from nav args, not viewModel.selectedProvider:
                // selectedProvider is non-persisted nav-graph ViewModel state that resets to null
                // when the ViewModel is recreated (e.g. process death while the user leaves the app
                // to read the emailed code). That previously crashed this success path and was
                // mis-reported as an invalid code. Restore it so downstream screens still have it.
                viewModel.selectedProvider = provider
                when (provider) {
                    GiftCardProviderType.CTX -> DashSpendUserAuthFragmentDirections.authToPurchaseGiftCardFragment()
                    GiftCardProviderType.PiggyCards, GiftCardProviderType.CardsRelay ->
                        DashSpendUserAuthFragmentDirections.authToPurchaseGiftCardFragmentV2()
                }
            }
            AuthType.SIGN_IN,
            AuthType.CREATE_ACCOUNT -> DashSpendUserAuthFragmentDirections.authToCtxSpendUserAuthFragment(
                AuthType.OTP,
                provider
            )
        }
        navController.navigate(directions)
    }

    /**
     * Emails a new code (CardsRelay). It shares [requestInFlight] with continueAction(), so a code is never
     * checked while a new one is being sent. CardsRelay enforces the limit on codes (5 per email per hour)
     * and says how long to wait.
     */
    private fun resendCode(provider: GiftCardProviderType) {
        if (requestInFlight) {
            return
        }
        requestInFlight = true
        binding.resendCodeButton.isEnabled = false
        // The code on screen when the resend started: cleared after a success only if the user has not
        // typed since, so digits entered during the request are kept.
        val codeAtStart = binding.input.text.toString()
        // View-scoped for the same reason as authUser().
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (viewModel.resendCode(provider)) {
                    binding.descLabel.setText(R.string.sign_in_new_code_sent)
                    // the old code and its error no longer apply to the new code
                    binding.inputWrapper.isErrorEnabled = false
                    binding.inputErrorTv.isVisible = false
                    if (binding.input.text.toString() == codeAtStart) {
                        binding.input.text?.clear()
                    }
                } else {
                    // no email to send it to: the sign-in has to start again
                    binding.descLabel.setText(R.string.verification_check_email)
                    showVerifyError(getString(R.string.login_error_title, provider.name))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(
                    "DashSpend: sending a new code failed for ${provider.name}: ${e::class.simpleName} - ${e.message}"
                )
                // no new code was sent: an earlier "new code sent" no longer holds
                binding.descLabel.setText(R.string.verification_check_email)
                // the resend submits the email, so a validation refusal is about the email
                showVerifyError(
                    signInErrorOf(provider, e)?.let { signInErrorMessage(it, provider, isCodeStep = false) }
                        ?: getString(R.string.loading_error)
                )
            }
            binding.resendCodeButton.isEnabled = true
            requestInFlight = false
        }
    }

    /** The CardsRelay sign-in refusal behind [e]; null for other providers and other failures. */
    private fun signInErrorOf(provider: GiftCardProviderType, e: Exception): CardsRelaySignInError? =
        if (provider == GiftCardProviderType.CardsRelay) CardsRelaySignInError.of(e) else null

    private fun signInErrorMessage(
        error: CardsRelaySignInError,
        provider: GiftCardProviderType,
        isCodeStep: Boolean
    ): String = when (error) {
        is CardsRelaySignInError.CodeInvalid -> when (val left = error.attemptsLeft) {
            null -> getString(R.string.invaild_code)
            0 -> getString(R.string.sign_in_code_invalid_no_attempts_left)
            else -> resources.getQuantityString(R.plurals.sign_in_code_invalid_attempts_left, left, left)
        }
        CardsRelaySignInError.CodeExpired -> getString(R.string.sign_in_code_expired)
        is CardsRelaySignInError.TooManyAttempts -> error.wait?.let {
            getString(R.string.sign_in_too_many_attempts, waitText(it))
        } ?: getString(R.string.sign_in_too_many_attempts_no_wait)
        is CardsRelaySignInError.RateLimited -> error.wait?.let {
            getString(R.string.sign_in_rate_limited, waitText(it))
        } ?: getString(R.string.sign_in_rate_limited_no_wait)
        CardsRelaySignInError.TemporarilyUnavailable ->
            getString(R.string.sign_in_temporarily_unavailable, provider.name)
        CardsRelaySignInError.InvalidInput ->
            getString(if (isCodeStep) R.string.sign_in_invalid_code else R.string.sign_in_invalid_email)
    }

    private fun waitText(wait: RetryWait): String =
        resources.getQuantityString(
            if (wait.inMinutes) R.plurals.sign_in_wait_minutes else R.plurals.sign_in_wait_seconds,
            wait.amount,
            wait.amount
        )

    private fun showVerifyError(message: String) {
        binding.inputWrapper.isErrorEnabled = true
        binding.inputErrorTv.text = message
        binding.inputErrorTv.isVisible = true
    }

    private fun isEmail(text: CharSequence?): Boolean {
        return !text.isNullOrEmpty() && Patterns.EMAIL_ADDRESS.matcher(text).matches()
    }

    private fun showKeyboard() {
        binding.input.requestFocus()
        KeyboardUtil.showSoftKeyboard(requireContext(), binding.input)
    }

    private fun hideKeyboard() {
        KeyboardUtil.hideKeyboard(requireContext(), binding.input)
    }
}
