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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.view.View
import android.view.animation.AnimationUtils
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.AutoLogout
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.security.BiometricHelper
import de.schildbach.wallet.security.BiometricLockoutException
// DEBUG: import de.schildbach.wallet.security.FallbackTestingUtils
import de.schildbach.wallet.security.PinRetryController
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.service.RestartService
import de.schildbach.wallet.ui.payments.QuickReceiveActivity
import de.schildbach.wallet.ui.security.createForgotPinDialog
import de.schildbach.wallet.ui.security.createUpgradePinDialog
import de.schildbach.wallet.ui.send.SendCoinsQrActivity
import de.schildbach.wallet.ui.verify.VerifySeedActivity
import de.schildbach.wallet.ui.widget.PinPreviewView
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.ActivityLockScreenRootBinding
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.SecureActivity
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.dismissDialogsForLockScreen
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dismissDialog
import org.dash.wallet.common.ui.enter_amount.NumericKeyboardView
import org.dash.wallet.common.util.observe
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.dash.wallet.common.WalletLoadAware
import org.dash.wallet.common.LaunchWalletLoadWait

@AndroidEntryPoint
open class LockScreenActivity : SecureActivity(), LockScreenHost, WalletLoadAware {

    companion object {
        const val INTENT_EXTRA_KEEP_UNLOCKED = "LockScreenActivity.keep_unlocked"
        const val INTENT_EXTRA_NO_BLOCKCHAIN_SERVICE = "LockScreenActivity.no_blockchain_service"
        // Binder transactions fail near 500KB (1MB buffer shared by the whole process),
        // so keep the saved state well below that
        private const val MAX_SAVED_STATE_SIZE = 200 * 1024
        private val log = LoggerFactory.getLogger(LockScreenActivity::class.java)
    }

    lateinit var alertDialog: AlertDialog
    @Inject lateinit var walletApplication: WalletApplication
    @Inject lateinit var walletData: WalletData
    @Inject lateinit var lockScreenBroadcaster: LockScreenBroadcaster
    @Inject lateinit var configuration: Configuration
    @Inject lateinit var restartService: RestartService
    @Inject lateinit var pinRetryController: PinRetryController
    @Inject lateinit var biometricHelper: BiometricHelper
    @Inject lateinit var packageInfoProvider: PackageInfoProvider
    @Inject lateinit var authenticationManager: AuthenticationManager
    @Inject lateinit var analyticsService: AnalyticsService

    private val autoLogout: AutoLogout by lazy { walletApplication.autoLogout }
    private val checkPinViewModel by viewModels<CheckPinViewModel>()
    private lateinit var binding: ActivityLockScreenRootBinding
    private val pinLength by lazy { configuration.pinLength }

    /**
     * False when onCreate took its early finish (no wallet, or a degraded
     * launch) and never built the lock-screen UI. The activity is finishing,
     * but the system can still call into it: a "user leaving" pause calls
     * [onUserInteraction], which threw UninitializedPropertyAccessException on
     * [binding] (a dash: link opened during a safe-mode retry). Everything that
     * can run after that early finish and touches the UI checks this first.
     */
    private val lockScreenUiReady: Boolean
        get() = ::binding.isInitialized

    /**
     * onCreate skipped the wallet screen's setup: it took its early finish
     * (no wallet, or a degraded launch, which includes a safe-mode retry still
     * loading), or it is waiting in place for the launch's wallet load and
     * will be created again ([LaunchWalletLoadWait]). Set before the early
     * finish calls startActivity/finish, so subclass overrides of those see
     * it too.
     *
     * THE SUBCLASS CONTRACT. Such an activity can be opened during a retry
     * (a notification, a widget or shortcut, a link) or restored into a
     * safe-mode process, and the system still calls into it after the early
     * finish (pause, stop, destroy, user-leaving); a waiting screen is
     * started, resumed, paused and stopped like any other. Subclasses put their
     * creation in [onCreateWithWallet], which is not called then, and every
     * other callback they override checks this flag before touching their own
     * UI or view models. A `by viewModels()` access creates the view model,
     * and wallet-backed view models read the wallet on creation, which during
     * a retry waits on the main thread for the whole parse.
     */
    protected var skippedWalletSetup: Boolean = false
        private set

    private val launchWalletLoadWait = LaunchWalletLoadWait()

    /**
     * This screen's intent was delivered while it waited for the launch's
     * wallet load ([handlesNewIntents]), after its saved state: new to it
     * even when that state is restored, so not one it already handled.
     */
    protected var intentDeliveredWhileWaiting: Boolean = false
        private set

    /**
     * Without the lock-screen UI (see [lockScreenUiReady]) nothing is
     * unlocked, so this reports locked: callers then skip the work meant for
     * an unlocked wallet screen.
     */
    override val lockScreenDisplayed: Boolean
        get() = !lockScreenUiReady || binding.rootViewSwitcher.displayedChild == 0

    override val lockCount: Long
        get() = autoLogout.lockCount.value

    private val _walletLocked = MutableStateFlow(true)
    val walletLocked = _walletLocked.asStateFlow()
    private val lockGeneration = java.util.concurrent.atomic.AtomicLong()
    val walletLockGeneration: Long get() = lockGeneration.get()

    private fun markWalletLocked() {
        lockGeneration.incrementAndGet()
        _walletLocked.value = true
    }

    /**
     * Back for the activity itself, at the LOWEST priority for its whole life: added once in
     * [onCreate] without a LifecycleOwner, so every fragment, NavController and Compose
     * `BackHandler` callback is above it, and removed in [onDestroy].
     *
     * It used to be added with the activity as LifecycleOwner. Such a callback is removed at
     * ON_STOP and re-added at ON_START, and the activity's ON_START comes after its fragments
     * have started, so after any screen-off it was re-added above every fragment's callback and
     * took Back from them (a Compose sheet or outcome on Advanced Payments: Back left the screen
     * instead of closing it).
     */
    private val backNavigationCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = handleBackNavigation()
    }

    /**
     * Swallows Back while the lock screen covers the content, which the fragments under it must
     * not get. Enabled only then ([syncLockScreenBackCallback]), and kept at the TOP: it has the
     * activity as LifecycleOwner, so each ON_START (after the fragments') re-adds it above them,
     * and [setLockState] re-adds it when the lock screen comes up over callbacks added since.
     * It calls [handleBackNavigation], which ignores Back while [lockScreenDisplayed].
     */
    private val lockScreenBackCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = handleBackNavigation()
    }

    private fun syncLockScreenBackCallback() {
        lockScreenBackCallback.isEnabled = lockScreenDisplayed
    }

    private val temporaryLockCheckHandler = Handler()
    private val temporaryLockCheckInterval = TimeUnit.SECONDS.toMillis(10)
    private val temporaryLockCheckRunnable = Runnable {
        if (pinRetryController.isLocked) {
            setLockState(State.LOCKED)
        } else {
            setLockState(State.USE_DEFAULT)
        }
    }

    private enum class State {
        ENTER_PIN,
        DECRYPTING,
        INVALID_PIN,
        LOCKED,
        USE_FINGERPRINT,
        USE_DEFAULT // defaults to fingerprint if available and enabled
    }

    val keepUnlocked by lazy {
        // Only private activity entry points may request the quick-receive/scan shortcut.
        // Exported activities must use the in-process authentication/auto-logout state.
        !packageManager.getActivityInfo(componentName, 0).exported &&
            intent.getBooleanExtra(INTENT_EXTRA_KEEP_UNLOCKED, false)
    }

    protected var isLocked: Boolean = false

    /**
     * Whether auto-logout locks the wallet now: [onStart] shows the lock screen for it, unless
     * [keepUnlocked]. True from process start until the PIN is entered, after the lock screen's
     * quick actions (Scan to Send, Receive), and once the auto-logout timeout has passed.
     */
    private val isLockedByAutoLogout: Boolean
        get() = configuration.autoLogoutEnabled &&
            (autoLogout.keepLockedUntilPinEntered || autoLogout.shouldLogout())

    /**
     * Whether this screen was reached without an unlocked session: what [onStart] would show the
     * lock screen for if the screen did not [keepUnlocked] (the lock screen's Scan to Send, or a
     * launcher shortcut or widget scan after the session timed out). False when the user has
     * passed the lock screen and the session has not timed out since.
     */
    val isWalletLockedNow: Boolean
        get() = isLockedByAutoLogout || !authenticationManager.getHealth().isHealthy

    private val shouldShowBackupReminder
        get() = configuration.remindBackupSeed && configuration.lastBackupSeedReminderMoreThan24hAgo()
    private val lockScreenDeactivatedListeners = arrayListOf<() -> Unit>()

    /**
     * Subclasses must not override this; they override [onCreateWithWallet].
     * Hilt forbids making it final (it overrides onCreate to inject the
     * SavedStateHandle). A `return` here only leaves this method: a subclass
     * override would carry on after its super.onCreate() call into a screen
     * whose wallet is missing or unusable.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // The launch's wallet load is still running (a large wallet, a screen
        // the system restored, a link or another app that started this one):
        // this screen skipped the main-thread wait for it (WalletLoadAware)
        // and waits in place instead, behind the splash, then is created
        // again once the wallet has loaded (LaunchWalletLoadWait). Decided
        // BEFORE super.onCreate, which restores saved fragments that read the
        // wallet as they attach (AddressBookActivity's lists,
        // NetworkMonitorActivity's block list): the waiting screen restores
        // none, and keeps that state for the screen created again. The
        // injected fields are not set yet here.
        val waiting = launchWalletLoadWait.begin(walletApplicationBeforeInjection(), savedInstanceState)
        // Null for a screen first created fresh, even when it is created again
        // after its wait: a payment link is then still parsed from the intent.
        val state = if (waiting) null else launchWalletLoadWait.stateToRestore(savedInstanceState)
        super.onCreate(state)
        if (waiting) {
            skippedWalletSetup = true
            launchWalletLoadWait.hold(this, R.drawable.splash_background)
            return
        }
        intentDeliveredWhileWaiting = launchWalletLoadWait.restoreDeliveredIntent(this)

        // Degraded FIRST, and the wallet only after it: during a safe-mode
        // retry isWalletLoadDegraded answers at once, while reading the wallet
        // waits on the main thread for the retry's parse (minutes on a large
        // wallet), which is an input-dispatch ANR.
        val degraded = walletApplication.isWalletLoadDegraded
        if (degraded || walletData.wallet == null) {
            // SAFE-MODE / DEGRADED LAUNCH. Android restores whatever activity
            // was on top of the task straight into a fresh process, so any
            // subclass of this class can be the FIRST activity of a launch
            // whose wallet load was skipped (StartupBreadcrumbs safe mode) or
            // failed. Joel's 12000012 report is exactly that: two ANRs armed
            // safe mode, the next launch restored NetworkMonitorActivity, and
            // it died in onCreate — which counts as another death before the
            // main UI and re-arms safe mode, so the crash-loop breaker fed
            // the loop it exists to break.
            //
            // OnboardingActivity is the only screen that owns the recovery
            // (WalletApplication.retryWalletLoadAfterSafeMode) and the
            // crash-report path, so send the user there instead of finishing
            // into nothing. CLEAR_TASK drops the restored back stack, whose
            // every entry would hit this same branch.
            //
            // Degraded also covers a recovered wallet that is in memory but
            // not yet persisted: walletData.wallet is non-null, yet the
            // wallet must not be used.
            skippedWalletSetup = true
            if (degraded) {
                log.warn(
                    "degraded launch: {} was restored without a usable wallet — routing to onboarding",
                    javaClass.simpleName
                )
                if (redirectDegradedWallet(walletApplication)) return
            } else {
                log.warn("no wallet, finishing {}", javaClass.simpleName)
            }
            finish()
            return
        }

        binding = ActivityLockScreenRootBinding.inflate(layoutInflater)
        super.setContentView(binding.root)
        isLocked = autoLogout.shouldLogout()
        onBackPressedDispatcher.addCallback(backNavigationCallback)
        syncLockScreenBackCallback()
        onBackPressedDispatcher.addCallback(this, lockScreenBackCallback)

        initView()
        initViewModel()

        setupBackupSeedReminder()

        onCreateWithWallet(state)
        // Results that came back while this screen waited (a picker after a
        // process death), once the screen is up: the next main-thread
        // message, after onStart has created restored fragments' views (a
        // dialog fragment reads its views in onActivityResult).
        Handler(Looper.getMainLooper()).post {
            if (isFinishing || isDestroyed) return@post
            @Suppress("DEPRECATION")
            launchWalletLoadWait.redeliverResults { requestCode, resultCode, data ->
                onActivityResult(requestCode, resultCode, data)
            }
        }
    }

    /** The application before super.onCreate injects [walletApplication] (set by hand in tests). */
    private fun walletApplicationBeforeInjection(): WalletApplication? =
        if (::walletApplication.isInitialized) walletApplication else application as? WalletApplication

    /**
     * Subclasses override this instead of [onCreate]. It runs where onCreate
     * used to hand control back to the subclass, once the lock screen is set
     * up, and only with a usable wallet: when the launch is degraded (see
     * [WalletApplication.isWalletLoadDegraded]) or there is no wallet,
     * onCreate redirects or finishes and never calls it, and
     * [skippedWalletSetup] is set for the remaining callbacks.
     */
    protected open fun onCreateWithWallet(savedInstanceState: Bundle?) = Unit

    /**
     * These two wrap the subclass's content view in the lock-screen root, so
     * they need [binding] — which [onCreate] does NOT inflate on the
     * no-wallet path above.
     *
     * They used to guard on `isFinishing` and RETURN, which made
     * `setContentView` a silent no-op: the subclass's `onCreate` carried on
     * believing its layout was installed, and the next `findViewById`
     * returned null. Three activities dereference that immediately
     * (`NetworkMonitorActivity` line 84, `AddressBookActivity` line 75,
     * `BlockInfoActivity` line 59, all on `R.id.toolbar`), so a degraded
     * launch turned into an NPE in `onCreate`.
     *
     * The real precondition is "the lock-screen root exists", not "we are
     * finishing" — and when it does not, the honest answer is AppCompat's own
     * `setContentView`. The activity is finishing either way; this only
     * guarantees that a subclass which keeps running finds its own views
     * instead of null.
     */
    override fun setContentView(contentViewResId: Int) {
        if (!lockScreenUiReady) {
            super.setContentView(contentViewResId)
            return
        }
        setContentView(layoutInflater.inflate(contentViewResId, null))
    }

    override fun setContentView(contentView: View?) {
        if (!lockScreenUiReady) {
            if (contentView != null) super.setContentView(contentView)
            return
        }
        binding.regularContent.removeAllViews()
        binding.regularContent.addView(contentView)
    }

    private val onLogoutListener = AutoLogout.OnLogoutListener {
        isLocked = true
        dismissKeyboard()
        biometricHelper.cancelPending()
        setLockState(State.USE_DEFAULT)
        handleLockScreenActivated()
    }

    open fun imitateUserInteraction() {
        onUserInteraction()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!lockScreenUiReady) return // early finish in onCreate

        if (!lockScreenDisplayed) {
            resetAutoLogoutTimer()
        }
    }

    private fun resetAutoLogoutTimer() {
        autoLogout.resetTimerIfActive()
    }

    private fun setupBackupSeedReminder() {
        lifecycleScope.launch {
            // we need the total wallet balance to trigger showing backup reminder
            // a better way is to track transaction count > 0
            val hasBalance = walletApplication.observeTotalBalance().firstOrNull()?.isPositive ?: false
            if (hasBalance && configuration.lastBackupSeedTime == 0L) {
                configuration.setLastBackupSeedTime()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Early finish in onCreate: no UI to lock or unlock, and no wallet to
        // start the blockchain service for.
        if (!lockScreenUiReady) return

        if (isFinishing || redirectDegradedWallet(walletApplication)) return

        // A Reset Wallet is destroying this wallet's data. Nothing below may
        // run: not the unlock (its keys are being deleted), not
        // startBlockchainService() (the service is shutting down to perform
        // the wipe), and above all not the wallet screen itself. The reset
        // clears the task to onboarding when it starts, but the system can
        // still restore a wallet activity — after a process death mid-wipe, or
        // from recents — and on S22 the auto-logout did exactly this: it put
        // the lock screen up at 22:39:11, the user authenticated, and landed
        // back on a wallet whose file and keystore secrets were already gone.
        if (walletApplication.isWipeInProgress) {
            log.warn("reset in progress — leaving {} for onboarding", javaClass.simpleName)
            restartService.performRestart(this, true)
            return
        }

        autoLogout.setOnLogoutListener(onLogoutListener)

        val showLockScreen = !keepUnlocked && isLockedByAutoLogout ||
                !authenticationManager.getHealth().isHealthy
        log.info("show lock screen $showLockScreen = ![keepUnlocked=$keepUnlocked] && autologout=${configuration.autoLogoutEnabled} && (keepUnlockedUntilPenEntered=${autoLogout.keepLockedUntilPinEntered} || shouldLogout=${autoLogout.shouldLogout()}) || isHealthy=${authenticationManager.getHealth().isHealthy}")
        if (showLockScreen) {
            setLockState(
                if (pinRetryController.isLocked) {
                    State.LOCKED
                } else {
                    State.USE_DEFAULT
                }
            )
            autoLogout.setAppWentBackground(false)
            if (autoLogout.isTimerActive) {
                autoLogout.stopTimer()
            }
            handleLockScreenActivated()
        } else {
            binding.rootViewSwitcher.displayedChild = 1
            syncLockScreenBackCallback()
            _walletLocked.value = false
            if (!keepUnlocked) {
                autoLogout.maybeStartAutoLogoutTimer()
            }
        }

        startBlockchainService()
    }

    private fun startBlockchainService() {
        if (intent.extras?.getBoolean(INTENT_EXTRA_NO_BLOCKCHAIN_SERVICE) != true) {
            walletApplication.startBlockchainService(false)
        }
    }

    /* DEBUG: Commented out for production
    // TODO: remove
    private fun updateBreakStatus() {
        val sg = SecurityGuard.getInstance()
        sg.validateKeyIntegrity()
        binding.lockScreen.securityStatus.text = when {
            sg.isHealthyWithFallbacks -> "OK"
            sg.isHealthy -> "~OK"
            sg.hasFallbacks() -> "bad"
            else -> "dead"
        }
    }
    // TODO: end
    */

    private fun initView() {
        binding.lockScreen.apply {
            /* DEBUG: Commented out for production
            // TODO: remove this (only for testing)
            breakPrimary.setOnClickListener {
                // FallbackTestingUtils.enableTestMode();
                FallbackTestingUtils.simulateKeystoreCorruption_KeepFallbacks()
                updateBreakStatus()
            }
            breakAll.setOnClickListener {
                // FallbackTestingUtils.enableTestMode();
                FallbackTestingUtils.simulateCompleteEncryptionFailure()
                updateBreakStatus()
            }
            breakBefore.setOnClickListener {
                // FallbackTestingUtils.enableTestMode();
                FallbackTestingUtils.simulateCompleteEncryptionFailureFromPreviousInstall()
                updateBreakStatus()
            }
            updateBreakStatus()
            // TODO END
            */
            actionLoginWithPin.setOnClickListener {
                setLockState(State.ENTER_PIN)
            }
            actionLoginWithFingerprint.setOnClickListener {
                setLockState(State.USE_FINGERPRINT)
            }
            actionReceive.setOnClickListener {
                checkPinViewModel.logEvent(AnalyticsConstants.LockScreen.QUICK_RECEIVE)
                startActivity(QuickReceiveActivity.createIntent(this@LockScreenActivity))
                autoLogout.keepLockedUntilPinEntered = true
            }
            actionScanToPay.setOnClickListener {
                checkPinViewModel.logEvent(AnalyticsConstants.LockScreen.SCAN_TO_SEND)
                startActivity(SendCoinsQrActivity.createIntent(this@LockScreenActivity, true))
                autoLogout.keepLockedUntilPinEntered = true
            }
            numericKeyboard.isFunctionEnabled = false
            numericKeyboard.onKeyboardActionListener = object : NumericKeyboardView.OnKeyboardActionListener {

                override fun onNumber(number: Int) {
                    if (pinRetryController.isLocked) {
                        return
                    }
                    if (checkPinViewModel.pin.length < pinLength) {
                        checkPinViewModel.pin.append(number)
                        pinPreview.next()
                    }
                    if (checkPinViewModel.pin.length == pinLength) {
                        pinPreview.postDelayed({
                            checkPinViewModel.checkPin(checkPinViewModel.pin)
                        }, 200)
                    }
                }

                override fun onBack(longClick: Boolean) {
                    if (checkPinViewModel.pin.isNotEmpty()) {
                        checkPinViewModel.pin.deleteCharAt(checkPinViewModel.pin.length - 1)
                        pinPreview.prev()
                    }
                }

                override fun onFunction() {
                }
            }
            viewFlipper.inAnimation = AnimationUtils.loadAnimation(this@LockScreenActivity, android.R.anim.fade_in)

            pinPreview.onForgotPinClickListener = {
                createForgotPinDialog(recover = false) {
                    startActivity(RestoreWalletFromSeedActivity.createIntent(this@LockScreenActivity, true))
                }.show(this@LockScreenActivity)
            }
        }
    }

    private fun initViewModel() {
        checkPinViewModel.checkPinLiveData.observe(this) {
            when (it.status) {
                Status.ERROR -> {
                    if (pinRetryController.failedAttempt(it.data!!)) {
                        restartService.performRestart(this, true)
                    } else {
                        if (pinRetryController.isLocked) {
                            setLockState(State.LOCKED)
                        } else {
                            setLockState(State.INVALID_PIN)
                        }
                    }
                }
                Status.LOADING -> {
                    setLockState(State.DECRYPTING)
                }
                Status.SUCCESS -> {
                    if (biometricHelper.requiresEnabling) {
                        // Fully SUSPEND auto-logout for the DURATION of the biometric enroll,
                        // not merely clear the "locked" flags. Clearing deviceWasLocked /
                        // keepLockedUntilPinEntered alone is not enough: shouldLogout() also
                        // returns true via (autoLogoutEnabled && logoutTimeExceeded) — when the
                        // system enroll dialog takes focus the app counts as backgrounded, so the
                        // next auto-logout timer tick fires onLogout() -> biometricHelper
                        // .cancelPending() and kills the live BiometricPrompt (ERROR_CANCELED).
                        // turnOffAutoLogout() stops the timer outright so no tick can fire during
                        // enrollment; turnOnAutoLogout() in finally always restores it, even if the
                        // enroll throws. The flag clears stay as belt-and-suspenders (they are
                        // normally cleared in onCorrectPin, which we defer until AFTER enrollment).
                        // onCorrectPin still runs LAST so wallet content is not revealed until
                        // enrollment finishes.
                        autoLogout.deviceWasLocked = false
                        autoLogout.keepLockedUntilPinEntered = false
                        turnOffAutoLogout()
                        lifecycleScope.launch {
                            try {
                                biometricHelper.enableBiometricReminder(this@LockScreenActivity, it.data!!)
                            } finally {
                                turnOnAutoLogout()
                            }
                            onCorrectPin(it.data)
                        }
                    } else {
                        onCorrectPin(it.data!!)
                    }
                }
                else -> {
                    // ignore
                }
            }
        }

        checkPinViewModel.authenticationHealth.observe(this) {
            // DEBUG: updateBreakStatus()
            if (!it.isHealthy && !it.hasFallback) {
                // TODO: show the new dialog about "upgrading PIN"
                // TODO:
                createUpgradePinDialog {
                    createForgotPinDialog(recover = true) {
                        startActivity(RestoreWalletFromSeedActivity.createIntent(this, true))
                    }.show(this)
                }.show(this)
            }
        }
        checkPinViewModel.checkHealth();
    }

    private fun onCorrectPin(pin: String) {
        pinRetryController.clearPinFailPrefs()
        autoLogout.keepLockedUntilPinEntered = false
        autoLogout.deviceWasLocked = false
        autoLogout.maybeStartAutoLogoutTimer()
        isLocked = false
        onLockScreenDeactivated()
        if (shouldShowBackupReminder) {
            val intent = VerifySeedActivity.createIntent(this, pin, false)
            configuration.resetBackupSeedReminderTimer()
            startActivity(intent)
            finish()
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        } else {
            binding.rootViewSwitcher.displayedChild = 1
            syncLockScreenBackCallback()
            _walletLocked.value = false
            // After the content is shown again: a listener may now re-show what the lock dismissed.
            lockScreenBroadcaster.notifyUnlocked()
        }
    }

    private fun setLockState(suggestedState: State) {
        markWalletLocked()
        if (!lockScreenUiReady) return // early finish in onCreate
        binding.lockScreen.apply {
            actionScanToPay.isEnabled = true
            var lockState = suggestedState

            if (lockState == State.USE_DEFAULT) {
                lockState = if (biometricHelper.isEnabled) {
                    State.USE_FINGERPRINT
                } else {
                    log.info("fingerprint was disabled")
                    actionLoginWithFingerprint.isEnabled = false
                    actionLoginWithFingerprint.alpha = 0f
                    State.ENTER_PIN
                }
            }

            log.info("LockState = $lockState")

            when (lockState) {
                State.ENTER_PIN, State.INVALID_PIN -> {
                    if (pinLength != PinPreviewView.DEFAULT_PIN_LENGTH) {
                        pinPreview.mode = PinPreviewView.PinType.CUSTOM
                    }

                    viewFlipper.displayedChild = 0
                    actionTitle.setText(R.string.lock_enter_pin)
                    actionLoginWithPin.isVisible = false
                    actionLoginWithFingerprint.isVisible = true
                    numericKeyboard.isVisible = true

                    if (lockState == State.INVALID_PIN) {
                        checkPinViewModel.pin.clear()
                        pinPreview.shake()
                        pinPreview.postDelayed({
                            pinPreview.clear()
                        }, 200)
                    } else {
                        numericKeyboard.isEnabled = true
                        pinPreview.clear()
                        checkPinViewModel.pin.clear()
                        pinPreview.clearBadPin()
                    }

                    if (pinRetryController.failCount() > 0) {
                        pinPreview.badPin(pinRetryController.getRemainingAttemptsMessage(resources))
                    }

                    if (pinRetryController.remainingAttempts == 1) {
                        val dialog = AdaptiveDialog.create(
                            R.drawable.ic_warning,
                            getString(R.string.wallet_last_attempt),
                            getString(R.string.wallet_last_attempt_message),
                            "",
                            getString(R.string.button_understand)
                        )
                        dialog.isCancelable = false
                        dialog.show(this@LockScreenActivity)
                    }
                }
                State.USE_FINGERPRINT -> {
                    viewFlipper.displayedChild = 1
                    actionTitle.setText(R.string.lock_unlock_with_fingerprint)
                    actionLoginWithPin.visibility = View.VISIBLE
                    actionLoginWithFingerprint.visibility = View.GONE
                    numericKeyboard.visibility = View.GONE

                    showBiometricPrompt()
                }
                State.DECRYPTING -> {
                    viewFlipper.displayedChild = 2
                    numericKeyboard.isEnabled = false
                }
                State.LOCKED -> {
                    viewFlipper.displayedChild = 3
                    checkPinViewModel.pin.clear()
                    pinPreview.clear()
                    temporaryLockCheckHandler.postDelayed(temporaryLockCheckRunnable, temporaryLockCheckInterval)

                    actionTitle.setText(R.string.wallet_lock_wallet_disabled)
                    actionSubtitle.text = pinRetryController.getWalletTemporaryLockedMessage(resources)

                    actionLoginWithPin.visibility = View.GONE
                    actionLoginWithFingerprint.visibility = View.GONE

                    actionScanToPay.isEnabled = false
                    numericKeyboard.visibility = View.GONE
                }
                else -> {
                    // we should never reach this since default means we use
                    // ENTER_PIN or USE_FINGERPRINT
                }
            }
        }

        if (!lockScreenDisplayed) {
            binding.rootViewSwitcher.displayedChild = 0
            syncLockScreenBackCallback()
            // Back to the top, above any callback a screen added while the content showed. A
            // callback with a LifecycleOwner is added at once while STARTED, at the next
            // ON_START while stopped, and not at all once destroyed.
            lockScreenBackCallback.remove()
            onBackPressedDispatcher.addCallback(this, lockScreenBackCallback)
        }
    }

    private fun showBiometricPrompt() {
        log.info("showing fingerprint prompt")
        biometricHelper.getPassword(this@LockScreenActivity, true) { savedPass, error ->
            if (error != null) {
                val exceededMaxAttempts = error is BiometricLockoutException
                log.info("fingerprint scan failure (max attempts: $exceededMaxAttempts): ${error.message}")

                if (error is KeyPermanentlyInvalidatedException) {
                    showFingerprintKeyChangedDialog()
                    binding.lockScreen.actionLoginWithFingerprint.isEnabled = false
                } else {
                    binding.lockScreen.fingerprintView.showError(exceededMaxAttempts)
                }
            } else if (savedPass != null) {
                log.info("fingerprint scan successful")
                binding.lockScreen.fingerprintView.hideError()
                onCorrectPin(savedPass)
            } else {
                log.info("user canceled fingerprint scan")
                setLockState(State.ENTER_PIN)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Never added after an early-finished onCreate; remove() is a no-op then. The lock
        // screen's callback goes with the lifecycle (ON_DESTROY).
        backNavigationCallback.remove()
        temporaryLockCheckHandler.removeCallbacks(temporaryLockCheckRunnable)
        lockScreenDeactivatedListeners.clear()
    }

    private fun showFingerprintKeyChangedDialog() {
        AdaptiveDialog.create(
            R.drawable.ic_warning,
            title = getString(R.string.fingerprint_changed_title),
            message = getString(R.string.fingerprint_changed_message),
            positiveButtonText = getString(android.R.string.ok),
            negativeButtonText = ""
        ).show(this) {
            setLockState(State.ENTER_PIN)
        }
    }

    // Back navigation is intercepted while the lock screen is displayed
    protected open fun handleBackNavigation() {
        if (!lockScreenDisplayed) {
            finish()
        }
    }

    // Called once the lock screen is displayed (lockScreenDisplayed is true): handleWhenResumed
    // reads it when a dialog this dismisses reports no answer, to ask again on unlock.
    private fun handleLockScreenActivated() {
        // Counted here only: an update of a lock screen that is already up (its fingerprint prompt
        // was cancelled, say) is no new lock, and must not refuse a PIN being checked elsewhere.
        autoLogout.countLock()
        markWalletLocked()
        if (this::alertDialog.isInitialized) {
            alertDialog.dismissDialog()
        }
        lockScreenBroadcaster.activatingLockScreen.call()
        dismissDialogsForLockScreen(supportFragmentManager)
        onLockScreenActivated()
    }

    open fun onLockScreenActivated() { }

    open fun onLockScreenDeactivated() {
        lockScreenBroadcaster.deactivatingLockScreen.call()
        lockScreenDeactivatedListeners.forEach {
            it.invoke()
        }
    }

    private fun dismissKeyboard() {
        val inputManager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.windowToken?.let { token ->
            inputManager?.hideSoftInputFromWindow(token, 0)
        }
    }

    /**
     * This screen handles intents delivered to it (onNewIntent), so one that
     * arrives while it waits for the wallet load is kept for the screen
     * created again. False for every screen that never handled them: a
     * checkout must keep the payment that opened it, never adopt a later one.
     */
    protected open val handlesNewIntents: Boolean = false

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // While waiting for the wallet load: the screen created again handles it.
        if (handlesNewIntents) launchWalletLoadWait.onNewIntent(this, intent, ::onIntentReplacedWhileWaiting)
    }

    /** [newer] arrived during the wait for the wallet load, before [replaced] was handled. */
    protected open fun onIntentReplacedWhileWaiting(replaced: Intent, newer: Intent) = Unit

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // While waiting for the wallet load: kept for the screen created again.
        if (launchWalletLoadWait.onRequestPermissionsResult(requestCode, permissions, grantResults)) return
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // While waiting for the wallet load: kept for the screen created again.
        if (launchWalletLoadWait.onActivityResult(requestCode, resultCode, data)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        launchWalletLoadWait.onSaveInstanceState(outState)

        // TransactionTooLargeException is thrown when ActivityThread sends the saved state
        // over binder after onStop(), not here — so it cannot be caught. Instead, measure
        // the bundle before the system parcels it and drop oversized entries. Losing saved
        // state means the activity restarts fresh, which is better than crashing.
        val totalSize = parcelledSizeOf(outState)

        if (totalSize > MAX_SAVED_STATE_SIZE) {
            val sizesByKey = outState.keySet().joinToString { key ->
                @Suppress("DEPRECATION")
                "$key=${parcelledSizeOf(outState.get(key))}"
            }
            log.warn(
                "saved state too large ({} bytes), stripping to avoid TransactionTooLargeException in {}: {}",
                totalSize,
                javaClass.simpleName,
                sizesByKey
            )
            analyticsService.logError(
                IllegalStateException("Saved state too large: $totalSize bytes in ${javaClass.simpleName}"),
                sizesByKey
            )

            // Remove the largest entries until the bundle fits
            outState.keySet().sortedByDescending {
                @Suppress("DEPRECATION")
                parcelledSizeOf(outState.get(it))
            }.forEach { key ->
                if (parcelledSizeOf(outState) <= MAX_SAVED_STATE_SIZE) {
                    return@forEach
                }
                outState.remove(key)
            }
        }
    }

    private fun parcelledSizeOf(value: Any?): Int {
        val parcel = Parcel.obtain()

        return try {
            parcel.writeValue(value)
            parcel.dataSize()
        } catch (e: Exception) {
            log.warn("could not measure saved state entry", e)
            0
        } finally {
            parcel.recycle()
        }
    }

    fun registerLockScreenDeactivated(listener: () -> Unit) {
        lockScreenDeactivatedListeners.add(listener)
    }

    fun unregisterLockScreenDeactivated(listener: () -> Unit) {
        lockScreenDeactivatedListeners.remove(listener)
    }
}

fun Fragment.registerLockScreenDeactivated(listener: () -> Unit) {
    if (activity is LockScreenActivity) {
        (activity as LockScreenActivity).registerLockScreenDeactivated(listener)
    }
}

fun Fragment.unregisterLockScreenDeactivated(listener: () -> Unit) {
    if (activity is LockScreenActivity) {
        (activity as LockScreenActivity).unregisterLockScreenDeactivated(listener)
    }
}
