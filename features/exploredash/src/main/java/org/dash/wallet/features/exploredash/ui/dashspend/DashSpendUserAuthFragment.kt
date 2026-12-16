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
import android.os.SystemClock
import android.util.Patterns
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.enter_amount.NumericKeyboardView
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.KeyboardUtil
import org.dash.wallet.common.util.safeNavigate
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

        /** How long "Send a new code" stays off after a code was sent: CardsRelay allows 5 codes an hour. */
        private const val RESEND_COOLDOWN_SECONDS = 30

        /** The longest wait honoured: CardsRelay's code limit resets within the hour. */
        private const val MAX_RESEND_HOLD_SECONDS = 3600
        private const val KEY_RESEND_AVAILABLE_AT = "resend_available_at"
    }

    /**
     * When "Send a new code" may be used again, in [SystemClock.elapsedRealtime] millis. Kept by the fragment
     * and in its saved state, so recreating the view or the activity does not lift the wait.
     */
    private var resendAvailableAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        resendAvailableAt = savedInstanceState?.getLong(KEY_RESEND_AVAILABLE_AT) ?: 0L
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_RESEND_AVAILABLE_AT, resendAvailableAt)
    }

    private val binding by viewBinding(FragmentDashSpendUserAuthBinding::bind)
    private val viewModel by exploreViewModels<DashSpendViewModel>()
    private val args by navArgs<DashSpendUserAuthFragmentArgs>()

    enum class AuthType(
        @StringRes val screenTitle: Int,
        @StringRes val textInputHint: Int
    ) {
        CREATE_ACCOUNT(R.string.create_ctx_spend_account, R.string.email),
        SIGN_IN(R.string.log_in_to_ctxspend_account, R.string.email),
        OTP(R.string.enter_verification_code, R.string.password)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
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

        binding.input.setOnEditorActionListener { _, actionId, _ ->
            when (actionId) {
                EditorInfo.IME_ACTION_NEXT -> {
                    continueAction()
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
                    applyResendHold()
                }
            }
            else -> {}
        }

        binding.keyboardView.onKeyboardActionListener = keyboardActionListener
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
                    safeNavigate(
                        DashSpendUserAuthFragmentDirections.authToCtxSpendUserAuthFragment(
                            AuthType.OTP,
                            provider
                        )
                    )

                    hideLoading()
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
                    // Navigate based on the provider from nav args, not viewModel.selectedProvider:
                    // selectedProvider is non-persisted nav-graph ViewModel state that resets to null
                    // when the ViewModel is recreated (e.g. process death while the user leaves the app
                    // to read the emailed code). That previously crashed this success path and was
                    // mis-reported as an invalid code. Restore it so downstream screens still have it.
                    viewModel.selectedProvider = provider
                    when (provider) {
                        GiftCardProviderType.CTX -> safeNavigate(
                            DashSpendUserAuthFragmentDirections.authToPurchaseGiftCardFragment()
                        )
                        GiftCardProviderType.PiggyCards, GiftCardProviderType.CardsRelay -> safeNavigate(
                            DashSpendUserAuthFragmentDirections.authToPurchaseGiftCardFragmentV2()
                        )
                    }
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

    private var resendJob: Job? = null

    /** Emails a new code (CardsRelay). The button stays off while it runs and for a while after. */
    private fun resendCode(provider: GiftCardProviderType) {
        if (resendJob?.isActive == true) {
            return
        }
        binding.resendCodeButton.isEnabled = false
        // held from the start: if the view goes while the request is out, the code may still have been sent
        resendAvailableAt = SystemClock.elapsedRealtime() + RESEND_COOLDOWN_SECONDS * 1000L
        // View-scoped for the same reason as authUser().
        resendJob = viewLifecycleOwner.lifecycleScope.launch {
            var cooldownSeconds = 0
            try {
                if (viewModel.resendCode(provider)) {
                    applyNewValue("")
                    binding.descLabel.setText(R.string.sign_in_new_code_sent)
                    cooldownSeconds = RESEND_COOLDOWN_SECONDS
                } else {
                    // no email to send it to: the sign-in has to start again
                    showVerifyError(getString(R.string.login_error_title, provider.name))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error(
                    "DashSpend: sending a new code failed for ${provider.name}: ${e::class.simpleName} - ${e.message}"
                )
                val signInError = signInErrorOf(provider, e)
                showVerifyError(
                    signInError?.let { signInErrorMessage(it, provider, isCodeStep = true) }
                        ?: getString(R.string.loading_error)
                )
                cooldownSeconds = when (signInError) {
                    is CardsRelaySignInError.RateLimited -> signInError.wait?.seconds ?: 0
                    is CardsRelaySignInError.TooManyAttempts -> signInError.wait?.seconds ?: 0
                    else -> 0
                }
            }
            resendAvailableAt = SystemClock.elapsedRealtime() +
                cooldownSeconds.coerceIn(0, MAX_RESEND_HOLD_SECONDS) * 1000L
            applyResendHold()
        }
    }

    private var resendHoldJob: Job? = null

    /** Turns "Send a new code" off until [resendAvailableAt], and back on then. */
    private fun applyResendHold() {
        resendHoldJob?.cancel()
        // capped: after a reboot the clock restarts, and a saved deadline could look far away
        val remaining = (resendAvailableAt - SystemClock.elapsedRealtime())
            .coerceIn(0L, MAX_RESEND_HOLD_SECONDS * 1000L)
        binding.resendCodeButton.isEnabled = remaining == 0L
        if (remaining > 0L) {
            // View-scoped: it touches the binding
            resendHoldJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(remaining)
                binding.resendCodeButton.isEnabled = true
            }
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
