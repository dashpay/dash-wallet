/*
 * Copyright 2011-2024 the original author or authors.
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
@file:OptIn(FlowPreview::class)
package de.schildbach.wallet.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.common.base.Stopwatch
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.AppForegroundMonitor
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.WalletApplicationExt.clearDatabasesForRecoveryReset
import de.schildbach.wallet.WalletApplicationExt.clearDatabasesForRescan
import de.schildbach.wallet.WalletApplicationExt
import de.schildbach.wallet.WalletApplicationExt.finishWalletWipe
import de.schildbach.wallet.WalletBalanceWidgetProvider
import de.schildbach.wallet.data.AddressBookProvider
import de.schildbach.wallet.database.dao.BlockchainStateDao
import de.schildbach.wallet.database.dao.ExchangeRatesDao
import de.schildbach.wallet.payments.PendingDirectPaymentVerifier
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.transactions.WalletObserver.Companion.CONFIRMED_DEPTH
import de.schildbach.wallet.service.platform.TopUpRepository
import de.schildbach.wallet.ui.OnboardingActivity.Companion.createIntent
import de.schildbach.wallet.ui.dashpay.OnPreBlockProgressListener
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.PreBlockStage
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.util.AllowLockTimeRiskAnalysis
import de.schildbach.wallet.util.AllowLockTimeRiskAnalysis.OfflineAnalyzer
import de.schildbach.wallet.util.AnrException
import de.schildbach.wallet.util.BlockchainStateUtils
import de.schildbach.wallet.util.CrashReporter
import de.schildbach.wallet.util.RecoveryResetState
import de.schildbach.wallet.util.FriendKeyChainLookahead
import de.schildbach.wallet.util.ThrottledRunner
import de.schildbach.wallet.util.ThrottlingWalletChangeListener
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Address
import org.bitcoinj.core.Block
import org.bitcoinj.core.BlockChain
import org.bitcoinj.core.CheckpointManager
import org.bitcoinj.core.Coin
import org.bitcoinj.core.FilteredBlock
import org.bitcoinj.core.MasternodeSync
import org.bitcoinj.core.Peer
import org.bitcoinj.core.PeerGroup
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.StoredBlock
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionConfidence
import org.bitcoinj.core.Utils
import org.bitcoinj.core.listeners.DownloadProgressTracker
import org.bitcoinj.core.listeners.PeerConnectedEventListener
import org.bitcoinj.core.listeners.PeerDisconnectedEventListener
import org.bitcoinj.core.listeners.PreBlocksDownloadListener
import org.bitcoinj.core.listeners.TimeoutError
import org.bitcoinj.core.listeners.TimeoutErrorListener
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.evolution.SimplifiedMasternodeListDiff
import org.bitcoinj.evolution.SimplifiedMasternodeListManager
import org.bitcoinj.evolution.listeners.MasternodeListDownloadedListener
import org.bitcoinj.net.discovery.DnsDiscovery
import org.bitcoinj.net.discovery.MasternodePeerDiscovery
import org.bitcoinj.net.discovery.MultiplexingDiscovery
import org.bitcoinj.net.discovery.PeerDiscovery
import org.bitcoinj.net.discovery.PeerDiscoveryException
import org.bitcoinj.net.discovery.SeedPeers
import org.bitcoinj.store.BlockStore
import org.bitcoinj.store.BlockStoreException
import org.bitcoinj.store.SPVBlockStore
import org.bitcoinj.utils.ExchangeRate
import org.bitcoinj.utils.Threading
import org.bitcoinj.wallet.DefaultRiskAnalysis
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.BlockStoreLastFix
import org.dash.wallet.common.data.BlockchainServiceConfig
import org.dash.wallet.common.data.BlockchainServiceConfig.Companion.BLOCKCHAIN_STORE_LAST_FIX
import org.dash.wallet.common.data.BlockchainServiceConfig.Companion.BLOCKCHAIN_STORE_MEMORY_FAILURE
import org.dash.wallet.common.data.NetworkStatus
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.BlockchainState.Impediment
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.NotificationService
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import de.schildbach.wallet.transactions.TransactionUtils.getWalletAddressOfReceived
import org.dash.wallet.common.util.Constants.PREFIX_ALMOST_EQUAL_TO
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.toBigDecimal
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.text.DecimalFormat
import java.util.Date
import java.util.EnumSet
import java.util.LinkedList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.max
import org.bitcoinj.core.listeners.NewBestBlockListener
import java.util.concurrent.ConcurrentHashMap
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.transactions.toTxInfo
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

/**
 * Whether a dashj `onCoinsReceived` delivery should raise the "Received x" push.
 *
 * The whole decision, in one pure place, over the two inputs that matter:
 *
 * - [walletAuthored] — this wallet built the transaction, so it is a SEND however dashj values it.
 *   Post-cutover the SDK authors every send and
 *   [de.schildbach.wallet.service.platform.sdk.SdkBridgedTransactionFactory] commits it into the
 *   dashj wallet-of-record; dashj cannot attribute the SDK-owned inputs, values the tx by its
 *   `+change` output alone and delivers it here as if money had arrived.
 * - [correctedNet] — the signed net effect on the wallet, SDK-corrected where a display row exists.
 *   Must be the SAME value the notification goes on to announce: reading it twice is what let the
 *   gate say "received" while the announced amount read "-0.0x" (MO-995).
 *
 * Pre-cutover this changes nothing: a dashj-authored send is valued negative and already failed the
 * sign test, and a genuine receive is neither self-authored nor negative.
 */
internal fun shouldAnnounceCoinsReceived(walletAuthored: Boolean, correctedNet: Coin): Boolean =
    !walletAuthored && correctedNet.signum() > 0

/**
 * @author Andreas Schildbach
 * @author Eric Britten
 */
@AndroidEntryPoint
class BlockchainServiceImpl : LifecycleService(), BlockchainService {

    /**
     * MO-995: observe the app's foreground state from [AppForegroundMonitor],
     * NOT from `ProcessLifecycleOwner`.
     *
     * This was a `ProcessLifecycleOwner` observer, and it never fired once:
     * AndroidManifest.xml removes `androidx.startup.InitializationProvider`
     * (`tools:node="remove"`), so `lifecycle-process`'s initializer never runs
     * and the process owner never leaves INITIALIZED. Across a 27,000-line
     * field log with 36 service onCreate()s, "App moved to foreground" appears
     * zero times — so `isAppInBackground` was frozen and
     * [SdkBindRetryService.noteAppForeground] had never once been called.
     * [AppForegroundMonitor] takes the same edges from
     * [de.schildbach.wallet.WalletActivityTracker], which is registered the
     * plain way and demonstrably works.
     */
    private fun observeAppForeground() {
        // StateFlow is already conflated+distinct; no distinctUntilChanged needed.
        AppForegroundMonitor.isForeground
            .onEach { foreground ->
                isAppInBackground = !foreground
                if (!::sdkBindRetryService.isInitialized) return@onEach
                if (foreground) {
                    // A pending SDK bind retry runs the moment the user is
                    // actually looking at the app — the device is then provably
                    // unlocked, which is the heal condition for a device-locked
                    // keystore denial, and no broadcast has to survive an OEM's
                    // background restrictions.
                    sdkBindRetryService.noteAppForeground()
                } else {
                    // Leaving with the bind still pending: the notification is
                    // the only surface left to say what the wallet waits for.
                    sdkBindRetryService.noteAppBackground()
                }
            }
            .launchIn(serviceScope)
    }

    companion object {
        /** How often, a second apart, a removal waits for a payment under way to let go of the funding lock. */
        private const val APPLY_TX_REMOVALS_ATTEMPTS = 30
        private const val APPLY_TX_REMOVALS_RETRY_MS = 1_000L
        private const val MINIMUM_PEER_COUNT = 16
        // The idle thresholds, the history ring size and the idle RULE now
        // live in SyncActivityIdleDetector.kt (same package) so they are
        // host-JVM testable and shared by both engines' sample sources.
        private const val APPWIDGET_THROTTLE_MS = DateUtils.SECOND_IN_MILLIS
        private const val BLOCKCHAIN_STATE_BROADCAST_THROTTLE_MS = DateUtils.SECOND_IN_MILLIS
        /** Peer connect/disconnect bursts collapse to one notification update per second. */
        private const val NOTIFICATION_UPDATE_MIN_INTERVAL_MS = DateUtils.SECOND_IN_MILLIS
        private val TX_EXCHANGE_RATE_TIME_THRESHOLD_MS = TimeUnit.MINUTES.toMillis(180)
        /** Spacing between re-armed post-cutover identity-discovery attempts. */
        private val POST_CUTOVER_IDENTITY_RETRY_INTERVAL_MS = TimeUnit.MINUTES.toMillis(2)
        private val log = LoggerFactory.getLogger(BlockchainServiceImpl::class.java)
        const val START_AS_FOREGROUND_EXTRA = "start_as_foreground"

        /**
         * ALARM-DIAG (§28). Stamped on the Intent behind every alarm-armed
         * PendingIntent so a delivered start can be told apart from an
         * app-opened one in a field log.
         *
         * The app CANNOT observe the refusal directly: when an alarm fires a
         * `PendingIntent.getForegroundService` and the background FGS-start is
         * not allowed, the system drops it — no exception reaches us. So the
         * evidence is the ABSENCE of a matching `started by alarm` line after
         * an `ALARM-DIAG armed` line. Grep `ALARM-DIAG` for the whole trail.
         */
        const val START_REASON_EXTRA = "start_reason"

        /**
         * Distinct PendingIntent request codes for the two alarms that both
         * target this service.
         *
         * A PendingIntent's identity ignores EXTRAS — it is the package, the
         * request code and the Intent's component/action/data. Both schedulers
         * built theirs with request code 0 against this same component and no
         * action, so they were THE SAME PendingIntent, and
         * `FLAG_UPDATE_CURRENT` merely swapped the extras while the second
         * `setInexactRepeating` replaced the first alarm outright. Observed on
         * a test device: the armed alarm was the daily periodic one with an
         * 18-hour window, not the 15-minute restart that had just been asked
         * for.
         *
         * PERIODIC keeps 0 deliberately: an alarm already scheduled by an
         * older build carries that code, and `AlarmManager.cancel` only
         * matches an equal PendingIntent, so changing it would orphan the very
         * alarm the reschedule means to replace.
         */
        const val ALARM_REQUEST_CODE_PERIODIC = 0
        const val ALARM_REQUEST_CODE_RESTART = 1

        /**
         * The replay restart alarm's PendingIntent, built in ONE place so
         * arming and retiring can never disagree about which alarm they
         * mean. `AlarmManager.cancel` matches an equal PendingIntent, and
         * equality ignores extras, so a cancel built here retires whatever
         * an earlier process armed.
         */
        @JvmStatic
        fun replayRestartAlarmIntent(context: Context): PendingIntent {
            val serviceIntent = Intent(context, BlockchainServiceImpl::class.java)
            serviceIntent.putExtra(START_REASON_EXTRA, "restart-15min")
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                serviceIntent.putExtra(START_AS_FOREGROUND_EXTRA, true)
                PendingIntent.getForegroundService(
                    context, ALARM_REQUEST_CODE_RESTART, serviceIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    context, ALARM_REQUEST_CODE_RESTART, serviceIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
        }

        /**
         * Arms the replay restart alarm: first fire in one minute, then every
         * fifteen. Returns the first fire time. Repeating, so it survives a
         * refused or failed start — and therefore needs an explicit
         * retirement, which [decideOnReplayRestartAlarm] defines.
         */
        @JvmStatic
        fun armReplayRestartAlarm(context: Context): Long {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val restartTime = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1)
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                restartTime,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                replayRestartAlarmIntent(context)
            )
            return restartTime
        }

        /**
         * Retires the replay restart alarm. Never throws: this runs inside
         * teardowns and the wallet wipe, neither of which may fail on it.
         */
        @JvmStatic
        fun cancelReplayRestartAlarm(context: Context, why: String) {
            try {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                alarmManager.cancel(replayRestartAlarmIntent(context))
                log.info("ALARM-DIAG retired reason=restart-15min — {}", why)
            } catch (t: Throwable) {
                log.warn("could not retire the replay restart alarm ({})", why, t)
            }
        }

        internal const val STUCK_CLEANUP_STOP_REASON = "previous cleanup stuck"

        /** What a teardown does with the replay restart alarm. */
        enum class ReplayRestartAlarmAction { ARM, RETIRE, LEAVE }

        /**
         * The replay restart alarm is armed by a teardown that interrupts a
         * replay the service did not choose to abandon, and retired by the
         * next teardown that has nothing to recover: the replay completed, or
         * the user wiped or reset the wallet, or the SDK bind is blocked and
         * the unlock receiver owns the restart. Once armed it repeats every
         * fifteen minutes until retired, so leaving it standing after the
         * replay it was armed for is over means a background service start
         * every fifteen minutes for as long as the device stays up (review,
         * 2026-09-24).
         *
         * A teardown of an instance that never finished initialising —
         * a start refused because the previous cleanup is still running, an
         * init failure, a start with no wallet — decides nothing: it knows
         * nothing about the replay, and the alarm may be the only thing left
         * that can recover the instance that armed it (§37).
         *
         * The wallet wipe retires the alarm itself, in
         * `WalletApplication.destroyWalletFiles`, because the wipe can also
         * be resumed by a launch that never runs this service.
         */
        @JvmStatic
        fun decideOnReplayRestartAlarm(
            initialised: Boolean,
            replaying: Boolean,
            deliberateStop: Boolean,
            bindBlocked: Boolean,
            /**
             * This instance armed the restart itself just before stopping
             * (memory pressure, a blockstore stall) and is counting on it to
             * come back. Its own teardown must leave that alarm standing even
             * with no replay in progress; a wipe/reset or a blocked bind still
             * retires it, and the next instance's teardown decides afresh.
             */
            recoveryRestartRequested: Boolean = false
        ): ReplayRestartAlarmAction = when {
            !initialised -> ReplayRestartAlarmAction.LEAVE
            deliberateStop || bindBlocked -> ReplayRestartAlarmAction.RETIRE
            recoveryRestartRequested -> ReplayRestartAlarmAction.LEAVE
            !replaying -> ReplayRestartAlarmAction.RETIRE
            else -> ReplayRestartAlarmAction.ARM
        }

        /**
         * Does this `onTrimMemory` level mean the process is genuinely under
         * memory pressure, i.e. worth tearing the service down for?
         *
         * MO-995: this used to be `level >= TRIM_MEMORY_BACKGROUND`, which is
         * wrong in BOTH directions.
         *
         * `TRIM_MEMORY_BACKGROUND` (40) does not mean low memory — it means
         * "your process has gone onto the LRU background list", i.e. THE USER
         * LEFT THE APP. So the engine was torn down on every backgrounding and
         * the log called it "low memory detected". Meanwhile the signals that
         * DO mean running-low — `TRIM_MEMORY_RUNNING_LOW` (10) and
         * `TRIM_MEMORY_RUNNING_CRITICAL` (15) — are numerically BELOW 40 and
         * so were ignored entirely.
         *
         * Field log (2026-09-06, testnet 12000004, HONOR PTP-N49, 384/512MB
         * heap) — the ordinary backgrounding sequence, two seconds apart:
         *
         *     10:47:24  onTrimMemory(20) called          <- UI hidden
         *     10:47:26  onTrimMemory(40) called          <- on the LRU list
         *     10:47:26  low memory detected, stopping service
         *     10:47:26  .onDestroy()
         *
         * That wallet was doing a from-genesis scan (birthHeight resolved to 0,
         * 1,548,486 testnet blocks, ~4h at the observed rate) and got three
         * engine restarts in five minutes, so `scanCaughtUpToTip` never held,
         * the cutover never committed, and Buy Credits failed for want of an
         * SDK-owned L1.
         *
         * Kept to the two levels that actually mean "you are about to be
         * killed": `TRIM_MEMORY_COMPLETE` (80, top of the LRU kill list) and
         * `TRIM_MEMORY_RUNNING_CRITICAL` (15, the system is already killing
         * background processes). `TRIM_MEMORY_MODERATE` (60) is deliberately
         * NOT included — mid-LRU is not imminent danger, and a long L1 scan is
         * exactly the workload that must survive it.
         *
         * Pure Int predicate, so every documented level can be pinned by test.
         */
        @JvmStatic
        fun shouldStopForMemoryPressure(level: Int): Boolean =
            level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL

        /**
         * True iff a start command's extras mark it as delivered by
         * `startForegroundService()` — see [shouldPromoteToForeground]. Pure
         * (Bundle is the only Android type, and it is a plain container), so
         * host-JVM testable.
         */
        @JvmStatic
        fun carriesForegroundStartPromise(extras: android.os.Bundle?): Boolean =
            extras != null && extras.containsKey(START_AS_FOREGROUND_EXTRA)
        var cleanupDeferred: CompletableDeferred<Unit>? = null
        private val isCleaningUp = AtomicBoolean(false)

        /**
         * Phase 1b item 11: destroys that onDestroy() has SCHEDULED but whose
         * cleanup coroutine has not finished. Incremented synchronously on the
         * main thread in onDestroy, decremented when the cleanup ends. A new
         * instance's onCreate waits while this is non-zero, closing the race
         * where it only awaited [cleanupDeferred] — which the previous
         * instance's coroutine had not yet CREATED — and opened the dashj
         * blockstore while that instance still held its file lock
         * (OverlappingFileLockException, five failed starts on the reference
         * install on 2026-09-16).
         *
         * It is also the deadlock clock read by the onCreate guard: it times
         * the continuous interval in which any destroy is pending, starting in
         * onDestroy itself. A cleanup stuck before it claims [isCleaningUp], or
         * while it waits for its instance's initialization, is exactly as stuck
         * and used to read as 0 ms, so a refused start never reached
         * [CLEANUP_DEADLOCK_EXIT_MS]. The clock clears when the last pending
         * destroy finishes, so a finished cleanup's start time is never charged
         * to a later one.
         */
        private val pendingDestroys = PendingServiceCleanup()

        /** Whether a previous instance of this service is still tearing down. */
        val isCleaningUpNow: Boolean get() = isCleaningUp.get() || pendingDestroys.isPending()

        /**
         * Plan §37: how long a previous instance's cleanup may stay unfinished
         * before a refused start ends the PROCESS instead of only stopping
         * itself. The periodic alarm retries every 15 minutes, so the exit
         * lands on the first retry past this bound.
         */
        internal const val CLEANUP_DEADLOCK_EXIT_MS = 5 * 60_000L

        /** What a start refused by an unfinished cleanup does next — see [decideOnCleanupDeadlock]. */
        enum class CleanupDeadlockAction { STOP_SELF, EXIT_PROCESS }

        /**
         * Plan §37 (Andrei, 2026-09-22): a shutdown parked behind a native SDK
         * call never completed, so every start for four hours logged "deadlock
         * in onDestroy" and stopped itself — the process lived on with the
         * engine off and nothing in it could ever recover. A cleanup that has
         * been stuck past [CLEANUP_DEADLOCK_EXIT_MS] is not going to finish;
         * ending the process is the only exit, and the next start (the alarm,
         * or the user) then begins from a clean one.
         *
         * Never while the app is visible: the start being refused is the one
         * the user's own foreground triggered, and exiting would close the app
         * in their face. They get the refusal as before; the background retry
         * gets the exit.
         *
         * Pure, so both axes are pinned by test.
         */
        @JvmStatic
        fun decideOnCleanupDeadlock(stuckForMs: Long, appVisible: Boolean): CleanupDeadlockAction =
            if (stuckForMs >= CLEANUP_DEADLOCK_EXIT_MS && !appVisible) {
                CleanupDeadlockAction.EXIT_PROCESS
            } else {
                CleanupDeadlockAction.STOP_SELF
            }

        /**
         * The final foreground check and the exit, as ONE step on the main
         * thread (review, 2026-09-29). Activity lifecycle callbacks, which
         * flip [AppForegroundMonitor], run on the main thread; a check read on
         * a background thread and acted on later could close an app that
         * became visible in between. Here the read and the exit run in the
         * same main-thread task, with nothing between them, so an activity
         * start is either seen or cannot happen before the exit. Returns
         * false when the app is visible (or the policy declines); on true the
         * process is already ending.
         */
        internal suspend fun endProcessIfStillBackgrounded(
            stuckForMs: Long,
            appVisible: () -> Boolean,
            exitProcess: () -> Unit,
            mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
        ): Boolean = withContext(mainDispatcher) {
            if (decideOnCleanupDeadlock(stuckForMs, appVisible()) == CleanupDeadlockAction.EXIT_PROCESS) {
                exitProcess()
                true
            } else {
                false
            }
        }

        /** Retries of a lock-blocked blockstore open before giving up. */
        private const val BLOCKSTORE_LOCK_RETRIES = 3

        /** How long each retry waits for the previous instance's cleanup. */
        private const val BLOCKSTORE_LOCK_WAIT_MS = 5_000L

        // TEST ONLY: Reduce timeout for testing onTimeout callback
        // Set to 0 to disable test timeout (use Android's default 6-hour limit)
        // Set to 1-2 minutes for testing the timeout behavior
        private val TEST_TIMEOUT_MINUTES = 0L // Change to 0 to disable
        /** How long a new instance waits for the previous instance's cleanup before complaining. */
        private const val CLEANUP_WAIT_MS = 15_000L
        /** Additional wait before giving up, stopping and rescheduling the service. */
        private const val CLEANUP_EXTRA_WAIT_MS = 60_000L
    }
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    /**
     * The removal sequences of unconfirmed transactions this service runs (the start's owed
     * removals, the Remove button's ACTION_APPLY_TX_REMOVALS). Teardown cancels and waits for them
     * before it shuts the SDK down, so none starts the engines after it.
     */
    private val txRemovalJob = SupervisorJob(serviceJob)
    private val txRemovalScope = CoroutineScope(Dispatchers.IO + txRemovalJob)
    private val onCreateCompleted = CompletableDeferred<Unit>()

    internal fun refuseWalletInitialization() {
        // Commands and teardown await this latch even when initialization is refused.
        onCreateCompleted.complete(Unit)
    }

    /**
     * Called synchronously by [onStartCommand], before its command coroutine.
     * Every command coroutine awaits the same latch, so a refused normal
     * command can resume first and stopSelf(); cleanup then cancels the
     * wipe's coroutine. Recording the wipe here lets cleanup run it anyway.
     */
    internal fun recordWipeRequest(action: String?) {
        if (action == BlockchainService.ACTION_WIPE_WALLET) {
            deleteWalletFileOnShutdown = true
        }
    }

    /**
     * The [onCreate] gate for a backup-recovered wallet's owed reset, run
     * before any store is opened. The reset is done HERE, not by teardown:
     * stopSelf() does not destroy a started service while an activity is
     * bound (MainActivity binds in onResume), so a teardown-only reset could
     * stall with the app in the foreground.
     *
     * The reset is complete only when both SPV stores are gone, the
     * databases cleared, the SDK rescan durably owed (when the SDK owns L1)
     * and the marker actually deleted. Otherwise the failure is counted, this
     * returns false and the caller refuses initialization so the next start
     * retries. Only a failing database clear is waived after
     * [RecoveryResetState.MAX_FAILED_ATTEMPTS], so the wallet can still sync;
     * an undeleted store or an SDK rescan that could not be owed never is.
     *
     * @return true when initialization may proceed.
     */
    internal suspend fun performRecoveryReset(): Boolean {
        log.warn("onCreate: recovered wallet owes a blockchain reset — resetting before initialization")
        val blockstoreDir = getDir("blockstore", MODE_PRIVATE)
        val storesDeleted = listOf(Constants.Files.BLOCKCHAIN_FILENAME, Constants.Files.HEADERS_FILENAME)
            .map { File(blockstoreDir, it) }
            .all { !it.exists() || it.delete() }
        resetMNLists(false)
        val databasesCleared = application.clearDatabasesForRecoveryReset()
        val sdkRescanOwed = oweSdkRescanIfCutOver()
        resetBlockchainState()
        // The parts a stale-state reset cannot do without.
        val requiredPartsDone = storesDeleted && sdkRescanOwed
        if (requiredPartsDone && databasesCleared) {
            if (application.markRecoveryResetComplete()) {
                log.info("recovery reset complete")
                return true
            }
            log.warn("recovery reset ran, but its marker could not be removed")
        }
        val attempts = application.recordRecoveryResetFailure()
        if (attempts == RecoveryResetState.MAX_FAILED_ATTEMPTS) {
            runCatching {
                CrashReporter.saveBackgroundTrace(
                    IllegalStateException(
                        "recovery reset failed $attempts times (storesDeleted=$storesDeleted, " +
                            "databasesCleared=$databasesCleared, sdkRescanOwed=$sdkRescanOwed)"
                    ),
                    packageInfoProvider.packageInfo
                )
            }
        }
        if (!requiredPartsDone || attempts < RecoveryResetState.MAX_FAILED_ATTEMPTS) {
            log.warn(
                "recovery reset failed (attempt {}: storesDeleted={}, databasesCleared={}, sdkRescanOwed={}) — " +
                    "the reset stays owed", attempts, storesDeleted, databasesCleared, sdkRescanOwed
            )
            return false
        }
        // Only the best-effort database clear keeps failing: waive it.
        log.error("recovery reset: database clear failed {} times — waiving it so the wallet can sync", attempts)
        return application.markRecoveryResetComplete()
    }

    /**
     * The SDK half of the recovery reset: when the SDK owns L1 its filter
     * watermark must rewind, owed durably to the next bind
     * ([oweSdkRescanAsFirstScan]). True when nothing is
     * owed (pre-cutover, dashj's store wipe is the whole reset) or the debt
     * is recorded. A failed ownership read counts as a failure.
     */
    private suspend fun oweSdkRescanIfCutOver(): Boolean = try {
        !cutoverCoordinator.sdkOwnsL1Flow().first() || oweSdkRescanAsFirstScan("recovery reset")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("recovery reset: SDK rescan could not be owed", t)
        false
    }

    /** Tracks the newest delivered start and any owed stop, for [stopSelfIfNoNewerStart]. */
    private val selfStopGate = SelfStopGate()

    /**
     * Called synchronously in [onStartCommand], right AFTER its foreground
     * promotion, never before (see [SelfStopGate.onStart]).
     */
    internal fun recordStartCommand(startId: Int) {
        selfStopGate.onStart(startId)
    }

    /**
     * The service's own decision to stop. Never a bare `stopSelf()`, which
     * the system honours even with a `startForegroundService()` start already
     * queued: tearing the service down then crashes the process with
     * ForegroundServiceDidNotStartInTimeException (see [SelfStopGate]). When
     * a newer start is pending the stop is skipped and the service runs that
     * command: an ordinary stop (idle, memory) is simply re-decided later,
     * while a [mustStop] one stays owed and that command stops again
     * ([handleWalletLifecycleCommand]). Safe from any thread.
     *
     * @return true when the system accepted the stop.
     */
    internal fun stopSelfIfNoNewerStart(reason: String, mustStop: Boolean = false): Boolean {
        return selfStopGate.requestStop(
            reason,
            mustStop,
            onRefused = { startId ->
                log.warn(
                    "stop ({}) with startId {} refused (a newer start is pending, or the service is " +
                        "already gone){}",
                    reason,
                    startId,
                    if (mustStop) " — the stop stays owed to the next command" else ""
                )
            }
        ) { startId -> stopSelfResult(startId) }
    }

    /**
     * The idle detector's stop (once a minute from [tickReceiver]). A refused
     * stop needs no debt: a later tick stops the service if it is still idle.
     */
    internal fun onIdleVerdict() {
        log.info("idling detected, stopping service")
        stopSelfIfNoNewerStart("idle")
    }

    /** Called on Main after initialization settles, before ordinary command handling. */
    internal fun handleWalletLifecycleCommand(action: String?): Boolean {
        // A stop that had to happen was refused because this (newer) command
        // was pending: stop again now that it is the newest.
        selfStopGate.owedStopReason?.let { reason ->
            if (action != null) {
                log.warn("owed stop ({}) suppresses command {}", reason, action)
            }
            if (owedRecoveryRestart) {
                // The owed stop is a recovery stop: it arms its restart only now that it lands.
                stopSelfForRecovery(reason, mustStop = true)
            } else {
                stopSelfIfNoNewerStart(reason, mustStop = true)
            }
            return true
        }
        if (action == BlockchainService.ACTION_WIPE_WALLET) {
            recordWipeRequest(action)
            stopSelfIfNoNewerStart("wipe wallet", mustStop = true)
            return true
        }
        // Order matters: this runs on Main.
        // 1. An instance that never initialized (refused, or its init failed)
        //    is rejected first. Its latch is complete, but it opened no stores,
        //    receivers or SDK resume, so a later recovery of the application
        //    (a safe-mode retry that clears the degradation flags) must not
        //    make it accept commands.
        // 2. The degraded check before the wallet read: during a safe-mode
        //    retry isWalletLoadDegraded answers without waiting, whereas the
        //    wallet getter waits on Main for the retry's whole parse and check
        //    (DeferredWalletLoad) and could freeze the recovery screen into an
        //    ANR.
        // isRecoveryResetPending is also true for a marker that cannot be
        // inspected: no command runs until it is confirmed absent.
        if (!initCompleted ||
            application.isWalletLoadDegraded ||
            application.wallet == null ||
            application.isRecoveryResetPending
        ) {
            // Every later command repeats this check, so a refused stop needs no debt.
            stopSelfIfNoNewerStart("wallet not initialized")
            return true
        }
        // This instance is running a command normally, so a recovery restart it asked for has
        // happened (a bound service outlives its accepted stop, and the alarm's start lands here).
        // Its next teardown decides the alarm afresh instead of keeping it for a stale request.
        if (recoveryRestartRequested || owedRecoveryRestart) {
            log.info("running a command after a recovery stop; the next teardown decides the restart alarm afresh")
            recoveryRestartRequested = false
            owedRecoveryRestart = false
        }
        return false
    }

    /**
     * Refused initialization can leave no wallet, even without a degraded-state flag.
     * The degraded check comes before the wallet read for the same reason as in
     * [handleWalletLifecycleCommand]: it answers without waiting during a
     * safe-mode retry, while the wallet getter would wait for that retry's parse.
     */
    internal fun saveWalletOnShutdown() {
        if (!deleteWalletFileOnShutdown && !application.isWalletLoadDegraded && application.wallet != null) {
            propagateContext()
            application.saveWallet()
        }
    }

    /**
     * True once [onCreate]'s init coroutine ran to its end with a wallet.
     * [onCreateCompleted] cannot say this: the refusal and failure paths
     * complete it too, to release the callers awaiting it.
     */
    @Volatile
    private var initCompleted = false
    private var checkMutex = Mutex(false)

    @Inject lateinit var  application: WalletApplication

    @Inject lateinit var  config: Configuration

    @Inject lateinit var  walletUIConfig: WalletUIConfig

    @Inject lateinit var  notificationService: NotificationService

    @Inject lateinit var  blockchainStateDao: BlockchainStateDao

    @Inject lateinit var  exchangeRatesDao: ExchangeRatesDao

    @Inject lateinit var transactionMetadataProvider: TransactionMetadataProvider
    @Inject lateinit var walletTransactionMetadataProvider: WalletTransactionMetadataProvider

    @Inject lateinit var platformSyncService: PlatformSyncService
    @Inject lateinit var identityRepo: IdentityRepository
    @Inject lateinit var platformRepo: PlatformRepo
    @Inject lateinit var sdkQuorumDataSource: de.schildbach.wallet.service.platform.sdk.SdkQuorumDataSource
    @Inject lateinit var topUpRepository: TopUpRepository

    @Inject lateinit var  packageInfoProvider: PackageInfoProvider

    @Inject lateinit var  connectivityManager: ConnectivityManager

    @Inject
    lateinit var blockchainStateDataProvider: BlockchainStateDataProvider

    @Inject
    lateinit var dashSystemService: DashSystemService

    @Inject lateinit var serviceConfig: BlockchainServiceConfig
    @Inject lateinit var pendingDirectPaymentVerifier: PendingDirectPaymentVerifier
    @Inject lateinit var unconfirmedTxRemovalService: de.schildbach.wallet.service.platform.sdk.UnconfirmedTxRemovalService
    @Inject lateinit var analyticsService: AnalyticsService
    @Inject lateinit var securityFunctions: AuthenticationManager
    @Inject lateinit var cutoverCoordinator: de.schildbach.wallet.service.platform.sdk.CutoverCoordinator
    @Inject lateinit var txDisplayCacheDao: de.schildbach.wallet.database.dao.TxDisplayCacheDao
    @Inject lateinit var dashPayConfig: de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
    @Inject lateinit var l1ShadowSyncService: de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
    @Inject lateinit var sdkWalletBinder: de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
    @Inject lateinit var sdkBindRetryService: de.schildbach.wallet.service.platform.sdk.SdkBindRetryService
    @Inject lateinit var dashjDiagnosticSyncState: DashjDiagnosticSyncState

    /**
     * Phase 5d cutover gate, resolved ONCE per launch just before
     * [onCreateCompleted] (so [checkService], which awaits it, always sees a
     * settled value). Default true = today's behavior; only a committed
     * cutover (CUT_OVER/SETTLED) flips it false, holding the dashj L1 engine
     * so the SDK owns L1. Reversible via the ROLLBACK debug trigger.
     */
    @Volatile
    private var dashjEngineMayStart = true

    /**
     * DIAGNOSTIC (Tools toggle,
     * [de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.DASHJ_SYNC_DIAGNOSTIC]):
     * whether the cutover would OTHERWISE hold dashj this launch — i.e. the SDK
     * owns L1 (committed). Captured separately from [dashjEngineMayStart]
     * because the diagnostic OR-s dashj back on, which would otherwise erase
     * this signal. True + [dashjSyncDiagnostic] is the Option-B isolation
     * condition in [updateBlockchainState]. False (pre-cutover / flag off) ⇒
     * everything below is inert.
     */
    @Volatile
    private var dashjHeldByCutover = false

    /** Whether the dashj-sync diagnostic toggle was on when the gate resolved. */
    @Volatile
    private var dashjSyncDiagnostic = false

    /** Last parity verdict published to the diagnostic holder — de-dupes the 100% log. */
    @Volatile
    private var lastDiagnosticParity: DashjDiagnosticSyncState.Parity? = null

    /**
     * Wall-clock moment dashj's diagnostic percent first reached 100 this
     * stretch (null while below 100). The displayed 100% and the verdict are
     * WITHHELD until the shadow harness produces a parity report stamped
     * at/after this moment — i.e. a comparison provably computed against the
     * caught-up dashj state (owner's spec: no red/purple/green until the
     * status reaches 100, and no 100 until the parity check is complete).
     * Same `System.currentTimeMillis` clock as `ParityReport.timestampMs`.
     */
    @Volatile
    private var dashjCaughtUpAtMs: Long? = null

    /** One dashj progress sample, kept whole so a pass never reads a torn pair. */
    private data class DashjDiagnosticSample(val rawPercent: Int, val stage: PeerGroup.SyncStage?)

    /** Latest dashj progress sample — lets a new parity report or finding re-publish. */
    @Volatile
    private var lastDiagnosticSample = DashjDiagnosticSample(0, null)

    /**
     * Every diagnostic publication goes through here, so the passes never
     * overlap and an older pass cannot overwrite a newer verdict (see
     * [SerialRepublisher]).
     */
    private val dashjDiagnosticRepublisher = SerialRepublisher(
        serviceScope,
        onError = { e -> log.warn("dashj-sync-diagnostic: publishing the diagnostic failed", e) },
        pass = ::runDashjDiagnosticPass
    )

    /**
     * FIX 1 guard: the post-cutover identity/contacts discovery hook
     * ([maybeRecoverIdentityPostCutover]) fires at most once — re-armed when the
     * attempt throws, and when it completes without recovering anything while the
     * wallet still has NO identity, so a later synced notification can retry.
     *
     * The second case is the 11.10.84 field defect: a Settings → Rescan wiped the
     * identity DB, the hook's one shot ran 30 minutes later, was refused by the
     * (also-stuck) discovery guard in PlatformSynchronizationService and returned
     * false — a perfectly normal return, so the latch stayed set and the hook was
     * dead for the rest of this service's life while the wallet sat with no
     * identity. Re-arming only on "still identity-less" is what keeps a wallet
     * that HAS an identity from re-running discovery on every state notification.
     */
    private val postCutoverIdentityRecoveryTriggered = AtomicBoolean(false)

    /**
     * Earliest wall clock at which [maybeRecoverIdentityPostCutover] may fire again
     * after a re-arm. [handleBlockchainStateNotification] runs on every
     * blockchain-state write, and each retry costs a DAPI round trip
     * ([IdentityRepository.getIdentityFromPublicKeyId]), so retries are spaced.
     */
    private val postCutoverIdentityRecoveryRetryAtMs = AtomicLong(0L)

    /**
     * The SDK-corrected signed net value for [tx] when the cutover UI cache
     * ([txDisplayCacheDao]) holds a row for it, else the supplied dashj [fallback].
     *
     * dashj mis-values SDK-authored sends (it sees only the +change output and reports a positive
     * "received" value), so the received-coins notification would both fire on a send and show the
     * wrong amount. The tx_display_cache row carries the engine-corrected signed net (negative =
     * sent), keyed by lowercase display-hex txid. Absent → dashj value, so pre-cutover / non-SDK
     * txs are byte-for-byte unchanged.
     *
     * Runs synchronously on a bitcoinj wallet-listener thread and fails soft to [fallback] on ANY
     * error, keeping the notification path non-blocking and robust. MUST NOT be called from the
     * main thread: Room has no `allowMainThreadQueries` (see
     * [de.schildbach.wallet.di.DatabaseModule]), so a main-thread call throws and fails soft to
     * dashj's misread — which is how a gift-card purchase got announced as a receive (MO-995).
     * Resolve it ONCE per transaction on the listener thread and thread the value onward.
     */
    private fun correctedNetValue(tx: Transaction, fallback: Coin): Coin {
        return try {
            val cached = txDisplayCacheDao.getValueSatoshisByIdSync(tx.txId.toString().lowercase())
            if (cached != null) Coin.valueOf(cached) else fallback
        } catch (t: Throwable) {
            log.warn("tx_display_cache lookup failed for {}, using dashj value", tx.txId, t)
            fallback
        }
    }

    /**
     * Whether THIS wallet authored [tx] — a send, never a receive, whatever signed value dashj
     * computes for it.
     *
     * Post-cutover the SDK builds, signs and broadcasts every send, and
     * [de.schildbach.wallet.service.platform.sdk.SdkBridgedTransactionFactory] then commits the tx
     * into the dashj wallet-of-record, stamping `purpose = USER_PAYMENT` and
     * `confidence.source = SELF` exactly as dashj's own `completeTx` does. dashj cannot attribute
     * the SDK-owned inputs, so it values the tx by its `+change` output alone and delivers it to
     * `onCoinsReceived` as if it were money arriving.
     *
     * Both stamps are set BEFORE the commit and travel with the tx in memory and on disk, so they
     * are available the instant the listener fires and cannot go stale — unlike the
     * tx_display_cache net ([correctedNetValue]), which does not exist yet during the window
     * between the bridge commit and the SDK's display-row insert.
     */
    private fun isWalletAuthored(tx: Transaction): Boolean {
        if (tx.purpose == Transaction.Purpose.USER_PAYMENT) {
            return true
        }
        return try {
            tx.confidence.source == TransactionConfidence.Source.SELF
        } catch (t: Throwable) {
            log.warn("confidence source unavailable for {}", tx.txId, t)
            false
        }
    }

    private var blockStore: BlockStore? = null
    private var headerStore: BlockStore? = null
    private var blockChainFile: File? = null
    private var headerChainFile: File? = null
    private var blockChain: BlockChain? = null
    private var headerChain: BlockChain? = null
    private var mnlistinfoBootStrapStream: InputStream? = null
    private var qrinfoBootStrapStream: InputStream? = null
    private var peerGroup: PeerGroup? = null
    private val handler = Handler()
    private val delayHandler = Handler()

    /**
     * NOTIFICATION LANE — a dedicated background thread for every
     * NotificationManager binder call this service makes repeatedly.
     *
     * WHY: NotificationManager.notify/cancel are synchronous binder IPCs into
     * system_server. On a loaded device that call can BLOCK for seconds — the
     * mainnet tester's session had all 7 ANR stacks parked inside
     * NotificationManager.cancel on the MAIN thread, driven by 233
     * peer-disconnect events. Nothing about a status-bar notification needs
     * the main thread, so all repeated notification traffic goes through this
     * single background lane instead (one thread also serializes notify/cancel
     * ordering better than mixed main/coroutine callers ever did).
     */
    private val notificationHandlerThread = HandlerThread("notification-lane").apply { start() }
    private val notificationHandler = Handler(notificationHandlerThread.looper)
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * The REPLAY's own acquisition of [wakeLock], tracked apart from `isHeld`
     * because the lock is reference-counted and shared with the dashj path:
     * with the Tools dashj-sync diagnostic on, a peergroup and an SDK replay
     * coexist, so `isHeld` cannot say whose count is whose. Each owner releases
     * its own acquisition — the tick receiver on replay completion, [onDestroy]
     * for an interrupted replay, where one release used to cover two
     * acquisitions (review, 2026-09-22/23). See [ReplayWakeLock].
     */
    private val replayWakeLock = ReplayWakeLock(
        lock = {
            wakeLock?.let { lock ->
                object : ReplayWakeLockHandle {
                    override val isHeld: Boolean get() = lock.isHeld
                    override fun acquire() = lock.acquire()
                    override fun release() = lock.release()
                }
            }
        },
        sdkPath = { dashjHeldByCutover },
        replayDue = { replayWakeLockDue() },
        otherHolds = { replayWakeLockOtherHolds(System.currentTimeMillis()) }
    )
    private var peerConnectivityListener: PeerConnectivityListener? = null
    private var nm: NotificationManager? = null
    private val impediments: MutableSet<Impediment> = EnumSet.noneOf(
        Impediment::class.java
    )
    private var blockchainState: BlockchainState? =
        BlockchainState(null, 0, false, impediments, 0, 0, 0)
    private var notificationCount = 0
    private var notificationAccumulatedAmount = Coin.ZERO
    private val notificationAddresses: MutableList<Address> = LinkedList()
    private val transactionsReceived = AtomicInteger()
    private val mnListDiffsReceived = AtomicInteger()
    @Volatile
    private var serviceCreatedAt: Long = 0
    private var resetBlockchainOnShutdown = false
    // True only when ACTION_RESET_BLOCKCHAIN durably owed an SDK replay; gates
    // the rescan database clear (nothing else repopulates them).
    @Volatile
    private var sdkRescanOwedForReset = false
    // Set on Main by onStartCommand, read by the cleanup coroutine on IO.
    @Volatile
    private var deleteWalletFileOnShutdown = false

    // Settings to bypass dashj default dns seeds
    private val seedPeerDiscovery = SeedPeers(Constants.NETWORK_PARAMETERS)
    private val dnsDiscovery = DnsDiscovery(Constants.DNS_SEED, Constants.NETWORK_PARAMETERS)
    var peerDiscoveryList = ArrayList<PeerDiscovery>(2)
    private val executor: Executor = Executors.newSingleThreadExecutor()
    private var syncPercentage = 0 // 0 to 100%
    private var balance = Coin.ZERO
    private var foregroundService = ForegroundService.NONE

    /** When the SDK's durable height last moved; written by the tick only. */
    private val durableHeightTracker = DurableHeightTracker()

    /** Holds the sync-complete demotion while the idle rule holds the service (see the tick). */
    private val foregroundDemotionGate = ForegroundDemotionGate { sdkHoldsService(System.currentTimeMillis()) }

    /**
     * Whether an SDK engine start that is pending ([engineStartPendingHoldsService])
     * or in flight ([engineStartHoldsService]), or the SDK still saving the scan
     * ([durableLagHoldsService]), holds the service now. Read from the live
     * sources so it is current on any thread — the tick and the sync-complete
     * demotion share this one definition. Never reads the database, and never
     * true pre-cutover.
     */
    private fun sdkHoldsService(nowMs: Long): Boolean {
        if (!dashjHeldByCutover) return false
        if (engineStartPendingHoldsService(
                serviceCreatedAt,
                nowMs,
                l1ShadowSyncService.isEngineRunning(),
                sdkBindBlocked()
            )
        ) {
            return true
        }
        if (engineStartHoldsService(l1ShadowSyncService.engineStartingSinceMs(), nowMs)) return true
        val durableHeight = l1ShadowSyncService.durableSyncedHeight()
        return durableLagHoldsService(
            durableHeight,
            l1ShadowSyncService.engineCommittedHeight(),
            durableHeightTracker.msSinceChange(durableHeight, nowMs)
        )
    }

    /** Whether the SDK bind is blocked ("SDK setup pending"): nothing can start or replay. */
    private fun sdkBindBlocked(): Boolean =
        ::sdkBindRetryService.isInitialized && sdkBindRetryService.blocker.value != null

    // Background state tracking for Android 15 thread optimization
    private var isAppInBackground = false

    // KeyStore Status
    private var isKeyStoreHealthy = true

    // Risk Analyser for Transactions that is PeerGroup Aware
    private var riskAnalyzer: AllowLockTimeRiskAnalysis.Analyzer? = null
    private var defaultRiskAnalyzer = DefaultRiskAnalysis.FACTORY

    private fun handleMetadata(tx: Transaction) {
        serviceScope.launch {
            walletTransactionMetadataProvider.syncTransaction(tx)
        }
    }
    private val currentBlock = MutableStateFlow<StoredBlock?>(null)

    private val walletEventListener: ThrottlingWalletChangeListener =
        object : ThrottlingWalletChangeListener(
            APPWIDGET_THROTTLE_MS
        ) {
            override fun onThrottledWalletChanged() {
                updateAppWidget()
            }

            override fun onCoinsReceived(
                wallet: Wallet, tx: Transaction, prevBalance: Coin,
                newBalance: Coin
            ) {
                val bestChainHeight = blockChain!!.bestChainHeight
                val replaying =
                    bestChainHeight < config.bestChainHeightEver || config.isRestoringBackup
                val now = Date().time
                val blockChainHeadTime = blockChain!!.chainHead.header.time.time
                val insideTxExchangeRateTimeThreshold =
                    now - blockChainHeadTime < TX_EXCHANGE_RATE_TIME_THRESHOLD_MS
                log.info(
                    "onCoinsReceived: {}; rate: {}; replaying: {}; inside: {}, config: {}; will update {}",
                    tx.txId,
                    tx.exchangeRate,
                    replaying,
                    insideTxExchangeRateTimeThreshold,
                    tx.confidence.confidenceType,
                    tx.exchangeRate == null && (!replaying || insideTxExchangeRateTimeThreshold || tx.confidence.confidenceType == TransactionConfidence.ConfidenceType.PENDING)
                )

                // only set an exchange rate if the tx has no exchange rate and:
                //   1. the blockchain is not being rescanned nor the wallet is being restored OR
                //   2. the transaction is less than three hours old OR
                //   3. the transaction is not yet mined
                if (tx.exchangeRate == null && (!replaying
                            || insideTxExchangeRateTimeThreshold || tx.confidence.confidenceType == TransactionConfidence.ConfidenceType.PENDING)
                ) {
                    try {
                        val exchangeRate = exchangeRatesDao.getRateSync(
                            walletUIConfig.getExchangeCurrencyCodeBlocking()
                        )
                        if (exchangeRate != null) {
                            log.info("Setting exchange rate on received transaction.  Rate:  " + exchangeRate + " tx: " + tx.txId.toString())
                            // Set the rate on the in-memory tx only. Do NOT saveWallet() here:
                            // this callback runs inline under the wallet lock while commitTx() holds
                            // it, and a full save of a large wallet takes seconds — doing it here
                            // blocked the send path (purchase confirm dialog hung, tx not broadcast
                            // until restart) and, firing for every CoinJoin mixing tx, starved the
                            // lock. The exchange rate is non-critical and is persisted separately in
                            // the transaction metadata table.
                            tx.exchangeRate = ExchangeRate(Coin.COIN, exchangeRate.fiat.toDashjFiat())
                        }
                    } catch (e: Exception) {
                        log.error("Failed to get exchange rate", e)
                    }
                }
                transactionsReceived.incrementAndGet()
                val address = getWalletAddressOfReceived(tx, wallet)
                // Prefer the SDK-corrected net for the notification amount; falls back to dashj
                // for pre-cutover / non-SDK txs (see correctedNetValue). Resolved ONCE, here on
                // the wallet-listener thread, and threaded into passFilters below: the second
                // lookup that used to happen inside passFilters ran on the MAIN thread, where
                // Room throws and correctedNetValue fails soft to dashj's positive misread — so
                // the gate said "received" while this amount said "-0.0x", and a gift-card
                // purchase was announced as "Received -0.0x" (MO-995).
                val amount = correctedNetValue(tx, tx.getValue(wallet))
                val walletAuthored = isWalletAuthored(tx)
                val confidenceType = tx.confidence.confidenceType
                val isRestoringBackup = application.configuration.isRestoringBackup
                handler.post {
                    val isReplayedTx =
                        confidenceType == TransactionConfidence.ConfidenceType.BUILDING && (replaying || isRestoringBackup)
                    if (!isReplayedTx) {
                        if (passFilters(tx, wallet, amount, walletAuthored)) {
                            // resolveLabel is a ContentProvider query and
                            // nm.notify a binder IPC — notification lane, not
                            // main. All coins-received notification state is
                            // mutated on that single lane (see the cancel
                            // action in onStartCommand).
                            notificationHandler.post { notifyCoinsReceived(address, amount, tx.exchangeRate) }
                        }
                    }
                }
                maybeAddMonitoring(tx, wallet)
                handleMetadata(tx)
                handleContactPayments(tx)
                updateAppWidget()
            }

            override fun onCoinsSent(
                wallet: Wallet, tx: Transaction, prevBalance: Coin,
                newBalance: Coin
            ) {
                transactionsReceived.incrementAndGet()
                log.info("onCoinsSent: {}", tx.txId)
                if (AssetLockTransaction.isAssetLockTransaction(tx) && tx.purpose == Transaction.Purpose.UNKNOWN) {
                    // Handle credit function transactions (username creation, topup, invites)
                    val authExtension =
                        wallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension
                    val cftx = authExtension.getAssetLockTransaction(tx)
                    topUpRepository.handleSentAssetLockTransaction(cftx, tx.updateTime.time)

                    // TODO: if we detect a username creation that we haven't processed, should we?
                }
                maybeAddMonitoring(tx, wallet)
                handleMetadata(tx)
                updateAppWidget()
            }

            /**
             * The notification gate: should this transaction raise a
             * "coins received" notification?
             *
             * [walletAuthored] is threaded through rather than recomputed here
             * because our OWN send must never be announced as a receive —
             * see [shouldAnnounceCoinsReceived], which owns that decision and
             * is unit-tested against the corrected net amount.
             */
            private fun passFilters(
                tx: Transaction,
                wallet: Wallet,
                amount: Coin,
                walletAuthored: Boolean
            ): Boolean {
                // Our own send is never a receive, whatever value dashj puts on it. This is the
                // primary post-cutover gate: it holds even in the window where the SDK-corrected
                // net is not yet on disk and [amount] is still dashj's positive misread of the
                // +change output (see isWalletAuthored).
                //
                // [amount] is the SDK-corrected net resolved once on the wallet-listener thread
                // (see onCoinsReceived) — the SAME number the notification announces, so the gate
                // and the announced value can no longer disagree.
                if (!shouldAnnounceCoinsReceived(walletAuthored, amount)) {
                    if (walletAuthored) {
                        log.info("tx {} was authored by this wallet — not a receive, no notification", tx.txId)
                    }
                    return false
                }
                return true
            }
        }

    private var resetMNListsOnPeerGroupStart = false
    @SuppressLint("WrongConstant")
    private fun notifyCoinsReceived(
        address: Address?, amount: Coin,
        exchangeRate: ExchangeRate?
    ) {
        // FINAL belt: never announce a receive for a non-positive amount. Callers already gate on
        // the corrected net being positive; this keeps any future caller from rendering the
        // "Received -0.0x" push QA saw for a gift-card purchase (MO-995).
        if (amount.signum() <= 0) {
            log.info("not announcing a receive for the non-positive amount {}", amount.toFriendlyString())
            return
        }
        if (notificationCount == 1) nm!!.cancel(Constants.NOTIFICATION_ID_COINS_RECEIVED)
        notificationCount++
        notificationAccumulatedAmount = notificationAccumulatedAmount.add(amount)
        if (address != null && !notificationAddresses.contains(address)) notificationAddresses.add(
            address
        )
        val btcFormat = config.getFormat()
        val packageFlavor = packageInfoProvider.applicationPackageFlavor()
        var msgSuffix = if (packageFlavor != null) " [$packageFlavor]" else ""
        if (exchangeRate != null) {
            val format = Constants.LOCAL_FORMAT.code(
                0,
                PREFIX_ALMOST_EQUAL_TO + exchangeRate.fiat.getCurrencyCode()
            )
            msgSuffix += " " + format.format(exchangeRate.coinToFiat(notificationAccumulatedAmount))
        }
        val tickerMsg =
            (getString(R.string.notification_coins_received_msg, btcFormat.format(amount))
                    + msgSuffix)
        val msg = getString(
            R.string.notification_coins_received_msg,
            btcFormat.format(notificationAccumulatedAmount)
        ) + msgSuffix
        val text = StringBuilder()
        for (notificationAddress in notificationAddresses) {
            if (text.isNotEmpty()) text.append(", ")
            val addressStr = notificationAddress.toString()
            val label = AddressBookProvider.resolveLabel(applicationContext, addressStr)
            text.append(label ?: addressStr)
        }
        val notification = NotificationCompat.Builder(
            this,
            Constants.NOTIFICATION_CHANNEL_ID_TRANSACTIONS
        )
        notification.setSmallIcon(R.drawable.ic_dash_d_white)
        notification.setTicker(tickerMsg)
        notification.setContentTitle(msg)
        if (text.isNotEmpty()) {
            notification.setContentText(text)
        }
        notification.setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                createIntent(this),
                PendingIntent.FLAG_IMMUTABLE
            )
        )
        notification.setNumber(if (notificationCount == 1) 0 else notificationCount)
        notification.setWhen(System.currentTimeMillis())
        notification.setSound(Uri.parse("android.resource://" + packageName + "/" + R.raw.coins_received))
        nm!!.notify(Constants.NOTIFICATION_ID_COINS_RECEIVED, notification.build())
    }

    private val oldTransactionsToMonitor = ConcurrentHashMap<Sha256Hash, Transaction>()
    private var txConfidenceJob: Job? = null

    private fun updateTxConfidence() {
        application.wallet?.let { wallet ->
            val txesToRemove = arrayListOf<Sha256Hash>()
            oldTransactionsToMonitor.forEach { (_, tx) ->
                val transactionConfidence = tx.getConfidence(wallet.context)
                val shouldStopListening = if (transactionConfidence.confidenceType == TransactionConfidence.ConfidenceType.BUILDING) {
                    transactionConfidence.depthInBlocks = wallet.lastBlockSeenHeight - transactionConfidence.appearedAtChainHeight + 1
                    log.info(
                        "tx {}; {} == {}",
                        transactionConfidence.transactionHash,
                        transactionConfidence.depthInBlocks,
                        wallet.lastBlockSeenHeight - transactionConfidence.appearedAtChainHeight + 1
                    )

                    val requiredDepth = if (tx.isCoinBase) {
                        wallet.params.spendableCoinbaseDepth
                    } else {
                        CONFIRMED_DEPTH
                    }

                    val result = transactionConfidence.depthInBlocks >= requiredDepth
                    transactionConfidence.queueListeners(TransactionConfidence.Listener.ChangeReason.DEPTH)
                    result
                } else {
                    false
                }

                if (shouldStopListening) {
                    txesToRemove.add(transactionConfidence.transactionHash)
                }
            }
            txesToRemove.forEach {
                oldTransactionsToMonitor.remove(it)
            }
        }
    }

    private fun stopMonitoringOlderTransactions(wallet: Wallet) {
        if (wallet.isNotifyTxOnNextBlock) {
            return
        }
        log.info("stop monitoring {} old transactions", oldTransactionsToMonitor.size)
        oldTransactionsToMonitor.clear()
    }

    private fun monitorOlderTransactions(wallet: Wallet) {
        if (wallet.isNotifyTxOnNextBlock) {
            return
        }
        val transactions = wallet.getTransactions(true)
        transactions.forEach { tx ->
            maybeAddMonitoring(tx, wallet)
        }
        log.info("monitoring {} old transactions", oldTransactionsToMonitor.size)
    }

    private fun maybeAddMonitoring(tx: Transaction, wallet: Wallet) {
        if (wallet.isNotifyTxOnNextBlock) {
            return
        }
        val confidence = tx.getConfidence(wallet.context)
        val shouldMonitor = when (confidence.confidenceType) {
            TransactionConfidence.ConfidenceType.PENDING -> true
            TransactionConfidence.ConfidenceType.BUILDING -> when {
                tx.isCoinBase -> confidence.depthInBlocks < wallet.params.spendableCoinbaseDepth
                else -> confidence.depthInBlocks < 6
            }

            else -> false
        }
        if (shouldMonitor) {
            oldTransactionsToMonitor[tx.txId] = tx
        }
    }

    private inner class PeerConnectivityListener : PeerConnectedEventListener,
        PeerDisconnectedEventListener, SharedPreferences.OnSharedPreferenceChangeListener {
        private var peerCount = 0
        val stopped = AtomicBoolean(false)

        /** The latest peer count — whatever it is when the throttled update runs, wins. */
        private val latestPeerCount = AtomicInteger(0)

        /**
         * OFF-MAIN + COALESCED notification updates. The old code posted one
         * MAIN-thread NotificationManager call per peer event; a flapping
         * network delivered 233 of them and the blocked binder call
         * (system_server under load) was the parked frame in all 7 of the
         * mainnet tester's ANR stacks. The status bar does not need 233
         * updates: at most one per second, on the notification lane, reading
         * whatever the peer count is by then.
         */
        private val throttledUpdate = ThrottledRunner(
            NOTIFICATION_UPDATE_MIN_INTERVAL_MS,
            { runnable, delayMs -> notificationHandler.postDelayed(runnable, delayMs) },
            { SystemClock.uptimeMillis() }
        ) { updateNotificationAndBroadcast() }

        init {
            config.registerOnSharedPreferenceChangeListener(this)
        }

        fun stop() {
            stopped.set(true)
            config.unregisterOnSharedPreferenceChangeListener(this)
            // The final cancel is a binder call too — keep it off the caller
            // (onDestroy runs on main) and behind any in-flight notify, so the
            // notification cannot be resurrected after the cancel.
            notificationHandler.post {
                try {
                    nm!!.cancel(Constants.NOTIFICATION_ID_CONNECTED)
                } catch (t: Throwable) {
                    log.warn("failed to cancel connectivity notification on stop", t)
                }
            }
        }

        override fun onPeerConnected(peer: Peer, peerCount: Int) {
            this.peerCount = peerCount
            changed(peerCount)
        }

        override fun onPeerDisconnected(peer: Peer, peerCount: Int) {
            this.peerCount = peerCount
            changed(peerCount)
        }

        override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
            if (Configuration.PREFS_KEY_CONNECTIVITY_NOTIFICATION == key) changed(peerCount)
        }

        private fun changed(numPeers: Int) {
            if (stopped.get()) return
            // The network-status flip is cheap in-memory state — keep it
            // immediate and per-event.
            blockchainStateDataProvider.setConnectedPeerCount(numPeers)
            val networkStatus = blockchainStateDataProvider.getNetworkStatus()
            if (numPeers > 0 && networkStatus == NetworkStatus.CONNECTING) blockchainStateDataProvider.setNetworkStatus(
                NetworkStatus.CONNECTED
            ) else if (numPeers == 0 && networkStatus == NetworkStatus.DISCONNECTING) blockchainStateDataProvider.setNetworkStatus(
                NetworkStatus.DISCONNECTED
            )
            latestPeerCount.set(numPeers)
            throttledUpdate.schedule()
        }

        /** Runs on the notification lane, at most once per interval. */
        @SuppressLint("WrongConstant")
        private fun updateNotificationAndBroadcast() {
            if (stopped.get()) return
            val numPeers = latestPeerCount.get()
            try {
                val connectivityNotificationEnabled = config.connectivityNotificationEnabled
                if (!connectivityNotificationEnabled || numPeers == 0) {
                    nm!!.cancel(Constants.NOTIFICATION_ID_CONNECTED)
                } else {
                    val notification = Notification.Builder(this@BlockchainServiceImpl)
                    notification.setSmallIcon(
                        R.drawable.stat_sys_peers,
                        if (numPeers > 4) 4 else numPeers
                    )
                    notification.setContentTitle(getString(R.string.app_name))
                    notification.setContentText(
                        getString(
                            R.string.notification_peers_connected_msg,
                            numPeers
                        )
                    )
                    notification.setContentIntent(
                        PendingIntent.getActivity(
                            this@BlockchainServiceImpl, 0,
                            createIntent(this@BlockchainServiceImpl), PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                    notification.setWhen(System.currentTimeMillis())
                    notification.setOngoing(true)
                    nm!!.notify(Constants.NOTIFICATION_ID_CONNECTED, notification.build())
                }
            } catch (t: Throwable) {
                // A notification must never take the peer machinery down.
                log.warn("connectivity notification update failed", t)
            }

            // send broadcast (LocalBroadcastManager delivers on its own
            // executor — safe from this thread)
            broadcastPeerState(numPeers)
        }
    }

    private abstract inner class MyDownloadProgressTracker
        : DownloadProgressTracker(Constants.SYNC_FLAGS.contains(MasternodeSync.SYNC_FLAGS.SYNC_BLOCKS_AFTER_PREPROCESSING)), OnPreBlockProgressListener

    private val timeoutErrorListener = TimeoutErrorListener { error, peer ->
        log.info("handling timeout error due to $error from $peer")
        when (error) {
            TimeoutError.BLOCKSTORE_MEMORY_ACCESS -> {
                serviceScope.launch {
                    if (serviceConfig.get(BLOCKCHAIN_STORE_MEMORY_FAILURE) != true) {
                        serviceConfig.set(BLOCKCHAIN_STORE_MEMORY_FAILURE, true)
                        log.warn("BLOCKSTORE_MEMORY_ACCESS timeout detected - forcing shutdown and scheduling restart in 1 minute")
                        analyticsService.logError(Exception("Blockstore memory stalled"))
                        // Force immediate shutdown. Owed when refused: the
                        // memory-failure flag above makes this branch one-shot.
                        // The restart is armed with the stop that actually lands
                        // (this one, or the owed one a newer command honours).
                        withContext(Dispatchers.Main) {
                            stopSelfForRecovery("blockstore memory stall", mustStop = true)
                        }
                    }
                }
            }
            TimeoutError.UNKNOWN -> {

            }
            else -> {}
        }
    }

    @SuppressLint("WrongConstant")
    /**
     * Phase 1b item 11: wait for the PREVIOUS service instance to finish its
     * cleanup. Awaits an active [cleanupDeferred] and also any destroy that
     * onDestroy has scheduled but whose coroutine has not created the
     * deferred yet ([pendingDestroys]). Returns false on timeout.
     */
    private suspend fun awaitPreviousInstanceCleanup(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val active = cleanupDeferred?.takeIf { it.isActive }
                if (active != null) {
                    active.await()
                    continue
                }
                if (!pendingDestroys.isPending() && !isCleaningUp.get()) break
                delay(100)
            }
            true
        } != null

    private fun isFileLockException(x: Throwable): Boolean =
        x.cause?.javaClass?.simpleName?.contains("OverlappingFileLockException") == true ||
            x.message?.contains("OverlappingFileLockException") == true ||
            x.message?.contains("FileLock") == true

    /**
     * Phase 1b item 11: open a dashj SPV blockstore, and if the previous
     * service instance still holds its file lock (its shutdown serializes the
     * whole wallet before closing — 62 MB on the reference install), wait for
     * that cleanup and retry instead of failing the start. Five starts died
     * this way on 2026-09-16, each costing a replay restart. A non-lock
     * failure (corruption) propagates unchanged to the caller's handling.
     */
    private suspend fun openBlockStoreWaitingForLock(file: File, what: String): SPVBlockStore {
        var attempt = 0
        while (true) {
            try {
                return SPVBlockStore(Constants.NETWORK_PARAMETERS, file)
            } catch (x: BlockStoreException) {
                if (!isFileLockException(x) || attempt >= BLOCKSTORE_LOCK_RETRIES) throw x
                attempt++
                log.warn(
                    "{} blockstore is still file-locked by the previous service instance " +
                        "(attempt {}/{}) — waiting up to {} ms for its cleanup before retrying",
                    what, attempt, BLOCKSTORE_LOCK_RETRIES, BLOCKSTORE_LOCK_WAIT_MS
                )
                if (!awaitPreviousInstanceCleanup(BLOCKSTORE_LOCK_WAIT_MS)) {
                    delay(500)
                }
            }
        }
    }

    /**
     * Phase 1b item 9 (docs/upgrade-memory-and-sync-plan.md): the one-minute
     * restart alarm is the FALLBACK for a replay the service did not choose
     * to abandon. Item 7 keeps the service alive through idle stretches, so
     * a teardown while `replaying` is still true means the OS or a failure
     * stopped it: onTrimMemory, the Android 15 dataSync 6-hour timeout, a
     * "cleanup did not complete" bail-out in onCreate, an uncaught init
     * error. Before, the alarm was armed only on the idle path, and on the
     * SDK path `replaying` was hard-coded false, so restarts waited for the
     * 15-minute job or the user (5 to 18 minutes on the reference install,
     * each costing up to 155,000 blocks of watermark).
     *
     * Not armed for deliberate stops: a wallet wipe, a rescan (the reset flow
     * restarts the service itself), or the "SDK setup pending" state, where
     * nothing can replay until the device is unlocked (the unlock receiver
     * and the foreground edge restart it). Those teardowns, and any teardown
     * with no replay in progress, RETIRE the alarm instead — it repeats
     * every fifteen minutes until something does ([decideOnReplayRestartAlarm]).
     * Runs on the main thread at the top of onDestroy so a hung cleanup
     * cannot prevent it. Never throws.
     */
    private fun rescheduleIfReplayInterrupted() {
        try {
            val replaying = blockchainState?.replaying == true
            val deliberateStop = deleteWalletFileOnShutdown || resetBlockchainOnShutdown
            val bindBlocked = ::sdkBindRetryService.isInitialized && sdkBindRetryService.blocker.value != null
            when (
                decideOnReplayRestartAlarm(
                    initCompleted, replaying, deliberateStop, bindBlocked, recoveryRestartRequested
                )
            ) {
                ReplayRestartAlarmAction.LEAVE ->
                    if (recoveryRestartRequested && initCompleted) {
                        log.info("this instance asked for a recovery restart — leaving the restart alarm armed")
                    } else {
                        log.info("service never finished initialising — leaving the replay restart alarm as it is")
                    }
                ReplayRestartAlarmAction.RETIRE -> {
                    val why = when {
                        deliberateStop -> "replay interrupted by a deliberate wipe/reset"
                        bindBlocked ->
                            "replay flagged but the SDK bind is blocked (${sdkBindRetryService.blocker.value}); " +
                                "the unlock receiver / app foreground restart the service"
                        else -> "no replay in progress"
                    }
                    cancelReplayRestartAlarm(application, why)
                }
                ReplayRestartAlarmAction.ARM -> {
                    log.warn(
                        "service stopping with a replay in progress ({}%) — arming the one-minute restart " +
                            "so the scan resumes without waiting for the periodic job",
                        blockchainState?.percentageSync
                    )
                    rescheduleService()
                }
            }
        } catch (t: Throwable) {
            log.warn("could not arm or retire the replay restart alarm", t)
        }
    }

    /**
     * ALARM-DIAG (§28). Record what was armed and, critically, whether this
     * device holds the battery-optimisation exemption.
     *
     * Both schedulers use `setInexactRepeating`, and only EXACT alarms are on
     * Android's background FGS-start exemption list. The one other exemption
     * that applies here is the user-granted battery-optimisation whitelist. So
     * on an exempt device the alarm start works and on a default device it
     * should not — which is the whole question §28 could not settle, because
     * every emulator used for testing happened to be whitelisted.
     */
    private fun logAlarmDiagnostics(reason: String, whenMs: Long) {
        val exempt = try {
            (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                .isIgnoringBatteryOptimizations(packageName)
        } catch (t: Throwable) {
            null
        }
        log.info(
            "ALARM-DIAG armed reason={} at={} exact=false batteryOptimisationExempt={} — " +
                "if no matching 'started by alarm' line follows, the background FGS start was refused",
            reason, Date(whenMs), exempt?.toString() ?: "unknown"
        )
    }

    /**
     * Set when this instance arms the restart alarm because it is about to
     * stop itself and wants to come back ([requestRecoveryRestart]), so its
     * own teardown leaves that alarm alone (see [decideOnReplayRestartAlarm]).
     */
    @Volatile
    private var recoveryRestartRequested = false

    /**
     * Set while a recovery stop ([stopSelfForRecovery] with `mustStop`) is owed after the gate
     * refused it, so the command that honours it arms the restart then. Main thread only.
     */
    private var owedRecoveryRestart = false

    /**
     * The previous instance's cleanup is stuck, so this instance will never initialise: release the
     * init latch so queued commands stop waiting. Main thread.
     */
    internal fun releaseInitLatchForStuckCleanup() {
        // BEFORE the latch: the commands it releases may run before [stopForStuckCleanup] does,
        // and they must stop as the recovery stop, not through the plain "wallet not initialized"
        // stop, which arms nothing. Both are on Main, so a released command always sees the debt.
        selfStopGate.oweStop(STUCK_CLEANUP_STOP_REASON)
        owedRecoveryRestart = true
        if (onCreateCompleted.isActive) {
            onCreateCompleted.complete(Unit)
        }
    }

    /**
     * The recovery stop for a stuck previous cleanup. A MUST-stop: refused (a newer start is
     * queued), it stays owed together with its restart, and the command that honours it arms the
     * restart with the stop that lands. Already honoured by a command the latch released: nothing
     * left to do. Main thread.
     */
    internal fun stopForStuckCleanup(): Boolean {
        if (selfStopGate.owedStopReason == null) {
            log.info("the stuck-cleanup recovery stop was already honoured by a released command")
            return true
        }
        return stopSelfForRecovery(STUCK_CLEANUP_STOP_REASON, mustStop = true)
    }

    /** Arms the restart for an instance that is about to stop itself and must come back. */
    private fun requestRecoveryRestart() {
        recoveryRestartRequested = true
        rescheduleService()
    }

    /**
     * A self-stop that must bring the service back (memory pressure, a blockstore stall, a
     * previous instance's cleanup still running). It goes through [stopSelfIfNoNewerStart] like
     * every other self-stop, and arms the recovery restart only when the system ACCEPTED the
     * stop. A refused stop means a newer start is about to run this instance: arming then would
     * leave a stray alarm and a [recoveryRestartRequested] flag that would make a later, unrelated
     * teardown keep it. A refused [mustStop] stays owed, and so does its restart: the command that
     * honours it arms the restart with the stop that actually lands. Main thread.
     *
     * @return true when the system accepted the stop.
     */
    internal fun stopSelfForRecovery(reason: String, mustStop: Boolean = false): Boolean {
        val stopped = stopSelfIfNoNewerStart(reason, mustStop)
        if (stopped) {
            owedRecoveryRestart = false
            // Before onDestroy, which the system posts after an accepted stop, reads the flag.
            requestRecoveryRestart()
        } else if (mustStop) {
            owedRecoveryRestart = true
        }
        return stopped
    }

    private fun rescheduleService() {
        // Schedule restart in 1 minute
        val restartTime = armReplayRestartAlarm(application)
        log.info("Scheduled service restart in 1 minute at {}", Date(restartTime))
        logAlarmDiagnostics("restart-15min", restartTime)
    }

    private val blockchainDownloadListener: MyDownloadProgressTracker =
        object : MyDownloadProgressTracker() {
            val watch = Stopwatch.createUnstarted()
            private val lastMessageTime = AtomicLong(0)
            private var throttleDelay: Long = -1

            override fun onHeadersDownloadStarted(peer: Peer?, blocksLeft: Int) {
                super.onHeadersDownloadStarted(peer, blocksLeft)
            }

            override fun onChainDownloadStarted(peer: Peer?, blocksLeft: Int) {
                super.onChainDownloadStarted(peer, blocksLeft)
                if (!watch.isRunning) {
                    watch.start();
                }
            }

            override fun onBlocksDownloaded(
                peer: Peer, block: Block, filteredBlock: FilteredBlock?,
                blocksLeft: Int
            ) {
                super.onBlocksDownloaded(peer, block, filteredBlock, blocksLeft)
                postOrPostDelayed()
            }

            override fun onHeadersDownloaded(
                peer: Peer, block: Block,
                blocksLeft: Int
            ) {
                super.onHeadersDownloaded(peer, block, blocksLeft)
                postOrPostDelayed()
            }

            private val runnable = Runnable {
                lastMessageTime.set(System.currentTimeMillis())
                log.debug("Runnable % = $syncPercentage")
                config.maybeIncrementBestChainHeightEver(blockChain!!.chainHead.height)
                config.maybeIncrementBestHeaderHeightEver(headerChain!!.chainHead.height)
                if (config.isRestoringBackup) {
                    val timeAgo =
                        System.currentTimeMillis() - blockChain!!.chainHead.header.timeSeconds * 1000
                    //if the app was restoring a backup from a file or seed and block chain is nearly synced
                    //then turn off the restoring indicator
                    if (timeAgo < DateUtils.DAY_IN_MILLIS) {
                        config.isRestoringBackup = false
                    }
                }
                // this method is always called after progress or doneDownload
                updateBlockchainState()
            }

            /*
            This method is called by super.onBlocksDownloaded when the percentage
            of the chain downloaded is 0.0, 1.0, 2.0, 3.0 .. 99.0% (whole numbers)

            The pct value is relative to the blocks that need to be downloaded to sync,
            rather than the relative to the entire blockchain.
         */
            override fun progress(pct: Double, blocksLeft: Int, date: Date) {
                super.progress(pct, blocksLeft, date)
                syncPercentage = if (pct > 0.0) pct.toInt() else 0
                log.info("progress {}", syncPercentage)
                if (syncPercentage > 100) {
                    syncPercentage = 100
                }
            }

            /** This method is called by super.onBlocksDownloaded when the percentage
             *  of the chain downloaded is 100.0% (completely done)
             */
            override fun doneDownload() {
                super.doneDownload()
                if (watch.isRunning) {
                    watch.stop()
                }
                log.info("DoneDownload {} in {}", syncPercentage, watch)
                // if the chain is already synced from a previous session, then syncPercentage = 0
                // set to 100% so that observers will see that sync is completed
                syncPercentage = 100
                updateBlockchainState()
                if (Constants.SUPPORTS_PLATFORM) {
                    serviceScope.launch {
                        identityRepo.updateFrequentContacts()
                    }
                }
            }

            override fun onMasterNodeListDiffDownloaded(
                stage: MasternodeListDownloadedListener.Stage,
                mnlistdiff: SimplifiedMasternodeListDiff?
            ) {
                log.info("masternodeListDiffDownloaded:$stage")
                if (peerGroup != null && peerGroup!!.syncStage == PeerGroup.SyncStage.MNLIST) {
                    super.onMasterNodeListDiffDownloaded(stage, mnlistdiff)
                    startPreBlockPercent = syncPercentage
                    mnListDiffsReceived.incrementAndGet()
                    postOrPostDelayed()
                }
            }

            private fun postOrPostDelayed() {
                delayHandler.removeCallbacksAndMessages(null)
                if (throttleDelay == -1L) {
                    throttleDelay =
                        if (application.isLowRamDevice()) BLOCKCHAIN_STATE_BROADCAST_THROTTLE_MS else BLOCKCHAIN_STATE_BROADCAST_THROTTLE_MS / 4
                }
                val now = System.currentTimeMillis()
                if (now - lastMessageTime.get() > throttleDelay) {
                    delayHandler.post(runnable)
                } else {
                    delayHandler.postDelayed(runnable, throttleDelay)
                }
            }

            var totalPreblockStages = PreBlockStage.UpdateTotal.value
            var startPreBlockPercent = 0
            var lastPreBlockStage = PreBlockStage.None
            override fun onPreBlockProgressUpdated(stage: PreBlockStage) {
                if (stage == PreBlockStage.Starting && lastPreBlockStage == PreBlockStage.None) {
                    startPreBlockPercent = syncPercentage
                }
                if (preBlocksWeight > 0.99) {
                    startPreBlockPercent = 0
                }
                if (stage == PreBlockStage.StartRecovery && lastPreBlockStage == PreBlockStage.None) {
                    startPreBlockPercent = syncPercentage
                    if (preBlocksWeight <= 0.10) setPreBlocksWeight(0.20)
                }
                var increment = preBlocksWeight * stage.value * 100.0 / PreBlockStage.Complete.value
                if (increment > preBlocksWeight * 100) increment = preBlocksWeight * 100
                log.debug("PreBlockDownload: " + increment + "%..." + preBlocksWeight + " " + stage.name + " " + peerGroup!!.syncStage.name)
                if (peerGroup != null && peerGroup!!.syncStage == PeerGroup.SyncStage.PREBLOCKS) {
                    syncPercentage = max(syncPercentage.toDouble(), startPreBlockPercent + increment).toInt()
                    log.info("PreBlockDownload: " + syncPercentage + "%..." + stage.name)
                    postOrPostDelayed()
                }
                lastPreBlockStage = stage
            }
        }
    private var networkCallbackRegistered = false
    private lateinit var networkCallback: ConnectivityManager.NetworkCallback
    /** The default network's verdict; touched only under [ImpedimentGate]'s lock. */
    private val defaultNetwork = DefaultNetworkTracker<Network>()
    /** Serializes changes to [impediments] and decides the start-up connectivity seed. */
    private val impedimentGate = ImpedimentGate()
    /**
     * The network callbacks' work, one at a time in delivery order. Each used to
     * launch onto the multi-threaded IO pool, so an `onLost` could be processed
     * before the `onAvailable` it follows and leave a lost network counted as
     * available — online with no network.
     */
    private val networkEventDispatcher = Dispatchers.IO.limitedParallelism(1)
    private inner class NetworkCallbackImpl : ConnectivityManager.NetworkCallback() {
        init {
            // Setup security health monitoring
            securityFunctions.observeHealth().observe(this@BlockchainServiceImpl) { status ->
                isKeyStoreHealthy = status.isHealthy
                impedimentGate.update {
                    if (isKeyStoreHealthy) {
                        impediments.remove(Impediment.SECURITY)
                    } else {
                        impediments.add(Impediment.SECURITY)
                    }
                }
                updateBlockchainStateImpediments()
                check()
            }
        }

        override fun onAvailable(network: Network) {
            serviceScope.launch(networkEventDispatcher) {
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                val hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                val hasValidated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

                if (log.isInfoEnabled) {
                    val s = StringBuilder("network available: ")
                        .append(network)
                    if (capabilities != null) {
                        s.append(", hasInternet: ").append(hasInternet)
                        s.append(", validated: ").append(hasValidated)
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            s.append(", type: WiFi")
                        } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            s.append(", type: Cellular")
                        } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                            s.append(", type: Ethernet")
                        }
                    }
                    log.info(s.toString())
                }

                // The NEW default network: its own capabilities decide, usable or not.
                val usable = capabilities?.let { hasInternet && hasValidated }
                val offline = impedimentGate.networkCallbackUpdate {
                    defaultNetwork.onAvailable(network, usable).also(::applyNetworkVerdict)
                }
                if (offline != null) {
                    updateBlockchainStateImpediments()
                    check()
                }
            }
        }

        override fun onLost(network: Network) {
            serviceScope.launch(networkEventDispatcher) {
                // Offline only if this is still the default network: a lost former
                // default whose successor was already reported says nothing.
                val offline = impedimentGate.networkCallbackUpdate {
                    defaultNetwork.onLost(network).also(::applyNetworkVerdict)
                }
                log.info("network lost: $network, {}", if (offline == true) "no default network" else "not the default")
                if (offline != null) {
                    updateBlockchainStateImpediments()
                    check()
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            serviceScope.launch(networkEventDispatcher) {
                val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val hasValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

                if (log.isInfoEnabled) {
                    val s = StringBuilder("network capabilities changed: ")
                        .append(network)
                        .append(", hasInternet: ").append(hasInternet)
                        .append(", validated: ").append(hasValidated)
                    log.info(s.toString())
                }

                // An update for a network that is not the tracked default says nothing.
                val offline = impedimentGate.networkCallbackUpdate {
                    defaultNetwork.onCapabilitiesChanged(network, hasInternet && hasValidated)
                        .also(::applyNetworkVerdict)
                }
                if (offline != null) {
                    updateBlockchainStateImpediments()
                    check()
                }
            }
        }

        override fun onUnavailable() {
            super.onUnavailable()
            serviceScope.launch(networkEventDispatcher) {
                log.info("network unavailable - no network satisfies request")
                impedimentGate.networkCallbackUpdate {
                    impediments.add(Impediment.NETWORK)
                    true // offline: a verdict, which supersedes the start-up seed
                }
                updateBlockchainStateImpediments()
                check()
            }
        }

        /** Inside [ImpedimentGate.networkCallbackUpdate]: true offline, false online, null no change. */
        private fun applyNetworkVerdict(offline: Boolean?) {
            when (offline) {
                true -> impediments.add(Impediment.NETWORK)
                false -> impediments.remove(Impediment.NETWORK)
                null -> Unit
            }
        }

        fun check() {
            serviceScope.launch {
                try {
                    // make sure that onCreate is finished
                    onCreateCompleted.await()
                    log.info("acquiring check() mutex")

                    // Use withLock to guarantee mutex release even if coroutine is cancelled
                    checkMutex.withLock {
                        try {
                            checkService()
                        } catch (e: Exception) {
                            log.error("checkService() failed with exception", e)
                            // Don't rethrow - we want to ensure clean mutex release
                        }
                    }
                    log.info("releasing check() mutex")
                } catch (e: Exception) {
                    log.error("check() failed", e)
                }
            }
        }

        @SuppressLint("Wakelock")
        private suspend fun checkService() {
            log.info("check()")
            val wallet = application.wallet
            if (impediments.isEmpty() && peerGroup == null) {
                if (!dashjEngineMayStart) {
                    // The SDK owns L1 on every install; the dashj peergroup
                    // starts only for the Tools › dashj sync diagnostic (never
                    // two live SPV engines for one user, unless the user asks).
                    log.info("cutover committed — holding the dashj L1 engine; SDK owns L1 this launch")
                    return
                }
                log.debug("acquiring wakelock")
                wakeLock!!.acquire()

                // consistency check
                val walletLastBlockSeenHeight = wallet!!.lastBlockSeenHeight
                val bestChainHeight = blockChain!!.bestChainHeight
                if (walletLastBlockSeenHeight != -1 && walletLastBlockSeenHeight != bestChainHeight) {
                    val message =
                        ("wallet/blockchain out of sync: " + walletLastBlockSeenHeight + "/"
                                + bestChainHeight)
                    log.error(message)
                    CrashReporter.saveBackgroundTrace(
                        RuntimeException(message),
                        packageInfoProvider.packageInfo
                    )
                }
                propagateContext()
                dashSystemService.system.initDashSync(getDir("masternode", MODE_PRIVATE).absolutePath)
                log.info("starting peergroup")
                peerGroup = PeerGroup(Constants.NETWORK_PARAMETERS, blockChain, headerChain)
                if (Constants.SUPPORTS_PLATFORM) {
                    platformRepo.platform.setMasternodeListManager(dashSystemService.system.masternodeListManager)
                    resumeSdkEngines()
                }
                if (resetMNListsOnPeerGroupStart) {
                    resetMNListsOnPeerGroupStart = false
                    dashSystemService.system.masternodeListManager.setBootstrap(
                        mnlistinfoBootStrapStream,
                        qrinfoBootStrapStream,
                        SimplifiedMasternodeListManager.SMLE_VERSION_FORMAT_VERSION
                    )
                    resetMNLists(true)
                }
                peerGroup!!.setDownloadTxDependencies(0) // recursive implementation causes StackOverflowError
                // FUNDS GATE: the DashPay friend-key-chain lookahead is derived
                // off the wallet-load critical path (FriendKeyChainLookahead —
                // it is what made a 2.5MB wallet take minutes to open). The
                // bloom filter / watched-script set peers ever see is computed
                // from `addWallet` onwards, so the deferred keys must all exist
                // BEFORE this line: that makes received-funds detection
                // identical to deriving them inside the parse. This runs on the
                // service's background check() thread, never the main thread.
                if (!FriendKeyChainLookahead.awaitComplete()) {
                    log.error(
                        "starting the peergroup with the DashPay friend key chain lookahead incomplete " +
                            "({} of {} chains) — a contact payment beyond the derived window may need a rescan",
                        FriendKeyChainLookahead.completedCount(), FriendKeyChainLookahead.deferredCount()
                    )
                } else if (FriendKeyChainLookahead.deferredCount() > 0) {
                    log.info(
                        "DashPay friend key chain lookahead complete before peergroup start: {} chains in {}ms",
                        FriendKeyChainLookahead.completedCount(), FriendKeyChainLookahead.completionMs()
                    )
                }
                peerGroup!!.addWallet(wallet)
                dashSystemService.system.addWallet(wallet)
                peerGroup!!.setUserAgent(Constants.USER_AGENT, packageInfoProvider.versionName)
                log.info("Adding PeerConnectivityListener to peerGroup: listener={}, stopped={}",
                    peerConnectivityListener, peerConnectivityListener?.stopped?.get())
                peerGroup!!.addConnectedEventListener(peerConnectivityListener)
                peerGroup!!.addDisconnectedEventListener(peerConnectivityListener)
                peerGroup!!.addTimeoutErrorListener(executor, timeoutErrorListener)
                log.info("Successfully added peer listeners to peerGroup")
                val maxConnectedPeers = application.maxConnectedPeers()
                val trustedPeerHost = config.trustedPeerHost
                val hasTrustedPeer = trustedPeerHost != null
                val connectTrustedPeerOnly = hasTrustedPeer && config.trustedPeerOnly
                peerGroup!!.maxConnections = if (connectTrustedPeerOnly) 1 else maxConnectedPeers
                peerGroup!!.maxStalls = 1000
                peerGroup!!.setStallThreshold(30, 5 * Block.HEADER_SIZE)
                peerGroup!!.setConnectTimeoutMillis(Constants.PEER_TIMEOUT_MS)
                peerGroup!!.setPeerDiscoveryTimeoutMillis(Constants.PEER_DISCOVERY_TIMEOUT_MS.toLong())
                // REVERTED to dashj's own default (false) in 11.10.58 — this was
                // true since 11.10.x. The tester's session hit a repeated
                // Peer.processHeaders:800 IllegalStateException → peer-close
                // cascade: a pre-existing dashj headers-download state-machine
                // bug (a STALE headersDownloadedFuture flips vDownloadHeaders
                // while a getheaders2 request is still in flight; reported
                // upstream as dashj PR #132 in 2020, no fix in 22.0.4 or
                // master). Compressed headers don't CAUSE the race, but they
                // enlarge its window 4x (MAX_HEADERS 8000 vs 2000) and add the
                // processHeaders2 entry path. false removes that path entirely
                // and restores the 11.9-and-earlier configuration.
                peerGroup!!.isUseCompressedHeaders = false
                peerGroup!!.addPeerDiscovery(object : PeerDiscovery {
                    //Keep Original code here for now
                    //private final PeerDiscovery normalPeerDiscovery = MultiplexingDiscovery
                    //        .forServices(Constants.NETWORK_PARAMETERS, 0);
                    private val normalPeerDiscovery: PeerDiscovery =
                        MultiplexingDiscovery(Constants.NETWORK_PARAMETERS, peerDiscoveryList)

                    @Throws(PeerDiscoveryException::class)
                    override fun getPeers(
                        services: Long, timeoutValue: Long,
                        timeoutUnit: TimeUnit
                    ): Array<InetSocketAddress> {
                        val peers: MutableList<InetSocketAddress> = LinkedList()
                        var needsTrimPeersWorkaround = false
                        if (hasTrustedPeer) {
                            log.info(
                                "trusted peer '" + trustedPeerHost + "'" + if (connectTrustedPeerOnly) " only" else ""
                            )
                            val addr = InetSocketAddress(
                                trustedPeerHost,
                                Constants.NETWORK_PARAMETERS.port
                            )
                            if (addr.address != null) {
                                peers.add(addr)
                                needsTrimPeersWorkaround = true
                            }
                        }
                        if (!connectTrustedPeerOnly) {
                            // First use the masternode list that is included
                            try {
                                val mnlist = dashSystemService.system.masternodeListManager.listAtChainTip
                                val discovery = MasternodePeerDiscovery(mnlist)
                                peers.addAll(
                                    listOf(
                                        *discovery.getPeers(
                                            services,
                                            timeoutValue,
                                            timeoutUnit
                                        )
                                    )
                                )
                            } catch (x: PeerDiscoveryException) {
                                //swallow and continue with another method of connection
                                log.info("DMN List peer discovery failed: " + x.message)
                            }

                            // default masternode list
                            if (peers.size < MINIMUM_PEER_COUNT) {
                                val defaultMNList =
                                    Constants.NETWORK_PARAMETERS.defaultMasternodeList
                                if (defaultMNList != null && defaultMNList.isNotEmpty()) {
                                    log.info("DMN peer discovery returned less than 16 nodes.  Adding default DMN peers to the list to increase connections")
                                    val discovery = MasternodePeerDiscovery(
                                        defaultMNList,
                                        Constants.NETWORK_PARAMETERS.port
                                    )
                                    peers.addAll(
                                        listOf(
                                            *discovery.getPeers(
                                                services,
                                                timeoutValue,
                                                timeoutUnit
                                            )
                                        )
                                    )

                                    // use EvoNodes if the network is small
                                    if (peers.size < MINIMUM_PEER_COUNT) {
                                        val defaultEvoNodeList =
                                            Constants.NETWORK_PARAMETERS.defaultHPMasternodeList
                                        val discoveryEvo = MasternodePeerDiscovery(
                                            defaultEvoNodeList,
                                            Constants.NETWORK_PARAMETERS.port
                                        )
                                        peers.addAll(
                                            listOf(
                                                *discoveryEvo.getPeers(
                                                    services,
                                                    timeoutValue,
                                                    timeoutUnit
                                                )
                                            )
                                        )
                                    }
                                } else {
                                    log.info("DNS peer discovery returned less than 16 nodes.  Unable to add seed peers (it is not specified for this network).")
                                }
                            }

                            // seed nodes
                            if (peers.size < MINIMUM_PEER_COUNT) {
                                if (Constants.NETWORK_PARAMETERS.addrSeeds != null) {
                                    log.info("Static DMN peer discovery returned less than 16 nodes.  Adding seed peers to the list to increase connections")
                                    peers.addAll(
                                        listOf(
                                            *seedPeerDiscovery.getPeers(
                                                services,
                                                timeoutValue,
                                                timeoutUnit
                                            )
                                        )
                                    )
                                } else {
                                    log.info("DNS peer discovery returned less than 16 nodes.  Unable to add seed peers (it is not specified for this network).")
                                }
                            }
                            if (peers.size < MINIMUM_PEER_COUNT) {
                                log.info("Masternode peer discovery returned less than 16 nodes.  Adding DMN peers to the list to increase connections")
                                try {
                                    peers.addAll(
                                        listOf(
                                            *normalPeerDiscovery.getPeers(
                                                services,
                                                timeoutValue,
                                                timeoutUnit
                                            )
                                        )
                                    )
                                } catch (x: PeerDiscoveryException) {
                                    //swallow and continue with another method of connection, if one exists.
                                    log.info("DNS peer discovery failed: " + x.message)
                                    if (x.cause != null) log.info("cause:  " + x.cause!!.message)
                                }
                            }
                        }

                        // workaround because PeerGroup will shuffle peers
                        if (needsTrimPeersWorkaround) while (peers.size >= maxConnectedPeers) peers.removeAt(
                            peers.size - 1
                        )
                        return peers.toTypedArray<InetSocketAddress>()
                    }

                    override fun shutdown() {
                        normalPeerDiscovery.shutdown()
                    }
                })
                peerGroup!!.addPreBlocksDownloadListener(executor, preBlocksDownloadListener)
                // Use our custom risk analysis that allows v2 tx with absolute LockTime
                riskAnalyzer = AllowLockTimeRiskAnalysis.Analyzer(
                    peerGroup!!
                )
                wallet.riskAnalyzer = riskAnalyzer

                // start peergroup
                blockchainStateDataProvider.setNetworkStatus(NetworkStatus.CONNECTING)
                peerGroup!!.startAsync()
                peerGroup!!.startBlockChainDownload(blockchainDownloadListener)
                platformSyncService.addPreBlockProgressListener(blockchainDownloadListener)
            } else if (impediments.isNotEmpty() && peerGroup != null) {
                stopPeerGroup()
            }
        }

        /**
         * Full dashj peergroup teardown (extracted from [checkService]'s stop
         * branch so it can be reused unchanged). Callers hold [checkMutex] and
         * have already confirmed [peerGroup] != null.
         */
        fun stopPeerGroup() {
            val wallet = application.wallet
            blockchainStateDataProvider.setNetworkStatus(NetworkStatus.NOT_AVAILABLE)
            log.info("stopping peergroup")
            peerGroup!!.removeDisconnectedEventListener(peerConnectivityListener)
            peerGroup!!.removeConnectedEventListener(peerConnectivityListener)
            peerGroup!!.removePreBlocksDownloadedListener(preBlocksDownloadListener)
            peerGroup!!.removeWallet(wallet)
            dashSystemService.system.removeWallet(wallet)
            platformSyncService.removePreBlockProgressListener(blockchainDownloadListener)
            peerGroup!!.stopAsync()
            try {
                dashSystemService.system.close()
            } catch (e: Exception) {
                log.error("Error closing dash system service", e)
            }
            // use the offline risk analyzer
            if (wallet != null) {
                wallet.riskAnalyzer =
                    OfflineAnalyzer(config.bestHeightEver, System.currentTimeMillis() / 1000)
            }
            try {
                riskAnalyzer?.shutdown()
            } catch (e: Exception) {
                log.error("Error shutting down risk analyzer", e)
            }
            peerGroup = null
            blockchainStateDataProvider.setConnectedPeerCount(0)
            log.debug("releasing wakelock")
            if (wakeLock!!.isHeld) {
                wakeLock!!.release()
            }
        }

        /**
         * FIX 2: the DASHJ_SYNC_DIAGNOSTIC toggle (Tools) must take effect on a
         * LIVE foreground service. [WalletApplication.restartBlockchainService]
         * can't be relied on to destroy/recreate a foreground service, so
         * [onCreate]'s one-shot gate resolution never re-runs and the peergroup
         * never (un)holds. This re-resolves the SAME gate (mirrors the onCreate
         * computation) under [checkMutex] and actually starts/stops dashj.
         *
         * Inert unless the cutover is committed ([dashjHeldByCutover]): pre-cutover
         * dashj is already the primary L1 engine and the flag only mirrors its
         * progress into the diagnostic holder, so nothing about whether the
         * peergroup runs changes — byte-for-byte as before.
         */
        fun onDashjDiagnosticChanged(enabled: Boolean) {
            serviceScope.launch {
                onCreateCompleted.await()
                checkMutex.withLock {
                    try {
                        // Mirror onCreate's gate resolution (coordinatorAllowsDashj
                        // is fixed for the launch; only the diagnostic flag changes).
                        // Fail CLOSED: a read failure must not start dashj.
                        val coordinatorAllowsDashj = runCatching { cutoverCoordinator.dashjEngineMayStart() }
                            .getOrDefault(false)
                        val newEngineMayStart = coordinatorAllowsDashj || enabled
                        val changed = enabled != dashjSyncDiagnostic ||
                            newEngineMayStart != dashjEngineMayStart

                        dashjSyncDiagnostic = enabled
                        dashjHeldByCutover = !coordinatorAllowsDashj
                        dashjEngineMayStart = newEngineMayStart
                        if (!enabled) {
                            dashjDiagnosticSyncState.reset()
                            lastDiagnosticParity = null
                            dashjCaughtUpAtMs = null
                            // A pass already running may still write its
                            // snapshot; the pass queued behind it sees the
                            // flag off and resets again.
                            dashjDiagnosticRepublisher.request()
                        }

                        if (!changed) return@withLock
                        log.info(
                            "dashj-sync-diagnostic toggle -> {}; re-resolved dashjEngineMayStart={} " +
                                "(coordinatorAllowsDashj={}, dashjHeldByCutover={})",
                            enabled, dashjEngineMayStart, coordinatorAllowsDashj, dashjHeldByCutover
                        )

                        if (!dashjHeldByCutover) {
                            // Pre-cutover: dashj is the primary engine regardless of
                            // this flag; do not disturb the running peergroup.
                            return@withLock
                        }

                        if (dashjEngineMayStart && peerGroup == null) {
                            // Un-hold: start dashj as a backup / parity check.
                            // First honor the tester-chosen "sync from date"
                            // (diagnostic path only — we are here exactly when
                            // dashjSyncDiagnostic && dashjHeldByCutover): the
                            // peergroup is down and checkMutex is held, so the
                            // stores/chains can be swapped safely. Then reuse the
                            // normal start path (starts only if impediments empty).
                            val fromSecs = runCatching { dashPayConfig.getDashjSyncDiagnosticFromSecs() }
                                .getOrDefault(0L)
                            application.wallet?.let { maybeRecheckpointDiagnosticStores(fromSecs, it) }
                            checkService()
                        } else if (!dashjEngineMayStart && peerGroup != null) {
                            // Re-hold: stop the diagnostic dashj engine.
                            stopPeerGroup()
                        }
                    } catch (e: Exception) {
                        log.error("onDashjDiagnosticChanged failed", e)
                    }
                }
            }
        }

    }

    /**
     * SDK L1 wallet-events observed since the last idle-detector tick — the
     * post-cutover analogue of [transactionsReceived] (which only the dashj
     * wallet listener ever increments). Fed by the tap started in
     * [onCreate]; read-and-cleared by [tickReceiver].
     */
    private val sdkTxEventsReceived = AtomicInteger(0)

    private var tickRecieverRegistered = false
    private val tickReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        private var lastChainHeight = 0
        private var lastHeaderHeight = 0
        private var lastSdkProgress: de.schildbach.wallet.service.platform.sdk.ShadowSyncProgress? = null
        private var sdkSampled = false
        private val activityHistory = arrayListOf<SyncActivitySample>()
        private val memorySampleInFlight = AtomicBoolean(false)

        override fun onReceive(context: Context, intent: Intent) {
            // Once a minute while the service runs, one line of process
            // memory next to the sync-activity history — the crash-loop
            // investigation needs to see native-heap/PSS growth over a
            // session without adb access. NOT on this thread: getPss()
            // walks /proc/self/smaps, and on the reference install's 2 GB
            // process that held the main thread — inside this broadcast
            // receiver — for 5 s or more, four times in one evening (plan
            // §39.6). One sample in flight at a time; a slow one skips ticks
            // rather than queueing behind itself.
            if (memorySampleInFlight.compareAndSet(false, true)) {
                serviceScope.launch {
                    try {
                        logMemory()
                    } finally {
                        memorySampleInFlight.set(false)
                    }
                }
            } else {
                log.debug("previous memory sample still running — skipping this tick's")
            }

            // WHICH ENGINE'S ACTIVITY COUNTS. The detector exists to stop a
            // genuinely idle service, and its four counters were all dashj-fed.
            // Post-cutover the dashj peergroup is HELD, so every one of them is
            // permanently 0 and the detector trips ~2 minutes after EVERY start,
            // killing the service mid-SDK-scan. Sample the engine that actually
            // owns L1 instead — same idle rule, honest inputs (see
            // SyncActivityIdleDetector.kt). Pre-cutover [dashjHeldByCutover] is
            // false and this is byte-for-byte the original dashj path.
            val sample = if (dashjHeldByCutover) sdkSample() else dashjSample()
            if (sample != null) {
                pushAndEvaluate(sample)
            }
        }

        /** The original dashj counters; null until a first reference height exists. */
        private fun dashjSample(): SyncActivitySample? {
            val chainHeight = blockChain?.bestChainHeight ?: 0
            val headerHeight = headerChain?.bestChainHeight ?: 0
            val sample = if (lastChainHeight > 0 || lastHeaderHeight > 0) {
                SyncActivitySample(
                    transactionsReceived = transactionsReceived.getAndSet(0),
                    blocksDownloaded = chainHeight - lastChainHeight,
                    // instead of counting headers, count header messages which contain up to 2000 headers
                    headersDownloaded = headerHeight - lastHeaderHeight,
                    mnListDiffsDownloaded = mnListDiffsReceived.getAndSet(0)
                )
            } else {
                null
            }
            lastChainHeight = chainHeight
            lastHeaderHeight = headerHeight
            return sample
        }

        /** The SDK L1 engine's equivalent counters (see [sdkActivitySample]). */
        private fun sdkSample(): SyncActivitySample? {
            val current = l1ShadowSyncService.progress.value
            val txEvents = sdkTxEventsReceived.getAndSet(0)
            val sample = if (sdkSampled) {
                sdkActivitySample(lastSdkProgress, current, txEvents)
            } else {
                null // first tick: no reference snapshot yet (mirrors dashj above)
            }
            lastSdkProgress = current
            sdkSampled = true
            return sample
        }

        /**
         * One per-minute memory line into wallet.log. All figures come from
         * in-process syscalls — no dumpsys, no exec: [Runtime] for the JVM
         * heap, [android.os.Debug]'s native-heap counters for the
         * Rust/dashj allocations, and [android.os.Debug.getPss] for the real
         * resident footprint the OS kills on. `getPss` reads
         * /proc/self/smaps, whose cost scales with the mapping count: seconds
         * on a 2 GB replay process (§39.6), so this runs off the main thread
         * — see the caller. Never throws.
         */
        private fun logMemory() {
            try {
                val runtime = Runtime.getRuntime()
                val jvmUsed = runtime.totalMemory() - runtime.freeMemory()
                val jvmMax = runtime.maxMemory()
                val nativeUsed = android.os.Debug.getNativeHeapAllocatedSize()
                val nativeSize = android.os.Debug.getNativeHeapSize()
                val pssKb = android.os.Debug.getPss()
                log.info(
                    "MEM pss={}MB nativeHeap={}/{}MB jvm={}/{}MB",
                    pssKb / 1024,
                    nativeUsed / (1024 * 1024),
                    nativeSize / (1024 * 1024),
                    jvmUsed / (1024 * 1024),
                    jvmMax / (1024 * 1024)
                )
            } catch (t: Throwable) {
                // A diagnostics line must never take the tick down.
                log.debug("memory log line failed: {}", t.toString())
            }
        }

        private fun pushAndEvaluate(sample: SyncActivitySample) {
            // push history (newest first)
            activityHistory.add(0, sample)

            // trim
            while (activityHistory.size > MAX_HISTORY_SIZE) {
                activityHistory.removeAt(activityHistory.size - 1)
            }

            log.info(
                "History of transactions/blocks/headers/mnlistdiff ({}): {}",
                if (dashjHeldByCutover) "sdk" else "dashj",
                activityHistory.joinToString(", ")
            )

            // Phase 1b item 7: idle counters do NOT stop the service while a
            // replay (restore / rescan / the post-upgrade SDK scan) is in
            // progress. The flag used to only reschedule a one-minute restart
            // after the stop; the reference install lost up to 155,000 blocks
            // per teardown that way. One exception: while the SDK bind is
            // BLOCKED ("SDK setup pending", Phase 1a item 3) nothing can
            // replay, so the service is allowed to idle out — the unlock
            // receiver / foreground edge bring it back.
            val bindBlocked = sdkBindBlocked()
            val replaying = blockchainState?.replaying == true && !bindBlocked
            // An SDK engine start in flight reports no progress, so it reads idle too.
            // Same treatment as a replay — stay up, and hold the wake lock so the
            // start is not dozed — but capped (see [engineStartHoldsService]).
            val engineStartingSinceMs = if (dashjHeldByCutover) l1ShadowSyncService.engineStartingSinceMs() else 0L
            val engineStarting = engineStartHoldsService(engineStartingSinceMs, System.currentTimeMillis())
            // …and so does the SDK still persisting what the scan already covered.
            val durableHeight = if (dashjHeldByCutover) l1ShadowSyncService.durableSyncedHeight() else 0L
            val committedHeight = if (dashjHeldByCutover) l1ShadowSyncService.engineCommittedHeight() else 0L
            val durableLagging = durableLagHoldsService(
                durableHeight,
                committedHeight,
                durableHeightTracker.observe(durableHeight, System.currentTimeMillis())
            )
            // A replay that cannot make progress keeps the service up but releases the CPU.
            // ReplayWakeLock reads both parts live (replayWakeLockDue, replayWakeLockOtherHolds),
            // the same way the event rechecks do; the observe() above is what ages the
            // durable height for them.
            replayWakeLock.recheck()
            // Those two holds also keep the service in the foreground: the scan reads
            // synced while they last, and a demoted service would be stopped anyway.
            if (foregroundDemotionGate.onHold(sdkHoldsService(System.currentTimeMillis()))) {
                blockchainState?.let { state ->
                    log.info("SDK engine start / scan save finished — re-checking the foreground notification")
                    updateSyncNotification(state)
                }
            }

            if (isSyncIdle(activityHistory) && replaying) {
                log.info(
                    "idle counters, but a replay is in progress ({}%) — keeping the service alive " +
                        "until it completes",
                    blockchainState?.percentageSync
                )
                return
            }
            if (isSyncIdle(activityHistory) && engineStarting) {
                log.info(
                    "idle counters, but the SDK engine start begun {}s ago is still running — keeping " +
                        "the service alive until it finishes (at most {} min)",
                    (System.currentTimeMillis() - engineStartingSinceMs) / 1000,
                    ENGINE_START_KEEPALIVE_MS / 60_000
                )
                // The zero samples of the start window must not carry over: without
                // this the first tick after the start finishes, before the engine has
                // reported anything, would read the full history as idle and stop.
                activityHistory.clear()
                return
            }
            if (isSyncIdle(activityHistory) && durableLagging) {
                log.info(
                    "idle counters, but the SDK's saved height {} is {} blocks behind the committed " +
                        "cursor {} and still advancing — keeping the service alive so a stop does not " +
                        "re-walk them",
                    durableHeight, committedHeight - durableHeight, committedHeight
                )
                return
            }
            // The app is on screen: the service is not idle in any sense the
            // user would accept, whatever the counters say (see [shouldStopForIdle]).
            // Read from the monitor itself, not the copy this service collects.
            val appOpen = !AppForegroundMonitor.isInBackground
            if (isSyncIdle(activityHistory) && appOpen) {
                log.info("idle counters, but the app is open — keeping the service alive")
                return
            }
            if (isSyncIdle(activityHistory) && bindBlocked) {
                log.info(
                    "idling detected with the SDK bind blocked ({}) — stopping the service; the " +
                        "unlock receiver / app foreground restart it",
                    sdkBindRetryService.blocker.value
                )
            }
            if (shouldStopForIdle(activityHistory, replaying, appOpen)) {
                onIdleVerdict()
            }
        }
    }

    inner class LocalBinder : Binder() {
        val service: BlockchainServiceImpl
            get() = this@BlockchainServiceImpl
    }

    private val mBinder: IBinder = LocalBinder()
    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        log.debug(".onBind()")
        return mBinder
    }

    override fun onUnbind(intent: Intent): Boolean {
        log.debug(".onUnbind()")
        return super.onUnbind(intent)
    }

    private fun propagateContext() {
        if (application.wallet?.context != Constants.CONTEXT) {
            log.warn("wallet context does not equal Constants.CONTEXT")
        }
        org.bitcoinj.core.Context.propagate(Constants.CONTEXT)
    }

    @SuppressLint("WrongConstant")
    override fun onCreate() {
        serviceCreatedAt = System.currentTimeMillis()
        log.info(".onCreate()")
        super.onCreate()
        nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val lockName = "$packageName blockchain sync"
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, lockName)

        // Register for app lifecycle events to detect background/foreground transitions
        observeAppForeground()

        // DIAGNOSTIC (Tools toggle): while the readout is holding at 99%
        // waiting for a fresh post-catchup parity report (see
        // runDashjDiagnosticPass's freshness gate), progress callbacks alone
        // can't flip it — once caught up they only fire on new blocks (minutes
        // apart). Re-publish whenever the shadow harness produces a report so
        // the 100% + verdict lands within one probe interval (~10s).
        serviceScope.launch {
            l1ShadowSyncService.latestParity.collect { report ->
                if (report != null && dashjSyncDiagnostic && dashjCaughtUpAtMs != null) {
                    dashjDiagnosticRepublisher.request()
                }
            }
        }

        // Same reason, other input: MATCH now also needs a fresh
        // transaction-level breakdown, and that run finishes on its own
        // schedule — after the report that triggered it, and after a ledger
        // rebuild cleared the previous one. Without this the verdict would
        // hold at "not established" until some later report happened to
        // change.
        //
        // Null is republished too: findings are cleared when a new
        // transaction expires them or a ledger rebuild discards them, and
        // the readout must leave MATCH at once rather than at the next
        // report. A pass never reads absent findings as MATCH, and passes run
        // one at a time, so an older pass that read the revoked findings
        // cannot land after this one.
        serviceScope.launch {
            l1ShadowSyncService.latestBreakdownFindings.collect {
                if (dashjSyncDiagnostic && dashjCaughtUpAtMs != null) {
                    dashjDiagnosticRepublisher.request()
                }
            }
        }

        // Idle detector, SDK side: the post-cutover analogue of the dashj
        // wallet's transactionsReceived counter (see SyncActivityIdleDetector).
        // Counting only — the tick receiver reads and clears it.
        serviceScope.launch {
            l1ShadowSyncService.txEvents.collect { sdkTxEventsReceived.incrementAndGet() }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundAndCatch(createNetworkSyncNotification())

            // TEST ONLY: Simulate onTimeout callback for testing
            if (TEST_TIMEOUT_MINUTES > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                serviceScope.launch {
                    delay(TimeUnit.MINUTES.toMillis(TEST_TIMEOUT_MINUTES))
                    log.warn("TEST: Triggering onTimeout() after {} minutes", TEST_TIMEOUT_MINUTES)
                    onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                }
            }
        }

        // Plan §36.6 (Samsung SM-S901U, 2026-09-22 17:47): the periodic restart
        // alarm used to be armed in ONE place — onDestroy's cleanup coroutine,
        // at its "detaching from wallet" step, which runs only after the
        // onCreate latch and the check() mutex. A kill that lands before that
        // step leaves the wallet with no pending alarm: the task-removal kill
        // Android defers until a started service stops itself arrived 600 ms
        // into that coroutine, and lowmemorykiller on a cached process gives
        // no onDestroy at all. A fresh install has no alarm from any earlier
        // session either. Result: 70 minutes with no relaunch on an awake,
        // charging, battery-exempt device, and nothing that would ever change
        // that until the user opened the app.
        //
        // So arm it at service start as well. The scheduler cancels and
        // replaces its own PendingIntent, so this and the clean-stop arm are
        // idempotent; a start delivered while the service is already running
        // is an ordinary onStartCommand. The tier it picks follows
        // Configuration.lastUsed, which MainActivity stamps on open — a start
        // from the alarm or the boot receiver with the UI never opened this
        // process still reads the last stamped value, not zero.
        try {
            WalletApplication.scheduleStartBlockchainService(this)
        } catch (t: Throwable) {
            log.warn("could not arm the periodic restart alarm at service start", t)
        }

        serviceScope.launch {
            try {
                log.info("onCreate() serviceScope waiting for cleanup {}", cleanupDeferred?.isActive)

                var cleanupCompleted = awaitPreviousInstanceCleanup(CLEANUP_WAIT_MS)

                if (!cleanupCompleted) {
                    // The previous instance is still shutting down (forced peergroup stop, long wallet
                    // saves on big wallets). This is common when the user leaves and re-enters the app
                    // within a minute, so keep waiting instead of giving up right away.
                    log.error(
                        "Cleanup of the previous service instance did not complete within {} seconds, " +
                            "waiting up to {} more seconds",
                        CLEANUP_WAIT_MS / 1000, CLEANUP_EXTRA_WAIT_MS / 1000
                    )
                    cleanupCompleted = awaitPreviousInstanceCleanup(CLEANUP_EXTRA_WAIT_MS)
                }

                if (!cleanupCompleted) {
                    log.error("CRITICAL: Cleanup did not complete within {} seconds", (CLEANUP_WAIT_MS + CLEANUP_EXTRA_WAIT_MS) / 1000)
                    log.error("This indicates a deadlock in onDestroy - cannot proceed with onCreate")
                    log.error("Stopping service to prevent resource conflicts and file lock exceptions; restart scheduled")

                    // Complete onCreate to unblock any waiting onStartCommand calls
                    withContext(Dispatchers.Main) { releaseInitLatchForStuckCleanup() }

                    // Plan §37: a cleanup stuck past the bound is never going to
                    // finish. With the app in the background, end the process so
                    // the next start gets a clean one; stopSelf alone left the
                    // engine off for four hours on 2026-09-22.
                    val stuckForMs = pendingDestroys.elapsedMs(SystemClock.elapsedRealtime())
                    if (stuckForMs >= CLEANUP_DEADLOCK_EXIT_MS) {
                        // Logged BEFORE the decision: the visibility check and
                        // the exit run together on the main thread, with no
                        // logging (or anything else) between them.
                        log.error(
                            "The previous instance's cleanup has been stuck for {} min — ending the process " +
                                "if the app is still in the background, so the next start begins from a " +
                                "clean one (plan §37)",
                            stuckForMs / 60_000
                        )
                        if (endProcessIfStillBackgrounded(
                                stuckForMs,
                                appVisible = { AppForegroundMonitor.isForeground.value },
                                exitProcess = { Runtime.getRuntime().exit(0) }
                            )
                        ) {
                            return@launch
                        }
                        log.error(
                            "The app is visible, so not ending the process now — the next background start " +
                                "will (plan §37)"
                        )
                    }

                    // Stop the service - we cannot safely initialize with cleanup still running.
                    // initCompleted stays false, so a refused stop is retried by the next command.
                    // An accepted one arms the recovery restart: don't leave the wallet without a
                    // service (and without peers for any payment in progress), come back once the
                    // old instance has had time to release its locks.
                    withContext(Dispatchers.Main) {
                        stopForStuckCleanup()
                    }
                    return@launch
                }

                propagateContext()
                val wallet = application.wallet
                if (wallet == null || application.isWalletLoadDegraded) {
                    log.warn("onCreate: wallet is unavailable or degraded, service cannot continue")
                    withContext(Dispatchers.Main) { refuseWalletInitialization() }
                    return@launch
                }
                // A backup-recovered wallet still owes its reset: opening the
                // existing stores and starting sync would expose their stale
                // state to the transaction-stripped wallet. A marker that
                // cannot be inspected counts as owed (fail closed), and the
                // reset only completes once the marker is confirmed gone.
                if (application.isRecoveryResetPending && !performRecoveryReset()) {
                    withContext(Dispatchers.Main) {
                        refuseWalletInitialization()
                        stopSelfIfNoNewerStart("recovery reset failed")
                    }
                    return@launch
                }
                // Phase 5d: resolve the cutover engine gate ONCE, before we
                // release onCreateCompleted — checkService() awaits that latch,
                // so the gate is always settled by the time it decides whether
                // to start the peergroup. The coordinator answers false on every
                // install (the SDK owns L1; dashj never starts on its own), and a
                // read failure defaults to false too — never start dashj by
                // accident. Only the Tools › dashj sync diagnostic below can
                // turn the local gate back on.
                //
                // Resolved HERE, at the very top of the init, rather than after
                // the block-store setup below: the missing-blockstore
                // `wallet.reset()` a few lines down must know whether the SDK
                // owns L1 (see mayResetDashjWalletForMissingBlockstore), and the
                // idle detector's tick receiver — registered further down — picks
                // its sample source from the same flags.
                val coordinatorAllowsDashj = runCatching { cutoverCoordinator.dashjEngineMayStart() }
                    .getOrDefault(false)
                // DIAGNOSTIC un-hold (Tools toggle): when the cutover has committed
                // (SDK owns L1) but the tester turned on DASHJ_SYNC_DIAGNOSTIC, let the
                // dashj peergroup start anyway so it syncs as a backup / parity check.
                // This ONLY relaxes the LOCAL engine-start gate — it does NOT touch the
                // cutover state or CutoverCoordinator.sdkOwnsL1Flow(), so sdkOwnsL1 stays
                // true and the home header keeps reading the SDK's L1 sync. Flag off ⇒
                // dashjEngineMayStart == coordinatorAllowsDashj, byte-for-byte as before.
                dashjSyncDiagnostic = runCatching { dashPayConfig.getDashjSyncDiagnostic() }
                    .getOrDefault(false)
                dashjHeldByCutover = !coordinatorAllowsDashj
                dashjEngineMayStart = coordinatorAllowsDashj || dashjSyncDiagnostic
                if (!dashjSyncDiagnostic) dashjDiagnosticSyncState.reset()
                log.info(
                    "Phase 5d cutover gate: dashjEngineMayStart={} (coordinatorAllowsDashj={}, " +
                        "dashjHeldByCutover={}, dashjSyncDiagnostic={})",
                    dashjEngineMayStart, coordinatorAllowsDashj, dashjHeldByCutover, dashjSyncDiagnostic
                )
                // Re-take the replay wake lock the moment the filter wedge clears:
                // ACTION_TIME_TICK is not delivered while the CPU sleeps (see ReplayWakeLock).
                // Unconditional: the cutover gate can be re-resolved later in this
                // service's life, and recheck re-reads it itself.
                replayWakeLock.observeWedgeClears(serviceScope, l1ShadowSyncService.filterScanWedgeClears)

                // re-lock inputs of BIP70 payments with an unknown result and keep watching for them
                pendingDirectPaymentVerifier.resume()
                // Finish the removals of unconfirmed transactions whose rows went at this start.
                // A removal still to be applied with the SDK runtime already open (only this
                // service restarted, not the process) is applied as the Remove button does it.
                // Under the removal lock, as is every engine start of this service
                // (resumeSdkEngines): no start is issued while a removal reloads the manager.
                txRemovalScope.launch {
                    applyTxRemovalsMutex.withLock {
                        if (unconfirmedTxRemovalService.hasUnapplied()) {
                            applyOwedTxRemovalsLocked()
                        } else {
                            unconfirmedTxRemovalService.finishOwed()
                        }
                    }
                }
                peerConnectivityListener = PeerConnectivityListener()
                blockchainStateDataProvider.setConnectedPeerCount(0)
                broadcastPeerState(0)
                blockChainFile =
                    File(getDir("blockstore", MODE_PRIVATE), Constants.Files.BLOCKCHAIN_FILENAME)
                val blockChainFileExists = blockChainFile!!.exists()
                headerChainFile = File(getDir("blockstore", MODE_PRIVATE), Constants.Files.HEADERS_FILENAME)
                mnlistinfoBootStrapStream = loadStream(Constants.Files.MNLIST_BOOTSTRAP_FILENAME)
                qrinfoBootStrapStream = loadStream(Constants.Files.QRINFO_BOOTSTRAP_FILENAME)
                if (!blockChainFileExists) {
                    propagateContext()
                    // wallet.reset() exists so dashj can re-download the chain
                    // from scratch. Post-cutover that re-download never happens
                    // (the peergroup is held) while dashj is still the wallet of
                    // record the home-screen history is rebuilt from — so the
                    // reset would permanently destroy history in exchange for
                    // nothing. See mayResetDashjWalletForMissingBlockstore.
                    val dashjTxCount = runCatching { wallet.getTransactionCount(true) }.getOrDefault(0)
                    if (mayResetDashjWalletForMissingBlockstore(dashjHeldByCutover, dashjTxCount)) {
                        log.info("blockchain does not exist, resetting wallet")
                        wallet.reset()
                    } else {
                        log.warn(
                            "blockchain store is missing, but the SDK owns L1 and the dashj wallet " +
                                "still holds {} transactions — SKIPPING wallet.reset(). The held " +
                                "peergroup would never re-download them, and the reset also wipes " +
                                "the transaction display caches, so the history would be " +
                                "unrecoverable",
                            dashjTxCount
                        )
                    }
                    resetMNLists(false)
                    resetMNListsOnPeerGroupStart = true
                }
                try {
                    blockStore = openBlockStoreWaitingForLock(blockChainFile!!, "blockchain")
                    blockStore?.chainHead // detect corruptions as early as possible
                    headerStore = openBlockStoreWaitingForLock(headerChainFile!!, "header")
                    headerStore?.chainHead // detect corruptions as early as possible
                    wallet.isNotifyTxOnNextBlock = false
                    val blockchainStoreMemoryError = serviceConfig.get(BLOCKCHAIN_STORE_MEMORY_FAILURE) ?: false
                    if (blockchainStoreMemoryError) {
                        try {
                            // the stores are open, copy 100 blocks to a new store.
                            log.info("attempting to fix blockchain memory stalls by copying from store: {}", serviceConfig.getBlockStoreLastFix())

                            val blockchainFileTemp = File(getDir("blockstore", MODE_PRIVATE), Constants.Files.BLOCKCHAIN_FILENAME + "-temp")
                            val headerFileTemp = File(getDir("blockstore", MODE_PRIVATE), Constants.Files.HEADERS_FILENAME + "-temp")

                            // Clean up any existing temp files from previous failed attempts
                            blockchainFileTemp.delete()
                            headerFileTemp.delete()

                            var blockStoreTemp: SPVBlockStore? = null
                            var headerStoreTemp: SPVBlockStore? = null

                            try {
                                blockStoreTemp = SPVBlockStore(Constants.NETWORK_PARAMETERS, blockchainFileTemp)
                                headerStoreTemp = SPVBlockStore(Constants.NETWORK_PARAMETERS, headerFileTemp)

                                // Copy blockchain blocks
                                var cursor = blockStore!!.chainHead
                                val chainHead = cursor
                                blockStoreTemp.put(cursor)
                                var blockCount = 1
                                for (i in 0 until 500) {
                                    cursor = cursor!!.getPrev(blockStore!!)
                                    if (cursor == null || cursor.header == Constants.NETWORK_PARAMETERS.genesisBlock) {
                                        break
                                    }
                                    blockStoreTemp.put(cursor)
                                    blockCount++
                                }
                                blockStoreTemp.chainHead = chainHead
                                log.info("copied {} blocks to temp store", blockCount)

                                // Copy header blocks
                                cursor = headerStore!!.chainHead
                                val headerChainHead = cursor
                                headerStoreTemp.put(cursor)
                                var headerCount = 1
                                for (i in 0 until 500) {
                                    cursor = cursor!!.getPrev(headerStore!!)
                                    if (cursor == null || cursor.header == Constants.NETWORK_PARAMETERS.genesisBlock) {
                                        break
                                    }
                                    headerStoreTemp.put(cursor)
                                    headerCount++
                                }
                                headerStoreTemp.chainHead = headerChainHead
                                log.info("copied {} headers to temp store", headerCount)

                                // Close temp stores first
                                headerStoreTemp.close()
                                headerStoreTemp = null
                                blockStoreTemp.close()
                                blockStoreTemp = null

                                // Close old stores
                                blockStore!!.close()
                                headerStore!!.close()

                                // Delete old files
                                if (!blockChainFile!!.delete()) {
                                    log.error("Failed to delete old blockchain file")
                                    throw IOException("Failed to delete old blockchain file")
                                }
                                if (!headerChainFile!!.delete()) {
                                    log.error("Failed to delete old header chain file")
                                    throw IOException("Failed to delete old header chain file")
                                }

                                // Rename temp files to actual files
                                if (!blockchainFileTemp.renameTo(blockChainFile!!)) {
                                    log.error("Failed to rename temp blockchain file")
                                    throw IOException("Failed to rename temp blockchain file")
                                }
                                if (!headerFileTemp.renameTo(headerChainFile!!)) {
                                    log.error("Failed to rename temp header file")
                                    throw IOException("Failed to rename temp header file")
                                }

                                log.info("completed file replacement, now reloading the block stores")
                                blockStore = SPVBlockStore(Constants.NETWORK_PARAMETERS, blockChainFile)
                                blockStore?.chainHead // detect corruptions as early as possible
                                headerStore = SPVBlockStore(Constants.NETWORK_PARAMETERS, headerChainFile)
                                headerStore?.chainHead // detect corruptions as early as possible
                                log.info("block stores reloaded successfully")

                                // Record that we attempted this fix
                                serviceConfig.set(BLOCKCHAIN_STORE_LAST_FIX, BlockStoreLastFix.COPY_FROM_STORE.name)
                                serviceConfig.set(BLOCKCHAIN_STORE_MEMORY_FAILURE, false)
                            } finally {
                                // Ensure temp stores are closed even if an error occurs
                                try {
                                    blockStoreTemp?.close()
                                } catch (e: Exception) {
                                    log.warn("Error closing temp blockStore", e)
                                }
                                try {
                                    headerStoreTemp?.close()
                                } catch (e: Exception) {
                                    log.warn("Error closing temp headerStore", e)
                                }
                            }
                        } catch (e: Exception) {
                            log.error("Failed to fix blockchain memory stalls by copying from store", e)
                            // Clean up temp files on failure
                            try {
                                val blockchainFileTemp = File(getDir("blockstore", MODE_PRIVATE), Constants.Files.BLOCKCHAIN_FILENAME + "-temp")
                                val headerFileTemp = File(getDir("blockstore", MODE_PRIVATE), Constants.Files.HEADERS_FILENAME + "-temp")
                                blockchainFileTemp.delete()
                                headerFileTemp.delete()
                            } catch (cleanupEx: Exception) {
                                log.warn("Error cleaning up temp files", cleanupEx)
                            }
                        }
                    }
                    // Runs on serviceScope (Dispatchers.IO) — deliberately NOT hopped to
                    // Dispatchers.Main. verifyBlockStores() blocks the calling thread on
                    // two `future[1, TimeUnit.SECONDS]` gets plus the SPV store reads
                    // behind them, so on Main it is a ~2s+ stall right in the startup
                    // window. Nothing in it touches the UI; the Main hop was an artifact
                    // of the Java→Kotlin conversion (#1336).
                    verifyBlockStores()
//                    if (blockStore is TestingSPVBlockStore) {
//                        (blockStore as TestingSPVBlockStore).setBlockGetMethod(true)
//                    }
                    val earliestKeyCreationTime = serviceConfig.getWalletCreationDate() ?: wallet.earliestKeyCreationTime
                    if (!blockChainFileExists && earliestKeyCreationTime > 0) {
                        try {
                            val watch = Stopwatch.createStarted()
                            var checkpointsInputStream = assets.open(Constants.Files.CHECKPOINTS_FILENAME)
                            CheckpointManager.checkpoint(
                                Constants.NETWORK_PARAMETERS, checkpointsInputStream, blockStore,
                                earliestKeyCreationTime
                            )
                            //the headerStore should be set to the most recent checkpoint
                            checkpointsInputStream = assets.open(Constants.Files.CHECKPOINTS_FILENAME)
                            CheckpointManager.checkpoint(
                                Constants.NETWORK_PARAMETERS, checkpointsInputStream, headerStore,
                                System.currentTimeMillis() / 1000
                            )
                            watch.stop()
                            log.info(
                                "checkpoints loaded from '{}', took {}",
                                Constants.Files.CHECKPOINTS_FILENAME,
                                watch
                            )
                        } catch (x: IOException) {
                            log.error("problem reading checkpoints, continuing without", x)
                        }
                    }
                } catch (x: BlockStoreException) {
                    // Check if this is a file lock exception - don't delete files if another service is using them
                    val isFileLockException = isFileLockException(x)

                    if (isFileLockException) {
                        log.warn("BlockStore creation failed due to file lock conflict - NOT deleting blockchain files as another service may be using them: {}", x.message)
                        val msg = "blockstore cannot be created due to file lock conflict - files preserved"
                        log.error(msg, x)
                        throw Error(msg, x)
                    } else {
                        log.warn("BlockStore creation failed due to corruption or other error - deleting blockchain files for clean restart: {}", x.message)
                        blockChainFile!!.delete()
                        headerChainFile!!.delete()
                        resetMNLists(false)
                        val msg = "blockstore cannot be created"
                        log.error(msg, x)
                        throw Error(msg, x)
                    }
                }
                try {
                    propagateContext()
                    blockChain = BlockChain(Constants.NETWORK_PARAMETERS, wallet, blockStore)
                    headerChain = BlockChain(Constants.NETWORK_PARAMETERS, headerStore)
                } catch (x: BlockStoreException) {
                    throw Error("blockchain cannot be created", x)
                }
                // register network and storage receivers on the main thread
                withContext(Dispatchers.Main) {
                    // Initialize network callback (now that securityFunctions is available)
                    networkCallback = NetworkCallbackImpl()

                    // Track the DEFAULT network — the route the service's traffic takes —
                    // not any network with internet: a validated secondary network said
                    // "online" while the default route was down (see DefaultNetworkTracker).
                    // The callback reports nothing while there is no default network, so a
                    // service created offline read as online — and a persisted replay
                    // held the no-timeout wake lock in airplane mode. Seed the NETWORK
                    // impediment from connectivity read AFTER registering (a network
                    // lost in between is then not missed), unless a callback update
                    // has already landed: see ImpedimentGate.
                    val seedToken = impedimentGate.seedToken()
                    connectivityManager.registerDefaultNetworkCallback(networkCallback)
                    networkCallbackRegistered = true
                    log.info("default network callback registered: {}", networkCallback)
                    val usableNow = hasUsableNetworkNow(connectivityManager)
                    if (impedimentGate.seedOffline(seedToken, usableNow) { impediments.add(Impediment.NETWORK) }) {
                        log.info("no usable network at service start — NETWORK impediment set until one appears")
                        updateBlockchainStateImpediments()
                    }
                }
                monitorOlderTransactions(wallet)
                wallet.addCoinsReceivedEventListener(
                    Threading.SAME_THREAD,
                    walletEventListener
                )
                wallet.addCoinsSentEventListener(Threading.SAME_THREAD, walletEventListener)
                wallet.addChangeEventListener(Threading.SAME_THREAD, walletEventListener)
                blockChain?.addNewBestBlockListener(newBestBlockListener)
                withContext(Dispatchers.Main) {
                    registerReceiver(tickReceiver, IntentFilter(Intent.ACTION_TIME_TICK))
                    tickRecieverRegistered = true
                    log.info("receiver register: tickReceiver, {}", tickReceiver)
                }
                peerDiscoveryList.add(dnsDiscovery)
                updateAppWidget()
                blockchainStateDao.observeState().observe(this@BlockchainServiceImpl) { blockchainState ->
                    handleBlockchainStateNotification(blockchainState)
                }

                application.observeTotalBalance().observe(this@BlockchainServiceImpl) {
                    balance = it
                    updateAppWidget()
                }


                txConfidenceJob = merge(
                    currentBlock.filterNotNull().sample(APPWIDGET_THROTTLE_MS),
                    currentBlock.filterNotNull().debounce(APPWIDGET_THROTTLE_MS)
                ).distinctUntilChanged()
                    .onEach { updateTxConfidence() }
                    .launchIn(serviceScope)

                // DIAGNOSTIC (Tools toggle) "sync from date": before the un-held
                // dashj engine may start, fast-forward the diagnostic blockstore
                // to the tester-chosen start date (see
                // [maybeRecheckpointDiagnosticStores]). Runs BEFORE
                // onCreateCompleted resolves, so checkService() cannot race it.
                // STRICTLY scoped to the post-cutover diagnostic path — the
                // pre-cutover primary dashj engine (dashjHeldByCutover == false)
                // and its store handling are untouched.
                if (dashjSyncDiagnostic && dashjHeldByCutover) {
                    val diagnosticFromSecs = runCatching { dashPayConfig.getDashjSyncDiagnosticFromSecs() }
                        .getOrDefault(0L)
                    maybeRecheckpointDiagnosticStores(diagnosticFromSecs, wallet)
                }

                if (!dashjEngineMayStart && Constants.SUPPORTS_PLATFORM) {
                    // SDK-sourced quorums (Phase 5d follow-up): with the dashj
                    // engine held, checkService() never runs initDashSync() /
                    // setMasternodeListManager(), so the dashj-platform DAPI
                    // client had no quorum source — every proof verification
                    // failed ("quorum not found"), each DAPI address got
                    // banned (NoAvailableAddresses; DashPay dark) and the
                    // quorum callback spammed lateinit crashes (observed live
                    // on the cutover rehearsal). Wire Platform's quorum
                    // lookups to the Kotlin SDK's getCurrentQuorumsInfo-backed
                    // source instead; the bridge manager's empty masternode
                    // list makes DAPI addresses fall back to the network's
                    // default HP masternode list.
                    runCatching {
                        platformRepo.platform.setMasternodeListManager(
                            sdkQuorumDataSource.createMasternodeListManager()
                        )
                    }.onSuccess {
                        log.info("cutover committed — Platform quorum lookups wired to the SDK-sourced quorum list")
                    }.onFailure {
                        log.warn("failed to wire SDK-sourced quorums for Platform", it)
                    }

                    // MO-995 / MO-998: restart the SDK's L1 (SPV) engine on EVERY
                    // service (re)start, not just the first one of the process.
                    //
                    // platformSyncService.resume() — the only in-process path that
                    // re-kicks the SDK engines — used to live solely in
                    // checkService()'s peergroup-start block, BELOW the
                    // `!dashjEngineMayStart` early return. Post-cutover that return
                    // always fires, so resume() was unreachable and the engines only
                    // ever came up from PlatformSyncService.init() (once per process,
                    // from WalletApplication). Any service teardown that stops them
                    // (release-build shutdown() -> stopSdkEngines(), reached from
                    // onTrimMemory's low-memory stop, the idle detector, or the
                    // Android 15 FGS timeout) therefore killed L1 sync for the rest
                    // of the process: no incoming transactions, the sync UI stuck at
                    // "syncing", and sends/top-ups failing with "SPV client not
                    // started". Worse, the idle detector samples this same engine's
                    // progress post-cutover, so a dead engine reads as idle and keeps
                    // tearing the service down — a latch, not a transient.
                    //
                    // resume() is idempotent (single-flight bind + idempotent
                    // startIfEnabled), so the first service start of a process
                    // harmlessly re-kicks what init() already started. Scoped to the
                    // post-cutover branch: the pre-cutover path keeps its original
                    // resume()-at-peergroup-start behavior, unchanged.
                    resumeSdkEngines()
                }

                // FIX 2: keep the DASHJ_SYNC_DIAGNOSTIC toggle effective on a LIVE
                // service — restartBlockchainService() can't be relied on to recreate a
                // foreground service, so the one-shot gate above would never re-resolve.
                // Observe the flag for the service's lifetime and actually (un)hold the
                // dashj peergroup. The first (current-value) emission is a no-op (the gate
                // was just resolved from it). Inert pre-cutover / flag-off.
                dashPayConfig.observeDashjSyncDiagnostic()
                    .distinctUntilChanged()
                    .onEach { enabled -> (networkCallback as? NetworkCallbackImpl)?.onDashjDiagnosticChanged(enabled) }
                    .launchIn(serviceScope)

                initCompleted = true
                onCreateCompleted.complete(Unit)
                log.info(".onCreate() finished")
            } catch (t: Throwable) {
                log.error("Service initialization failed in background coroutine, stopping service", t)
                if (onCreateCompleted.isActive) {
                    onCreateCompleted.complete(Unit)
                }
                // Service is in a broken state - stop it gracefully
                handler.post {
                    stopSelfIfNoNewerStart("initialization failed")
                }
            }
        }
    }

    /**
     * DIAGNOSTIC-ONLY store fast-forward for the "dashj sync (diagnostic)"
     * Tools toggle. Callers guarantee we are on the post-cutover diagnostic
     * path ([dashjSyncDiagnostic] && [dashjHeldByCutover]) with the peergroup
     * down — the pre-cutover primary dashj engine never reaches this and its
     * store handling stays byte-for-byte unchanged.
     *
     * WHY: a post-cutover restore stamps the dashj wallet's seed with the
     * EARLIEST_HD_SEED_CREATION_TIME sentinel (2015) and rarely persists a
     * real creation date, so onCreate's normal fresh-store checkpointing
     * ([CheckpointManager.checkpoint] to earliestKeyCreationTime) lands near
     * genesis and the diagnostic run syncs the whole chain (~block 1728 of
     * 1.5M observed on testnet). The Tools toggle now asks for a start date
     * (restore-flow style); this applies it with the SAME CheckpointManager
     * mechanism the normal path uses.
     *
     * RESUME vs RECREATE: the fresh start the chosen date would give is the
     * last bundled checkpoint at/before [fromSecs]. If the existing store's
     * head is already at/beyond that height, the store has real progress —
     * leave it and resume. Only when the chosen date demands a FRESHER start
     * (e.g. the store is a from-genesis start at a low height) are the
     * diagnostic stores deleted and recreated checkpointed at the date. This
     * rule is idempotent: after a recreation the head equals the checkpoint,
     * so subsequent calls resume.
     *
     * PARITY VALIDITY: syncing from a date at/before the wallet's creation
     * date still observes every wallet transaction — coins cannot predate the
     * wallet's keys — so the SDK-vs-dashj parity verdict is unaffected; only
     * empty pre-birth blocks are skipped. (The dialog subtext tells the tester
     * to use the wallet's creation date.)
     *
     * The dashj wallet itself is deliberately NOT reset (unlike onCreate's
     * missing-file path): dashj still owns wallet persistence, and wiping its
     * transactions for a diagnostic is unacceptable. A low
     * wallet.lastBlockSeenHeight merely triggers checkService()'s existing
     * "wallet/blockchain out of sync" log line on the diagnostic run.
     */
    private fun maybeRecheckpointDiagnosticStores(fromSecs: Long, wallet: Wallet) {
        if (fromSecs <= 0) return // "Sync everything" — leave the stores alone
        try {
            val store = blockStore ?: return
            val currentHead: StoredBlock? = store.chainHead
            val target: StoredBlock = assets.open(Constants.Files.CHECKPOINTS_FILENAME).use { stream ->
                CheckpointManager(Constants.NETWORK_PARAMETERS, stream).getCheckpointBefore(fromSecs)
            }
            if (currentHead != null && currentHead.height >= target.height) {
                log.info(
                    "dashj-sync-diagnostic: store head {} at/beyond checkpoint {} for from-date {} — resuming",
                    currentHead.height, target.height, fromSecs
                )
                return
            }
            log.info(
                "dashj-sync-diagnostic: store head {} predates checkpoint {} for from-date {} — " +
                    "recreating diagnostic stores checkpointed at the chosen date",
                currentHead?.height, target.height, fromSecs
            )
            // The peergroup is down and (onCreate latch / checkMutex) no
            // checkService() can run concurrently; the only live consumer of
            // the old chain is newBestBlockListener — detach it, swap, re-attach.
            blockChain?.removeNewBestBlockListener(newBestBlockListener)
            blockStore?.close()
            headerStore?.close()
            blockChainFile?.delete()
            headerChainFile?.delete()
            blockStore = SPVBlockStore(Constants.NETWORK_PARAMETERS, blockChainFile)
            headerStore = SPVBlockStore(Constants.NETWORK_PARAMETERS, headerChainFile)
            // Same checkpoint mechanism as onCreate's fresh-store path: block
            // store to the chosen date, header store to the most recent checkpoint.
            var checkpointsInputStream = assets.open(Constants.Files.CHECKPOINTS_FILENAME)
            CheckpointManager.checkpoint(
                Constants.NETWORK_PARAMETERS, checkpointsInputStream, blockStore, fromSecs
            )
            checkpointsInputStream = assets.open(Constants.Files.CHECKPOINTS_FILENAME)
            CheckpointManager.checkpoint(
                Constants.NETWORK_PARAMETERS, checkpointsInputStream, headerStore,
                System.currentTimeMillis() / 1000
            )
            blockChain = BlockChain(Constants.NETWORK_PARAMETERS, wallet, blockStore)
            headerChain = BlockChain(Constants.NETWORK_PARAMETERS, headerStore)
            blockChain?.addNewBestBlockListener(newBestBlockListener)
            // Mirror onCreate's fresh-store masternode-list handling: the MN
            // list must re-bootstrap for the jumped-ahead height. checkService()
            // consumes the flag on the next (diagnostic) peergroup start.
            resetMNLists(false)
            resetMNListsOnPeerGroupStart = true
            log.info(
                "dashj-sync-diagnostic: diagnostic stores recreated at checkpoint height {} ({})",
                target.height, target.header.time
            )
        } catch (e: Exception) {
            // Best-effort: a failure here only costs sync time (worst case the
            // diagnostic syncs from its old position), never correctness.
            log.error("dashj-sync-diagnostic: failed to re-checkpoint diagnostic stores; continuing", e)
        }
    }

    private fun resetMNLists(requestFreshList: Boolean) {
        try {
            val manager = dashSystemService.system.masternodeListManager
            manager?.resetMNList(true, requestFreshList)
        } catch (x: RuntimeException) {
            // swallow this exception.  It is thrown when there is not a bootstrap file
            // there is not a bootstrap mnlist file for testnet
            log.info("error resetting masternode list with bootstrap files", x)
        }
    }

    /**
     * Starts the SDK engines for this service start ([PlatformSyncService.resume]) under
     * [applyTxRemovalsMutex]: a start kick issued while a removal stops the engines and reloads
     * the wallet manager would start the engine on the manager being closed. Called inline from
     * the start's own work, which teardown waits for.
     */
    private suspend fun resumeSdkEngines() = applyTxRemovalsMutex.withLock {
        platformSyncService.resume()
    }

    /**
     * One [applyUnconfirmedTxRemovals] at a time, from its engine stop to its engine start, and no
     * engine start of this service ([resumeSdkEngines]) in the middle of one.
     */
    private val applyTxRemovalsMutex = Mutex()

    /**
     * ACTION_APPLY_TX_REMOVALS, sent by the Remove button once a removal is recorded: when the
     * SDK owns L1, stops the SDK engines, reloads the SDK wallets from the database without the
     * removed transactions
     * ([de.schildbach.wallet.service.platform.sdk.UnconfirmedTxRemovalService.applyNow]), starts
     * the engines again and settles what the removal left (`finishOwed`, which also owes the
     * recovery filter rescan). Never throws except cancellation; nothing is reloaded before the
     * cutover or when the ownership cannot be read, and the removal then stays owed for the next
     * start. Serialized whole ([applyTxRemovalsMutex]): a second command never stops, reloads or
     * starts the engines in the middle of another's sequence.
     */
    private suspend fun applyUnconfirmedTxRemovals() = applyTxRemovalsMutex.withLock { applyOwedTxRemovalsLocked() }

    /** [applyUnconfirmedTxRemovals]'s sequence; the caller holds [applyTxRemovalsMutex]. */
    private suspend fun applyOwedTxRemovalsLocked() {
        val sdkOwnsL1 = try {
            cutoverCoordinator.sdkOwnsL1Flow().first()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not read the L1 ownership; not applying the transaction removals now", e)
            false
        }
        if (!sdkOwnsL1) return
        // The engines are stopped and the manager replaced only under the funding lock held
        // exclusive, which a payment under way holds shared: nothing selecting coins, broadcasting
        // or consuming a reservation is cut off, and no send runs across the swap. Exclusive is
        // fail-fast, so a payment under way is waited out here a bounded number of times; failing
        // that, the engines are left running and the removal stays owed for the next start.
        var applied = false
        for (attempt in 1..APPLY_TX_REMOVALS_ATTEMPTS) {
            val swapped = application.fundingSelectionLock.tryExclusive {
                platformSyncService.stopSdkEngines()
                unconfirmedTxRemovalService.applyNow()
                // Again: a start kick issued before this sequence and already past its cancel point
                // may have started the engines on the old manager meanwhile, and a running engine
                // would make the start below a no-op for the new one.
                platformSyncService.stopSdkEngines()
            }
            if (swapped != null) {
                applied = true
                break
            }
            delay(APPLY_TX_REMOVALS_RETRY_MS)
        }
        if (!applied) {
            log.warn("a payment kept the funding lock; the transaction removals are applied at the next start")
            return
        }
        // Not in a finally: a cancellation here is the service going away, and its next start
        // starts the engines (and applies whatever is still owed) anyway.
        platformSyncService.resume()
        unconfirmedTxRemovalService.finishOwed()
    }

    /**
     * The SDK half of ACTION_RESET_BLOCKCHAIN: when the SDK owns L1
     * (cutover committed + SDK L1 engine enabled), owe the SPV filter
     * rescan durably, as a first scan ([oweSdkRescanAsFirstScan]), so the
     * user-facing reset replays SDK history even when the engines stop
     * before the in-memory rewind persists: the scan gate holds the next
     * scan until the rewind is armed, and the debt clears only once it is
     * durable. Pre-cutover it is a no-op (a shadow-only SDK must not be
     * forced through a full rescan, and the dashj blockstore is no longer
     * deleted on reset either). Never throws; returns true only when the SDK
     * replay is owed, so the caller knows whether clearing the rescan
     * databases is safe.
     */
    private suspend fun oweSdkRescanForResetIfCutOver(): Boolean =
        BlockchainResetShutdownPolicy.oweSdkRescan(
            sdkOwnsL1 = { cutoverCoordinator.sdkOwnsL1Flow().first() },
            owe = { oweSdkRescanAsFirstScan("blockchain rescan") },
            onFailure = { t -> log.warn("SDK rescan for blockchain reset could not be owed", t) }
        )

    /**
     * Owes the SDK rescan to birth ([SdkWalletBinder.oweSpvRescanForReset]) as a FIRST scan:
     * until it reaches the chain tip every send is blocked, fixed amounts too, as during the
     * wallet's first scan after the cutover (11.9 blocked every send during a rescan).
     *
     * Both callers' replay is marked started on the blockchain-state row
     * (`WalletApplication.resetBlockchainInProcess`, and Rescan Blockchain again once the
     * rescan is owed), but the first-sync record made the send screens and the funding gate
     * ignore it: with the record, a replay only blocks a send of all funds. So the record goes first; if it cannot be removed nothing is owed and false
     * comes back ([L1ShadowSyncService.forgetFirstSyncDoneThenOweRescan]). Otherwise the
     * owe's result.
     */
    private suspend fun oweSdkRescanAsFirstScan(what: String): Boolean =
        l1ShadowSyncService.forgetFirstSyncDoneThenOweRescan(what) {
            sdkWalletBinder.oweSpvRescanForReset()
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Nothing before the foreground promotion below may stop the service:
        // this start's id is published to the self-stop gate only after it.
        log.info(".onStartCommand($intent, startId=$startId)")
        intent?.getStringExtra(START_REASON_EXTRA)?.let { reason ->
            log.info("ALARM-DIAG service started by alarm (reason={}) — a background FGS start WAS permitted", reason)
            // A periodic fire into a running service is not a service start, so
            // nothing else re-arms the alarm: step the cadence down here once
            // the usage tier has moved (see PeriodicAlarmTier).
            try {
                if (PeriodicAlarmTier.needsRearm(reason, config.lastUsedAgo)) {
                    log.info("ALARM-DIAG periodic tier changed since {} — re-arming", reason)
                    WalletApplication.scheduleStartBlockchainService(this)
                }
            } catch (t: Throwable) {
                log.warn("could not re-arm the periodic alarm after a tier change", t)
            }
        }
        super.onStartCommand(intent, flags, startId)
        // MO-995 CRASH FIX — this MUST stay synchronous, before the coroutine.
        //
        // A start delivered by `startForegroundService()` arms a system promise:
        // call `startForeground()` within a few seconds or the process is killed
        // with ForegroundServiceDidNotStartInTimeException. This call used to sit
        // INSIDE the `serviceScope.launch` below, behind
        // `onCreateCompleted.await()` — so the promise was satisfied only after
        // the service's whole async init had finished, and not at all if the
        // service was being torn down instead.
        //
        // Field crash (2026-09-02 18:48:44, prod 12.0.0-sync). An AlarmManager
        // `PendingIntent.getForegroundService` (WalletApplication:1689,
        // rescheduleService) fired while the idle detector was stopping the
        // service, so the start command and onDestroy interleaved:
        //
        //     18:48:44  idling detected, stopping service
        //     18:48:44  .onStartCommand(Intent { … (has extras) })
        //     18:48:44  .onDestroy()
        //     18:48:44  onStartCommand waiting for onCreate to complete...
        //     18:48:44  CrashReporter - crashing because of uncaught exception
        //     android.app.RemoteServiceException$ForegroundServiceDidNotStartInTimeException
        //
        // QA reported it as "crash on opening"; it actually fired while the app
        // sat idle, 12 hours before the wallet was next opened.
        //
        // A second shape of the same race (12.0.0-beta 39, 06:38:49) crashed
        // even with this call in place: the idle tick's bare stopSelf() ran
        // while the alarm's start was already queued, and the system tore the
        // service down with the foreground promise still open — that crashes
        // at once, before this line runs. Hence the stop id recorded below
        // and stopSelfIfNoNewerStart for every stop the service decides on.
        //
        // Safe here: Android guarantees `onCreate()` has RETURNED before
        // `onStartCommand()` runs, and Hilt injects `notificationService` in
        // `super.onCreate()` (line 1833), so the notification can be built. The
        // `onCreateCompleted` latch is about this service's own async init
        // coroutine, which the FGS deadline does not wait for.
        if (shouldPromoteToForeground(intent)) {
            startForegroundAndCatch(createNetworkSyncNotification())
        }
        // Only now, AFTER the promotion: from here on the service's own stops
        // use this start's id (see stopSelfIfNoNewerStart). Publishing it
        // earlier would let a stop running off Main in that window have its
        // stopSelfResult(startId) accepted while this start's foreground
        // promise is still open — the same crash. A stop in the window uses
        // the previous id and is refused instead; a must-stop then stays owed
        // to this command, whose coroutine below reads the debt after this.
        recordStartCommand(startId)
        recordWipeRequest(intent?.action)
        serviceScope.launch {
            log.info("onStartCommand waiting for onCreate to complete...")
            onCreateCompleted.await() // wait until onCreate is finished
            log.info("onCreate completed, processing onStartCommand")
            if (withContext(Dispatchers.Main) { handleWalletLifecycleCommand(intent?.action) }) {
                return@launch
            }
            if (intent != null) {
                propagateContext()
                log.info(
                    "service start command: $intent" + if (intent.hasExtra(Intent.EXTRA_ALARM_COUNT)) " (alarm count: " + intent.getIntExtra(
                        Intent.EXTRA_ALARM_COUNT, 0
                    ) + ")" else ""
                )
                val action = intent.action
                if (BlockchainService.ACTION_CANCEL_COINS_RECEIVED == action) {
                    // Same lane as notifyCoinsReceived, so reset-vs-notify can
                    // never interleave and the cancel binder call stays off
                    // this coroutine.
                    notificationHandler.post {
                        notificationCount = 0
                        notificationAccumulatedAmount = Coin.ZERO
                        notificationAddresses.clear()
                        nm!!.cancel(Constants.NOTIFICATION_ID_COINS_RECEIVED)
                    }
                } else if (BlockchainService.ACTION_APPLY_TX_REMOVALS == action) {
                    log.info("applying the recorded removals of unconfirmed transactions")
                    txRemovalScope.launch { applyUnconfirmedTxRemovals() }
                } else if (BlockchainService.ACTION_RESET_BLOCKCHAIN == action) {
                    log.info("will reset blockchain state on service shutdown")
                    resetBlockchainOnShutdown = true
                    // The dashj blockstore is kept (no dashj rescan); the
                    // reset is the SDK filter rescan owed here plus the
                    // database/MN-list cleanup on shutdown.
                    // The arm's persist hold + the drained-predicate keep the
                    // last-known balance from being overwritten mid-replay.
                    // Without an owed replay the databases are kept on
                    // shutdown, since nothing would repopulate them.
                    sdkRescanOwedForReset = oweSdkRescanForResetIfCutOver()
                    if (sdkRescanOwedForReset) {
                        // Again here, not only in resetBlockchainInProcess: an SDK update of the
                        // scan still at the old tip may have cleared the flag in between.
                        blockchainStateDataProvider.markReplayStartedForSdkTakeover()
                    }
                    if (!sdkRescanOwedForReset) {
                        log.warn("no SDK replay owed for blockchain reset; rescan databases will be kept")
                    }
                    // The reset happens on shutdown, so a refused stop stays owed.
                    // On Main, serialised with onStartCommand like the other stops.
                    withContext(Dispatchers.Main) {
                        stopSelfIfNoNewerStart("reset blockchain", mustStop = true)
                    }
                } else if (BlockchainService.ACTION_BROADCAST_TRANSACTION == action) {
                    val hash = Sha256Hash
                        .wrap(intent.getByteArrayExtra(BlockchainService.ACTION_BROADCAST_TRANSACTION_HASH))
                    log.info("broadcast transaction requested for hash: {}", hash)
                    val wallet = application.wallet
                    if (wallet != null) {
                        val tx = wallet.getTransaction(hash)
                        if (tx != null) {
                            log.info("found transaction {} in wallet", tx.txId)
                            if (peerGroup != null) {
                                val count = peerGroup!!.numConnectedPeers()
                                log.info("broadcasting transaction {} with {} connected peers", tx.txId, count)
                                var minimum = peerGroup!!.minBroadcastConnections
                                // if the number of peers is <= 3, then only require that number of peers to send
                                // if the number of peers is 0, then require 3 peers (default min connections)
                                if (count in 1..3) minimum = count
                                peerGroup!!.broadcastTransaction(tx, minimum, true)
                                log.info("transaction {} broadcast initiated", tx.txId)
                            } else {
                                log.warn("peergroup not available, not broadcasting transaction {}", tx.txId)
                                // tx.confidence.setPeerInfo(0, 1)
                            }
                        } else {
                            log.error("transaction {} not found in wallet", hash)
                        }
                    } else {
                        log.error("wallet is null, cannot broadcast transaction")
                    }
                } else if (BlockchainService.ACTION_RESET_BLOOMFILTERS == action) {
                    if (peerGroup != null) {
                        log.info("recalculating bloom filters")
                        peerGroup!!.recalculateFastCatchupAndFilter(PeerGroup.FilterRecalculateMode.FORCE_SEND_FOR_REFRESH)
                    } else {
                        log.info("peergroup not available, not recalculating bloom filers")
                    }
                }
            } else {
                log.warn("service restart, although it was started as non-sticky")
            }
            log.info(".onStartCommand($intent) finished")
        }
        return START_NOT_STICKY
    }

    @SuppressLint("WrongConstant")
    private fun startForeground(notification: Notification) {
        //Shows ongoing notification promoting service to foreground service and
        //preventing it from being killed in Android 26 or later
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                Constants.NOTIFICATION_ID_BLOCKCHAIN_SYNC, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(Constants.NOTIFICATION_ID_BLOCKCHAIN_SYNC, notification)
        }
        foregroundService = ForegroundService.BLOCKCHAIN_SYNC
    }

    /**
     * Does this start command carry the foreground-service promise?
     *
     * Extracted as a pure, static-side function so the MO-995 crash condition
     * is unit-testable without the Android service lifecycle — the bug was a
     * MISSED call, and a missed call is only testable if the decision to make
     * it is separable from making it.
     *
     * A null intent (a restart delivery after the process was killed) carries
     * no promise: the system re-delivers it without a fresh
     * `startForegroundService()`, so promoting would be wrong.
     */
    private fun shouldPromoteToForeground(intent: Intent?): Boolean =
        carriesForegroundStartPromise(intent?.extras)

    private fun startForegroundAndCatch(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startForeground(notification)
                log.info("start foreground service")
            } catch (e: ForegroundServiceStartNotAllowedException) {
                // The app is in the background and is not allowed to promote to the foreground.
                // Don't retry on a delay - a postDelayed() retry can't beat the ~5s startForeground()
                // deadline. Just log and continue running as an ordinary background service; the
                // service is re-promoted later via rescheduleService()/forceForeground() once the app
                // is foregrounded. (Matches upstream bitcoin-wallet BlockchainService behavior.)
                log.warn("foreground start not allowed, continuing as background service", e)
            }
        } else {
            startForeground(notification)
            log.info("start foreground service")
        }
    }

    override fun onDestroy() {
        log.info(".onDestroy()")
        replayWakeLock.retire()
        pendingDestroys.schedule(SystemClock.elapsedRealtime())
        super.onDestroy()
        // unregister receivers on the main thread, if they were registered
        // in some cases, onDestroy is called soon after onCreate and before its coroutine finishes
        if (tickRecieverRegistered) {
            unregisterReceiver(tickReceiver)
            tickRecieverRegistered = false
        }
        if (networkCallbackRegistered) {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            networkCallbackRegistered = false
            impedimentGate.update { defaultNetwork.clear() }
        }

        log.info("receivers unregistered, Now starting coroutine to finish the rest of the cleanup")

        rescheduleIfReplayInterrupted()

        // Monitor the entire cleanup process with timeout reporting
        val cleanupThread = Thread.currentThread()
        val cleanupMonitorJob = serviceScope.launch {
            delay(5_000) // Wait 5 seconds before first check
            var checkCount = 0
            while (isActive) {
                if (checkCount > 4) return@launch
                checkCount++
                log.warn("onDestroy() cleanup is taking longer than {} seconds", 5 * checkCount)
                try {
                    val anrException = AnrException(cleanupThread)
                    anrException.logProcessMap()
                } catch (e: Exception) {
                    log.error("Failed to dump thread traces during cleanup timeout", e)
                }
                // Wait another 5 seconds before next check
                delay(5_000)
            }
        }

        serviceScope.launch {
            // Prevent multiple cleanup operations using atomic flag.
            //
            // This claim is made BEFORE the try below, because the loser of the race must not run
            // that try's finally block: it owns neither isCleaningUp nor cleanupDeferred nor
            // checkMutex, and serviceJob.cancel() there would cancel the WINNER's cleanup out from
            // under it (serviceScope is built on serviceJob). Returning from inside the try also
            // ran the finally, so one scheduled destroy decremented pendingDestroys twice and could
            // drive it negative — at which point isCleaningUpNow and awaitPreviousInstanceCleanup
            // both report "nothing pending" and a new instance races the old one for the wallet
            // file lock, which is the OverlappingFileLockException this counter exists to prevent.
            if (!isCleaningUp.compareAndSet(false, true)) {
                log.info("Another onDestroy() is already running cleanup, skipping duplicate cleanup")
                pendingDestroys.finish()
                cleanupMonitorJob.cancel()
                return@launch
            }
            try {
                if (deleteWalletFileOnShutdown) {
                    // A wipe: before any of the teardown below (the SDK shutdown, the peer group,
                    // the wallet detach in finishWalletWipe), raise the payment paths' wipe barrier
                    // (Reset Wallet raised it already; this covers a wipe command from anywhere
                    // else) and wait, with no timeout, for every payment admitted before it - an
                    // SDK funding or broadcast, a BIP70 POST - to finish. Nothing here holds
                    // anything those could need yet, and from now on no new one is admitted, so
                    // nothing the teardown awaits can wait for the barrier.
                    application.fundingSelectionLock.raiseWipeBarrier()
                    application.fundingSelectionLock.awaitWipeDrained()
                }
                log.info("The onCreateCompleted is active: {}", onCreateCompleted.isActive)
                onCreateCompleted.await() // wait until onCreate is finished
                log.info("The check() mutex is locked: {}", checkMutex.isLocked)

                // Create cleanup coordination only if none exists or existing one is already completed
                val existingCleanup = cleanupDeferred
                if (existingCleanup == null || existingCleanup.isCompleted) {
                    cleanupDeferred = CompletableDeferred()
                    log.info("Created new cleanupDeferred for coordination (previous was {})",
                        if (existingCleanup == null) "null" else "completed")
                } else {
                    log.info("Using existing active cleanupDeferred for coordination")
                }

                // Try to acquire mutex with timeout
                val mutexAcquired = withTimeoutOrNull(5_000) {
                    checkMutex.lock()
                    true
                } != null

                if (!mutexAcquired) {
                    log.error("CRITICAL: Failed to acquire check() mutex within 5 seconds")
                    log.error("A check() operation appears to be deadlocked - proceeding with cleanup anyway")
                    log.error("This may result in resource leaks but allows service restart")
                    // Dump all thread stack traces using AnrException
                    try {
                        val anrException = de.schildbach.wallet.util.AnrException(Thread.currentThread())
                        anrException.logProcessMap()
                    } catch (e: Exception) {
                        log.error("Failed to dump thread traces", e)
                    }

                }

                log.info("detaching from wallet")
                WalletApplication.scheduleStartBlockchainService(this@BlockchainServiceImpl) //disconnect feature
                blockChain?.removeNewBestBlockListener(newBestBlockListener)
                // Cancel tx confidence monitoring job before cleanup to prevent CME
                txConfidenceJob?.cancel()
                txConfidenceJob?.join()
                txConfidenceJob = null

                val wallet = application.wallet
                if (wallet != null) {
                    wallet.removeChangeEventListener(walletEventListener)
                    wallet.removeCoinsSentEventListener(walletEventListener)
                    wallet.removeCoinsReceivedEventListener(walletEventListener)

                    stopMonitoringOlderTransactions(wallet)
                }
                // A removal cancelled here, or one launched after this (it never runs), stays
                // owed, and the next start applies it.
                txRemovalJob.cancel()
                if (withTimeoutOrNull(5_000) { txRemovalJob.join() } == null) {
                    log.warn("a transaction removal did not stop within 5 s; shutting the SDK down anyway")
                }
                platformSyncService.shutdown()
                // Snapshot peerGroup into a local. onDestroy() may proceed without the check()
                // mutex (after the 5s timeout above), so a concurrent checkService() can set the
                // peerGroup field to null between this guard and any later deref. Using the local
                // avoids that check-then-act race (previously an NPE at peerGroup!!.forceStop()).
                val localPeerGroup = peerGroup
                if (localPeerGroup != null) {
                    log.info("shutting down peerGroup and system services")
                    propagateContext()
                    // we may need to skip these, or move them to after the forceStop because they grab a lock
                    if (!localPeerGroup.lock.isLocked) {
                        localPeerGroup.removeDisconnectedEventListener(peerConnectivityListener)
                        localPeerGroup.removeConnectedEventListener(peerConnectivityListener)
                        localPeerGroup.removeTimeoutErrorListener(timeoutErrorListener)
                    }
                    dashSystemService.system.removeWallet(wallet)
                    localPeerGroup.removeWallet(application.wallet)
                    platformSyncService.removePreBlockProgressListener(blockchainDownloadListener)
                    log.info("CLEANUP STEP 1: peerGroup listeners and wallet removed")
                    blockchainStateDataProvider.setNetworkStatus(NetworkStatus.DISCONNECTING)
                    log.info("CLEANUP STEP 2: About to call peerGroup.forceStop(7000)")
                    localPeerGroup.forceStop(7_000)
                    log.info("CLEANUP STEP 2: peerGroup.forceStop() completed")
                    blockchainStateDataProvider.setNetworkStatus(NetworkStatus.STOPPED)
                    log.info("CLEANUP STEP 3: About to close dashSystemService.system")
                    dashSystemService.system.close()
                    log.info("CLEANUP STEP 3: Dash system services are shutdown")
                    if (wallet != null) {
                        wallet.riskAnalyzer = defaultRiskAnalyzer
                    }
                    log.info("CLEANUP STEP 4: About to shutdown riskAnalyzer")
                    riskAnalyzer?.shutdown()
                    log.info("CLEANUP STEP 4: riskAnalyzer shutdown completed, peergroup fully stopped")
                }
                log.info("CLEANUP STEP 5: About to stop peerConnectivityListener")
                peerConnectivityListener?.stop()
                log.info("CLEANUP STEP 5: peerConnectivityListener stopped")
                delayHandler.removeCallbacksAndMessages(null)
                // Drain-and-quit the notification lane: processes anything
                // already posted (including the listener's final cancel above),
                // then lets the thread exit.
                notificationHandlerThread.quitSafely()
                log.info("CLEANUP STEP 6: delayHandler callbacks cleared")
                try {
                    log.info("closing blockchain stores")
                    blockStore?.close()
                    headerStore?.close()
                } catch (x: BlockStoreException) {
                    throw RuntimeException(x)
                }
                saveWalletOnShutdown()
                // wakeLock is only assigned in onCreate; if onDestroy runs after an early/partial
                // onCreate it may still be null, so guard rather than assert.
                wakeLock?.let { lock ->
                    // One release per owner: the replay's own acquisition first
                    // (an interrupted replay never reached its completion
                    // release), then whatever the dashj path still holds.
                    replayWakeLock.releaseForTeardown()
                    if (lock.isHeld) {
                        log.debug("wakelock still held, releasing")
                        lock.release()
                    }
                }
                val shutdownPlan = BlockchainResetShutdownPolicy.plan(
                    resetBlockchainOnShutdown = resetBlockchainOnShutdown,
                    deleteWalletFileOnShutdown = deleteWalletFileOnShutdown,
                    sdkRescanOwedForReset = sdkRescanOwedForReset
                )
                if (shutdownPlan.resetMnListsAndState) {
                    if (shutdownPlan.deleteStores) {
                        log.info("removing blockchain")
                        blockChainFile?.delete()
                        headerChainFile?.delete()
                    } else {
                        // Rescan keeps the dashj blockstore; only the SDK replays.
                        log.info("resetting blockchain state (keeping dashj blockstore)")
                    }
                    resetMNLists(false)
                    if (shutdownPlan.wipeWallet) {
                        log.info("removing wallet file and app data")
                        // The Kotlin-SDK engines must be provably down before the wipe
                        // deletes app data. platformSyncService.shutdown() above already
                        // stops them on every build type; this explicit stop keeps the
                        // wipe independent of that path (a no-op when already stopped).
                        platformSyncService.stopSdkEngines()
                        // Suspends for as long as the wipe takes (nearly two
                        // minutes of SDK cleanup on a live mainnet wallet)
                        // WITHOUT blocking this dispatcher thread, which is
                        // what the old runBlocking clear did.
                        // A confirmed Reset Wallet in this process wipes even if its
                        // marker now reads as unknown; without one the marker decides.
                        application.finishWalletWipe(
                            beginConfirmed = WalletApplicationExt.consumeConfirmedWipeBegin()
                        )
                    } else if (shutdownPlan.clearRescanDatabases) {
                        //Clear the blockchain identity
                        application.clearDatabasesForRescan()
                    } else if (shutdownPlan.keepRescanDatabases) {
                        // No SDK replay owed and dashj keeps its stores (no
                        // wallet.reset()), so a clear would never be refilled.
                        log.warn("no SDK replay owed; keeping rescan databases")
                    }
                    resetBlockchainState()
                }
                log.info("closing bootstrap streams")
                closeStream(mnlistinfoBootStrapStream)
                closeStream(qrinfoBootStrapStream)
            } finally {
                log.info("serviceJob cancelled after " + (System.currentTimeMillis() - serviceCreatedAt) / 1000 / 60 + " minutes")
                serviceJob.cancel()
                if (checkMutex.isLocked) {
                    checkMutex.unlock()
                }
                cleanupDeferred?.complete(Unit)
                isCleaningUp.set(false)
                pendingDestroys.finish()
                // Cancel the cleanup monitor since cleanup is done
                cleanupMonitorJob.cancel()
            }
        }
        log.info("service was up for " + (System.currentTimeMillis() - serviceCreatedAt) / 1000 / 60 + " minutes")
    }

    private fun resetBlockchainState() {
        syncPercentage = 0
    }

    override fun onTrimMemory(level: Int) {
        log.info("onTrimMemory({}) called", level)
        if (shouldStopForMemoryPressure(level)) {
            // Stop gracefully so the wallet is saved cleanly, and come back once memory frees up.
            log.warn("memory pressure (onTrimMemory level {}), stopping service", level)
            // A refused stop needs no debt and arms nothing: a newer start is about to run, and
            // the next trim callback or idle tick re-decides. An accepted one arms the restart.
            stopSelfForRecovery("memory pressure")
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onTimeout(startId: Int, fgsType: Int) {
        log.info("onTimeoutCalled({}, {})", startId, fgsType)
        log.info("DataSync foreground service 6-hour limit exceeded, stopping service")

        // Android 15 crashes a timed-out dataSync service that is still in the
        // foreground a few seconds later (ForegroundServiceDidNotStopInTimeException).
        // Leave the foreground FIRST: per ActiveServices (android15-release and
        // main), stopForeground runs maybeStopFgsTimeoutLocked, which removes
        // SERVICE_FGS_CRASH_TIMEOUT_MSG — so this alone meets the deadline.
        // The stop itself then goes through stopSelfIfNoNewerStart like every
        // other self-stop: a bare stopSelf() with an alarm's foreground start
        // queued is the ForegroundServiceDidNotStartInTimeException teardown.
        // That queued start is safe too: its startForeground() clears
        // fgRequired before the "time limit already exhausted" refusal is
        // thrown (caught in startForegroundAndCatch), and the owed stop then
        // stops the service from that command.
        // Before the timeout notification: it reuses the sync notification's id,
        // which REMOVE would otherwise cancel.
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundService = ForegroundService.NONE
        } catch (e: Exception) {
            log.error("Error leaving the foreground on timeout", e)
        }

        // Show notification about the timeout
        showTimeoutNotification()

        try {
            stopSelfIfNoNewerStart("fgs timeout", mustStop = true)
        } catch (e: Exception) {
            log.error("Error stopping service on timeout", e)
        }

        super.onTimeout(startId, fgsType)
    }

    @SuppressLint("WrongConstant")
    private fun showTimeoutNotification() {
        val mainActivityIntent = MainActivity.createIntent(this).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            mainActivityIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            blockchainState?.replaying == true -> getString(R.string.notification_sync_paused)
            else -> getString(R.string.notification_background_processes_paused)
        }
        val text = getString(R.string.notification_background_processes_paused_text)
        
        val notification = NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID_ONGOING)
            .setSmallIcon(R.drawable.ic_dash_d_white)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        
        nm?.notify(Constants.NOTIFICATION_ID_BLOCKCHAIN_SYNC, notification)
    }

    private fun createNetworkSyncNotification(blockchainState: BlockchainState? = null): Notification {
        val notificationIntent = createIntent(this)
        val message = if (blockchainState != null) BlockchainStateUtils.getSyncStateString(
            blockchainState,
            this
        ) else getString(
            R.string.blockchain_state_progress_downloading, "0"
        )
        return notificationService.buildNotification(
            message ?: "",
            getString(R.string.app_name),
            null,
            notificationIntent,
            Constants.NOTIFICATION_CHANNEL_ID_ONGOING
        )
    }

    /**
     * The rest of the replay wake lock's decision: an SDK engine start in flight,
     * or the SDK still saving the scan. The same two holds the tick computes, read
     * live so an event recheck sees them as they are now, not as the last tick
     * recorded them (D-1632-01). [DurableHeightTracker.msSinceChange] reads the
     * tracker without recording, so only the tick ages the durable height.
     */
    private fun replayWakeLockOtherHolds(nowMs: Long): Boolean {
        if (!dashjHeldByCutover) return false
        if (engineStartHoldsService(l1ShadowSyncService.engineStartingSinceMs(), nowMs)) return true
        val durableHeight = l1ShadowSyncService.durableSyncedHeight()
        return durableLagHoldsService(
            durableHeight,
            l1ShadowSyncService.engineCommittedHeight(),
            durableHeightTracker.msSinceChange(durableHeight, nowMs)
        )
    }

    /** The replay half of the hold decision, read now. */
    private fun replayWakeLockDue(): Boolean = dashjHeldByCutover && replayHoldsWakeLock(
        replaying = blockchainState?.replaying == true && !sdkBindBlocked(),
        networkImpeded = impediments.contains(Impediment.NETWORK),
        filterScanWedged = l1ShadowSyncService.filterScanWedged()
    )

    private fun updateBlockchainStateImpediments() {
        blockchainStateDataProvider.updateImpediments(impediments)
        // The network back or gone (any impediment change): the replay may be
        // due the lock again, or no longer, and the tick will not come while
        // the CPU sleeps.
        replayWakeLock.recheck()
    }

//    /**
//     * Check impediments and start/stop peergroup accordingly
//     * Can be called from network callbacks or security health observers
//     */
//    private fun checkImpediments() {
//        serviceScope.launch {
//            try {
//                // make sure that onCreate is finished
//                onCreateCompleted.await()
//                log.info("acquiring check() mutex")
//
//                // Use withLock to guarantee mutex release even if coroutine is cancelled
//                checkMutex.withLock {
//                    try {
//                        checkService()
//                    } catch (e: Exception) {
//                        log.error("checkService() failed with exception", e)
//                        // Don't rethrow - we want to ensure clean mutex release
//                    }
//                }
//                log.info("releasing check() mutex")
//            } catch (e: Exception) {
//                log.error("check() failed", e)
//            }
//        }
//    }

    private fun updateBlockchainState() {
        val percent = percentageSync()
        val stage = if (peerGroup != null) peerGroup!!.syncStage else null

        // DIAGNOSTIC (Tools toggle): when the cutover has committed (SDK owns L1)
        // AND the diagnostic un-held dashj, dashj is running purely as a backup /
        // parity check — it must NOT overwrite the shared blockchain_state row
        // (percentageSync/syncStage/impediments) the SDK now drives (Option B).
        // Route its progress to the isolated diagnostic holder instead and return.
        if (dashjSyncDiagnostic && dashjHeldByCutover) {
            publishDashjDiagnostic(percent, stage)
            return
        }

        // Pre-cutover with the diagnostic on: dashj IS still the primary L1
        // engine, so keep writing the shared row exactly as before AND mirror
        // its progress into the diagnostic readout (additive).
        if (dashjSyncDiagnostic) {
            publishDashjDiagnostic(percent, stage)
        }

        // Flag off (or pre-cutover flag off): byte-for-byte the original call.
        blockchainStateDataProvider.updateBlockchainState(
            blockChain!!, impediments, percent, stage
        )
    }

    /**
     * Record one dashj progress sample for the isolated diagnostic holder
     * ([dashjDiagnosticSyncState]) and schedule a publication. Never blocks:
     * the work runs in [runDashjDiagnosticPass], one pass at a time.
     */
    private fun publishDashjDiagnostic(rawPercent: Int, stage: PeerGroup.SyncStage?) {
        lastDiagnosticSample = DashjDiagnosticSample(rawPercent, stage)
        dashjDiagnosticRepublisher.request()
    }

    /**
     * Publish the latest dashj progress sample to the isolated diagnostic
     * holder ([dashjDiagnosticSyncState]). Once dashj has caught up (100%) read
     * the latest SDK-vs-dashj parity verdict from the L1 shadow-sync harness
     * ([L1ShadowSyncService.latestParity]) and colour the readout
     * MATCH/BALANCE_MATCH/MISMATCH; while syncing the verdict is UNKNOWN.
     *
     * FRESHNESS GATE (owner's spec): 100% and the verdict colour must land
     * TOGETHER, and only once the parity check has actually run against the
     * caught-up dashj state. A report captured while dashj was still
     * downloading (or from a previous run — [L1ShadowSyncService.latestParity]
     * is a sticky StateFlow) proves nothing about the final state, so until a
     * report whose [ParityReport.timestampMs] is at/after the moment dashj
     * reached 100 ([dashjCaughtUpAtMs]) exists, the snapshot is published with
     * `verifying = true` (internal percent held at 99, verdict UNKNOWN) and
     * the Tools readout shows a neutral "Verifying" instead of a percentage.
     * Logs a single SDK-vs-dashj line each time the verdict changes —
     * necessarily at/after that same moment.
     *
     * Runs only on [dashjDiagnosticRepublisher], so passes never overlap: the
     * read, the verdict and the write below are one step as far as any other
     * publication is concerned.
     */
    private suspend fun runDashjDiagnosticPass() {
        if (!dashjSyncDiagnostic) {
            // Turned off since this pass was requested, possibly while an
            // earlier pass was writing. Leave the inert default behind.
            dashjDiagnosticSyncState.reset()
            lastDiagnosticParity = null
            dashjCaughtUpAtMs = null
            return
        }
        val (rawPercent, stage) = lastDiagnosticSample
        // The shared-row percentage is TIME-weighted (block timestamps vs the
        // clock), which wobbles non-monotonically on testnet's irregular block
        // production and under-reads badly (e.g. 52% shown at ~75% of blocks
        // downloaded). For the DIAGNOSTIC readout use a HEIGHT-based percent
        // during block download — downloaded height over the peers' most
        // common tip height — which is monotonic and matches reality. Fall
        // back to the time-based figure outside the BLOCKS stage (headers /
        // masternode-list phases have no meaningful block-height ratio) or
        // when heights aren't available. Diagnostic-only: the shared
        // blockchain_state row and the pre-cutover UI are untouched.
        val percent = run {
            val tip = try { peerGroup?.mostCommonChainHeight ?: 0 } catch (_: Exception) { 0 }
            val height = try { blockChain?.bestChainHeight ?: 0 } catch (_: Exception) { 0 }
            if (stage == PeerGroup.SyncStage.BLOCKS && tip > 0 && height in 1..tip) {
                ((height.toLong() * 100L) / tip.toLong()).toInt()
            } else {
                rawPercent
            }
        }
        // Stamp the moment dashj first reaches 100 this stretch; forget it if
        // the chain falls behind again (new blocks arrived) so the next
        // catch-up demands a fresh report of its own.
        if (percent >= 100) {
            if (dashjCaughtUpAtMs == null) {
                dashjCaughtUpAtMs = System.currentTimeMillis()
                log.info(
                    "dashj-sync-diagnostic: dashj chain caught up — showing 'Verifying' " +
                        "until a parity report computed against the caught-up state arrives"
                )
                // The harness gates its hourly breakdown on the same moment:
                // a run started while dashj was behind produces findings this
                // method will reject, and used to spend the slot anyway.
                l1ShadowSyncService.dashjCaughtUp(dashjCaughtUpAtMs)
            }
        } else {
            if (dashjCaughtUpAtMs != null) l1ShadowSyncService.dashjCaughtUp(null)
            dashjCaughtUpAtMs = null
        }
        val report = l1ShadowSyncService.latestParity.value
        // The findings only count while the SDK store still reads as their run
        // read it: a change whose event was lost must not leave MATCH standing.
        val verdict = deriveCurrentDashjDiagnosticVerdict(
            percent,
            report,
            l1ShadowSyncService.latestBreakdownFindings.value,
            dashjCaughtUpAtMs,
            l1ShadowSyncService::breakdownFindingsStillCurrent
        )
        val freshReport = verdict.freshReport
        if (verdict.parity != DashjDiagnosticSyncState.Parity.UNKNOWN &&
            freshReport != null &&
            verdict.parity != lastDiagnosticParity
        ) {
            val freshFindings = verdict.freshFindings
            log.info(
                "dashj-sync-diagnostic: dashj caught up (100%) — parity {} " +
                    "estimated sdk={} dashj={} confirmed sdk={} dashj={} tx sdk={} dashj={} " +
                    "breakdown={}",
                verdict.parity, freshReport.sdkDuffs, freshReport.dashjDuffs,
                freshReport.sdkConfirmedDuffs, freshReport.dashjAvailableDuffs,
                freshReport.sdkTxCount, freshReport.dashjTxCount,
                freshFindings?.let { it.reason ?: "clean (${it.valueCompared} values compared)" }
                    ?: "not run since dashj caught up"
            )
        }
        lastDiagnosticParity = verdict.parity
        commitDashjDiagnostic(dashjDiagnosticSyncState, percent, stage?.name, verdict, report)
    }

    override fun getConnectedPeers(): List<Peer> {
        return if (peerGroup != null) peerGroup!!.connectedPeers else emptyList()
    }

    override fun getRecentBlocks(maxBlocks: Int): List<StoredBlock> {
        val blocks: MutableList<StoredBlock> = ArrayList(maxBlocks)
        try {
            var block = blockChain?.chainHead
            while (block != null) {
                blocks.add(block)
                if (blocks.size >= maxBlocks) break
                block = block.getPrev(blockStore)
            }
        } catch (x: BlockStoreException) {
            // swallow
        }
        return blocks
    }

    private fun broadcastPeerState(numPeers: Int) {
        val broadcast = Intent(BlockchainService.ACTION_PEER_STATE)
        broadcast.setPackage(packageName)
        broadcast.putExtra(BlockchainService.ACTION_PEER_STATE_NUM_PEERS, numPeers)
        LocalBroadcastManager.getInstance(this).sendBroadcast(broadcast)
    }

    private fun handleBlockchainStateNotification(blockchainState: BlockchainState?) {
        // send this out for the Network Monitor, other activities observe the database
        val broadcast = Intent(BlockchainService.ACTION_BLOCKCHAIN_STATE)
        broadcast.setPackage(packageName)
        LocalBroadcastManager.getInstance(this).sendBroadcast(broadcast)
        if (blockchainState != null) {
            updateSyncNotification(blockchainState)
        }
        this.blockchainState = blockchainState
        maybeRecoverIdentityPostCutover(blockchainState)
    }

    /**
     * Show the ongoing sync notification while syncing, and leave the
     * foreground once sync has finished — unless [foregroundDemotionGate] is
     * holding it, in which case the tick calls this again when the hold ends.
     */
    private fun updateSyncNotification(blockchainState: BlockchainState) {
        val bestChainDate = blockchainState.bestChainDate
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bestChainDate != null) {
            //Handle Ongoing notification state
            val syncing =
                bestChainDate.time < Utils.currentTimeMillis() - DateUtils.HOUR_IN_MILLIS //1 hour
            // NotificationManager calls are synchronous binder IPC and this
            // observer runs on MAIN for every blockchain-state DB write — same
            // blocked-binder ANR shape as the peer-connectivity listener. Ship
            // the notification work to the notification lane.
            notificationHandler.post {
                try {
                    if (!syncing && blockchainState.bestChainHeight == config.bestChainHeightEver) {
                        if (foregroundDemotionGate.mayDemote()) {
                            //Remove ongoing notification if blockchain sync finished
                            stopForeground(true)
                            foregroundService = ForegroundService.NONE
                            nm!!.cancel(Constants.NOTIFICATION_ID_BLOCKCHAIN_SYNC)
                        } else {
                            log.info(
                                "sync finished, but the SDK engine is still starting or saving the scan — " +
                                    "staying in the foreground until it is done"
                            )
                        }
                    } else if (blockchainState.replaying || syncing) {
                        //Shows ongoing notification when synchronizing the blockchain
                        val notification = createNetworkSyncNotification(blockchainState)
                        nm!!.notify(Constants.NOTIFICATION_ID_BLOCKCHAIN_SYNC, notification)
                    }
                } catch (e: RuntimeException) {
                    log.warn("notification manager call failed, system may be shutting down", e)
                }
            }
        }
    }

    /**
     * FIX 1: once the cutover is committed the dashj peerGroup never starts, so its
     * PreBlocksDownloadListener never fires [PlatformSyncService.preBlockDownload] —
     * the trigger that, on a wallet RESTORE, discovered the DashPay identity from the
     * restored keys and enqueued the identity/username/contacts recovery. Re-arm that
     * trigger here: when the SDK-sourced L1 scan first reports synced (the
     * blockchain_state row is SDK-written post-cutover), run the same discovery once.
     *
     * Inert pre-cutover ([dashjHeldByCutover] == false): the dashj preBlockDownload
     * path still owns discovery, so this never double-runs it. Idempotent: fires at
     * most once via [postCutoverIdentityRecoveryTriggered], re-armed (spaced by
     * [POST_CUTOVER_IDENTITY_RETRY_INTERVAL_MS]) when the attempt throws OR completes
     * without recovering anything while the wallet still has no identity — the two
     * cases where the hook has demonstrably not done its job. It is NOT re-armed once
     * an identity exists, so a normal wallet does not re-run discovery on every
     * blockchain-state write.
     *
     * FIX 2 (the dark notification bell): discovery alone left the PERIODIC
     * contact-request poll unarmed for the rest of the session. Pre-cutover the
     * 15-second [PlatformSyncService.updateContactRequests] ticker is armed by
     * `initSync(true)` at the end of [PlatformSyncService.preBlockDownload] — which
     * never runs once the cutover is committed — and the recovery branch arms it in
     * RestoreIdentityWorker. A normal post-cutover launch of a wallet with an
     * existing identity hit NEITHER path, so a contact request arriving mid-session
     * was never fetched: the (fully reactive) home-screen bell had no DB change to
     * react to, and a fresh contact payment's DIP-15 attribution had no friendship
     * keychain to match, until a screen visit forced a one-shot pass
     * (ContactsFragment / NotificationsFragment → `updateDashPayState()`). Mirror
     * the preBlockDownload contract here: when no recovery was enqueued, arm the
     * ticker. When a recovery WAS enqueued, RestoreIdentityWorker arms it at the
     * end, exactly as before. `updateContactRequests` self-gates on having an
     * identity, so arming on an identity-less wallet is a cheap no-op — the same
     * behavior preBlockDownload has always had.
     */
    private fun maybeRecoverIdentityPostCutover(blockchainState: BlockchainState?) {
        if (!dashjHeldByCutover) return // pre-cutover: the dashj peerGroup path owns discovery
        if (!Constants.SUPPORTS_PLATFORM) return
        if (blockchainState?.isSynced() != true) return
        // Checked BEFORE the latch so a rate-limited tick does not consume the shot.
        val retryAtMs = postCutoverIdentityRecoveryRetryAtMs.get()
        if (retryAtMs != 0L && System.currentTimeMillis() < retryAtMs) return
        if (!postCutoverIdentityRecoveryTriggered.compareAndSet(false, true)) return

        log.info("cutover committed and SDK L1 scan synced — triggering identity/contacts discovery")
        serviceScope.launch {
            try {
                val recoveryEnqueued = platformSyncService.discoverAndRecoverIdentity()
                if (!recoveryEnqueued) {
                    // Arm the periodic contact-request poll (see FIX 2 in the KDoc).
                    // The one-shot updateContactRequests(true) inside
                    // discoverAndRecoverIdentity's else-branch already ran, so no
                    // blocking first update is requested here.
                    platformSyncService.initSync()
                    // A plain `false` is NOT proof there is nothing to recover: it is
                    // also what a refused discovery (guard held), a transient DAPI
                    // miss, or a discovery that raced an identity-DB wipe returns. If
                    // the wallet still has no identity at all, the hook has not done
                    // its job — re-arm it (spaced) so a later synced tick can try
                    // again, instead of staying dead for this service's lifetime.
                    // When an identity DOES exist, false means the else-branch ran its
                    // contact refresh: leave the latch set, exactly as before, so this
                    // does not re-run on every blockchain-state write.
                    if (!identityRepo.hasIdentity()) {
                        postCutoverIdentityRecoveryRetryAtMs.set(
                            System.currentTimeMillis() + POST_CUTOVER_IDENTITY_RETRY_INTERVAL_MS
                        )
                        postCutoverIdentityRecoveryTriggered.set(false)
                        log.info(
                            "post-cutover identity discovery found nothing and the wallet has no identity — " +
                                "re-arming; next attempt no sooner than {} ms from now",
                            POST_CUTOVER_IDENTITY_RETRY_INTERVAL_MS
                        )
                    }
                }
            } catch (e: Exception) {
                log.error("post-cutover identity discovery/recovery failed", e)
                postCutoverIdentityRecoveryRetryAtMs.set(
                    System.currentTimeMillis() + POST_CUTOVER_IDENTITY_RETRY_INTERVAL_MS
                )
                postCutoverIdentityRecoveryTriggered.set(false) // allow a later synced tick to retry
            }
        }
    }

    private fun percentageSync(): Int {
        return syncPercentage
    }

    private var handleContactPaymentsJob: Job? = null
    private val pendingContactPaymentTxs = mutableListOf<Transaction>()

    private fun handleContactPayments(tx: Transaction) {
        if (blockchainState?.replaying != true) {
            synchronized(pendingContactPaymentTxs) {
                pendingContactPaymentTxs.add(tx)
            }
            handleContactPaymentsJob?.cancel()
            handleContactPaymentsJob = serviceScope.launch {
                delay(TimeUnit.SECONDS.toMillis(1)) // debounce delay, 1 second
                val txsToProcess = synchronized(pendingContactPaymentTxs) {
                    pendingContactPaymentTxs.toList().also { pendingContactPaymentTxs.clear() }
                }
                txsToProcess.forEach { identityRepo.updateFrequentContacts(it) }
            }
        }
    }

    private fun updateAppWidget() {
        // val balance = application.getWalletBalance()
        WalletBalanceWidgetProvider.updateWidgets(this@BlockchainServiceImpl, balance)
    }

    fun forceForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(this, BlockchainServiceImpl::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    ContextCompat.startForegroundService(this, intent)
                    // call startForeground just after startForegroundService.
                    startForegroundAndCatch(createNetworkSyncNotification())
                } catch (e: ForegroundServiceStartNotAllowedException) {
                    // Not allowed to start an FGS from the background. The service is never created,
                    // so no startForeground() promise is armed - nothing to clean up, just log.
                    // (Matches upstream bitcoin-wallet BlockchainService.start().)
                    log.info("failed to start in foreground", e)
                }
            } else {
                ContextCompat.startForegroundService(this, intent)
                // call startForeground just after startForegroundService.
                startForegroundAndCatch(createNetworkSyncNotification())
            }
        }
    }

    private val preBlocksDownloadListener = PreBlocksDownloadListener { peer ->
        log.info("onPreBlocksDownload using peer {}", peer)
        platformSyncService.preBlockDownload(peerGroup!!.preBlockDownloadFuture)
    }

    private fun loadStream(filename: String): InputStream? {
        return try {
            assets.open(filename)
        } catch (x: IOException) {
            log.warn("cannot load the bootstrap stream: {}", x.message)
            null
        }
    }

    private fun closeStream(mnlistinfoBootStrapStream: InputStream?) {
        if (mnlistinfoBootStrapStream != null) {
            try {
                mnlistinfoBootStrapStream.close()
            } catch (x: IOException) {
                //do nothing
            }
        }
    }

     //TODO: should we have a backup blockchain file?
    private val newBestBlockListener: NewBestBlockListener = NewBestBlockListener {
        currentBlock.value = it
    }

    @Throws(BlockStoreException::class)
    private fun verifyBlockStore(store: BlockStore?): Boolean {
        val watch = Stopwatch.createStarted()
        var cursor = store!!.chainHead
        for (i in 0 until 100) {
            cursor = cursor!!.getPrev(store)
            if (cursor == null || cursor.header == Constants.NETWORK_PARAMETERS.genesisBlock) {
                break
            }
        }
        log.info("verify blockstore: {}, {} loaded", watch, cursor?.let { store.chainHead.height - it.height })
        return true
    }

    private fun verifyBlockStore(
        store: BlockStore?,
        scheduledExecutorService: ScheduledExecutorService
    ): Boolean {
        return try {
            val future = scheduledExecutorService.schedule<Boolean>(
                { verifyBlockStore(store) },
                100,
                TimeUnit.MILLISECONDS
            )
            future[1, TimeUnit.SECONDS]
        } catch (e: Exception) {
            log.warn("verification of blockstore failed:", e)
            false
        }
    }

    // TODO: should we have a backup blockchain file?
    //    public static void copyFile(File source, File destination) throws IOException {
    //        try (FileChannel sourceChannel = new FileInputStream(source).getChannel();
    //             FileChannel destChannel = new FileOutputStream(destination).getChannel()) {
    //            sourceChannel.transferTo(0, sourceChannel.size(), destChannel);
    //        }
    //    }
    //
    //
    //    private void replaceBlockStore(BlockStore a, File aFile, BlockStore b, File bFile) throws BlockStoreException {
    //        try {
    //            a.close();
    //            b.close();
    //            copyFile(bFile, aFile);
    //        } catch (IOException e) {
    //            throw new RuntimeException(e);
    //        }
    //    }
    @Throws(BlockStoreException::class)
    private fun verifyBlockStores() {
        val scheduledExecutorService: ScheduledExecutorService = ScheduledThreadPoolExecutor(1)
        log.info("verifying backupBlockStore")
        //        boolean verifiedBackupBlockStore = false;
        var verifiedHeaderStore = false
        var verifiedBlockStore = false
        //        if (!(verifiedBackupBlockStore = verifyBlockStore(backupBlockStore, scheduledExecutorService))) {
//            log.info("backupBlockStore verification failed");
//        }
        log.info("verifying headerStore")
        if (!verifyBlockStore(headerStore, scheduledExecutorService).also {
                verifiedHeaderStore = it
            }) {
            log.info("headerStore verification failed")
        }
        log.info("verifying blockStore")
        if (!verifyBlockStore(blockStore, scheduledExecutorService).also {
                verifiedBlockStore = it
            }) {
            log.info("blockStore verification failed")
        }
        // TODO: should we have a backup blockchain file?
//        if (!verifiedBlockStore) {
//            if (verifiedBackupBlockStore &&
//                    !backupBlockStore.getChainHead().getHeader().getHash().equals(Constants.NETWORK_PARAMETERS.getGenesisBlock().getHash())) {
//                log.info("replacing blockStore with backup");
//                replaceBlockStore(blockStore, blockChainFile, backupBlockStore, backupBlockChainFile);
//                log.info("reloading blockStore");
//                blockStore = new SPVBlockStore(Constants.NETWORK_PARAMETERS, blockChainFile);
//                blockStore.getChainHead(); // detect corruptions as early as possible
//                log.info("reloading backup blockchain file");
//                backupBlockStore = new SPVBlockStore(Constants.NETWORK_PARAMETERS, blockChainFile);
//                backupBlockStore.getChainHead(); // detect corruptions as early as possible
//                verifyBlockStores();
//            } /*else if (verifiedHeaderStore) {
//                log.info("replacing blockStore with header");
//                replaceBlockStore(blockStore, blockChainFile, headerStore, headerChainFile);
//                log.info("reloading blockStore");
//                blockStore = new SPVBlockStore(Constants.NETWORK_PARAMETERS, blockChainFile);
//                blockStore.getChainHead(); // detect corruptions as early as possible
//                log.info("reloading header file");
//                headerStore = new SPVBlockStore(Constants.NETWORK_PARAMETERS, headerChainFile);
//                headerStore.getChainHead(); // detect corruptions as early as possible
//                verifyBlockStores();
//            } else*/ {
//                // get blocks from platform here...
//                throw new BlockStoreException("can't verify and recover");
//            }
//        }
        log.info("blockstore files verified: {}, {}", verifiedHeaderStore, verifiedBlockStore)
    }
}
