/*
 * Copyright 2019 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.schildbach.wallet.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.ViewSwitcher
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.service.RestartService
import de.schildbach.wallet.security.SecurityFunctions
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.ui.more.ContactSupportDialogFragment
import de.schildbach.wallet.ui.verify.VerifySeedActivity
import de.schildbach.wallet.ui.widget.PinPreviewView
import de.schildbach.wallet_test.R
import kotlinx.coroutines.launch
import org.dash.wallet.common.InteractionAwareActivity
import org.dash.wallet.common.data.OnboardingState
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.enter_amount.NumericKeyboardView
import org.slf4j.LoggerFactory
import javax.inject.Inject
import org.dash.wallet.common.LaunchWalletLoadWait
import org.dash.wallet.common.WalletLoadAware

@AndroidEntryPoint
class SetPinActivity : InteractionAwareActivity(), WalletLoadAware {
    private val launchWalletLoadWait = LaunchWalletLoadWait()
    private lateinit var numericKeyboardView: NumericKeyboardView
    private lateinit var confirmButtonView: View
    private lateinit var pinProgressSwitcherView: ViewSwitcher
    private lateinit var pinPreviewView: PinPreviewView
    private lateinit var pageTitleView: TextView
    private lateinit var pageMessageView: TextView
    private var alertDialog: AlertDialog? = null
    private val viewModel by viewModels<SetPinViewModel>()

    @Inject lateinit var restartService: RestartService
    @Inject lateinit var authManager: SecurityFunctions
    @Inject lateinit var packageInfoProvider: PackageInfoProvider
    @Inject lateinit var walletApplication: WalletApplication

    val pin = arrayListOf<Int>()
    var seed = listOf<String>()

    private val initialPin by lazy {
        intent.getStringExtra(EXTRA_PASSWORD)
    }

    private val changePin by lazy {
        intent.getBooleanExtra(CHANGE_PIN, false)
    }

    private val upgradingWallet by lazy {
        intent.getBooleanExtra(UPGRADING_WALLET, false)
    }

    private enum class State {
        DECRYPT,
        DECRYPTING,
        SET_PIN,
        CHANGE_PIN,
        CONFIRM_PIN,
        INVALID_PIN,
        ENCRYPTING,
        LOCKED
    }

    private var state = State.SET_PIN

    // set once the confirmed PIN has been handed off for encryption / PIN change;
    // blocks nextStep() re-entry (double-tap or a stray extra keypress) from invoking
    // savePinAndEncrypt()/changePin() a second time
    private var pinConfirmed = false

    // the delayed encryption / PIN-change submission queued by nextStep(); canceled
    // when the user edits the PIN or the screen returns to an input state before it fires
    private var pendingSubmitRunnable: Runnable? = null

    companion object {
        private const val EXTRA_TITLE_RES_ID = "extra_title_res_id"
        private const val EXTRA_PASSWORD = "extra_password"
        private const val CHANGE_PIN = "change_pin"
        private const val EXTRA_ONBOARDING = "onboarding"
        private const val EXTRA_ONBOARDING_PATH = "onboarding_path"
        private const val EXTRA_ONBOARDING_INVITE = "onboarding_invite"
        private const val UPGRADING_WALLET = "upgrading_wallet"
        private const val REQUIRES_RESCAN = "requires_rescan"
        private val log = LoggerFactory.getLogger(SetPinActivity::class.java)

        @JvmOverloads
        @JvmStatic
        fun createIntent(
            context: Context, titleResId: Int,
            changePin: Boolean = false, pin: String? = null,
            onboarding: Boolean = false,
            onboardingPath: OnboardingPath = OnboardingPath.Create,
            onboardingInvite: Boolean = false,
            upgradingWallet: Boolean = false,
            requiresRescan: Boolean = false
        ): Intent {
            val intent = Intent(context, SetPinActivity::class.java)
            intent.putExtra(EXTRA_TITLE_RES_ID, titleResId)
            intent.putExtra(CHANGE_PIN, changePin)
            intent.putExtra(EXTRA_PASSWORD, pin)
            intent.putExtra(EXTRA_ONBOARDING, onboarding || onboardingInvite)
            intent.putExtra(EXTRA_ONBOARDING_PATH, onboardingPath)
            intent.putExtra(EXTRA_ONBOARDING_INVITE, onboardingInvite)
            intent.putExtra(UPGRADING_WALLET, upgradingWallet)
            intent.putExtra(REQUIRES_RESCAN, requiresRescan)
            return intent
        }

    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The launch's wallet load may still be running (this screen was
        // restored after the process died, mid-PIN setup or upgrade): it waits
        // in place, behind the splash, and is created again once the wallet
        // has loaded (LaunchWalletLoadWait); everything below reads the
        // wallet. Decided before super.onCreate.
        val waiting = launchWalletLoadWait.begin(application, savedInstanceState)
        super.onCreate(if (waiting) null else launchWalletLoadWait.stateToRestore(savedInstanceState))
        if (waiting) {
            launchWalletLoadWait.hold(this, R.drawable.splash_background)
            return
        }
        launchWalletLoadWait.restoreDeliveredIntent(this)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // no-op on API 35+, where edge-to-edge is enforced
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            @Suppress("DEPRECATION")
            window.statusBarColor = ContextCompat.getColor(this, R.color.colorPrimary)
        }
        setContentView(R.layout.activity_set_pin)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        val actionBar = supportActionBar
        actionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowHomeEnabled(true)
        }

        setTitle(intent.getIntExtra(EXTRA_TITLE_RES_ID, R.string.set_pin_create_new_wallet))

        initView()
        initViewModel()

        onBackPressedDispatcher.addCallback(this) {
            handleBackNavigation()
        }

        if (viewModel.walletData.wallet == null) {
            showErrorDialog(false, NullPointerException("wallet is null in SetPinActivity"))
        } else {
            if (viewModel.walletData.wallet!!.isEncrypted) {
                if (initialPin != null) {
                    if (changePin) {
                        viewModel.oldPinCache = initialPin
                        setState(State.SET_PIN)
                    } else {
                        viewModel.decryptKeys(initialPin)
                    }
                } else {
                    if (changePin) {
                        if (viewModel.isWalletLocked) {
                            setState(State.LOCKED)
                        } else {
                            setState(State.CHANGE_PIN)
                        }
                    } else {
                        setState(State.DECRYPT)
                    }
                }
            } else {
                seed = viewModel.walletData.wallet!!.keyChainSeed.mnemonicCode!!
            }
        }
        if (intent.getBooleanExtra(EXTRA_ONBOARDING, false)) {
            OnboardingState.add()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        launchWalletLoadWait.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        super.onDestroy()
        // The waiting screen added no onboarding state to remove.
        if (launchWalletLoadWait.waiting) return
        cancelPendingSubmit()
        if (intent.getBooleanExtra(EXTRA_ONBOARDING, false)) {
            OnboardingState.remove()
        }
    }

    private fun cancelPendingSubmit() {
        val pending = pendingSubmitRunnable ?: return
        // clearing the reference alone defuses the runnable; removeCallbacks just
        // saves the dead callback from occupying the queue
        pendingSubmitRunnable = null
        pinPreviewView.removeCallbacks(pending)
    }

    private fun initView() {
        pinProgressSwitcherView = findViewById(R.id.pin_progress_switcher)
        pinPreviewView = findViewById(R.id.pin_preview)
        pageTitleView = findViewById(R.id.page_title)
        pageMessageView = findViewById(R.id.message)
        confirmButtonView = findViewById(R.id.btn_confirm)
        numericKeyboardView = findViewById(R.id.numeric_keyboard)

        pinPreviewView.setTextColor(R.color.dash_light_gray)
        pinPreviewView.hideForgotPinAction()

        numericKeyboardView.isFunctionEnabled = false
        numericKeyboardView.onKeyboardActionListener = object : NumericKeyboardView.OnKeyboardActionListener {

            override fun onNumber(number: Int) {
                if (changePin && viewModel.isWalletLocked) {
                    return
                }

                if (pin.size < viewModel.pinLength || state == State.DECRYPT) {
                    pin.add(number)
                    pinPreviewView.next()
                } else {
                    // the PIN is already complete; ignore extra taps so nextStep()
                    // cannot fire a second time for the same PIN
                    return
                }

                if (state == State.DECRYPT) {
                    if (pin.size == viewModel.pinArray.size || (state == State.CONFIRM_PIN && pin.size > viewModel.pinArray.size)) {
                        nextStep()
                    }
                } else {
                    if (pin.size == viewModel.pinLength) {
                        nextStep()
                    }
                }
            }

            override fun onBack(longClick: Boolean) {
                if (pendingSubmitRunnable != null) {
                    // the user is retracting the PIN they just confirmed; the queued
                    // submission must not fire for it
                    cancelPendingSubmit()
                    pinConfirmed = false
                }
                if (pin.size > 0) {
                    pin.removeAt(pin.lastIndex)
                    pinPreviewView.prev()
                }
            }

            override fun onFunction() {

            }
        }
        confirmButtonView.setOnClickListener {
            if (pin.size == 0) {
                pinPreviewView.shake()
            } else {
                nextStep()
            }
        }
    }

    private fun nextStep() {
        if (state == State.CONFIRM_PIN) {
            if (pin == viewModel.pinArray) {
                if (pinConfirmed) {
                    return
                }
                pinConfirmed = true
                val submit = object : Runnable {
                    override fun run() {
                        if (pendingSubmitRunnable !== this) {
                            return // canceled after posting
                        }
                        pendingSubmitRunnable = null
                        if (changePin) {
                            viewModel.changePin()
                        } else {
                            viewModel.savePinAndEncrypt(!upgradingWallet)
                        }
                    }
                }
                pendingSubmitRunnable = submit
                pinPreviewView.postDelayed(submit, 200)
            } else {
                pinPreviewView.shake()
                setState(State.CONFIRM_PIN)
            }
        } else {
            viewModel.setPin(pin)
            if (state == State.DECRYPT || state == State.CHANGE_PIN || state == State.INVALID_PIN) {
                if (changePin) {
                    viewModel.checkPin()
                } else {
                    viewModel.decryptKeys()
                }
            } else {
                setState(State.CONFIRM_PIN)
            }
        }
    }

    private fun setState(newState: State) {
        if (newState != State.ENCRYPTING && newState != State.DECRYPTING) {
            // back on an input state (including CONFIRM_PIN after an encryption
            // error) — retract any queued submission and allow the PIN to be
            // submitted again
            cancelPendingSubmit()
            pinConfirmed = false
        }
        when (newState) {
            State.DECRYPT -> {
                pinPreviewView.mode = PinPreviewView.PinType.CUSTOM
                pageTitleView.setText(R.string.set_pin_enter_pin)
                if (pinProgressSwitcherView.currentView.id == R.id.progress) {
                    pinProgressSwitcherView.showPrevious()
                }
                pageMessageView.visibility = View.GONE
                numericKeyboardView.visibility = View.VISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(true)
                confirmButtonView.visibility = View.VISIBLE
                viewModel.pin.clear()
                pin.clear()
            }
            State.CHANGE_PIN, State.INVALID_PIN -> {
                if (viewModel.pinLength != PinPreviewView.DEFAULT_PIN_LENGTH) {
                    pinPreviewView.mode = PinPreviewView.PinType.CUSTOM
                } else {
                    pinPreviewView.mode = PinPreviewView.PinType.STANDARD
                }
                pageTitleView.setText(R.string.set_pin_enter_pin)
                if (pinProgressSwitcherView.currentView.id == R.id.progress) {
                    pinProgressSwitcherView.showPrevious()
                }
                pageMessageView.visibility = View.GONE
                numericKeyboardView.visibility = View.VISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(true)
                confirmButtonView.visibility = View.GONE
                viewModel.pin.clear()
                pin.clear()
                if (viewModel.getFailCount() > 0) {
                    pinPreviewView.badPin(viewModel.getRemainingAttemptsMessage(resources))
                }
                if (newState == State.INVALID_PIN) {
                    pinPreviewView.shake()
                }
                warnLastAttempt()
            }
            State.SET_PIN -> {
                pinPreviewView.mode = PinPreviewView.PinType.STANDARD
                viewModel.pinLength = PinPreviewView.DEFAULT_PIN_LENGTH
                pinPreviewView.clearBadPin()
                pageTitleView.setText(R.string.set_pin_set_pin)
                if (pinProgressSwitcherView.currentView.id == R.id.progress) {
                    pinProgressSwitcherView.showPrevious()
                }
                pageMessageView.visibility = View.VISIBLE
                numericKeyboardView.visibility = View.VISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(true)
                confirmButtonView.visibility = View.GONE
                pinPreviewView.clear()
                viewModel.pin.clear()
                pin.clear()
            }
            State.CONFIRM_PIN -> {
                if (pinProgressSwitcherView.currentView.id == R.id.progress) {
                    pinProgressSwitcherView.showPrevious()
                }
                pageMessageView.visibility = View.VISIBLE
                numericKeyboardView.visibility = View.VISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(true)
                confirmButtonView.visibility = View.GONE
                Handler().postDelayed({
                    pinPreviewView.clear()
                    pageTitleView.setText(R.string.set_pin_confirm_pin)
                }, 200)
                pin.clear()
            }
            State.ENCRYPTING -> {
                pageTitleView.setText(R.string.set_pin_encrypting)
                if (pinProgressSwitcherView.currentView.id == R.id.pin_preview) {
                    pinProgressSwitcherView.showNext()
                }
                pageMessageView.visibility = View.INVISIBLE
                numericKeyboardView.visibility = View.INVISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(false)
                confirmButtonView.visibility = View.GONE
            }
            State.DECRYPTING -> {
                pageTitleView.setText(if (changePin) R.string.set_pin_verifying_pin else R.string.set_pin_decrypting)
                if (pinProgressSwitcherView.currentView.id == R.id.pin_preview) {
                    pinProgressSwitcherView.showNext()
                }
                pageMessageView.visibility = View.INVISIBLE
                numericKeyboardView.visibility = View.INVISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(false)
                confirmButtonView.visibility = View.GONE
            }
            State.LOCKED -> {
                viewModel.pin.clear()
                pin.clear()
                pinPreviewView.clear()
                pageTitleView.setText(R.string.wallet_lock_wallet_disabled)
                pageMessageView.text = viewModel.getLockedMessage(resources)
                pageMessageView.visibility = View.VISIBLE
                pinProgressSwitcherView.visibility = View.GONE
                numericKeyboardView.visibility = View.INVISIBLE
                supportActionBar!!.setDisplayHomeAsUpEnabled(true)
            }
        }
        state = newState
    }

    private fun warnLastAttempt() {
        if (viewModel.getRemainingAttempts() == 1) {
            val dialog = AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.wallet_last_attempt),
                getString(R.string.wallet_last_attempt_message),
                "",
                getString(R.string.button_understand)
            )
            dialog.isCancelable = false
            dialog.show(this) { }
        }
    }

    private fun initViewModel() {
        viewModel.encryptWalletLiveData.observe(this) {
            when (it.status) {
                Status.ERROR -> {
                    if (changePin) {
                        if(viewModel.isLockedAfterAttempt(viewModel.getPinAsString())) {

                        } else {
                            if (viewModel.isWalletLocked) {
                                setState(State.LOCKED)
                            }
                        }
                    } else {
                        if (state == State.DECRYPTING) {
                            setState(if (changePin) State.INVALID_PIN else State.DECRYPT)
                            if (!changePin) {
                                android.widget.Toast.makeText(this, R.string.set_pin_confirm_pin_incorrect,
                                    android.widget.Toast.LENGTH_LONG).show()
                            }
                        } else {
                            showErrorDialog(true, it.exception)
                            setState(State.CONFIRM_PIN)
                        }
                    }
                }
                Status.LOADING -> {
                    setState(if (state == State.CONFIRM_PIN) State.ENCRYPTING else State.DECRYPTING)
                }
                Status.SUCCESS -> {
                    if (state == State.DECRYPTING) {
                        seed = viewModel.walletData.wallet!!.keyChainSeed.mnemonicCode!!
                        setState(State.SET_PIN)
                    } else {
                        if (changePin) {
                            viewModel.configuration.pinLength = PinPreviewView.DEFAULT_PIN_LENGTH
                            if (viewModel.biometricHelper.requiresEnabling
                                && viewModel.configuration.enableFingerprint
                            ) {
                                // Fully SUSPEND auto-logout for the DURATION of the biometric
                                // enroll, not merely clear the "locked" flags. shouldLogout() also
                                // returns true via (autoLogoutEnabled && logoutTimeExceeded): when
                                // the system enroll dialog takes focus the app counts as
                                // backgrounded, so the next timer tick fires onLogout() ->
                                // biometricHelper.cancelPending() and kills the live BiometricPrompt
                                // (ERROR_CANCELED). turnOffAutoLogout() stops the timer outright;
                                // turnOnAutoLogout() in finally always restores it, even if the
                                // enroll throws. The flag clears stay as belt-and-suspenders. See
                                // LockScreenActivity for the full explanation of this same guard.
                                walletApplication.autoLogout.deviceWasLocked = false
                                walletApplication.autoLogout.keepLockedUntilPinEntered = false
                                turnOffAutoLogout()
                                lifecycleScope.launch {
                                    try {
                                        viewModel.biometricHelper.enableBiometricReminder(
                                            this@SetPinActivity,
                                            viewModel.getPinAsString()
                                        )
                                    } finally {
                                        turnOnAutoLogout()
                                    }

                                    if (initialPin != null) {
                                        goHome()
                                    } else {
                                        finish()
                                    }
                                }
                            } else {
                                if (initialPin != null) {
                                    viewModel.resetFailedPinAttempts()
                                    goHome()
                                } else {
                                    finish()
                                }
                            }
                        } else {
                            viewModel.initWallet()
                        }
                    }
                }
                else -> {
                    // ignore
                }
            }
        }
        viewModel.checkPinLiveData.observe(this) {
            when (it.status) {
                Status.ERROR -> {
                    if(viewModel.isLockedAfterAttempt(viewModel.getPinAsString())) {
                        restartService.performRestart(this, true)
                    } else {
                        if (viewModel.isWalletLocked) {
                            setState(State.LOCKED)
                        } else {
                            setState(if (changePin) State.INVALID_PIN else State.DECRYPT)
                        }
                    }
                }
                Status.LOADING -> {
                    setState(State.DECRYPTING)
                }
                Status.SUCCESS -> {
                    viewModel.oldPinCache = viewModel.getPinAsString()
                    viewModel.resetFailedPinAttempts()
                    setState(State.SET_PIN)
                }
                else -> {
                    // ignore
                }
            }
        }
        viewModel.startNextActivity.observe(this) {
            if (it) {
                startVerifySeedActivity()
            } else {
                goHome()
            }
            viewModel.startAutoLogout()
        }
    }

    private fun showErrorDialog(isEncryptingError: Boolean, exception: Throwable?) {
        if (exception != null) {
            viewModel.logError(exception, "SetPinActivity Error")
        } else {
            viewModel.logError(Exception("SetPinActivity Error: unknown"))
        }
        var title = 0;
        var message = 0;
        if (isEncryptingError) {
            title = R.string.wallet_encryption_error_title
            message = R.string.wallet_encryption_error_message
        } else {
            title = R.string.set_pin_error_missing_wallet_title
            message = R.string.set_pin_error_missing_wallet_message
        }
        val dialog = AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(title),
            getString(message),
            getString(R.string.button_cancel),
            getString(R.string.button_ok)
        )
        dialog.isCancelable = false
        dialog.show(this) {
            if (it == true) {
                ContactSupportDialogFragment.newInstance(
                    getString(R.string.report_issue_dialog_title_issue),
                    getString(R.string.report_issue_dialog_message_issue),
                    contextualData = "Wallet creation error (wallet is missing)"
                ).show(this)
            }
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                onBackPressed()
                return true
            }
        }

        return super.onOptionsItemSelected(item)
    }

    private fun handleBackNavigation() {
        when {
            pin.size > 0 -> setState(state)
            state == State.CONFIRM_PIN -> setState(State.SET_PIN)
            else -> if (state != State.ENCRYPTING && state != State.DECRYPTING) {
                finish()
            }
        }
    }

    private fun startVerifySeedActivity() {
        val onboardingInvite = intent.getBooleanExtra(EXTRA_ONBOARDING_INVITE, false)
        val verifySeedActivityIntent = VerifySeedActivity.createIntent(this, seed.toTypedArray())
        val onboarding = onboardingInvite || intent.getBooleanExtra(EXTRA_ONBOARDING, false)

        if (onboarding) {
            val path = intent.getSerializableExtra(EXTRA_ONBOARDING_PATH) as OnboardingPath
            logSuccess(path)
        }

        startActivity(verifySeedActivityIntent)
        finishAffinity()
    }

    private fun goHome() {
        startActivity(MainActivity.createIntent(this))
        val isOnboarding = intent.getBooleanExtra(EXTRA_ONBOARDING, false)
        val requiresRescan = intent.getBooleanExtra(REQUIRES_RESCAN, false)

        if (!requiresRescan && isOnboarding) {
            val path = intent.getSerializableExtra(EXTRA_ONBOARDING_PATH) as OnboardingPath
            logSuccess(path)
            finishAffinity()
        } else {
            if (requiresRescan) {
                log.info("automatically initiated blockchain reset, due to security system recovery")
                viewModel.logEvent(AnalyticsConstants.Settings.RESCAN_BLOCKCHAIN_RESET)
                walletApplication.resetBlockchain()
            }
            finish()
        }
    }

    override fun onPause() {
        val alertDialog = this.alertDialog

        if (alertDialog != null && alertDialog.isShowing) {
            alertDialog.dismiss()
        }

        super.onPause()
    }

    private fun logSuccess(path: OnboardingPath) {
        viewModel.logEvent(when (path) {
            OnboardingPath.Create -> AnalyticsConstants.Onboarding.NEW_WALLET_SUCCESS
            OnboardingPath.RestoreSeed -> AnalyticsConstants.Onboarding.RECOVERY_SUCCESS
            OnboardingPath.RestoreFile -> AnalyticsConstants.Onboarding.RESTORE_FROM_FILE_SUCCESS
        })
    }
}
