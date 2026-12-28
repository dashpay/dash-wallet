package de.schildbach.wallet.ui.send

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.biometric.BiometricPrompt
import androidx.datastore.preferences.core.Preferences
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.flags.FragmentGetContextFix
import dagger.hilt.internal.GeneratedComponent
import de.schildbach.wallet.AutoLogout
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.livedata.CheckPinLiveData
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.security.BiometricHelper
import de.schildbach.wallet.security.FingerprintStorage
import de.schildbach.wallet.ui.CheckPinDialog
import de.schildbach.wallet.ui.CheckPinViewModel
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.dashpay.DashPayViewModel
import de.schildbach.wallet.ui.more.tools.ConfirmTopUpDialogFragment
import de.schildbach.wallet.ui.more.tools.ConfirmTopupDialogViewModel
import de.schildbach.wallet.ui.verify.VerifySeedActivity
import de.schildbach.wallet_test.R
import io.mockk.clearAllMocks
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import org.bitcoinj.core.Coin
import org.bitcoinj.core.InsufficientMoneyException
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.data.SecuritySystemStatus
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.ui.PaymentHeaderView
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dialogs.PaymentOutcomeUnknownWarning
import org.dash.wallet.common.ui.enter_amount.AmountView
import org.dash.wallet.common.ui.enter_amount.EnterAmountFragment
import org.dash.wallet.common.ui.enter_amount.EnterAmountViewModel
import org.dash.wallet.common.ui.enter_amount.NumericKeyboardView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.dash.wallet.common.money.Coin as NeutralCoin
import org.dash.wallet.common.R as CommonR
import javax.crypto.Cipher
import kotlin.coroutines.resume

/**
 * How long a PIN entered on the send screen counts: until the session locks, and on a session
 * that is locked already (a quick scan) until the screen is left. Runs the real [SendCoinsFragment]
 * in a real [LockScreenActivity]; both, and the fragments under them, are created without the
 * Hilt graph (as in LockScreenActivityCreateGateTest), with their collaborators set by hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = SendCoinsSessionLockTest.HostApplication::class, sdk = [29], qualifiers = "w411dp-h891dp")
class SendCoinsSessionLockTest {

    /** Answers the one flag every generated Hilt fragment base reads from the application. */
    class HostApplication :
        Application(),
        GeneratedComponent,
        FragmentGetContextFix.FragmentGetContextFixEntryPoint {
        override fun getDisableFragmentGetContextFix(): Set<Boolean> = emptySet()
    }

    /** The send activity, without its navigation graph: hosts [SendCoinsFragment] directly. */
    class HostActivity : LockScreenActivity() {
        lateinit var viewModels: Map<Class<*>, ViewModel>
        override val defaultViewModelProviderFactory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                // androidx's own (BiometricViewModel) is the real one.
                (viewModels[modelClass] ?: ViewModelProvider.NewInstanceFactory().create(modelClass)) as T
        }

        override fun onCreateWithWallet(savedInstanceState: Bundle?) {
            super.onCreateWithWallet(savedInstanceState)
            setContentView(FrameLayout(this).apply { id = CONTAINER_ID })
        }
    }

    /** The real PIN dialog, with the view model its PIN check answers through. */
    class PinDialog(
        override val viewModel: CheckPinViewModel,
        onSuccessOrDismiss: (String?) -> Unit
    ) : CheckPinDialog(onSuccessOrDismiss)

    companion object {
        private const val CONTAINER_ID = 0x7f0f1234
        private const val PIN = "1234"
        private const val ADDRESS = "yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"
    }

    private val lockScreenBroadcaster = LockScreenBroadcaster()
    private val logoutListener = slot<AutoLogout.OnLogoutListener>()
    private var sessionTimedOut = false
    private var autoLogoutEnabled = true
    private var autoLogout = newAutoLogout().apply { keepLockedUntilPinEntered = false }

    /** As in a new process: locked until the PIN is entered. */
    private fun newAutoLogout() = spyk(AutoLogout(mockk(relaxed = true))) {
        every { shouldLogout() } answers { sessionTimedOut }
        every { setOnLogoutListener(capture(logoutListener)) } returns Unit
    }

    /** What the next PIN prompt answers: null is refused. */
    private var pinAnswer = CompletableDeferred<String?>(PIN)
    private val authManager = mockk<AuthenticationManager>(relaxed = true) {
        every { getHealth() } returns SecuritySystemStatus.HEALTHY
        coEvery { authenticate(any(), any<Boolean>()) } coAnswers { pinAnswer.await() }
    }

    /** Prompts with the real PIN dialog from now on, as SecurityFunctions does. */
    private fun promptWithPinDialog(): MutableLiveData<Resource<String>> {
        val pinCheck = CheckPinLiveData(mockk())
        val pinViewModel = mockk<CheckPinViewModel>(relaxed = true) {
            every { checkPinLiveData } returns pinCheck
            every { pin } returns StringBuilder()
            every { pinLength } returns PIN.length
            every { getRemainingAttempts() } returns 3
        }
        coEvery { authManager.authenticate(any(), any<Boolean>()) } coAnswers {
            suspendCancellableCoroutine { continuation ->
                PinDialog(pinViewModel) { continuation.resume(it) }
                    .show(activity.supportFragmentManager, "pin")
            }
        }
        return pinCheck
    }

    private val pinDialogOpen: Boolean
        get() = activity.supportFragmentManager.fragments.any { it is CheckPinDialog }

    private val sendOutcome = MutableStateFlow<SendCoinsViewModel.SendOutcome?>(null)
    private val paymentOutcomeUnknown = MutableStateFlow(false)

    /** The one helper the lock screen and the send screen share. Off unless a test enables it. */
    private var biometricsEnabled = false
    private var pendingPrompt: ((String?, Exception?) -> Unit)? = null
    private val biometricEvents = mutableListOf<String>()
    private val biometrics = mockk<BiometricHelper>(relaxed = true) {
        every { isEnabled } answers { biometricsEnabled }
        every { getPassword(any(), any(), any()) } answers {
            val replaced = pendingPrompt
            biometricEvents += if (secondArg()) "lock screen prompt" else "send prompt"
            pendingPrompt = thirdArg()
            replaced?.invoke(null, null)
        }
        every { cancelPending() } answers {
            pendingPrompt?.let {
                pendingPrompt = null
                biometricEvents += "cancelled"
                it(null, null)
            }
        }
    }

    /** What the screens use: [biometrics], or the real helper ([useRealBiometrics]). */
    private var biometricHelper = biometrics
    private val ciphers = mutableListOf<Cipher>()

    /** The real helper and androidx prompt, without a keystore or a sensor. */
    private fun useRealBiometrics() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(KeyguardManager::class.java)).apply {
            setIsDeviceSecure(true)
            setIsKeyguardSecure(true)
        }
        biometricHelper = spyk(BiometricHelper(context, mockk(relaxed = true))) {
            every { isEnabled } returns true
            every { requiresEnabling } returns false
        }
        ReflectionHelpers.setField(
            BiometricHelper::class.java,
            biometricHelper,
            "fingerprintStorage",
            mockk<FingerprintStorage>(relaxed = true) {
                every { createCipher(any()) } answers { mockk<Cipher>(relaxed = true).also { ciphers += it } }
                every { decipherPassword(any()) } returns PIN
            }
        )
        promptWithBiometrics()
    }

    /** The sensor accepts a finger for the real prompt that was created with [cipher]. */
    private fun acceptFinger(cipher: Cipher) {
        @Suppress("UNCHECKED_CAST")
        val type = Class.forName("androidx.biometric.BiometricViewModel") as Class<ViewModel>
        ReflectionHelpers.callInstanceMethod<Unit>(
            type,
            ViewModelProvider(activity)[type],
            "setAuthenticationResult",
            ClassParameter.from(
                BiometricPrompt.AuthenticationResult::class.java,
                mockk<BiometricPrompt.AuthenticationResult> {
                    every { cryptoObject } returns BiometricPrompt.CryptoObject(cipher)
                }
            )
        )
        idle()
    }

    /** Send's own prompts are biometric from now on. */
    private fun promptWithBiometrics() {
        coEvery { authManager.authenticate(any(), any<Boolean>()) } coAnswers {
            suspendCancellableCoroutine { continuation ->
                biometricHelper.getPassword(activity, false) { pin, _ -> continuation.resume(pin) }
            }
        }
    }

    private fun acceptFinger() {
        val prompt = checkNotNull(pendingPrompt) { "no live prompt" }
        pendingPrompt = null
        prompt(PIN, null)
        idle()
    }

    private val dryRunSuccessful = MutableLiveData(true)
    private val dryRun = SendCoinsViewModel.DryRunResult(
        Coin.CENT,
        mockk(relaxed = true),
        emptyWallet = false,
        feeEstimate = Coin.valueOf(226),
        payee = Any()
    )
    private val sendViewModel = mockk<SendCoinsViewModel>(relaxed = true) {
        every { isBlockchainReplaying } returns MutableLiveData(false)
        every { dryRunSuccessful } returns this@SendCoinsSessionLockTest.dryRunSuccessful
        every { state } returns MutableLiveData(SendCoinsViewModel.State.INPUT)
        every { address } returns MutableLiveData(ADDRESS)
        every { maxOutputAmount } returns MutableLiveData(Coin.COIN)
        every { contactData } returns MutableLiveData()
        every { sendOutcome } returns this@SendCoinsSessionLockTest.sendOutcome
        every { paymentOutcomeUnknown } returns this@SendCoinsSessionLockTest.paymentOutcomeUnknown
        every { biometricHelper } answers { this@SendCoinsSessionLockTest.biometricHelper }
        every { consumeSendOutcome(any()) } answers { this@SendCoinsSessionLockTest.sendOutcome.value = null; true }
        every { dryRunException } returns null
        every { everythingPlausible() } returns true
        every { currentDryRun() } returns dryRun
        every { shouldAdjustAmount() } returns false
        every { isSpendingConfirmationEnabled } returns false
        every { maxBlockedByCatchUp } returns false
        every { isDashToFiatPreferred } returns true
        every { basePaymentIntent } returns PaymentIntent.fromAddress(ADDRESS, null)
        every { submitPayment(any(), any(), any(), any()) } returns true
    }

    /** None unless a test sets one. */
    private val exchangeRate = MutableStateFlow<ExchangeRate?>(null)
    private val exchangeRates = mockk<ExchangeRatesProvider> {
        every { observeExchangeRate(any()) } returns exchangeRate.filterNotNull()
    }
    private val buyCreditsViewModel = mockk<BuyCreditsViewModel>(relaxed = true) {
        every { topUpWorkStatus() } returns MutableLiveData(emptyList())
        every { identityBalance } returns MutableStateFlow(null)
        coEvery { isPaymentStillConfirming() } returns false
        coEvery { canFundTopUp(any(), any()) } returns true
    }
    private var amountState = SavedStateHandle()
    private var enterAmountViewModel = enterAmountViewModelOf(amountState)

    private fun enterAmountViewModelOf(state: SavedStateHandle) = EnterAmountViewModel(
        state,
        exchangeRates,
        mockk(relaxed = true) {
            every { observe(any<Preferences.Key<String>>()) } returns emptyFlow()
        }
    )

    private lateinit var controller: ActivityController<HostActivity>
    private lateinit var activity: HostActivity
    private lateinit var screen: SendCoinsFragment

    /** Every activity a test builds, for [tearDown] to destroy. */
    private val hosts = mutableListOf<ActivityController<HostActivity>>()

    /**
     * A contact send ([quickScan] false) or a quick scan: both keep unlocked and hide the balance.
     * Without [keepUnlocked], a payment link; [attachLate] as when its request is still parsed
     * while the activity starts.
     */
    private fun open(
        quickScan: Boolean,
        keepUnlocked: Boolean = true,
        attachLate: Boolean = false,
        fragment: SendCoinsFragment = SendCoinsFragment()
    ) {
        controller = buildHost(keepUnlocked)
        activity = controller.get()
        controller.create()
        screen = fragment.apply {
            arguments = SendCoinsFragmentArgs(PaymentIntent.fromAddress(ADDRESS, null), quickScan).toBundle()
        }
        if (attachLate) {
            controller.start().resume().visible()
            idle()
        }
        activity.supportFragmentManager.beginTransaction().add(CONTAINER_ID, screen).commitNow()
        if (!attachLate) {
            controller.start().resume().visible()
        }
        enterAmount.setAmount(NeutralCoin.CENT)
        idle()
    }

    /** An activity with the real lock screen, sharing the session (auto-logout) with the others. */
    private fun buildHost(
        keepUnlocked: Boolean,
        remindsOfBackup: Boolean = false
    ): ActivityController<HostActivity> {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = context.packageName
                name = HostActivity::class.java.name
                exported = false
                theme = R.style.My_Theme
            }
        )
        val controller = Robolectric.buildActivity(
            HostActivity::class.java,
            Intent(context, HostActivity::class.java)
                .putExtra(LockScreenActivity.INTENT_EXTRA_KEEP_UNLOCKED, keepUnlocked)
                .putExtra(LockScreenActivity.INTENT_EXTRA_NO_BLOCKCHAIN_SERVICE, true)
        )
        hosts += controller
        val activity = controller.get()
        markHiltInjected(activity)
        activity.walletApplication = mockk(relaxed = true) {
            every { isWalletLoadDegraded } returns false
            every { isLaunchWalletLoadInProgress } returns false
            every { whenLaunchWalletLoadFinishes(any()) } returns false
            every { isWipeInProgress } returns false
            every { observeTotalBalance() } returns emptyFlow()
            every { autoLogout } returns this@SendCoinsSessionLockTest.autoLogout
        }
        activity.walletData = mockk(relaxed = true)
        activity.lockScreenBroadcaster = lockScreenBroadcaster
        activity.configuration = mockk(relaxed = true) {
            every { autoLogoutEnabled } answers { this@SendCoinsSessionLockTest.autoLogoutEnabled }
            every { remindBackupSeed } returns remindsOfBackup
            every { lastBackupSeedReminderMoreThan24hAgo() } returns true
            every { pinLength } returns PIN.length
        }
        activity.restartService = mockk(relaxed = true)
        // PinRetryController's class initializer reads the application's preferences.
        ReflectionHelpers.setStaticField(WalletApplication::class.java, "instance", activity.walletApplication)
        activity.pinRetryController = mockk(relaxed = true)
        activity.biometricHelper = biometricHelper
        activity.packageInfoProvider = mockk(relaxed = true)
        activity.authenticationManager = authManager
        activity.analyticsService = mockk(relaxed = true)
        activity.viewModels = mapOf(
            CheckPinViewModel::class.java to mockk<CheckPinViewModel>(relaxed = true) {
                every { pin } returns StringBuilder()
                every { authenticationHealth } returns emptyFlow()
            },
            SendCoinsViewModel::class.java to sendViewModel,
            EnterAmountViewModel::class.java to enterAmountViewModel,
            DashPayViewModel::class.java to mockk<DashPayViewModel>(relaxed = true)
        )
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentPreAttached(fm: FragmentManager, f: Fragment, context: Context) {
                    markHiltInjected(f)
                    when (f) {
                        is SendCoinsFragment -> {
                            f.authManager = authManager
                            f.lockScreenBroadcaster = lockScreenBroadcaster
                            if (f is BuyCreditsFragment) {
                                ReflectionHelpers.setField(f, "buyCreditsViewModel\$delegate", lazyOf(buyCreditsViewModel))
                            }
                        }
                        is EnterAmountFragment -> f.authManager = authManager
                        is ConfirmTopUpDialogFragment ->
                            ReflectionHelpers.setField(f, "viewModel\$delegate", lazy { confirmTopUpViewModel() })
                    }
                }
            },
            true
        )
        return controller
    }

    /** Every generated Hilt base in the hierarchy skips its inject(). */
    private fun markHiltInjected(target: Any) {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            if (type.simpleName.startsWith("Hilt_")) {
                ReflectionHelpers.setField(type, target, "injected", true)
            }
            type = type.superclass
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private val enterAmount: EnterAmountFragment
        get() = screen.childFragmentManager.findFragmentById(R.id.enter_amount_fragment_placeholder)
            as EnterAmountFragment

    private val balanceRevealed: Boolean
        get() = screen.requireView().findViewById<PaymentHeaderView>(R.id.payment_header).revealBalance

    private val errorShown: String
        get() = enterAmount.requireView().findViewById<TextView>(CommonR.id.error_label).text.toString()

    private val insufficientFunds: String
        get() = activity.getString(R.string.send_coins_error_insufficient_money)

    private val confirmation: DialogFragment?
        get() = activity.supportFragmentManager.fragments.filterIsInstance<ConfirmTransactionDialog>().firstOrNull()

    private fun click(view: View) {
        assertTrue("clickable", view.isEnabled)
        view.performClick()
        idle()
    }

    private fun tapBalanceEye() = click(screen.requireView().findViewById(CommonR.id.hide_button))
    private fun tapSend() = click(enterAmount.requireView().findViewById(CommonR.id.continue_btn))
    private fun tapMax() = click(enterAmount.requireView().findViewById(CommonR.id.max_button))
    private fun tapConfirm() = click(confirmation!!.requireView().findViewById(R.id.confirm_payment))

    private val amountShown: String
        get() = enterAmount.requireView().findViewById<AmountView>(CommonR.id.amount_view).input

    private fun assertAmountCleared() {
        assertEquals(NeutralCoin.ZERO, enterAmountViewModel.amount.value)
        assertEquals(NeutralCoin.ZERO, NeutralCoin.parseCoin(amountShown))
        assertFalse(enterAmount.maxSelected)
    }

    private fun assertAmountIs(amount: NeutralCoin) {
        assertEquals(amount, enterAmountViewModel.amount.value)
        assertEquals(amount, NeutralCoin.parseCoin(amountShown))
    }

    /** The auto-logout timer fires: it calls the last started activity, stopped or not. */
    private fun timerLocks() {
        sessionTimedOut = true
        logoutListener.captured.onLogout(false)
        idle()
    }

    /** The correct PIN on the lock screen of the send activity, or of [on]. */
    private fun unlock(on: LockScreenActivity = activity) {
        sessionTimedOut = false
        ReflectionHelpers.callInstanceMethod<Unit>(
            LockScreenActivity::class.java,
            on,
            "onCorrectPin",
            ClassParameter.from(String::class.java, PIN)
        )
        idle()
    }

    private fun leave() {
        controller.pause().stop()
        idle()
    }

    private fun comeBack() {
        // Not start(): resume() would then start the activity a second time.
        controller.restart().resume()
        idle()
    }

    private fun payingMoreThanTheBalance() {
        every { sendViewModel.dryRunException } returns InsufficientMoneyException(Coin.CENT)
        every { sendViewModel.isCurrentPaymentUnaffordable } returns true
        every { sendViewModel.currentDryRun() } returns null
        dryRunSuccessful.value = false
    }

    private fun assertPinPrompts(count: Int) =
        coVerify(exactly = count) { authManager.authenticate(any(), any<Boolean>()) }

    private fun assertSubmitted(count: Int) =
        verify(exactly = count) { sendViewModel.submitPayment(any(), any(), any(), any()) }

    /**
     * Lets go of every activity a test built. One that stays reachable keeps its themes until the
     * test JVM ends, about 20 MB a test under Robolectric: the 80 tests here left 1.7 GB behind.
     */
    @After
    fun tearDown() {
        // The other windows too, whatever state a test left them in.
        hosts.forEach { it.close() }
        // A destroyed window's recomposer leaves Compose's global snapshot observers only once it has run.
        idle()
        forgetComposeAnimationScales()
        // A mock keeps the arguments of the calls it recorded, and MockK keeps the mock.
        clearAllMocks()
        ReflectionHelpers.setStaticField(WalletApplication::class.java, "instance", null)
    }

    /**
     * Compose keeps an animation scale for each application in a static map. Robolectric makes an
     * application for every test, and each holds the last activity attached to it.
     */
    private fun forgetComposeAnimationScales() {
        val scales = ReflectionHelpers.getStaticField<MutableMap<Context, *>>(
            Class.forName("androidx.compose.ui.platform.WindowRecomposer_androidKt"),
            "animationScale"
        )
        synchronized(scales) { scales.clear() }
    }

    @Test
    fun openedFromTheUnlockedApp_showsTheShortfallAtOnce() {
        payingMoreThanTheBalance()
        open(quickScan = false)

        assertEquals(insufficientFunds, errorShown)
        assertPinPrompts(0)
    }

    @Test
    fun aQuickScan_hidesTheShortfallUntilThePin() {
        payingMoreThanTheBalance()
        open(quickScan = true)
        assertEquals("", errorShown)

        tapSend()

        assertPinPrompts(1)
        assertEquals(insufficientFunds, errorShown)
    }

    @Test
    fun aLockWhileTheScreenIsOpen_endsThePin_alsoOnceUnlockedAgain() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        tapBalanceEye()
        assertTrue(balanceRevealed)
        assertPinPrompts(1)

        timerLocks()
        assertFalse(balanceRevealed)
        unlock()

        assertFalse(balanceRevealed)
        assertEquals("", errorShown)
        tapBalanceEye()
        assertPinPrompts(2)
        assertTrue(balanceRevealed)
        assertEquals(insufficientFunds, errorShown)
    }

    @Test
    fun aLockWhileTheScreenIsStopped_endsThePin_evenIfTheSessionReadsUnlockedOnReturn() {
        open(quickScan = false)
        tapBalanceEye()

        leave()
        timerLocks()
        sessionTimedOut = false
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun aLockAndUnlockOnAnotherScreen_endsThePin() {
        open(quickScan = false)
        tapBalanceEye()

        leave()
        sessionTimedOut = true
        val other = buildHost(keepUnlocked = false).create().start().resume()
        assertTrue(other.get().lockScreenDisplayed)
        unlock(on = other.get())
        other.pause().stop().destroy()
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun aLockTheTimerHasNotReportedYet_endsThePinOnReturn() {
        open(quickScan = false)
        tapBalanceEye()

        leave()
        sessionTimedOut = true // e.g. the device was locked
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun onAnUnlockedSession_thePinStillCountsAfterLeavingAndComingBack() {
        open(quickScan = false)
        tapBalanceEye()

        leave()
        comeBack()

        assertTrue(balanceRevealed)
        tapSend()
        assertPinPrompts(1)
        assertNotNull(confirmation)
    }

    @Test
    fun onAQuickScan_thePinCountsUntilTheScreenIsLeft() {
        open(quickScan = true)
        tapBalanceEye()
        // A dialog or a system prompt over the screen only pauses it.
        controller.pause().resume()
        idle()
        assertTrue(balanceRevealed)

        leave()
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun aConfirmationLeftOpen_asksForThePinAgainBeforeItSends() {
        open(quickScan = true)
        tapSend()
        assertPinPrompts(1)
        leave()
        comeBack()

        tapConfirm()

        assertPinPrompts(2)
        assertSubmitted(1)
    }

    @Test
    fun aConfirmationLeftOpen_sendsNothingWithoutThePin() {
        open(quickScan = true)
        tapSend()
        leave()
        comeBack()
        pinAnswer = CompletableDeferred(null as String?)

        tapConfirm()

        assertPinPrompts(2)
        assertSubmitted(0)
    }

    @Test
    fun aConfirmation_sendsWithoutAnotherPin_whileTheFirstCounts() {
        open(quickScan = true)
        tapSend()

        tapConfirm()

        assertPinPrompts(1)
        assertSubmitted(1)
    }

    @Test
    fun aLock_dismissesTheConfirmation_andSendsNothing() {
        open(quickScan = false)
        tapSend()
        assertNotNull(confirmation)

        timerLocks()
        unlock()

        assertNull(confirmation)
        assertSubmitted(0)
    }

    @Test
    fun aPinStillBeingCheckedWhenTheSessionLocks_doesNotCount() {
        open(quickScan = false)
        pinAnswer = CompletableDeferred()
        tapSend()
        tapMax()
        assertPinPrompts(2)

        timerLocks()
        pinAnswer.complete(PIN)
        idle()
        unlock()

        assertNull(confirmation)
        assertFalse(enterAmount.didAuthorize)
        assertFalse(enterAmount.maxSelected)
        tapSend()
        assertPinPrompts(3)
    }

    /** Opens a prompt with [tap], and its PIN is accepted while the screen is away. */
    private fun pinAcceptedWhileAway(tap: () -> Unit) {
        val pinCheck = promptWithPinDialog()
        tap()
        assertTrue(pinDialogOpen)

        leave()
        pinCheck.value = Resource.success(PIN)
        comeBack()

        assertFalse(pinDialogOpen)
    }

    @Test
    fun onAQuickScan_aPinForTheBalanceAcceptedWhileAway_doesNotCount() {
        payingMoreThanTheBalance()
        open(quickScan = true)

        pinAcceptedWhileAway { tapBalanceEye() }

        assertFalse(balanceRevealed)
        assertEquals("", errorShown)
        tapBalanceEye()
        assertPinPrompts(2)
    }

    @Test
    fun onAQuickScan_aPinForMaxAcceptedWhileAway_doesNotCount() {
        open(quickScan = true)

        pinAcceptedWhileAway { tapMax() }

        assertFalse(enterAmount.didAuthorize)
        assertFalse(enterAmount.maxSelected)
        assertEquals(NeutralCoin.CENT, enterAmountViewModel.amount.value)
    }

    @Test
    fun onAQuickScan_aPinForSendAcceptedWhileAway_doesNotCount() {
        open(quickScan = true)

        pinAcceptedWhileAway { tapSend() }

        assertNull(confirmation)
        tapBalanceEye()
        assertPinPrompts(2)
    }

    @Test
    fun aPinAcceptedWhileAway_doesNotCount_ifTheSessionLockedMeanwhile() {
        open(quickScan = false)
        val pinCheck = promptWithPinDialog()
        tapBalanceEye()

        leave()
        pinCheck.value = Resource.success(PIN)
        sessionTimedOut = true
        comeBack()

        assertFalse(balanceRevealed)
    }

    @Test
    fun aPinEnteredInTheDialog_counts_alsoOnAQuickScanThatWasLeftBefore() {
        open(quickScan = true)
        leave()
        comeBack()
        val pinCheck = promptWithPinDialog()
        tapBalanceEye()

        pinCheck.value = Resource.success(PIN)
        idle()

        assertTrue(balanceRevealed)
        assertFalse(pinDialogOpen)
    }

    @Test
    fun aConfigurationChange_leavesThePinDialogOpen() {
        open(quickScan = true)
        promptWithPinDialog()
        tapBalanceEye()

        ReflectionHelpers.setField(Activity::class.java, activity, "mChangingConfigurations", true)
        leave()

        assertTrue(pinDialogOpen)
    }

    @Test
    fun comingBack_cancelsAPendingBiometricPrompt_butLeavingDoesNot() {
        open(quickScan = true)
        clearMocks(biometrics, answers = false)

        leave()
        verify(exactly = 0) { biometrics.cancelPending() }
        comeBack()

        verify(exactly = 1) { biometrics.cancelPending() }
    }

    @Test
    fun aFailedSendsMessage_staysAfterLeavingAndComingBack() {
        open(quickScan = true)
        sendOutcome.value = SendCoinsViewModel.SendOutcome.Failed(IllegalStateException("failed"), false)
        idle()
        val message = activity.supportFragmentManager.fragments.filterIsInstance<AdaptiveDialog>().single()

        leave()
        comeBack()

        assertTrue(message.isAdded)
        assertTrue(message.requireDialog().isShowing)
    }

    @Test
    fun theOutcomeUnknownWarning_staysAfterLeavingAndComingBack() {
        open(quickScan = true)
        paymentOutcomeUnknown.value = true
        idle()

        leave()
        comeBack()

        val warning = activity.supportFragmentManager
            .findFragmentByTag(PaymentOutcomeUnknownWarning.TAG) as AdaptiveDialog
        assertTrue(warning.requireDialog().isShowing)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun aPaymentLinkOnALockedWallet_leavesTheLockScreensFingerprintPromptAlone() {
        biometricsEnabled = true
        sessionTimedOut = true
        open(quickScan = false, keepUnlocked = false, attachLate = true)
        assertTrue(activity.lockScreenDisplayed)
        assertEquals(listOf("lock screen prompt"), biometricEvents)

        acceptFinger()

        assertFalse(activity.lockScreenDisplayed)
    }

    @Test
    fun aSessionThatLocksOnReturn_cancelsTheSendPrompt_beforeTheLockScreensIsShown() {
        biometricsEnabled = true
        open(quickScan = false, keepUnlocked = false)
        promptWithBiometrics()
        tapSend()

        leave()
        sessionTimedOut = true
        comeBack()

        assertTrue(activity.lockScreenDisplayed)
        assertEquals(listOf("send prompt", "cancelled", "lock screen prompt"), biometricEvents)
        acceptFinger()
        assertFalse(activity.lockScreenDisplayed)
        assertNull(confirmation)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun theLockScreensPrompt_survivesLeavingAndComingBack() {
        biometricsEnabled = true
        open(quickScan = true)
        promptWithBiometrics()
        tapSend()
        timerLocks()
        val whenLocked = listOf("send prompt", "cancelled", "lock screen prompt")
        assertEquals(whenLocked, biometricEvents)

        leave()
        comeBack()

        assertEquals(whenLocked, biometricEvents)
        assertNull(confirmation)
    }

    @Test
    fun onAQuickScan_aFingerAcceptedWhileAway_isCancelledOnReturn() {
        open(quickScan = true)
        promptWithBiometrics()
        tapBalanceEye()

        leave()
        comeBack()

        assertEquals(listOf("send prompt", "cancelled"), biometricEvents)
        assertFalse(balanceRevealed)
    }

    @Test
    fun aSecondLock_whileTheWalletAlreadyReadsLocked_endsThePin() {
        open(quickScan = false)
        timerLocks()
        assertTrue(activity.walletLocked.value)
        enterAmount.didAuthorize = true

        timerLocks()

        assertFalse(enterAmount.didAuthorize)
    }

    @Test
    fun aLockThatEndsBeforeItIsCollected_endsThePin() {
        open(quickScan = false)
        tapBalanceEye()
        leave()

        // In one main-thread turn: the wallet reads unlocked before and after it.
        activity.lifecycleScope.launch {
            logoutListener.captured.onLogout(true)
            controller.restart()
        }
        controller.resume()
        idle()

        assertFalse(activity.walletLocked.value)
        assertFalse(balanceRevealed)
        tapBalanceEye()
        assertPinPrompts(2)
    }

    @Test
    fun anUnlockThatLeavesForTheBackupReminder_endsThePin_onASendScreenBelow() {
        open(quickScan = false)
        tapBalanceEye()
        leave()
        sessionTimedOut = true
        val other = buildHost(keepUnlocked = false, remindsOfBackup = true)
        other.create().start().resume()
        assertTrue(other.get().lockScreenDisplayed)

        unlock(on = other.get())
        assertTrue(other.get().isFinishing)
        assertEquals(
            VerifySeedActivity::class.java.name,
            shadowOf(other.get()).nextStartedActivity?.component?.className
        )
        other.pause().stop().destroy()
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    /** Destroys the screen's view and creates it again, with [whileGone] in between. */
    private fun recreateView(whileGone: () -> Unit = {}) {
        activity.supportFragmentManager.beginTransaction().detach(screen).commitNow()
        assertNull(screen.view)
        whileGone()
        activity.supportFragmentManager.beginTransaction().attach(screen).commitNow()
        idle()
    }

    @Test
    fun anEarlierLock_doesNotEndAPinEnteredAfterIt_whenTheScreenOrItsViewStarts() {
        open(quickScan = false, attachLate = true)
        timerLocks()
        unlock()
        tapBalanceEye()
        assertPinPrompts(1)

        leave()
        comeBack()
        assertTrue(balanceRevealed)
        recreateView()

        tapSend()
        assertPinPrompts(1)
        assertNotNull(confirmation)
    }

    @Test
    fun aLockWhileTheScreenHasNoView_endsThePin() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        tapBalanceEye()

        recreateView {
            timerLocks()
            unlock()
        }

        assertFalse(enterAmount.didAuthorize)
        assertEquals("", errorShown)
        tapBalanceEye()
        assertPinPrompts(2)
    }

    @Test
    fun aQuickScanWithAutoLogoutOff_showsTheShortfallAtOnce_andKeepsThePinOnReturn() {
        autoLogoutEnabled = false
        payingMoreThanTheBalance()
        open(quickScan = true)
        assertEquals(insufficientFunds, errorShown)
        assertFalse(balanceRevealed)
        tapBalanceEye()

        leave()
        comeBack()

        assertTrue(balanceRevealed)
        assertEquals(insufficientFunds, errorShown)
        assertPinPrompts(1)
    }

    /** [otherIsGone]: the last activity to listen for the timer is destroyed when it fires. */
    private fun lockedByTheTimerOnAnotherScreen(otherKeepsUnlocked: Boolean, otherIsGone: Boolean = false) {
        open(quickScan = false)
        tapBalanceEye()
        leave()
        val other = buildHost(otherKeepsUnlocked).create().start().resume()
        assertFalse(other.get().lockScreenDisplayed)
        if (otherIsGone) other.pause().stop().destroy()

        timerLocks()
        // A widget scan: its scanner stops the timer, which resets it.
        sessionTimedOut = false
        if (!otherIsGone) other.pause().stop().destroy()
        assertTrue("before the screen is back", !enterAmount.didAuthorize && !balanceRevealed)
        comeBack()

        assertFalse(balanceRevealed)
        tapSend()
        assertPinPrompts(2)
    }

    @Test
    fun aLockOnAnotherScreen_thenATimerReset_endsThePin() =
        lockedByTheTimerOnAnotherScreen(otherKeepsUnlocked = false)

    @Test
    fun aLockOnAnotherScreenThatKeepsUnlocked_thenATimerReset_endsThePin() =
        lockedByTheTimerOnAnotherScreen(otherKeepsUnlocked = true)

    @Test
    fun aLockWithTheOtherScreenGone_thenATimerReset_endsThePin() =
        lockedByTheTimerOnAnotherScreen(otherKeepsUnlocked = false, otherIsGone = true)

    @Test
    fun anUnlockedOtherScreen_doesNotEndThePin() {
        open(quickScan = false)
        tapBalanceEye()
        leave()
        buildHost(keepUnlocked = false).create().start().resume().pause().stop().destroy()
        comeBack()

        assertTrue(balanceRevealed)
        assertPinPrompts(1)
    }

    @Test
    fun aLock_clearsMax() {
        open(quickScan = false)
        tapMax()
        assertAmountIs(NeutralCoin.COIN)

        timerLocks()
        assertAmountCleared()
        unlock()

        assertAmountCleared()
        verify { sendViewModel.setAmount(Coin.ZERO) }
    }

    @Test
    fun aLockOnAnotherScreen_clearsMax_andClosesItsConfirmation_whileTheScreenIsStopped() {
        open(quickScan = false)
        tapMax()
        tapSend()
        assertNotNull(confirmation)
        leave()
        buildHost(keepUnlocked = false).create().start().resume()

        timerLocks()

        assertAmountCleared()
        assertNull(confirmation)
    }

    @Test
    fun comingBackToAQuickScan_clearsMax_andClosesItsConfirmation() {
        open(quickScan = true)
        tapMax()
        tapSend()
        assertNotNull(confirmation)

        leave()
        comeBack()

        assertAmountCleared()
        assertNull(confirmation)
        verify { sendViewModel.setAmount(Coin.ZERO) }
        assertSubmitted(0)
    }

    @Test
    fun aTypedAmount_staysAfterALockAndAReturn() {
        open(quickScan = true)
        tapBalanceEye()
        timerLocks()
        unlock()
        assertAmountIs(NeutralCoin.CENT)

        leave()
        comeBack()

        assertAmountIs(NeutralCoin.CENT)
    }

    @Test
    fun max_staysOnAnUnlockedSession() {
        open(quickScan = false)
        tapMax()
        tapSend()

        leave()
        comeBack()

        assertAmountIs(NeutralCoin.COIN)
        assertTrue(enterAmount.maxSelected)
        tapConfirm()
        assertSubmitted(1)
    }

    @Test
    fun max_staysAfterALock_whereItAsksForNoPin() {
        open(quickScan = false, keepUnlocked = false)
        tapMax()
        assertPinPrompts(0)

        timerLocks()
        unlock()

        assertAmountIs(NeutralCoin.COIN)
        assertTrue(enterAmount.maxSelected)
    }

    @Test
    fun aLockWhileTheScreenHasNoView_clearsMax() {
        open(quickScan = false)
        tapMax()

        recreateView {
            timerLocks()
            unlock()
        }

        assertAmountCleared()
    }

    /**
     * The system destroys the stopped activity, with [meanwhile] after its state was saved, and
     * restores it after [whileDestroyed], with the amount's view model.
     */
    private fun destroyAndRestore(whileDestroyed: () -> Unit = {}, meanwhile: () -> Unit = {}) {
        val state = Bundle()
        controller.pause().stop().saveInstanceState(state)
        val savedAmount = SavedStateHandle(amountState.keys().associateWith { amountState.get<Any>(it) })
        meanwhile()
        controller.destroy()
        whileDestroyed()
        amountState = savedAmount
        enterAmountViewModel = enterAmountViewModelOf(savedAmount)
        controller = buildHost(keepUnlocked = true)
        activity = controller.get()
        controller.create(state)
        screen = activity.supportFragmentManager.findFragmentById(CONTAINER_ID) as SendCoinsFragment
        controller.start().restoreInstanceState(state).resume().visible()
        idle()
    }

    @Test
    fun aRestoredScreen_doesNotBringMaxBack_norItsConfirmation() {
        open(quickScan = false)
        tapMax()
        tapSend()

        destroyAndRestore()

        assertAmountCleared()
        assertNull(confirmation)
        tapBalanceEye()
        assertPinPrompts(2)
    }

    @Test
    fun aLockAfterTheStateWasSaved_doesNotBringMaxBack() {
        open(quickScan = false)
        tapMax()

        destroyAndRestore {
            timerLocks()
            sessionTimedOut = false
        }

        assertAmountCleared()
    }

    @Test
    fun aRestoredScreen_keepsATypedAmount() {
        open(quickScan = false)
        tapBalanceEye()

        destroyAndRestore()

        assertAmountIs(NeutralCoin.CENT)
        assertFalse(balanceRevealed)
    }

    /** A finger for Send is accepted while the activity is stopped, and then the session locks. */
    private fun lockedWithASendFingerHeld() {
        useRealBiometrics()
        open(quickScan = false, keepUnlocked = false)
        tapSend()
        leave()
        acceptFinger(ciphers.single())
        timerLocks()

        comeBack()

        assertTrue("still locked", activity.lockScreenDisplayed)
        assertNull(confirmation)
        val keyboard = activity.findViewById<View>(R.id.numeric_keyboard)
        assertTrue("the PIN can be entered", keyboard.isShown && keyboard.isEnabled)
    }

    @Test
    fun aFingerForSend_doesNotUnlockTheWallet_thePinDoes() {
        lockedWithASendFingerHeld()

        unlock()

        assertFalse(activity.lockScreenDisplayed)
    }

    @Test
    fun aFingerForSend_doesNotUnlockTheWallet_aFingerForTheLockScreenDoes() {
        lockedWithASendFingerHeld()

        acceptFinger(ciphers.last())

        assertFalse(activity.lockScreenDisplayed)
    }

    @Test
    fun aFingerForSend_doesNotUnlockTheWallet_theFingerprintButtonStillWorks() {
        lockedWithASendFingerHeld()
        val prompts = ciphers.size

        click(activity.findViewById(R.id.action_login_with_fingerprint))
        assertEquals(prompts + 1, ciphers.size)
        acceptFinger(ciphers.last())

        assertFalse(activity.lockScreenDisplayed)
    }

    private fun paste(amount: String) {
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("", amount))
        enterAmount.requireView().findViewById<View>(CommonR.id.input_container).performLongClick()
        idle()
        val menu = ShadowPopupMenu.getLatestPopupMenu().menu
        assertTrue(menu.performIdentifierAction(CommonR.id.paste_menu_item, 0))
        idle()
    }

    @Test
    fun anAmountPastedOverMax_staysAfterALock() {
        open(quickScan = false)
        tapMax()
        paste("0.25")

        timerLocks()
        unlock()

        assertAmountIs(NeutralCoin.parseCoin("0.25"))
    }

    @Test
    fun anAmountPastedOverMax_staysInARestoredScreen() {
        open(quickScan = false)
        tapMax()
        paste("0.25")

        destroyAndRestore()

        assertAmountIs(NeutralCoin.parseCoin("0.25"))
    }

    @Test
    fun anAmountPastedOverMax_countsAsTyped_alsoIfItIsTheSame() {
        open(quickScan = false)
        tapMax()
        paste("1")

        timerLocks()
        unlock()

        assertAmountIs(NeutralCoin.COIN)
    }

    @Test
    fun anAmountPastedOverMax_canBeEditedWithTheKeyboard() {
        open(quickScan = false)
        tapMax()
        val keyboard = enterAmount.requireView().findViewById<NumericKeyboardView>(CommonR.id.keyboard_view)
        keyboard.onKeyboardActionListener?.onNumber(5)
        assertAmountIs(NeutralCoin.COIN)

        paste("0.2")
        keyboard.onKeyboardActionListener?.onNumber(5)

        assertAmountIs(NeutralCoin.parseCoin("0.25"))
    }

    @Test
    fun maxAfterAPaste_isClearedByALock() {
        open(quickScan = false)
        paste("0.25")
        tapMax()

        timerLocks()

        assertAmountCleared()
    }

    /** Another wallet window beside the send screen, both resumed; the timer calls this one now. */
    private fun openOtherWindow(): HostActivity =
        buildHost(keepUnlocked = false).create().start().resume().visible().get().also { idle() }

    /** The wallet locks in [other] while a PIN asked for by [tap] is checked, and is unlocked there. */
    private fun lockedInOtherWindowDuringThePin(other: HostActivity, tap: () -> Unit) {
        pinAnswer = CompletableDeferred()
        tap()
        timerLocks()
        assertTrue(other.lockScreenDisplayed)
        assertFalse("not covered here", activity.lockScreenDisplayed)
        pinAnswer.complete(PIN)
        idle()
        unlock(on = other)
    }

    @Test
    fun aPinForSend_doesNotCount_ifTheWalletLocksInAnotherWindowMeanwhile() {
        open(quickScan = false)
        lockedInOtherWindowDuringThePin(openOtherWindow()) { tapSend() }

        assertNull(confirmation)
        tapSend()
        assertPinPrompts(2)
        assertNotNull(confirmation)
        tapConfirm()
        assertPinPrompts(2)
        assertSubmitted(1)
    }

    @Test
    fun aPinForTheBalance_doesNotCount_ifTheWalletLocksInAnotherWindowMeanwhile() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        lockedInOtherWindowDuringThePin(openOtherWindow()) { tapBalanceEye() }

        assertFalse(balanceRevealed)
        assertEquals("", errorShown)
        tapBalanceEye()
        assertPinPrompts(2)
        assertTrue(balanceRevealed)
        assertEquals(insufficientFunds, errorShown)
    }

    @Test
    fun aPinForMax_doesNotCount_ifTheWalletLocksInAnotherWindowMeanwhile() {
        open(quickScan = false)
        lockedInOtherWindowDuringThePin(openOtherWindow()) { tapMax() }

        assertFalse(enterAmount.didAuthorize)
        assertFalse(enterAmount.maxSelected)
        assertAmountIs(NeutralCoin.CENT)
        tapMax()
        assertPinPrompts(2)
        assertAmountIs(NeutralCoin.COIN)
    }

    @Test
    fun aPinAfterConfirm_doesNotCount_ifTheWalletLocksInAnotherWindowMeanwhile() {
        open(quickScan = false)
        tapSend()
        val other = openOtherWindow()
        timerLocks()
        unlock(on = other)
        assertNotNull(confirmation)

        lockedInOtherWindowDuringThePin(other) { tapConfirm() }

        assertPinPrompts(2)
        assertSubmitted(0)
        tapSend()
        tapConfirm()
        assertPinPrompts(3)
        assertSubmitted(1)
    }

    @Test
    fun aFinger_counts_overTheSystemsPrompt() {
        biometricsEnabled = true
        open(quickScan = false)
        promptWithBiometrics()
        tapBalanceEye()
        controller.pause()
        idle()

        acceptFinger()
        controller.resume()
        idle()

        assertTrue(balanceRevealed)
        tapSend()
        assertPinPrompts(1)
        assertNotNull(confirmation)
    }

    @Test
    fun aFingerForSend_counts_thoughItsPromptReplacesTheLockScreensInAnotherWindow() {
        biometricsEnabled = true
        open(quickScan = true)
        sessionTimedOut = true
        val other = openOtherWindow()
        assertTrue(other.lockScreenDisplayed)
        promptWithBiometrics()

        tapSend()
        assertEquals(listOf("lock screen prompt", "send prompt"), biometricEvents)
        acceptFinger()

        assertNotNull(confirmation)
        assertPinPrompts(1)
    }

    @Test
    fun aLockWhileTheScreenIsDestroyed_hidesTheShortfall() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        assertEquals(insufficientFunds, errorShown)

        destroyAndRestore(whileDestroyed = {
            timerLocks()
            sessionTimedOut = false
        })

        assertEquals("", errorShown)
        tapBalanceEye()
        assertPinPrompts(1)
        assertEquals(insufficientFunds, errorShown)
    }

    @Test
    fun aRestoredScreen_keepsShowingTheShortfall_withoutALock() {
        payingMoreThanTheBalance()
        open(quickScan = false)

        destroyAndRestore()

        assertEquals(insufficientFunds, errorShown)
        assertPinPrompts(0)
    }

    @Test
    fun aRotation_keepsAnEarlierLock_andAddsNone() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        timerLocks()
        unlock()
        assertEquals("", errorShown)

        destroyAndRestore()
        assertEquals("", errorShown)

        tapBalanceEye()
        assertPinPrompts(1)
        assertEquals(insufficientFunds, errorShown)
    }

    @Test
    fun inANewProcess_withTheSameLockCount_theLockedSessionHidesTheShortfall() {
        payingMoreThanTheBalance()
        open(quickScan = false)
        val savedCount = autoLogout.lockCount.value

        destroyAndRestore(whileDestroyed = {
            autoLogout = newAutoLogout().apply { every { lockCount } returns MutableStateFlow(savedCount) }
        })

        assertEquals("", errorShown)
    }

    /** One lock, and its unlock, before the send screen is opened or restored. */
    private fun startAndUnlockOtherWindow() {
        sessionTimedOut = true
        val other = openOtherWindow()
        assertTrue(other.lockScreenDisplayed)
        unlock(on = other)
        autoLogout.keepLockedUntilPinEntered = false
    }

    @Test
    fun inANewProcess_unlockedAfterAsManyLocks_theShortfallIsHidden() {
        payingMoreThanTheBalance()
        startAndUnlockOtherWindow()
        open(quickScan = false)
        assertEquals(insufficientFunds, errorShown)

        destroyAndRestore(whileDestroyed = {
            autoLogout = newAutoLogout()
            startAndUnlockOtherWindow()
        })

        assertFalse(activity.isWalletLockedNow)
        assertEquals("", errorShown)
    }

    @Test
    fun inANewProcess_withAutoLogoutOff_theShortfallIsHiddenUntilThePin() {
        autoLogoutEnabled = false
        payingMoreThanTheBalance()
        open(quickScan = false)

        destroyAndRestore(whileDestroyed = { autoLogout = newAutoLogout() })

        assertEquals("", errorShown)
        tapSend()
        assertPinPrompts(1)
        assertEquals(insufficientFunds, errorShown)
    }

    private fun confirmTopUpViewModel() = ConfirmTopupDialogViewModel(
        mockk(relaxed = true),
        exchangeRates,
        // Read from disk in the app: the dialog has its amount before the first rate.
        mockk(relaxed = true) {
            every { observe(any<Preferences.Key<String>>()) } returns flowOf("USD").onStart { yield() }
        }
    )

    /** Buy Credits with 0.01 DASH entered as 1.00 in fiat, so each new rate changes the amount. */
    private fun openBuyCredits(keepUnlocked: Boolean = false) = openInFiat(BuyCreditsFragment(), keepUnlocked)

    private fun openInFiat(fragment: SendCoinsFragment, keepUnlocked: Boolean = false) {
        var current = Coin.ZERO
        every { sendViewModel.setAmount(any()) } answers { current = firstArg() }
        every { sendViewModel.currentAmount } answers { current }
        exchangeRate.value = ExchangeRate("USD", "100")
        open(quickScan = false, keepUnlocked = keepUnlocked, fragment = fragment)
        amountView.dashToFiat = false
        idle()
        assertAmountEnteredIs("0.01")
    }

    private val amountView: AmountView
        get() = enterAmount.requireView().findViewById(CommonR.id.amount_view)

    private fun assertAmountEnteredIs(dash: String) =
        assertEquals(NeutralCoin.parseCoin(dash), enterAmountViewModel.amount.value)

    /** The rate halves: what was entered in fiat is twice the DASH. */
    private fun dashGetsCheaper() {
        exchangeRate.value = ExchangeRate("USD", "50")
        idle()
        assertAmountEnteredIs("0.02")
    }

    private val topUpDialog: ConfirmTopUpDialogFragment
        get() = activity.supportFragmentManager.fragments.filterIsInstance<ConfirmTopUpDialogFragment>().single()

    private val topUpShown: String
        get() = topUpDialog.requireView().findViewById<TextView>(R.id.dash_amount_view).text.toString()

    private fun tapConfirmTopUp() = click(topUpDialog.requireView().findViewById(R.id.confirm_btn))

    private fun assertBought(amount: Coin, isMax: Boolean) {
        coVerify(exactly = 1) { buyCreditsViewModel.canFundTopUp(any(), any()) }
        coVerify(exactly = 1) { buyCreditsViewModel.canFundTopUp(amount.value, isMax) }
        verify(exactly = 1) { buyCreditsViewModel.startTopUp(any(), any()) }
        verify(exactly = 1) { buyCreditsViewModel.startTopUp(amount.value, isMax) }
    }

    @Test
    fun buyCredits_buysTheAmountShown() {
        openBuyCredits()
        tapSend()
        assertEquals("0.01", topUpShown)

        tapConfirmTopUp()

        assertPinPrompts(1)
        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun buyCredits_buysTheAmountShown_ifTheRateChangesDuringThePinAfterConfirm() {
        openBuyCredits()
        tapSend()
        val other = openOtherWindow()
        timerLocks()
        unlock(on = other)
        pinAnswer = CompletableDeferred()
        tapConfirmTopUp()
        assertPinPrompts(2)
        verify(exactly = 0) { buyCreditsViewModel.startTopUp(any(), any()) }

        dashGetsCheaper()
        pinAnswer.complete(PIN)
        idle()

        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun buyCredits_buysTheAmountShown_ifTheRateChangesWhileTheDialogIsOpen() {
        openBuyCredits()
        tapSend()

        dashGetsCheaper()
        assertEquals("0.01", topUpShown)
        tapConfirmTopUp()

        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun buyCredits_buysTheAmountShown_ifTheRateChangesBeforeTheDialogIsUp() {
        openBuyCredits()
        // The dialog is created on a later main-thread turn than the tap.
        enterAmount.requireView().findViewById<View>(CommonR.id.continue_btn).performClick()
        assertTrue(activity.supportFragmentManager.fragments.none { it is ConfirmTopUpDialogFragment })
        amountView.exchangeRate = org.dash.wallet.common.money.ExchangeRate(
            NeutralCoin.COIN,
            ExchangeRate("USD", "50").fiat
        )
        assertAmountEnteredIs("0.02")
        idle()

        assertEquals("0.01", topUpShown)
        tapConfirmTopUp()

        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun buyCredits_buysTheMaxShown_ifALockClearsIt() {
        // Buy Credits asks for no PIN on Max today; keepUnlocked makes it.
        openBuyCredits(keepUnlocked = true)
        tapMax()
        tapSend()
        assertEquals("1.00", topUpShown)
        val other = openOtherWindow()
        timerLocks()
        unlock(on = other)
        assertAmountCleared()

        tapConfirmTopUp()

        assertBought(Coin.COIN, isMax = true)
    }

    @Test
    fun buyCredits_staysAFixedAmount_ifTheBalanceFallsToItWhileTheDialogIsOpen() {
        openBuyCredits()
        tapSend()

        (sendViewModel.maxOutputAmount as MutableLiveData).value = Coin.CENT
        idle()
        tapConfirmTopUp()

        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun buyCredits_buysNothing_withoutThePinAfterConfirm() {
        openBuyCredits()
        tapSend()
        val other = openOtherWindow()
        timerLocks()
        unlock(on = other)
        pinAnswer = CompletableDeferred(null as String?)

        tapConfirmTopUp()

        assertPinPrompts(2)
        verify(exactly = 0) { buyCreditsViewModel.startTopUp(any(), any()) }
    }

    @Test
    fun buyCredits_buysNothing_fromARestoredDialog() {
        openBuyCredits()
        tapSend()

        destroyAndRestore()
        tapConfirmTopUp()

        verify(exactly = 0) { buyCreditsViewModel.startTopUp(any(), any()) }
    }

    /**
     * Opens [fragment] with a biometric limit of 0.015 DASH and confirms an amount above or below
     * it ([confirmedAbove]), with the amount entered on side [liveAbove] of the limit when the PIN
     * is asked for again after Confirm. Returns for both prompts, Send's and that one, whether
     * only the PIN was accepted.
     */
    private fun promptsWithTheLimit(
        fragment: SendCoinsFragment,
        confirmedAbove: Boolean,
        liveAbove: Boolean
    ): List<Boolean> {
        val pinOnly = mutableListOf<Boolean>()
        coEvery { authManager.authenticate(any(), any<Boolean>()) } coAnswers {
            pinOnly += secondArg<Boolean>()
            PIN
        }
        // The real rule.
        ReflectionHelpers.setField(
            SendCoinsViewModel::class.java,
            sendViewModel,
            "configuration",
            mockk<Configuration> { every { biometricLimit } returns 0.015f }
        )
        every { sendViewModel.allowBiometric(any()) } answers { callOriginal() }
        fun enter(above: Boolean) {
            exchangeRate.value = ExchangeRate("USD", if (above) "50" else "100")
            idle()
            assertAmountEnteredIs(if (above) "0.02" else "0.01")
        }
        openInFiat(fragment)
        every { sendViewModel.currentDryRun() } answers {
            SendCoinsViewModel.DryRunResult(
                sendViewModel.currentAmount,
                mockk(relaxed = true),
                emptyWallet = false,
                feeEstimate = Coin.valueOf(226),
                payee = ADDRESS
            )
        }
        enter(confirmedAbove)
        tapSend()
        val other = openOtherWindow()
        timerLocks()
        unlock(on = other)
        enter(liveAbove)

        if (fragment is BuyCreditsFragment) tapConfirmTopUp() else tapConfirm()
        return pinOnly
    }

    @Test
    fun buyCredits_asksForThePinOnly_ifTheConfirmedAmountNeedsIt_thoughTheLiveOneDoesNot() {
        val prompts = promptsWithTheLimit(BuyCreditsFragment(), confirmedAbove = true, liveAbove = false)

        assertEquals(listOf(true, true), prompts)
        assertBought(Coin.valueOf(2_000_000), isMax = false)
    }

    @Test
    fun buyCredits_allowsBiometrics_ifTheConfirmedAmountDoes_thoughTheLiveOneDoesNot() {
        val prompts = promptsWithTheLimit(BuyCreditsFragment(), confirmedAbove = false, liveAbove = true)

        assertEquals(listOf(false, false), prompts)
        assertBought(Coin.CENT, isMax = false)
    }

    @Test
    fun send_asksForThePinOnly_ifTheConfirmedAmountNeedsIt_thoughTheLiveOneDoesNot() =
        assertEquals(
            listOf(true, true),
            promptsWithTheLimit(SendCoinsFragment(), confirmedAbove = true, liveAbove = false)
        )

    @Test
    fun send_allowsBiometrics_ifTheConfirmedAmountDoes_thoughTheLiveOneDoesNot() =
        assertEquals(
            listOf(false, false),
            promptsWithTheLimit(SendCoinsFragment(), confirmedAbove = false, liveAbove = true)
        )

    @Test
    fun send_asksForThePinOnly_aboveTheLimit() =
        assertEquals(
            listOf(true, true),
            promptsWithTheLimit(SendCoinsFragment(), confirmedAbove = true, liveAbove = true)
        )

    @Test
    fun send_allowsBiometrics_belowTheLimit() =
        assertEquals(
            listOf(false, false),
            promptsWithTheLimit(SendCoinsFragment(), confirmedAbove = false, liveAbove = false)
        )
}
