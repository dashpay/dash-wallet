/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.main

import android.net.Uri
import android.widget.Toast
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.NavigationRes
import androidx.annotation.VisibleForTesting
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.navigation.findNavController
import com.google.common.collect.ImmutableList
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.livedata.SeriousError
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation
import de.schildbach.wallet.service.platform.sdk.ShieldedInviteOverageTopUp
import de.schildbach.wallet.service.platform.work.ShieldedInviteOverageWorker
import de.schildbach.wallet.ui.*
import de.schildbach.wallet.ui.InviteHandlerActivity
import de.schildbach.wallet.ui.dashpay.*
import de.schildbach.wallet.ui.invite.InviteHandler
import de.schildbach.wallet.ui.invite.InviteSendContactRequestDialog
import de.schildbach.wallet.ui.more.connections.ConnectionsFragment
import de.schildbach.wallet.ui.more.connections.ConnectAvailability
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.main.MainActivityExt.checkLowStorageAlert
import de.schildbach.wallet.ui.cutover.CutoverSyncNoticeDialogFragment
import de.schildbach.wallet.ui.cutover.SdkBindPendingDialogFragment
import de.schildbach.wallet.ui.migration.MixedFundsMigrationDialogFragment
import de.schildbach.wallet.ui.migration.MixedFundsMigrationViewModel
import de.schildbach.wallet.ui.main.MainActivityExt.checkTimeSkew
import de.schildbach.wallet.ui.main.MainActivityExt.handleFirebaseAction
import de.schildbach.wallet.ui.main.MainActivityExt.requestDisableBatteryOptimisation
import de.schildbach.wallet.ui.main.MainActivityExt.setupBottomNavigation
import de.schildbach.wallet.ui.main.MainActivityExt.showFiatCurrencyChangeDetectedDialog
import de.schildbach.wallet.ui.main.MainActivityExt.showStaleRatesToast
import de.schildbach.wallet.ui.more.ContactSupportDialogFragment
import de.schildbach.wallet.ui.more.connections.ConnectLink
import de.schildbach.wallet.ui.more.connections.ConnectRequestGate
import de.schildbach.wallet.ui.more.connections.WaitingConnectLink
import de.schildbach.wallet.ui.more.connections.sign.openSignRequest
import de.schildbach.wallet.ui.util.InputParser
import de.schildbach.wallet.ui.widget.UpgradeWalletDisclaimerDialog
import de.schildbach.wallet.util.CrashReporter
import de.schildbach.wallet.util.Nfc
import de.schildbach.wallet.util.StartupBreadcrumbs
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.wallet.DerivationPathFactory
import org.bitcoinj.wallet.WalletEx
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.ui.BaseAlertDialogBuilder
import org.dash.wallet.common.ui.components.ComposeHostFrameLayout
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.util.observe
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.IllegalStateException
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AbstractBindServiceActivity(), ActivityCompat.OnRequestPermissionsResultCallback,
    UpgradeWalletDisclaimerDialog.OnUpgradeConfirmedListener,
    EncryptNewKeyChainDialogFragment.OnNewKeyChainEncryptedListener {
    companion object {
        private val log = LoggerFactory.getLogger(MainActivity::class.java)

        const val EXTRA_RESET_BLOCKCHAIN = "reset_blockchain"
        private const val EXTRA_INVITE = "extra_invite"
        private const val EXTRA_NAVIGATION_DESTINATION = "extra_destination"
        private const val EXTRA_NAVIGATION_ARGS = "extra_destination_args"
        private const val EXTRA_SCANNED_DASH_CONNECT = "extra_scanned_dash_connect"
        private const val EXTRA_CARRIED_DASH_CONNECT = "extra_carried_dash_connect"
        private const val EXTRA_CARRIED_FROM_URL = "extra_carried_from_url"
        private const val STATE_PENDING_DESTINATION = "pending_destination"
        private const val STATE_PENDING_CONNECT_URI = "pending_connect_uri"
        private const val STATE_PENDING_CONNECT_FROM_URL = "pending_connect_from_url"

        fun createIntent(context: Context): Intent {
            return Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_NAVIGATION_DESTINATION, R.id.walletFragment)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        fun createIntent(context: Context, @NavigationRes destination: Int): Intent {
            return Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_NAVIGATION_DESTINATION, destination)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        /**
         * Opens the Connections screen with a DashConnect [uri] this app scanned (the quick scan,
         * made while the wallet may be locked). This activity is not kept unlocked, so the lock
         * screen asks for the PIN before Connections shows anything. Handed over as a scan
         * ([scannedDashConnect]), as the Home "Scan QR" does: no callback is offered, which only
         * a URL an app or browser opened gets. In an extra, not the intent's data: the platform
         * logs an activity start's data URI (Android 10–12), and the code can carry a token.
         */
        fun createDashConnectIntent(context: Context, uri: String): Intent {
            return Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_SCANNED_DASH_CONNECT, uri)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        /**
         * The DashConnect code this app scanned ([createDashConnectIntent]), or null. Only a
         * DashConnect code counts; it opens Connections as a scan, which offers no callback, so
         * another app setting the extra gains nothing over a VIEW link.
         */
        @VisibleForTesting
        fun scannedDashConnect(intent: Intent): String? =
            intent.getStringExtra(EXTRA_SCANNED_DASH_CONNECT)?.takeIf(DashConnectUri::isConnectUri)

        /**
         * Keeps the DashConnect link of [replaced], an intent that was never handled, in [newer]. The
         * first link keeps its place, so a second one in [replaced] is refused.
         */
        internal fun carryDashConnect(replaced: Intent, newer: Intent) {
            val own = ownDashConnect(replaced)
            val carried = takeCarriedDashConnect(replaced)
            if (own != null && carried != null) ConnectRequestGate.refuse()
            val first = carried ?: own ?: return
            newer.putExtra(EXTRA_CARRIED_DASH_CONNECT, first.uri)
            newer.putExtra(EXTRA_CARRIED_FROM_URL, first.openedFromUrl)
        }

        internal fun takeCarriedDashConnect(intent: Intent): ConnectLink? {
            val uri = intent.getStringExtra(EXTRA_CARRIED_DASH_CONNECT)?.takeIf(DashConnectUri::isConnectUri)
            val openedFromUrl = intent.getBooleanExtra(EXTRA_CARRIED_FROM_URL, false)
            intent.removeExtra(EXTRA_CARRIED_DASH_CONNECT)
            intent.removeExtra(EXTRA_CARRIED_FROM_URL)
            return uri?.let { ConnectLink(it, openedFromUrl) }
        }

        private fun ownDashConnect(intent: Intent): ConnectLink? =
            intent.takeIf { it.action == Intent.ACTION_VIEW }?.let { dashConnectLink(it.data) }
                ?.let { ConnectLink(it, openedFromUrl = true) }
                ?: scannedDashConnect(intent)?.let { ConnectLink(it, openedFromUrl = false) }

        /**
         * What a link another app opened hands to DashConnect, or null when it is not one. A `dashpay:` link
         * of no known shape is one from a later version, so it is answered as an unknown verb.
         */
        @VisibleForTesting
        fun dashConnectLink(link: Uri?): String? = when {
            link == null || isInviteLink(link) -> null
            DashConnectUri.isConnectUri(link.toString()) -> link.toString()
            link.scheme.equals("dashpay", ignoreCase = true) -> "dashpay://unknown"
            else -> null
        }

        @VisibleForTesting
        fun isInviteLink(link: Uri?): Boolean =
            link?.scheme.equals("dashpay", ignoreCase = true) && link?.host.equals("invite", ignoreCase = true)

        /** [createIntent] variant passing [args] to the destination as its fragment arguments. */
        fun createIntent(context: Context, @NavigationRes destination: Int, args: Bundle): Intent {
            return createIntent(context, destination).putExtra(EXTRA_NAVIGATION_ARGS, args)
        }

        fun createIntent(context: Context, invite: InvitationLinkData): Intent {
            return Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_NAVIGATION_DESTINATION, R.id.walletFragment)
                putExtra(EXTRA_INVITE, invite)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    private val baseAlertDialogBuilder = BaseAlertDialogBuilder(this)
    val viewModel: MainViewModel by viewModels()
    private val inviteHandlerViewModel: InviteHandlerViewModel by viewModels()
    private val mixedFundsMigrationViewModel: MixedFundsMigrationViewModel by viewModels()
    @Inject
    lateinit var config: Configuration
    @Inject
    lateinit var transparentUsernameCreation: SdkTransparentUsernameCreation
    @Inject
    lateinit var shieldedInviteOverageTopUp: ShieldedInviteOverageTopUp
    private lateinit var binding: ActivityMainBinding
    private var isRestoringBackup = false
    private var showBackupWalletDialog = false
    private var retryCreationIfInProgress = true

    /**
     * The post-upgrade mixed-funds sheet fired while the lock screen was up;
     * shown as soon as it comes down (a sheet rendered under the PIN screen
     * is invisible).
     */
    private var pendingMixedFundsMigration = false

    /** Same lock-screen deferral for the one-time post-upgrade sync explainer. */
    private var pendingCutoverUpgradeNotice = false

    /**
     * Same deferral for the crash report offered at launch. Shown over the PIN screen, its
     * modal sheet covers the keypad and its report is never delivered while locked, so the
     * only way on is to close it. The trace is read (and its file deleted) only when the sheet
     * is shown, so a launch that never unlocks keeps it for the next one.
     */
    private var pendingCrashReport = false

    /**
     * Same deferral for the "SDK setup pending" sheet, and it needs one more
     * than the others do.
     *
     * Its trigger is a StateFlow, not an event: if the blocker arrives while
     * the lock screen is up, or while showOnce refuses on saved fragment state,
     * the collector drops it — and an UNCHANGED StateFlow value never emits
     * again, so nothing retries for the rest of the session. The bind can then
     * stay blocked with no foreground explanation and no retry surface at all.
     */
    private var pendingSdkBindPendingSheet = false
    var composeHostFrameLayout: ComposeHostFrameLayout? = null

    val requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        requestDisableBatteryOptimisation()
    }

    private var timeChangeReceiverRegistered = false

    /**
     * A cold-start destination waiting for its retry ([navigateToDestination]), saved with the
     * state together with its arguments: a screen recreated before the retry opens this one, not
     * the intent the system hands back, which may be an older one.
     */
    private var pendingDestination: RequestedDestination? = null

    /**
     * A DashConnect link or scan whose intent was consumed, still waiting for the cutover read or
     * for the cold-start navigation retry. Saved with this screen's state so a screen recreated
     * meanwhile routes or refuses it ([openConnectionsWhenEnabled]). Nothing replaces it: a later
     * one is refused, and any other intent opens beside it.
     */
    private val waitingConnect = WaitingConnectLink()

    private val timeChangeReceiver = object: BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIME_CHANGED) {
                // Time has changed, handle the change here
                log.info("Time or Time Zone changed")
                lifecycleScope.launch {
                    checkTimeSkew(viewModel, force = true)
                }
            }
        }
    }

    // Runs only with a usable wallet: LockScreenActivity finishes the activity
    // otherwise (a direct launch on a fresh install, a degraded launch, a
    // safe-mode retry still loading) or keeps it waiting for the launch's
    // wallet load, and the callbacks below check skippedWalletSetup for both.
    override fun onCreateWithWallet(savedInstanceState: Bundle?) {
        super.onCreateWithWallet(savedInstanceState)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            // no-op on API 35+, where edge-to-edge is enforced
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            @Suppress("DEPRECATION")
            window.statusBarColor = ContextCompat.getColor(this, R.color.colorPrimary)
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        this.setupBottomNavigation(viewModel)

        // The UI is up — recorded immediately, as evidence in the support
        // report. The launch was already declared COMPLETE at the end of
        // Application.onCreate (see StartupBreadcrumbs.markLaunchComplete);
        // neither this marker nor the delayed one below decides that.
        StartupBreadcrumbs.markMainUiShown()
        // Belt and braces: after SURVIVAL_DELAY_MS on screen, re-clear the
        // crash-loop strike counters. Cheap, and it means a healthy session
        // leaves clean state behind even if the trail file is later lost.
        binding.root.postDelayed(
            { StartupBreadcrumbs.markLaunchSurvived() },
            StartupBreadcrumbs.SURVIVAL_DELAY_MS
        )

        initViewModel()

        // On every creation, not only a fresh one: a screen recreated under the PIN screen
        // still has the trace to offer. Showing the sheet deletes it, so this never offers twice.
        pendingCrashReport = CrashReporter.hasSavedCrashTrace()
        config.touchLastUsed()

        announceRefusedRequests()
        // A link the previous instance consumed but had not yet routed when it was recreated. Before
        // the intent, whose own link came later: the first one keeps its place.
        savedInstanceState?.getString(STATE_PENDING_CONNECT_URI)?.let { uri ->
            openConnectionsWhenEnabled(uri, savedInstanceState.getBoolean(STATE_PENDING_CONNECT_FROM_URL))
        }
        handleIntent(
            intent,
            hasSavedState = savedInstanceState != null,
            // An intent delivered while this screen waited for the wallet load came after its
            // saved state, so it was never handled: handled as on a fresh start.
            deliveredWhileWaiting = intentDeliveredWhileWaiting,
            restoredPending = RequestedDestination.fromBundle(savedInstanceState?.getBundle(STATE_PENDING_DESTINATION))
        )

        // Prevent showing dialog twice or more when activity is recreated (e.g: rotating device, etc)
        if (savedInstanceState == null) {
            // Add BIP44 support and PIN if missing
            upgradeWalletKeyChains(Constants.BIP44_PATH, false)
            upgradeWalletCoinJoin(false)
        }

        // A shielded invite claim whose note exceeded the exit denomination
        // persists a pending OVERAGE record (the remainder must end up on the
        // claimed identity). The worker is normally enqueued right after the
        // claim, but if the app died in between, this launch check is what
        // resumes it — WorkManager KEEP makes the re-enqueue idempotent.
        lifecycleScope.launch {
            try {
                // Retro-fit first: a COMPLETED claim whose overage was never
                // recorded (the S22 gap) gets its record minted from persisted
                // state — one-shot, marker-guarded. Then the normal pending
                // check drains whatever record exists.
                val reconciled = shieldedInviteOverageTopUp.reconcileCompletedClaim()
                if (reconciled || shieldedInviteOverageTopUp.hasPending()) {
                    log.info(
                        "invite overage work found at launch (reconciled={}) — enqueueing its worker",
                        reconciled
                    )
                    ShieldedInviteOverageWorker.enqueue(application)
                }
            } catch (e: Exception) {
                log.warn("pending invite-overage check failed at launch", e)
            }
        }

        viewModel.currencyChangeDetected.observe(
            this
        ) { currencies: Pair<String?, String?> ->
            showFiatCurrencyChangeDetectedDialog(
                viewModel,
                currencies.component1()!!, currencies.component2()!!
            )
        }
        val timeChangedFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        registerReceiver(timeChangeReceiver, timeChangedFilter)
        timeChangeReceiverRegistered = true

        viewModel.rateStale.observe(this) { state ->
            log.info("updateTrigger => rateStale: {}", state)
            showStaleRatesToast()
        }
    }

    override fun onStart() {
        super.onStart()
        if (skippedWalletSetup) return

        if (!lockScreenDisplayed && config.showNotificationsExplainer) {
            explainPushNotifications()
        }
    }

    fun initViewModel() {
        viewModel.isAbleToCreateIdentity.observe(this) {
            // empty observer just to trigger data loading
            // viewModel is shared with some fragments keeping the observer active
            // inside the parent Activity will avoid recreation of relatively complex
            // isAbleToCreateIdentityData LiveData
        }
        viewModel.blockchainIdentity.observe(this) {
            if (it != null) {
                if (retryCreationIfInProgress && it.creationInProgress) {
                    retryCreationIfInProgress = false
                    val usingInvite = it.usingInvite
                    // POST-CUTOVER the SDK executor + RestoreIdentityWorker own
                    // resumption of an in-progress creation. This legacy dashj
                    // retry (CreateIdentityService) must NOT fire then: post-cutover
                    // it throws InsufficientMoney and stamps a spurious error on
                    // the home tile even though the SDK path is completing fine.
                    // Gate it on the COMMITTED cutover (the same signal the create
                    // routing uses). Pre-cutover this is unchanged — the dashj
                    // retry still fires. retryCreationIfInProgress is cleared above
                    // so this never lingers or re-fires.
                    lifecycleScope.launch {
                        // Read strictly (review 4299080469, reopened): an unreadable state is not
                        // "not committed". Unknown skips the legacy retry, which post-cutover would
                        // drive a registered SDK identity through the dashj path; a later start retries.
                        val cutoverCommitted = transparentUsernameCreation.cutoverStateOrUnknown()
                        if (cutoverCommitted == null) {
                            log.warn("cutover state unknown on creation retry; not retrying through dashj")
                            return@launch
                        }
                        if (cutoverCommitted) {
                            log.info(
                                "cutover committed — skipping legacy dashj creation retry; " +
                                    "the SDK executor + RestoreIdentityWorker own resumption"
                            )
                            return@launch
                        }
                        // should this be executed after syncing is finished?
                        if (usingInvite) {
                            startService(CreateIdentityService.createIntentForRetryFromInvite(this@MainActivity, false))
                        } else {
                            startService(CreateIdentityService.createIntentForRetry(this@MainActivity, false))
                        }
                    }
                }
                setupBottomNavigation(viewModel)
            }
        }

        viewModel.showCreateUsernameEvent.observe(this) {
            startActivity(Intent(this@MainActivity, CreateUsernameActivity::class.java))
        }
        viewModel.showMixedFundsMigration.observe(this) {
            if (lockScreenDisplayed) {
                pendingMixedFundsMigration = true
            } else {
                MixedFundsMigrationDialogFragment.showOnce(this)
            }
        }
        viewModel.showCutoverUpgradeNotice.observe(this) {
            if (lockScreenDisplayed) {
                pendingCutoverUpgradeNotice = true
            } else {
                // Same contract as the lock-screen path: a refused showing stays
                // pending rather than being dropped.
                pendingCutoverUpgradeNotice = !CutoverSyncNoticeDialogFragment.showOnce(this)
            }
        }
        // "SDK setup pending": while the SDK wallet bind is blocked, say so
        // every time the user returns to the app (the collector restarts on
        // STARTED, and the StateFlow replays the current blocker), and take
        // the sheet down the moment the bind succeeds.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.sdkBindBlocker.collect { blocker ->
                    if (blocker == null) {
                        pendingSdkBindPendingSheet = false
                        SdkBindPendingDialogFragment.dismissIfShown(this@MainActivity)
                    } else if (lockScreenDisplayed) {
                        pendingSdkBindPendingSheet = true
                    } else {
                        // Clear ONLY on a real showing — showOnce also refuses
                        // while the fragment manager has saved state.
                        pendingSdkBindPendingSheet =
                            !SdkBindPendingDialogFragment.showOnce(this@MainActivity)
                    }
                }
            }
        }

        viewModel.sendContactRequestState.observe(this) { workInfoMap ->
            config.inviter?.also { initInvitationUserId ->
                if (!config.inviterContactRequestSentInfoShown) {
                    workInfoMap[initInvitationUserId]?.apply {
                        if (status == Status.SUCCESS) {
                            log.info("showing successfully sent contact request dialog")
                            showInviteSendContactRequestDialog(initInvitationUserId)
                            config.inviterContactRequestSentInfoShown = true
                        }
                    }
                }
            }
        }

        viewModel.seriousErrorLiveData.observe(this) {
            if (it != null) {
                if (it.data != null && !viewModel.processingSeriousError) {
                    val messageId = when (it.data) {
                        SeriousError.MissingEncryptionIV -> {
                            R.string.serious_error_security_missing_iv
                        }
                        else -> {
                            R.string.serious_error_unknown
                        }
                    }
                    val dialog = AdaptiveDialog.create(
                        R.drawable.ic_error,
                        getString(R.string.serious_error_title),
                        getString(messageId),
                        getString(R.string.button_ok),
                        getString(R.string.button_cancel)
                    )
                    dialog.show(supportFragmentManager, "serious_error_dialog")
                    viewModel.processingSeriousError = true
                }
            }
        }
    }

    private fun showInviteSendContactRequestDialog(initInvitationUserId: String) {
        lifecycleScope.launch {
            viewModel.getProfile(initInvitationUserId)?.let { profile ->
                val dialog = InviteSendContactRequestDialog.newInstance(this@MainActivity, profile)
                dialog.show(this@MainActivity) {
                    // nothing
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (skippedWalletSetup) return // viewModel reads the wallet when created
        turnOnAutoLogout()
        checkTimeSkew(viewModel)
        checkLowStorageAlert()
        checkWalletEncryptionDialog()
        viewModel.detectUserCountry()
        viewModel.startBlockchainService()
        // A showing refused earlier (saved fragment state, or the lock screen)
        // is retried here, where the activity is provably resumed.
        if (pendingCutoverUpgradeNotice && !lockScreenDisplayed) {
            pendingCutoverUpgradeNotice = !CutoverSyncNoticeDialogFragment.showOnce(this)
        }
        if (pendingCrashReport && !lockScreenDisplayed) {
            showPendingCrashReport()
        }
        retrySdkBindPendingSheet()
        // The periodic contact-request poll is scoped to the blockchain service
        // and can stall across service teardown/restart; force a throttled
        // refresh here so returning to the home screen promptly surfaces new
        // contact requests and acceptances without opening the Contacts screen.
        viewModel.refreshContactsOnResume()
    }

    // An intent delivered while this screen waits for the wallet load is
    // handled by the screen created again (LockScreenActivity).
    override val handlesNewIntents: Boolean = true

    override fun onSaveInstanceState(outState: Bundle) {
        // Put before super: LockScreenActivity's saved-state size guard runs there and must
        // measure the arguments too, which an exported launch intent supplies. A screen waiting
        // for the launch's wallet load never set itself up: the state it holds for the screen
        // created again (LaunchWalletLoadWait, put by super) keeps that state's own pending
        // destination.
        if (!skippedWalletSetup) {
            pendingDestination?.let { outState.putBundle(STATE_PENDING_DESTINATION, it.toBundle()) }
            waitingConnect.link?.let {
                outState.putString(STATE_PENDING_CONNECT_URI, it.uri)
                outState.putBoolean(STATE_PENDING_CONNECT_FROM_URL, it.openedFromUrl)
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent ?: return
        if (skippedWalletSetup) return
        // Keep getIntent() in step with what is actually being handled: the
        // activity replays getIntent() when it is recreated, so the extras
        // handleIntent consumes must be consumed from that same instance.
        setIntent(intent)
        // The newer intent is what the user asked for last, whatever it opens (Connections, an
        // invite, its own destination): a destination still waiting for its cold-start retry is
        // dropped, as the retry itself is, so a recreated screen does not reopen it over this.
        pendingDestination = null
        // Not so a DashConnect link that still waits: it is never dropped without a word.
        handleIntent(intent)
    }

    override fun onIntentReplacedWhileWaiting(replaced: Intent, newer: Intent) = carryDashConnect(replaced, newer)

    // BIP44 Wallet Upgrade Dialog Dismissed (Ok button pressed)
    override fun onUpgradeConfirmed() {
        if (isRestoringBackup) {
            checkRestoredWalletEncryptionDialog()
        } else {
            checkWalletEncryptionDialog()
        }
    }

    override fun handleBackNavigation() {
        val navController = findNavController(R.id.nav_host_fragment)
        val action = homeBackAction(
            lockScreenDisplayed,
            supportFragmentManager.backStackEntryCount,
            navCanPop = navController.previousBackStackEntry != null,
            isTaskRoot = isTaskRoot
        )
        when (action) {
            HomeBackAction.IGNORE, HomeBackAction.CONSUME -> Unit
            HomeBackAction.POP_FRAGMENT -> goBack()
            HomeBackAction.POP_NAVIGATION -> navController.popBackStack()
            HomeBackAction.FINISH -> super.handleBackNavigation()
        }
    }

    private fun goBack(goHome: Boolean = false): Boolean {
        if (!goHome && supportFragmentManager.backStackEntryCount > 1) {
            supportFragmentManager.popBackStack()
            return true
        } else if (goHome || supportFragmentManager.backStackEntryCount == 1) {
            supportFragmentManager.popBackStack(null,
                    FragmentManager.POP_BACK_STACK_INCLUSIVE)
            return true
        }
        return false
    }

    override fun onNewKeyChainEncrypted() {
        // TODO: can we remove this?
    }

    /**
     * Only an identity that is actually being created from an invite blocks a
     * new one. Any other stored invite is replaced by [invite] and re-validated,
     * so a wallet that already has a username gets "you already have a
     * username" (and the invite is discarded) rather than "DashPay is currently
     * processing an invite" — which a stale stored invite used to trigger on
     * every link opened afterwards. A claim that stopped on "invite already
     * used" is dead, so it is cleared first and does not block [invite].
     */
    private fun handleInvite(invite: InvitationLinkData) {
        lifecycleScope.launch {
            if (!inviteHandlerViewModel.receiveInvite(invite, false)) {
                InviteHandler(this@MainActivity, viewModel.analytics).showInviteWhileProcessingInviteInProgressDialog()
            }
        }
    }

    /** Says that another request was not taken where no sheet can, once the wallet is unlocked. */
    private fun announceRefusedRequests() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(ConnectRequestGate.isUnsaid, walletLocked) { isUnsaid, locked -> isUnsaid && !locked }
                    .distinctUntilChanged()
                    .filter { it }
                    .collect {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.dash_connect_another_request,
                            Toast.LENGTH_LONG
                        ).show()
                        ConnectRequestGate.onRefusalShown()
                    }
            }
        }
    }

    /**
     * Cutover gate (temporary): before the cutover a DashConnect link or scan opens the wallet and
     * says it is not supported yet. One that cold-starts the app waits briefly for the state; it is
     * kept as [waitingConnect] until it is refused or the Connections screen opened
     * ([navigateToConnections], cold-start retry included), so a screen recreated before then
     * still handles it, and one recreated after does not handle it again. The wait can outlast the
     * screen's foreground, and a navigation while its state is saved is silently dropped, so the
     * Connections screen is opened only once the screen is resumed again (withResumed); if it is
     * destroyed first, the saved link is handled by the recreated one.
     */
    private fun openConnectionsWhenEnabled(uri: String, openedFromUrl: Boolean) {
        // Null when another request waits or is open, which is finished first ([announceRefusedRequests]).
        val pending = waitingConnect.take(uri, openedFromUrl) ?: return
        lifecycleScope.launch {
            val enabled = ConnectAvailability.awaitEnabled()
            if (enabled) {
                // Cancels this coroutine (LifecycleDestroyedException) if destroyed while waiting.
                lifecycle.withResumed {
                    // Read again: it may have closed while this screen was away.
                    if (ConnectAvailability.isEnabled) navigateToConnections(pending) else refuseConnect()
                }
            } else {
                refuseConnect()
            }
        }
    }

    /** Refuses the waiting DashConnect link aloud: the cutover has not happened yet. */
    private fun refuseConnect() {
        waitingConnect.handOver()
        Toast.makeText(this, R.string.dash_connect_link_not_supported_yet, Toast.LENGTH_LONG).show()
    }

    /**
     * Navigates to the Connections screen, or for a `dashpay://sign` request to its own, with a
     * scanned/opened DashConnect URI. On a cold start the nav host is not
     * ready while handleIntent runs from onCreate, so retry once the view hierarchy is laid out
     * and the screen is resumed, with the gate read again ([openConnectionsWhenEnabled]).
     * [pending] stays saved with this screen's state until the navigation succeeded or the retry
     * gave it up, so a screen recreated before then still handles it.
     */
    private fun navigateToConnections(pending: ConnectLink, isRetry: Boolean = false) {
        try {
            val navController = findNavController(R.id.nav_host_fragment)
            if (!waitingConnect.open()) return
            if (!navController.openSignRequest(pending.uri, pending.openedFromUrl)) {
                navController.navigate(
                    R.id.connectionsFragment,
                    bundleOf(
                        ConnectionsFragment.ARG_SCANNED_URI to pending.uri,
                        ConnectionsFragment.ARG_OPENED_FROM_URL to pending.openedFromUrl
                    )
                )
            }
        } catch (e: IllegalStateException) {
            waitingConnect.takeBack(pending)
            if (!isRetry) {
                window.decorView.post {
                    // Not once this screen is destroyed: the recreated one opens the saved link.
                    lifecycleScope.launch {
                        lifecycle.withResumed {
                            if (ConnectAvailability.isEnabled) {
                                navigateToConnections(pending, isRetry = true)
                            } else {
                                refuseConnect()
                            }
                        }
                    }
                }
            } else {
                log.warn("could not navigate to connections for DashConnect uri", e)
                // Given up aloud, so that it does not keep later requests out.
                waitingConnect.handOver()
                Toast.makeText(this, getString(R.string.dash_connect_error, ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Opens [destination], which [intent] asked for ([EXTRA_NAVIGATION_DESTINATION], with
     * [EXTRA_NAVIGATION_ARGS]) or an earlier instance saved ([pendingDestination]). One-shot, as
     * the invite: the intent's extras are removed once it opened, so a destination such as a
     * contact's payment (DashPayUserBottomSheet's Pay) does not open again when this screen is
     * recreated. On a cold start the nav host is not ready while handleIntent runs from onCreate,
     * so it is retried once the view hierarchy is laid out, as [navigateToConnections] is.
     */
    private fun navigateToDestination(intent: Intent, destination: RequestedDestination, isRetry: Boolean = false) {
        try {
            val navController = findNavController(R.id.nav_host_fragment)
            // A retry's included: the destination on show may be for someone else (a restored
            // screen, then a new intent while it waited).
            val shown = requestedDestinationShown(
                navController.currentDestination?.id,
                destination.id,
                destination.args != null
            )
            if (!shown) {
                navController.navigate(destination.id, destination.args)
            }
            intent.removeExtra(EXTRA_NAVIGATION_DESTINATION)
            intent.removeExtra(EXTRA_NAVIGATION_ARGS)
            pendingDestination = null
        } catch (e: IllegalStateException) {
            if (!isRetry) {
                // Saved with this screen's state: if it is recreated before the retry opens the
                // destination, the recreated screen opens it ([handleIntent]).
                pendingDestination = destination
                window.decorView.post {
                    // A newer intent (onNewIntent) replaced this one before the retry ran: it is
                    // what the user asked for last, and its own handling owns pendingDestination,
                    // so this one is dropped.
                    if (intent === getIntent()) navigateToDestination(intent, destination, isRetry = true)
                }
            } else {
                log.warn("could not navigate to the requested destination", e)
            }
        }
    }

    /**
     * [hasSavedState]: this screen is recreated with its saved state (a configuration change, or
     * a restart after the process was stopped). Its navigation stack is restored with it, so
     * a destination the launching intent asked for was already opened and is not opened
     * again: the system can hand back the intent as it was first delivered, extras included.
     * [destinationToOpen] has the exceptions ([deliveredWhileWaiting], [restoredPending]).
     */
    private fun handleIntent(
        intent: Intent,
        hasSavedState: Boolean = false,
        deliveredWhileWaiting: Boolean = false,
        restoredPending: RequestedDestination? = null
    ) {
        val carried = takeCarriedDashConnect(intent)
        if (carried != null && (!hasSavedState || deliveredWhileWaiting)) {
            openConnectionsWhenEnabled(carried.uri, carried.openedFromUrl)
        }
        if (intent.hasExtra(EXTRA_RESET_BLOCKCHAIN)) {
            goBack(true)
            recreate()
            return
        }
        // As for a destination ([destinationToOpen]): a screen recreated with its saved state may be
        // handed back an older intent than the one it handled last, extras and data included. Its
        // DashConnect link was already routed, refused, or replaced by a newer one, which the saved
        // state holds and onCreateWithWallet restores, so it is consumed and left. Except an intent
        // delivered while the screen waited for the wallet load: it was never handled.
        val connectHandledBefore = hasSavedState && !deliveredWhileWaiting
        if (Intent.ACTION_VIEW == intent.action && isInviteLink(intent.data)) {
            // Android compares schemes and hosts by case, so an invite spelled otherwise lands here.
            val invite = intent.data?.buildUpon()?.scheme("dashpay")?.authority("invite")?.build()
            intent.data = null
            if (!connectHandledBefore) {
                startActivity(Intent(Intent.ACTION_VIEW, invite, this, InviteHandlerActivity::class.java))
            }
            return
        }
        if (Intent.ACTION_VIEW == intent.action && dashConnectLink(intent.data) != null) {
            // DashConnect URI (dashpay://connect or dashpay://sign, or a dash-key:/dash-st: code the
            // Connections screen refuses) opened from a scanner or browser. dashpay://invite is routed
            // to InviteHandlerActivity by the manifest and never gets here.
            val uri = checkNotNull(dashConnectLink(intent.data))
            intent.data = null // consume, so recreation doesn't navigate again
            if (!connectHandledBefore) openConnectionsWhenEnabled(uri, openedFromUrl = true)
            return
        }
        if (intent.hasExtra(EXTRA_SCANNED_DASH_CONNECT)) {
            val uri = scannedDashConnect(intent)
            intent.removeExtra(EXTRA_SCANNED_DASH_CONNECT) // consume, as the VIEW path above
            if (uri != null && !connectHandledBefore) openConnectionsWhenEnabled(uri, openedFromUrl = false)
            return
        }
        if (intent.hasExtra(EXTRA_INVITE)) {
            val invite = intent.extras!!.getParcelable<InvitationLinkData>(EXTRA_INVITE)!!
            // Consume the invite so it is handled exactly once. Android
            // redelivers the launching intent every time the task is
            // recreated (relaunch from Recents, process death, config
            // change); without this, an invite the user already dealt with
            // is re-armed on each of those and re-runs validation.
            intent.removeExtra(EXTRA_INVITE)
            handleInvite(invite)
        }
        val requested = if (intent.hasExtra(EXTRA_NAVIGATION_DESTINATION)) {
            RequestedDestination(
                intent.getIntExtra(EXTRA_NAVIGATION_DESTINATION, 0),
                intent.getBundleExtra(EXTRA_NAVIGATION_ARGS)
            )
        } else {
            null
        }
        destinationToOpen(requested, hasSavedState, deliveredWhileWaiting, restoredPending)?.let {
            navigateToDestination(intent, it)
        }
        val action = intent.action
        val extras = intent.extras
        if (NfcAdapter.ACTION_NDEF_DISCOVERED == action) {
            val inputType = intent.type

            val ndefMessage = intent
                .getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)!![0] as NdefMessage
            val input = Nfc.extractMimePayload(Constants.MIMETYPE_TRANSACTION, ndefMessage)
            object : InputParser.BinaryInputParser(inputType, input) {
                override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
                    cannotClassify(inputType)
                }

                override fun error(x: Exception, messageResId: Int, vararg messageArgs: Any) {
                    baseAlertDialogBuilder.message = getString(messageResId, *messageArgs)
                    baseAlertDialogBuilder.neutralText = getString(R.string.button_dismiss)
                    alertDialog = baseAlertDialogBuilder.buildAlertDialog()
                    alertDialog.show()
                }
            }.parse()
        } else if (extras != null && extras.containsKey(MainActivityExt.NOTIFICATION_ACTION_KEY)) {
            handleFirebaseAction(extras)
        }
    }

    private fun showPendingCrashReport() {
        pendingCrashReport = false
        checkAlerts()
    }

    private fun checkAlerts() {
        if (CrashReporter.hasSavedCrashTrace()) {
            val stackTrace = StringBuilder()
            try {
                CrashReporter.appendSavedCrashTrace(stackTrace)
            } catch (x: IOException) {
                log.info("problem appending crash info", x)
            }
            val contactSupportDialog = ContactSupportDialogFragment.newInstance(
                getString(R.string.report_issue_dialog_title_crash),
                getString(R.string.report_issue_dialog_message_crash),
                stackTrace = stackTrace.toString(),
                isCrash = true
            )
            if (!isFinishing) {
                contactSupportDialog.show(this)
            }
        }
    }

    // Normally OnboardingActivity will catch the non-encrypted wallets
    // However, if OnboardingActivity does not catch it, such as after a new wallet is created,
    // then we will catch it here.  This scenario was found during QA tests, but in a build that does
    // not encrypt the wallet.

    private fun checkWalletEncryptionDialog() {
        if (!walletApplication.wallet!!.isEncrypted) {
            log.info("the wallet is not encrypted")
            viewModel.logError(
                Exception("the wallet is not encrypted / OnboardingActivity"),
                "no other details are available without the user submitting a report"
            )
            val dialog = AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.wallet_encryption_error_title),
                getString(R.string.wallet_not_encrypted_error_message),
                getString(R.string.button_cancel),
                getString(R.string.button_ok)
            )
            dialog.isCancelable = false
            dialog.show(this) { reportIssue ->
                if (reportIssue == true) {
                    ContactSupportDialogFragment.newInstance(
                        getString(R.string.report_issue_dialog_title_issue),
                        getString(R.string.report_issue_dialog_message_issue),
                        contextualData = getString(R.string.wallet_not_encrypted_error_message)
                    ).show(this)
                } else {
                    // is there way to try to fix it?
                    // can we encrypt the wallet with the SecurityGuard.Password
                    // for now, lets close the app
                    this@MainActivity.finishAffinity()
                }
            }
        }
    }

    private fun handleEncryptKeysRestoredWallet() {
        EncryptKeysDialogFragment.show(false, supportFragmentManager) { resetBlockchain() }
    }

    private fun resetBlockchain() {
        isRestoringBackup = false
        baseAlertDialogBuilder.title = getString(R.string.restore_wallet_dialog_success)
        baseAlertDialogBuilder.message = getString(R.string.restore_wallet_dialog_success_replay)
        baseAlertDialogBuilder.neutralText = getString(R.string.button_ok)
        baseAlertDialogBuilder.neutralAction = {
            walletApplication.resetBlockchain()
            finish()
        }
        alertDialog = baseAlertDialogBuilder.buildAlertDialog()
        alertDialog.show()
    }

    private fun checkRestoredWalletEncryptionDialog() {
        if (!walletApplication.wallet!!.isEncrypted) {
            handleEncryptKeysRestoredWallet()
        } else {
            resetBlockchain()
        }
    }

    private fun upgradeWalletKeyChains(path: ImmutableList<ChildNumber>, restoreBackup: Boolean) {
        val wallet = walletData.wallet!!
        isRestoringBackup = restoreBackup
        if (!wallet.hasKeyChain(path)) {
            if (wallet.isEncrypted) {
                EncryptNewKeyChainDialogFragment.show(supportFragmentManager, path)
            } else {
                //
                // Upgrade the wallet now
                //
                wallet.addKeyChain(path)
                walletApplication.saveWallet()
                //
                // Tell the user that the wallet is being upgraded (BIP44)
                // and they will have to enter a PIN.
                //
                UpgradeWalletDisclaimerDialog.show(supportFragmentManager, false)
            }
        } else {
            if (restoreBackup) {
                checkRestoredWalletEncryptionDialog()
            } else checkWalletEncryptionDialog()
        }
    }

    private fun upgradeWalletCoinJoin(restoreBackup: Boolean) {
        val wallet = walletData.wallet!!
        isRestoringBackup = restoreBackup
        val coinJoinPath = DerivationPathFactory(Constants.NETWORK_PARAMETERS).coinJoinDerivationPath(0)
        if ((wallet as WalletEx).coinJoin != null && !wallet.coinJoin.hasKeyChain(coinJoinPath)) {
            if (wallet.isEncrypted()) {
                viewModel.addCoinJoinToWallet()
            }
        } else {
            if (restoreBackup) {
                checkRestoredWalletEncryptionDialog()
            } else checkWalletEncryptionDialog()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                goBack()
                return true
            }
            R.id.option_close -> {
                goBack()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        supportFragmentManager.fragments.forEach {
            it.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // The saved link takes the gate again in the recreated screen.
        waitingConnect.handOver()
        if (timeChangeReceiverRegistered) {
            unregisterReceiver(timeChangeReceiver)
        }
    }

    /**
     * Re-drive a "SDK setup pending" sheet whose showing was refused earlier.
     *
     * Re-reads the blocker rather than trusting the flag alone: the bind can
     * heal while the sheet is pending, and the collector that would dismiss it
     * only restarts at STARTED — so without this check a resume could raise a
     * sheet for an already-bound wallet and then take it straight back down.
     */
    private fun retrySdkBindPendingSheet() {
        if (!pendingSdkBindPendingSheet) return
        if (viewModel.sdkBindBlocker.value == null) {
            pendingSdkBindPendingSheet = false
            return
        }
        if (lockScreenDisplayed) return
        pendingSdkBindPendingSheet = !SdkBindPendingDialogFragment.showOnce(this)
    }

    override fun onLockScreenDeactivated() {
        super.onLockScreenDeactivated()
        if (config.showNotificationsExplainer) {
            explainPushNotifications()
        }
        showStaleRatesToast()

        if (pendingCutoverUpgradeNotice) {
            // Clear ONLY on a real showing: showOnce refuses while the fragment
            // manager has saved state, and clearing first lost the one-time
            // explainer outright (2026-09-16 emulator upgrade test).
            pendingCutoverUpgradeNotice = !CutoverSyncNoticeDialogFragment.showOnce(this)
        }

        // Posted: the unlock calls this before it either swaps the content in or leaves for the
        // backup reminder and finishes, and showing the sheet deletes the trace. Left for the
        // next launch if this screen is going away, and for onResume if the app went to the
        // background meanwhile (the sheet would wait for a resume that can lock first).
        if (pendingCrashReport) {
            window.decorView.post {
                if (pendingCrashReport && !isFinishing && !isDestroyed && !lockScreenDisplayed &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    showPendingCrashReport()
                }
            }
        }

        retrySdkBindPendingSheet()

        if (pendingMixedFundsMigration || mixedFundsMigrationViewModel.uiState.value.inProgress) {
            pendingMixedFundsMigration = false
            // Even with a call still running, closed "could not confirm"
            // guidance is not re-presented automatically (the acknowledgement
            // shouldPresentPrompt() honours applies here too).
            lifecycleScope.launch {
                if (mixedFundsMigrationViewModel.shouldRepresentAfterUnlock()) {
                    MixedFundsMigrationDialogFragment.showOnce(this@MainActivity)
                }
            }
        } else {
            // The lock screen may have torn the mixed-funds sheet down before
            // the user chose; if no choice has been recorded yet the ViewModel
            // re-fires the prompt (no-op otherwise).
            viewModel.recheckMixedFundsMigrationPrompt()
        }
    }

    override fun onLockScreenActivated() {
        showStaleRatesToast()
    }

    /**
     * Android 13 - Show system dialog to get notification permission from user, if not granted
     *              ask again with each app upgrade if not granted.  This logic is handled by
     *              {@link #onLockScreenDeactivated} and {@link #onStart}.
     * Android 12 and below - show a explainer dialog once only.
     */
    private fun explainPushNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (configuration.showNotificationsExplainer) {
            AdaptiveDialog.create(
                null,
                getString(R.string.notification_explainer_title),
                getString(R.string.notification_explainer_message),
                "",
                getString(R.string.button_okay)
            ).show(this)
        }
        config.showNotificationsExplainer = false
    }
}
