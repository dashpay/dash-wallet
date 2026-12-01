/*
 * Copyright 2019 Dash Core Group.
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

package de.schildbach.wallet.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.viewpager2.widget.ViewPager2
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.WalletLoadAware
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.ui.backup.RestoreFromFileActivity
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.security.PinRetryController
import de.schildbach.wallet_test.BuildConfig
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.ui.onboarding.SelectSecurityLevelActivity
import de.schildbach.wallet.ui.invite.InviteHandler
import de.schildbach.wallet.ui.more.ContactSupportDialogFragment
import de.schildbach.wallet.ui.onboarding.WelcomePagerAdapter
import de.schildbach.wallet.util.CrashReporter
import de.schildbach.wallet.util.StartupBreadcrumbs
import java.io.IOException
import java.util.function.Consumer
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.ActivityOnboardingBinding
import de.schildbach.wallet_test.databinding.ActivityOnboardingPermLockBinding
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.OnboardingState
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.util.getMainTask
import org.slf4j.LoggerFactory
import javax.inject.Inject

private const val REGULAR_FLOW_TUTORIAL_REQUEST_CODE = 0
const val SET_PIN_REQUEST_CODE = 1
private const val RESTORE_PHRASE_REQUEST_CODE = 2
private const val RESTORE_FILE_REQUEST_CODE = 3
private const val UPGRADE_NONENCRYPTED_FLOW_TUTORIAL_REQUEST_CODE = 4

public enum class OnboardingPath {
    Create,
    RestoreSeed,
    RestoreFile
}

@AndroidEntryPoint
class OnboardingActivity : RestoreFromFileActivity(), WalletLoadAware {

    companion object {
        private const val EXTRA_INVITE = "extra_invite"
        private const val EXTRA_UPGRADE = "upgrade"
        private const val EXTRA_ONBOARDING_PATH = "onboarding_path"
        private val log = LoggerFactory.getLogger(OnboardingActivity::class.java)

        /**
         * Whether the degraded / safe-mode screen has already been shown in
         * THIS process.
         *
         * The safe-mode verdict is taken once, in `Application.onCreate`, which
         * does NOT re-run on a warm start — so re-opening the app while the
         * safe-mode process is still alive used to land straight back on the
         * degraded screen, over and over, until the process happened to die.
         * A re-entry is the signal to retry the skipped load instead.
         */
        private var degradedScreenShownInProcess = false

        @JvmStatic
        @JvmOverloads
        fun createIntent(context: Context, upgrade: Boolean = false): Intent {
            return Intent(context, OnboardingActivity::class.java).apply {
                putExtra(EXTRA_UPGRADE, upgrade)
            }
        }

        // this function removes the previous task which may still be running after an
        // app upgrade
        private fun removePreviousTask(activity: AppCompatActivity) {
            log.info("do we need to remove the previous task")
            val mainTask = activity.getMainTask()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (mainTask.taskInfo.taskId != activity.taskId) {
                    log.info("removing previous task")
                    mainTask.finishAndRemoveTask()
                }
            } else {
                // when installing over 6.6.6 or lower, topActivity is null
                if (mainTask.taskInfo.topActivity?.className != this::class.java.name) {
                    log.info("removing previous task < Android Q")
                    mainTask.finishAndRemoveTask()
                }
            }
        }

        fun createIntent(context: Context, invite: InvitationLinkData): Intent {
            return Intent(context, OnboardingActivity::class.java).apply {
                putExtra(EXTRA_INVITE, invite)
            }
        }
    }

    /** MainActivity and its manifest alias (NFC), as an entry intent's component names them. */
    private val MAIN_ACTIVITY_CLASS_NAMES = setOf(MainActivity::class.java.name, "de.schildbach.wallet.MainActivity")

    private val viewModel by viewModels<OnboardingViewModel>()
    private val inviteHandlerViewModel by viewModels<InviteHandlerViewModel>()
    private lateinit var binding: ActivityOnboardingBinding

    /** Set when this screen routed to the Create / Recover choice (see [routeAwayIfWalletAlreadyInstalled]). */
    private var offeringWalletChoice = false

    /** A safe-mode retry is loading the wallet off the main thread; drives the button's spinner. */
    private var safeModeRetryInProgress by mutableStateOf(false)

    /** The intent of a screen that handed over to this one while the wallet loaded. See [onCreate]. */
    private var pendingEntryIntent: Intent? = null

    /**
     * On the loading screen: the pending entry intent it is waiting to open.
     * Discarded when the user closes the loading screen (Back), so the link
     * does not open on a later, unrelated launch.
     */
    private var loadingEntryIntent: Intent? = null

    /** This screen's callback in the running safe-mode retry; removed in [onDestroy]. */
    private var safeModeRetryCallback: Consumer<Boolean>? = null

    @Inject
    lateinit var walletApplication: WalletApplication
    @Inject
    lateinit var config: Configuration
    @Inject
    lateinit var pinRetryController: PinRetryController

    private val selectWordCountLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && !routeAwayIfWalletAlreadyInstalled()) {
            viewModel.createNewWallet(
                result.data!!.extras!!.getInt(SelectSecurityLevelActivity.EXTRA_WORD_COUNT)
            )
        }
    }

    private val onPageChanged = object : ViewPager2.OnPageChangeCallback() {

    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Decided before super.onCreate, which restores saved fragments that
        // may read the wallet; the loading screen restores none. The injected
        // fields are not set yet here.
        val loading = (application as? WalletApplication)?.isLaunchWalletLoadInProgress == true
        super.onCreate(if (loading) null else savedInstanceState)
        // THE LOADING SCREEN. The launch's wallet load is still running (a
        // large wallet takes seconds to parse): this screen skipped the
        // main-thread wait for it (WalletLoadAware), and so did every screen
        // that handed over to it. Show only the splash (this theme's window
        // background) and stay responsive: Back closes the app instead of
        // queueing behind a blocked main thread, which was an input-dispatch
        // ANR. Everything below reads the wallet, so it runs once the load has
        // finished, either way, in the same screen created again.
        if (loading && walletApplication.isLaunchWalletLoadInProgress) {
            log.info("the wallet is still loading — showing the splash until it has loaded")
            loadingEntryIntent = walletApplication.peekPendingEntryIntent()
            afterLaunchWalletLoad(walletApplication) {
                // Created again with the wallet loaded; the new screen takes
                // the link. loadingEntryIntent stays set until then: a Back
                // that finishes this screen before the recreation still
                // discards it (onDestroy), and recreate() itself is not a
                // finish, so it discards nothing.
                //
                // Only once this screen is in front: the recreated screen
                // routes on at once (startActivity), which must not bring the
                // wallet back over an app the user switched to while it loaded.
                lifecycleScope.launch { withResumed { recreate() } }
            }
            return
        }
        // A screen that handed over to this one while the wallet loaded: its
        // intent opens once the normal flow reaches the wallet. Taken by the
        // first onboarding screen after the load, whichever way it routes, so
        // it never opens later on.
        pendingEntryIntent = walletApplication.takePendingEntryIntent()
        if (pinRetryController.isLockedForever && !walletApplication.isWalletWipeRecoveryRequired) {
            val binding = ActivityOnboardingPermLockBinding.inflate(layoutInflater)
            setContentView(binding.root)
            getStatusBarHeightPx()
            binding.closeApp.setOnClickListener {
                finish()
            }
            binding.wipeWallet.setOnClickListener {
                ResetWalletDialog.newInstance(viewModel.analytics).show(supportFragmentManager, "reset_wallet_dialog")
            }
            return
        }

        binding = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.slogan.setPadding(
            binding.slogan.paddingLeft,
            binding.slogan.paddingTop,
            binding.slogan.paddingRight,
            getStatusBarHeightPx()
        )

        OnboardingState.init(walletApplication.configuration)
        OnboardingState.clear()

        // A Reset Wallet is still destroying data. This screen is where the
        // wipe parks the user the moment they confirm it — before anything is
        // deleted — so none of the routing below applies yet: the wallet file
        // may still be on disk, the wallet object may still be in memory, and
        // both are on their way out. Show the reset and wait for it.
        if (walletApplication.isWipeInProgress) {
            showWipeInProgressScreen()
            return
        }

        // Degraded launch (wallet file exists but no wallet object): either the
        // load itself failed past recovery (e.g. OOM on a very large wallet) or
        // safe mode skipped it after consecutive launch deaths. The ONLY job of
        // this launch is to surface the crash report — never route into
        // onboarding (whose create/restore flows would overwrite the wallet
        // file) and never touch `wallet!!`.
        var degraded = walletApplication.isWalletLoadDegraded ||
            (walletApplication.walletFileExists() && walletApplication.wallet == null)

        // NEVER TRAP THE USER. Safe mode is decided once per PROCESS, in
        // Application.onCreate; a warm start (home + re-open, activity
        // re-creation) does not re-decide it. So a second entry into this
        // screen within the same safe-mode process is not new evidence of
        // anything — it means the user is trying again. Retry the skipped load
        // instead of showing the same dead end.
        // Not under a wipe marker: no load may run there (fullInitialization
        // refuses too), so re-entering is not a reason to try again.
        if (degraded && walletApplication.isSafeModeLaunch && degradedScreenShownInProcess &&
            !walletApplication.isWalletWipeRecoveryRequired
        ) {
            log.warn("safe mode: degraded screen re-entered in the same process — retrying the wallet load")
            // The load runs off the main thread; stay on this screen, showing
            // the retry in progress, until it reports back.
            showDegradedStartupScreen()
            retryNormalStartAfterSafeMode()
            return
        }

        if (degraded) {
            log.warn(
                "degraded startup: walletFileExists={}, walletLoadDegraded={}, safeMode={} — " +
                    "showing the crash-report path",
                walletApplication.walletFileExists(),
                walletApplication.isWalletLoadDegraded,
                walletApplication.isSafeModeLaunch
            )
            showDegradedStartupScreen()
            return
        }

        // TODO: we should decouple the logic from view interactions
        // and move some of this to the viewModel, wrapping it in tests.
        // The viewModel already has some related events
        if (walletApplication.walletFileExists()) {
            if (!walletApplication.wallet!!.isEncrypted) {
                unencryptedFlow()
            } else {
                if (walletApplication.isWalletUpgradedToBIP44) {
                    regularFlow()
                } else {
                    upgradeToBIP44Flow()
                }
            }
        } else {
            if (walletApplication.wallet == null) {
                onboarding()
            } else {
                if (walletApplication.wallet!!.isEncrypted) {
                    walletApplication.fullInitialization()
                    regularFlow()
                } else {
                    onboarding()
                }
            }
        }

        // Welcome Page View
        binding.viewpager.adapter = WelcomePagerAdapter(this)
        binding.pageIndicator.setViewPager2(binding.viewpager)


        binding.viewpager.registerOnPageChangeCallback(onPageChanged)

        // during an upgrade, for some reason the previous screen is still in the recent app list
        // this will find it and close it
        if (intent.extras?.getBoolean(EXTRA_UPGRADE) == true) {
            removePreviousTask(this)
        }
        val invite: InvitationLinkData? = intent?.getParcelableExtra(EXTRA_INVITE)
        lifecycleScope.launch {
            invite?.let {
                log.info("saving invite for later: ${invite?.link}")
                inviteHandlerViewModel.receiveInvite(it, true)
            }
        }

        binding.composeContainer.setContent {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp, 10.dp, 20.dp, 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DashButton(
                    onClick = { createNewWallet() },
                    modifier = Modifier.fillMaxWidth(),
                    text = stringResource(R.string.onboarding_create_wallet),
                    style = Style.FilledWhiteBlue,
                    size = Size.Large
                )
                DashButton(
                    onClick = { recoverWalletFromSeedPhrase() },
                    modifier = Modifier.fillMaxWidth(),
                    text = stringResource(R.string.onboarding_recover_wallet),
                    style = Style.TintedWhite,
                    size = Size.Large
                )
                if (BuildConfig.DEBUG) {
                    DashButton(
                        onClick = { restoreWallet() },
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.onboarding_restore_wallet),
                        style = Style.TintedWhite,
                        size = Size.Large
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // The retry can outlive this screen by minutes (a rotation recreates
        // it mid-load). Don't leave the application holding the destroyed
        // instance: the load carries on, and the recreated screen joins it.
        safeModeRetryCallback?.let { walletApplication.removeSafeModeRetryCallback(it) }
        safeModeRetryCallback = null
        // The user left the loading screen before the wallet loaded: the link
        // that brought them here is cancelled with it. Not when it is created
        // again (not finishing), and not a later link that replaced it.
        if (isFinishing) {
            loadingEntryIntent?.let { walletApplication.discardPendingEntryIntent(it) }
        }
        loadingEntryIntent = null
        // Not set up on the loading screen or the permanent-lock screen.
        if (::binding.isInitialized) {
            binding.viewpager.unregisterOnPageChangeCallback(onPageChanged)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (walletApplication.isLaunchWalletLoadInProgress) {
            // Still the loading screen: it is created again once the wallet
            // has loaded, and handles this intent's invite then.
            intent?.let { setIntent(it) }
            return
        }
        val invite: InvitationLinkData? = intent?.getParcelableExtra(EXTRA_INVITE)
        if (invite != null && inviteHandlerViewModel.pendingInvitation.value != null) {
            // TODO: wrong message
            log.info("handling invite: already processing invite")
            InviteHandler(this, viewModel.analytics).showInviteWhileOnboardingInProgressDialog()
        } else if (invite != null) {
            log.info("saving invite for later: ${invite.link}")
            lifecycleScope.launch {
                inviteHandlerViewModel.receiveInvite(invite, true)
            }
        }
    }

    // This is due to a wallet being created in an invalid way
    // such that the wallet is not encrypted
    private fun unencryptedFlow() {
        log.info("the wallet is not encrypted -- the wallet will be upgraded")
        upgradeUnencryptedWallet()
    }

    private fun upgradeUnencryptedWallet() {
        viewModel.finishUnecryptedWalletUpgradeAction.observe(this) {
            startActivityForResult(
                SetPinActivity.createIntent(application, R.string.set_pin_upgrade_wallet, upgradingWallet = true),
                SET_PIN_REQUEST_CODE
            )
        }
        viewModel.upgradeUnencryptedWallet()
    }

    private fun upgradeToBIP44Flow() {
        // for now do nothing extra, it will be handled in WalletActivity
        regularFlow()
    }

    private fun regularFlow() {
        upgradeOrStartMainActivity()
    }

    private fun upgradeOrStartMainActivity() {
        if (SecurityGuard.isConfiguredQuickCheck()) {
            startMainActivity()
        } else {
            startActivity(AppUpgradeActivity.createIntent(this))
        }
    }

    private fun startMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtras(this@OnboardingActivity.intent.extras ?: Bundle())
        }
        val entry = pendingEntryIntent
        pendingEntryIntent = null
        when {
            entry == null -> startActivity(intent)
            // The home screen itself, started by a link (App Connect, a key
            // import): open it with that link.
            entry.component?.className in MAIN_ACTIVITY_CLASS_NAMES -> startActivity(entry)
            // Another screen (a payment link, a shortcut) opens on top of the
            // home screen, so Back from it lands in the wallet.
            else -> startActivities(arrayOf(intent, entry))
        }
        finish()
    }

    private fun onboarding() {
        offeringWalletChoice = true
        initViewModel()
    }

    /**
     * This screen offers Create / Recover only when it was created with no
     * wallet on disk. It can outlive that: Reset Wallet followed by an invite
     * link stacks several onboarding screens, and the one that finishes the
     * flow leaves the others behind under MainActivity. Resuming one of those
     * later and tapping Create used to install a second wallet over the live
     * one without a reset, keeping the first wallet's identity records and
     * leaving the new SDK wallet without a shielded runtime (MO-975). Before
     * any create or restore, and whenever the screen comes back, a wallet that
     * already exists sends the screen back through its routing instead.
     *
     * @return true if the screen is routing away and the caller must stop
     */
    private fun routeAwayIfWalletAlreadyInstalled(): Boolean {
        if (isFinishing || !walletApplication.hasInstalledWallet()) {
            return false
        }
        if (!isTaskRoot) {
            // The wallet's own screens are underneath (MainActivity is
            // singleTop, so routing to it from here would stack a second one).
            log.info("stale onboarding screen: a wallet already exists — closing it")
            finish()
        } else {
            log.info("stale onboarding screen: a wallet already exists — re-running the onboarding routing")
            // The invite this screen was opened with was persisted when it was
            // created; re-saving it on the recreate would replay it.
            intent.removeExtra(EXTRA_INVITE)
            recreate()
        }
        return true
    }

    override fun onWalletAlreadyInstalled() {
        routeAwayIfWalletAlreadyInstalled()
    }

    override fun onResume() {
        super.onResume()
        if (offeringWalletChoice) {
            routeAwayIfWalletAlreadyInstalled()
        }
    }

    /**
     * The reset's own screen. It replaces the progress dialog that used to sit
     * on the Security screen: that dialog left the whole wallet UI live behind
     * it, so a mid-wipe auto-logout took the user through the lock screen and
     * straight back into a wallet whose file and keys had already been
     * deleted — the "it didn't actually reset" report.
     *
     * No onboarding controls are wired up here, deliberately: creating or
     * restoring a wallet while the previous one is still being torn down would
     * race the teardown.
     */
    private fun showWipeInProgressScreen() {
        log.info("reset in progress — holding onboarding until the wipe finishes")
        binding.composeContainer.setContent {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp, 10.dp, 20.dp, 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator()
                Text(
                    text = stringResource(R.string.reset_wallet_text),
                    textAlign = TextAlign.Center
                )
            }
        }
        lifecycleScope.launch {
            walletApplication.wipeInProgress.first { !it }
            log.info("reset finished — re-running the onboarding routing")
            recreate()
        }
    }

    /**
     * Degraded-launch UI: the wallet could not be (or was deliberately not)
     * loaded. Offers the crash report IMMEDIATELY — the attachments include
     * crash.trace/background.trace, the rolling app logs and the launch
     * breadcrumbs — plus a single Close button. No onboarding CTAs: the
     * create/restore flows would overwrite the existing wallet file.
     */
    private fun showDegradedStartupScreen() {
        // Only the FIRST show pops the report dialog — a retry that fails must
        // not re-open it on top of the screen the user just came back to.
        val firstShow = !degradedScreenShownInProcess
        degradedScreenShownInProcess = true
        // An unfinished or unverified wipe outranks every other recovery
        // action here: see degradedScreenActions.
        val actions = degradedScreenActions(
            wipeRecoveryRequired = walletApplication.isWalletWipeRecoveryRequired,
            safeMode = walletApplication.isSafeModeLaunch,
            recoveryFromSeedNeeded = walletApplication.isWalletRecoveryFromSeedNeeded,
            firstShow = firstShow
        )
        binding.composeContainer.setContent {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp, 10.dp, 20.dp, 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (actions.showWipeRecoveryMessage) {
                    Text(
                        text = stringResource(R.string.wallet_wipe_recovery_required),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (actions.offerSafeModeRetry) {
                    // Safe mode SKIPPED the load — nothing is known to be
                    // broken, so say so and offer the way back in.
                    Text(
                        text = stringResource(R.string.safe_mode_startup_message),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DashButton(
                        onClick = { retryNormalStartAfterSafeMode() },
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.try_again),
                        style = Style.FilledWhiteBlue,
                        size = Size.Large,
                        isEnabled = !safeModeRetryInProgress,
                        isLoading = safeModeRetryInProgress
                    )
                }
                if (actions.offerSeedRecovery) {
                    // Both the primary wallet file AND the key backup are
                    // unusable — say so, and offer the ONLY remaining path.
                    Text(
                        text = stringResource(R.string.wallet_recovery_from_seed_message),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DashButton(
                        onClick = { recoverFromSeedAfterFailedLoad() },
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.onboarding_recover_wallet),
                        style = Style.FilledWhiteBlue,
                        size = Size.Large
                    )
                }
                DashButton(
                    onClick = { showDegradedStartupReportDialog() },
                    modifier = Modifier.fillMaxWidth(),
                    text = stringResource(R.string.report_issue_dialog_report),
                    style = if (actions.reportIsPrimary) Style.FilledWhiteBlue else Style.TintedWhite,
                    size = Size.Large
                )
                DashButton(
                    onClick = { closeAppFromDegradedScreen() },
                    modifier = Modifier.fillMaxWidth(),
                    text = stringResource(R.string.perm_lock_close_app),
                    style = Style.TintedWhite,
                    size = Size.Large
                )
            }
        }
        if (actions.autoShowReport) {
            showDegradedStartupReportDialog()
        }
        // A degraded launch that OPENED is a launch that reached its UI: the
        // safe-mode breaker exists for the app failing to open at all, not for
        // the deliberate recovery screen. (The launch was already declared
        // COMPLETE at the end of Application.onCreate.)
        StartupBreadcrumbs.markMainUiShown("DEGRADED_UI_SHOWN")
    }

    /**
     * The user asked to open the wallet anyway after a safe-mode start (or
     * came back to this screen in the same process). Runs the wallet load that
     * safe mode skipped — the SAME load a normal launch performs, nothing is
     * wiped — and, when it succeeds, re-enters the activity so the normal
     * routing takes over and the safe-mode latch is cleared for good.
     *
     * The load runs off the main thread (see
     * WalletApplication.retryWalletLoadAfterSafeMode): the button shows it is
     * working, and the result arrives on the main thread.
     */
    private fun retryNormalStartAfterSafeMode() {
        if (safeModeRetryInProgress) return
        safeModeRetryInProgress = true
        val callback = Consumer<Boolean> { loaded ->
            safeModeRetryCallback = null
            safeModeRetryInProgress = false
            // Backstop: onDestroy removes this callback, so it should not run
            // for a dead screen.
            if (isFinishing || isDestroyed) return@Consumer
            if (loaded) {
                log.info("safe mode: the retried wallet load SUCCEEDED — continuing into the normal flow")
                degradedScreenShownInProcess = false
                recreate()
            } else {
                log.warn("safe mode: the retried wallet load FAILED — staying on the crash-report screen")
                showDegradedStartupScreen()
            }
        }
        // Set before the call: it may answer inline (nothing to retry, or a
        // failure before the load starts).
        safeModeRetryCallback = callback
        walletApplication.retryWalletLoadAfterSafeMode(callback)
    }

    /**
     * Close from the degraded screen. Finishing the activities alone leaves the
     * PROCESS alive, and with it this launch's safe-mode verdict — the next
     * open would be a warm start straight back onto this screen. Ending the
     * process guarantees the next open is a COLD start that re-evaluates from
     * scratch. Safe by construction: on this screen no wallet is loaded, so
     * there is no state to flush.
     */
    private fun closeAppFromDegradedScreen() {
        log.info("degraded startup: closing — ending the process so the next open starts cold")
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }

    /**
     * The recovery-from-seed path out of a fully failed load (primary wallet
     * AND key backup unusable): preserve whatever is left of the old wallet
     * file aside (NEVER overwrite — the oversize guard may already have
     * renamed it), then run the standard restore-from-seed flow.
     */
    private fun recoverFromSeedAfterFailedLoad() {
        if (walletApplication.isWalletReplacementRefused) {
            // A wipe marker is on disk: renaming the old file or restoring a
            // replacement under it is exactly what must not happen.
            log.warn("degraded startup: restore-from-seed refused — a wallet reset is unfinished or unverified")
            showDegradedStartupScreen()
            return
        }
        log.warn("degraded startup: user chose restore-from-seed; preserving any existing wallet file aside")
        walletApplication.preserveWalletFileForRecovery()
        recoverWalletFromSeedPhrase()
    }

    private fun showDegradedStartupReportDialog() {
        val stackTrace = StringBuilder()
        if (CrashReporter.hasSavedCrashTrace()) {
            try {
                // NOTE: consumes (deletes) cache/crash.trace — from here on the
                // trace lives in the dialog args / outgoing report.
                CrashReporter.appendSavedCrashTrace(stackTrace)
            } catch (x: IOException) {
                log.info("problem appending crash info", x)
            }
        }
        ContactSupportDialogFragment.newInstance(
            getString(R.string.report_issue_dialog_title_crash),
            getString(R.string.report_issue_dialog_message_crash),
            contextualData = StartupBreadcrumbs.reportText(),
            stackTrace = stackTrace.toString().ifEmpty { null },
            isCrash = true
        ).show(this)
    }

    private fun createNewWallet() {
        if (routeAwayIfWalletAlreadyInstalled()) return
        selectWordCountLauncher.launch(
            Intent(this, SelectSecurityLevelActivity::class.java)
        )
    }

    private fun recoverWalletFromSeedPhrase() {
        if (routeAwayIfWalletAlreadyInstalled()) return
        viewModel.logEvent(AnalyticsConstants.Onboarding.RECOVERY)
        walletApplication.initEnvironmentIfNeeded()
        startActivityForResult(Intent(this, RestoreWalletFromSeedActivity::class.java), REQUEST_CODE_RESTORE_WALLET)
    }

    private fun restoreWallet() {
        if (routeAwayIfWalletAlreadyInstalled()) return
        viewModel.logEvent(AnalyticsConstants.Onboarding.RESTORE_FROM_FILE)
        restoreWalletFromFile()
    }

    @SuppressLint("StringFormatInvalid")
    private fun initViewModel() {
        viewModel.showToastAction.observe(this) {
            Toast.makeText(this, it, Toast.LENGTH_LONG).show()
        }

        viewModel.walletReplacementRefusedAction.observe(this) {
            // The wipe guard latched: the degraded screen explains it.
            redirectDegradedWallet(walletApplication)
        }

        viewModel.walletAlreadyInstalledAction.observe(this) {
            routeAwayIfWalletAlreadyInstalled()
        }

        viewModel.finishCreateNewWalletAction.observe(this) {
            startActivityForResult(
                SetPinActivity.createIntent(
                    application,
                    R.string.set_pin_create_new_wallet,
                    onboarding = true,
                    onboardingPath = OnboardingPath.Create
                ),
                SET_PIN_REQUEST_CODE
            )
        }
    }

    private fun getStatusBarHeightPx(): Int {
        var result = 0
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resourceId > 0) {
            result = resources.getDimensionPixelSize(resourceId)
        }
        return result
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REGULAR_FLOW_TUTORIAL_REQUEST_CODE) {
            upgradeOrStartMainActivity()
        } else if (requestCode == UPGRADE_NONENCRYPTED_FLOW_TUTORIAL_REQUEST_CODE) {
            upgradeUnencryptedWallet()
        } else if (
            (requestCode == SET_PIN_REQUEST_CODE || requestCode == RESTORE_PHRASE_REQUEST_CODE) &&
            resultCode == Activity.RESULT_OK
        ) {
            finish()
        }
    }
}

/**
 * Pure rule behind OnboardingActivity's stale-screen check: a wallet is both
 * installed and saved, and no reset is tearing it down. Onboarding never
 * offers Create / Recover in that state (its routing sends it to the wallet),
 * so a screen showing them is left over from before that wallet existed.
 */
internal fun onboardingScreenIsStale(
    walletFileExists: Boolean,
    walletInstalled: Boolean,
    wipeInProgress: Boolean
): Boolean = !wipeInProgress && walletFileExists && walletInstalled
