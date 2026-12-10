/*
 * Copyright 2026 Dash Core Group.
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

package de.schildbach.wallet.service.platform.sdk

import de.schildbach.wallet.service.DashjDiagnosticSyncState.Parity
import de.schildbach.wallet.service.deriveCurrentDashjDiagnosticVerdict
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import org.bitcoinj.core.Sha256Hash
import org.dashfoundation.dashsdk.wallet.SpvSubProgress
import org.dashfoundation.dashsdk.wallet.SpvSyncProgressData
import org.dashfoundation.dashsdk.wallet.SpvSyncState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Host-JVM tests for the Phase 5a L1 shadow-sync parity harness: the
 * flag/lifecycle decision table (inert-when-off, requires a bound wallet,
 * single-flight start, stop teardown), the pure SPV-progress mapping, and
 * the pure parity comparison + log-line semantics. No native calls; both
 * sides of the comparison are faked via [L1ShadowSource].
 */
class L1ShadowSyncServiceTest {

    private val walletIdHex = "cd".repeat(32)

    /** Unconfined so launched loops run to their first suspension synchronously. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val dataDir = Files.createTempDirectory("l1-shadow-test").toFile()

    @After
    fun tearDown() {
        scope.cancel()
        dataDir.deleteRecursively()
    }

    private class FakeSource(
        var boundWalletId: String? = null,
        var spvRunning: Boolean = false
    ) : L1ShadowSource {
        var boundCalls = 0
        var isRunningCalls = 0
        var startCalls = 0
        var stopCalls = 0
        var lastDataDir: String? = null
        var onStart: () -> Unit = {}
        /** Runs after [onStart] let the start through: a start parked inside the native `startSpv`. */
        var onStartSuspending: suspend () -> Unit = {}
        /** The DashPay bring-up: how long it takes, and how many times it ran. */
        var bringUpDelayMs: Long = 0L
        var bringUpCalls = 0
        var bringUpFinished = 0
        // Ordered bring-up contract: what was called, in what order.
        var subsystemsCalls = 0
        var lastSubsystemsWalletId: String? = null
        val callOrder = mutableListOf<String>()
        var onStartWalletSubsystems: suspend (String) -> String? = { null }
        var onClearRows: () -> Unit = {}
        var onProbe: suspend () -> Unit = {}

        var sdkConfirmed = 0L
        var sdkUnconfirmed = 0L
        var sdkTxs = 0
        var dashjBalances: Pair<Long, Long>? = 0L to 0L
        var dashjTxs: Int? = 0
        var dashjChainHead: Int? = null

        var sdkUtxos: List<L1Utxo> = emptyList()
        var dashjUtxos: List<L1Utxo>? = emptyList()
        var sdkUtxoFetches = 0
        var clearSpvStorageCalls = 0
        var clearL1RowsCalls = 0

        val progressFlow = MutableStateFlow(SpvSyncProgressData.EMPTY)
        val eventStrings = MutableSharedFlow<String>()

        fun interactions() = boundCalls + isRunningCalls + startCalls + stopCalls

        var onBoundWalletId: () -> Unit = {}

        override suspend fun boundWalletIdOrNull(): String? {
            boundCalls++
            onBoundWalletId()
            return boundWalletId
        }

        override suspend fun isSpvRunning(): Boolean {
            isRunningCalls++
            return spvRunning
        }

        override suspend fun startSpv(dataDir: String) {
            startCalls++
            lastDataDir = dataDir
            callOrder += "startSpv"
            onStart()
            onStartSuspending()
        }
        override suspend fun startWalletSubsystems(walletIdHex: String): String? {
            subsystemsCalls++
            bringUpCalls++
            lastSubsystemsWalletId = walletIdHex
            callOrder += "startWalletSubsystems"
            if (bringUpDelayMs > 0) kotlinx.coroutines.delay(bringUpDelayMs)
            bringUpFinished++
            return onStartWalletSubsystems(walletIdHex)
        }

        /** Suspending stop hook: a stop parked inside the native `stopSpv` (plan §37 / review 2026-09-23). */
        var onStop: suspend () -> Unit = {}

        override suspend fun stopSpv() {
            stopCalls++
            onStop()
        }

        override fun isSpvTeardownIncomplete(t: Throwable): Boolean = t is TeardownIncomplete

        /**
         * The SDK's model of a teardown that outlives `stopSpv`'s wait: while
         * [teardownStopsRemaining] is above zero each stop consumes one and
         * throws, and every start is refused until a stop has returned.
         */
        var teardownStopsRemaining = 0
        var teardownPending = false

        fun trackTeardown(stopsThatTimeOut: Int) {
            teardownStopsRemaining = stopsThatTimeOut
            onStop = {
                if (teardownStopsRemaining > 0) {
                    teardownStopsRemaining--
                    teardownPending = true
                    throw TeardownIncomplete("SPV teardown timed out; it is still tracked for a retry")
                }
                teardownPending = false
            }
            onStart = {
                if (teardownPending) throw TeardownIncomplete("SPV teardown is still running")
            }
        }

        override fun spvProgress(): Flow<SpvSyncProgressData> = progressFlow

        /** [FAIL_TAP] on [eventStrings] makes the tap's collect throw, as a broken feed would. */
        override fun walletEventStrings(): Flow<String> = eventStrings.map {
            check(it != FAIL_TAP) { "simulated wallet-event feed failure" }
            it
        }

        override suspend fun sdkBalanceDuffs(walletIdHex: String): Pair<Long, Long> {
            onProbe()
            return sdkConfirmed to sdkUnconfirmed
        }

        override suspend fun sdkTxCount(walletIdHex: String): Int = sdkTxs

        /** The SDK's durable `WalletEntity.syncedHeight`, and how often it was read. */
        @Volatile var durableHeight: Long? = null
        @Volatile var durableReads = 0
        var onDurableRead: () -> Unit = {}

        override suspend fun sdkWalletSyncedHeight(walletIdHex: String): Long? {
            durableReads++
            onDurableRead()
            return durableHeight
        }

        override suspend fun dashjBalanceDuffs(): Pair<Long, Long>? = dashjBalances

        override suspend fun dashjTxCount(): Int? = dashjTxs

        override suspend fun dashjChainHeadHeight(): Int? = dashjChainHead

        override suspend fun sdkUnspentUtxos(walletIdHex: String): List<L1Utxo> {
            sdkUtxoFetches++
            return sdkUtxos
        }

        override suspend fun dashjUnspentUtxos(): List<L1Utxo>? = dashjUtxos

        // The parity breakdown's two inputs; null = unavailable (the seam default).
        var sdkTxidHeights: Map<Sha256Hash, SdkTxFacts>? = null
        var dashjFacts: DashjBreakdownFacts? = null
        @Volatile
        var breakdownDashjCalls = 0

        /** Breakdown runs that read the SDK side; atomic for the concurrent-report test. */
        val sdkTxidCalls = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun sdkTxidHeights(walletIdHex: String): Map<Sha256Hash, SdkTxFacts>? {
            sdkTxidCalls.incrementAndGet()
            return sdkTxidHeights
        }

        /**
         * The durable committed wallet height the shadow seeds its cursor from; null = unknown.
         * The same value as [durableHeight], read through the one [sdkWalletSyncedHeight] override.
         */
        var walletSyncedHeight: Long?
            get() = durableHeight
            set(value) {
                durableHeight = value
            }

        /** Runs inside [dashjBreakdownFacts]: a gate to hold the run, or a throw. */
        var onDashjBreakdownFacts: suspend () -> Unit = {}

        override suspend fun dashjBreakdownFacts(sdkTxids: Set<Sha256Hash>): DashjBreakdownFacts? {
            breakdownDashjCalls++
            onDashjBreakdownFacts()
            return dashjFacts
        }

        override suspend fun clearSpvStorage() {
            clearSpvStorageCalls++
        }

        override suspend fun clearSdkL1Rows(walletIdHex: String) {
            clearL1RowsCalls++
            onClearRows()
        }
    }

    /**
     * DashPayConfig fake: the flag plus a persisted reset marker whose
     * reads see the writes ([markerWrites] doubles as the assertion
     * surface and the simulated DataStore).
     */
    private fun config(
        flag: Boolean?,
        lastResetMs: Long? = null,
        markerWrites: MutableList<Long> = mutableListOf(),
        cutoverState: String? = null,
        dashjDiagnostic: Boolean = false,
        flagGate: () -> CompletableDeferred<Unit>? = { null }
    ): DashPayConfig = mockk<DashPayConfig>().also {
        // The enablement read is a DataStore read in production — a real
        // suspension point before startIfEnabled takes its mutex. A test that
        // needs to land something in that gap parks the read on a gate.
        coEvery { it.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) } coAnswers { flagGate()?.await(); flag }
        // The parity POLICY inputs (see parityProbePolicy): a null stored
        // state is DUAL_RUNNING, i.e. the pre-cutover default every existing
        // test expects.
        coEvery { it.get(DashPayConfig.CUTOVER_STATE) } returns cutoverState
        coEvery { it.getDashjSyncDiagnostic() } returns dashjDiagnostic
        coEvery { it.get(DashPayConfig.L1_SHADOW_LAST_RESET) } answers {
            markerWrites.lastOrNull() ?: lastResetMs
        }
        coEvery { it.set(DashPayConfig.L1_SHADOW_LAST_RESET, any()) } answers {
            markerWrites.add(secondArg())
            Unit
        }
        coEvery { it.get(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET) } coAnswers {
            firstSyncReadStarted.complete(Unit)
            firstSyncReadGate?.await()
            firstSyncRecord
        }
        coEvery { it.set(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET, any()) } answers {
            firstSyncRecord = secondArg()
            Unit
        }
        coEvery { it.remove(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET) } answers {
            if (firstSyncRemoveFails) throw java.io.IOException("datastore")
            firstSyncRecord = null
            mockk(relaxed = true)
        }
        coEvery { it.getPreservingErrors(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) } answers {
            if (recoveryRescanOwedReadFails) throw java.io.IOException("datastore")
            recoveryRescanOwed
        }
    }

    /** [DashPayConfig.SDK_RECOVERY_RESCAN_OWED] of [config]: a rescan to birth is owed. */
    @Volatile private var recoveryRescanOwed: Boolean? = null

    @Volatile private var recoveryRescanOwedReadFails = false

    @Volatile private var firstSyncRemoveFails = false

    /** The saved first-sync record ([DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET]) of [config]. */
    @Volatile private var firstSyncRecord: String? = null

    /** Completed when the record is first read; a read waits on [firstSyncReadGate] when it is set. */
    private val firstSyncReadStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

    @Volatile private var firstSyncReadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /**
     * [ShadowWalletRecreator] fake: records the recovery orchestration
     * as an ordered event log (the sequencing assertion surface) and
     * exposes a controllable bind [Job] so tests can verify the shadow
     * restart WAITS for the rebind pass.
     */
    /**
     * Parks the scheduled start retry in its enablement read (the first thing
     * `startIfEnabled` does) until [gate] completes, so a test decides when
     * the retry runs instead of racing its delay. Armed from the next
     * `startSpv`, which the start under test reaches after its own read.
     */
    private class ParkedRetry {
        val gate = CompletableDeferred<Unit>()
        val parked = java.util.concurrent.atomic.AtomicInteger()
        private val armed = java.util.concurrent.atomic.AtomicBoolean()
        val flagGate: () -> CompletableDeferred<Unit>? = {
            if (armed.get()) gate.also { parked.incrementAndGet() } else null
        }

        fun armOnTheNextStart(source: FakeSource) {
            val onStart = source.onStart
            source.onStart = {
                armed.set(true)
                onStart()
            }
        }
    }

    private class FakeRecreator : ShadowWalletRecreator {
        val events = mutableListOf<String>()
        val removedWalletIds = mutableListOf<String>()

        /** The job [rebindInBackground] returns; completed by default. */
        var bindJob: kotlinx.coroutines.CompletableJob =
            kotlinx.coroutines.Job().apply { complete() }
        var onRemove: () -> Unit = {}
        var onBinderReset: () -> Unit = {}

        override suspend fun stopShieldedSync() {
            events += "stopShielded"
        }

        override suspend fun removeSdkWallet(walletIdHex: String) {
            events += "removeWallet"
            removedWalletIds += walletIdHex
            onRemove()
        }

        override suspend fun resetBinderLatch() {
            events += "resetBinderLatch"
            onBinderReset()
        }

        override fun rebindInBackground(): kotlinx.coroutines.Job {
            events += "rebind"
            return bindJob
        }
    }

    private class TeardownIncomplete(message: String) : RuntimeException(message)

    private fun service(
        source: FakeSource,
        flag: Boolean? = true,
        nowMs: () -> Long = { 1_000_000L },
        lastResetMs: Long? = null,
        markerWrites: MutableList<Long> = mutableListOf(),
        parityIntervalMs: Long = L1ShadowSyncService.PARITY_INTERVAL_MS,
        watchdogIntervalMs: Long = L1ShadowSyncService.WATCHDOG_INTERVAL_MS,
        probeStallThresholdMs: Long = L1ShadowSyncService.PROBE_STALL_THRESHOLD_MS,
        recreator: ShadowWalletRecreator? = null,
        cutoverState: String? = null,
        dashjDiagnostic: Boolean = false,
        bringUpBudgetMs: Long = L1ShadowSyncService.BRING_UP_BUDGET_MS,
        bringUpStopJoinMs: Long = L1ShadowSyncService.BRING_UP_STOP_JOIN_MS,
        destructiveBringUpJoinMs: Long = L1ShadowSyncService.DESTRUCTIVE_BRING_UP_JOIN_MS,
        flagGate: () -> CompletableDeferred<Unit>? = { null },
        scanMayAdvance: suspend (String) -> Boolean = { true },
        scanGateRetryInitialMs: Long = L1ShadowSyncService.SCAN_GATE_RETRY_INITIAL_MS,
        spvTeardownRetryRounds: Int = L1ShadowSyncService.SPV_TEARDOWN_RETRY_ROUNDS,
        spvTeardownRetryDelayMs: Long = 1L,
        spvTeardownWipeRetryRounds: Int = L1ShadowSyncService.SPV_TEARDOWN_WIPE_RETRY_ROUNDS,
        durableHeightRefreshMs: Long = L1ShadowSyncService.DURABLE_HEIGHT_REFRESH_MS,
        breakdownStore: ParityBreakdownStore? = null,
        contactPaidHistory: ContactPaidHistoryInvalidation = ContactPaidHistoryInvalidation.NONE
    ) = L1ShadowSyncService(
        source = source,
        dashPayConfig = config(flag, lastResetMs, markerWrites, cutoverState, dashjDiagnostic, flagGate),
        scope = scope,
        spvDataDirPath = { dataDir.resolve("spv").absolutePath },
        nowMs = nowMs,
        parityIntervalMs = parityIntervalMs,
        watchdogIntervalMs = watchdogIntervalMs,
        probeStallThresholdMs = probeStallThresholdMs,
        recreator = recreator,
        bringUpBudgetMs = bringUpBudgetMs,
        bringUpStopJoinMs = bringUpStopJoinMs,
        destructiveBringUpJoinMs = destructiveBringUpJoinMs,
        scanMayAdvance = scanMayAdvance,
        scanGateRetryInitialMs = scanGateRetryInitialMs,
        spvTeardownRetryRounds = spvTeardownRetryRounds,
        spvTeardownRetryDelayMs = spvTeardownRetryDelayMs,
        spvTeardownWipeRetryRounds = spvTeardownWipeRetryRounds,
        durableHeightRefreshMs = durableHeightRefreshMs,
        breakdownStore = breakdownStore,
        contactPaidHistory = contactPaidHistory
    )

    /**
     * A bring-up parked inside its native call: cancellation is observed only
     * once [nativeReturn] completes, exactly as a Rust call that ignores the
     * Kotlin cancel behaves. [live] counts bring-ups currently inside it.
     */
    private class ParkedBringUp {
        val nativeReturn = CompletableDeferred<Unit>()
        var live = 0
        val body: suspend (String) -> String? = {
            live++
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { nativeReturn.await() }
                throw e
            } finally {
                live--
            }
        }
    }

    /** Starts the service, cancels the start mid-bring-up and leaves the native call parked. */
    private suspend fun parkACancelledBringUp(service: L1ShadowSyncService, source: FakeSource, parked: ParkedBringUp) {
        source.onStartWalletSubsystems = parked.body
        val first = scope.launch { service.startIfEnabled() }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        first.cancel()
        withTimeout(5_000) { first.join() }
        assertEquals("cancelled, but the native call has not returned", 1, parked.live)
    }

    // ── Phase 1b item 10: SPV waits for the DashPay bring-up, but not forever ──

    @Test
    fun start_runsTheBringUpBeforeSpv_whenItFinishesInsideTheBudget() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(listOf("startWalletSubsystems", "startSpv"), source.callOrder)
        assertEquals(1, source.bringUpFinished)
    }

    @Test
    fun start_startsSpvAfterTheBudget_andLetsTheBringUpFinishInTheBackground() = runBlocking {
        // The reference install's locked overnight starts: the bring-up needs
        // the seed, the seed needs the unlocked keystore, and the filter
        // position sat frozen for 12 minutes to 2.8 hours before SPV began.
        val source = FakeSource(boundWalletId = walletIdHex).apply { bringUpDelayMs = 400L }
        val service = service(source, bringUpBudgetMs = 50L)

        val startedAt = System.currentTimeMillis()
        assertTrue(service.startIfEnabled())
        val elapsed = System.currentTimeMillis() - startedAt

        assertEquals("SPV must start once the budget is spent", 1, source.startCalls)
        assertTrue("the start must not wait out the whole bring-up (took ${elapsed}ms)", elapsed < 350)
        assertEquals(1, source.bringUpCalls)
        assertEquals("the bring-up was started, not finished, when SPV began", 0, source.bringUpFinished)

        // Poll to a generous ceiling rather than sleeping 600 ms against a
        // 400 ms fake: the margin was 200 ms of scheduler luck, and this test
        // asserts only THAT the detached bring-up completes, never how fast.
        withTimeout(5_000) { while (source.bringUpFinished == 0) delay(5) }
        assertEquals("…and it completes on its own afterwards", 1, source.bringUpFinished)
    }

    // ── MO-1022: the filter-stall watchdog ────────────────────────────

    private fun stallDecider() = FilterStallWatchdogDecider(
        stallThresholdMs = 10 * 60_000L,
        maxRestarts = 3
    )

    @Test
    fun filterStall_doesNotArmWhileTheCursorIsAdvancing() {
        val d = stallDecider()
        var now = 0L
        var height = 2_400_000L
        repeat(20) {
            now += 60_000L
            height += 5_000L
            assertEquals(
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, height, 2_540_971L, lastWalletEventMs = 0L)
            )
        }
    }

    @Test
    fun filterStall_reportsTheSdkFinalBatchInsteadOfRestarting() {
        // Plan section 34. The real Samsung numbers: parked at 1,552,170 of
        // 1,556,922 — 4,752 blocks short, inside one 5,000-block dash_spv
        // commit batch. A restart recreates the same batch and stalls
        // identically, and it resumes from the durable watermark, so it pays a
        // re-walk for nothing. The watchdog must NOT spend a restart here.
        val d = stallDecider()
        val stuck = 1_552_170L
        val target = 1_556_922L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        // Past the 10-minute threshold with the cursor still and the event
        // stream quiet, the decision is the REPORT, never a restart.
        assertEquals(
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
        // Once per PARK, then silence for the restart hold — it is a diagnosis,
        // not an alarm. (29 minutes: the 30th minute is where the hold ends and
        // the stall falls through to a restart — pinned separately below.)
        var now = 11 * 60_000L
        repeat(29) {
            now += 60_000L
            assertEquals(
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, stuck, target, lastWalletEventMs = 0L)
            )
        }
    }

    @Test
    fun filterStall_finalBatchReportIsPerPark_notPerProcess() {
        // CodeRabbit on #1568: as a process-lifetime latch, one report silenced
        // every later restart in the process — including for a different,
        // recoverable wedge in the same range. The cursor MOVING ends a park;
        // the next park earns its own report.
        val d = stallDecider()
        val target = 1_558_166L
        d.onCheck(0L, 1_555_999L, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH,
            d.onCheck(11 * 60_000L, 1_555_999L, target, lastWalletEventMs = 0L)
        )
        // The chain re-cuts the boundary and the cursor advances: park over.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(12 * 60_000L, 1_558_166L, target, lastWalletEventMs = 0L)
        )
        // A NEW park at the next boundary, against a moved target, gets a NEW
        // report rather than the silence the old latch imposed.
        val target2 = 1_563_166L
        d.onCheck(13 * 60_000L, 1_560_999L, target2, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH,
            d.onCheck(24 * 60_000L, 1_560_999L, target2, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun filterStall_aParkOutlastingTheHoldFallsThroughToARestart() {
        // The signature is a distance heuristic, so its suppression is bounded.
        // The longest genuine final-batch park measured is 10 m 40 s; a stall
        // that is still there after the 30-minute hold is not well explained
        // by that defect, and the watchdog resumes doing its job — ladder and
        // backoff intact.
        val d = stallDecider()
        val stuck = 1_555_999L
        val target = 1_558_166L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        val reportedAt = 11 * 60_000L
        assertEquals(
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH,
            d.onCheck(reportedAt, stuck, target, lastWalletEventMs = 0L)
        )
        // Inside the hold: withheld.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(reportedAt + L1ShadowSyncService.FINAL_BATCH_RESTART_HOLD_MS - 1, stuck, target, lastWalletEventMs = 0L)
        )
        // At the hold: the first restart of the ordinary ladder.
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(reportedAt + L1ShadowSyncService.FINAL_BATCH_RESTART_HOLD_MS, stuck, target, lastWalletEventMs = 0L)
        )
        // …and the ladder's backoff governs from there: the second rung is 20
        // minutes, so 19 minutes on is still NONE and 20 is the next restart.
        val afterFirst = reportedAt + L1ShadowSyncService.FINAL_BATCH_RESTART_HOLD_MS
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(afterFirst + 19 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(afterFirst + 20 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun filterStall_stillRestartsWhenTheStallIsWiderThanOneBatch() {
        // The discriminator has to cut both ways: a mid-replay wedge more than
        // one commit batch from the target is NOT the section 34 shape, and
        // still earns the restart the watchdog exists to issue.
        val d = stallDecider()
        val stuck = 1_400_000L // 156,922 short — many batches behind
        val target = 1_556_922L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun filterStall_theRecordedMo1022CursorIsItselfTheFinalBatchShape() {
        // Pinning a consequence that deserves to be visible rather than
        // buried in a fixture change.
        //
        // MO-1022's recorded observation — the stall this watchdog was built
        // for — is filters 2,538,000 of 2,540,971: only 2,971 blocks short,
        // i.e. INSIDE one 5,000-block commit batch. So MO-1022 and plan
        // section 34 are the same shape, and after this change MO-1022's own
        // case no longer earns a restart.
        //
        // That is deliberate, and it rests on reading the
        // "restart demonstrably clears the wall (45,000 blocks in 90 s)" note
        // on FILTER_STALL_MAX_RESTARTS as a RE-WALK rather than a cure: a
        // cursor 2,971 short cannot advance 45,000 blocks, so that figure must
        // describe the engine resuming from the durable watermark well below
        // the cursor and climbing back — exactly the cost section 34.2 says a
        // restart pays for nothing. If that reading is ever disproved, this
        // test is where to start.
        val d = stallDecider()
        val stuck = 2_538_000L
        val target = 2_540_971L
        assertTrue(d.isFinalBatchSignature(stuck, target))
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun finalBatchSignature_boundsAreExactlyOneCommitBatch() {
        val d = stallDecider()
        val target = 1_556_922L
        // 4,999 short — inside the batch.
        assertTrue(d.isFinalBatchSignature(target - 4_999L, target))
        // Exactly 5,000 short — a WHOLE batch behind, so a boundary the
        // engine should have committed. Not the signature.
        assertFalse(d.isFinalBatchSignature(target - 5_000L, target))
        // Three blocks short: the mainnet report that sat 49 minutes.
        assertTrue(d.isFinalBatchSignature(target - 3L, target))
        // Degenerate inputs must never be read as the signature: an unknown
        // target, an unknown cursor, or a cursor at/past the target.
        assertFalse(d.isFinalBatchSignature(target - 3L, 0L))
        assertFalse(d.isFinalBatchSignature(0L, target))
        assertFalse(d.isFinalBatchSignature(target, target))
        assertFalse(d.isFinalBatchSignature(target + 10L, target))
    }

    @Test
    fun filterStall_doesNotArmWhenTheFiltersAreAtTarget() {
        // Nothing to stall on: a frozen cursor AT the target is a finished scan.
        val d = stallDecider()
        var now = 0L
        repeat(60) {
            now += 60_000L
            assertEquals(
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, 2_540_971L, 2_540_971L, lastWalletEventMs = 0L)
            )
        }
    }

    @Test
    fun filterStall_doesNotArmBeforeTheTargetIsKnown() {
        val d = stallDecider()
        var now = 0L
        repeat(60) {
            now += 60_000L
            assertEquals(
                "a zero target means the engine has not said what it is scanning toward",
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, 0L, 0L, lastWalletEventMs = 0L)
            )
        }
    }

    @Test
    fun filterStall_restartsOnceTheCursorHasBeenFrozenPastTheThreshold() {
        // A WIDE stall: filters 2490000 of 2540971 — 50,971 blocks short, ten
        // commit batches behind, so it is not the section 34 final-partial-batch
        // shape and a restart is still the intended action. (MO-1022's own
        // recorded cursor, 2538000 of 2540971, is only 2,971 short and now takes
        // the SDK_FINAL_BATCH path -- see
        // filterStall_theRecordedMo1022CursorIsItselfTheFinalBatchShape.)
        val d = stallDecider()
        val stuck = 2_490_000L
        val target = 2_540_971L
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, d.onCheck(0L, stuck, target, lastWalletEventMs = 0L))
        // Nine minutes in: still inside the window.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(9 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
        // Past ten: wedged.
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
    }

    // ── Two-tier threshold: how long to wait is decided by what a restart costs ──


    @Test
    fun filterStall_midReplay_stillWaitsTheFullTenMinutes() {
        // The other end: stop()'s watermark diagnostic recorded the durable
        // value trailing the committed cursor by up to 155,000 blocks at
        // teardown. A restart there re-walks all of it, so the short tier
        // must not apply.
        val d = stallDecider()
        val stuck = 2_300_000L
        val target = 2_540_971L
        val durable = 2_385_971L // 155,000 short of the target
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = durable)
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(3 * 60_000L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = durable)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = durable)
        )
    }


    @Test
    fun filterStall_backsOffSoTheBudgetOutlivesOneNormalPause() {
        // THE 90-SECOND RUN, 2026-09-19: with a flat threshold the spacing
        // between restarts IS the threshold, so all three landed at 18:21,
        // 18:24 and 18:26 and the watchdog stood down for the process by
        // 18:28 — inside a spell shorter than the 6 min 32 s benign pause
        // measured on the same device that morning. Backing off is what stops
        // one bad spell costing the whole session's mitigation.
        val d = stallDecider()
        // Widened past one commit batch on purpose: the rungs under test are a
        // TIMING property, and a gap inside one batch now takes the
        // SDK_FINAL_BATCH path instead of restarting at all.
        val stuck = 1_500_000L
        val target = 1_556_896L
        fun check(atMs: Long) =
            d.onCheck(atMs, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = stuck)

        check(0L)
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(10 * 60_000L + 1))
        // Second attempt waits 20 min, not another 10.
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(25 * 60_000L))
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(30 * 60_000L + 2))
        // Third waits 30 more.
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(50 * 60_000L))
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(60 * 60_000L + 3))
        assertEquals(FilterStallWatchdogDecider.Decision.EXHAUSTED, check(120 * 60_000L))
    }

    @Test
    fun filterStall_standsDownOnExhaustion_untilTheCursorMoves() {
        // The replay wake lock reads this: a wedge every restart failed to cure
        // must not keep the CPU awake, and the first sign of life must give the
        // lock back to the replay.
        val d = stallDecider()
        val stuck = 1_500_000L // more than one commit batch behind
        val target = 1_556_896L
        fun check(atMs: Long, height: Long = stuck, lastEventMs: Long = 0L) =
            d.onCheck(atMs, height, target, lastWalletEventMs = lastEventMs, walletSyncedHeight = stuck)

        check(0L)
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(10 * 60_000L + 1))
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(30 * 60_000L + 2))
        assertEquals(FilterStallWatchdogDecider.Decision.RESTART, check(60 * 60_000L + 3))
        assertFalse("restarts still in hand: not standing down", d.standingDown)
        assertEquals(FilterStallWatchdogDecider.Decision.EXHAUSTED, check(120 * 60_000L))
        assertTrue(d.standingDown)

        // Wallet events arriving again: the engine is alive.
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(121 * 60_000L, lastEventMs = 121 * 60_000L))
        assertFalse(d.standingDown)

        // A later wedge with the budget spent: no restart, no second report,
        // but standing down again.
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(200 * 60_000L))
        assertTrue(d.standingDown)

        // The cursor moves: cleared.
        check(201 * 60_000L, height = stuck + 1)
        assertFalse(d.standingDown)

        // Not behind any more: cleared too.
        check(300 * 60_000L, height = stuck + 1)
        assertTrue(d.standingDown)
        d.onCheck(301 * 60_000L, target, target, lastWalletEventMs = 0L)
        assertFalse(d.standingDown)

        // An engine stop clears it: the next run's replay must not inherit it.
        check(400 * 60_000L)
        check(500 * 60_000L)
        assertTrue(d.standingDown)
        d.onEngineStopped()
        assertFalse(d.standingDown)
    }

    @Test
    fun filterStall_theEventDrivenClears_waitForAStallDecisionInProgress() {
        // PastaClaw on #1632: the progress and wallet-event callbacks read the
        // stand-down and cleared it outside onCheck's monitor. A callback that
        // read an old stand-down, then cleared after a check stood down again
        // for a newer wedge, ended that one, and the clear re-took the replay
        // wake lock on a wedged engine. Holding the decider's monitor here
        // stands in for an onCheck in progress: the callbacks must wait for it,
        // and then judge the state it left.
        val d = stallDecider()
        val stuck = 1_500_000L // more than one commit batch behind
        val target = 1_556_896L
        fun check(atMs: Long, height: Long) =
            d.onCheck(atMs, height, target, lastWalletEventMs = 0L, walletSyncedHeight = stuck)

        check(0L, stuck)
        check(10 * 60_000L + 1, stuck)
        check(30 * 60_000L + 2, stuck)
        check(60 * 60_000L + 3, stuck)
        check(120 * 60_000L, stuck)
        assertTrue(d.standingDown)

        val progressDone = CountDownLatch(1)
        synchronized(d) {
            thread { d.onFilterProgress(stuck + 1); progressDone.countDown() }
            assertFalse(
                "the clear waits for the decision in progress",
                progressDone.await(200, TimeUnit.MILLISECONDS)
            )
            // That decision: the cursor moved one block, then wedged there.
            check(200 * 60_000L, stuck + 1)
            check(300 * 60_000L, stuck + 1)
            assertTrue(d.standingDown)
        }
        assertTrue(progressDone.await(5, TimeUnit.SECONDS))
        assertTrue("the stand-down at the new height stands", d.standingDown)

        // The wallet-event clear is serialized the same way.
        val eventDone = CountDownLatch(1)
        synchronized(d) {
            thread { d.onWalletEvent(); eventDone.countDown() }
            assertFalse(eventDone.await(200, TimeUnit.MILLISECONDS))
        }
        assertTrue(eventDone.await(5, TimeUnit.SECONDS))
        assertFalse("a wallet event after the decision still clears it", d.standingDown)
    }

    @Test
    fun filterStall_aRunRestartedAtTheStoodDownHeight_getsAFullStallWindow() {
        // PastaClaw on #1632: the stop cleared the flag but kept the old run's
        // timing, so a new run resuming at the same height was judged "still
        // since long ago" on its first check and stood down at once — the
        // replay losing its wake lock about a minute into the restart.
        val d = stallDecider()
        val stuck = 1_500_000L // more than one commit batch behind
        val target = 1_556_896L
        fun check(atMs: Long) =
            d.onCheck(atMs, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = stuck)

        check(0L)
        check(10 * 60_000L + 1)
        check(30 * 60_000L + 2)
        check(60 * 60_000L + 3)
        assertEquals(FilterStallWatchdogDecider.Decision.EXHAUSTED, check(120 * 60_000L))
        assertTrue(d.standingDown)

        // Stopped, down for hours, restarted with the durable watermark at the
        // same height.
        d.onEngineStopped()
        val restartedAt = 600 * 60_000L

        // The new run's first check, and every check inside the stall window
        // (30 min: the budget is spent, so the last rung's wait applies).
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(restartedAt + 60_000L))
        assertFalse("the new run starts its own stall window", d.standingDown)
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(restartedAt + 30 * 60_000L))
        assertFalse(d.standingDown)

        // Still at the same height past the window: a real wedge of this run.
        // No restart (the budget is per process), but standing down again.
        assertEquals(FilterStallWatchdogDecider.Decision.NONE, check(restartedAt + 31 * 60_000L + 1))
        assertTrue(d.standingDown)
    }


    @Test
    fun filterStall_anUnknownWatermarkIsTreatedAsFarFromTheTip() {
        // 0 means "not reported". Assuming the cheap tier on no evidence
        // would shorten the wait for a wallet that may be mid-replay.
        val d = stallDecider()
        val stuck = 1_500_000L // more than one commit batch behind
        val target = 1_556_891L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(3 * 60_000L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = 0L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L, walletSyncedHeight = 0L)
        )
    }

    @Test
    fun filterStall_doesNotRestartWhileTheEngineIsStillDeliveringEvents() {
        // THE SAMSUNG CASE (SM-S901U, 2026-09-19, §34). The cursor sat at
        // 1,555,999 of 1,556,844 for 6 min 32 s and then recovered UNAIDED,
        // persisting three heights in 130 ms and going SYNCED.
        //
        // An earlier version of this comment said the SDK logged
        // `wallet-event batch: folded=N` throughout with only the watermark
        // write blocked behind a contended dash-sdk.db connection. That was a
        // misreading: the event stream had stopped too and the database is
        // idle during a stall (§34.3/§34.4). The rule this test pins is still
        // right — a still cursor is not a stopped engine, so events arriving
        // veto a restart — but it is a conservative guard, not what explains
        // the Samsung stall.
        val d = stallDecider()
        // Widened past one commit batch: the real Samsung gap, 845 blocks, is
        // now the SDK_FINAL_BATCH shape, and this test is named for the
        // LIVENESS gate.
        val stuck = 1_500_000L
        val target = 1_556_844L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        // Twenty minutes of a frozen cursor — but events keep arriving.
        var now = 60_000L
        while (now <= 20 * 60_000L) {
            assertEquals(
                "events still arriving means the engine is alive, whatever the cursor says",
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, stuck, target, lastWalletEventMs = now - 1_000L)
            )
            now += 60_000L
        }
    }

    @Test
    fun filterStall_restartsWhenTheCursorAndTheEventStreamHaveBOTHGoneQuiet() {
        // The real wedge: nothing moving on either signal.
        val d = stallDecider()
        val stuck = 2_490_000L
        val target = 2_540_971L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(9 * 60_000L, stuck, target, lastWalletEventMs = 60_000L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 60_000L)
        )
    }

    @Test
    fun filterStall_eventsGoingQuietAfterAFrozenCursorStillRestarts() {
        // Events kept the watchdog quiet, then the engine died too. The
        // liveness signal must not latch the watchdog off forever. Gap widened
        // past one commit batch so the RESTART path is what is under test.
        val d = stallDecider()
        val stuck = 1_500_000L
        val target = 1_556_844L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(15 * 60_000L, stuck, target, lastWalletEventMs = 15 * 60_000L - 1_000L)
        )
        // Last event at 15 min; by 26 min both signals are past the window.
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(26 * 60_000L, stuck, target, lastWalletEventMs = 15 * 60_000L)
        )
    }

    @Test
    fun filterStall_givesTheRestartAFullWindowBeforeJudgingItAgain() {
        val d = stallDecider()
        val stuck = 2_490_000L
        val target = 2_540_971L
        d.onCheck(0L, stuck, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
        // One minute after the restart the cursor has not moved yet — that is
        // expected, not a second stall.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(12 * 60_000L, stuck, target, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun filterStall_progressAfterARestartRearmsTheFullWindow() {
        val d = stallDecider()
        val target = 2_540_971L
        d.onCheck(0L, 2_490_000L, target, lastWalletEventMs = 0L)
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(11 * 60_000L, 2_490_000L, target, lastWalletEventMs = 0L)
        )
        // The restart worked and the cursor moved.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(12 * 60_000L, 2_500_000L, target, lastWalletEventMs = 0L)
        )
        // It then wedges again at the new height. A fresh window is required,
        // not the leftover of the previous one — and it is the SECOND rung of
        // the backoff (20 min), because a restart has already been spent.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(25 * 60_000L, 2_500_000L, target, lastWalletEventMs = 0L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(33 * 60_000L, 2_500_000L, target, lastWalletEventMs = 0L)
        )
    }

    @Test
    fun filterStall_standsDownAfterTheRestartBudgetAndSaysSoExactlyOnce() {
        val d = stallDecider()
        val stuck = 2_490_000L
        val target = 2_540_971L
        var now = 0L
        d.onCheck(now, stuck, target, lastWalletEventMs = 0L)
        // The rungs widen: 10 min (far from the tip), then 20, then 30.
        listOf(11L, 21L, 31L).forEachIndexed { attempt, minutes ->
            now += minutes * 60_000L
            assertEquals(
                "restart $attempt must be spent",
                FilterStallWatchdogDecider.Decision.RESTART,
                d.onCheck(now, stuck, target, lastWalletEventMs = 0L)
            )
        }
        now += 31 * 60_000L
        assertEquals(
            "the budget is spent — say so",
            FilterStallWatchdogDecider.Decision.EXHAUSTED,
            d.onCheck(now, stuck, target, lastWalletEventMs = 0L)
        )
        repeat(5) {
            now += 31 * 60_000L
            assertEquals(
                "…and never again",
                FilterStallWatchdogDecider.Decision.NONE,
                d.onCheck(now, stuck, target, lastWalletEventMs = 0L)
            )
        }
    }

    @Test
    fun filterStall_catchingUpClearsTheTimerSoALaterLagStartsFresh() {
        val d = stallDecider()
        val target = 2_540_971L
        d.onCheck(0L, 2_490_000L, target, lastWalletEventMs = 0L)
        // Caught up — the pending stall must be forgotten, not merely paused.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(5 * 60_000L, target, target, lastWalletEventMs = 0L)
        )
        // Target moves on and the cursor lags again; the old nine minutes
        // must not count toward the new window. The new target is more than
        // one commit batch ahead so this still exercises the RESTART path
        // rather than the SDK_FINAL_BATCH report.
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(6 * 60_000L, target, 2_555_000L, lastWalletEventMs = 0L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.NONE,
            d.onCheck(14 * 60_000L, target, 2_555_000L, lastWalletEventMs = 0L)
        )
        assertEquals(
            FilterStallWatchdogDecider.Decision.RESTART,
            d.onCheck(17 * 60_000L, target, 2_555_000L, lastWalletEventMs = 0L)
        )
    }

    // ── Ordered DashPay bring-up before SPV ───────────────────────────
    //
    // The restore fix is an ORDER, not a feature: contact receival/external
    // accounts must register BEFORE the first filter set is built, or the
    // scan runs past their funding heights unwatched. These pin the contract
    // the production start path promises — awaited before SPV, once per
    // process, skipped when SPV already runs, and never able to hold SPV
    // back when it fails (Core sync is the wallet's primary function).

    @Test
    fun startIfEnabled_awaitsDashPayBringUpBeforeSpv() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.onStartWalletSubsystems = { "status=READY drained=2" }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(listOf("startWalletSubsystems", "startSpv"), source.callOrder)
        assertEquals(walletIdHex, source.lastSubsystemsWalletId)
        assertEquals(1, source.startCalls)
    }

    @Test
    fun startIfEnabled_bringUpFailureDoesNotHoldBackSpv() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.onStartWalletSubsystems = { throw IllegalStateException("platform unreachable") }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.subsystemsCalls)
        assertEquals(1, source.startCalls)
        assertEquals(listOf("startWalletSubsystems", "startSpv"), source.callOrder)
    }

    @Test
    fun startIfEnabled_bringUpRunsOncePerProcess() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.subsystemsCalls)
        assertEquals(1, source.startCalls)
    }

    @Test
    fun startIfEnabled_spvWaitsForASuspendedBringUp() = runBlocking {
        // An instantly-returning fake cannot tell "awaited" from "launched and
        // forgotten". Block the bring-up on a barrier: SPV must not start
        // while it is held, and must start once it is released.
        val source = FakeSource(boundWalletId = walletIdHex)
        val gate = CompletableDeferred<Unit>()
        source.onStartWalletSubsystems = { gate.await(); "status=READY drained=1" }
        val service = service(source)
        val result = CompletableDeferred<Boolean>()
        val job = scope.launch { result.complete(service.startIfEnabled()) }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        delay(50)
        assertEquals(0, source.startCalls)
        assertFalse(result.isCompleted)
        gate.complete(Unit)
        assertTrue(withTimeout(5_000) { result.await() })
        assertEquals(1, source.startCalls)
        assertEquals(listOf("startWalletSubsystems", "startSpv"), source.callOrder)
        job.join()
    }

    @Test
    fun startIfEnabled_cancelledDuringBringUp_propagatesAndNeverStartsSpv() = runBlocking {
        // Cancellation must propagate out of startIfEnabled (never be
        // swallowed into a `false`), SPV must not start, and nothing may be
        // latched — the next start attempt runs the bring-up again.
        val source = FakeSource(boundWalletId = walletIdHex)
        var bringUpCancellations = 0
        source.onStartWalletSubsystems = {
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                bringUpCancellations++
                throw e
            }
        }
        val service = service(source)
        var completedNormally = false
        val job = scope.launch {
            service.startIfEnabled()
            completedNormally = true
        }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
        assertFalse(completedNormally)
        assertEquals(0, source.startCalls)
        // Review 2026-09-23: the bring-up the cancelled caller created must
        // have TERMINATED, not merely been abandoned on the service scope.
        assertEquals("the first bring-up was cancelled with its caller", 1, bringUpCancellations)

        source.onStartWalletSubsystems = { "status=READY" }
        assertTrue(service.startIfEnabled())
        assertEquals(2, source.subsystemsCalls)
        assertEquals(1, source.startCalls)
    }

    /**
     * Review, 2026-09-23: the bring-up is service-owned from the moment it
     * exists. After a caller is cancelled mid-wait, nothing may be left live:
     * a stop() finds no straggler, and the next start runs exactly one fresh
     * bring-up — never a second one alongside the first. (A stop() cannot
     * pre-empt a start that holds the mutex; the ownership matters for the
     * caller-cancellation path, which is what this pins.)
     */
    @Test
    fun cancelledCaller_leavesNoLiveBringUp_forStopOrTheNextStart() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var live = 0
        var maxLive = 0
        var cancellations = 0
        source.onStartWalletSubsystems = {
            live++; maxLive = maxOf(maxLive, live)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancellations++
                throw e
            } finally {
                live--
            }
        }
        val service = service(source)
        val job = scope.launch { service.startIfEnabled() }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertEquals("the caller's bring-up ended with the caller", 1, cancellations)
        assertEquals(0, live)

        service.stop() // nothing running, nothing dangling — a no-op
        assertEquals(0, source.stopCalls)

        source.onStartWalletSubsystems = { live++; maxLive = maxOf(maxLive, live); try { "status=READY" } finally { live-- } }
        assertTrue(service.startIfEnabled())
        assertEquals(2, source.subsystemsCalls)
        assertEquals("never two bring-ups alive at once", 1, maxLive)
        assertEquals(1, source.startCalls)
        service.stop()
    }

    /**
     * Review, 2026-09-24: `cancel()` makes a deferred inactive at once, but a
     * bring-up inside a NATIVE call cannot see the cancel until that call
     * returns. `takeIf { it.isActive }` therefore rejected exactly the
     * straggler a stop had retained, and the next start ran a second bring-up
     * alongside it. The straggler is now recognised by "not completed", the
     * next start waits its budget for it, and starts SPV without a new
     * bring-up if it is still there.
     */
    // ── Destructive steps must not run underneath a bring-up still inside its native call ──

    /**
     * Review, 2026-09-25: stop()'s join of a cancelled bring-up is bounded,
     * and both destructive callers went straight on to remove the SDK wallet
     * and delete the dataDir the parked native call was still using.
     */
    @Test
    fun recoverByRecreatingWallet_refusesWhileACancelledBringUpIsStillInsideItsNativeCall() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val parked = ParkedBringUp()
        val service = service(
            source, recreator = recreator, bringUpBudgetMs = 150, bringUpStopJoinMs = 50, destructiveBringUpJoinMs = 200
        )
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        parkACancelledBringUp(service, source, parked)

        assertFalse(
            "the SDK wallet must not be removed under a native call still using it",
            service.recoverByRecreatingWallet()
        )
        assertFalse(recreator.events.contains("removeWallet"))
        assertTrue("the dataDir is untouched", spvDir.resolve("headers.dat").exists())
        assertEquals(1, parked.live)

        parked.nativeReturn.complete(Unit)
        withTimeout(5_000) { while (parked.live != 0) delay(5) }

        // With the native call returned, the same re-runnable path succeeds.
        // (Hold the rebind open so the post-re-creation restart does not
        // recreate the dataDir before it is inspected.)
        recreator.bindJob = kotlinx.coroutines.Job()
        assertTrue(service.recoverByRecreatingWallet())
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertFalse("the dataDir went with the wallet", spvDir.exists())
    }

    @Test
    fun clearForWalletWipe_waitsForTheCancelledBringUpToLeaveItsNativeCall_beforeRemovingTheWallet() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val parked = ParkedBringUp()
        val service = service(source, recreator = recreator, bringUpBudgetMs = 150, bringUpStopJoinMs = 50)
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        parkACancelledBringUp(service, source, parked)

        val wipe = scope.launch { service.clearForWalletWipe() }
        delay(400) // well past stop()'s 50 ms join bound: the wipe is waiting, not proceeding
        assertFalse("the wipe waits as long as it takes", wipe.isCompleted)
        assertFalse(recreator.events.contains("removeWallet"))
        assertTrue(spvDir.resolve("headers.dat").exists())
        assertEquals(1, parked.live)

        parked.nativeReturn.complete(Unit)
        withTimeout(5_000) { wipe.join() }
        assertEquals(listOf("stopShielded", "removeWallet", "resetBinderLatch"), recreator.events)
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertFalse(spvDir.exists())
        assertEquals(0, parked.live)
    }

    @Test
    fun hardReset_refusesToDeleteTheDataDir_whileAStragglingBringUpIsStillInsideItsNativeCall() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val parked = ParkedBringUp()
        val service = service(source, bringUpBudgetMs = 150, bringUpStopJoinMs = 50, destructiveBringUpJoinMs = 200)
        parkACancelledBringUp(service, source, parked)
        service.stop() // bounded join gives up; the straggler stays recorded

        // The next start runs SPV next to the straggler (no second bring-up).
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.subsystemsCalls)
        val spvDir = dataDir.resolve("spv")
        spvDir.resolve("headers.dat").writeText("chain data")

        assertFalse("a hard reset must not delete the dataDir underneath the native call", service.resetShadowState(hard = true))
        assertTrue(spvDir.resolve("headers.dat").exists())
        assertEquals("nothing was touched: SPV still counts as running", 1, source.startCalls)

        parked.nativeReturn.complete(Unit)
        withTimeout(5_000) { while (parked.live != 0) delay(5) }
        assertTrue(service.resetShadowState(hard = true))
        assertFalse(spvDir.resolve("headers.dat").exists())
        service.stop()
    }

    @Test
    fun nextStart_doesNotOverlapACancelledBringUpStillInsideItsNativeCall() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val nativeReturn = CompletableDeferred<Unit>()
        var live = 0
        var maxLive = 0
        source.onStartWalletSubsystems = {
            live++; maxLive = maxOf(maxLive, live)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                // The native call: it returns when IT is done, not when cancelled.
                withContext(NonCancellable) { nativeReturn.await() }
                throw e
            } finally {
                live--
            }
        }
        val service = service(source, bringUpBudgetMs = 150, bringUpStopJoinMs = 50)

        val first = scope.launch { service.startIfEnabled() }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        first.cancel()
        withTimeout(5_000) { first.join() }
        assertEquals("cancelled, but the native call has not returned", 1, live)

        service.stop() // its bounded join gives up; the straggler stays recorded

        // The next start must not run a second bring-up next to the straggler:
        // it waits its budget, then starts SPV without one.
        assertTrue(service.startIfEnabled())
        assertEquals("no second bring-up while the first is still native", 1, source.subsystemsCalls)
        assertEquals(1, maxLive)
        assertEquals(1, source.startCalls)

        nativeReturn.complete(Unit) // the native call finally returns
        withTimeout(5_000) { while (live != 0) delay(5) }
        service.stop()

        // With the straggler gone, a start runs one fresh bring-up again.
        source.onStartWalletSubsystems = { "status=READY" }
        assertTrue(service.startIfEnabled())
        assertEquals(2, source.subsystemsCalls)
        assertEquals(1, maxLive)
        service.stop()
    }

    @Test
    fun startIfEnabled_spvAlreadyRunning_skipsBringUpAndStart() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex, spvRunning = true)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(0, source.subsystemsCalls)
        assertEquals(0, source.startCalls)
    }

    // ── Lifecycle / inertness ─────────────────────────────────────────

    @Test
    fun flagOff_isProvablyInert() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        for (flag in listOf(false, null)) {
            val service = service(source, flag = flag)
            assertFalse(service.startIfEnabled())
            assertEquals(0, source.interactions())
            assertNull(service.latestParity.value)
            assertEquals(ShadowSyncProgress.IDLE, service.progress.value)
        }
    }

    @Test
    fun flagReadFailure_treatedAsOff() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val config = mockk<DashPayConfig>()
        coEvery { config.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) } throws IllegalStateException("datastore")
        val service = L1ShadowSyncService(
            source = source,
            dashPayConfig = config,
            scope = scope,
            spvDataDirPath = { dataDir.resolve("spv").absolutePath }
        )
        assertFalse(service.startIfEnabled())
        assertEquals(0, source.interactions())
    }

    @Test
    fun unboundWallet_doesNotStartSpv_andRetriesNextTrigger() = runBlocking {
        val source = FakeSource(boundWalletId = null)
        val service = service(source)
        assertFalse(service.startIfEnabled())
        assertEquals(0, source.startCalls)

        // The wallet gets bound later; the next trigger starts the shadow.
        source.boundWalletId = walletIdHex
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.startCalls)
    }

    @Test
    fun start_launchesSpvWithTheDedicatedDataDir_andLatches() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)

        assertTrue(service.startIfEnabled())
        assertEquals(1, source.startCalls)
        assertEquals(dataDir.resolve("spv").absolutePath, source.lastDataDir)
        assertTrue(dataDir.resolve("spv").isDirectory) // created before startSpv

        // Single-flight latch: a second start is a cheap no-op.
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.startCalls)
    }

    // ── The first-sync record ─────────────────────────────────────────

    private fun atTip() = syncing().copy(overallState = SpvSyncState.SYNCED, overallPercentage = 1.0)

    private fun behindTip() = syncing(filters = sub(SpvSyncState.SYNCING, 60, 100))

    @Test
    fun firstSync_isSavedTheFirstTimeTheStrictGatePasses_afterTheCutover() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())

        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
        assertFalse(service.progress.value.firstSyncDone)
        assertNull("nothing saved while the first scan runs", firstSyncRecord)

        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        assertEquals(walletIdHex, firstSyncRecord)

        // a later catch-up keeps it, and the gate stays open
        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
        assertTrue(service.progress.value.firstSyncDone)
        assertTrue(evaluateWalletFundingGate(service.progress.value).allowed)
    }

    /**
     * thepastaclaw on #1721. The snapshot that ends the scan can arrive before the wallet cursor
     * catches up, and no further snapshot follows: the cursor event alone must save the record
     * and open the live funding gate.
     */
    @Test
    fun firstSync_isSavedAndPublishedWhenTheCursorCatchesUp_withNoFurtherSnapshot() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 10
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())

        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (service.progress.value.phase != ShadowSyncPhase.SYNCED) delay(5) }
        assertNull("the cursor is still behind the tip", firstSyncRecord)
        assertFalse(evaluateWalletFundingGate(service.progress.value).allowed)

        source.eventStrings.emit("SyncHeightAdvanced { wallet_id: WalletId([205]), height: 100 }")

        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        assertEquals(walletIdHex, firstSyncRecord)
        assertEquals("the cursor reached the live progress", 100L, service.progress.value.walletSyncedHeight)
        assertTrue("the live gate is open", evaluateWalletFundingGate(service.progress.value).allowed)
    }

    /**
     * Pre-review, 2026-11-19. A reset removes the record before it deletes the wallet's rows,
     * with the progress monitor still running: a caught-up sample of the scan being torn down
     * must not put the record back.
     */
    @Test
    fun firstSync_removedByAReset_isNotWrittenAgainByTheRunningSession() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        // the reset's SPV stop: the old scan reports caught-up once more
        source.onStop = {
            source.progressFlow.value = atTip().copy(overallPercentage = 0.999)
            delay(100) // the monitor takes the sample
            source.progressFlow.value = behindTip() // the rebuilt wallet scans from the start
        }

        service.resetShadowState(hard = false)
        delay(100)

        assertNull("the record stays removed", firstSyncRecord)
    }

    /**
     * Settings → Rescan Blockchain: the record goes before the rescan is owed, and the gate is
     * strict at once for the running scan (a fixed-amount send waits for the tip, not only Max).
     * The rescan's own session does not save the record while the rescan is owed, even on a
     * snapshot that still reports the tip; once the rewind is durable (the flag cleared) and the
     * scan is at the tip, the record is saved and the gate opens again in the same process.
     */
    @Test
    fun firstSync_rescanRequested_blocksAFixedSend_untilTheRescanReachesTheTip() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        assertEquals(walletIdHex, firstSyncRecord)

        var owedWith: String? = "not owed"
        assertTrue(
            service.forgetFirstSyncDoneThenOweRescan("blockchain rescan") {
                owedWith = firstSyncRecord
                recoveryRescanOwed = true
                true
            }
        )
        assertNull("the record was gone before the rescan was owed", owedWith)
        assertNull(firstSyncRecord)
        assertFalse("published at once", service.progress.value.firstSyncDone)

        // The rewound scan of the running session: a fixed send is refused (the strict gate).
        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
        assertFalse(service.progress.value.firstSyncDone)
        assertFalse(evaluateWalletFundingGate(service.progress.value).allowed)

        // The reset's teardown, and the next session: a snapshot at the old tip while the rescan
        // is still owed does not bring the record back.
        service.stop()
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (service.progress.value.phase != ShadowSyncPhase.SYNCED) delay(5) }
        delay(100)
        assertNull("not saved while the rescan is owed", firstSyncRecord)
        assertFalse(service.progress.value.firstSyncDone)
        // …and the old tip does not open the gate either, nor end the replay.
        assertTrue(service.progress.value.rescanOwed)
        assertFalse(evaluateWalletFundingGate(service.progress.value).allowed)
        assertTrue(service.progress.value.replayActive)
        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
        assertFalse(evaluateWalletFundingGate(service.progress.value).allowed)

        // The rewind is durable (the debt settled) and the rescan reaches the tip.
        recoveryRescanOwed = false
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        assertEquals(walletIdHex, firstSyncRecord)
        assertTrue(evaluateWalletFundingGate(service.progress.value).allowed)
        // …and a later catch-up allows a fixed send again (#1721).
        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
        assertTrue(evaluateWalletFundingGate(service.progress.value).allowed)
        service.stop()
    }

    /**
     * The race the record's lock closes: a scanner start, with progress still at the old tip,
     * while the rescan is being owed. Neither the start nor its samples may save the record
     * before the owed flag is there; once it is, they refuse to.
     */
    @Test
    fun firstSync_aScannerStartWhileTheRescanIsBeingOwed_cannotSaveTheRecord() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }
        service.stop()

        val oweGate = CompletableDeferred<Unit>()
        val owing = launch(Dispatchers.Default) {
            service.forgetFirstSyncDoneThenOweRescan("blockchain rescan") {
                oweGate.await()
                recoveryRescanOwed = true
                true
            }
        }
        withTimeout(5_000) { while (firstSyncRecord != null) delay(5) }
        val starting = launch(Dispatchers.Default) { service.startIfEnabled() }
        delay(200)
        assertNull("not saved while the rescan is being owed", firstSyncRecord)

        oweGate.complete(Unit)
        owing.join()
        starting.join()
        source.progressFlow.value = atTip().copy(overallPercentage = 0.9999)
        withTimeout(5_000) { while (service.progress.value.phase != ShadowSyncPhase.SYNCED) delay(5) }
        delay(100)
        assertNull("not saved once it is owed", firstSyncRecord)
        assertFalse(evaluateWalletFundingGate(service.progress.value).allowed)
        service.stop()
    }

    /** The record cannot be removed: the rescan is not owed, and the gate keeps the record. */
    @Test
    fun firstSync_recordThatCannotBeRemoved_doesNotArmTheRescan() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (!service.progress.value.firstSyncDone) delay(5) }

        firstSyncRemoveFails = true
        var owed = false
        assertFalse(service.forgetFirstSyncDoneThenOweRescan("blockchain rescan") { owed = true; true })
        assertFalse("the rescan is not owed", owed)
        assertEquals(walletIdHex, firstSyncRecord)
        service.stop()
    }

    /** An unreadable owed-rescan flag counts as owed: nothing is saved. */
    @Test
    fun firstSync_isNotSaved_whenTheOwedRescanFlagCannotBeRead() = runBlocking {
        recoveryRescanOwedReadFails = true
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (service.progress.value.phase != ShadowSyncPhase.SYNCED) delay(5) }
        delay(100)
        assertNull(firstSyncRecord)
        assertFalse(service.progress.value.firstSyncDone)
        service.stop()
    }

    @Test
    fun firstSync_isNotSavedBeforeTheCutover() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.walletSyncedHeight = 100
        val service = service(source)
        assertTrue(service.startIfEnabled())

        source.progressFlow.value = atTip()
        withTimeout(5_000) { while (service.progress.value.phase != ShadowSyncPhase.SYNCED) delay(5) }
        delay(100)

        assertFalse(service.progress.value.firstSyncDone)
        assertNull(firstSyncRecord)
    }

    @Test
    fun firstSync_savedForThisWallet_isReadWhenTheScannerStarts() = runBlocking {
        firstSyncRecord = walletIdHex
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())

        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }

        assertTrue(service.progress.value.firstSyncDone)
    }

    /**
     * thepastaclaw on #1721. The scanner is published as running before the record is read; a
     * start cancelled during that read must still launch its jobs, or the next start would find
     * "already running" with nothing feeding the funding gate.
     */
    @Test
    fun firstSync_aStartCancelledDuringTheRecordRead_stillStartsTheMonitor() = runBlocking {
        val readGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        firstSyncReadGate = readGate
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source, cutoverState = "CUT_OVER")

        val starter = launch(kotlinx.coroutines.Dispatchers.Default) { service.startIfEnabled() }
        withTimeout(5_000) { firstSyncReadStarted.await() }
        starter.cancel()
        readGate.complete(Unit)
        starter.join()

        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }
    }

    @Test
    fun firstSync_savedForAnotherWallet_doesNotCount() = runBlocking {
        firstSyncRecord = "ef".repeat(32)
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source, cutoverState = "CUT_OVER")
        assertTrue(service.startIfEnabled())

        source.progressFlow.value = behindTip()
        withTimeout(5_000) { while (service.progress.value.filterHeight != 60L) delay(5) }

        assertFalse(service.progress.value.firstSyncDone)
    }

    @Test
    fun start_skipsStartSpvWhenTheRustClientIsAlreadyRunning() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex, spvRunning = true)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(0, source.startCalls) // reused, still latched
        assertTrue(service.startIfEnabled())
    }

    @Test
    fun startFailure_isSwallowed_notLatched_andRetryable() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.onStart = { throw IllegalStateException("native start failed") }
        val service = service(source)

        assertFalse(service.startIfEnabled())
        assertEquals(1, source.startCalls)

        source.onStart = {}
        assertTrue(service.startIfEnabled())
        assertEquals(2, source.startCalls)
    }

    /**
     * Field report, 2026-11-18: the filter-stall restart's stop timed out, the
     * SDK kept the teardown tracked, and the start that followed was refused.
     * The engine stayed down for the rest of the process.
     */
    @Test
    fun stallRestart_whoseStopTimedOut_stopsAgainAndStarts() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.trackTeardown(stopsThatTimeOut = 1)

        service.launchStallRestart(stuckAt = 2_498_000L).join()

        assertEquals("the restart's own stop, then the one the refused start asked for", 2, source.stopCalls)
        assertEquals("the first start, the refused one, and the retry", 3, source.startCalls)
        assertTrue("the engine is up again", service.isEngineRunning())
    }

    @Test
    fun startRefusedOverUnfinishedTeardown_waitsWhileTheStopStillReportsItRunning() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        // The restart's stop and the next two all time out; the fourth returns.
        source.trackTeardown(stopsThatTimeOut = 3)

        service.launchStallRestart(stuckAt = 2_498_000L).join()

        assertEquals(4, source.stopCalls)
        assertTrue(service.isEngineRunning())
    }

    /**
     * A filter-stall restart has torn its loops down by the time its start
     * is refused, so a refusal that outlasts every round has to schedule the
     * next start itself.
     */
    @Test
    fun startStillRefusedAfterItsRounds_retriesOnItsOwn_untilTheTeardownFinishes() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val retry = ParkedRetry()
        val service = service(
            source, spvTeardownRetryRounds = 2, scanGateRetryInitialMs = 20, flagGate = retry.flagGate
        )
        assertTrue(service.startIfEnabled())
        source.trackTeardown(stopsThatTimeOut = 4)
        retry.armOnTheNextStart(source)

        service.launchStallRestart(stuckAt = 2_498_000L).join()

        // The scheduled retry cannot get past its enablement read yet.
        assertFalse("still refused after two rounds", service.isEngineRunning())
        assertEquals("the restart's stop and one per round", 3, source.stopCalls)
        assertEquals("the first start, the refused one, and one per round", 4, source.startCalls)

        retry.gate.complete(Unit)
        withTimeout(5_000) { while (!service.isEngineRunning()) delay(10) }
        service.stop()
    }

    @Test
    fun startStillRefusedAfterItsRounds_doesNotRetry_afterAnExternalStop() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val retry = ParkedRetry()
        val service = service(
            source, spvTeardownRetryRounds = 1, scanGateRetryInitialMs = 20, flagGate = retry.flagGate
        )
        assertTrue(service.startIfEnabled())
        source.trackTeardown(stopsThatTimeOut = 3)
        retry.armOnTheNextStart(source)
        service.launchStallRestart(stuckAt = 2_498_000L).join()
        assertFalse(service.isEngineRunning())
        // The retry has woken and is parked in its enablement read, before the mutex.
        withTimeout(5_000) { while (retry.parked.get() == 0) delay(5) }
        val startsBeforeStop = source.startCalls
        val stopsBeforeStop = source.stopCalls

        service.stop()
        retry.gate.complete(Unit)

        assertEquals("the retry did not start after the stop", startsBeforeStop, source.startCalls)
        assertEquals("and stopped nothing again either", stopsBeforeStop, source.stopCalls)
        assertFalse(service.isEngineRunning())
    }

    @Test
    fun scheduledRetry_cancelledInsideTheNativeStart_isStillTornDownByThatStop() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source, spvTeardownRetryRounds = 1, scanGateRetryInitialMs = 20)
        assertTrue(service.startIfEnabled())
        source.trackTeardown(stopsThatTimeOut = 2)
        val insideStart = CompletableDeferred<Unit>()
        val nativeStarted = CompletableDeferred<Unit>()
        source.onStartSuspending = {
            insideStart.complete(Unit)
            nativeStarted.await()
            // The SDK returns from its own dispatcher: a caller cancelled
            // meanwhile loses the result, though native SPV is running.
            currentCoroutineContext().ensureActive()
        }
        service.launchStallRestart(stuckAt = 2_498_000L).join()
        assertFalse("refused after its round; the retry is scheduled", service.isEngineRunning())

        withTimeout(5_000) { insideStart.await() }
        val stopsBefore = source.stopCalls
        // Runs up to the mutex: the generation has moved and the retry is cancelled.
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { service.stop() }
        nativeStarted.complete(Unit)
        withTimeout(5_000) { stopping.await() }

        assertEquals("the stop tore down the SPV the cancelled retry started", stopsBefore + 1, source.stopCalls)
        assertFalse(service.isEngineRunning())
    }

    @Test
    fun startRefusedOverUnfinishedTeardown_startsNothingMore_afterAnExternalStop() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        val insideStop = CompletableDeferred<Unit>()
        val stopReturns = CompletableDeferred<Unit>()
        source.onStart = { throw TeardownIncomplete("SPV teardown is still running") }
        source.onStop = {
            insideStop.complete(Unit)
            stopReturns.await()
        }

        val starting = async { service.startIfEnabled() }
        withTimeout(5_000) { insideStop.await() }
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { service.stop() }
        stopReturns.complete(Unit)

        assertFalse(withTimeout(5_000) { starting.await() })
        withTimeout(5_000) { stopping.await() }
        assertEquals("no start after the stop arrived", 1, source.startCalls)
        assertEquals("only the round's own stop", 1, source.stopCalls)
        assertFalse(service.isEngineRunning())
    }

    @Test
    fun startRefusedOverUnfinishedTeardown_aStopThatFailsOtherwiseIsNotRetried() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        source.onStart = { throw TeardownIncomplete("SPV teardown is still running") }
        source.onStop = { throw IllegalStateException("native stop failed") }

        assertFalse(service.startIfEnabled())

        assertEquals(1, source.startCalls)
        assertEquals(1, source.stopCalls)
    }

    @Test
    fun stop_stopsSpvAndResetsProgress_andIsIdempotent() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())

        // Progress mirrored from the source while running.
        source.progressFlow.value = syncing(headers = sub(SpvSyncState.SYNCING, 10, 100))
        assertEquals(ShadowSyncPhase.HEADERS, service.progress.value.phase)

        service.stop()
        assertEquals(1, source.stopCalls)
        assertEquals(ShadowSyncProgress.IDLE, service.progress.value)

        // Stopping again is a no-op.
        service.stop()
        assertEquals(1, source.stopCalls)

        // And a fresh start works after a stop.
        assertTrue(service.startIfEnabled())
        assertEquals(2, source.startCalls)
    }

    // ── The filter-stall restart against an external stop (review, 2026-09-23) ──

    /** Positive control: with nobody else stopping, the restart restarts. */
    @Test
    fun stallRestart_restartsTheEngine_whenNoExternalStopIntervenes() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())

        service.launchStallRestart(stuckAt = 1_552_170L).join()

        assertEquals(1, source.stopCalls)
        assertEquals("stopped and started again", 2, source.startCalls)
        assertTrue(service.isShadowSpvRunning() || service.progress.value != ShadowSyncProgress.IDLE || source.startCalls == 2)
        service.stop()
    }

    /**
     * Review, 2026-09-29: the binder's scan gate. While a failed widening's
     * rescan debt is unrecorded the engine must not start; once the gate
     * opens, the next start proceeds.
     */
    @Test
    fun startIfEnabled_declines_whileTheScanGateHoldsTheScan() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var open = false
        val service = service(source, scanMayAdvance = { open }, scanGateRetryInitialMs = 60_000)

        assertFalse(service.startIfEnabled())
        assertEquals("SPV never started", 0, source.startCalls)

        open = true
        assertTrue(service.startIfEnabled())
        assertEquals(1, source.startCalls)
        service.stop()
    }

    /**
     * Review, 2026-09-29: a refusal must carry its own recovery. Nothing else
     * re-invokes the start once the post-bind starter has spent itself, so the
     * refusal schedules a retry, and the engine starts as soon as the gate
     * opens, with no other trigger and no service recreation.
     */
    @Test
    fun aScanGateRefusal_retriesTheStartOnItsOwn_untilTheGateOpens() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var gateCalls = 0
        val service = service(source, scanMayAdvance = { ++gateCalls >= 3 }, scanGateRetryInitialMs = 20)

        assertFalse(service.startIfEnabled())
        withTimeout(5_000) { while (source.startCalls == 0) delay(10) }

        assertEquals("refused twice, then the retry started it", 3, gateCalls)
        assertEquals(1, source.startCalls)
        service.stop()
    }

    /**
     * Review, 2026-09-29: a stop that lands while an ordinary start is parked
     * INSIDE the scan gate. The start then refuses and schedules its retry;
     * that retry must carry the start's own generation, not the stop's, or it
     * restarts SPV after the stop has completed.
     */
    @Test
    fun aStopDuringTheScanGate_supersedesTheRetryItsRefusalSchedules() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val gateEntered = CompletableDeferred<Unit>()
        val gateAnswer = CompletableDeferred<Boolean>()
        var calls = 0
        val service = service(
            source,
            scanMayAdvance = {
                if (++calls == 1) {
                    gateEntered.complete(Unit)
                    gateAnswer.await()
                } else {
                    true // recovered: any retry that ran would now start SPV
                }
            },
            scanGateRetryInitialMs = 20
        )

        val start = async(Dispatchers.Default) { service.startIfEnabled() }
        withTimeout(5_000) { gateEntered.await() }
        val stop = async(Dispatchers.Default) { service.stop() } // bumps the generation, waits for the mutex
        delay(100)

        gateAnswer.complete(false) // the parked start refuses
        assertFalse(start.await())
        withTimeout(5_000) { stop.await() }

        delay(300) // well past the retry delay
        assertEquals("no retry restarted SPV after the stop", 0, source.startCalls)
    }

    /** An external stop cancels a pending scan-gate retry: the engine stays down. */
    @Test
    fun stop_cancelsAPendingScanGateRetry() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var open = false
        val service = service(source, scanMayAdvance = { open }, scanGateRetryInitialMs = 50)

        assertFalse(service.startIfEnabled())
        service.stop()
        open = true
        delay(300)

        assertEquals("the cancelled retry never started SPV", 0, source.startCalls)
    }

    /**
     * QA D-901b: a restart that started the engine is not a recovery. It arms
     * a verdict that only the cursor passing the stuck height can settle as
     * recovered; the next stall decision below it settles it as not recovered.
     */
    @Test
    fun stallRestart_armsAnOutcomeVerdict_insteadOfClaimingSuccess() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())

        service.launchStallRestart(stuckAt = 948_000L).join()
        assertEquals(2, source.startCalls)

        val verdict = service.filterStallRestartVerifier.onStallDecision(filterHeight = 948_000L, nowMs = Long.MAX_VALUE / 2)
        assertTrue("armed by the restart", verdict is FilterStallRestartVerifier.Verdict.NotRecovered)
        assertTrue((verdict as FilterStallRestartVerifier.Verdict.NotRecovered).sameHeight)
        service.stop()
    }

    /**
     * The ordering the review named: the restart's own stop is parked inside
     * the native `stopSpv` when the foreground service's teardown calls
     * `stop()`. That external stop queues behind ours on the mutex and, once
     * ours finishes, finds nothing running — but the restart must NOT then go
     * on to `startIfEnabled()`, or the engine runs again after shutdown (and
     * `stopSdkEngines()`'s guarantee before a wallet wipe is broken).
     */
    @Test
    fun stallRestart_doesNotStartTheEngine_whenAnExternalStopArrivesMidRestart() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val gate = CompletableDeferred<Unit>()
        source.onStop = { gate.await() } // the restart's stop parks in stopSpv
        val service = service(source)
        assertTrue(service.startIfEnabled())

        val restart = service.launchStallRestart(stuckAt = 1_552_170L)
        withTimeout(5_000) { while (source.stopCalls == 0) delay(5) }

        // The external stop: bumps the generation at once, then waits on the mutex.
        val external = launch { service.stop() }
        delay(50)
        assertTrue("the external stop is queued behind the restart's own", external.isActive)

        gate.complete(Unit) // the native stop returns; both stops complete
        withTimeout(5_000) { restart.join(); external.join() }

        assertEquals("the engine was NOT started again after the external stop", 1, source.startCalls)
        assertEquals(ShadowSyncProgress.IDLE, service.progress.value)
        assertFalse(service.isShadowSpvRunning())
    }

    /**
     * Review, 2026-09-23 (second round): the generation check before the
     * start passes, then `startIfEnabled()` suspends in its DataStore
     * enablement read BEFORE taking the mutex. An external stop that lands
     * and completes in that gap used to go unnoticed — the restart resumed,
     * took the mutex and started the engine after shutdown. The generation is
     * now re-validated inside the critical section.
     */
    @Test
    fun stallRestart_doesNotStartTheEngine_whenAnExternalStopLandsDuringTheEnablementRead() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var gate: CompletableDeferred<Unit>? = null
        val service = service(source, flagGate = { gate })
        assertTrue(service.startIfEnabled())

        gate = CompletableDeferred() // from here every enablement read parks
        val restart = service.launchStallRestart(stuckAt = 1_552_170L)
        // The restart's own stop has run (nothing gates it); it is now parked
        // in startIfEnabled's enablement read, past the pre-start comparison.
        withTimeout(5_000) { while (source.stopCalls == 0) delay(5) }
        delay(50)
        assertTrue(restart.isActive)

        service.stop() // external; completes at once — nothing is running
        gate.complete(Unit) // the restart's read resumes; it takes the mutex…
        withTimeout(5_000) { restart.join() }

        assertEquals("…and must find the moved generation there and not start", 1, source.startCalls)
        assertFalse(service.isShadowSpvRunning())
    }

    /** An external stop that lands BEFORE the restart coroutine runs is a stop too. */
    @Test
    fun stallRestart_doesNotStartTheEngine_whenAnExternalStopLandedBeforeItRan() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())

        // Decide the restart, then stop externally before it does anything.
        val gate = CompletableDeferred<Unit>()
        source.onStop = { gate.await() }
        val restart = service.launchStallRestart(stuckAt = 1_552_170L)
        // The restart's stop is now parked; an external stop supersedes it.
        val external = launch { service.stop() }
        delay(20)
        gate.complete(Unit)
        withTimeout(5_000) { restart.join(); external.join() }

        assertEquals(1, source.startCalls)
        assertFalse(service.isShadowSpvRunning())
    }

    // ── engine-start hold: engineStartingSinceMs ───────────────────────

    @Test
    fun startMarker_spansTheStart_andIsClearedWhenItReturns() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        var seenAtStartSpv = -1L
        source.onStart = { seenAtStartSpv = service.engineStartingSinceMs() }

        assertTrue(service.startIfEnabled())
        assertEquals(1_000_000L, seenAtStartSpv)
        assertEquals(0L, service.engineStartingSinceMs())
    }

    @Test
    fun startMarker_ofAQueuedStart_survivesTheEndOfTheStartBeforeIt() = runBlocking {
        // A start that fails leaves the engine down, so the start queued on the
        // mutex behind it runs a full start of its own. The first start's clear
        // used to run after the lock was released, wiping the second's marker
        // while the second was still inside its bring-up.
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        val firstGate = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        source.onStartWalletSubsystems = {
            if (source.subsystemsCalls == 1) {
                firstGate.await()
            } else {
                secondEntered.complete(Unit)
                secondGate.await()
            }
            null
        }
        source.onStart = { if (source.startCalls == 1) throw IllegalStateException("first start fails") }

        // The first start runs on this test's event loop, the second unconfined:
        // releasing the mutex then runs the second start, up to its bring-up,
        // before the first start's own code after the lock resumes.
        val first = launch { service.startIfEnabled() }
        withTimeout(5_000) { while (source.subsystemsCalls == 0) delay(5) }
        val second = scope.async { service.startIfEnabled() }
        delay(20) // the second start is now queued on the mutex
        firstGate.complete(Unit)
        withTimeout(5_000) { first.join(); secondEntered.await() }

        assertEquals("the second start is in flight and owns the marker", 1_000_000L, service.engineStartingSinceMs())
        secondGate.complete(Unit)
        assertTrue(withTimeout(5_000) { second.await() })
        assertEquals(0L, service.engineStartingSinceMs())
    }

    @Test
    fun startMarker_coversTheInPlaceRestartAndTheResetRestart() = runBlocking {
        // Both restart the SPV client without going through startIfEnabled, and
        // its start loads the stored header chain just the same.
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        val seenAtStartSpv = mutableListOf<Long>()
        source.onStart = {
            seenAtStartSpv += service.engineStartingSinceMs()
            source.spvRunning = true
        }
        assertTrue(service.startIfEnabled())

        source.spvRunning = false // stopped underneath, the latch survives
        assertTrue(service.ensureSpvRunning())
        assertEquals(0L, service.engineStartingSinceMs())

        assertTrue(service.resetShadowState(hard = false))
        assertEquals(0L, service.engineStartingSinceMs())

        assertEquals(listOf(1_000_000L, 1_000_000L, 1_000_000L), seenAtStartSpv)
    }

    // ── ensureSpvRunning: the shield-from-wallet broadcast guard ───────

    @Test
    fun ensureSpvRunning_startsTheSpvWhenTheFlagIsOnAndItIsNotRunning() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.onStart = { source.spvRunning = true } // a real start makes it live
        val service = service(source)

        assertTrue(service.ensureSpvRunning())
        assertEquals(1, source.startCalls) // brought up exactly once
        assertTrue(service.isShadowSpvRunning())
    }

    @Test
    fun ensureSpvRunning_noOpsWhenTheSpvIsAlreadyRunning() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex, spvRunning = true)
        source.onStart = { source.spvRunning = true }
        val service = service(source)

        assertTrue(service.ensureSpvRunning())
        assertEquals(0, source.startCalls) // reused, never (re)started
    }

    @Test
    fun ensureSpvRunning_restartsTheClientInPlaceWhenItWasStoppedUnderARunningLatch() = runBlocking {
        // The race the fix targets: the shadow is latched-running, but the
        // Rust SPV client was stopped out from under it (a reset window or an
        // external teardown that left the latch). A shield's ensure must
        // restart the client IN PLACE — no reset — so the broadcast has a
        // live SPV.
        val source = FakeSource(boundWalletId = walletIdHex, spvRunning = true)
        source.onStart = { source.spvRunning = true }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(0, source.startCalls) // already running when latched

        source.spvRunning = false // stopped underneath, latch survives
        assertTrue(service.ensureSpvRunning())
        assertEquals(1, source.startCalls) // restarted in place
        assertEquals(0, source.clearL1RowsCalls) // NOT a reset
        assertTrue(service.isShadowSpvRunning())
    }

    @Test
    fun ensureSpvRunning_isInertWhileTheFlagIsOff() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        for (flag in listOf(false, null)) {
            val service = service(source, flag = flag)
            assertFalse(service.ensureSpvRunning())
        }
        assertEquals(0, source.interactions()) // nothing touched while off
    }

    @Test
    fun ensureSpvRunning_isFalseWhenNoWalletIsBound() = runBlocking {
        val source = FakeSource(boundWalletId = null)
        val service = service(source)
        assertFalse(service.ensureSpvRunning())
        assertEquals(0, source.startCalls)
    }

    // ── Parity probe ──────────────────────────────────────────────────

    @Test
    fun probeParity_publishesTheLatestReport() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.sdkConfirmed = 90_000
        source.sdkUnconfirmed = 10_000
        source.sdkTxs = 7
        source.dashjBalances = 100_000L to 90_000L
        source.dashjTxs = 7
        val service = service(source, nowMs = { 42_000L })

        val report = service.probeParity(walletIdHex)!!
        assertEquals(report, service.latestParity.value)
        assertTrue(report.balancesMatch)
        assertTrue(report.confirmedBalancesMatch)
        assertTrue(report.txCountsMatch)
        assertTrue(report.fullMatch)
        assertEquals(100_000, report.sdkDuffs)
        assertEquals(100_000, report.dashjDuffs)
        assertEquals(90_000, report.sdkConfirmedDuffs)
        assertEquals(90_000, report.dashjAvailableDuffs)
        assertEquals(7, report.sdkTxCount)
        assertEquals(7, report.dashjTxCount)
        assertFalse(report.sdkSynced) // shadow chain not synced in this test
        assertEquals(42_000L, report.timestampMs)
    }

    @Test
    fun probeParity_skipsWhenTheDashjWalletIsUnavailable() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        source.dashjBalances = null
        val service = service(source)
        assertNull(service.probeParity(walletIdHex))
        assertNull(service.latestParity.value)
    }

    @Test
    fun probeParity_marksSdkSyncedOnceTheShadowChainIs() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = SpvSyncProgressData(
            overallState = SpvSyncState.SYNCED,
            overallPercentage = 100.0,
            headers = null, filterHeaders = null, filters = null, masternodes = null
        )
        assertTrue(service.probeParity(walletIdHex)!!.sdkSynced)
    }

    // ── Pure comparison + log-line semantics ──────────────────────────

    @Test
    fun buildParityReport_comparesBothBalanceVariantsIndependently() {
        // Estimated matches (pending included), confirmed-only does not:
        // the "one side saw the mempool first" signature.
        val report = buildParityReport(
            sdkConfirmedDuffs = 80_000, sdkUnconfirmedDuffs = 20_000,
            dashjEstimatedDuffs = 100_000, dashjAvailableDuffs = 100_000,
            sdkTxCount = 3, dashjTxCount = 3,
            sdkSynced = true, timestampMs = 1L
        )
        assertTrue(report.balancesMatch)
        assertFalse(report.confirmedBalancesMatch)
        assertFalse(report.fullMatch)
    }

    @Test
    fun parityLogLine_verdictsAndValues() {
        val match = buildParityReport(100, 0, 100, 100, 2, 2, sdkSynced = true, timestampMs = 1L)
        assertTrue(parityLogLine(match).startsWith("L1Parity MATCH "))

        // A mismatch before the shadow chain is synced is expected (the
        // wallet was bound with birthHeight=0 and is still scanning).
        val preSync = buildParityReport(0, 0, 100_000, 100_000, 0, 5, sdkSynced = false, timestampMs = 1L)
        assertTrue(parityLogLine(preSync).startsWith("L1Parity MISMATCH-PRESYNC "))

        // The same numbers AFTER sync are the real thing — e.g. missing
        // CoinJoin-account funds on the SDK side.
        val real = buildParityReport(0, 0, 100_000, 100_000, 0, 5, sdkSynced = true, timestampMs = 1L)
        val line = parityLogLine(real)
        assertTrue(line.startsWith("L1Parity MISMATCH "))
        assertTrue(line.contains("estimated sdk=0 dashj=100000"))
        assertTrue(line.contains("confirmed sdk=0 dashj=100000"))
        assertTrue(line.contains("tx sdk=0 dashj=5"))
    }

    @Test
    fun distinctTxCount_dedupsAcrossFundingAndSpending() {
        val a = ByteArray(32) { 1 }
        val b = ByteArray(32) { 2 }
        val c = ByteArray(32) { 3 }
        // Two TXOs funded by a; one spent by b, one by c; b also funds a TXO.
        assertEquals(
            3,
            distinctTxCount(
                txids = listOf(a, a.copyOf(), b, null),
                spendingTxids = listOf(b.copyOf(), c, null, null)
            )
        )
        assertEquals(0, distinctTxCount(emptyList(), emptyList()))
    }

    // ── Outpoint-level diff (pure) ────────────────────────────────────

    private fun utxo(txidByte: Int, vout: Int, value: Long) =
        L1Utxo("%02x".format(txidByte).repeat(32), vout, value)

    @Test
    fun computeL1OutpointDiff_symmetricDifferenceAndTotals() {
        val shared = utxo(1, 0, 100)
        val sdkExtra = utxo(2, 1, 40)
        val dashjExtra = utxo(3, 0, 25)
        val diff = computeL1OutpointDiff(
            sdk = listOf(shared, sdkExtra),
            dashj = listOf(shared, dashjExtra)
        )
        assertEquals(2, diff.sdkCount)
        assertEquals(2, diff.dashjCount)
        assertEquals(140, diff.sdkTotalDuffs)
        assertEquals(125, diff.dashjTotalDuffs)
        assertEquals(listOf(sdkExtra), diff.sdkOnly)
        assertEquals(listOf(dashjExtra), diff.dashjOnly)
        assertTrue(diff.valueMismatched.isEmpty())
        assertTrue(diff.duplicateSdkOutpoints.isEmpty())
    }

    @Test
    fun computeL1OutpointDiff_flagsDuplicateSdkRows() {
        // The suspected corruption: the same outpoint appearing twice on
        // the SDK side. It must be flagged AND surface as an inflated
        // value mismatch against dashj's single copy.
        val original = utxo(7, 0, 100)
        val diff = computeL1OutpointDiff(
            sdk = listOf(original, original.copy()),
            dashj = listOf(original)
        )
        assertEquals(listOf("${original.outpoint} x2"), diff.duplicateSdkOutpoints)
        assertEquals(200, diff.sdkTotalDuffs)
        assertEquals(100, diff.dashjTotalDuffs)
        assertEquals(listOf(Triple(original.outpoint, 200L, 100L)), diff.valueMismatched)
        assertTrue(diff.sdkOnly.isEmpty())
        assertTrue(diff.dashjOnly.isEmpty())
    }

    @Test
    fun computeL1OutpointDiff_reportsValueMismatchOnSharedOutpoints() {
        val diff = computeL1OutpointDiff(
            sdk = listOf(utxo(1, 0, 150)),
            dashj = listOf(utxo(1, 0, 100))
        )
        assertEquals(listOf(Triple(utxo(1, 0, 0).outpoint, 150L, 100L)), diff.valueMismatched)
        assertTrue(diff.sdkOnly.isEmpty() && diff.dashjOnly.isEmpty())
    }

    @Test
    fun l1OutpointDiffLog_capsEntriesButKeepsFullTotals() {
        val sdk = (0 until 60).map { utxo(1, it, 10) }
        val diff = computeL1OutpointDiff(sdk, emptyList())
        val logged = l1OutpointDiffLog(diff, maxEntries = 50)
        assertTrue(logged.contains("sdk=60 (600 duffs)"))
        assertTrue(logged.contains("sdk-only (60)"))
        assertTrue(logged.contains("(+10 more)"))
        assertTrue(logged.contains("DUPLICATE sdk rows: none"))
        assertTrue(logged.contains("delta=600"))
    }

    // ── Auto-reset decision table (pure) ──────────────────────────────

    private fun inflated(synced: Boolean = true) = buildParityReport(
        sdkConfirmedDuffs = 200, sdkUnconfirmedDuffs = 0,
        dashjEstimatedDuffs = 100, dashjAvailableDuffs = 100,
        sdkTxCount = 1, dashjTxCount = 1, sdkSynced = synced, timestampMs = 1L
    )

    private fun deficit() = buildParityReport(
        sdkConfirmedDuffs = 50, sdkUnconfirmedDuffs = 0,
        dashjEstimatedDuffs = 100, dashjAvailableDuffs = 100,
        sdkTxCount = 1, dashjTxCount = 1, sdkSynced = true, timestampMs = 1L
    )

    private fun matching() = buildParityReport(
        sdkConfirmedDuffs = 100, sdkUnconfirmedDuffs = 0,
        dashjEstimatedDuffs = 100, dashjAvailableDuffs = 100,
        sdkTxCount = 1, dashjTxCount = 1, sdkSynced = true, timestampMs = 1L
    )

    @Test
    fun resetDecider_neverActsPreSyncOrOnMatchOrOnDeficit() {
        val decider = ShadowResetDecider()
        repeat(5) {
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated(synced = false)))
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(matching()))
            // A deficit (sdk < dashj) is exactly the bug class the harness
            // must surface, never erase — no reset, ever.
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(deficit()))
        }
    }

    @Test
    fun resetDecider_requiresThreeConsecutiveInflatedProbes() {
        val decider = ShadowResetDecider()
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated()))
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated()))
        // The inflated ledger discrepancy triggers a ONE-TIME full SDK-wallet rebuild self-heal.
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))
    }

    @Test
    fun resetDecider_anyNonInflatedProbeBreaksTheStreak() {
        val decider = ShadowResetDecider()
        decider.onProbe(inflated())
        decider.onProbe(inflated())
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(matching())) // streak reset
        decider.onProbe(inflated())
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated()))
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))
    }

    @Test
    fun resetDecider_recentSelfSpend_suppressesInflatedStreaks() {
        // A Phase 5b SDK self-spend legitimately inflates the SDK view until
        // the tx is mined and filter-scanned (dashj drops its balance at
        // mempool time, the compact-filter scan only at the next block) —
        // marked probes must never feed the rebuild streak.
        val decider = ShadowResetDecider()
        repeat(5) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(inflated(), recentSelfSpendMarker = true)
            )
        }
        // The marker also ZEROES the streak: two unmarked + one marked +
        // two unmarked never reaches the three-consecutive threshold…
        repeat(2) { assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated())) }
        assertEquals(
            ShadowResetDecider.Decision.NONE,
            decider.onProbe(inflated(), recentSelfSpendMarker = true)
        )
        repeat(2) { assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated())) }
        // …and a genuine post-grace inflation self-heals (REBUILD) after three.
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))
    }

    @Test
    fun dashjChainCaughtUp_gateTruthTable() {
        // Caught up: at the tip, ahead of it, or within the tolerance.
        assertTrue(isDashjChainCaughtUp(1_511_575, 1_511_575L))
        assertTrue(isDashjChainCaughtUp(1_511_580, 1_511_575L))
        assertTrue(isDashjChainCaughtUp(1_511_573, 1_511_575L)) // tip - tolerance
        // Behind by more than the tolerance: mid-sync/replay — not caught up.
        assertFalse(isDashjChainCaughtUp(1_511_572, 1_511_575L))
        assertFalse(isDashjChainCaughtUp(900_000, 1_511_575L)) // the live replay shape
        // Missing evidence is conservative (suppresses the reset, never fires it).
        assertFalse(isDashjChainCaughtUp(null, 1_511_575L)) // dashj wallet not loaded
        assertFalse(isDashjChainCaughtUp(1_511_575, 0L)) // SDK snapshot carries no heights

        // The SDK tip reference: target while syncing, max of both once synced.
        assertEquals(0L, ShadowSyncProgress.IDLE.bestKnownTipHeight)
        val progress = ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 1_511_575, 1_511_570, 0, 0)
        assertEquals(1_511_575L, progress.bestKnownTipHeight)
        assertEquals(1_511_575L, progress.copy(headerHeight = 1_511_570, headerTarget = 1_511_575).bestKnownTipHeight)
    }

    @Test
    fun resetDecider_dashjNotCaughtUp_suppressesAndZeroesInflatedStreaks() {
        // The live 02:38–02:42 incident: the SDK finished its scan (synced,
        // full balance) while dashj was still replaying its chain download —
        // sdk > dashj on every probe, but the inflated rule must not fire
        // until dashj's chain head reaches the tip.
        val decider = ShadowResetDecider()
        repeat(5) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(inflated(), dashjChainCaughtUp = false)
            )
        }
        // Not-caught-up probes also ZERO the streak (the stability
        // requirement): the condition must hold for the FULL window with
        // dashj genuinely synced throughout.
        repeat(2) { assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated())) }
        assertEquals(
            ShadowResetDecider.Decision.NONE,
            decider.onProbe(inflated(), dashjChainCaughtUp = false)
        )
        repeat(2) { assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated())) }
        // A genuinely inflated view with BOTH engines synced self-heals (REBUILD).
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))
    }

    @Test
    fun resetDecider_dashjNotCaughtUp_doesNotDisturbTheDeficitRows() {
        // The deficit direction is deliberately ungated (its empty-deficit
        // signature is SDK-side): the caught-up bit must not change deficit
        // handling either way.
        val decider = ShadowResetDecider()
        repeat(3) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(deficit(), dashjChainCaughtUp = false)
            )
        }
        repeat(2) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(
                    emptyDeficit(), scanLooksComplete = true, dashjChainCaughtUp = false
                )
            )
        }
        // A persistent empty deficit self-heals with the one-time full rebuild too.
        assertEquals(
            ShadowResetDecider.Decision.REBUILD_WALLET,
            decider.onProbe(
                emptyDeficit(), scanLooksComplete = true, dashjChainCaughtUp = false
            )
        )
    }

    @Test
    fun resetDecider_selfSpendMarker_doesNotDisturbTheDeficitRows() {
        // The deficit direction needs no self-spend guard (a post-send
        // wallet always has sdkTxCount > 0, so the empty-deficit signature
        // cannot form); the marker must not change deficit handling.
        val decider = ShadowResetDecider()
        repeat(5) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(deficit(), recentSelfSpendMarker = true)
            )
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(deficit()))
        }
    }

    @Test
    fun resetDecider_rebuildsOncePerProcess_thenStandsDownOnce_thenSilent() {
        val decider = ShadowResetDecider()
        repeat(2) { decider.onProbe(inflated()) }
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))

        // The rebuild stops the probe loop and re-scans: un-synced probes
        // zero the streak.
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated(synced = false)))

        // A FULL post-rebuild resync still inflated → deterministic SDK bug:
        // STAND_DOWN exactly once, then silence (no churn — never rebuilds twice).
        repeat(2) {
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated()))
        }
        assertEquals(ShadowResetDecider.Decision.STAND_DOWN, decider.onProbe(inflated()))
        repeat(4) {
            assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(inflated()))
        }
    }

    @Test
    fun resetDecider_rebuildLatchIsSharedAcrossDirections() {
        // One full wallet rebuild fixes the ledger regardless of direction;
        // a mismatch that flips direction after the rebuild must NOT rebuild
        // again (no churn) — it stands down.
        val decider = ShadowResetDecider()
        repeat(2) { decider.onProbe(inflated()) }
        assertEquals(ShadowResetDecider.Decision.REBUILD_WALLET, decider.onProbe(inflated()))
        // Post-rebuild resync now shows the OTHER direction (empty deficit):
        // the shared latch means stand down, not a second rebuild.
        repeat(2) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = true)
            )
        }
        assertEquals(
            ShadowResetDecider.Decision.STAND_DOWN,
            decider.onProbe(emptyDeficit(), scanLooksComplete = true)
        )
    }

    // ── Empty-deficit stand-down (pure decision table) ────────────────

    /** The stranded-scan signature: sdk=0 duffs AND 0 txs vs a real dashj balance. */
    private fun emptyDeficit() = buildParityReport(
        sdkConfirmedDuffs = 0, sdkUnconfirmedDuffs = 0,
        dashjEstimatedDuffs = 154_427_919, dashjAvailableDuffs = 154_427_919,
        sdkTxCount = 0, dashjTxCount = 12, sdkSynced = true, timestampMs = 1L
    )

    @Test
    fun resetDecider_emptyDeficit_rebuildsOnce_thenStandsDownOnce_thenSilent() {
        val decider = ShadowResetDecider()
        // Three consecutive qualifying probes required, like the inflated
        // path — the stranded-scan state self-heals on the THIRD synced probe.
        repeat(2) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = true)
            )
        }
        assertEquals(
            ShadowResetDecider.Decision.REBUILD_WALLET,
            decider.onProbe(emptyDeficit(), scanLooksComplete = true)
        )
        // The rebuild is once-per-process: if the rebuilt wallet's rescan
        // STILL comes back empty, stand down (once), then silence.
        repeat(2) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = true)
            )
        }
        assertEquals(
            ShadowResetDecider.Decision.STAND_DOWN,
            decider.onProbe(emptyDeficit(), scanLooksComplete = true)
        )
        repeat(4) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = true)
            )
        }
    }

    @Test
    fun resetDecider_deficitWithTxsOrOpenScan_neverQualifiesForRebuild() {
        val decider = ShadowResetDecider()
        repeat(5) {
            // A deficit with SDK transactions present is a partial scan gap
            // (the CoinJoin-derivation bug class) — MISMATCH log only.
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(deficit(), scanLooksComplete = true)
            )
            // And an empty deficit while the filter scan is still open is
            // just a scan in progress.
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = false)
            )
        }
    }

    @Test
    fun resetDecider_emptyDeficitStreakIsBrokenByAnyOtherProbe() {
        val decider = ShadowResetDecider()
        repeat(2) {
            decider.onProbe(emptyDeficit(), scanLooksComplete = true)
        }
        assertEquals(ShadowResetDecider.Decision.NONE, decider.onProbe(matching())) // streak reset
        repeat(2) {
            assertEquals(
                ShadowResetDecider.Decision.NONE,
                decider.onProbe(emptyDeficit(), scanLooksComplete = true)
            )
        }
        assertEquals(
            ShadowResetDecider.Decision.REBUILD_WALLET,
            decider.onProbe(emptyDeficit(), scanLooksComplete = true)
        )
    }

    @Test
    fun scanLooksComplete_requiresNonZeroTargetsReachedOnBothAxes() {
        assertFalse(ShadowSyncProgress.IDLE.scanLooksComplete) // all-zero SYNCED-shaped snapshots don't count
        val complete = ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 100, 100, 100, 100)
        assertTrue(complete.scanLooksComplete)
        assertFalse(complete.copy(filterHeight = 99).scanLooksComplete)
        assertFalse(complete.copy(headerTarget = 0, headerHeight = 0).scanLooksComplete)
    }

    // ── Service-level reset + diff orchestration ──────────────────────

    private val synced = SpvSyncProgressData(
        overallState = SpvSyncState.SYNCED,
        overallPercentage = 100.0,
        headers = null, filterHeaders = null, filters = null, masternodes = null
    )

    /**
     * An inflated synced mismatch: sdk sees 200k duffs, dashj 100k — with
     * dashj's chain head AT the network tip, so the mismatch is genuinely
     * inflated (not a dashj mid-sync artifact the caught-up gate suppresses).
     */
    private fun inflatedSource() = FakeSource(boundWalletId = walletIdHex).apply {
        sdkConfirmed = 200_000
        dashjBalances = 100_000L to 100_000L
        dashjChainHead = 1_511_575
    }

    // ── durable synced height: refreshed on its own clock ─────────────

    @Test
    fun durableHeight_followsThePersisterWhileProgressStaysSynced() = runBlocking {
        // The scan has reported SYNCED and the progress feed, change-gated,
        // emits nothing more, while the SDK keeps persisting its watermark.
        val source = FakeSource(boundWalletId = walletIdHex).apply { durableHeight = 2_400_000L }
        source.progressFlow.value = synced
        val service = service(source, durableHeightRefreshMs = 20)
        assertTrue(service.startIfEnabled())
        assertEquals("seeded at start", 2_400_000L, service.durableSyncedHeight())

        for (height in listOf(2_410_000L, 2_420_000L, 2_430_000L)) {
            source.durableHeight = height
            withTimeout(5_000) { while (service.durableSyncedHeight() != height) delay(5) }
        }
        service.stop()
    }

    @Test
    fun durableHeight_refreshStopsWithTheService_andALateReadIsDropped() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply { durableHeight = 2_400_000L }
        val service = service(source, durableHeightRefreshMs = 20)
        assertTrue(service.startIfEnabled())
        // A refresh parked inside its read while the service stops.
        val readEntered = CompletableDeferred<Unit>()
        val readRelease = java.util.concurrent.CountDownLatch(1)
        source.onDurableRead = {
            if (!readEntered.isCompleted) {
                readEntered.complete(Unit)
                readRelease.await()
            }
        }
        source.durableHeight = 2_500_000L
        withTimeout(5_000) { readEntered.await() }

        service.stop()
        readRelease.countDown()
        delay(100)
        assertEquals("reset on stop; the late read must not land", 0L, service.durableSyncedHeight())

        val readsAfterStop = source.durableReads
        delay(100)
        assertEquals("no refresh runs after stop", readsAfterStop, source.durableReads)
    }

    @Test
    fun probeParity_inflatedMismatch_logsTheRebuildVerdict_butNeverRebuilds() = runBlocking {
        // The automatic SDK-wallet rebuild is retired (no-fallback cutover
        // policy, docs/upgrade-memory-and-sync-plan.md Phase 1a item 2): on
        // the 2026-09-16 emulator upgrade test it wiped a just-synced SDK
        // wallet on a transient inflation and rescanned from genesis. The
        // decider still reaches REBUILD_WALLET on the third consecutive probe,
        // but the verdict is logged, not acted on: no removeWallet cascade, no
        // rebind, no restart, no recovery marker.
        val source = inflatedSource()
        val recreator = FakeRecreator()
        val markerWrites = mutableListOf<Long>()
        val service = service(source, markerWrites = markerWrites, recreator = recreator)
        assertTrue(service.startIfEnabled())
        source.emitWithoutEdgeProbe(syncedComplete) // count the streak manually

        repeat(3) { service.probeParity(walletIdHex) } // third consecutive → REBUILD_WALLET verdict
        assertTrue("the verdict must not run the recreator", recreator.events.isEmpty())
        assertTrue(recreator.removedWalletIds.isEmpty())
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(0, source.clearSpvStorageCalls)
        assertEquals(1, source.startCalls) // no post-rebind restart
        assertTrue("no recovery marker without a recovery", markerWrites.isEmpty())
    }

    @Test
    fun probeParity_dashjMidReplay_neverHardResetsACorrectSdkView() = runBlocking {
        // The live 02:38–02:42 incident: after a restore-from-seed the SDK
        // discovered the full 12.08713251 DASH / 1044+ txs in ~3 minutes
        // while dashj was still replaying its chain download (balance
        // climbing from ~0, chain head far below the tip). The old rule
        // read this as "inflated for 3 synced probes" and hard-reset the
        // CORRECT SDK state; the caught-up gate must suppress that.
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 1_208_713_251 // the SDK view is CORRECT
            sdkTxs = 1044
            dashjBalances = 0L to 0L // dashj replay just started
            dashjTxs = 0
            dashjChainHead = 900_000 // replay position, tip is 1_511_575
        }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = syncedComplete

        repeat(3) { service.probeParity(walletIdHex) }
        // dashj replay progresses: balance partially discovered, still behind.
        source.dashjBalances = 500_000_000L to 500_000_000L
        source.dashjChainHead = 1_200_000
        repeat(3) { service.probeParity(walletIdHex) }
        assertEquals(0, source.clearL1RowsCalls) // NO hard reset — SDK state intact
        assertEquals(1, source.startCalls)

        // dashj finishes its replay and agrees with the SDK: parity verified.
        source.dashjBalances = 1_208_713_251L to 1_208_713_251L
        source.dashjTxs = 1044
        source.dashjChainHead = 1_511_574 // within tolerance of the tip
        service.probeParity(walletIdHex)
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(L1VerificationStatus.VERIFIED, service.verificationStatus.value)
    }

    @Test
    fun probeParity_persistentInflation_standsDownAsFailed_withoutEverRebuilding() = runBlocking {
        val source = inflatedSource()
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = syncedComplete
        repeat(3) { service.probeParity(walletIdHex) } // → the (advisory) rebuild verdict
        assertTrue(recreator.removedWalletIds.isEmpty())

        // The inflation persists: the decider's second acting verdict is
        // STAND_DOWN → FAILED. Still no wallet touched.
        repeat(6) { service.probeParity(walletIdHex) }
        assertTrue(recreator.removedWalletIds.isEmpty())
        assertEquals(L1VerificationStatus.FAILED, service.verificationStatus.value)
    }

    @Test
    fun probeParity_recentSelfSpendBroadcast_neverRebuilds_insideOrPastTheGraceWindow() = runBlocking {
        // Phase 5b wiring: SdkL1SendService calls noteSelfSpendBroadcast()
        // after a successful SDK L1 send. Inside the grace window the decider
        // suppresses the inflated streak (pinned by the decider unit tests);
        // past it the verdict fires — and is logged only, so the wallet is
        // never touched in either case.
        var now = 1_000_000L
        val source = inflatedSource()
        val recreator = FakeRecreator()
        val service = service(source, nowMs = { now }, recreator = recreator)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = syncedComplete

        service.noteSelfSpendBroadcast()
        repeat(5) {
            now += 60_000 // probe cadence, still inside the grace window
            service.probeParity(walletIdHex)
        }
        assertTrue(recreator.events.isEmpty())

        now += L1ShadowSyncService.SELF_SPEND_GRACE_MS + 1
        repeat(3) { service.probeParity(walletIdHex) }
        assertTrue(recreator.events.isEmpty())
        assertTrue(recreator.removedWalletIds.isEmpty())
    }

    @Test
    fun probeParity_neverResetsOnADeficitMismatch() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 50_000 // sdk BELOW dashj — a real scan-gap candidate
            dashjBalances = 100_000L to 100_000L
        }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = synced
        repeat(5) { service.probeParity(walletIdHex) }
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(0, source.clearSpvStorageCalls)
        assertEquals(1, source.startCalls)
    }

    @Test
    fun resetShadowState_isDirectlyCallable_andRequiresARunningShadow() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)

        assertFalse(service.resetShadowState()) // not running yet
        assertEquals(0, source.clearL1RowsCalls)

        assertTrue(service.startIfEnabled())
        assertTrue(service.resetShadowState()) // debug-broadcast / debug-screen entry point
        assertEquals(1, source.stopCalls)
        assertEquals(1, source.clearL1RowsCalls)
        assertEquals(0, source.clearSpvStorageCalls) // hard by default
        assertEquals(2, source.startCalls)
    }

    @Test
    fun resetShadowState_hard_deletesDataDirBeforeRowsBeforeRestart_andStampsTheMarker() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val markerWrites = mutableListOf<Long>()
        val service = service(source, nowMs = { 777_000L }, markerWrites = markerWrites)
        val spvDir = dataDir.resolve("spv")
        assertTrue(service.startIfEnabled())

        // Simulate the persisted Rust scan state a stopped-client
        // clearSpvStorage can never remove: header store + watermark files.
        spvDir.resolve("headers").mkdirs()
        spvDir.resolve("headers/block_headers.dat").writeText("stale header store")
        spvDir.resolve("metadata.dat").writeText("scan watermark")

        var dirExistedWhenRowsCleared: Boolean? = null
        source.onClearRows = { dirExistedWhenRowsCleared = spvDir.exists() }
        var dirExistedWhenRestarted: Boolean? = null
        var rowsClearedBeforeRestart = -1
        source.onStart = {
            dirExistedWhenRestarted = spvDir.exists()
            rowsClearedBeforeRestart = source.clearL1RowsCalls
        }

        assertTrue(service.resetShadowState(hard = true))
        assertEquals(1, source.stopCalls)
        // Sequencing: fs delete BEFORE the Room row delete...
        assertEquals(false, dirExistedWhenRowsCleared)
        // ...row delete BEFORE the restart, dir recreated for the restart.
        assertEquals(1, rowsClearedBeforeRestart)
        assertEquals(true, dirExistedWhenRestarted)
        assertTrue(spvDir.isDirectory) // fresh empty dir for the rescan
        assertNull(spvDir.resolve("metadata.dat").takeIf { it.exists() })
        assertEquals(0, source.clearSpvStorageCalls) // the broken SDK call is not used
        assertEquals(2, source.startCalls)
        assertEquals(listOf(777_000L), markerWrites) // reset marker persisted
    }

    @Test
    fun resetShadowState_soft_usesTheLegacySdkClearCall() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertTrue(service.resetShadowState(hard = false))
        assertEquals(1, source.clearSpvStorageCalls)
        assertEquals(1, source.clearL1RowsCalls)
        assertEquals(2, source.startCalls)
    }

    // ── Reset-aftermath deficit recovery (service-level) ──────────────

    /**
     * A SYNCED snapshot whose header AND filter scans report a reached
     * non-zero target — the live incident's "instant SYNCED from surviving
     * scan state" shape (headers=filters=1511575/1511575).
     */
    private val syncedComplete = SpvSyncProgressData(
        overallState = SpvSyncState.SYNCED,
        overallPercentage = 100.0,
        headers = sub(SpvSyncState.SYNCED, 1_511_575, 1_511_575),
        filterHeaders = sub(SpvSyncState.SYNCED, 1_511_575, 1_511_575),
        filters = sub(SpvSyncState.SYNCED, 1_511_575, 1_511_575),
        masternodes = sub(SpvSyncState.SYNCED, 1_511_575, 1_511_575)
    )

    /**
     * Emit a progress snapshot while the SYNCED-edge auto-probe is parked
     * (dashj side unavailable → the edge probe skips without publishing):
     * for tests that drive every DECIDER-feeding probe manually and count
     * the decision streak — the edge probe (a production feature, see
     * [L1ShadowSyncService.parityLoop]) would otherwise consume part of
     * it. Deterministic on the Unconfined scope: the skip completes
     * inside the assignment.
     */
    private fun FakeSource.emitWithoutEdgeProbe(snapshot: SpvSyncProgressData) {
        val saved = dashjBalances
        dashjBalances = null
        progressFlow.value = snapshot
        dashjBalances = saved
    }

    /** The stuck post-broken-reset state: SDK sees NOTHING, dashj holds funds. */
    private fun emptyDeficitSource() = FakeSource(boundWalletId = walletIdHex).apply {
        sdkConfirmed = 0
        sdkTxs = 0
        dashjBalances = 154_427_919L to 154_427_919L
        dashjTxs = 12
    }

    @Test
    fun probeParity_emptyDeficit_neverRebuilds_thenStandsDown() = runBlocking {
        val source = emptyDeficitSource()
        val recreator = FakeRecreator()
        val markerWrites = mutableListOf<Long>()
        // The stranded-scan state (empty deficit + complete scan) reaches the
        // same advisory REBUILD_WALLET verdict as the inflated path — logged,
        // never executed.
        val service = service(
            source, markerWrites = markerWrites, recreator = recreator
        )
        assertTrue(service.startIfEnabled())
        source.emitWithoutEdgeProbe(syncedComplete) // this test counts the streak manually

        repeat(3) { service.probeParity(walletIdHex) } // third consecutive → REBUILD_WALLET verdict
        assertTrue(recreator.events.isEmpty())
        assertTrue(recreator.removedWalletIds.isEmpty())
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(0, source.clearSpvStorageCalls)
        assertEquals(1, source.startCalls)
        assertTrue(markerWrites.isEmpty())

        // The deficit persists: STAND_DOWN → FAILED, still nothing touched.
        repeat(6) { service.probeParity(walletIdHex) }
        assertTrue(recreator.removedWalletIds.isEmpty())
        assertEquals(1, source.startCalls)
        assertEquals(L1VerificationStatus.FAILED, service.verificationStatus.value)
    }

    @Test
    fun probeParity_incompleteScanDeficit_isNotTreatedAsStrandedScan() = runBlocking {
        val source = emptyDeficitSource()
        val recreator = FakeRecreator()
        val service = service(source, lastResetMs = 900_000L, recreator = recreator)
        assertTrue(service.startIfEnabled())
        // SYNCED overall but WITHOUT provable header+filter completion
        // (no sub-progress blocks) — must not qualify.
        source.progressFlow.value = synced
        repeat(6) { service.probeParity(walletIdHex) }
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(1, source.startCalls)
        assertTrue(recreator.events.isEmpty())
    }

    // ── User-observable verification status ───────────────────────────

    @Test
    fun verificationStatus_scanningThenProbingThenVerified() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 100_000
            dashjBalances = 100_000L to 100_000L
        }
        val service = service(source)
        assertEquals(L1VerificationStatus.UNKNOWN, service.verificationStatus.value)

        assertTrue(service.startIfEnabled())
        source.progressFlow.value = syncing(headers = sub(SpvSyncState.SYNCING, 10, 100))
        assertEquals(L1VerificationStatus.SCANNING, service.verificationStatus.value)

        // Chain synced: parity still needs confirming. (The edge auto-probe
        // is parked — this test confirms parity with the manual probe below.)
        source.emitWithoutEdgeProbe(synced)
        assertEquals(L1VerificationStatus.PROBING, service.verificationStatus.value)

        // A synced probe matching on BOTH balance variants → VERIFIED…
        service.probeParity(walletIdHex)
        assertEquals(L1VerificationStatus.VERIFIED, service.verificationStatus.value)

        // …and later synced progress ticks must not downgrade it.
        source.progressFlow.value = SpvSyncProgressData(
            overallState = SpvSyncState.SYNCED,
            overallPercentage = 100.0,
            headers = null, filterHeaders = null, filters = null, masternodes = null
        )
        assertEquals(L1VerificationStatus.VERIFIED, service.verificationStatus.value)

        // A later mismatching synced probe closes the gate again → PROBING.
        source.sdkConfirmed = 50_000
        service.probeParity(walletIdHex)
        assertEquals(L1VerificationStatus.PROBING, service.verificationStatus.value)
    }

    @Test
    fun verificationStatus_mismatchSurvivingTheRebuild_isTerminalFailure() = runBlocking {
        val source = emptyDeficitSource()
        // First a rebuild (probe 3), then — the mismatch surviving it — a
        // stand-down (probe 6) → FAILED. (No recreator wired: the rebuild
        // self-heal is a no-op here, but the decider latch still advances to
        // the stand-down, which is the terminal-FAILED path under test.)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = syncedComplete
        repeat(6) { service.probeParity(walletIdHex) }
        assertEquals(L1VerificationStatus.FAILED, service.verificationStatus.value)

        // Terminal per process: even a later fully-matching probe (or a
        // progress tick) cannot clear it.
        source.sdkConfirmed = 154_427_919
        source.sdkTxs = 12
        service.probeParity(walletIdHex)
        assertEquals(L1VerificationStatus.FAILED, service.verificationStatus.value)
        source.progressFlow.value = SpvSyncProgressData.EMPTY
        assertEquals(L1VerificationStatus.FAILED, service.verificationStatus.value)
    }

    // ── Wallet re-creation recovery (orchestration; also debug-trigger) ─

    @Test
    fun recoverByRecreatingWallet_runsTheFullSequenceInOrder() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val markerWrites = mutableListOf<Long>()
        val service = service(
            source, nowMs = { 888_000L }, markerWrites = markerWrites, recreator = recreator
        )
        val spvDir = dataDir.resolve("spv")
        assertTrue(service.startIfEnabled())

        // Simulate surviving chain data; the WATERMARK itself lives in the
        // wallet's Room row (WalletEntity.syncedHeight) — destroyed by the
        // removeWallet step, which is the whole point of this recovery.
        spvDir.resolve("headers").mkdirs()
        spvDir.resolve("headers/block_headers.dat").writeText("chain data")

        // The restart must WAIT for the rebind: hold the bind job open.
        recreator.bindJob = kotlinx.coroutines.Job()

        var spvStoppedWhenRemoved = -1
        var dirExistedWhenRemoved: Boolean? = null
        recreator.onRemove = {
            spvStoppedWhenRemoved = source.stopCalls
            dirExistedWhenRemoved = spvDir.resolve("headers/block_headers.dat").exists()
        }
        var dirExistedAtBinderReset: Boolean? = null
        var markerStampedAtBinderReset: Int? = null
        recreator.onBinderReset = {
            dirExistedAtBinderReset = spvDir.exists()
            markerStampedAtBinderReset = markerWrites.size
        }

        assertTrue(service.recoverByRecreatingWallet())

        // 1. shadow SPV + shielded stopped BEFORE the destructive steps…
        //    (the stop, and the second one that confirms its teardown is through)
        assertEquals(2, spvStoppedWhenRemoved)
        assertEquals(
            listOf("stopShielded", "removeWallet", "resetBinderLatch", "rebind"),
            recreator.events
        )
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        // 2. …removeWallet ran with the dataDir still present, then the
        //    dataDir was deleted and the marker stamped BEFORE the binder
        //    latch cleared (so a rebind can never see half-torn-down state).
        assertEquals(true, dirExistedWhenRemoved)
        assertEquals(false, dirExistedAtBinderReset)
        assertEquals(1, markerStampedAtBinderReset)
        assertEquals(listOf(888_000L), markerWrites)
        // 3. the legacy row purge / SDK storage clear are NOT part of this
        //    path (the cascade already removed every row).
        assertEquals(0, source.clearL1RowsCalls)
        assertEquals(0, source.clearSpvStorageCalls)
        // 4. the shadow does NOT restart until the bind pass finishes…
        assertEquals(1, source.startCalls)
        assertEquals(ShadowSyncProgress.IDLE, service.progress.value)

        // 5. …and restarts fresh once it does.
        recreator.bindJob.complete()
        withTimeout(5_000) {
            while (source.startCalls < 2) delay(5)
        }
        assertEquals(2, source.startCalls)
    }

    @Test
    fun recoverByRecreatingWallet_dropsThePaidHistoryMarkerBeforeTheSdkWalletIsRemoved() = runBlocking {
        // PR #1608 review, round 12: the marker names the seed-derived wallet,
        // and the re-created SDK wallet has the same id. Kept, it would vouch
        // for the empty store that replaces the deleted one, and a payment made
        // before (outside the paid-address file) would look unpaid.
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        PaidContactAddressStore(paidFile).markPaidHistoryKnownNow(walletIdHex)
        val store = PaidContactAddressStore(paidFile)
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        var markerOnDiskWhenRemoved: Boolean? = null
        recreator.onRemove = {
            markerOnDiskWhenRemoved = PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex)
        }
        val service = service(source, recreator = recreator, contactPaidHistory = ContactPaidHistoryInvalidation.of { store })
        assertTrue(service.startIfEnabled())

        assertTrue(service.recoverByRecreatingWallet())

        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertEquals(false, markerOnDiskWhenRemoved)
        assertFalse(store.paidHistoryKnown(walletIdHex))
        // The re-created wallet (same id) is not vouched for after a restart either.
        assertFalse(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
    }

    @Test
    fun recoverByRecreatingWallet_refusesWhenThePaidHistoryMarkerCannotBeDropped() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator, contactPaidHistory = undroppablePaidHistory)

        assertFalse(service.recoverByRecreatingWallet())

        assertTrue(recreator.removedWalletIds.isEmpty())
        assertFalse(recreator.events.contains("rebind"))
    }

    @Test
    fun resetShadowState_dropsThePaidHistoryMarkerBeforeTheL1Rows_andRefusesWhenItCannot() = runBlocking {
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        PaidContactAddressStore(paidFile).markPaidHistoryKnownNow(walletIdHex)
        val store = PaidContactAddressStore(paidFile)
        var droppable = false
        val source = FakeSource(boundWalletId = walletIdHex)
        var markerOnDiskWhenRowsCleared: Boolean? = null
        source.onClearRows = {
            markerOnDiskWhenRowsCleared = PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex)
        }
        val service = service(
            source,
            contactPaidHistory = object : ContactPaidHistoryInvalidation {
                override suspend fun begin(walletIdHex: String) = droppable && store.beginHistoryInvalidation(walletIdHex)
                override suspend fun end(walletIdHex: String) = !droppable || store.endHistoryInvalidation(walletIdHex)
            }
        )
        assertTrue(service.startIfEnabled())

        assertFalse(service.resetShadowState(hard = true))
        assertEquals(0, source.clearL1RowsCalls)
        assertTrue(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))

        droppable = true
        assertTrue(service.resetShadowState(hard = true))
        assertEquals(1, source.clearL1RowsCalls)
        assertEquals(false, markerOnDiskWhenRowsCleared)
        assertFalse(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
    }

    /** A marker that cannot be dropped: every deletion is refused. */
    private val undroppablePaidHistory = object : ContactPaidHistoryInvalidation {
        override suspend fun begin(walletIdHex: String) = false
        override suspend fun end(walletIdHex: String) = false
    }

    /**
     * A contact lookup that STARTS now: reads the marker's generation, finds
     * the wallet processed through the tip (the old store is still there to
     * read) and records the marker. Whether it was recorded, and whether a
     * process exiting right after would find it on disk.
     */
    private fun lookupStartingNow(store: PaidContactAddressStore, paidFile: File): Pair<Boolean, Boolean> {
        val recorded = store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration())
        return recorded to PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex)
    }

    @Test
    fun resetShadowState_aLookupStartingAfterTheFirstDrop_cannotRecordTheMarker_untilTheRowsAreGone() = runBlocking {
        // PR #1608 review, round 14: a lookup that starts after the marker is
        // dropped but before the rows are deleted reads the old rows, still
        // through the tip. Recorded then, a process exit before the second
        // drop (or a failed one) leaves a marker vouching for empty rows.
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        PaidContactAddressStore(paidFile).markPaidHistoryKnownNow(walletIdHex)
        val store = PaidContactAddressStore(paidFile)
        val source = FakeSource(boundWalletId = walletIdHex)
        var duringDeletion: Pair<Boolean, Boolean>? = null
        source.onClearRows = { duringDeletion = lookupStartingNow(store, paidFile) }
        val service = service(source, contactPaidHistory = ContactPaidHistoryInvalidation.of { store })
        assertTrue(service.startIfEnabled())

        assertTrue(service.resetShadowState(hard = true))

        assertEquals("not recorded, nor on disk", false to false, duringDeletion)
        assertFalse(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
        // Once the reset is over, the rebuilt rows can be vouched for again.
        assertTrue(store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration()))
        assertTrue(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
    }

    @Test
    fun resetShadowState_thatFails_reopensTheMarker() = runBlocking {
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        val store = PaidContactAddressStore(paidFile)
        val source = FakeSource(boundWalletId = walletIdHex)
        source.onClearRows = { throw IllegalStateException("Room delete failed") }
        val service = service(source, contactPaidHistory = ContactPaidHistoryInvalidation.of { store })
        assertTrue(service.startIfEnabled())

        assertFalse(service.resetShadowState(hard = true))

        assertEquals(1, source.clearL1RowsCalls)
        assertTrue(store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration()))
        assertTrue(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
    }

    @Test
    fun recoverByRecreatingWallet_aLookupStartingAfterTheFirstDrop_cannotRecordTheMarker_untilTheWalletIsGone() =
        runBlocking {
            val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
            PaidContactAddressStore(paidFile).markPaidHistoryKnownNow(walletIdHex)
            val store = PaidContactAddressStore(paidFile)
            val source = FakeSource(boundWalletId = walletIdHex)
            val recreator = FakeRecreator()
            var beforeRemoval: Pair<Boolean, Boolean>? = null
            var beforeLatchReset: Pair<Boolean, Boolean>? = null
            recreator.onRemove = { beforeRemoval = lookupStartingNow(store, paidFile) }
            recreator.onBinderReset = { beforeLatchReset = lookupStartingNow(store, paidFile) }
            val service = service(
                source,
                recreator = recreator,
                contactPaidHistory = ContactPaidHistoryInvalidation.of { store }
            )
            assertTrue(service.startIfEnabled())

            assertTrue(service.recoverByRecreatingWallet())

            assertEquals("not recorded, nor on disk", false to false, beforeRemoval)
            assertEquals("the discovery latch is still set", false to false, beforeLatchReset)
            assertFalse(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
            assertTrue(store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration()))
        }

    @Test
    fun recoverByRecreatingWallet_thatFails_reopensTheMarker() = runBlocking {
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        val store = PaidContactAddressStore(paidFile)
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        recreator.onRemove = { throw IllegalStateException("native removeWallet failed") }
        val service = service(source, recreator = recreator, contactPaidHistory = ContactPaidHistoryInvalidation.of { store })
        assertTrue(service.startIfEnabled())

        assertFalse(service.recoverByRecreatingWallet())

        assertTrue(store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration()))
        assertTrue(PaidContactAddressStore(paidFile).paidHistoryKnown(walletIdHex))
    }

    @Test
    fun recoverByRecreatingWallet_refusedBecauseTheMarkerCannotBeDropped_reopensTheMarker() = runBlocking {
        // The store's own drop fails (unreadable file); the refusal must not
        // hold the marker closed for the rest of the process.
        val paidFile = dataDir.resolve(PaidContactAddressStore.FILE_NAME)
        val store = PaidContactAddressStore(paidFile)
        var failDrops = true
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(
            source,
            recreator = recreator,
            contactPaidHistory = object : ContactPaidHistoryInvalidation {
                override suspend fun begin(walletIdHex: String) =
                    store.beginHistoryInvalidation(walletIdHex) && !failDrops
                override suspend fun end(walletIdHex: String) = store.endHistoryInvalidation(walletIdHex)
            }
        )

        assertFalse(service.recoverByRecreatingWallet())
        assertTrue(recreator.removedWalletIds.isEmpty())

        failDrops = false
        assertTrue(store.markPaidHistoryKnown(walletIdHex, store.paidHistoryGeneration()))
    }

    @Test
    fun recoverByRecreatingWallet_worksWhenTheShadowIsNotRunning() = runBlocking {
        // The debug-broadcast case: shadow never started this process, but
        // the SDK holds a bound wallet — recovery still runs (the wallet id
        // comes from the source, and stop() is a no-op).
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)

        assertTrue(service.recoverByRecreatingWallet())
        assertEquals(
            listOf("stopShielded", "removeWallet", "resetBinderLatch", "rebind"),
            recreator.events
        )
        // Nothing was running to stop, but a teardown left by an earlier stop
        // is not visible from here: the one stop is the check for it.
        assertEquals(1, source.stopCalls)
        // Bind job is completed by default → restart attempt happens and
        // succeeds (the fake still reports a bound wallet).
        assertEquals(1, source.startCalls)
    }

    @Test
    fun recoverByRecreatingWallet_skipsWhenNoWalletIsBound() = runBlocking {
        val source = FakeSource(boundWalletId = null)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)

        assertFalse(service.recoverByRecreatingWallet())
        assertTrue(recreator.events.isEmpty())
        assertEquals(0, source.startCalls)
    }

    @Test
    fun recoverByRecreatingWallet_skipsWithoutARecreatorWired() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source) // recreator = null (test default)
        assertTrue(service.startIfEnabled())
        assertFalse(service.recoverByRecreatingWallet())
        assertEquals(0, source.stopCalls) // nothing torn down
    }

    @Test
    fun recoverByRecreatingWallet_refusesWhileTheSpvTeardownIsStillRunning() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator, spvTeardownRetryRounds = 2)
        assertTrue(service.startIfEnabled())
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        // The re-creation's own stop and every stop of its two rounds time out.
        source.trackTeardown(stopsThatTimeOut = 4)

        assertFalse(
            "nothing may be deleted under a teardown that is still running",
            service.recoverByRecreatingWallet()
        )
        assertFalse(recreator.events.contains("removeWallet"))
        assertTrue("the dataDir is untouched", spvDir.resolve("headers.dat").exists())

        // With the teardown through, the same re-runnable path succeeds.
        recreator.bindJob = kotlinx.coroutines.Job()
        assertTrue(service.recoverByRecreatingWallet())
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertFalse("the dataDir went with the wallet", spvDir.exists())
    }

    @Test
    fun recoverByRecreatingWallet_deletesOnlyAfterTheTeardownIsThrough() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())
        val spvDir = dataDir.resolve("spv")
        val stale = spvDir.resolve("headers.stale")
        var stops = 0
        source.onStop = {
            if (stops++ == 0) throw TeardownIncomplete("SPV teardown timed out; it is still tracked for a retry")
            // The old client's last persist lands before this stop sees its teardown through.
            spvDir.mkdirs()
            stale.writeText("written back by the old client")
        }
        recreator.bindJob = kotlinx.coroutines.Job() // no restart: the dataDir is inspected as the re-creation left it

        assertTrue(service.recoverByRecreatingWallet())

        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertFalse("what the old teardown wrote back went with the dataDir", stale.exists())
    }

    @Test
    fun clearForWalletWipe_waitsForTheSpvTeardown_beforeRemovingTheWallet() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator, spvTeardownRetryRounds = 1)
        assertTrue(service.startIfEnabled())
        var timedOut = 0
        var teardownThrough = false
        var removedWhilePending = false
        source.onStop = {
            if (timedOut < 5) {
                timedOut++
                throw TeardownIncomplete("SPV teardown timed out; it is still tracked for a retry")
            }
            teardownThrough = true
        }
        recreator.onRemove = { removedWhilePending = !teardownThrough }

        assertTrue(withTimeout(5_000) { service.clearForWalletWipe() })

        assertEquals("the wipe outwaits more stops than a start's rounds", 5, timedOut)
        assertFalse(removedWhilePending)
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
    }

    @Test
    fun clearForWalletWipe_leavesTheSdkWalletInPlace_whenTheTeardownOutlastsItsBudget() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator, spvTeardownWipeRetryRounds = 3)
        assertTrue(service.startIfEnabled())
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        source.onStop = { throw TeardownIncomplete("SPV teardown timed out; it is still tracked for a retry") }

        assertFalse("the caller must keep the wipe pending", withTimeout(5_000) { service.clearForWalletWipe() })

        assertEquals("the wipe's stop, the confirming one, and its three rounds", 5, source.stopCalls)
        assertEquals("nothing of the SDK wallet was touched", listOf("stopShielded"), recreator.events)
        assertTrue("the dataDir is untouched", spvDir.resolve("headers.dat").exists())
    }

    @Test
    fun clearForWalletWipe_leavesTheSdkWalletInPlace_whenTheStopFailsOutright() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        // What the SDK answers every stop with after a native panic.
        source.onStop = { throw IllegalStateException("SPV process restart required") }

        assertFalse("a failed stop confirms nothing", service.clearForWalletWipe())

        assertEquals("not retried: only a fresh process can stop it", 2, source.stopCalls)
        assertEquals(listOf("stopShielded"), recreator.events)
        assertTrue("the dataDir is untouched", spvDir.resolve("headers.dat").exists())

        // The next launch: a process whose client never started stops cleanly.
        source.onStop = {}
        assertTrue(service.clearForWalletWipe())
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertFalse(spvDir.exists())
    }

    @Test
    fun clearForWalletWipe_doesNotHoldTheWipe_whenItFailsBeforeTheStop() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        // A wipe resumed at launch: nothing is running, so the wallet is looked up.
        source.onBoundWalletId = { throw IllegalStateException("SDK database unavailable") }

        // Only an unconfirmed stop keeps the wipe pending; a relaunch would fail this lookup again.
        assertTrue(service.clearForWalletWipe())

        assertEquals(0, source.stopCalls)
        assertTrue(recreator.events.isEmpty())
    }

    @Test
    fun recoverByRecreatingWallet_refusesWhenTheStopFailsOutright() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())
        val spvDir = dataDir.resolve("spv").apply { mkdirs() }
        spvDir.resolve("headers.dat").writeText("chain data")
        source.onStop = { throw IllegalStateException("SPV process restart required") }

        assertFalse("a failed stop confirms nothing", service.recoverByRecreatingWallet())

        assertEquals("not retried", 2, source.stopCalls)
        assertFalse(recreator.events.contains("removeWallet"))
        assertTrue("the dataDir is untouched", spvDir.resolve("headers.dat").exists())
    }

    @Test
    fun clearForWalletWipe_stopsRemovesAndResetsTheBinder_butNEVERRebinds() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())
        val startsBefore = source.startCalls

        service.clearForWalletWipe()

        // Same destructive teardown as recovery, but the rebind must NOT run —
        // after a wipe there is no seed to bind until the next wallet's setup.
        assertEquals(
            listOf("stopShielded", "removeWallet", "resetBinderLatch"),
            recreator.events
        )
        assertEquals(listOf(walletIdHex), recreator.removedWalletIds)
        assertTrue(source.stopCalls > 0) // the shadow SPV was stopped
        assertEquals(startsBefore, source.startCalls) // and never restarted
    }

    @Test
    fun clearForWalletWipe_withNoWalletBound_skipsRemoveButStillResetsTheBinder() = runBlocking {
        val source = FakeSource(boundWalletId = null)
        val recreator = FakeRecreator()
        val service = service(source, recreator = recreator)

        service.clearForWalletWipe()

        // Nothing to remove, but the latch must still clear so the next wallet
        // binds fresh; still no rebind.
        assertEquals(listOf("stopShielded", "resetBinderLatch"), recreator.events)
        assertTrue(recreator.removedWalletIds.isEmpty())
        assertEquals(0, source.startCalls)
    }

    @Test
    fun clearForWalletWipe_swallowsARemoveFailure_andStillResetsTheBinder() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        recreator.onRemove = { throw IllegalStateException("native removeWallet failed") }
        val service = service(source, recreator = recreator)

        service.clearForWalletWipe()

        // A failing removal is contained — the binder latch still clears (a
        // partial clear that skipped the latch is exactly the resurrection bug).
        assertTrue(recreator.events.contains("resetBinderLatch"))
        assertEquals(0, source.startCalls)
    }

    @Test
    fun clearForWalletWipe_skipsWithoutARecreatorWired() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source) // recreator = null (test default)
        service.clearForWalletWipe() // must be a no-op, never throw
        assertEquals(0, source.stopCalls)
    }

    @Test
    fun recoverByRecreatingWallet_swallowsARemoveFailure_andSkipsTheRebind() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val recreator = FakeRecreator()
        recreator.onRemove = { throw IllegalStateException("native removeWallet failed") }
        val service = service(source, recreator = recreator)
        assertTrue(service.startIfEnabled())

        assertFalse(service.recoverByRecreatingWallet())
        // The teardown ran, but neither the binder latch nor the rebind may
        // fire against a wallet whose removal state is unknown.
        assertEquals(listOf("stopShielded", "removeWallet"), recreator.events)
        assertEquals("the stop, and the one confirming its teardown", 2, source.stopCalls)
        assertEquals(1, source.startCalls) // no restart launched
    }

    // ── SYNCED-edge probe (funding-gate freshness) ────────────────────

    @Test
    fun parityLoop_probesImmediatelyOnTheSyncedEdge_notAFullIntervalLater() = runBlocking {
        // The live gap: every dashj idle-cycle restarts the shadow, which
        // re-syncs in seconds — but the next 60s parity tick was up to a
        // minute away, and the funding gate (which requires a FRESH
        // report) stayed closed for the whole wait (measured 53s per
        // cycle, recurring).
        val source = FakeSource(boundWalletId = walletIdHex)
        var probes = 0
        source.onProbe = { probes++ }
        val service = service(source) // default 60s interval: no tick during the test
        assertTrue(service.startIfEnabled())
        val startupProbes = probes // the loop's immediate first probe

        source.progressFlow.value = synced // the edge into SYNCED
        withTimeout(5_000) {
            while (probes < startupProbes + 1) delay(5)
        }
        assertEquals(startupProbes + 1, probes)
        service.stop()
    }

    @Test
    fun parityLoop_syncedEdgeFlapping_firesAtMostOneProbePerEdge() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var probes = 0
        source.onProbe = { probes++ }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        val startupProbes = probes

        source.progressFlow.value = synced // edge 1
        source.progressFlow.value = syncing(filters = sub(SpvSyncState.SYNCING, 50, 100)) // leaves SYNCED
        source.progressFlow.value = synced // edge 2
        withTimeout(5_000) {
            while (probes < startupProbes + 1) delay(5)
        }
        delay(300) // let any over-delivery surface
        assertTrue("probes=$probes", probes <= startupProbes + 2)

        // No storm afterwards: the interval pacing is otherwise intact.
        val settled = probes
        delay(300)
        assertEquals(settled, probes)
        service.stop()
    }

    // ── Engine loop-lifecycle reporting ───────────────────────────────

    /**
     * MO-995: the outage this instruments was 5h28m, reconstructed by hand
     * from two timestamps 12,000 log lines apart. These are the shapes that
     * have to read correctly at a glance in a field log.
     */
    @Test
    fun humanDuration_readsAtAGlance() {
        assertEquals("0s", L1ShadowSyncService.humanDuration(0))
        assertEquals("47s", L1ShadowSyncService.humanDuration(47_000))
        assertEquals("3m12s", L1ShadowSyncService.humanDuration(192_000))
        // The field outage: 10:38:00 -> 16:06:27.
        assertEquals("5h28m", L1ShadowSyncService.humanDuration(19_707_000))
        // Sub-second rounds down rather than printing an empty string.
        assertEquals("0s", L1ShadowSyncService.humanDuration(999))
    }

    /**
     * The WARN threshold has to separate a ROUTINE idle-detector bounce from
     * an OUTAGE, because a WARN on every bounce is a WARN nobody reads. Pinned
     * against the three real teardowns in the MO-995 log: two bounces (~30s
     * and ~3min, both recovered) and one outage (5h28m, never recovered until
     * the process died).
     */
    @Test
    fun longEngineDowntimeThreshold_separatesARoutineBounceFromAnOutage() {
        val threshold = L1ShadowSyncService.LONG_ENGINE_DOWNTIME_MS
        // 07:35:00 -> 07:35:26 and 07:38:00 -> 07:38:03: routine, must stay INFO.
        assertTrue("a ~26s bounce must not warn", 26_000 < threshold)
        assertTrue("a ~3min bounce must not warn", 180_000 < threshold)
        // 10:38:00 -> 16:06:27: the outage, must warn.
        assertTrue("a 5h28m outage must warn", 19_707_000 >= threshold)
    }

    // ── Probe watchdog ────────────────────────────────────────────────

    @Test
    fun probeWatchdogDecider_restartsOnce_reportsExhaustionOnce_thenStaysSilent() {
        val decider = ProbeWatchdogDecider(stallThresholdMs = 100)
        // Fresh heartbeat: nothing to do.
        assertEquals(ProbeWatchdogDecider.Decision.NONE, decider.onCheck(nowMs = 50, lastHeartbeatMs = 0))
        // Stale heartbeat: restart, exactly once per process.
        assertEquals(ProbeWatchdogDecider.Decision.RESTART, decider.onCheck(nowMs = 150, lastHeartbeatMs = 0))
        // The restarted loop heartbeats again: healthy.
        assertEquals(ProbeWatchdogDecider.Decision.NONE, decider.onCheck(nowMs = 200, lastHeartbeatMs = 160))
        // It stalls AGAIN: the one restart is spent — exhausted (once)...
        assertEquals(ProbeWatchdogDecider.Decision.EXHAUSTED, decider.onCheck(nowMs = 400, lastHeartbeatMs = 160))
        // ...then silence.
        repeat(3) {
            assertEquals(ProbeWatchdogDecider.Decision.NONE, decider.onCheck(nowMs = 600, lastHeartbeatMs = 160))
        }
    }

    @Test
    fun watchdog_restartsAStuckProbeLoop() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        var hangProbes = true
        // The first probe hangs forever inside the source — the field
        // failure shape (loop alive but silent, or dead scope).
        source.onProbe = { if (hangProbes) awaitCancellation() }
        val service = service(
            source,
            nowMs = System::currentTimeMillis,
            parityIntervalMs = 20,
            watchdogIntervalMs = 10,
            probeStallThresholdMs = 80
        )
        assertTrue(service.startIfEnabled())
        assertNull(service.latestParity.value) // stuck inside the first probe

        hangProbes = false // the restarted loop's probes succeed
        withTimeout(5_000) {
            while (service.latestParity.value == null) delay(10)
        }
        // The watchdog cancelled the stuck loop and relaunched it exactly
        // once; the relaunched loop published a report.
        assertNotNull(service.latestParity.value)
        service.stop()
    }

    @Test
    fun outpointDiff_isLoggedOncePerDistinctMismatchState() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 50_000 // deficit → diff logging without auto-reset
            dashjBalances = 100_000L to 100_000L
            sdkUtxos = listOf(L1Utxo("aa".repeat(32), 0, 50_000))
            dashjUtxos = listOf(L1Utxo("bb".repeat(32), 0, 100_000))
        }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = synced

        repeat(3) { service.probeParity(walletIdHex) }
        assertEquals(1, source.sdkUtxoFetches) // same state → one diff dump

        source.sdkConfirmed = 60_000 // the mismatch changed shape → dump again
        service.probeParity(walletIdHex)
        assertEquals(2, source.sdkUtxoFetches)
    }

    @Test
    fun outpointDiff_notComputedPreSyncOrOnMatch() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 50_000
            dashjBalances = 100_000L to 100_000L
        }
        val service = service(source)
        assertTrue(service.startIfEnabled())

        service.probeParity(walletIdHex) // pre-sync mismatch: expected, no diff
        assertEquals(0, source.sdkUtxoFetches)

        // Balances match BEFORE the SYNCED edge, so the edge auto-probe is
        // a synced MATCH too — this test is about match/pre-sync probes
        // never computing the diff.
        source.sdkConfirmed = 100_000
        source.progressFlow.value = synced
        service.probeParity(walletIdHex) // synced MATCH: no diff
        assertEquals(0, source.sdkUtxoFetches)
    }

    @Test
    fun outpointDiff_retriesWhenDashjIsUnavailableForTheDiff() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 50_000
            dashjBalances = 100_000L to 100_000L
            dashjUtxos = null // balance probe works, UTXO listing does not (yet)
        }
        val service = service(source)
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = synced

        service.probeParity(walletIdHex)
        assertEquals(0, source.sdkUtxoFetches)

        source.dashjUtxos = emptyList() // becomes available → same state retried
        service.probeParity(walletIdHex)
        assertEquals(1, source.sdkUtxoFetches)
    }

    // ── Pure SPV-progress mapping ─────────────────────────────────────

    private fun sub(state: SpvSyncState, current: Long, target: Long) =
        SpvSubProgress(state = state, currentHeight = current, targetHeight = target, percentage = 0.0)

    private fun syncing(
        headers: SpvSubProgress? = sub(SpvSyncState.SYNCED, 100, 100),
        filterHeaders: SpvSubProgress? = sub(SpvSyncState.SYNCED, 100, 100),
        masternodes: SpvSubProgress? = sub(SpvSyncState.SYNCED, 100, 100),
        filters: SpvSubProgress? = sub(SpvSyncState.SYNCED, 100, 100)
    ) = SpvSyncProgressData(
        overallState = SpvSyncState.SYNCING,
        // The SDK's overall percentage is a 0..1 fraction (dash-spv
        // SyncProgress::percentage averages ProgressPercentage fractions).
        overallPercentage = 0.5,
        headers = headers,
        filterHeaders = filterHeaders,
        filters = filters,
        masternodes = masternodes
    )

    @Test
    fun toShadowSyncProgress_mapsOverallStates() {
        assertEquals(ShadowSyncPhase.IDLE, toShadowSyncProgress(SpvSyncProgressData.EMPTY).phase)

        val connecting = SpvSyncProgressData.EMPTY.copy(overallState = SpvSyncState.WAITING_FOR_CONNECTIONS)
        assertEquals(ShadowSyncPhase.CONNECTING, toShadowSyncProgress(connecting).phase)

        val synced = SpvSyncProgressData.EMPTY.copy(overallState = SpvSyncState.SYNCED)
        assertEquals(ShadowSyncPhase.SYNCED, toShadowSyncProgress(synced).phase)
        assertTrue(toShadowSyncProgress(synced).synced)

        val error = SpvSyncProgressData.EMPTY.copy(overallState = SpvSyncState.ERROR)
        assertEquals(ShadowSyncPhase.ERROR, toShadowSyncProgress(error).phase)
    }

    @Test
    fun toShadowSyncProgress_picksTheFirstPendingPipelineStage() {
        assertEquals(
            ShadowSyncPhase.HEADERS,
            toShadowSyncProgress(syncing(headers = sub(SpvSyncState.SYNCING, 10, 100))).phase
        )
        assertEquals(
            ShadowSyncPhase.FILTER_HEADERS,
            toShadowSyncProgress(syncing(filterHeaders = sub(SpvSyncState.SYNCING, 10, 100))).phase
        )
        assertEquals(
            ShadowSyncPhase.MASTERNODES,
            toShadowSyncProgress(syncing(masternodes = sub(SpvSyncState.WAIT_FOR_EVENTS, 0, 0))).phase
        )
        // Everything else synced → the filter scan is the bottleneck.
        assertEquals(
            ShadowSyncPhase.FILTERS,
            toShadowSyncProgress(syncing(filters = sub(SpvSyncState.SYNCING, 50, 100))).phase
        )
    }

    @Test
    fun toShadowSyncProgress_carriesHeightsAndPercent() {
        val mapped = toShadowSyncProgress(
            syncing(
                headers = sub(SpvSyncState.SYNCED, 200, 200),
                filters = sub(SpvSyncState.SYNCING, 50, 200)
            )
        )
        assertEquals(0.5, mapped.overallPercent, 0.0)
        assertEquals(200, mapped.headerHeight)
        assertEquals(200, mapped.headerTarget)
        assertEquals(50, mapped.filterHeight)
        assertEquals(200, mapped.filterTarget)
        // The line scales the 0..1 fraction ×100 (the field log's "0.7%" was
        // really 70%) and carries the committed wallet cursor.
        assertEquals(
            "L1Shadow phase=FILTERS 50.0% headers 200/200 filters 50/200 wallet 0",
            shadowProgressLine(mapped)
        )
        assertEquals(
            "L1Shadow phase=FILTERS 50.0% headers 200/200 filters 50/200 wallet 199",
            shadowProgressLine(mapped.copy(walletSyncedHeight = 199))
        )
    }

    // ── The committed-cursor drain predicate + its event parser ───────

    @Test
    fun scanCaughtUpToTip_ignoresThePipelineLag_whichIsExposedSeparately() {
        // 2026-09-21: the pipeline-lag veto LEFT this predicate (iOS never had
        // it, and in the §34 stall it pinned "syncing" on forever). It is still
        // computed, still exposed, and still applied — to the durable seed
        // only (L1SyncStatusService.sdkPipelineLagging → CutoverUiDataService).
        val filtersAtTip = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 1.0,
            headerHeight = 1_514_660, headerTarget = 1_514_660,
            filterHeight = 1_514_659, filterTarget = 1_514_660
        )
        assertTrue(filtersAtTip.scanCaughtUpToTip)
        assertFalse(filtersAtTip.blockPipelineLagging)
        // Cursor provably behind the tip: the LAG is still reported…
        val churning = filtersAtTip.copy(walletSyncedHeight = 1_200_000)
        assertTrue(churning.blockPipelineLagging)
        // …but no longer vetoes "caught up" for the display.
        assertTrue(churning.scanCaughtUpToTip)
        val drained = filtersAtTip.copy(walletSyncedHeight = 1_514_658)
        assertFalse(drained.blockPipelineLagging)
        assertTrue(drained.scanCaughtUpToTip)
    }

    // ── The iOS rule: aggregate >= 0.999 (plan §34 / SyncingActivityMonitor.swift) ──

    @Test
    fun aggregateCaughtUp_truthTable_onTheObservedNumbers() {
        // Each row is a REAL reading, with the SDK's three-phase mean it
        // produced (headers and filter headers at 100%, filters committed/target).
        fun p(committed: Long, target: Long, aggregate: Double) = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, aggregate,
            headerHeight = target, headerTarget = target,
            filterHeight = committed, filterTarget = target
        )
        // Samsung SM-S901U, 2026-09-21 13:00: the SDK-FINAL-BATCH stall, 2,167
        // short. (100 + 100 + 99.861) / 3 = 99.954% -> synced, as on iOS.
        assertTrue(p(1_555_999, 1_558_166, 0.99954).aggregateCaughtUp)
        // Joel's mainnet report: 3 blocks short for 49 minutes -> synced.
        assertTrue(p(2_540_968, 2_540_971, 0.9999994).aggregateCaughtUp)
        // Samsung 2026-09-19: 4,752 short. (100 + 100 + 99.695) / 3 = 99.898%
        // -> below the threshold, NOT synced. The rule still catches a real gap.
        assertFalse(p(1_552_170, 1_556_922, 0.99898).aggregateCaughtUp)
        // Exactly at the threshold counts (iOS uses >=).
        assertTrue(p(1_000, 1_000, 0.999).aggregateCaughtUp)
        // An all-zero snapshot can never pass, whatever the percent says.
        assertFalse(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 1.0, 0, 0, 0, 0).aggregateCaughtUp)
        assertFalse(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 1.0, 100, 100, 50, 0).aggregateCaughtUp)
    }

    @Test
    fun scanCaughtUpToTip_isTheUnionOfTheHeightRuleAndTheAggregateRule() {
        val stalled = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 0.99954,
            headerHeight = 1_558_166, headerTarget = 1_558_166,
            filterHeight = 1_555_999, filterTarget = 1_558_166
        )
        // Height rule alone says no (2,167 > SCAN_TIP_TOLERANCE_BLOCKS)…
        assertTrue(stalled.headerTarget - stalled.filterHeight > ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS)
        // …the aggregate says yes, so the union says caught up.
        assertTrue(stalled.scanCaughtUpToTip)
        // The height rule still works on its own when the aggregate is unknown
        // (0.0 — every fixture that predates the aggregate).
        assertTrue(stalled.copy(overallPercent = 0.0, filterHeight = 1_558_165).scanCaughtUpToTip)
        // And a genuine mid-scan fails both.
        assertFalse(stalled.copy(overallPercent = 0.7, filterHeight = 1_200_000).scanCaughtUpToTip)
        // The header chain must itself be at a known tip for either rule.
        assertFalse(stalled.copy(headerHeight = 1_558_000).scanCaughtUpToTip)
    }

    @Test
    fun shadowSyncPercent_claims100OnTheAggregateRule_andTheLabelFollows() {
        val stalled = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 0.99954,
            headerHeight = 1_558_166, headerTarget = 1_558_166,
            filterHeight = 1_555_999, filterTarget = 1_558_166
        )
        // The home header: 100%, not the 99% the combined-height math yields.
        assertEquals(100, shadowSyncPercent(stalled))
        // The debug label follows the same predicate.
        assertEquals("Kotlin 100%", kotlinSyncLabel(stalled.copy(phase = ShadowSyncPhase.SYNCED), L1VerificationStatus.PROBING))
        // Below the threshold the honest combined percent is shown, capped.
        assertEquals(99, shadowSyncPercent(stalled.copy(overallPercent = 0.99898, filterHeight = 1_552_170)))
    }

    // ── Replay memory telemetry (pure parts) ──────────────────────────

    @Test
    fun replayActive_holdsWhileSyncingOrPipelineLagging_dropsAtSettle() {
        val atTip = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 1.0,
            headerHeight = 1_514_660, headerTarget = 1_514_660,
            filterHeight = 1_514_659, filterTarget = 1_514_660
        )
        // Mid-scan: active. The aggregate must be realistic too — 314k blocks
        // short cannot read 100%, and since 2026-09-21 `overallPercent` is
        // load-bearing (the iOS rule); the fixture's 1.0 was inert before.
        assertTrue(atTip.copy(filterHeight = 1_200_000, overallPercent = 0.93).replayActive)
        // SDK-latched SYNCED but the block pipeline provably lags: STILL active
        // (the armed-replay shape the phase check alone would miss).
        assertTrue(
            atTip.copy(phase = ShadowSyncPhase.SYNCED, walletSyncedHeight = 1_200_000).replayActive
        )
        // Caught up (drain-aware): not active — telemetry stops at the same
        // instant the UI's "synced" settles.
        assertFalse(atTip.replayActive)
        assertFalse(atTip.copy(walletSyncedHeight = 1_514_659).replayActive)
        assertFalse(ShadowSyncProgress(ShadowSyncPhase.SYNCED, 1.0, 100, 100, 100, 100).replayActive)
    }

    @Test
    fun replayMemTelemetryLine_structuredAndGreppable_settledSuffixOnFinalLine() {
        val p = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 0.7,
            headerHeight = 2_137_000, headerTarget = 2_137_100,
            filterHeight = 1_800_000, filterTarget = 2_137_100,
            mnListHeight = 0, walletSyncedHeight = 1_790_000
        )
        assertEquals(
            "ReplayMemTelemetry phase=FILTERS nativeHeapAllocated=123456789 " +
                "nativeHeapSize=234567890 jvmUsed=50000000 jvmMax=536870912 " +
                "headers 2137000/2137100 filters 1800000 wallet 1790000",
            replayMemTelemetryLine(p, 123_456_789, 234_567_890, 50_000_000, 536_870_912)
        )
        assertEquals(
            "ReplayMemTelemetry phase=SYNCED nativeHeapAllocated=1 nativeHeapSize=2 " +
                "jvmUsed=3 jvmMax=4 headers 100/100 filters 100 wallet 100 SETTLED",
            replayMemTelemetryLine(
                ShadowSyncProgress(ShadowSyncPhase.SYNCED, 1.0, 100, 100, 100, 100, 0, 100),
                1, 2, 3, 4, settled = true
            )
        )
    }

    // ── WalletHistoryFacts (the startup first-use log line) ───────────

    @Test
    fun walletHistoryFactsLine_fullLine_isoDatesAndGreppableTag() {
        // 2016-08-19T21:54:32Z = 1471643672s; 2015-03-29T00:00:00Z = 1427587200s.
        assertEquals(
            "WalletHistoryFacts: oldestTx=2016-08-19T21:54:32Z height=522871 count=6284 " +
                "dashjEarliestKeyTime=2015-03-29T00:00:00Z",
            walletHistoryFactsLine(
                WalletHistoryFacts(
                    oldestTxTimeMs = 1_471_643_672_000L,
                    txCount = 6_284,
                    firstUseHeight = 522_871,
                    dashjEarliestKeyTimeSecs = 1_427_587_200L
                )
            )
        )
        // Unknown height / no dashj wallet: named unknowns, never zeros.
        assertEquals(
            "WalletHistoryFacts: oldestTx=2016-08-19T21:54:32Z height=unknown count=1 " +
                "dashjEarliestKeyTime=unknown",
            walletHistoryFactsLine(
                WalletHistoryFacts(
                    oldestTxTimeMs = 1_471_643_672_000L,
                    txCount = 1,
                    firstUseHeight = null,
                    dashjEarliestKeyTimeSecs = null
                )
            )
        )
    }

    @Test
    fun walletHistoryFactsLine_emptyDisplayDb_announcesTheSettleFollowUp() {
        assertEquals(
            "WalletHistoryFacts: displayDbEmpty count=0 " +
                "dashjEarliestKeyTime=2015-03-29T00:00:00Z (real line follows at first sync settle)",
            walletHistoryFactsLine(
                WalletHistoryFacts(
                    oldestTxTimeMs = null,
                    txCount = 0,
                    firstUseHeight = null,
                    dashjEarliestKeyTimeSecs = 1_427_587_200L
                )
            )
        )
    }

    // ── WalletBalanceFacts (the settle-edge balance snapshot) ─────────

    /** One flat per-account row in the SDK's accountBalances JSON shape. */
    private fun accountJson(
        typeTag: Int,
        confirmed: Long,
        unconfirmed: Long = 0,
        standardTag: Int = 0,
        index: Int = 0
    ): String =
        "{\"typeTag\":$typeTag,\"standardTag\":$standardTag,\"index\":$index," +
            "\"registrationIndex\":0,\"keyClass\":0," +
            "\"userIdentityId\":\"${"00".repeat(32)}\",\"friendIdentityId\":\"${"00".repeat(32)}\"," +
            "\"confirmed\":$confirmed,\"unconfirmed\":$unconfirmed,\"immature\":0,\"locked\":0," +
            "\"keysUsed\":35,\"keysTotal\":1000}"

    @Test
    fun parseAccountBalanceMap_aggregatesFamilies_handlesEmptyAndGarbage() {
        val json = "[" +
            accountJson(typeTag = 0, confirmed = 4_800_000_000L, unconfirmed = 86_000_000L) + "," +
            accountJson(typeTag = 1, confirmed = 5_400_000_000L) + "," +
            // Two contact-receiving accounts must AGGREGATE into one family.
            accountJson(typeTag = 12, confirmed = 30_000_000L, index = 0) + "," +
            accountJson(typeTag = 12, confirmed = 12_000_000L, index = 1) + "," +
            accountJson(typeTag = 13, confirmed = 69_998_912L) + "," +
            accountJson(typeTag = 0, confirmed = 7L, standardTag = 1) + // BIP32 variant
            "]"
        assertEquals(
            linkedMapOf(
                "bip44" to 4_886_000_000L,
                "coinjoin" to 5_400_000_000L,
                "dashpayReceiving" to 42_000_000L,
                "dashpayExternal" to 69_998_912L,
                "bip32" to 7L
            ),
            parseAccountBalanceMap(json)
        )
        // Empty wallet: an empty map (renders "{}"), not unavailable.
        assertEquals(emptyMap<String, Long>(), parseAccountBalanceMap("[]"))
        // Nothing parseable: null — the line prints "unavailable", never a guess.
        assertNull(parseAccountBalanceMap("not json at all"))
        assertNull(parseAccountBalanceMap("{\"noTypeTagHere\":1}"))
    }

    @Test
    fun walletBalanceFactsLine_fullLine_andUnavailableComponents() {
        assertEquals(
            "WalletBalanceFacts: total=4886000000 " +
                "accounts={bip44:4886000000, coinjoin:0} " +
                "confirmed=4800000000 unconfirmed=86000000 txCount=6284",
            walletBalanceFactsLine(
                WalletBalanceFacts(
                    totalDuffs = 4_886_000_000L,
                    confirmedDuffs = 4_800_000_000L,
                    unconfirmedDuffs = 86_000_000L,
                    accountFamilies = linkedMapOf("bip44" to 4_886_000_000L, "coinjoin" to 0L),
                    txCount = 6_284
                )
            )
        )
        // Every unreadable surface prints the literal `unavailable`.
        assertEquals(
            "WalletBalanceFacts: total=unavailable accounts=unavailable " +
                "confirmed=unavailable unconfirmed=unavailable txCount=unavailable",
            walletBalanceFactsLine(WalletBalanceFacts(null, null, null, null, null))
        )
    }

    @Test
    fun parseL1SyncHeightAdvanced_extractsTheCommittedHeight_ignoresOtherEvents() {
        assertEquals(
            1_514_321L,
            parseL1SyncHeightAdvanced(
                "SyncHeightAdvanced { wallet_id: WalletId([205, 205, 205]), height: 1514321 }"
            )
        )
        // BlockProcessed carries a height too, but a block's own height says
        // nothing about the batch being committed — must not feed the cursor.
        assertNull(
            parseL1SyncHeightAdvanced(
                "BlockProcessed { wallet_id: WalletId([205]), height: 1514321, chain_lock: None }"
            )
        )
        assertNull(parseL1SyncHeightAdvanced(detectedDebug()))
        assertNull(parseL1SyncHeightAdvanced("SyncHeightAdvanced { wallet_id: WalletId([1]) }"))
        assertNull(parseL1SyncHeightAdvanced("SyncHeightAdvanced { height: 0 }"))
    }

    // ── kotlinSyncLabel (home-screen debug indicator) ─────────────────

    @Test
    fun kotlinSyncLabel_idleHides_percentCombinesHeadersAndFilters_syncedIs100() {
        assertNull(kotlinSyncLabel(ShadowSyncProgress.IDLE, L1VerificationStatus.UNKNOWN))
        // Combined percent: (1260660 + 24000) / (1514660 + 1514660) = 42%.
        assertEquals(
            "Kotlin 42%",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.HEADERS, 0.3, 1_260_660, 1_514_660, 24_000, 1_514_660),
                L1VerificationStatus.SCANNING
            )
        )
        // The SDK's own overallPercent said 1.0% here — the label must combine the raw counts:
        // (1514660 + 1402000) / (1514660 + 1514660) = 96%.
        assertEquals(
            "Kotlin 96%",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.FILTERS, 1.0, 1_514_660, 1_514_660, 1_402_000, 1_514_660),
                L1VerificationStatus.SCANNING
            )
        )
        // Only SYNCED may claim 100% — a still-scanning phase at target caps at 99%.
        assertEquals(
            "Kotlin 99%",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.FILTERS, 1.0, 100, 100, 100, 100),
                L1VerificationStatus.SCANNING
            )
        )
        assertEquals(
            "Kotlin 100%",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 100, 100, 100, 100),
                L1VerificationStatus.PROBING
            )
        )
        assertEquals(
            "Kotlin 100% \u2713",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 100, 100, 100, 100),
                L1VerificationStatus.VERIFIED
            )
        )
        assertEquals(
            "Kotlin 100% (verification failed)",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 100, 100, 100, 100),
                L1VerificationStatus.FAILED
            )
        )
        // Unknown targets must not divide by zero.
        assertEquals(
            "Kotlin 0%",
            kotlinSyncLabel(
                ShadowSyncProgress(ShadowSyncPhase.FILTERS, 0.0, 0, 0, 0, 0),
                L1VerificationStatus.SCANNING
            )
        )
    }

    // ── The session's work, not the whole chain (Joel, 2026-09-25) ──────

    /**
     * The reference install's 2026-09-24 pass: the DashPay backfill rewound
     * the filter cursor to 2,167,092 under a 2,544,483 tip. Over the whole
     * chain that read 95.1% at the start and crept to 99.9% over three hours;
     * over the session's own work it starts at 0 and 99.1 / 99.9 mean what
     * they say.
     */
    @Test
    fun shadowSyncPercent_measuresTheSessionsWork_notTheWholeChain() {
        val tip = 2_544_483L
        val floor = 2_167_092L
        fun at(filters: Long) = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 0.0, tip, tip, filters, tip,
            sessionHeaderStart = tip, sessionFilterStart = floor
        )
        assertEquals(0, shadowSyncPermille(at(floor)))
        assertEquals(0, shadowSyncPercent(at(floor)))
        // Half the 377,391 filters of work: 2,355,787.
        assertEquals(500, shadowSyncPermille(at(floor + 188_696)))
        assertEquals(50, shadowSyncPercent(at(floor + 188_696)))
        // 99.1% of the work done — the tenths are the figure the header shows.
        assertEquals(991, shadowSyncPermille(at(floor + 374_000)))
        assertEquals(99, shadowSyncPercent(at(floor + 374_000)))
        // Three short of the tip: inside the caught-up tolerance? No (2 blocks) — 99.9, not 100.
        assertEquals(999, shadowSyncPermille(at(tip - 3)))
        assertEquals(99, shadowSyncPercent(at(tip - 3)))
        // Within tolerance: caught up, and only then 100.
        assertEquals(1000, shadowSyncPermille(at(tip - 2)))
        assertEquals(100, shadowSyncPercent(at(tip - 2)))

        // The 27,000-block re-walk every launch pays (§38.2): 0 → 100 over
        // the re-walk, instead of 99 the whole way.
        val reWalk = ShadowSyncProgress(
            ShadowSyncPhase.FILTERS, 0.0, 1_558_891, 1_558_891, 1_545_000, 1_558_891,
            sessionHeaderStart = 1_558_891, sessionFilterStart = 1_532_171
        )
        assertEquals(480, shadowSyncPermille(reWalk))
        // Whole-chain reading of the same snapshot, for the record.
        assertEquals(995, shadowSyncPermille(reWalk.copy(sessionHeaderStart = 0, sessionFilterStart = 0)))

        // No floor recorded (a fresh restore, an old snapshot): the whole-chain ratio, as before.
        assertEquals(750, shadowSyncPermille(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 0.5, 100, 100, 50, 100)))
        // A floor above the cursor (a rewind the floor has not caught up with yet) cannot go negative.
        assertEquals(0, shadowSyncPermille(at(floor).copy(sessionFilterStart = floor + 10_000)))
    }

    @Test
    fun progressFeed_anchorsTheSessionAtTheLowestCursorSeen_andEveryStopResetsIt() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        val tip = 2_544_483L
        fun filtersAt(h: Long) = syncing(
            headers = sub(SpvSyncState.SYNCED, tip, tip),
            filters = sub(SpvSyncState.SYNCING, h, tip)
        )

        // First snapshot reads the wallet's stored height…
        source.progressFlow.value = filtersAt(2_277_092)
        withTimeout(5_000) { while (service.progress.value.filterHeight != 2_277_092L) delay(5) }
        assertEquals(2_277_092L, service.progress.value.sessionFilterStart)
        assertEquals(tip, service.progress.value.sessionHeaderStart)
        // …then the backfill rewinds the cursor below it: the floor follows.
        source.progressFlow.value = filtersAt(2_167_092)
        withTimeout(5_000) { while (service.progress.value.filterHeight != 2_167_092L) delay(5) }
        assertEquals(2_167_092L, service.progress.value.sessionFilterStart)
        assertEquals(0, shadowSyncPermille(service.progress.value))
        // Progress is measured from the floor, not from 0.
        source.progressFlow.value = filtersAt(2_355_788)
        withTimeout(5_000) { while (service.progress.value.filterHeight != 2_355_788L) delay(5) }
        assertEquals(2_167_092L, service.progress.value.sessionFilterStart)
        assertEquals(500, shadowSyncPermille(service.progress.value))

        // A stop ends the session; the next one measures its own work.
        service.stop()
        assertEquals(0L, service.progress.value.sessionFilterStart)
        source.progressFlow.value = SpvSyncProgressData.EMPTY // a stopped engine reports nothing
        assertTrue(service.startIfEnabled())
        source.progressFlow.value = filtersAt(2_400_000)
        withTimeout(5_000) { while (service.progress.value.sessionFilterStart != 2_400_000L) delay(5) }
        assertEquals(tip, service.progress.value.sessionHeaderStart)
        service.stop()
    }

    // ── shadowSyncPercent (post-cutover home "Syncing N%" source) ─────

    @Test
    fun shadowSyncPercent_idleAndConnectingAreZero_scanningCombinesAndCapsAt99_syncedIs100() {
        // Idle/connecting: 0% (nothing to show yet).
        assertEquals(0, shadowSyncPercent(ShadowSyncProgress.IDLE))
        assertEquals(0, shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.CONNECTING, 0.0, 0, 0, 0, 0)))
        // Same combined header+filter metric as kotlinSyncLabel:
        // (1260660 + 24000) / (1514660 + 1514660) = 42%.
        assertEquals(
            42,
            shadowSyncPercent(
                ShadowSyncProgress(ShadowSyncPhase.HEADERS, 0.3, 1_260_660, 1_514_660, 24_000, 1_514_660)
            )
        )
        // A still-scanning phase claims 100% once the filter scan has caught
        // up to the header tip within tolerance (scanCaughtUpToTip) — the
        // live-shadow never-latches-SYNCED case: header at target and filters
        // at the tip read as done even though the phase is still FILTERS.
        assertEquals(
            100,
            shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 1.0, 100, 100, 100, 100))
        )
        // But a genuine mid-scan (headers at the tip, filters only halfway)
        // is NOT caught up, so it reports the honest combined percent below
        // 100: (100 + 50) / (100 + 100) = 75%.
        assertEquals(
            75,
            shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 0.5, 100, 100, 50, 100))
        )
        assertEquals(
            100,
            shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.SYNCED, 100.0, 100, 100, 100, 100))
        )
        // Unknown targets must not divide by zero.
        assertEquals(0, shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.FILTERS, 0.0, 0, 0, 0, 0)))
        // Error phase reads as 0 (nothing trustworthy to show).
        assertEquals(0, shadowSyncPercent(ShadowSyncProgress(ShadowSyncPhase.ERROR, 0.0, 100, 100, 100, 100)))
    }

    // ── parseL1TxEvent (the engine wallet-event Debug-string parser) ──

    /** Display-order txid of the RECORD (the one the parser must pick). */
    private val recordTxid = "00".repeat(31) + "ab"

    /** A DIFFERENT txid appearing as OutPoint noise inside the record's Transaction. */
    private val inputTxid = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

    /** Realistic `WalletEvent::TransactionDetected` Debug string (mempool incoming). */
    private fun detectedDebug(
        context: String = "Mempool",
        direction: String = "Incoming",
        netAmount: Long = 1_000_000L,
        fee: String = "None"
    ): String =
        "TransactionDetected { wallet_id: WalletId([205, 205, 205]), record: TransactionRecord { " +
            "transaction: Transaction { version: 2, lock_time: 0, input: [TxIn { " +
            "previous_output: OutPoint { txid: 0x$inputTxid, vout: 1 }, " +
            "script_sig: Script(OP_DUP OP_HASH160), sequence: 4294967295, " +
            "witness: Witness { content: [], witness_elements: 0, indices_start: 0 } }], " +
            "output: [TxOut { value: 1000000, script_pubkey: Script(OP_DUP OP_HASH160) }], " +
            "special_transaction_payload: None }, " +
            "txid: 0x$recordTxid, " +
            "account_type: Standard { index: 0, standard_account_type: BIP44 }, " +
            "context: $context, transaction_type: Standard, direction: $direction, " +
            "input_details: [], " +
            "output_details: [OutputDetail { index: 0, role: Received, address: Some(Address..), value: 1000000 }], " +
            "net_amount: $netAmount, fee: $fee, label: \"\" }, " +
            "balance: WalletCoreBalance { confirmed: 0, unconfirmed: 1000000, immature: 0, locked: 0 }, " +
            "account_balances: {}, addresses_derived: [] }"

    /** Realistic `WalletEvent::TransactionInstantLocked` Debug string. */
    private fun instantLockedDebug(): String =
        "TransactionInstantLocked { wallet_id: WalletId([205, 205, 205]), " +
            "txid: 0x$recordTxid, " +
            "instant_lock: InstantLock { version: 1, " +
            "inputs: [OutPoint { txid: 0x$inputTxid, vout: 1 }], " +
            "txid: 0x$recordTxid, cyclehash: 0x${"11".repeat(32)}, signature: [1, 2, 3] }, " +
            "balance: WalletCoreBalance { confirmed: 0, unconfirmed: 1000000, immature: 0, locked: 0 }, " +
            "account_balances: {} }"

    @Test
    fun parseTxEvent_detectedMempoolIncoming() {
        val event = parseL1TxEvent(detectedDebug())
        assertEquals(
            L1TxEvent.Detected(
                txidHex = recordTxid,
                netAmountDuffs = 1_000_000L,
                feeDuffs = null,
                contextCode = 0,
                directionCode = 0
            ),
            event
        )
    }

    @Test
    fun parseTxEvent_recordTxidNotConfusedWithInputOutpointTxid() {
        val detected = parseL1TxEvent(detectedDebug()) as L1TxEvent.Detected
        assertEquals(recordTxid, detected.txidHex)
        assertFalse(detected.txidHex == inputTxid)
    }

    @Test
    fun parseTxEvent_detectedInstantSendFirstOutgoingWithFee() {
        // A record born with an IS lock: context is InstantSend(InstantLock { … }),
        // whose inner txids must not confuse any anchor.
        val debug = detectedDebug(
            context = "InstantSend(InstantLock { version: 1, inputs: [OutPoint { txid: 0x$inputTxid, " +
                "vout: 0 }], txid: 0x$recordTxid, cyclehash: 0x${"22".repeat(32)}, signature: [9] })",
            direction = "Outgoing",
            netAmount = -1_000_146L,
            fee = "Some(146)"
        )
        assertEquals(
            L1TxEvent.Detected(
                txidHex = recordTxid,
                netAmountDuffs = -1_000_146L,
                feeDuffs = 146L,
                contextCode = 1,
                directionCode = 1
            ),
            parseL1TxEvent(debug)
        )
    }

    @Test
    fun parseTxEvent_instantLocked() {
        assertEquals(L1TxEvent.InstantLocked(recordTxid), parseL1TxEvent(instantLockedDebug()))
    }

    @Test
    fun parseTxEvent_otherEventKindsAndGarbageAreNull() {
        // Block/height/chainlock events flow through the same string channel
        // and must be ignored — even though BlockProcessed CONTAINS records
        // whose fields would match the anchors.
        assertNull(
            parseL1TxEvent(
                "BlockProcessed { wallet_id: WalletId([1]), height: 1200000, chain_lock: None, " +
                    "inserted: [TransactionRecord { txid: 0x$recordTxid, account_type: Standard { " +
                    "index: 0 }, context: InBlock(BlockInfo { height: 1200000 }), direction: Incoming, " +
                    "net_amount: 5, fee: None, label: \"\" }], updated: [], matured: [], " +
                    "balance: WalletCoreBalance { confirmed: 5 }, account_balances: {}, addresses_derived: [] }"
            )
        )
        assertNull(parseL1TxEvent("SyncHeightAdvanced { wallet_id: WalletId([1]), height: 1200001 }"))
        assertNull(parseL1TxEvent("ChainLockProcessed { wallet_id: WalletId([1]) }"))
        assertNull(parseL1TxEvent("not an event at all"))
        // A Detected string missing a required field degrades to null, not a wrong row.
        assertNull(parseL1TxEvent("TransactionDetected { wallet_id: WalletId([1]), record: broken }"))
    }

    // ── The wallet-event tap (start/stop lifecycle + parse-and-forward) ──

    @Test
    fun eventTap_forwardsParsedTxEventsWhileRunning_andStopsWithService() = runBlocking {
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())

        val received = mutableListOf<L1TxEvent>()
        val collector = scope.launch { service.txEvents.collect { received += it } }
        try {
            source.eventStrings.emit(detectedDebug())
            source.eventStrings.emit("SyncHeightAdvanced { wallet_id: WalletId([1]), height: 7 }")
            source.eventStrings.emit(instantLockedDebug())

            assertEquals(2, received.size)
            assertTrue(received[0] is L1TxEvent.Detected)
            assertEquals(L1TxEvent.InstantLocked(recordTxid), received[1])

            // stop() cancels the tap: later engine events no longer surface.
            service.stop()
            assertEquals(0, source.eventStrings.subscriptionCount.value)
        } finally {
            collector.cancel()
        }
    }

    // ── parseL1ChainLockHeight (the SDK's chainlock-height feed) ──────

    /** Realistic `WalletEvent::ChainLockProcessed` Debug string. */
    private fun chainLockProcessedDebug(height: Int): String =
        "ChainLockProcessed { wallet_id: WalletId([205, 205, 205]), " +
            "chain_lock: ChainLock { block_height: $height, " +
            "block_hash: 0x${"aa".repeat(32)}, signature: BLSSignature([1, 2, 3]) }, " +
            "locked_transactions: {Standard { index: 0, standard_account_type: BIP44 }: " +
            "[0x$recordTxid]} }"

    /** Realistic `WalletEvent::BlockProcessed` Debug string (chainlocked or not). */
    private fun blockProcessedDebug(height: Int, chainLockHeight: Int?): String {
        val chainLock = chainLockHeight?.let {
            "Some(ChainLock { block_height: $it, block_hash: 0x${"bb".repeat(32)}, " +
                "signature: BLSSignature([1, 2, 3]) })"
        } ?: "None"
        return "BlockProcessed { wallet_id: WalletId([205, 205, 205]), height: $height, " +
            "chain_lock: $chainLock, inserted: [], updated: [], matured: [], " +
            "balance: WalletCoreBalance { confirmed: 0, unconfirmed: 0, immature: 0, locked: 0 }, " +
            "account_balances: {}, addresses_derived: [] }"
    }

    @Test
    fun parseChainLockHeight_readsBothCarryingEventVariants() {
        assertEquals(1_514_600, parseL1ChainLockHeight(chainLockProcessedDebug(1_514_600)))
        assertEquals(
            1_514_601,
            parseL1ChainLockHeight(blockProcessedDebug(height = 1_514_602, chainLockHeight = 1_514_601))
        )
    }

    @Test
    fun parseChainLockHeight_nullForEventsCarryingNoChainlock() {
        // A block with no chainlock, a tx event (whose OWN block height is a
        // `BlockInfo { height: .. }`, deliberately NOT `block_height`), and
        // noise must all read as "no chainlock knowledge" — never as a height.
        assertNull(parseL1ChainLockHeight(blockProcessedDebug(height = 1_514_602, chainLockHeight = null)))
        assertNull(parseL1ChainLockHeight(detectedDebug(context = "InChainLockedBlock")))
        assertNull(parseL1ChainLockHeight(instantLockedDebug()))
        assertNull(parseL1ChainLockHeight("SyncHeightAdvanced { wallet_id: WalletId([1]), height: 1200001 }"))
        assertNull(parseL1ChainLockHeight("not an event at all"))
    }

    @Test
    fun chainLockHeight_advancesMonotonicallyFromTheEventTap() = runBlocking {
        // FIX-pin: post-cutover dashj's chainLockHandler never runs, so
        // BlockchainState.chainlockHeight froze (0 on a fresh restore) and
        // ChainLockedCoinSelector permanently took its depth fallback. The
        // engine's own chainlock events are the replacement feed.
        val source = FakeSource(boundWalletId = walletIdHex)
        val service = service(source)
        assertTrue(service.startIfEnabled())
        assertEquals(0, service.chainLockHeight.value)

        source.eventStrings.emit(chainLockProcessedDebug(1_514_600))
        assertEquals(1_514_600, service.chainLockHeight.value)

        // Out-of-order / replayed events must never lower it.
        source.eventStrings.emit(chainLockProcessedDebug(1_514_500))
        assertEquals(1_514_600, service.chainLockHeight.value)

        source.eventStrings.emit(blockProcessedDebug(height = 1_514_602, chainLockHeight = 1_514_601))
        assertEquals(1_514_601, service.chainLockHeight.value)
        service.stop()
    }

    // ── parityProbePolicy (when parity means anything at all) ─────────

    @Test
    fun parityPolicy_dualRunAllowsEverything() {
        val policy = parityProbePolicy(cutoverCommitted = false, dashjDiagnosticEnabled = false)
        assertTrue(policy.probe)
        assertTrue(policy.driveVerification)
        assertTrue(policy.allowSelfHeal)
    }

    @Test
    fun parityPolicy_committedWithDiagnosticProbesButCannotAct() {
        val policy = parityProbePolicy(cutoverCommitted = true, dashjDiagnosticEnabled = true)
        assertTrue("the tester un-held dashj, so the comparison is real", policy.probe)
        assertFalse("a catching-up backup must not move the user-facing verdict", policy.driveVerification)
        assertFalse("…nor destroy the authoritative SDK ledger", policy.allowSelfHeal)
    }

    @Test
    fun parityPolicy_committedWithoutDiagnosticDoesNotProbe() {
        val policy = parityProbePolicy(cutoverCommitted = true, dashjDiagnosticEnabled = false)
        assertFalse("dashj is HELD — its frozen balance guarantees MISMATCH", policy.probe)
        assertFalse(policy.driveVerification)
        assertFalse(policy.allowSelfHeal)
    }

    @Test
    fun postCutover_heldDashj_doesNotProbeAndDoesNotPinVerificationAtProbing() = runBlocking {
        // FIX-pin: with dashj held its balance is frozen at the cutover
        // snapshot, so the first receive after the flip made every probe a
        // MISMATCH → verificationStatus stuck at PROBING → the shielded
        // screen's "Almost done" toast forever.
        var probes = 0
        val source = FakeSource(boundWalletId = walletIdHex).apply {
            sdkConfirmed = 100_000
            // The frozen dashj snapshot: it never saw the receive.
            dashjBalances = 0L to 0L
            onProbe = { probes++ }
        }
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        assertTrue(service.startIfEnabled())

        // Re-drive the progress monitor until the parity loop's first
        // (immediate) iteration has resolved the policy — there is no other
        // observable edge to await on.
        withTimeout(5_000) {
            while (service.verificationStatus.value != L1VerificationStatus.VERIFIED) {
                source.progressFlow.value = SpvSyncProgressData.EMPTY
                source.progressFlow.value = synced
                delay(10)
            }
        }

        assertEquals(
            "no meaningful comparison exists, so the chain state IS the verdict",
            L1VerificationStatus.VERIFIED,
            service.verificationStatus.value
        )
        assertEquals("the probe must not run against a frozen engine", 0, probes)
        service.stop()
    }

    // ── Transaction-level parity breakdown (service-level) ────────────

    private val sharedTxid = Sha256Hash.wrap("11".repeat(32))
    private val dashjOnlyTxid = Sha256Hash.wrap("22".repeat(32))

    private fun breakdownSource() = FakeSource(boundWalletId = walletIdHex).apply {
        // The SDK has processed every block through dashj's last block seen.
        walletSyncedHeight = 1_000
        sdkTxidHeights = mapOf(sharedTxid to SdkTxFacts(900, null))
        dashjFacts = DashjBreakdownFacts(
            lastBlockSeenHeight = 1_000,
            txs = listOf(DashjTxFacts(sharedTxid, 900), DashjTxFacts(dashjOnlyTxid, 950, netDuffs = -5))
        )
    }

    /** Re-drive SYNCED edges (each pings the parity loop) until [done] or the timeout. */
    private suspend fun FakeSource.driveSyncedEdgesUntil(done: () -> Boolean) {
        withTimeout(5_000) {
            while (!done()) {
                progressFlow.value = SpvSyncProgressData.EMPTY
                progressFlow.value = synced
                delay(10)
            }
        }
    }

    /** Start [service] and wait until its progress monitor has mapped a caught-up snapshot. */
    private suspend fun L1ShadowSyncService.startSynced(source: FakeSource) {
        assertTrue(startIfEnabled())
        source.progressFlow.value = synced
        withTimeout(5_000) {
            while (!progress.value.synced) delay(10)
        }
    }

    private val previouslyStored = StoredParityBreakdown(walletIdHex, 500L, "ParityBreakdown from an earlier run")

    /**
     * Equality on what the breakdown FILE can carry. `findings` is in-memory
     * only — a breakdown restored after a restart has none — so comparing a
     * freshly computed result against a round-tripped one must ignore it.
     * These assertions are about WHICH breakdown is kept, not about findings.
     */
    private fun assertSameStored(
        message: String? = null,
        expected: StoredParityBreakdown?,
        actual: StoredParityBreakdown?
    ) {
        val e = expected?.copy(findings = null)
        val a = actual?.copy(findings = null)
        if (message != null) assertEquals(message, e, a) else assertEquals(e, a)
    }

    private fun storeWithPreviousResult() =
        ParityBreakdownStore(dataDir.resolve("breakdown.txt")).also { it.save(previouslyStored) }

    @Test
    fun heldDashj_noBackgroundRun_butAReportComputesAFreshBreakdown() = runBlocking {
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = ParityBreakdownStore(file)
        )
        service.startSynced(source)
        // Probe-loop ticks while dashj is held: no background run any more.
        repeat(5) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(0, source.breakdownDashjCalls)

        val report = service.parityBreakdownForReport()
        assertTrue(report.applicable)
        assertNull(report.notRefreshedReason)
        val fresh = checkNotNull(report.stored)
        assertTrue(fresh.text, fresh.text.startsWith("ParityBreakdown "))
        assertTrue(fresh.text, fresh.text.contains("trigger=report dashjLastBlockSeenHeight=1000"))
        assertTrue(fresh.text, fresh.text.contains("| shared=1"))
        assertTrue(fresh.text, fresh.text.contains("moves-money=1 net=-5"))
        assertEquals(1, source.breakdownDashjCalls)
        // Kept for a later report to fall back on.
        assertSameStored(expected = fresh, actual = ParityBreakdownStore(file).load())
        assertSameStored(expected = fresh, actual = service.latestParityBreakdown(walletIdHex))
        service.stop()
    }

    @Test
    fun ledgerRebuild_discardsTheFindings_theStoredBreakdown_andTheHourlyCadence() = runBlocking {
        // A clean sheet describes the ledger that the reset is about to
        // delete. Carrying it across the rebuild let the diagnostic publish
        // MATCH for a freshly rebuilt ledger nothing had yet compared.
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = ParityBreakdownStore(file)
        )
        service.startSynced(source)

        assertNotNull(service.parityBreakdownForReport().stored)
        assertNotNull("the run publishes findings", service.latestBreakdownFindings.value)
        assertTrue(file.exists())

        assertTrue(service.resetShadowState(hard = true))

        assertNull("findings must not survive the rebuild", service.latestBreakdownFindings.value)
        assertNull(service.latestParityBreakdown(walletIdHex))
        assertNull("the stored breakdown describes the deleted ledger", ParityBreakdownStore(file).load())
        // The cadence was reset too: once the restarted sync is caught up a
        // fresh breakdown may run at once, instead of leaving the verdict
        // unestablished for the rest of the hour.
        source.driveSyncedEdgesUntil { service.progress.value.synced }
        val after = service.parityBreakdownForReport()
        assertNotNull(after.notRefreshedReason ?: "", after.stored)
        assertEquals(2, source.breakdownDashjCalls)
        service.stop()
    }

    @Test
    fun aBreakdownRequestedMidReset_isRefused_andCannotPublishTheDeletedLedger() = runBlocking {
        // The discard fenced the runs that existed, but the reset still had to
        // stop SPV before deleting the rows, and the shadow read as running and
        // caught up meanwhile. A report in that gap started a run under the new
        // epoch that read the OLD ledger; finishing after the deletion it
        // passed every check — clean findings for rows that were gone, and the
        // hourly slot spent on them.
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true,
            breakdownStore = ParityBreakdownStore(file)
        )
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null } // the probe took the hour
        val runsBefore = source.breakdownDashjCalls

        // The reset parks in stopSpv: past its discard, before the rows go.
        val inStop = CompletableDeferred<Unit>()
        val stopGate = CompletableDeferred<Unit>()
        source.onStop = {
            inStop.complete(Unit)
            stopGate.await()
        }
        // A run that got in would have read the old ledger; hold it until the rows are gone.
        val runGate = CompletableDeferred<Unit>()
        source.onDashjBreakdownFacts = { runGate.await() }
        val reset = scope.async { service.resetShadowState(hard = true) }
        withTimeout(5_000) { inStop.await() }
        assertTrue("the reset is waiting with the old ledger still in place", service.progress.value.synced)

        val report = withTimeout(5_000) { service.parityBreakdownForReport(timeoutMs = 100) }

        stopGate.complete(Unit)
        assertTrue(withTimeout(5_000) { reset.await() })
        assertEquals(1, source.clearL1RowsCalls)
        source.onStop = {}
        runGate.complete(Unit) // a run admitted mid-reset would finish now, after the deletion
        delay(100)

        assertNull("nothing may publish the deleted ledger", service.latestBreakdownFindings.value)
        assertNull("nor store it", ParityBreakdownStore(file).load())
        assertEquals("no run may start mid-reset", runsBefore, source.breakdownDashjCalls)
        assertEquals(ReportParityBreakdown(null, PARITY_BREAKDOWN_LEDGER_REBUILD), report)

        // Reopened, with the hour still free: once the restarted sync is caught
        // up the probe recomputes at once and its findings are published.
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls > runsBefore }
        withTimeout(5_000) { while (service.latestBreakdownFindings.value == null) delay(10) }
        service.stop()
    }

    @Test
    fun aFailedReset_reopensTheBreakdown() = runBlocking {
        // The refusal lasts for the reset, not for the process: a reset that
        // throws partway must not leave every later report "reset in progress".
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        source.onClearRows = { throw IllegalStateException("row delete failed") }

        assertFalse(service.resetShadowState(hard = true))

        source.onClearRows = {}
        source.driveSyncedEdgesUntil { service.progress.value.synced }
        val after = service.parityBreakdownForReport()
        assertNull(after.notRefreshedReason, after.notRefreshedReason)
        assertNotNull(after.stored)
        service.stop()
    }

    @Test
    fun aNewTransaction_expiresTheFindings_butKeepsTheStoredBreakdown() = runBlocking {
        // The findings described a history that did not contain this
        // transaction, so they cannot establish parity for the one that does.
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = ParityBreakdownStore(file)
        )
        service.startSynced(source)
        val computed = checkNotNull(service.parityBreakdownForReport().stored)
        assertNotNull(service.latestBreakdownFindings.value)
        withTimeout(5_000) { while (source.eventStrings.subscriptionCount.value == 0) delay(10) }

        source.eventStrings.emit(detectedDebug())

        withTimeout(5_000) { while (service.latestBreakdownFindings.value != null) delay(10) }
        // The stored text is a timestamped account of the moment it was
        // computed and still belongs in a support report; only the verdict's
        // input went.
        assertSameStored(expected = computed, actual = ParityBreakdownStore(file).load())
        assertSameStored(expected = computed, actual = service.latestParityBreakdown(walletIdHex))
        // And a run against the new state restores them.
        assertNotNull(service.parityBreakdownForReport().stored)
        assertNotNull(service.latestBreakdownFindings.value)
        service.stop()
    }

    /** A non-transaction event: once its emit returns, every event before it has been handled. */
    private suspend fun FakeSource.awaitEventsHandled() {
        eventStrings.emit("SyncHeightAdvanced { wallet_id: WalletId([205]), height: 1000 }")
    }

    private suspend fun FakeSource.awaitEventTap() {
        withTimeout(5_000) { while (eventStrings.subscriptionCount.value == 0) delay(10) }
    }

    @Test
    fun aTransactionDuringTheFirstRun_publishesNoFindings_andDoesNotTakeTheHour() = runBlocking {
        // The first run of the process: nothing completed yet, so there was
        // nothing to expire, and the old early return let the run that had
        // already read its inputs publish a clean sheet for a history that
        // never contained the new transaction.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val gate = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        val source = breakdownSource().apply {
            onDashjBreakdownFacts = {
                inside.complete(Unit)
                gate.await()
            }
        }
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { inside.isCompleted } // the first run has read the SDK side

        source.eventStrings.emit(detectedDebug())
        source.awaitEventsHandled()
        gate.complete(Unit)

        withTimeout(5_000) { while (service.latestParityBreakdown(walletIdHex) == null) delay(10) }
        delay(50) // let the run's completion (cadence update) finish too
        assertNull("a run that predates the transaction must not publish", service.latestBreakdownFindings.value)
        assertNotNull("its text is still kept for reports", service.latestParityBreakdown(walletIdHex))

        // It did not take the hour either: once the settle window is over the
        // probe recomputes, and that run's findings are published.
        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 2 }
        withTimeout(5_000) { while (service.latestBreakdownFindings.value == null) delay(10) }
        service.stop()
    }

    @Test
    fun aTransactionDuringALaterRun_cannotBringTheCleanSheetBack() = runBlocking {
        // A completed run took the hour; a second one (for a report) reads its
        // inputs, a transaction arrives and expires the findings, and then the
        // second run finishes. It must neither republish findings for the old
        // history nor re-arm the hourly slot the event released.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(1, source.breakdownDashjCalls)

        val gate = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        source.onDashjBreakdownFacts = {
            inside.complete(Unit)
            gate.await()
        }
        val report = scope.async { service.parityBreakdownForReport(timeoutMs = 5_000) }
        withTimeout(5_000) { inside.await() }

        source.eventStrings.emit(detectedDebug())
        source.awaitEventsHandled()
        assertNull(service.latestBreakdownFindings.value)

        gate.complete(Unit)
        val result = withTimeout(5_000) { report.await() }
        assertNull(result.notRefreshedReason)
        val stored = checkNotNull(result.stored) { "the report still gets the run's text" }
        assertSameStored(expected = stored, actual = service.latestParityBreakdown(walletIdHex))
        delay(50) // let the run's completion (cadence update) finish too
        assertNull("the stale run must not publish", service.latestBreakdownFindings.value)

        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 3 }
        withTimeout(5_000) { while (service.latestBreakdownFindings.value == null) delay(10) }
        service.stop()
    }

    @Test
    fun aBurstOfTransactions_extendsTheSettleWindowToTheLastOne() = runBlocking {
        // One CoinJoin round is a burst of events. Each one moves the window,
        // so the recompute runs once, after the burst, not partway through it.
        val t0 = 1_000_000L
        val clock = java.util.concurrent.atomic.AtomicLong(t0)
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        val settle = L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS

        source.eventStrings.emit(detectedDebug())
        source.awaitEventsHandled()
        assertNull(service.latestBreakdownFindings.value)

        // The second event finds nothing left to expire, but still moves the window.
        clock.set(t0 + settle - 10_000)
        source.eventStrings.emit(detectedDebug())
        source.awaitEventsHandled()

        clock.set(t0 + settle + 10_000) // past the first event's window, inside the second's
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("no recompute while the burst's window is open", 1, source.breakdownDashjCalls)

        clock.set(t0 + 2 * settle) // past the second event's window
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 2 }
        service.stop()
    }

    /** A `TransactionRecord` Debug string as it appears in a `BlockProcessed` list. */
    private fun blockRecord(height: Int): String =
        "TransactionRecord { txid: 0x$recordTxid, account_type: Standard { index: 0, " +
            "standard_account_type: BIP44 }, context: InBlock(BlockInfo { height: $height }), " +
            "direction: Incoming, net_amount: 1000000, fee: None, label: \"\" }"

    /** `WalletEvent::BlockProcessed` that stores and/or confirms the record. */
    private fun blockProcessedWithRecords(
        inserted: Boolean = false,
        updated: Boolean = false,
        matured: Boolean = false,
        height: Int = 1_200_000
    ): String {
        fun list(present: Boolean) = if (present) "[${blockRecord(height)}]" else "[]"
        return "BlockProcessed { wallet_id: WalletId([205, 205, 205]), height: $height, " +
            "chain_lock: None, inserted: ${list(inserted)}, updated: ${list(updated)}, " +
            "matured: ${list(matured)}, " +
            "balance: WalletCoreBalance { confirmed: 1000000, unconfirmed: 0, immature: 0, locked: 0 }, " +
            "account_balances: {}, addresses_derived: [] }"
    }

    @Test
    fun eventChangesTxHistory_onlyWhenABlockStoresOrConfirmsARecord() {
        assertTrue(l1EventChangesTxHistory(blockProcessedWithRecords(inserted = true)))
        assertTrue(l1EventChangesTxHistory(blockProcessedWithRecords(updated = true)))
        assertTrue(l1EventChangesTxHistory(blockProcessedWithRecords(inserted = true, updated = true)))
        // Pretty-printed `{:#?}` lists.
        assertTrue(
            l1EventChangesTxHistory(
                "BlockProcessed {\n    inserted: [],\n    updated: [\n        TransactionRecord {\n" +
                    "            txid: 0x$recordTxid,\n        },\n    ],\n    matured: [],\n}"
            )
        )
        assertFalse(
            l1EventChangesTxHistory("BlockProcessed {\n    inserted: [],\n    updated: [],\n}")
        )
        // Most blocks carry nothing for the wallet; chainlocked or not, they change nothing.
        assertFalse(l1EventChangesTxHistory(blockProcessedDebug(height = 1_200_000, chainLockHeight = null)))
        assertFalse(
            l1EventChangesTxHistory(blockProcessedDebug(height = 1_200_000, chainLockHeight = 1_200_000))
        )
        // A maturing coinbase changes neither membership nor a net value.
        assertFalse(l1EventChangesTxHistory(blockProcessedWithRecords(matured = true)))
        // A format whose lists cannot be found must cost a recompute, not keep a stale verdict.
        assertTrue(l1EventChangesTxHistory("BlockProcessed { wallet_id: WalletId([1]), height: 7 }"))
        // Other variants belong to other feeds.
        assertFalse(l1EventChangesTxHistory(detectedDebug()))
        assertFalse(l1EventChangesTxHistory(instantLockedDebug()))
        assertFalse(l1EventChangesTxHistory("SyncHeightAdvanced { wallet_id: WalletId([1]), height: 7 }"))
        assertFalse(l1EventChangesTxHistory(chainLockProcessedDebug(1_200_000)))
        assertFalse(l1EventChangesTxHistory("not an event at all"))
    }

    /** `WalletEvent::TransactionsSwept` Debug string removing [count] records. */
    private fun transactionsSweptDebug(count: Int): String {
        val txids = (0 until count).joinToString(", ") { "0x" + "%064x".format(it + 1) }
        return "TransactionsSwept { wallet_id: WalletId([205, 205, 205]), txids: [$txids], " +
            "superseded_by: 0x$recordTxid, winner_mined_height: Some(1200000), " +
            "released_outpoints: [OutPoint { txid: 0x$inputTxid, vout: 1 }], " +
            "balance: WalletCoreBalance { confirmed: 1000000, unconfirmed: 0, immature: 0, locked: 0 }, " +
            "account_balances: {} }"
    }

    @Test
    fun eventChangesTxHistory_whenASweepRemovesRecords() {
        assertTrue(l1EventChangesTxHistory(transactionsSweptDebug(1)))
        assertTrue(l1EventChangesTxHistory(transactionsSweptDebug(3)))
        assertTrue(
            l1EventChangesTxHistory(
                "TransactionsSwept {\n    wallet_id: WalletId([1]),\n    txids: [\n        0x$recordTxid,\n    ],\n}"
            )
        )
        // A sweep that removed nothing changes nothing.
        assertFalse(l1EventChangesTxHistory(transactionsSweptDebug(0)))
        // A format whose list cannot be found must cost a recompute.
        assertTrue(l1EventChangesTxHistory("TransactionsSwept { wallet_id: WalletId([1]) }"))
        // The sweep is not an instant-receive event either.
        assertNull(parseL1TxEvent(transactionsSweptDebug(1)))
    }

    /**
     * Review, PR #1605: a confirmation arrives as `BlockProcessed`, which the
     * instant-receive parser drops. A breakdown that ran while a shared tx was
     * unconfirmed on both sides left it out of the value comparison; once a
     * block confirms it, that clean sheet no longer covers the history — and a
     * run that read its inputs before the block must not publish either. The
     * same holds for a `TransactionsSwept` that removed records.
     */
    private fun assertAnEventStopsTheFindings(historyEvent: String) {
        var forwarded: List<L1TxEvent> = emptyList()
        assertAHistoryChangeStopsTheFindings(
            change = { source, _ ->
                source.eventStrings.emit(historyEvent)
                source.awaitEventsHandled()
            },
            forwardedEvents = { forwarded = it }
        )
        assertTrue("the instant-receive feed is unchanged", forwarded.isEmpty())
    }

    /**
     * The shared shape of [assertAnEventStopsTheFindings]: a completed run's
     * findings are expired by [change], a run that read its inputs before it
     * does not publish, and a run after the settle window does. The engine
     * events forwarded meanwhile go to [forwardedEvents].
     */
    private fun assertAHistoryChangeStopsTheFindings(
        change: suspend (FakeSource, L1ShadowSyncService) -> Unit,
        forwardedEvents: (List<L1TxEvent>) -> Unit = {}
    ): Unit = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        val forwarded = mutableListOf<L1TxEvent>()
        val collector = scope.launch { service.txEvents.collect { forwarded += it } }
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(1, source.breakdownDashjCalls)

        val gate = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        source.onDashjBreakdownFacts = {
            inside.complete(Unit)
            gate.await()
        }
        val report = scope.async { service.parityBreakdownForReport(timeoutMs = 5_000) }
        withTimeout(5_000) { inside.await() }

        change(source, service)
        assertNull("the change expires the findings", service.latestBreakdownFindings.value)
        forwardedEvents(forwarded.toList())

        gate.complete(Unit)
        val result = withTimeout(5_000) { report.await() }
        assertNotNull("the report still gets the run's text", result.stored)
        delay(50) // let the run's completion (cadence update) finish too
        assertNull("a run that read its inputs before the change must not publish", service.latestBreakdownFindings.value)

        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 3 }
        withTimeout(5_000) { while (service.latestBreakdownFindings.value == null) delay(10) }
        collector.cancel()
        service.stop()
    }

    @Test
    fun aBlockThatStoresATransaction_expiresTheFindings_andFencesARunInFlight() {
        assertAnEventStopsTheFindings(blockProcessedWithRecords(inserted = true))
    }

    @Test
    fun aBlockThatConfirmsATransaction_expiresTheFindings_andFencesARunInFlight() {
        assertAnEventStopsTheFindings(blockProcessedWithRecords(updated = true))
    }

    @Test
    fun aSweepThatRemovesATransaction_expiresTheFindings_andFencesARunInFlight() {
        assertAnEventStopsTheFindings(transactionsSweptDebug(1))
    }

    /**
     * Review, PR #1605: the store walker's reattribution write-back rewrites
     * stored nets — the exact column the breakdown compares — without any
     * engine event. A run that read the wrong net before the repair must
     * neither keep its findings nor publish them.
     */
    @Test
    fun aRepairThatChangesAStoredNet_expiresTheFindings_andFencesARunInFlight() {
        assertAHistoryChangeStopsTheFindings(change = { _, service -> service.storedNetsRepaired(1) })
    }

    @Test
    fun aRepairAfterACompletedBreakdown_expiresTheFindings_andReleasesTheHour() = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true,
            breakdownStore = ParityBreakdownStore(file)
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(1, source.breakdownDashjCalls)
        val computed = checkNotNull(service.latestParityBreakdown(walletIdHex))

        service.storedNetsRepaired(2)

        assertNull("the findings read the nets before the repair", service.latestBreakdownFindings.value)
        // The text stays a true account of the moment it was computed.
        assertSameStored(expected = computed, actual = service.latestParityBreakdown(walletIdHex))
        // Not inside the settle window…
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(1, source.breakdownDashjCalls)
        // …but the hour is released: past the window the probe recomputes.
        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 2 }
        withTimeout(5_000) { while (service.latestBreakdownFindings.value == null) delay(10) }
        service.stop()
    }

    @Test
    fun aRepairThatChangedNothing_leavesTheFindings() = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        val findings = service.latestBreakdownFindings.value

        service.storedNetsRepaired(0)

        assertSame(findings, service.latestBreakdownFindings.value)
        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("the hour is still taken", 1, source.breakdownDashjCalls)
        assertSame(findings, service.latestBreakdownFindings.value)
        service.stop()
    }

    @Test
    fun aBlockWithNoWalletTransactions_orAnEmptySweep_leavesTheFindings() = runBlocking {
        // The engine emits one BlockProcessed per block; expiring on each would
        // keep parity from ever being established.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = breakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        val findings = service.latestBreakdownFindings.value

        source.eventStrings.emit(blockProcessedDebug(height = 1_200_000, chainLockHeight = null))
        source.eventStrings.emit(blockProcessedDebug(height = 1_200_001, chainLockHeight = 1_200_001))
        source.eventStrings.emit(blockProcessedWithRecords(matured = true, height = 1_200_002))
        source.eventStrings.emit(transactionsSweptDebug(0))
        source.awaitEventsHandled()

        assertSame(findings, service.latestBreakdownFindings.value)
        // Nor did they release the hour: no recompute on the next edges.
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(1, source.breakdownDashjCalls)
        assertSame(findings, service.latestBreakdownFindings.value)
        service.stop()
    }

    @Test
    fun walletRecreation_discardsTheFindingsToo() = runBlocking {
        val file = dataDir.resolve("breakdown.txt")
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            recreator = FakeRecreator(),
            breakdownStore = ParityBreakdownStore(file)
        )
        service.startSynced(source)
        assertNotNull(service.parityBreakdownForReport().stored)
        assertNotNull(service.latestBreakdownFindings.value)

        assertTrue(service.recoverByRecreatingWallet())

        assertNull(service.latestBreakdownFindings.value)
        assertNull(ParityBreakdownStore(file).load())
        service.stop()
    }

    @Test
    fun report_sdkNotSynced_fallsBackToTheStoredResultWithTheReason() = runBlocking {
        val source = breakdownSource()
        source.progressFlow.value = syncing(headers = sub(SpvSyncState.SYNCING, 10, 100))
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = storeWithPreviousResult()
        )
        assertTrue(service.startIfEnabled())

        val report = service.parityBreakdownForReport()
        assertEquals(ReportParityBreakdown(previouslyStored, "SDK not synced"), report)
        assertEquals(0, source.breakdownDashjCalls)
        service.stop()

        // Nothing stored and the shadow not running: none, with the reason.
        val fresh = service(FakeSource(), cutoverState = CutoverState.CUT_OVER.name)
        assertEquals(ReportParityBreakdown(null, "SDK sync not running"), fresh.parityBreakdownForReport())
    }

    @Test
    fun report_timeout_fallsBack_andTheRunFinishesInTheBackground() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val source = breakdownSource().apply { onDashjBreakdownFacts = { gate.await() } }
        val store = storeWithPreviousResult()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, breakdownStore = store)
        service.startSynced(source)

        val report = service.parityBreakdownForReport(timeoutMs = 50)
        assertEquals(ReportParityBreakdown(previouslyStored, "timed out after 0s"), report)

        // A second report while it is still running joins the same run.
        service.parityBreakdownForReport(timeoutMs = 20)
        assertEquals(1, source.breakdownDashjCalls)

        // The timed-out run was not cancelled: it completes, logs and stores.
        gate.complete(Unit)
        withTimeout(5_000) {
            while (store.load() == previouslyStored) delay(10)
        }
        val finished = checkNotNull(store.load())
        assertTrue(finished.text, finished.text.contains("trigger=report"))
        assertSameStored(expected = finished, actual = service.latestParityBreakdown(walletIdHex))
        service.stop()
    }

    @Test
    fun report_failedRun_fallsBackWithTheReason() = runBlocking {
        val source = breakdownSource().apply { onDashjBreakdownFacts = { throw IllegalStateException("boom") } }
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = storeWithPreviousResult()
        )
        service.startSynced(source)
        assertEquals(
            ReportParityBreakdown(previouslyStored, "failed (IllegalStateException)"),
            service.parityBreakdownForReport()
        )
        service.stop()
    }

    @Test
    fun diagnosticProbe_runsTheParityBreakdownWithTheProbeTrigger() = runBlocking {
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(1L) // the probe will not start one until dashj is up
        source.driveSyncedEdgesUntil { service.latestParityBreakdown(walletIdHex) != null }
        val text = checkNotNull(service.latestParityBreakdown(walletIdHex)).text
        assertTrue(text, text.contains("trigger=probe"))
        service.stop()
    }

    @Test
    fun diagnosticProbe_waitsForDashj_andAnUnusableRunDoesNotSpendTheHour() = runBlocking {
        // D-27TA-01, found on build 33. The probe gated only on the SDK being
        // caught up, so with dashj still downloading it ran, produced findings
        // the verdict rejects for being older than dashj's catch-up moment, and
        // recorded the run against the hourly cadence anyway. The readout then
        // said "full parity not established" for up to an hour after it was —
        // 49 and 52 minutes, measured on two wallets.
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())

        // dashj behind: the probe ticks and the breakdown does NOT start.
        repeat(5) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("a run now could never become the verdict", 0, source.breakdownDashjCalls)

        // dashj catches up at a moment LATER than anything this run can compute
        // (nowMs is fixed at 1_000_000), so every result is unusable. The slot
        // must stay free: a run that lost the race must not lock out the next.
        service.dashjCaughtUp(2_000_000L)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 1 }
        val afterFirst = source.breakdownDashjCalls
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls > afterFirst }
        service.stop()
    }

    @Test
    fun diagnosticProbe_aUsableRunDoesTakeTheHour() = runBlocking {
        // The other half: once the result IS one the verdict can accept, the
        // hourly cadence must hold, or the fix would turn a wasted slot into a
        // breakdown on every probe tick.
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(1L) // well before the fixed 1_000_000 clock
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 1 }

        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("the hour is spent, so no second run", 1, source.breakdownDashjCalls)
        service.stop()
    }

    @Test
    fun dashjFallingBehindAndCatchingUpAgain_releasesTheHourlySlot() = runBlocking {
        // The other side of D-27TA-01. A good run takes the hour; dashj then
        // falls behind and catches up again with a NEWER stamp, which makes the
        // verdict reject those findings — and without releasing the slot no
        // replacement may run for the rest of the hour, so the readout holds at
        // "full parity not established" exactly as before the fix.
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 1 }
        repeat(5) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("the hour is spent", 1, source.breakdownDashjCalls)

        // dashj drops out and comes back later than anything already computed.
        service.dashjCaughtUp(null)
        service.dashjCaughtUp(500_000L)

        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 2 }
        service.stop()
    }

    @Test
    fun aStampThatDoesNotMoveForward_keepsTheHourlySlot() = runBlocking {
        // The guard on the other side: re-announcing the SAME moment, or an
        // older one, must not hand out a free run — that would turn every
        // progress callback into a breakdown.
        val source = breakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(500_000L)
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls >= 1 }

        service.dashjCaughtUp(500_000L) // same moment: a no-op
        service.dashjCaughtUp(400_000L) // older: must not release the slot either
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals("no second run", 1, source.breakdownDashjCalls)
        service.stop()
    }

    @Test
    fun noBreakdown_beforeTheCutoverWithTheDiagnosticOff() = runBlocking {
        val source = breakdownSource()
        // Pre-cutover, diagnostic off: the probe runs, the breakdown does not —
        // neither in the background nor for a report.
        val service = service(source, breakdownStore = storeWithPreviousResult())
        service.startSynced(source)
        repeat(5) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(ReportParityBreakdown.NOT_APPLICABLE, service.parityBreakdownForReport())
        assertEquals(0, source.breakdownDashjCalls)
        service.stop()
    }

    @Test
    fun report_beforeTheCutoverWithTheDiagnosticOn_computesAFreshBreakdown() = runBlocking {
        val source = breakdownSource()
        val service = service(source, dashjDiagnostic = true)
        service.startSynced(source)
        val report = service.parityBreakdownForReport()
        assertNull(report.notRefreshedReason)
        assertTrue(checkNotNull(report.stored).text.contains("ParityBreakdown "))
        service.stop()
    }

    @Test
    fun parityBreakdown_unavailableSide_isSkippedAndBackedOff() = runBlocking {
        val source = breakdownSource().apply { dashjFacts = null }
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, dashjDiagnostic = true)
        assertTrue(service.startIfEnabled())
        service.dashjCaughtUp(1L) // the probe will not start a run until dashj is up
        source.driveSyncedEdgesUntil { source.breakdownDashjCalls > 0 }
        repeat(5) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        // One attempt, then the retry back-off (the test clock stands still).
        assertEquals(1, source.breakdownDashjCalls)
        assertNull(service.latestParityBreakdown(walletIdHex))
        service.stop()
    }

    // ── Review fixes (#1601) ──────────────────────────────────────────

    @Test
    fun report_sdkStillProcessingTransactions_fallsBack_andKeepsTheStoredResult() = runBlocking {
        // Caught up on the filter scan (synced), but the committed wallet
        // height trails dashj's last block seen: transactions below it may
        // still be on their way into the store.
        val source = breakdownSource().apply { walletSyncedHeight = 990 }
        val store = storeWithPreviousResult()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, breakdownStore = store)
        service.startSynced(source)

        val reason = "SDK still processing transactions (wallet height 990 < dashj 1000)"
        assertEquals(ReportParityBreakdown(previouslyStored, reason), service.parityBreakdownForReport())
        assertSameStored("the incomplete comparison must not replace the stored result", previouslyStored, store.load())
        assertSameStored(expected = previouslyStored, actual = service.latestParityBreakdown(walletIdHex))

        // With dashj's height known up front, neither side is even read.
        source.dashjChainHead = 1_000
        val readsBefore = source.breakdownDashjCalls
        assertEquals(ReportParityBreakdown(previouslyStored, reason), service.parityBreakdownForReport())
        assertEquals(readsBefore, source.breakdownDashjCalls)

        // The pipeline commits through dashj's height: the next report is fresh.
        source.eventStrings.emit("SyncHeightAdvanced { wallet_id: WalletId([205]), height: 1000 }")
        val report = service.parityBreakdownForReport()
        assertNull(report.notRefreshedReason)
        assertSameStored(expected = checkNotNull(report.stored), actual = store.load())
        service.stop()
    }

    @Test
    fun report_unknownWalletHeight_isNotFresh() = runBlocking {
        val source = breakdownSource().apply { walletSyncedHeight = null }
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        assertEquals(
            ReportParityBreakdown(null, "SDK still processing transactions (wallet height unknown, dashj 1000)"),
            service.parityBreakdownForReport()
        )
        service.stop()
    }

    @Test
    fun storedResult_ofAnotherWallet_isNeverShown() = runBlocking {
        val otherWallet = "ef".repeat(32)
        val store = ParityBreakdownStore(dataDir.resolve("breakdown.txt")).also {
            it.save(StoredParityBreakdown(otherWallet, 500L, "ParityBreakdown of the previous wallet"))
        }
        val source = breakdownSource()
        source.progressFlow.value = syncing(headers = sub(SpvSyncState.SYNCING, 10, 100))
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, breakdownStore = store)
        assertTrue(service.startIfEnabled())

        assertEquals(ReportParityBreakdown(null, "SDK not synced"), service.parityBreakdownForReport())
        assertNull(service.latestParityBreakdown(walletIdHex))
        assertNotNull(service.latestParityBreakdown(otherWallet))
        service.stop()
    }

    @Test
    fun walletWipe_clearsTheStoredResult_andAnInFlightRunCannotWriteItBack() = runBlocking {
        val file = dataDir.resolve("breakdown.txt")
        val store = storeWithPreviousResult()
        val gate = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        // A run that cannot be stopped in time (parked in a blocking read).
        val source = breakdownSource().apply {
            onDashjBreakdownFacts = {
                inside.complete(Unit)
                withContext(NonCancellable) { gate.await() }
            }
        }
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name, breakdownStore = store)
        service.startSynced(source)
        assertSameStored(expected = previouslyStored, actual = service.latestParityBreakdown(walletIdHex))

        val report = scope.async { service.parityBreakdownForReport(timeoutMs = 5_000) }
        withTimeout(5_000) { inside.await() }

        service.clearForWalletWipe()
        assertFalse("the wipe deletes the stored result", file.exists())
        assertNull(service.latestParityBreakdown(walletIdHex))

        gate.complete(Unit)
        val afterWipe = withTimeout(5_000) { report.await() }
        assertNull(afterWipe.stored)
        assertNotNull(afterWipe.notRefreshedReason)
        // Give a straggling write every chance to land, then check nothing did.
        delay(50)
        assertFalse("the run must not write the wiped wallet's result back", file.exists())
        assertNull(service.latestParityBreakdown(walletIdHex))
        assertNull(ParityBreakdownStore(file).load())
        service.stop()
    }

    @Test
    fun concurrentReports_shareOneRun() = runBlocking {
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val maxInFlight = java.util.concurrent.atomic.AtomicInteger()
        val source = breakdownSource()
        val service = service(
            source,
            cutoverState = CutoverState.CUT_OVER.name,
            breakdownStore = ParityBreakdownStore(dataDir.resolve("breakdown.txt"))
        )
        service.startSynced(source)
        repeat(20) { round ->
            val gate = CompletableDeferred<Unit>()
            source.onDashjBreakdownFacts = {
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                try {
                    gate.await()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            val runsBefore = source.sdkTxidCalls.get()
            // Many callers on real threads, racing to start the run.
            val reports = (1..8).map {
                async(Dispatchers.Default) { service.parityBreakdownForReport(timeoutMs = 5_000) }
            }
            withTimeout(5_000) { while (source.sdkTxidCalls.get() == runsBefore) delay(1) }
            delay(20)
            gate.complete(Unit)
            val results = reports.map { it.await() }
            assertEquals("round $round: never two runs at once", 1, maxInFlight.get())
            assertTrue(
                "round $round: every report gets a fresh result",
                results.all { it.notRefreshedReason == null && it.stored != null }
            )
        }
        service.stop()
    }

    // ── Findings anchored to the store, not to the events ─────────────

    /** One shared, confirmed transaction both engines value the same: a clean sheet. */
    private fun cleanBreakdownSource() = FakeSource(boundWalletId = walletIdHex).apply {
        walletSyncedHeight = 1_000
        sdkTxidHeights = mapOf(sharedTxid to SdkTxFacts(900, 100L))
        dashjFacts = DashjBreakdownFacts(
            lastBlockSeenHeight = 1_000,
            txs = listOf(DashjTxFacts(sharedTxid, 900, netDuffs = 100L, valueKnown = true))
        )
    }

    /** Balances and counts agree, captured after the catch-up moment [diagnosticVerdict] uses. */
    private val fullMatchReport = ParityReport(
        balancesMatch = true,
        sdkDuffs = 100,
        dashjDuffs = 100,
        sdkTxCount = 1,
        dashjTxCount = 1,
        sdkSynced = true,
        timestampMs = 1_000_000L,
        confirmedBalancesMatch = true,
        sdkConfirmedDuffs = 100,
        dashjAvailableDuffs = 100
    )

    /** What a BlockchainServiceImpl diagnostic pass derives, dashj at 100 % since t=1. */
    private suspend fun L1ShadowSyncService.diagnosticVerdict() = deriveCurrentDashjDiagnosticVerdict(
        100,
        fullMatchReport,
        latestBreakdownFindings.value,
        1L,
        ::breakdownFindingsStillCurrent
    )

    @Test
    fun aStoreChangeNoEventReported_cannotSupportMatch_andExpiresTheFindings() = runBlocking {
        // The regression review asked for. Every other invalidation needs an
        // event to reach the tap; here the SDK store changes and none does (a
        // full SDK event buffer drops it). Before the fingerprint the clean
        // sheet stayed, and MATCH was published for a history nothing compared.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = cleanBreakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(1, source.breakdownDashjCalls)
        assertEquals(Parity.MATCH, service.diagnosticVerdict().parity)

        // The engine rewrites the shared transaction's stored net. No event.
        source.sdkTxidHeights = mapOf(sharedTxid to SdkTxFacts(900, 7_781_409L))

        val verdict = service.diagnosticVerdict()
        assertEquals("the balances still agree, and nothing more is known", Parity.BALANCE_MATCH, verdict.parity)
        assertNull(verdict.freshFindings)
        assertNull(
            "the findings expire, as a delivered event would have expired them",
            service.latestBreakdownFindings.value
        )

        // Expired the way an event expires them: the settle window first…
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(1, source.breakdownDashjCalls)
        // …then the hour is free, and the recompute sees the changed net.
        clock.addAndGet(L1ShadowSyncService.PARITY_BREAKDOWN_TX_SETTLE_MS + 1)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(2, source.breakdownDashjCalls)
        assertEquals(Parity.VALUES_DIFFER, service.diagnosticVerdict().parity)
        service.stop()
    }

    @Test
    fun anUnchangedStore_keepsMatch_andTheFindings() = runBlocking {
        val source = cleanBreakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        assertNotNull(service.parityBreakdownForReport().stored)
        val findings = checkNotNull(service.latestBreakdownFindings.value)
        assertNotNull(findings.storeFingerprint)

        repeat(3) {
            assertEquals(Parity.MATCH, service.diagnosticVerdict().parity)
        }
        assertSame(findings, service.latestBreakdownFindings.value)
        service.stop()
    }

    @Test
    fun anUnreadableStore_cannotSupportMatch_butKeepsTheFindings() = runBlocking {
        // Unknown is not "unchanged". But it is not "changed" either: if the
        // store reads the same again, the findings are still true of it.
        val source = cleanBreakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        assertNotNull(service.parityBreakdownForReport().stored)
        val findings = checkNotNull(service.latestBreakdownFindings.value)
        val store = source.sdkTxidHeights

        source.sdkTxidHeights = null
        assertEquals(Parity.BALANCE_MATCH, service.diagnosticVerdict().parity)
        assertSame(findings, service.latestBreakdownFindings.value)

        source.sdkTxidHeights = store
        assertEquals(Parity.MATCH, service.diagnosticVerdict().parity)
        service.stop()
    }

    @Test
    fun aCheckOfReplacedFindings_doesNotRevokeTheirReplacement() = runBlocking {
        // A pass read the old findings; before its check ran, a newer run
        // published findings for the changed store. The old ones fail the
        // check — and must not take the new ones down with them.
        val source = cleanBreakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        assertNotNull(service.parityBreakdownForReport().stored)
        val old = checkNotNull(service.latestBreakdownFindings.value)
        source.sdkTxidHeights = mapOf(sharedTxid to SdkTxFacts(900, 101L))
        assertNotNull(service.parityBreakdownForReport().stored)
        val replacement = checkNotNull(service.latestBreakdownFindings.value)

        assertFalse(service.breakdownFindingsStillCurrent(old))
        assertSame(replacement, service.latestBreakdownFindings.value)
        assertTrue(service.breakdownFindingsStillCurrent(replacement))
        service.stop()
    }

    @Test
    fun aTapRestart_expiresTheFindings() = runBlocking {
        // Stopped, the tap hears nothing (it is cancelled before SPV stops), and
        // a start runs SPV before the tap subscribes; the feed has no replay.
        val source = cleanBreakdownSource()
        val service = service(source, cutoverState = CutoverState.CUT_OVER.name)
        service.startSynced(source)
        assertNotNull(service.parityBreakdownForReport().stored)
        assertNotNull(service.latestBreakdownFindings.value)

        service.stop()
        source.progressFlow.value = SpvSyncProgressData.EMPTY
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()

        assertNull(service.latestBreakdownFindings.value)
        service.stop()
    }

    @Test
    fun aTapFailure_expiresTheFindings_atOnce_andHoldsOffTheRecompute() = runBlocking {
        // The tap re-collects only after a delay, and the feed has no replay:
        // whatever happens meanwhile is never heard. The gap starts at the
        // failure, so that is when the findings go. And a failing feed must
        // not buy a breakdown per probe tick: the settle window holds it off.
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val source = cleanBreakdownSource()
        val service = service(
            source,
            nowMs = { clock.get() },
            cutoverState = CutoverState.CUT_OVER.name,
            dashjDiagnostic = true
        )
        assertTrue(service.startIfEnabled())
        source.awaitEventTap()
        service.dashjCaughtUp(1L)
        source.driveSyncedEdgesUntil { service.latestBreakdownFindings.value != null }
        assertEquals(1, source.breakdownDashjCalls)

        source.eventStrings.emit(FAIL_TAP)

        withTimeout(5_000) { while (service.latestBreakdownFindings.value != null) delay(10) }
        repeat(8) {
            source.progressFlow.value = SpvSyncProgressData.EMPTY
            source.progressFlow.value = synced
            delay(10)
        }
        assertEquals(1, source.breakdownDashjCalls)
        service.stop()
    }

    private companion object {
        const val FAIL_TAP = "simulated: the wallet-event feed fails here"
    }
}
