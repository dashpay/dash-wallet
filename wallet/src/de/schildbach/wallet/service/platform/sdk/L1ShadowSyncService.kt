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

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet_test.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.wallet.Wallet.BalanceType
import de.schildbach.wallet.data.WalletData
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.SpvSyncProgressData
import org.dashfoundation.dashsdk.wallet.SpvSyncState
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

// ── App-side progress shape ───────────────────────────────────────────

/**
 * Which stage of the shadow SPV pipeline is currently the bottleneck, in
 * the Rust client's phase order (headers → filter headers → masternodes →
 * filters).
 */
enum class ShadowSyncPhase { IDLE, CONNECTING, HEADERS, FILTER_HEADERS, MASTERNODES, FILTERS, SYNCED, ERROR }

/**
 * User-observable verdict of the L1 funding-verification harness — the
 * coarse state behind [L1ShadowSyncService.verificationStatus], consumed
 * by the shielded-transfer screen's "Verifying your balance…" toast.
 *
 * - [UNKNOWN]: no evidence yet (shadow not running / flag off) — UIs fall
 *   back to their static copy.
 * - [SCANNING]: the shadow SPV chain is still syncing ([progress]
 *   [L1ShadowSyncService.progress] carries the live block counts).
 * - [PROBING]: the chain is synced but parity with dashj has not been
 *   confirmed yet (first probe pending, or a mismatch that is not — or
 *   not yet — terminal, e.g. mid-recovery).
 * - [VERIFIED]: the latest synced probe matched on BOTH balance variants —
 *   the same evidence [evaluateWalletFundingGate] requires, so the funding
 *   gate opens on the next check. A later mismatching probe moves back to
 *   [PROBING] (the gate closes again).
 * - [FAILED]: the harness stood down — a persistent parity mismatch that
 *   SURVIVED the one-time full SDK-wallet rebuild self-heal
 *   ([ShadowResetDecider.Decision.STAND_DOWN] — a deterministic SDK ledger
 *   bug needing an upstream fix), or a stalled probe loop past its one
 *   watchdog restart. Terminal for the process: verification will not
 *   recover without an app restart, so the UI tells the tester to flag it
 *   (Report an Issue). NOTE: the FIRST persistent mismatch does NOT land
 *   here — it triggers [ShadowResetDecider.Decision.REBUILD_WALLET] (the
 *   probe stays [PROBING] through the rebuild + resync); only a mismatch
 *   that outlives the rebuild reaches FAILED.
 */
enum class L1VerificationStatus { UNKNOWN, SCANNING, PROBING, VERIFIED, FAILED }

/**
 * Small app-side view of the SDK's
 * [org.dashfoundation.dashsdk.wallet.SpvSyncProgressData], for logging and
 * a future debug UI. Header heights track the chain tip; filter heights
 * track how far the wallet-relevant compact-filter scan has advanced.
 */
data class ShadowSyncProgress(
    val phase: ShadowSyncPhase,
    val overallPercent: Double,
    val headerHeight: Long,
    val headerTarget: Long,
    val filterHeight: Long,
    val filterTarget: Long,
    /**
     * Masternode-list sync height (the masternodes sub-progress's current
     * height), 0 when the snapshot carries none. Feeds the post-cutover
     * `BlockchainState.mnlistHeight` derivation (kill-list Step B —
     * [SdkBlockchainStateService]); defaulted so the pre-existing
     * positional constructions stay valid. NOTE: being part of the data
     * class, this field is in [equals] — the progress flow now emits on
     * masternode-height-only changes it previously conflated, pre-cutover
     * too (verified benign: every collector dedups downstream).
     */
    val mnListHeight: Long = 0,
    /**
     * The wallet's COMMITTED scan cursor — the height through which the
     * engine's block-download/tx-processing pipeline has actually DRAINED,
     * not merely the filter scan position. 0 = unknown (no evidence yet).
     *
     * Fed by [L1ShadowSyncService] from the engine's
     * `WalletEvent::SyncHeightAdvanced` events ("the filter pipeline
     * committed a batch covering blocks up to height" — the commit lands
     * AFTER the batch's matched blocks were processed through the wallet),
     * seeded at shadow start from the SDK's durable `WalletEntity.syncedHeight`
     * watermark. This is the only Kotlin-visible view of the engine's
     * requested-vs-processed block state: the typed FFI progress
     * ([SpvSyncProgressData]) carries headers/filterHeaders/filters/
     * masternodes but NOT the dash-spv `BlocksProgress` sub-phase, whose
     * churn the field incident hid behind a "synced" filter scan.
     * LATEST-WINS, not monotonic: an armed rescan rewinds the cursor and
     * the follow-up events legitimately re-climb from the rewound floor.
     */
    val walletSyncedHeight: Long = 0,
    /**
     * The LOWEST header cursor this engine session has reported (0 = none
     * yet). With [sessionFilterStart], the floor the session's work is
     * measured from: the displayed percentage is progress over
     * `[floor, target]`, not over the whole chain. Fed by
     * [L1ShadowSyncService] as a running minimum, so a rewind that lands
     * after the first snapshot (the DashPay backfill rewinds the filter
     * cursor a few seconds into the session — plan §38.2, §39.3) lowers the
     * floor and the figure honestly restarts. Reset at every engine stop.
     */
    val sessionHeaderStart: Long = 0,
    /** The lowest filter cursor this engine session has reported; see [sessionHeaderStart]. */
    val sessionFilterStart: Long = 0,
    /**
     * The wallet this snapshot is for has finished its first scan
     * ([de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET]).
     * [evaluateWalletFundingGate] then lets a send through while the engine is merely catching
     * up. False when not known.
     */
    val firstSyncDone: Boolean = false,
    /**
     * A rescan to birth is owed and its rewind is not durable yet
     * ([de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.SDK_RECOVERY_RESCAN_OWED]: Rescan
     * Blockchain, a recovered wallet's reset, a removed transaction), or that flag could not be
     * read. Until the rewind shows, the heights can still be the old tip's, so
     * [evaluateWalletFundingGate] refuses every L1 send and [replayActive] holds the replay open
     * (the blockchain-state row stays "replaying"). False when nothing is owed.
     */
    val rescanOwed: Boolean = false
) {
    /** The shadow chain is fully synced — parity mismatches count as real from here. */
    val synced: Boolean get() = phase == ShadowSyncPhase.SYNCED

    /**
     * The header chain AND the wallet-relevant compact-filter scan both
     * report a non-zero target that has been reached — the "nothing left
     * to scan" signal the reset-aftermath detector requires (see
     * [ShadowResetDecider]). Deliberately stricter than [synced]: a SYNCED
     * snapshot whose sub-progress blocks are absent (all-zero heights)
     * does NOT count, because it cannot prove the filter scan actually
     * covered the chain.
     */
    val scanLooksComplete: Boolean get() =
        headerTarget > 0 && headerHeight >= headerTarget &&
            filterTarget > 0 && filterHeight >= filterTarget

    /**
     * The wallet-relevant compact-filter scan has caught up to the header
     * chain tip — the L1 funding-gate ([evaluateWalletFundingGate])
     * readiness signal for a LIVE shadow SPV.
     *
     * WHY THIS EXISTS (never-SYNCED root cause): the SDK only reports
     * [ShadowSyncPhase.SYNCED] when its OWN overall-state latches SYNCED,
     * but a live shadow that co-exists with the dashj engine is perpetually
     * chasing the moving chain tip — a new block arrives roughly every
     * 2.5 min, bumps the filter/header targets, and the overall state falls
     * back to SYNCING before it ever latches. On a real post-cutover wallet
     * this means [synced] reads `false` forever even though headers are at
     * the tip and the filter scan has processed the whole chain (observed
     * on device: `L1Parity … synced=false` throughout the session). A gate
     * that required [synced]/[scanLooksComplete] would therefore stay
     * closed permanently — the "Verifying your balance…" toast that blocks
     * the wallet→shielded transfer.
     *
     * So readiness is defined on CAUGHT-UP, not on the SDK's SYNCED flag:
     * the header chain is at a known tip ([headerTarget] > 0 and
     * [headerHeight] there) AND the filter scan has reached within
     * [SCAN_TIP_TOLERANCE_BLOCKS] of that tip (a non-zero [filterTarget]
     * proves the filter sub-progress is real, not an all-zero snapshot).
     *
     * The tolerance absorbs the live chase: the header target can lead the
     * filter scan by a block or two for a few seconds after each new block,
     * so exact equality ([scanLooksComplete]) is a fleeting instant a
     * one-shot preflight rarely catches. It is funds-safe because
     * `shieldFromWallet` and the SDK send spend from ChainLocked / confirmed
     * UTXOs that are many blocks deep — a filter scan that trails the tip by
     * ≤ [SCAN_TIP_TOLERANCE_BLOCKS] has already covered them. A GENUINE
     * mid-scan (filters thousands of blocks behind, or the engine
     * IDLE/ERROR/still on headers) trails far outside the tolerance and
     * keeps the gate closed (fail-closed).
     *
     * OR — the iOS rule, adopted 2026-09-21 — the SDK's own aggregate says
     * so ([aggregateCaughtUp]). The two are a union: the height test keeps
     * every fixture and every reading that fed it exact; the aggregate
     * absorbs the one case the height test cannot, a filter commit parked a
     * few thousand blocks short by dash-spv itself (plan §34) while every
     * filter is already on disk.
     *
     * NO LONGER requires the block/tx pipeline to be drained. That veto
     * ([blockPipelineLagging]) used to live here, closing the field incident
     * where the filters sub-progress read Synced one minute into a
     * three-hour replay and the app persisted a partial 48.86 DASH as the
     * last-known balance. The protection is not gone — it moved to the ONE
     * place being wrong is expensive, the durable seed
     * (`CutoverUiDataService`'s persist gate, via
     * `L1SyncStatusService.sdkPipelineLagging`). Kept out of the DISPLAY
     * predicate so this reads "synced" when iOS would: iOS never had the
     * veto, and with it in place the §34 stall parks the wallet cursor with
     * the filter cursor and the veto holds "syncing" forever at 99%.
     */
    val scanCaughtUpToTip: Boolean get() =
        headerTarget > 0 && headerHeight >= headerTarget &&
            filterTarget > 0 &&
            (headerTarget - filterHeight <= SCAN_TIP_TOLERANCE_BLOCKS || aggregateCaughtUp)

    /**
     * THE iOS RULE. `SyncingActivityMonitor` (dashwallet-ios) calls the wallet
     * synced when the engine's overall percentage is `>= 0.999`; this is
     * that test, on the same number.
     *
     * [overallPercent] is dash-spv's `SyncProgress::percentage()`: the MEAN
     * of the headers, filter-headers and filters phases (blocks and
     * masternodes do not contribute), where the filters phase reports its
     * COMMITTED height over target. Verified against the shipped engine on
     * 2026-09-21 — `71.5%` reported at filters 14.5% is exactly
     * (100 + 100 + 14.5) / 3, and `99.4%` at filters 98.33% is exactly
     * (100 + 100 + 98.33) / 3. (Two older comments in this file said it
     * "under-reports"; that was a previous SDK.)
     *
     * What 0.999 on a three-phase mean tolerates: a filters shortfall of up
     * to 0.3% of chain height with the other two phases at 100%. At today's
     * testnet height that is ~4,600 blocks — wide enough to cover the §34
     * final-partial-batch stall (2,167 short, 99.954% → synced; 3 short on
     * mainnet, 99.99994% → synced) and NOT a real mid-scan (4,752 short read
     * 99.898% → not synced). Requires both targets known so an all-zero
     * snapshot can never pass.
     */
    val aggregateCaughtUp: Boolean get() =
        headerTarget > 0 && filterTarget > 0 && overallPercent >= IOS_SYNC_DONE_THRESHOLD

    /**
     * The engine's block-download/tx-processing pipeline DEMONSTRABLY
     * trails the header tip: the wallet's committed scan cursor
     * ([walletSyncedHeight]) is known AND more than
     * [SCAN_TIP_TOLERANCE_BLOCKS] behind [headerTarget]. Evidence-based on
     * purpose — an UNKNOWN cursor (0, e.g. before the first
     * `SyncHeightAdvanced` event of a session whose durable watermark seed
     * failed) does NOT count as lagging, so the predicate can never
     * deadlock "synced" when the signal is missing; during any real
     * replay/scan the engine commits batches continuously, so the cursor
     * is live within seconds and the lag is visible for the churn's whole
     * duration.
     */
    val blockPipelineLagging: Boolean get() =
        headerTarget > 0 && walletSyncedHeight > 0 &&
            headerTarget - walletSyncedHeight > SCAN_TIP_TOLERANCE_BLOCKS

    /**
     * The shadow SPV's best knowledge of the NETWORK chain tip, 0 when the
     * snapshot carries no header heights: the reference height the
     * dashj-caught-up gate ([isDashjChainCaughtUp]) compares dashj's chain
     * head against. Uses the larger of current/target — while syncing the
     * target IS the network tip; once synced the two agree.
     */
    val bestKnownTipHeight: Long get() = maxOf(headerHeight, headerTarget)

    companion object {
        val IDLE = ShadowSyncProgress(ShadowSyncPhase.IDLE, 0.0, 0, 0, 0, 0)

        /**
         * How far the wallet-relevant filter scan may trail the header tip
         * and still count as caught up ([scanCaughtUpToTip]). Sized to
         * absorb the live-shadow chase (the header target leading the
         * filter scan by a block or two for a few seconds after each new
         * block); far below any genuine mid-scan gap. Funds-safe: shielding
         * and SDK sends spend ChainLocked/confirmed UTXOs many blocks deep,
         * so the last couple of tip blocks are irrelevant to the spendable
         * set even if not yet filter-scanned.
         */
        const val SCAN_TIP_TOLERANCE_BLOCKS = 2L

        /**
         * The iOS "synced" threshold on the engine's aggregate percentage —
         * `SyncingActivityMonitor.swift`: `if sdkProgress >= 0.999 { .syncDone }`.
         * Same constant, same number, so the two clients call the same
         * engine state synced at the same instant. See [aggregateCaughtUp]
         * for what it tolerates and why.
         */
        const val IOS_SYNC_DONE_THRESHOLD = 0.999
    }
}

/**
 * Compact "Kotlin N%" home-screen label (debug builds), or null to hide
 * (shadow idle: flag off or not started). The percent is the COMBINED
 * header+filter progress — (headerHeight + filterHeight) over
 * (headerTarget + filterTarget) — one monotonic number across the whole
 * pipeline. The SDK's own [ShadowSyncProgress.overallPercent] is not the
 * DISPLAYED number here: it is a three-phase mean (headers, filter headers,
 * filters — see [ShadowSyncProgress.aggregateCaughtUp]), so during the
 * filter scan it sits well above the filter position and would read as
 * further along than the scan the user is waiting on. (An older note here
 * said it "under-reports, 1.0% at filters 1402000/1514660"; that was a
 * previous SDK — on the shipped engine it is the mean, verified
 * 2026-09-21.) It IS consulted for the 100% decision, through
 * [ShadowSyncProgress.scanCaughtUpToTip]. Renders side by side
 * with the "DashJ N%" status in the sync header, so it stays short.
 * English-only like the rest of the debug instrumentation. Pure —
 * host-testable.
 */
fun kotlinSyncLabel(progress: ShadowSyncProgress, status: L1VerificationStatus): String? =
    when (progress.phase) {
        ShadowSyncPhase.IDLE -> null
        ShadowSyncPhase.CONNECTING -> "Kotlin 0%"
        ShadowSyncPhase.HEADERS, ShadowSyncPhase.FILTER_HEADERS,
        ShadowSyncPhase.MASTERNODES, ShadowSyncPhase.FILTERS -> {
            // Cap below 100 while scanning: only the SYNCED phase may claim 100%.
            "Kotlin ${sessionPermille(progress).coerceAtMost(999) / 10}%"
        }
        ShadowSyncPhase.SYNCED -> when (status) {
            // The scan is done AND the latest parity probe matched dashj.
            L1VerificationStatus.VERIFIED -> "Kotlin 100% ✓"
            // Terminal harness stand-down — the tester should send logs.
            L1VerificationStatus.FAILED -> "Kotlin 100% (verification failed)"
            else -> "Kotlin 100%"
        }
        ShadowSyncPhase.ERROR -> "Kotlin: error"
    }

/**
 * Progress over THIS SESSION's work — headers and filters together — in
 * tenths of a percent, 0..1000; 0 while a target is unknown.
 *
 * The work is `[floor, target]`, where the floor is the lowest cursor the
 * session has reported ([ShadowSyncProgress.sessionHeaderStart] /
 * [ShadowSyncProgress.sessionFilterStart]), not 0. Over the whole chain the
 * figure said nothing: a rewind from 2,167,092 to a 2,544,483 tip — three
 * hours of scanning on the reference install — read 95 → 99.9%, and the
 * 27,000-block re-walk every launch pays (§38.2) sat at 99% from start to
 * finish (Joel, 2026-09-25). With no floor recorded (a fresh restore, or a
 * hand-built snapshot) this is the old whole-chain ratio.
 */
private fun sessionPermille(progress: ShadowSyncProgress): Int {
    val headerFloor = progress.sessionHeaderStart.coerceIn(0, progress.headerHeight)
    val filterFloor = progress.sessionFilterStart.coerceIn(0, progress.filterHeight)
    val done = (progress.headerHeight - headerFloor) + (progress.filterHeight - filterFloor)
    val target = (progress.headerTarget - headerFloor) + (progress.filterTarget - filterFloor)
    return if (target <= 0) 0 else ((done * 1000) / target).toInt().coerceIn(0, 1000)
}

/**
 * The SDK L1 scan progress in tenths of a percent (0..1000), for the
 * home-screen "Syncing N.N%" header AFTER cutover (Phase 5d) when the SDK
 * owns L1 and the dashj percent no longer advances. The figure is
 * [sessionPermille] — the session's own work, and the same combined
 * header+filter metric as [kotlinSyncLabel] (the SDK's three-phase mean
 * would read ahead of the filter scan the user is waiting on); the 100%
 * decision is [ShadowSyncProgress.scanCaughtUpToTip], which since 2026-09-21
 * includes the iOS aggregate rule ([ShadowSyncProgress.aggregateCaughtUp]).
 * Pure — host-testable.
 */
fun shadowSyncPermille(progress: ShadowSyncProgress): Int = when (progress.phase) {
    ShadowSyncPhase.IDLE, ShadowSyncPhase.CONNECTING -> 0
    ShadowSyncPhase.SYNCED -> 1000
    ShadowSyncPhase.ERROR -> 0
    // A live shadow SPV never latches SYNCED (a new testnet block every
    // ~2.5 min bumps the targets and drops the overall state back to
    // SYNCING — see [ShadowSyncProgress.scanCaughtUpToTip]). So an active
    // scan claims 100% once the filter scan has caught up to a real header
    // tip within [SCAN_TIP_TOLERANCE_BLOCKS] OR the engine's aggregate is at
    // the iOS threshold ([ShadowSyncProgress.aggregateCaughtUp] — the §34
    // stall, parked a few thousand short with every filter stored); a
    // genuine mid-scan still caps at 99.9%. Fail-closed for
    // IDLE/CONNECTING/ERROR above.
    else -> if (progress.scanCaughtUpToTip) 1000 else sessionPermille(progress).coerceAtMost(999)
}

/**
 * [shadowSyncPermille] as the whole percent the persisted row and the
 * `percentageSync == 100` consumers use: 100 only when the scan is caught up,
 * 99 at most while it is not.
 */
fun shadowSyncPercent(progress: ShadowSyncProgress): Int = shadowSyncPermille(progress) / 10

/**
 * Map the SDK's SPV progress snapshot to the app-side shape. Pure — the
 * SDK type is a plain data class, so this is host-JVM unit-testable.
 * While the overall state is SYNCING, the phase is the FIRST pipeline
 * stage that has not reached SYNCED yet.
 */
internal fun toShadowSyncProgress(data: SpvSyncProgressData): ShadowSyncProgress {
    fun pending(sub: org.dashfoundation.dashsdk.wallet.SpvSubProgress?): Boolean =
        sub != null && sub.state != SpvSyncState.SYNCED

    val phase = when (data.overallState) {
        SpvSyncState.WAIT_FOR_EVENTS -> ShadowSyncPhase.IDLE
        SpvSyncState.WAITING_FOR_CONNECTIONS -> ShadowSyncPhase.CONNECTING
        SpvSyncState.SYNCED -> ShadowSyncPhase.SYNCED
        SpvSyncState.ERROR -> ShadowSyncPhase.ERROR
        SpvSyncState.SYNCING -> when {
            pending(data.headers) -> ShadowSyncPhase.HEADERS
            pending(data.filterHeaders) -> ShadowSyncPhase.FILTER_HEADERS
            pending(data.masternodes) -> ShadowSyncPhase.MASTERNODES
            else -> ShadowSyncPhase.FILTERS
        }
    }
    return ShadowSyncProgress(
        phase = phase,
        overallPercent = data.overallPercentage,
        headerHeight = data.headers?.currentHeight ?: 0,
        headerTarget = data.headers?.targetHeight ?: 0,
        filterHeight = data.filters?.currentHeight ?: 0,
        filterTarget = data.filters?.targetHeight ?: 0,
        mnListHeight = data.masternodes?.currentHeight ?: 0
    )
}

/**
 * The throttled `L1Shadow` one-line progress summary. Pure for tests.
 * [ShadowSyncProgress.overallPercent] is the SDK's 0..1 fraction, so it is
 * scaled ×100 here (the line used to print the raw fraction — the field
 * log's "phase=FILTERS 0.7%" was really 70%). Also carries the committed
 * wallet cursor ([ShadowSyncProgress.walletSyncedHeight]) so a
 * filters-at-tip-but-blocks-churning state is visible in one line.
 */
internal fun shadowProgressLine(p: ShadowSyncProgress): String = String.format(
    Locale.US,
    "L1Shadow phase=%s %.1f%% headers %d/%d filters %d/%d wallet %d",
    p.phase, p.overallPercent * 100, p.headerHeight, p.headerTarget, p.filterHeight, p.filterTarget,
    p.walletSyncedHeight
)

/**
 * Whether the engine is ACTIVELY syncing/replaying, for the replay memory
 * telemetry ([replayMemTelemetryLine]): not caught up — the scan position
 * trails the tip and the aggregate is below the iOS threshold, the phase
 * never reached a caught-up state — OR the block/tx pipeline provably lags
 * ([ShadowSyncProgress.blockPipelineLagging] — the phase can hold SYNCED
 * right through an armed replay).
 *
 * DELIBERATELY STRICTER than the UI's `sdkL1ScanCaughtUp` since 2026-09-21:
 * that predicate dropped the pipeline-lag veto so the header reads "synced"
 * when iOS would, but this is telemetry about whether the engine is still
 * doing replay WORK, and a churning block pipeline is exactly that. So the
 * two can disagree by design — the UI settled, the memory telemetry still
 * sampling — for as long as the pipeline lags. Pure — host-testable.
 */
internal val ShadowSyncProgress.replayActive: Boolean get() =
    rescanOwed || !(synced || scanCaughtUpToTip) || blockPipelineLagging

/**
 * One structured `ReplayMemTelemetry` line: process memory (native heap
 * from `android.os.Debug`, JVM heap from `Runtime`) against the engine's
 * replay position — the instrument that localizes the native-heap surge
 * curve against engine progress from a plain log pull, no SDK change.
 * Emitted every ~30s while [replayActive] holds, plus ONE final line
 * (` SETTLED` suffix) when the replay settles. Greps cleanly on the tag.
 * Pure — host-testable.
 */
internal fun replayMemTelemetryLine(
    p: ShadowSyncProgress,
    nativeHeapAllocatedBytes: Long,
    nativeHeapSizeBytes: Long,
    jvmUsedBytes: Long,
    jvmMaxBytes: Long,
    settled: Boolean = false
): String = String.format(
    Locale.US,
    "ReplayMemTelemetry phase=%s nativeHeapAllocated=%d nativeHeapSize=%d jvmUsed=%d jvmMax=%d " +
        "headers %d/%d filters %d wallet %d%s",
    p.phase, nativeHeapAllocatedBytes, nativeHeapSizeBytes, jvmUsedBytes, jvmMaxBytes,
    p.headerHeight, p.headerTarget, p.filterHeight, p.walletSyncedHeight,
    if (settled) " SETTLED" else ""
)

// ── Wallet-balance facts (rescan before/after diagnostics) ────────────

/**
 * One settle-edge balance snapshot for the `WalletBalanceFacts` log line
 * ([walletBalanceFactsLine]) — the instrument for the field rescan
 * experiment: (a) does a rescan recover the missing balance (before/after
 * total diff), (b) which account family holds what (the CoinJoin
 * classification question), (c) tx count against the display baseline —
 * all from a log pull, no incoming transaction needed.
 *
 * Every field is nullable: null = that surface could not be read this
 * time and prints as the literal `unavailable` — never a guessed number.
 *
 * @property totalDuffs confirmed+unconfirmed from the SDK wallet's native
 *   `balance()` — the SAME read every publisher of
 *   `CutoverUiDataService.updateSdkBalance` uses, so the line's total is
 *   the figure the header shows.
 * @property accountFamilies per-account-family (confirmed+unconfirmed)
 *   duffs, aggregated over accounts of the same family, parsed from the
 *   SDK's `PlatformWalletManager.accountBalances` JSON
 *   ([parseAccountBalanceMap]).
 * @property txCount raw `COUNT(*)` over the SDK store's `transactions`
 *   table (the walker's DB-access pattern).
 */
internal data class WalletBalanceFacts(
    val totalDuffs: Long?,
    val confirmedDuffs: Long?,
    val unconfirmedDuffs: Long?,
    val accountFamilies: Map<String, Long>?,
    val txCount: Int?
)

/**
 * Compact family name for an SDK account `typeTag` (+ `standardTag` for
 * the type-0 BIP44/BIP32 split) — the account-type vocabulary of the
 * SDK's own `accountTypeName` mapping, shortened for the one-line log.
 * `dashpayExternal` (type 13) is the watch-only contact-payment chain —
 * the CONTACT's money ([txoIsForeignSql]) — deliberately included and
 * distinguishable by name, since money "hiding" there is one of the
 * misclassification hypotheses the snapshot exists to test.
 */
internal fun sdkAccountFamilyName(typeTag: Int, standardTag: Int): String = when (typeTag) {
    0 -> if (standardTag == 1) "bip32" else "bip44"
    1 -> "coinjoin"
    2 -> "identityRegistration"
    3 -> "identityTopUp"
    4 -> "identityTopUpUnbound"
    5 -> "identityInvitation"
    6 -> "assetLockTopUp"
    7 -> "assetLockShieldedTopUp"
    8 -> "providerVoting"
    9 -> "providerOwner"
    10 -> "providerOperator"
    11 -> "providerPlatform"
    12 -> "dashpayReceiving"
    13 -> "dashpayExternal"
    14 -> "platformPayment"
    15 -> "identityAuthEcdsa"
    16 -> "identityAuthBls"
    else -> "type$typeTag"
}

/** One flat per-account object inside the `accountBalances` JSON array. */
private val ACCOUNT_BALANCE_OBJECT = Regex("""\{[^{}]*\}""")

/**
 * Parse the SDK's `accountBalances` JSON array (flat per-account objects
 * carrying `typeTag`, `standardTag`, `confirmed`, `unconfirmed`, … — see
 * `DashpayNative.walletManagerAccountBalances`) into a per-family
 * (confirmed+unconfirmed) duffs map, aggregated over same-family accounts
 * in store order. Returns an empty map for an empty wallet (`[]`), null
 * when nothing parseable — the caller prints `unavailable`, never a
 * guess. Deliberately regex-extracted rather than org.json: the payload
 * is a fixed machine-generated flat shape, and this keeps the parser pure
 * and host-JVM testable.
 */
internal fun parseAccountBalanceMap(json: String): Map<String, Long>? {
    val entries = LinkedHashMap<String, Long>()
    var sawAny = false
    fun long(obj: String, field: String): Long? =
        Regex("\"$field\"\\s*:\\s*(-?\\d+)").find(obj)?.groupValues?.get(1)?.toLongOrNull()
    for (m in ACCOUNT_BALANCE_OBJECT.findAll(json)) {
        val obj = m.value
        val typeTag = long(obj, "typeTag")?.toInt() ?: continue
        sawAny = true
        val name = sdkAccountFamilyName(typeTag, long(obj, "standardTag")?.toInt() ?: 0)
        entries.merge(name, (long(obj, "confirmed") ?: 0L) + (long(obj, "unconfirmed") ?: 0L), Long::plus)
    }
    return when {
        sawAny -> entries
        json.trim() == "[]" -> emptyMap()
        else -> null
    }
}

/**
 * The one-line `WalletBalanceFacts` summary — greppable on the tag;
 * unavailable surfaces print the literal `unavailable`. Pure —
 * host-testable.
 */
internal fun walletBalanceFactsLine(f: WalletBalanceFacts): String {
    val accounts = f.accountFamilies
        ?.entries?.joinToString(", ") { (name, duffs) -> "$name:$duffs" }
        ?.let { "{$it}" }
        ?: "unavailable"
    return "WalletBalanceFacts: total=${f.totalDuffs ?: "unavailable"} accounts=$accounts " +
        "confirmed=${f.confirmedDuffs ?: "unavailable"} " +
        "unconfirmed=${f.unconfirmedDuffs ?: "unavailable"} " +
        "txCount=${f.txCount ?: "unavailable"}"
}

// ── Wallet-history facts (restore birth-date calibration) ─────────────

/**
 * The wallet's first-use evidence for the one-shot startup
 * `WalletHistoryFacts` log line ([walletHistoryFactsLine]). Purpose: the
 * field wallet restores with the EARLIEST_HD_SEED_CREATION_TIME fallback
 * birth time (2015-03-29), forcing an 11-year filter scan — the next log
 * pull must reveal the wallet's TRUE first-use date so the restore
 * birth-date recommendation can be calibrated.
 *
 * @property oldestTxTimeMs `MIN(time)` over the display DB
 *   (`tx_display_cache`), null when the cache is empty (fresh restore,
 *   pre-sync).
 * @property txCount display-DB row count.
 * @property firstUseHeight `MIN(blockHeight)` over the SDK store's
 *   `transactions` rows with a known height — the display DB carries no
 *   heights, and this minimum IS the birth-height floor the calibration
 *   needs. Null when unknown (no synced rows yet / SDK not started).
 * @property dashjEarliestKeyTimeSecs the dashj wallet's
 *   `earliestKeyCreationTime` (epoch SECONDS), for cross-checking what the
 *   restore actually used as its scan floor. Null when the wallet isn't
 *   loaded.
 */
internal data class WalletHistoryFacts(
    val oldestTxTimeMs: Long?,
    val txCount: Int,
    val firstUseHeight: Long?,
    val dashjEarliestKeyTimeSecs: Long?
)

/**
 * The one-line `WalletHistoryFacts` summary — greppable on the tag, ISO
 * dates. Empty display DB reads `displayDbEmpty` (the caller re-logs the
 * real line at the first sync-settle edge). Pure — host-testable.
 */
internal fun walletHistoryFactsLine(f: WalletHistoryFacts): String {
    val dashjTime = f.dashjEarliestKeyTimeSecs
        ?.let { java.time.Instant.ofEpochSecond(it).toString() } ?: "unknown"
    return if (f.oldestTxTimeMs == null || f.txCount == 0) {
        "WalletHistoryFacts: displayDbEmpty count=${f.txCount} " +
            "dashjEarliestKeyTime=$dashjTime (real line follows at first sync settle)"
    } else {
        "WalletHistoryFacts: oldestTx=${java.time.Instant.ofEpochMilli(f.oldestTxTimeMs)} " +
            "height=${f.firstUseHeight ?: "unknown"} count=${f.txCount} " +
            "dashjEarliestKeyTime=$dashjTime"
    }
}

// ── Parity probe shapes ───────────────────────────────────────────────

/**
 * One parity measurement between the SDK's shadow SPV wallet and the dashj
 * wallet — the Phase 5a verification instrument for the L1 cutover.
 *
 * Primary comparison ([balancesMatch]): SDK confirmed+unconfirmed
 * ([sdkDuffs]) vs dashj `getBalance(ESTIMATED)` ([dashjDuffs]) — both
 * include pending funds. The confirmed-only variant
 * ([confirmedBalancesMatch]: [sdkConfirmedDuffs] vs dashj
 * `getBalance(AVAILABLE)` in [dashjAvailableDuffs]) is carried and logged
 * alongside because the two stacks classify "pending" on different edges
 * (mempool visibility, InstantSend locks), so a transient estimated-only
 * divergence with matching confirmed balances usually means "one side saw
 * the mempool first", not a scan bug.
 *
 * [sdkSynced] gates interpretation, not measurement: until the shadow SPV
 * reaches SYNCED the SDK side is still scanning (the app wallet was bound
 * with `birthHeight = 0`, so the first pass covers the whole chain) and a
 * mismatch is expected, logged as `MISMATCH-PRESYNC`.
 */
data class ParityReport(
    val balancesMatch: Boolean,
    val sdkDuffs: Long,
    val dashjDuffs: Long,
    val sdkTxCount: Int,
    val dashjTxCount: Int,
    val sdkSynced: Boolean,
    val timestampMs: Long,
    val confirmedBalancesMatch: Boolean,
    val sdkConfirmedDuffs: Long,
    val dashjAvailableDuffs: Long
) {
    val txCountsMatch: Boolean get() = sdkTxCount == dashjTxCount

    /** Everything this probe can check agrees. */
    val fullMatch: Boolean get() = balancesMatch && confirmedBalancesMatch && txCountsMatch
}

/**
 * Assemble a [ParityReport] from the two stacks' raw numbers — the pure
 * comparison core of the probe, unit-testable without any wallet.
 */
internal fun buildParityReport(
    sdkConfirmedDuffs: Long,
    sdkUnconfirmedDuffs: Long,
    dashjEstimatedDuffs: Long,
    dashjAvailableDuffs: Long,
    sdkTxCount: Int,
    dashjTxCount: Int,
    sdkSynced: Boolean,
    timestampMs: Long
): ParityReport {
    val sdkTotal = sdkConfirmedDuffs + sdkUnconfirmedDuffs
    return ParityReport(
        balancesMatch = sdkTotal == dashjEstimatedDuffs,
        sdkDuffs = sdkTotal,
        dashjDuffs = dashjEstimatedDuffs,
        sdkTxCount = sdkTxCount,
        dashjTxCount = dashjTxCount,
        sdkSynced = sdkSynced,
        timestampMs = timestampMs,
        confirmedBalancesMatch = sdkConfirmedDuffs == dashjAvailableDuffs,
        sdkConfirmedDuffs = sdkConfirmedDuffs,
        dashjAvailableDuffs = dashjAvailableDuffs
    )
}

/**
 * The `L1Parity` one-liner: MATCH when every comparison agrees,
 * MISMATCH-PRESYNC while the shadow chain is still scanning (expected —
 * see [ParityReport]), MISMATCH once it is synced (real — the exact class
 * of bug this harness exists to catch, e.g. CoinJoin-account funds the
 * SDK's derivation misses). Both balance variants and both tx counts are
 * always in the line (duffs).
 */
internal fun parityLogLine(r: ParityReport): String {
    val verdict = when {
        r.fullMatch -> "MATCH"
        r.sdkSynced -> "MISMATCH"
        else -> "MISMATCH-PRESYNC"
    }
    return "L1Parity $verdict synced=${r.sdkSynced}" +
        " estimated sdk=${r.sdkDuffs} dashj=${r.dashjDuffs}" +
        " confirmed sdk=${r.sdkConfirmedDuffs} dashj=${r.dashjAvailableDuffs}" +
        " tx sdk=${r.sdkTxCount} dashj=${r.dashjTxCount}"
}

// ── Outpoint-level diff (the MISMATCH evidence instrument) ────────────

/**
 * One unspent L1 output, normalized for cross-stack comparison:
 * [txidHex] is the DISPLAY-order (byte-reversed) transaction hash hex —
 * dashj's `Sha256Hash.toString()` convention — so both sides key
 * identically. The SDK's Room rows store wire-order bytes and are
 * reversed on read (see [DashSdkL1ShadowSource.sdkUnspentUtxos]).
 */
data class L1Utxo(val txidHex: String, val vout: Int, val valueDuffs: Long) {
    val outpoint: String get() = "$txidHex:$vout"
}

/**
 * Outpoint-level difference between the SDK's unspent TXO rows and
 * dashj's unspent outputs, computed by [computeL1OutpointDiff] when a
 * synced-state balance MISMATCH needs explaining. [duplicateSdkOutpoints]
 * is the suspected-bug detector: the same outpoint appearing more than
 * once in the SDK set (impossible at the Room layer — `outpoint` is the
 * primary key — so a hit means the list was assembled from a corrupt
 * upstream source and is hard evidence for the SDK bug report).
 */
internal data class L1OutpointDiff(
    val sdkCount: Int,
    val dashjCount: Int,
    val sdkTotalDuffs: Long,
    val dashjTotalDuffs: Long,
    /** Outpoints only the SDK considers unspent (deduped; duffs summed over duplicates). */
    val sdkOnly: List<L1Utxo>,
    /** Outpoints only dashj considers unspent. */
    val dashjOnly: List<L1Utxo>,
    /** Outpoints both sides hold but at different values: (outpoint, sdkDuffs, dashjDuffs). */
    val valueMismatched: List<Triple<String, Long, Long>>,
    /** SDK outpoints appearing more than once, as "outpoint xN". */
    val duplicateSdkOutpoints: List<String>
)

/**
 * Pure symmetric difference of the two unspent sets, keyed by outpoint.
 * Duplicated SDK rows are flagged AND collapsed (values summed) before
 * diffing, so a duplicate shows up both in [L1OutpointDiff.duplicateSdkOutpoints]
 * and — via its doubled value — in [L1OutpointDiff.valueMismatched].
 */
internal fun computeL1OutpointDiff(sdk: List<L1Utxo>, dashj: List<L1Utxo>): L1OutpointDiff {
    val duplicates = sdk.groupingBy { it.outpoint }.eachCount()
        .filterValues { it > 1 }
        .map { (outpoint, n) -> "$outpoint x$n" }
        .sorted()
    val sdkByOutpoint = LinkedHashMap<String, L1Utxo>()
    for (utxo in sdk) {
        sdkByOutpoint.merge(utxo.outpoint, utxo) { a, b -> a.copy(valueDuffs = a.valueDuffs + b.valueDuffs) }
    }
    val dashjByOutpoint = dashj.associateBy { it.outpoint }
    val sdkOnly = sdkByOutpoint.values.filter { it.outpoint !in dashjByOutpoint }
    val dashjOnly = dashj.filter { it.outpoint !in sdkByOutpoint }
    val valueMismatched = sdkByOutpoint.values.mapNotNull { s ->
        val d = dashjByOutpoint[s.outpoint] ?: return@mapNotNull null
        if (s.valueDuffs != d.valueDuffs) Triple(s.outpoint, s.valueDuffs, d.valueDuffs) else null
    }
    return L1OutpointDiff(
        sdkCount = sdk.size,
        dashjCount = dashj.size,
        sdkTotalDuffs = sdk.sumOf { it.valueDuffs },
        dashjTotalDuffs = dashj.sumOf { it.valueDuffs },
        sdkOnly = sdkOnly,
        dashjOnly = dashjOnly,
        valueMismatched = valueMismatched,
        duplicateSdkOutpoints = duplicates
    )
}

/**
 * Multi-line `L1ParityDiff` log body for a computed diff — the evidence
 * block for the SDK bug report. Each list is capped at [maxEntries]
 * entries (the totals always cover the full sets).
 */
internal fun l1OutpointDiffLog(diff: L1OutpointDiff, maxEntries: Int = DIFF_LOG_MAX_ENTRIES): String {
    fun capped(items: List<String>): String =
        if (items.isEmpty()) {
            "none"
        } else {
            val shown = items.take(maxEntries).joinToString(", ")
            if (items.size > maxEntries) "$shown … (+${items.size - maxEntries} more)" else shown
        }
    return buildString {
        append("L1ParityDiff unspent sdk=${diff.sdkCount} (${diff.sdkTotalDuffs} duffs)")
        append(" dashj=${diff.dashjCount} (${diff.dashjTotalDuffs} duffs)")
        append(" delta=${diff.sdkTotalDuffs - diff.dashjTotalDuffs}")
        append("\n  DUPLICATE sdk rows: ${capped(diff.duplicateSdkOutpoints)}")
        append("\n  sdk-only (${diff.sdkOnly.size}): ")
        append(capped(diff.sdkOnly.map { "${it.outpoint}=${it.valueDuffs}" }))
        append("\n  dashj-only (${diff.dashjOnly.size}): ")
        append(capped(diff.dashjOnly.map { "${it.outpoint}=${it.valueDuffs}" }))
        append("\n  value-mismatch (${diff.valueMismatched.size}): ")
        append(capped(diff.valueMismatched.map { (o, s, d) -> "$o sdk=$s dashj=$d" }))
    }
}

/** Per-list cap of [l1OutpointDiffLog] (the totals still cover everything). */
internal const val DIFF_LOG_MAX_ENTRIES = 50

// ── Auto-reset decision (pure) ────────────────────────────────────────

/**
 * Whether dashj's initial sync is GENUINELY complete for the purpose of
 * the inflated-mismatch auto-reset rule — pure, host-testable.
 *
 * ## Why the rule needs this gate (live incident, 02:38–02:42)
 *
 * The probe's `synced=` bit ([ParityReport.sdkSynced]) is the SDK SHADOW
 * chain's own SPV state ([ShadowSyncProgress.synced]) — the rule never
 * consulted any dashj-side sync signal at all. After a restore-from-seed
 * the SDK correctly discovered the wallet's full 12.08713251 DASH / 1044+
 * txs in ~3 minutes while dashj was still REPLAYING its chain download
 * (balance climbing from ~0), so `sdk > dashj` held for 3 consecutive
 * probes and the decider hard-reset a CORRECT SDK state — wiping tx
 * records and stranding the balance row (the watermark-strand state that
 * later forced a full wallet re-creation).
 *
 * ## The signal chosen
 *
 * dashj's in-memory chain head (`Wallet.lastBlockSeenHeight`, stamped on
 * every best-chain block dashj processes — it sits at the replay position
 * during a replay/initial download) compared against the shadow SPV's own
 * best knowledge of the network tip
 * ([ShadowSyncProgress.bestKnownTipHeight] — live SYNCED snapshots carry
 * header heights; the [ShadowResetDecider] reset-aftermath detector
 * already relies on that). Both engines see the same network, so when
 * both are genuinely synced the two heights agree within a block or two;
 * during a dashj replay dashj sits thousands of blocks behind. Chosen
 * over the Room-persisted `BlockchainState.replaying/percentageSync`
 * because it needs no new collaborator (the [L1ShadowSource] seam already
 * wraps the dashj wallet), cannot be stale (no persistence round-trip),
 * and directly measures the very quantity the rule mis-read: how far
 * dashj's view of the chain actually reaches.
 *
 * Conservative on missing evidence: an unknown dashj head or an SDK
 * snapshot without header heights returns false — suppressing the reset
 * (it only DELAYS a genuine reset until the next height-carrying probe,
 * whereas firing early destroys correct state, the exact live failure).
 * Streak stability across the 3-probe window is the caller's existing
 * consecutive-probe counter: any not-caught-up probe zeroes the streak.
 */
internal fun isDashjChainCaughtUp(
    dashjChainHeadHeight: Int?,
    sdkBestKnownTipHeight: Long,
    toleranceBlocks: Int = DASHJ_TIP_TOLERANCE_BLOCKS
): Boolean =
    dashjChainHeadHeight != null && sdkBestKnownTipHeight > 0 &&
        dashjChainHeadHeight >= sdkBestKnownTipHeight - toleranceBlocks

/**
 * How far dashj's chain head may trail the shadow SPV's network tip and
 * still count as caught up ([isDashjChainCaughtUp]): both engines track
 * the same network tip when synced, but block propagation and probe
 * timing skew them by a block or so momentarily.
 */
internal const val DASHJ_TIP_TOLERANCE_BLOCKS = 2

/**
 * What a parity probe is allowed to do right now.
 *
 * @property probe run the comparison at all (publish [ParityReport],
 *   record the streak, log the ticker).
 * @property driveVerification let the result move
 *   [L1ShadowSyncService.verificationStatus] (which the shielded-transfer
 *   screen renders and the funding gate reads).
 * @property allowSelfHeal let [ShadowResetDecider] act on the result — up
 *   to and including a full SDK-wallet rebuild.
 */
internal data class ParityProbePolicy(
    val probe: Boolean,
    val driveVerification: Boolean,
    val allowSelfHeal: Boolean
)

/**
 * WHEN PARITY IS MEANINGFUL. The harness compares the SDK's L1 view
 * against dashj's; that only says anything while dashj is a live, syncing
 * engine.
 *
 * - NOT COMMITTED (dual-run): dashj is the primary engine and the wallet
 *   of record. Parity is the whole point — it gates the cutover — so
 *   everything is allowed, exactly as before.
 * - COMMITTED + diagnostic ON: the tester deliberately un-held dashj
 *   (`DASHJ_SYNC_DIAGNOSTIC`), so the comparison is real and worth
 *   showing in Tools — but dashj is a BACKUP, catching up from behind,
 *   and the SDK is the wallet of record. So the probe runs and publishes,
 *   while a disagreement must NOT move the user-facing verification
 *   status and must NOT trigger a self-heal that would destroy the
 *   authoritative SDK ledger on the word of a still-syncing observer.
 * - COMMITTED + diagnostic OFF: dashj is HELD. Its balance is frozen at
 *   the cutover snapshot, so the first receive after the flip makes the
 *   verdict permanently MISMATCH. Probing here measures nothing: it
 *   pinned `verificationStatus` at PROBING forever (the shielded screen's
 *   "Almost done" that never clears) and fed a guaranteed-failing
 *   comparison to the rebuild decider. Do not probe.
 *
 * Pure — host-testable.
 */
internal fun parityProbePolicy(
    cutoverCommitted: Boolean,
    dashjDiagnosticEnabled: Boolean
): ParityProbePolicy = when {
    !cutoverCommitted -> ParityProbePolicy(probe = true, driveVerification = true, allowSelfHeal = true)
    dashjDiagnosticEnabled -> ParityProbePolicy(probe = true, driveVerification = false, allowSelfHeal = false)
    else -> ParityProbePolicy(probe = false, driveVerification = false, allowSelfHeal = false)
}

/**
 * Decides when a persistent parity mismatch warrants a ONE-TIME automatic
 * SELF-HEAL — a full SDK-wallet REBUILD
 * ([L1ShadowSyncService.recoverByRecreatingWallet]) — from the probe
 * stream plus one context bit
 * ([scanLooksComplete][ShadowSyncProgress.scanLooksComplete]).
 *
 * ## Why the rebuild, not the SPV-only reset (the device evidence)
 *
 * The predecessor of this rule hard-reset the shadow SPV on an inflated
 * mismatch (stop SPV, delete the dataDir, clear the L1 rows, rescan from
 * birth). On device that reset RAN and the +0.01 DASH inflation SURVIVED
 * it ("shadow state corrupt after reset — SDK bug"). That is the decisive
 * clue: the bad balance does NOT live in the SPV scan data (headers /
 * filters / TXO rows) the reset wipes — it lives in the SDK's WALLET
 * LEDGER (the Rust key-wallet / persisted `WalletMetadata` state), which
 * the SPV-only reset leaves untouched (its own log even said "the
 * in-memory Rust wallet state is only fully rebuilt on the next app
 * start"). The corrective action therefore has to rebuild the WALLET, not
 * just the scan:
 *
 * ## RETIRED AS AN ACTION (2026-09-16): the verdict is advisory
 *
 * [Decision.REBUILD_WALLET] is now LOGGED, never executed. On the emulator
 * upgrade test (docs/upgrade-memory-and-sync-plan.md §10, finding 8) it
 * fired on an inflated SDK balance three probes after the SDK first
 * reached tip, removed the SDK wallet, deleted the SPV data dir and
 * rescanned from genesis with no user involvement. Under the no-fallback
 * cutover policy (§12) the SDK wallet is the ledger of record on every
 * install from its first launch; wiping it on the word of a dashj engine
 * that is itself catching up is not a self-heal. The decider and its table
 * are kept so the evidence still lands in the log and the support report;
 * [L1ShadowDebugReset] remains the manual path. The text below describes
 * what the verdict USED to do.
 *
 * ## The self-heal (retired): one full SDK-wallet rebuild, then stand down
 *
 * On a persistent mismatch (either direction) the decider fires
 * [Decision.REBUILD_WALLET] exactly ONCE per process. The service ran
 * [L1ShadowSyncService.recoverByRecreatingWallet]: unbind the SDK wallet
 * and clear ALL SDK-side persistence for it (the full `removeAppWallet`
 * cascade — Room wallet/identity/TXO/address/shielded rows INCLUDING the
 * `syncedHeight` watermark, the Keystore-backed `WalletStorage` COPY of
 * the seed, and the native wallet handle), delete the SPV dataDir, then
 * RE-BIND from the RETAINED wallet seed ([SdkWalletBinder.bindInBackground]
 * with the same non-interactive unlock as startup) — `createWallet`
 * re-derives the SAME deterministic wallet id from the same seed and
 * re-scans from birth into genuinely fresh ledger state. This runs on the
 * ordinary parity-probe loop, so a user who simply INSTALLS the updated
 * build self-heals automatically — no manual reset / restore / debug
 * broadcast needed.
 *
 * NON-DESTRUCTIVE to user data: every step touches SDK-owned state ONLY.
 * The dashj wallet (the L1 source of truth holding the user's funds), the
 * user's seed, and their keys are never reached by any collaborator on
 * this path ([recoverByRecreatingWallet]'s KDoc has the full safety
 * proof) — the canonical seed lives encrypted in the dashj wallet and the
 * rebind re-stores the SDK's copy from freshly-decrypted words.
 *
 * If the inflation/deficit SURVIVES the rebuild too (a fresh
 * post-rebuild resync still mismatches for [requiredConsecutiveProbes]
 * probes), the decider fires [Decision.STAND_DOWN] once: this is a
 * DETERMINISTIC SDK ledger bug that no APK-side self-heal can fix — the
 * service logs LOUDLY (upstream rust dash-spv / key-wallet ticket), marks
 * verification FAILED, and does NOT rebuild again (dashj stays primary;
 * the parity gate already blocks the cutover — the correct safety). No
 * churn.
 *
 * The rebuild latch is SHARED across both mismatch directions: one full
 * wallet rebuild fixes the ledger regardless of which way it was wrong,
 * and a second rebuild would only churn. A plain DEFICIT (`sdk < dashj`
 * with `sdkTxCount > 0` or an incomplete scan) is the classic SDK
 * scan-gap bug class the harness must SURFACE, not act on — it only logs
 * the MISMATCH (Decision.NONE), unchanged.
 *
 * ## Decision table (evaluated per probe; `empty deficit` = synced
 * mismatch with sdk < dashj AND sdkTxCount == 0 AND scanLooksComplete)
 *
 * | probe state                     | consecutive | prior action this process | decision |
 * |---------------------------------|-------------|----------------------------|----------|
 * | not synced                      | streaks → 0 | —                          | NONE |
 * | synced, balances match          | streaks → 0 | —                          | NONE |
 * | sdk > dashj, dashj NOT caught up| streaks → 0 | —                          | NONE (dashj mid-sync/replay — see [isDashjChainCaughtUp]) |
 * | sdk > dashj, recent self-spend  | streaks → 0 | —                          | NONE (legitimate self-spend inflation) |
 * | inflated (sdk > dashj)          | < threshold | —                          | NONE |
 * | inflated                        | ≥ threshold | no rebuild yet             | REBUILD_WALLET (once) |
 * | inflated                        | ≥ threshold | rebuild ran               | STAND_DOWN (once), then NONE |
 * | deficit, sdkTx > 0 or scan open | streaks → 0 | —                          | NONE (MISMATCH log only) |
 * | empty deficit                   | < threshold | —                          | NONE |
 * | empty deficit                   | ≥ threshold | no rebuild yet             | REBUILD_WALLET (once) |
 * | empty deficit                   | ≥ threshold | rebuild ran               | STAND_DOWN (once), then NONE |
 *
 * Each acting verdict fires at most once per process (per decider
 * instance): one REBUILD_WALLET (shared across directions), one
 * STAND_DOWN. After the rebuild the shadow re-scans, so `synced=false`
 * probes zero both streaks; only a FULL post-rebuild resync that still
 * shows the mismatch for [requiredConsecutiveProbes] probes reaches the
 * stand-down rows.
 */
internal class ShadowResetDecider(
    private val requiredConsecutiveProbes: Int = RESET_CONSECUTIVE_PROBES
) {
    enum class Decision { NONE, REBUILD_WALLET, STAND_DOWN }

    private var consecutiveInflated = 0
    private var consecutiveEmptyDeficit = 0
    private var rebuildIssued = false
    private var standDownReported = false

    fun onProbe(
        report: ParityReport,
        scanLooksComplete: Boolean = false,
        // A flag-gated SDK L1 send (Phase 5b, SdkL1SendService) was broadcast recently.
        // A self-spend legitimately INFLATES the SDK view for minutes: the SDK's
        // compact-filter SPV only applies the spend once it is MINED and filter-scanned,
        // while dashj's bloom filters see the mempool tx within seconds and drop its
        // ESTIMATED balance immediately — so sdk > dashj until the next block lands.
        // Rebuilding healthy shadow state on that evidence would be wrong, so inflated
        // streaks are zeroed while the marker is fresh. The DEFICIT direction needs no
        // guard: the empty-deficit signature requires sdkTxCount == 0, which is impossible
        // right after a send from a wallet whose parity-gated (non-zero, TXO-backed)
        // balance just funded the spend.
        recentSelfSpendMarker: Boolean = false,
        // dashj's initial sync is GENUINELY complete (chain head at the network tip — see
        // isDashjChainCaughtUp). The INFLATED direction is meaningless while dashj is still
        // replaying/downloading: its balance is climbing toward the truth, so a correct SDK
        // view trivially reads sdk > dashj (the live 02:38 incident — a hard reset wiped a
        // CORRECT SDK state mid-replay). Not-caught-up probes zero the inflated streak, which
        // also enforces stability across the consecutive-probe window. Defaults to true so
        // callers with no dashj sync signal keep the pre-gate semantics (a genuinely inflated
        // view with both engines synced must still self-heal). The DEFICIT direction is NOT
        // gated: its empty-deficit signature is about SDK-side scan state, not dashj's.
        dashjChainCaughtUp: Boolean = true
    ): Decision {
        val mismatch = report.sdkSynced && !report.balancesMatch
        val inflated = mismatch && report.sdkDuffs > report.dashjDuffs &&
            !recentSelfSpendMarker && dashjChainCaughtUp
        val emptyDeficit = mismatch && report.sdkDuffs < report.dashjDuffs &&
            report.sdkTxCount == 0 && scanLooksComplete

        if (!inflated) consecutiveInflated = 0
        if (!emptyDeficit) consecutiveEmptyDeficit = 0

        if (inflated) {
            consecutiveInflated++
            if (consecutiveInflated < requiredConsecutiveProbes) return Decision.NONE
            return rebuildOrStandDown()
        }
        if (emptyDeficit) {
            consecutiveEmptyDeficit++
            if (consecutiveEmptyDeficit < requiredConsecutiveProbes) return Decision.NONE
            return rebuildOrStandDown()
        }
        return Decision.NONE
    }

    /**
     * One full SDK-wallet REBUILD self-heal per process, then STAND DOWN if
     * the mismatch survives it — the shared once-per-process latch for both
     * mismatch directions.
     */
    private fun rebuildOrStandDown(): Decision = when {
        !rebuildIssued -> {
            rebuildIssued = true
            // The rebuild stops this probe loop and re-scans from birth, so
            // both streaks must restart clean — a fresh post-rebuild resync
            // is what earns the STAND_DOWN verdict.
            consecutiveInflated = 0
            consecutiveEmptyDeficit = 0
            Decision.REBUILD_WALLET
        }
        !standDownReported -> {
            standDownReported = true
            Decision.STAND_DOWN
        }
        else -> Decision.NONE
    }

    companion object {
        /** Synced mismatch probes required before acting (either direction). */
        internal const val RESET_CONSECUTIVE_PROBES = 3
    }
}

/**
 * Once-per-process restart decision for the parity-probe watchdog: the
 * probe loop was observed dying silently in the field (no `L1Parity` log
 * for an hour — an uncaught loop error or a cancelled scope). If the
 * heartbeat ([lastHeartbeatMs], stamped at the top of every probe-loop
 * iteration) goes stale for [stallThresholdMs] while the service believes
 * it is running, the watchdog restarts the loop ONCE per process
 * ([Decision.RESTART]); a second stall reports [Decision.EXHAUSTED] once
 * (ERROR, stand down) and everything after that is silent. Pure, so the
 * restart-once semantics are host-JVM unit-testable.
 */
internal class ProbeWatchdogDecider(
    private val stallThresholdMs: Long = L1ShadowSyncService.PROBE_STALL_THRESHOLD_MS
) {
    enum class Decision { NONE, RESTART, EXHAUSTED }

    private var restartIssued = false
    private var exhaustedReported = false

    fun onCheck(nowMs: Long, lastHeartbeatMs: Long): Decision {
        if (nowMs - lastHeartbeatMs < stallThresholdMs) return Decision.NONE
        return when {
            !restartIssued -> {
                restartIssued = true
                Decision.RESTART
            }
            !exhaustedReported -> {
                exhaustedReported = true
                Decision.EXHAUSTED
            }
            else -> Decision.NONE
        }
    }
}

/**
 * Judges a filter-stall restart by its OUTCOME, not by whether the restart
 * call returned (QA D-901b, 2026-09-28).
 *
 * The watchdog used to log "engine restart succeeded" the moment the new
 * engine started. In QA run 9 it logged that twice against a filter cursor
 * that never left 948,000: the restart worked and the wedge did not care.
 * A restarted engine resumes from its durable watermark, often BELOW the
 * stuck height, so "the cursor moved" is not recovery either; only passing
 * the stuck height is.
 *
 * - [onRestarted] arms a verdict for the restart that just started.
 * - [onProgress] returns [Verdict.Recovered] the first time the cursor
 *   passes the stuck height.
 * - [onStallDecision] returns [Verdict.NotRecovered] when the watchdog is
 *   about to act on a stall again (another restart, or standing down) and
 *   the cursor has not passed it. [Verdict.NotRecovered.sameHeight] marks
 *   the deterministic shape: re-walked and wedged at the SAME height again.
 *
 * Pure apart from its own lock, so the semantics are host-JVM testable.
 */
internal class FilterStallRestartVerifier {
    sealed class Verdict {
        abstract val stuckAt: Long
        abstract val elapsedMs: Long

        data class Recovered(override val stuckAt: Long, val nowAt: Long, override val elapsedMs: Long) : Verdict()

        data class NotRecovered(
            override val stuckAt: Long,
            val nowAt: Long,
            override val elapsedMs: Long,
            val sameHeight: Boolean,
            /** Consecutive restarts that ended NotRecovered at this same stuck height, this one included. */
            val consecutiveAtThisHeight: Int
        ) : Verdict()
    }

    private var pendingStuckAt: Long = -1L
    private var restartedAtMs: Long = 0L
    private var lastFailedStuckAt: Long = -1L
    private var failuresAtLastHeight: Int = 0

    @Synchronized
    fun onRestarted(stuckAt: Long, nowMs: Long) {
        pendingStuckAt = stuckAt
        restartedAtMs = nowMs
    }

    @Synchronized
    fun onProgress(filterHeight: Long, nowMs: Long): Verdict? {
        if (pendingStuckAt < 0 || filterHeight <= pendingStuckAt) return null
        val verdict = Verdict.Recovered(pendingStuckAt, filterHeight, nowMs - restartedAtMs)
        pendingStuckAt = -1L
        lastFailedStuckAt = -1L
        failuresAtLastHeight = 0
        return verdict
    }

    @Synchronized
    fun onStallDecision(filterHeight: Long, nowMs: Long): Verdict? {
        if (pendingStuckAt < 0) return null
        if (filterHeight > pendingStuckAt) return onProgress(filterHeight, nowMs)
        val stuckAt = pendingStuckAt
        failuresAtLastHeight = if (lastFailedStuckAt == stuckAt) failuresAtLastHeight + 1 else 1
        lastFailedStuckAt = stuckAt
        pendingStuckAt = -1L
        return Verdict.NotRecovered(
            stuckAt = stuckAt,
            nowAt = filterHeight,
            elapsedMs = nowMs - restartedAtMs,
            sameHeight = filterHeight == stuckAt,
            consecutiveAtThisHeight = failuresAtLastHeight
        )
    }
}

/**
 * Restart decision for the FILTER-STALL watchdog (MO-1022).
 *
 * ## The failure this exists for
 *
 * Measured on a Samsung A53 / Android 16, build 12000012, upgrading the
 * "job flower" mainnet wallet (6,787 txs, 1,177 matched blocks). The SDK's
 * SPV engine parked 2,971 blocks short of the tip and never recovered:
 *
 * ```
 * Filters: Syncing 2538000/2540971 (99.9%) stored:2540971, downloaded: 0, last_activity: 240s
 * Blocks:  WaitForEvents ... requested: 933, downloaded: 928,          last_activity: 239s
 * ```
 *
 * Every filter was already on disk (`stored` == target), so nothing was
 * waiting on the network for filters. The block fetcher had 933 requests
 * out and 928 answers back — **five blocks that never arrived** — and its
 * download coordinator had already spent its retry ladder (108 first
 * attempts, 61 second, 19 third, 1 fourth) and stood down. Filter
 * processing cannot pass a block it is still waiting for, so the scan
 * froze. Observed frozen for 44 minutes, then a process relaunch moved it
 * 45,000 blocks in 90 seconds before it hit the same wall again. The user
 * sees "99%" forever.
 *
 * ## Why this is filter-specific rather than reusing the idle detector
 *
 * [de.schildbach.wallet.service.isSyncIdle] samples four counters —
 * filters, headers, masternode list, tx events — and calls it idle only
 * when NONE advance. During this stall HEADERS KEPT ADVANCING, because new
 * blocks kept arriving and being chained (2540967 -> 2540974 while the
 * filters sat still), and chainlocks kept validating. A multi-counter idle
 * rule therefore reads the engine as healthy and never fires. The filter
 * cursor is the only counter that tells the truth here.
 *
 * ## The rule
 *
 * Arm only when filters are demonstrably BEHIND (`filterTarget > 0 &&
 * filterHeight < filterTarget`) — at or past target there is nothing to
 * stall on, and before the target is known there is nothing to measure.
 * Restart when that cursor has not moved for [stallThresholdMs], at most
 * [maxRestarts] times per process, then report [Decision.EXHAUSTED] once
 * and stay quiet. Pure, so the arming, the reset-on-progress and the
 * give-up semantics are host-JVM unit-testable.
 */
internal class FilterStallWatchdogDecider(
    private val stallThresholdMs: Long = L1ShadowSyncService.FILTER_STALL_THRESHOLD_MS,
    private val maxRestarts: Int = L1ShadowSyncService.FILTER_STALL_MAX_RESTARTS,
    /** How long a reported final-batch shape suppresses restarts before falling through. */
    private val finalBatchRestartHoldMs: Long = L1ShadowSyncService.FINAL_BATCH_RESTART_HOLD_MS
) {
    /**
     * [SDK_FINAL_BATCH] is a REPORT, not an action: the stall has been
     * identified as the `dash_spv` final-partial-batch defect (§34), for which
     * a restart is both useless and expensive. See [isFinalBatchSignature].
     */
    enum class Decision { NONE, RESTART, EXHAUSTED, SDK_FINAL_BATCH }

    private var lastHeight: Long = -1L
    private var lastAdvanceMs: Long = 0L
    private var restartsIssued = 0
    private var exhaustedReported = false
    private var finalBatchReported = false
    /** When [Decision.SDK_FINAL_BATCH] was last reported; the restart hold is measured from here. */
    private var finalBatchReportedAtMs = 0L

    /**
     * True while the watchdog has STOOD DOWN on a wedge: every restart it was
     * willing to spend is gone and the cursor is still confirmed stalled (the
     * [Decision.EXHAUSTED] report, or a later stall past the threshold with
     * the budget already spent). Cleared the moment the cursor moves, the scan
     * stops being behind, or the wallet-event stream shows the engine alive.
     * Read by the blockchain service from another thread: a wedged engine is
     * no reason to keep the CPU awake — and the moment it clears, the replay
     * needs the CPU back at once ([standDownClears]).
     */
    var standingDown: Boolean
        get() = _standingDown.value
        private set(value) {
            synchronized(transitionLock) {
                if (_standingDown.value != value) {
                    _standingDown.value = value
                    if (!value) _standDownClears.value = _standDownClears.value + 1
                }
            }
        }
    private val transitionLock = Any()
    private val _standingDown = MutableStateFlow(false)
    private val _standDownClears = MutableStateFlow(0L)

    /**
     * How many times [standingDown] has gone from true to false — counted, not
     * mirrored, so a clear is never lost to conflation. A `StateFlow<Boolean>`
     * of the flag collapses clear → re-wedge → clear into the value a delayed
     * collector already saw, and the recovery after the second wedge went
     * unnoticed. This only ever increases: any change a collector sees means
     * at least one clear happened since its last look.
     */
    val standDownClears: StateFlow<Long> = _standDownClears.asStateFlow()

    /** The filter cursor the watchdog stood down at; written before [standingDown] goes true. */
    @Volatile
    private var stoodDownAtHeight: Long = -1L

    private fun standDownAt(filterHeight: Long) {
        stoodDownAtHeight = filterHeight
        standingDown = true
    }

    /**
     * The event-driven half of the clear. [onCheck] runs on the watchdog's
     * one-minute delay, which (like ACTION_TIME_TICK) only advances while the
     * CPU is awake, so a recovery noticed there could wait out several brief
     * wakes with the replay unprotected. The progress feed and the wallet-event
     * tap see the engine move as it happens: a filter cursor off the height the
     * watchdog stood down at, or any wallet event (the same liveness rule
     * [onCheck] applies), ends the stand-down at once. Only [standingDown] is
     * touched; [onCheck] re-times the next spell itself. A 0 height is a
     * snapshot with no filter position (IDLE / CONNECTING), not movement.
     *
     * Synchronized with [onCheck], because the read and the clear must be one
     * step (PastaClaw on #1632). Otherwise a callback could read an old
     * stand-down, a check could stand down again for a newer wedge, and the
     * callback's clear would then end that one: a clear [standDownClears]
     * reports, which re-takes the replay wake lock on a wedged engine.
     */
    @Synchronized
    fun onFilterProgress(filterHeight: Long) {
        if (standingDown && filterHeight > 0L && filterHeight != stoodDownAtHeight) standingDown = false
    }

    /** See [onFilterProgress]. */
    @Synchronized
    fun onWalletEvent() {
        if (standingDown) standingDown = false
    }

    /**
     * The engine stopped. [onCheck] only runs while it is up, so without this
     * a wedge of the previous run would still read as current after a restart,
     * until the new run's first check. The restart budget is NOT reset: it is
     * per process, and a re-wedge sets [standingDown] again on its own.
     *
     * The stall TIMING is per run, so it is dropped too. Kept, a run restarted
     * at the height the last one stood down at reads as "same cursor, still
     * since long ago" on its first check, and stands down again within a
     * minute — the replay losing its wake lock with none of the stall window
     * spent. Synchronized with [onCheck]: a check still in flight on the
     * cancelled watchdog cannot write the old run's baseline back after this.
     */
    @Synchronized
    fun onEngineStopped() {
        lastHeight = -1L
        lastAdvanceMs = 0L
        standingDown = false
    }

    /**
     * The threshold the last decision was taken against, and how long the
     * cursor had actually sat still. Exposed so the log can state what
     * happened instead of a constant — the two tiers mean the constant is
     * no longer the answer.
     */
    var lastThresholdMs: Long = 0L
        private set
    var lastStillMs: Long = 0L
        private set

    /**
     * The wait before attempt [attempt], zero-based: 10 / 20 / 30 minutes.
     *
     * The backoff stands, because with a flat threshold the spacing between
     * restarts IS the threshold and a short one spends the whole budget
     * inside a single normal pause (measured at 90 s: three restarts and
     * EXHAUSTED in under seven minutes, against a 6 min 32 s benign pause on
     * the same device).
     *
     * A FAST FIRST RUNG WAS TRIED AND WITHDRAWN. Three minutes when a restart
     * looked cheap, judged by `filterTarget - walletSyncedHeight`. It was the
     * wrong signal: `walletSyncedHeight` is the engine's IN-MEMORY committed
     * cursor (`_engineWalletSyncedHeight`, fed from the event stream), while
     * a restart resumes from the DURABLE `WalletEntity.syncedHeight` in the
     * SDK's database — the value [L1ShadowSyncService.stop]'s own diagnostic
     * warns can trail by up to 155,000 blocks.
     *
     * Observed on a Samsung SM-S901U, 2026-09-19: the gap read 4,741 blocks,
     * the tier called it cheap and restarted at three minutes, and the engine
     * resumed 20,000 blocks lower — re-walking to the tip, stalling, and
     * restarting again. A loop, and worse than leaving it alone, because the
     * same stall had cleared itself in 2–7 minutes on every earlier run.
     *
     * One favourable sample (47 s, a 1-block gap) is what made the tier look
     * justified. It does not generalise. A fast first attempt needs the
     * durable watermark, not a proxy for it.
     */
    internal fun waitBeforeAttempt(attempt: Int): Long = when (attempt) {
        0 -> stallThresholdMs
        1 -> stallThresholdMs * 2
        else -> stallThresholdMs * 3
    }

    /**
     * @param filterHeight the engine's current filter cursor.
     * @param filterTarget the height it is scanning toward; 0 when unknown.
     * @param lastWalletEventMs when the engine last delivered ANY wallet
     *   event, or 0 when none has been seen since the start. This is the
     *   liveness signal that separates the two ways the cursor can sit
     *   still — see the note below.
     * @param walletSyncedHeight the DURABLE watermark a restart would resume
     *   from. INFORMATIONAL ONLY: this decision does not read it, and the wait
     *   comes from [waitBeforeAttempt], which sees only the attempt number. It
     *   is threaded through so the caller can log what the restart it is about
     *   to issue will COST. It did once select a fast first rung; that rung was
     *   withdrawn, because the value it was read from is the in-memory cursor,
     *   not this one. 0 when unknown.
     */
    @Synchronized
    fun onCheck(
        nowMs: Long,
        filterHeight: Long,
        filterTarget: Long,
        lastWalletEventMs: Long,
        walletSyncedHeight: Long = 0L
    ): Decision {
        val behind = filterTarget > 0 && filterHeight < filterTarget
        if (!behind) {
            // Caught up, or the target is not known yet. Nothing to stall on,
            // and the next spell of being behind must be timed from scratch.
            lastHeight = -1L
            standingDown = false
            return Decision.NONE
        }
        if (filterHeight != lastHeight) {
            lastHeight = filterHeight
            lastAdvanceMs = nowMs
            standingDown = false
            // A moving cursor ends the park. The final-batch report is PER
            // PARK, not per process: the next park earns its own report and
            // its own restart hold. (CodeRabbit on #1568: as a process-lifetime
            // latch this silenced every later restart, including for a
            // different, recoverable wedge in the same range.)
            finalBatchReported = false
            finalBatchReportedAtMs = 0L
            return Decision.NONE
        }
        // BACKOFF, not a constant. The wait before attempt N is not the same
        // as the wait before attempt N+1, because those two waits answer
        // different questions.
        //
        // The FIRST wait asks "is this a pause or a wedge?", and it has to be
        // long enough to outlast a benign pause. The longest benign one
        // measured is 6 min 32 s (§34), so 10 minutes. A fast rung for the
        // near-tip case was tried and WITHDRAWN: it judged a restart cheap
        // from walletSyncedHeight, which is the engine's in-memory cursor,
        // while a restart actually resumes from the DURABLE watermark —
        // stop()'s diagnostic recorded that trailing by up to 155,000 blocks,
        // so "cheap" was wrong by a re-walk, and the Samsung looped on it.
        //
        // Every LATER wait asks "did the last restart achieve anything?", and
        // there the risk is the opposite one: with a flat threshold the
        // spacing between restarts IS the threshold, so a short one spends
        // the whole budget inside a single normal pause. Measured on the same
        // device with the threshold at 90 s: restarts at 18:21, 18:24, 18:26,
        // EXHAUSTED by 18:28 — the watchdog stood down for the process in
        // under seven minutes, and the longest BENIGN pause we have measured
        // is 6 min 32 s. Backing off keeps the budget alive across the whole
        // session instead of burning it in one spell.
        val threshold = waitBeforeAttempt(restartsIssued)
        if (nowMs - lastAdvanceMs < threshold) return Decision.NONE
        lastThresholdMs = threshold
        lastStillMs = nowMs - lastAdvanceMs
        // A STILL CURSOR IS NOT A STOPPED ENGINE. Observed on a Samsung
        // SM-S901U, 2026-09-19 (§34): the cursor sat at 1,555,999 for
        // 6 min 32 s and then recovered UNAIDED, persisting 1556842 ->
        // 1556845 in 130 ms and going SYNCED. A restart in that window would
        // have torn down an engine that was about to finish.
        //
        // So a restart requires the cursor to be still AND the event stream
        // to have gone quiet for the same window. Events still arriving means
        // alive.
        //
        // HOW MUCH THIS BUYS, HONESTLY: not that case. An earlier revision of
        // this comment claimed the SDK logged `wallet-event batch: folded=N`
        // throughout that stall with only the watermark write blocked behind a
        // contended dash-sdk.db connection. That was a misreading of the logs
        // — the event stream had stopped too, and under instrumentation the
        // database is idle during a stall (§34.3, §34.4). The real cause was a
        // final partial filter batch holding its own commit on blocks it never
        // received, which this gate does not detect. The gate is kept as a
        // cheap guard against the case it names; the BACKOFF above is what
        // limits the damage when a stall is one the watchdog cannot cure.
        if (lastWalletEventMs > 0L && nowMs - lastWalletEventMs < threshold) {
            standingDown = false
            return Decision.NONE
        }
        // A CONFIRMED stall, so it is now worth asking WHICH stall — because for
        // the one we have root-caused, restarting is the wrong move twice over.
        if (isFinalBatchSignature(filterHeight, filterTarget)) {
            if (!finalBatchReported) {
                finalBatchReported = true
                finalBatchReportedAtMs = nowMs
                return Decision.SDK_FINAL_BATCH
            }
            // The signature is a DISTANCE heuristic, not proof (see
            // isFinalBatchSignature): a different, recoverable wedge inside the
            // same range looks identical from here. So the suppression is
            // BOUNDED: for finalBatchRestartHoldMs after the report a restart is
            // withheld — that is the window a real final-batch park clears in
            // on its own, and a restart inside it re-walks for nothing. Past
            // it, the stall falls through to the ordinary restart ladder below,
            // backoff included, because by then "the chain will re-cut the
            // boundary" has had every chance and the cost of being wrong has
            // flipped: an engine that stays wedged for half an hour is one a
            // restart might actually help. (CodeRabbit on #1568: "retain the
            // diagnostic report but allow a restart after a longer threshold".)
            if (nowMs - finalBatchReportedAtMs < finalBatchRestartHoldMs) return Decision.NONE
        }
        return when {
            restartsIssued < maxRestarts -> {
                restartsIssued++
                // Re-baseline: the restart gets a full window to show progress
                // before it is judged again.
                lastAdvanceMs = nowMs
                Decision.RESTART
            }
            !exhaustedReported -> {
                exhaustedReported = true
                standDownAt(filterHeight)
                Decision.EXHAUSTED
            }
            else -> {
                // The budget is per process: a later wedge gets no restart and
                // no second report, but it is still a wedge.
                standDownAt(filterHeight)
                Decision.NONE
            }
        }
    }

    /**
     * Whether a confirmed stall carries the shape of the `dash_spv`
     * final-partial-batch defect (plan §34), for which a restart must NOT be
     * issued.
     *
     * `dash_spv` commits filters in `BATCH_PROCESSING_SIZE` = 5,000-block
     * batches, in order, and the LAST batch runs from the last boundary to the
     * tip. Before it commits that batch the engine runs its committed-range
     * sweep — every filter since wallet birth re-tested against the scripts
     * derived during the scan, inline on the filter task, with no persisted
     * progress (plan §34, corrected 2026-09-22) — and until that finishes
     * `committed_height` — which is what [filterHeight] is — parks inside one
     * batch of the target. That bound is the signature: a stall of this kind is
     * always LESS than 5,000 blocks short.
     *
     * Restarting there is wrong on both counts at once, which is why this is
     * worth a special case rather than a tier:
     *
     * - **Useless.** A restart throws the walk away and begins it again from
     *   birth (§34.2 — observed across four restarts on 2026-09-21; the one
     *   that appeared to help was a sweep completing, not the restart).
     * - **Expensive.** A restart resumes from the DURABLE watermark, not from
     *   this cursor — [L1ShadowSyncService.stop]'s own diagnostic has recorded
     *   that trailing by up to 155,000 blocks. So the cost is a re-walk, paid
     *   to achieve nothing. This is the same miscosting that sank the fast
     *   near-tip rung; the conclusion just runs the other way.
     *
     * THE WEAKNESS, STATED. 5,000 is `dash_spv`'s internal constant, read from
     * its source, not anything the FFI publishes. If the SDK retunes it this
     * predicate silently widens or narrows, and the app cannot tell. The clean
     * discriminator would be "every filter STORED but not committed", which is
     * unambiguous and costs no magic number — but `stored_height` is not
     * exposed through `SpvSyncProgressData`. Asking for it is a request on the
     * `dash_spv` issue; until then this bound is the best available proxy.
     *
     * The cost of a false positive is bounded: a genuine wedge within 5,000
     * blocks of the target stops receiving a restart it probably could not use
     * either, and the next process start brings the engine up regardless.
     */
    internal fun isFinalBatchSignature(filterHeight: Long, filterTarget: Long): Boolean =
        filterTarget > 0 &&
            filterHeight in 1 until filterTarget &&
            filterTarget - filterHeight < L1ShadowSyncService.SDK_FILTER_BATCH_BLOCKS
}

/**
 * Distinct wallet-relevant transaction count from the SDK's TXO rows:
 * every tx that FUNDED one of the wallet's TXOs plus every tx that SPENT
 * one. Pure (hex-keyed dedup — ByteArray has identity equality) so the
 * counting is unit-testable; mirrors what dashj's `getTransactions(false)`
 * set contains for a wallet with no dead transactions.
 */
internal fun distinctTxCount(txids: List<ByteArray?>, spendingTxids: List<ByteArray?>): Int {
    val seen = HashSet<String>()
    for (id in txids) {
        if (id != null) seen += wireHexOf(id)
    }
    for (id in spendingTxids) {
        if (id != null) seen += wireHexOf(id)
    }
    return seen.size
}

// ── Engine wallet-event tap (the instant-receive feed) ────────────────

/**
 * Neutral projection of the Rust engine's per-transaction `WalletEvent`s,
 * for the pre-block receive pipeline ([CutoverUiDataService]'s tx feed).
 *
 * ## Where these come from (the exact binding surface)
 *
 * The shared dash-spv engine's mempool tracker (ON by default —
 * `enable_mempool_tracking`) calls `process_mempool_transaction`, which
 * emits `WalletEvent::TransactionDetected` on the first off-chain
 * sighting of a wallet-relevant tx and `WalletEvent::TransactionInstantLocked`
 * when an IS lock lands on a previously-seen one
 * (`key-wallet-manager/src/process_block.rs`). Every `WalletEvent` is
 * forwarded through the FFI event-handler vtable as its Rust `Debug`
 * string (`rs-platform-wallet-ffi/src/event_handler.rs on_wallet_event`:
 * `format!("{:?}", event)`) → JNI trampoline →
 * `org.dashfoundation.dashsdk.ffi.NativeWalletEventBridge.onWalletEvent(String)`
 * → `PlatformWalletManager.syncEvents`
 * (`SharedFlow<WalletSyncEvent>`, variant `WalletSyncEvent.Generic(debug)`).
 * That debug-string `Generic` is the ONLY surface the pinned AAR exposes
 * for these two events (no typed callback slot exists), so
 * [parseL1TxEvent] extracts the display fields from it.
 */
sealed class L1TxEvent {
    /**
     * First off-chain sighting of a wallet-relevant tx: mempool
     * ([contextCode] 0) or IS-lock-first ([contextCode] 1 — the record was
     * born with `TransactionContext::InstantSend`).
     *
     * [netAmountDuffs] is the engine's own wallet-side computation —
     * `total_received - total_sent` over resolved wallet inputs/outputs
     * (the same Σin−Σout the iOS app computes app-side; here the engine
     * already did it, so no raw-byte fallback is needed).
     */
    data class Detected(
        /** DISPLAY-order (byte-reversed) txid hex — dashj `Sha256Hash.toString()` convention. */
        val txidHex: String,
        val netAmountDuffs: Long,
        /** Fee in duffs when the engine knows it (self-authored sends), else null. */
        val feeDuffs: Long?,
        /** `transactions.context` code: 0=mempool, 1=instantSend, 2=inBlock, 3=chainLocked. */
        val contextCode: Int,
        /** `transactions.direction` code: 0=in, 1=out, 2=internal, 3=coinjoin. */
        val directionCode: Int
    ) : L1TxEvent()

    /** An InstantSend lock was applied to a previously-seen tx. */
    data class InstantLocked(val txidHex: String) : L1TxEvent()
}

/*
 * Anchored field extractors for the `WalletEvent` Debug string. Anchoring
 * matters: `txid:` also appears inside the record's `Transaction` (every
 * input's `OutPoint { txid: .., vout: .. }`) and inside `InstantLock`
 * (`txid: .., cyclehash: ..`), so the record's OWN txid is matched by its
 * unique following field (`account_type` / `instant_lock`). `Txid`'s Debug
 * is `{:#}` LowerHex — `0x` + 64 display-order hex chars (dash hashes
 * print byte-reversed), which is exactly the app's rowId convention.
 */
private val TX_EVENT_RECORD_TXID = Regex("""\btxid: (?:0x)?([0-9a-fA-F]{64}), account_type:""")
private val TX_EVENT_AMOUNTS = Regex("""\bnet_amount: (-?\d+), fee: (?:Some\((\d+)\)|None)""")
private val TX_EVENT_DIRECTION = Regex("""\bdirection: (Incoming|Outgoing|Internal|CoinJoin)\b""")
private val TX_EVENT_CONTEXT = Regex("""\bcontext: (Mempool|InstantSend|InBlock|InChainLockedBlock)\b""")
private val TX_EVENT_ISLOCK_TXID = Regex("""\btxid: (?:0x)?([0-9a-fA-F]{64}), instant_lock:""")

/**
 * Parse one engine wallet-event Debug string into an [L1TxEvent], or null
 * for every other event kind (`BlockProcessed`, `SyncHeightAdvanced`,
 * `ChainLockProcessed`, …) and for anything that fails to parse — a
 * malformed event must degrade to "no instant feed" (the Room snapshot
 * pipeline still converges), never to a wrong row. Pure — host-testable.
 */
fun parseL1TxEvent(eventDebug: String): L1TxEvent? = when {
    eventDebug.startsWith("TransactionDetected") -> {
        val txid = TX_EVENT_RECORD_TXID.find(eventDebug)?.groupValues?.get(1)
        val amounts = TX_EVENT_AMOUNTS.find(eventDebug)
        val net = amounts?.groupValues?.get(1)?.toLongOrNull()
        val direction = TX_EVENT_DIRECTION.find(eventDebug)?.groupValues?.get(1)
        val context = TX_EVENT_CONTEXT.find(eventDebug)?.groupValues?.get(1)
        if (txid == null || net == null || direction == null || context == null) {
            null
        } else {
            L1TxEvent.Detected(
                txidHex = txid.lowercase(Locale.US),
                netAmountDuffs = net,
                feeDuffs = amounts.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull(),
                contextCode = when (context) {
                    "Mempool" -> 0
                    "InstantSend" -> 1
                    "InBlock" -> 2
                    else -> 3
                },
                directionCode = when (direction) {
                    "Incoming" -> 0
                    "Outgoing" -> 1
                    "Internal" -> 2
                    else -> 3
                }
            )
        }
    }
    eventDebug.startsWith("TransactionInstantLocked") ->
        TX_EVENT_ISLOCK_TXID.find(eventDebug)?.let {
            L1TxEvent.InstantLocked(it.groupValues[1].lowercase(Locale.US))
        }
    else -> null
}

/*
 * The record lists that change the wallet's transaction history, matched at
 * their FIRST occurrence: in the derived Debug order only `wallet_id`,
 * `height` and `chain_lock` (`BlockProcessed`) or `wallet_id`
 * (`TransactionsSwept`) come before them, and none has a field of these
 * names, so the first match is the event's own field. The capture is the
 * list's first non-blank character, empty for `[]`; `\s*` tolerates a
 * pretty-printed `{:#?}`.
 */
private val BLOCK_INSERTED_RECORDS = Regex("""\binserted:\s*\[\s*([^\s\]]?)""")
private val BLOCK_UPDATED_RECORDS = Regex("""\bupdated:\s*\[\s*([^\s\]]?)""")
private val SWEPT_TXIDS = Regex("""\btxids:\s*\[\s*([^\s\]]?)""")

/**
 * Whether one engine wallet-event Debug string changed the wallet's
 * transaction history in a way the instant-receive parser [parseL1TxEvent]
 * does not see (it deliberately drops both variants: that feed only wants
 * first sightings and IS locks) — `key-wallet-manager/src/events.rs`:
 * - `BlockProcessed` with a record first stored in this block (`inserted`)
 *   or a known record this block confirmed (`updated`). Without this a
 *   confirmation would reach neither the parity findings nor their
 *   generation;
 * - `TransactionsSwept` that removed records (`txids`) the winning
 *   transaction superseded.
 *
 * False for every other variant, for a block with both lists empty — most
 * blocks, since the engine emits one per processed block, and expiring the
 * findings on each would keep parity from ever being established — and for
 * a sweep that removed nothing. An event of either kind whose lists cannot
 * be found is treated as a change: a format the parser no longer reads must
 * cost a recompute, not leave a stale verdict standing. Pure — host-testable.
 */
fun l1EventChangesTxHistory(eventDebug: String): Boolean {
    fun nonEmpty(match: MatchResult?) = match?.groupValues?.get(1)?.isNotEmpty() == true
    return when {
        eventDebug.startsWith("BlockProcessed") -> {
            val inserted = BLOCK_INSERTED_RECORDS.find(eventDebug)
            val updated = BLOCK_UPDATED_RECORDS.find(eventDebug)
            (inserted == null && updated == null) || nonEmpty(inserted) || nonEmpty(updated)
        }
        eventDebug.startsWith("TransactionsSwept") -> {
            val txids = SWEPT_TXIDS.find(eventDebug)
            txids == null || nonEmpty(txids)
        }
        else -> false
    }
}

/**
 * The `ChainLock`'s own `block_height` inside a `WalletEvent` Debug
 * string. `block_height` is the field name of
 * `dashcore::ephemerealdata::chain_lock::ChainLock` ONLY — a transaction's
 * own block height is `BlockInfo { height: .. }` and `BlockProcessed`'s is
 * `height: ..`, so this cannot match a non-chainlock number. Anchored on
 * the `chain_lock:` field so it also cannot drift onto some future field
 * that happens to be called `block_height`; `\s*` (not a literal space)
 * tolerates a pretty-printed `{:#?}` should the FFI ever switch.
 */
private val CHAIN_LOCK_HEIGHT = Regex("""\bchain_lock:\s*(?:Some\(\s*)?ChainLock\s*\{\s*block_height:\s*(\d+)""")

/**
 * The GLOBAL best-chainlocked block height carried by one engine
 * wallet-event Debug string, or null when the event carries no chainlock.
 *
 * Two variants carry one (`key-wallet-manager/src/events.rs`, both
 * `#[derive(Debug)]`):
 * - `ChainLockProcessed { .., chain_lock: ChainLock { block_height: H, .. }, .. }`
 *   — emitted by `WalletManager::apply_chain_lock` whenever the wallet's
 *   `last_applied_chain_lock` ADVANCED (replays of the same chainlock are
 *   silent). `dash-spv`'s `spawn_chainlock_wallet_dispatch` only forwards
 *   VALIDATED chainlocks, buffering the highest one during the initial
 *   sync cycle and applying it at `SyncComplete { cycle: 0 }`;
 * - `BlockProcessed { .., chain_lock: Some(ChainLock { block_height: H, .. }), .. }`
 *   — a block processed while already chainlocked.
 *
 * H is a real quorum-signed chainlock height (the proof travels with it),
 * so it is authoritative, not an inference from wallet transactions.
 *
 * LOWER BOUND, by construction: the app only learns of chainlocks the
 * engine applied while this process was running and collecting, so the
 * value trails the true network chainlock tip (it is 0 until the first
 * event of a session). Every consumer must treat "below the reported
 * height" as proven-chainlocked and everything above as merely UNKNOWN —
 * under-reporting is conservative, over-reporting would not be. Pure —
 * host-testable.
 */
fun parseL1ChainLockHeight(eventDebug: String): Int? =
    CHAIN_LOCK_HEIGHT.find(eventDebug)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

/**
 * The `height` of a `WalletEvent::SyncHeightAdvanced` Debug string —
 * "the wallet's scan cursor advanced because the filter pipeline committed
 * a batch covering blocks up to `height`" (key-wallet-manager events.rs).
 * The commit lands AFTER the batch's matched blocks were processed through
 * the wallet, so this height is the drained-through watermark the
 * caught-up predicate needs ([ShadowSyncProgress.walletSyncedHeight]).
 * Anchored on the variant name: `height:` also appears in `BlockProcessed`
 * / `BlockInfo`, which must not feed the cursor (a block's own height says
 * nothing about the batch being committed). Null for every other event and
 * for anything that fails to parse. Pure — host-testable.
 */
fun parseL1SyncHeightAdvanced(eventDebug: String): Long? =
    if (eventDebug.startsWith("SyncHeightAdvanced")) {
        SYNC_HEIGHT_ADVANCED_HEIGHT.find(eventDebug)?.groupValues?.get(1)?.toLongOrNull()
            ?.takeIf { it > 0 }
    } else {
        null
    }

/** `SyncHeightAdvanced { wallet_id: .., height: N }` — the only `height:` field in that variant. */
private val SYNC_HEIGHT_ADVANCED_HEIGHT = Regex("""\bheight:\s*(\d+)""")

// ── Source seam ───────────────────────────────────────────────────────

/**
 * Seam over both sides of the parity comparison — the Kotlin SDK's SPV
 * surface ([org.dashfoundation.dashsdk.wallet.PlatformWalletManager]'s SPV
 * section + Room TXO store) and the dashj wallet — so the flag/lifecycle/
 * probe orchestration in [L1ShadowSyncService] is host-JVM unit-testable.
 */
interface L1ShadowSource {
    /** Same contract as [ShieldedSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    suspend fun isSpvRunning(): Boolean

    /**
     * Start the Rust SPV client with storage rooted at [dataDir]. Peer
     * discovery and user agent follow the SDK defaults (the example app's
     * convention: empty peer list unless explicitly overridden, null
     * userAgent → FFI default).
     */
    suspend fun startSpv(dataDir: String)

    suspend fun stopSpv()

    /**
     * Whether [t], thrown by [startSpv] or [stopSpv], is the SDK reporting
     * that an earlier SPV teardown has not finished. A stop that times out
     * leaves the teardown tracked inside the SDK, and every start is then
     * refused until a later [stopSpv] sees it through.
     */
    fun isSpvTeardownIncomplete(t: Throwable): Boolean = false

    /**
     * Ordered DashPay bring-up (identity → contacts → contact-account
     * drain) for one wallet, run immediately before [startSpv] so a
     * contact's DIP-15 receiving addresses are watched from the first
     * filter set — the restored-wallet receival gap (topple: 0.0836 of
     * genuinely-ours coins missed at scan time because the accounts
     * register only after the scan; see FIXES-restored-wallets.md #1).
     * Wraps the SDK's `PlatformWalletManager.startWalletSubsystems`.
     *
     * Returns a short status summary for logging, or null when the source
     * does not support it (test fakes). Best-effort by contract: the caller
     * must not let a failure here block or fail SPV start.
     */
    suspend fun startWalletSubsystems(walletIdHex: String): String? = null

    /** The manager's 1 Hz SPV progress feed (live while SPV runs). */
    fun spvProgress(): Flow<SpvSyncProgressData>

    /**
     * The manager's hot wallet-event feed as raw Rust `Debug` strings —
     * `PlatformWalletManager.syncEvents` filtered to
     * `WalletSyncEvent.Generic` (see [L1TxEvent] for the full delivery
     * chain). Default empty so test fakes and the fake-source seam stay
     * source-compatible; the production source overrides.
     */
    fun walletEventStrings(): Flow<String> = kotlinx.coroutines.flow.emptyFlow()

    /**
     * The wallet's DURABLE filter-scan watermark (`WalletEntity.syncedHeight`
     * from the SDK's Room `wallets` row), or null when unknown — the seed
     * for [ShadowSyncProgress.walletSyncedHeight] before the session's
     * first `SyncHeightAdvanced` event lands. Default null so test fakes
     * stay source-compatible (null = no evidence, never treated as lagging).
     */
    suspend fun sdkWalletSyncedHeight(walletIdHex: String): Long? = null

    /** (confirmed, unconfirmed) duffs from the SDK wallet's lock-free L1 balance. */
    suspend fun sdkBalanceDuffs(walletIdHex: String): Pair<Long, Long>

    /** Distinct wallet-relevant tx count from the SDK's TXO store. */
    suspend fun sdkTxCount(walletIdHex: String): Int

    /**
     * The SDK's per-account balance snapshot as its raw JSON array string
     * (`PlatformWalletManager.accountBalances` — flat per-account objects,
     * see [parseAccountBalanceMap]), or null when unavailable. Default null
     * so test fakes stay source-compatible.
     */
    suspend fun sdkAccountBalancesJson(walletIdHex: String): String? = null

    /**
     * Raw `COUNT(*)` over the SDK store's `transactions` table (NOT the
     * wallet-scoped distinct count [sdkTxCount] computes — the balance-facts
     * line wants the store's own row count for baseline comparison), or
     * null when unavailable. Default null for test fakes.
     */
    suspend fun sdkStoredTxRowCount(): Int? = null

    /** (ESTIMATED, AVAILABLE) duffs from the dashj wallet, or null when it isn't loaded. */
    suspend fun dashjBalanceDuffs(): Pair<Long, Long>?

    /** dashj wallet tx count (`getTransactions(false)`), or null when it isn't loaded. */
    suspend fun dashjTxCount(): Int?

    /**
     * dashj's chain-head height (`Wallet.lastBlockSeenHeight` — the last
     * best-chain block dashj processed; sits at the replay position during
     * an initial sync/replay), or null when the wallet isn't loaded. Feeds
     * the [isDashjChainCaughtUp] gate on the inflated auto-reset rule.
     */
    suspend fun dashjChainHeadHeight(): Int?

    /** Every unspent TXO row of the wallet from the SDK's Room store, normalized. */
    suspend fun sdkUnspentUtxos(walletIdHex: String): List<L1Utxo>

    /**
     * dashj's unspent outputs — `calculateAllSpendCandidates(false, false)`,
     * the exact set `getBalance(ESTIMATED)` sums (all keychains, including
     * legacy CoinJoin-derivation funds) — or null when the wallet isn't
     * loaded.
     */
    suspend fun dashjUnspentUtxos(): List<L1Utxo>?

    /**
     * Every distinct SDK txid of the wallet with its block height, for the
     * [ParityBreakdown] ([querySdkTxidHeights]): the funding ∪ spending set
     * [sdkTxCount] counts plus the wallet's reserved (`pending_inputs`)
     * spenders, so it can exceed [sdkTxCount] by in-flight change-less sends.
     * Null when unavailable; default null so test fakes stay source-compatible.
     */
    suspend fun sdkTxidHeights(walletIdHex: String): Map<org.bitcoinj.core.Sha256Hash, SdkTxFacts>? = null

    /**
     * The current [SdkTxStoreFingerprint] of what [sdkTxidHeights] would
     * return, for checking that a breakdown's findings still describe the
     * store ([L1ShadowSyncService.breakdownFindingsStillCurrent]). Null when
     * unavailable, which never counts as unchanged. The default folds
     * [sdkTxidHeights] itself, so a test fake's store and fingerprint cannot
     * disagree; the production source streams the same rows instead
     * ([querySdkTxStoreFingerprint]).
     */
    suspend fun sdkTxStoreFingerprint(walletIdHex: String): SdkTxStoreFingerprint? =
        sdkTxidHeights(walletIdHex)?.let { fingerprintOf(it) }

    /**
     * The dashj side of the [ParityBreakdown] ([collectDashjBreakdownFacts]),
     * classifying only the transactions missing from [sdkTxids]; null when
     * the wallet isn't loaded. Default null for test fakes.
     */
    suspend fun dashjBreakdownFacts(sdkTxids: Set<org.bitcoinj.core.Sha256Hash>): DashjBreakdownFacts? = null

    /**
     * Clear the Rust SPV client's persisted storage (headers, filters,
     * state) via the SDK.
     *
     * ## KNOWN SDK LIMITATION — do not rely on this for a reset
     *
     * Traced through the SDK/Rust sources (`PlatformWalletManager.clearSpvStorage`
     * → `platform_wallet_manager_spv_clear_storage` →
     * `rs-platform-wallet/src/spv/runtime.rs SpvRuntime::clear_storage`):
     * the storage manager that knows the [startSpv] `dataDir` lives INSIDE
     * the running `DashSpvClient`, and `SpvRuntime::stop()` drops that
     * client (`self.client.take()`). `clear_storage()` then errors with
     * "SPV Client not started" and touches NO files — the runtime does not
     * remember the configured dataDir once stopped. So the natural
     * stop→clear→restart sequence is guaranteed to leave the on-disk
     * header store and scan watermark intact (the live incident: a
     * post-reset "full rescan" that went IDLE→SYNCED in six seconds and
     * left `sdk=0`). Clearing while RUNNING instead races the client's 5s
     * persistence worker. SDK-issue material: `clearSpvStorage` should
     * honor the configured dataDir when the client is stopped. Until then
     * [L1ShadowSyncService.resetShadowState] hard-deletes the dataDir at
     * the filesystem level and only the legacy soft path calls this.
     */
    suspend fun clearSpvStorage()

    /**
     * Delete the SDK wallet's persisted L1 view — its TXO rows and the
     * transaction rows they reference — so the next scan rebuilds them.
     */
    suspend fun clearSdkL1Rows(walletIdHex: String)
}

/** Production [L1ShadowSource]: boots the SDK on demand; reads dashj via [WalletData]. */
internal class DashSdkL1ShadowSource(
    private val service: DashSdkService,
    private val walletData: WalletData
) : L1ShadowSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    private suspend fun database(): org.dashfoundation.dashsdk.persistence.DashDatabase {
        service.ensureStarted()
        return checkNotNull(service.databaseOrNull()) {
            "SDK database missing after ensureStarted()"
        }
    }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun isSpvRunning(): Boolean = manager().isSpvRunning()

    override suspend fun startSpv(dataDir: String) =
        // Example-app conventions (SyncStatusScreen.startSync): default
        // peer discovery (no peer override in this app), default user
        // agent, no height override — Rust resumes from its persisted
        // state in dataDir.
        manager().startSpv(dataDir = dataDir)

    override suspend fun stopSpv() = manager().stopSpv()

    override fun isSpvTeardownIncomplete(t: Throwable): Boolean =
        t is DashSdkError.PlatformWallet.ShutdownIncomplete

    override suspend fun startWalletSubsystems(walletIdHex: String): String? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val o = manager().startWalletSubsystems(walletId)
        return "status=${o.status} discovery=${o.discoveryAttempts} " +
            "dashPaySyncRan=${o.dashPaySyncRan} drained=${o.contactAccountsDrained} " +
            "pending=${o.contactAccountsPending} elapsedMs=${o.elapsedMs}"
    }

    override fun spvProgress(): Flow<SpvSyncProgressData> =
        flow { emitAll(manager().spvProgress) }

    override fun walletEventStrings(): Flow<String> = flow {
        emitAll(
            manager().syncEvents
                .filterIsInstance<org.dashfoundation.dashsdk.wallet.WalletSyncEvent.Generic>()
                .map { it.debug }
        )
    }

    override suspend fun sdkWalletSyncedHeight(walletIdHex: String): Long? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        return database().walletDao().getByWalletId(walletId)?.syncedHeight?.toLong()
    }

    override suspend fun sdkBalanceDuffs(walletIdHex: String): Pair<Long, Long> {
        val wallet = checkNotNull(manager().wallets.value[walletIdHex]) { "SDK wallet not loaded" }
        val balance = wallet.balance()
        return balance.confirmed to balance.unconfirmed
    }

    override suspend fun sdkTxCount(walletIdHex: String): Int {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        // SQL-side distinct count (multi-day-sync fix): the old
        // `observeByWallet().first()` + per-byte hex dedup materialized the
        // ENTIRE wallet `txos` table on every parity probe — O(n) entities +
        // 2n hex strings each tick on a very large wallet. The AAR's DAO has
        // no such query, so count on the Room handle directly; UNION dedups
        // the funding/spending txid sets exactly like [distinctTxCount]
        // (which stays as the pure reference implementation for tests/fakes).
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT COUNT(*) FROM (" +
                        "SELECT txid AS t FROM txos WHERE walletId = ? AND txid IS NOT NULL " +
                        "UNION " +
                        "SELECT spendingTxid AS t FROM txos WHERE walletId = ? AND spendingTxid IS NOT NULL)",
                    arrayOf<Any?>(walletId, walletId)
                )
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        }
    }

    override suspend fun sdkAccountBalancesJson(walletIdHex: String): String? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        return manager().accountBalances(walletId)
    }

    override suspend fun sdkStoredTxRowCount(): Int? {
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery("SELECT COUNT(*) FROM transactions")
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
        }
    }

    override suspend fun dashjBalanceDuffs(): Pair<Long, Long>? =
        walletData.wallet?.let {
            it.getBalance(BalanceType.ESTIMATED).value to it.getBalance(BalanceType.AVAILABLE).value
        }

    override suspend fun dashjTxCount(): Int? =
        walletData.wallet?.getTransactions(false)?.size

    override suspend fun dashjChainHeadHeight(): Int? =
        walletData.wallet?.lastBlockSeenHeight

    override suspend fun sdkUnspentUtxos(walletIdHex: String): List<L1Utxo> {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        val rows = database().txoDao().observeUnspentByWallet(walletId).first()
        return rows.map { row ->
            // Room stores wire-order (little-endian) txid bytes; the row's
            // 36-byte outpoint PK is txid + vout-LE, the fallback when the
            // txid FK is still null (brief insert window).
            val rawTxid = row.txid ?: row.outpoint.copyOfRange(0, minOf(32, row.outpoint.size))
            L1Utxo(
                txidHex = displayHexOf(rawTxid),
                vout = row.vout,
                valueDuffs = row.amount
            )
        }
    }

    override suspend fun dashjUnspentUtxos(): List<L1Utxo>? =
        // The exact output set getBalance(ESTIMATED) sums — see the seam doc.
        walletData.wallet?.calculateAllSpendCandidates(false, false)?.map { output ->
            L1Utxo(
                txidHex = output.parentTransactionHash?.toString() ?: "detached",
                vout = output.index,
                valueDuffs = output.value.value
            )
        }

    override suspend fun sdkTxidHeights(walletIdHex: String): Map<org.bitcoinj.core.Sha256Hash, SdkTxFacts>? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            querySdkTxidHeights(db.openHelper.readableDatabase, walletId)
        }
    }

    /**
     * Streams the rows rather than building the map: this runs on every
     * diagnostic pass that would use the findings. Never boots the SDK for it
     * ([DashSdkService.databaseOrNull], not [database]): a store that is not
     * open reads as unavailable, which never counts as unchanged.
     */
    override suspend fun sdkTxStoreFingerprint(walletIdHex: String): SdkTxStoreFingerprint? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val db = service.databaseOrNull() ?: return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            querySdkTxStoreFingerprint(db.openHelper.readableDatabase, walletId)
        }
    }

    override suspend fun dashjBreakdownFacts(sdkTxids: Set<org.bitcoinj.core.Sha256Hash>): DashjBreakdownFacts? {
        val wallet = walletData.wallet ?: return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            collectDashjBreakdownFacts(wallet, sdkTxids)
        }
    }

    override suspend fun clearSpvStorage() = manager().clearSpvStorage()

    /**
     * Raw Room deletes, because the SDK exposes NO narrower reset op (survey
     * of `PlatformWalletManager` / `WalletManagerNative`): `clearSpvStorage`
     * covers only headers/filters/SPV state; `platformAddressSyncReset` is
     * the Platform-address loop; `shieldedClear` is the shielded store; and
     * `removeWallet` runs the FULL persistence cascade (wallet row, keys,
     * addresses — a teardown, not a rescan). So the L1 view is cleared at
     * the persistence layer the SDK itself rehydrates wallets from
     * (`onLoadWalletList` → `buildUtxoRestoreData` reads exactly these
     * rows): delete the wallet's `txos` rows plus the `transactions` rows
     * they reference (tx rows are not wallet-scoped; membership is the txo
     * join — this app binds a single wallet). Deleting a transaction row
     * CASCADEs its txos, and `deleteByWallet` sweeps any rows whose tx FK
     * was still null.
     */
    override suspend fun clearSdkL1Rows(walletIdHex: String) {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        val db = database()
        // Distinct txid blobs straight from SQL — the old path materialized
        // every full TXO entity (all 19 columns) just to collect the two txid
        // columns, the same unbounded-read class the parity-probe fix removed.
        val txids = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val out = ArrayList<ByteArray>()
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT txid AS t FROM txos WHERE walletId = ? AND txid IS NOT NULL " +
                        "UNION " +
                        "SELECT spendingTxid AS t FROM txos WHERE walletId = ? AND spendingTxid IS NOT NULL",
                    arrayOf<Any?>(walletId, walletId)
                )
            ).use { cursor ->
                while (cursor.moveToNext()) out += cursor.getBlob(0)
            }
            out
        }
        for (txid in txids) {
            db.transactionDao().deleteByTxid(txid)
        }
        db.txoDao().deleteByWallet(walletId)
    }
}

// ── Wallet-recreation seam ────────────────────────────────────────────

/**
 * Seam over the collaborators of the DEFINITIVE shadow recovery —
 * full SDK-wallet re-creation
 * ([L1ShadowSyncService.recoverByRecreatingWallet]) — so the recovery
 * orchestration is host-JVM unit-testable. Everything here is SDK-side
 * only; no implementation can reach dashj state (see the recovery KDoc's
 * safety contract).
 */
interface ShadowWalletRecreator {
    /**
     * Stop the shielded-balance runtime (no-op when not running) so
     * nothing touches the wallet's shielded rows mid-removal — the
     * removal cascade deletes them ([DashSdkService.removeAppWallet]).
     */
    suspend fun stopShieldedSync()

    /** The full wallet-removal cascade — [DashSdkService.removeAppWallet]. */
    suspend fun removeSdkWallet(walletIdHex: String)

    /**
     * Clear the binder's success latch + bound-id cache
     * ([SdkWalletBinder.resetForWalletRecreation]) so the next bind pass
     * re-creates instead of latching on stale state.
     */
    suspend fun resetBinderLatch()

    /**
     * Fire-and-forget full bind pass — `createWallet` (now with the
     * checkpoint-mapped birth height) + identity discovery + key heal —
     * using the same non-interactive unlock recipe as the startup bind
     * ([NonInteractiveWalletUnlock]). Never throws; failures are logged
     * inside the binder.
     */
    fun rebindInBackground(): Job
}

/** Production [ShadowWalletRecreator]: the real SDK service, binder and shielded runtime. */
internal class DashSdkShadowWalletRecreator(
    private val sdkService: DashSdkService,
    private val binder: SdkWalletBinder,
    /** Lazy: breaks the Dagger cycle (ShieldedBalanceServiceImpl injects L1ShadowSyncService). */
    private val shielded: () -> ShieldedBalanceService,
    private val unlock: NonInteractiveWalletUnlock
) : ShadowWalletRecreator {
    override suspend fun stopShieldedSync() = shielded().stop()

    override suspend fun removeSdkWallet(walletIdHex: String) =
        sdkService.removeAppWallet(walletIdHex)

    override suspend fun resetBinderLatch() = binder.resetForWalletRecreation()

    override fun rebindInBackground(): Job = binder.bindInBackground(unlock::unlockOrNull)
}

/**
 * The paid contact address history marker's side of deleting an SDK wallet's
 * transaction store ([PaidContactAddressStore.beginHistoryInvalidation] and
 * [PaidContactAddressStore.endHistoryInvalidation]): the marker vouches for
 * that store, so it is dropped before the deletion and cannot be recorded
 * again until the deletion is over (PR #1608 review, rounds 12-14).
 */
interface ContactPaidHistoryInvalidation {
    /**
     * Drops the marker for [walletIdHex] and holds its recording. False when
     * it could not be dropped on disk: the store must not be deleted then.
     * Followed by exactly one [end], whatever happens.
     */
    suspend fun begin(walletIdHex: String): Boolean

    /** Drops the marker again and lets it be recorded; false when that drop did not reach disk. */
    suspend fun end(walletIdHex: String): Boolean

    companion object {
        /** No marker to drop (tests' default). */
        val NONE = object : ContactPaidHistoryInvalidation {
            override suspend fun begin(walletIdHex: String) = true
            override suspend fun end(walletIdHex: String) = true
        }

        /**
         * Over the [store] it returns (resolved on first use), with its
         * blocking file work on [Dispatchers.IO][kotlinx.coroutines.Dispatchers.IO].
         */
        fun of(store: () -> PaidContactAddressStore) = object : ContactPaidHistoryInvalidation {
            override suspend fun begin(walletIdHex: String) =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store().beginHistoryInvalidation(walletIdHex)
                }

            override suspend fun end(walletIdHex: String) =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store().endHistoryInvalidation(walletIdHex)
                }
        }
    }
}

// ── The shadow-sync service ───────────────────────────────────────────

/**
 * Phase 5a of the dashj → Kotlin SDK migration
 * (`docs/kotlin-sdk-migration-plan.md`): the L1 SHADOW-SYNC PARITY
 * HARNESS. The Kotlin SDK's Rust SPV client syncs ALONGSIDE dashj — into
 * its own storage directory, touching nothing dashj owns — and a probe
 * loop continuously measures balance/transaction parity between the two
 * stacks, logging `L1Parity` one-liners and exposing the latest
 * [ParityReport] for a future debug screen. This is the verification
 * instrument for the eventual L1 cutover; it changes NOTHING user-facing.
 *
 * ## Battery / cost warning (debug-only instrumentation)
 *
 * Shadow mode runs TWO full SPV engines — dashj's block-header/bloom sync
 * AND the Rust compact-filter sync — doubling network, CPU and battery
 * cost while active. [DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW] defaults
 * OFF and is seeded ON only by the DEBUG-build init block in
 * [DashPayConfig]; it must never ship enabled to production.
 *
 * ## Lifecycle
 *
 * - **Inert while off**: [startIfEnabled] re-reads the flag first and
 *   returns before touching [L1ShadowSource] (no native call, no SPV
 *   storage, no loops) — verified by unit test.
 * - **Requires a bound wallet**: the SDK must already hold the app wallet
 *   ([SdkWalletBinder]); if not, the pass reports false and the next
 *   trigger retries. This service never prompts and never sees the seed.
 * - **Single-flight + latch**: a [Mutex] serializes passes; while running,
 *   later calls no-op (`true`). [stop] cancels the loops, stops the Rust
 *   client, and clears the latch; safe to call when not running.
 * - **Never throws** (except cancellation): failures are logged and
 *   swallowed — dashj sync is never affected by the shadow.
 *
 * ## Storage
 *
 * SPV state lives under `filesDir/l1_shadow_spv/<network>` — disjoint from
 * dashj's block stores (`getDir("blockstore")`) and from the SDK example
 * app's `filesDir/spv/<network>` convention, so a later real cutover can
 * start from a clean directory decision.
 *
 * ## The probe (every 60s while running, including after SYNCED, plus
 * one immediate probe on each transition into SYNCED — see
 * [syncedEdgeSignal])
 *
 * Compares (a) SDK confirmed+unconfirmed L1 balance vs dashj
 * `getBalance(ESTIMATED)` — plus the confirmed-only variant vs
 * `getBalance(AVAILABLE)` — and (b) SDK distinct TXO-derived tx count vs
 * dashj `getTransactions(false).size`. Interpretation caveats live on
 * [ParityReport]; the headline one: the bound SDK wallet scans from
 * `birthHeight = 0`, so nothing is a real mismatch until the shadow chain
 * reports SYNCED. CoinJoin-derivation funds (`m/9'` account paths dashj
 * spends from) MUST show up in the SDK totals — a persistent synced
 * balance gap is exactly the class of bug this harness exists to catch
 * before any cutover.
 */
@Singleton
class L1ShadowSyncService internal constructor(
    private val source: L1ShadowSource,
    private val dashPayConfig: DashPayConfig,
    private val scope: CoroutineScope,
    private val spvDataDirPath: () -> String,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val parityIntervalMs: Long = PARITY_INTERVAL_MS,
    /**
     * The RELAXED probe cadence once the fast cadence has done its job (the
     * cutover committed, or the first sustained caught-up MATCH streak
     * completed — see [slowParityCadenceActive]). The 10s fast cadence exists
     * only to fill [CutoverPolicy.MIN_PARITY_STREAK] promptly (~20-30s to the
     * auto-commit); on a MULTI-DAY sync of a large wallet it otherwise keeps
     * paying the full probe cost every 10s forever.
     */
    private val paritySlowIntervalMs: Long = PARITY_SLOW_INTERVAL_MS,
    private val progressLogIntervalMs: Long = PROGRESS_LOG_INTERVAL_MS,
    private val watchdogIntervalMs: Long = WATCHDOG_INTERVAL_MS,
    private val probeStallThresholdMs: Long = PROBE_STALL_THRESHOLD_MS,
    private val filterStallThresholdMs: Long = FILTER_STALL_THRESHOLD_MS,
    private val durableHeightRefreshMs: Long = DURABLE_HEIGHT_REFRESH_MS,
    /** Wallet-recreation collaborators; null (tests' default) disables [recoverByRecreatingWallet]. */
    private val recreator: ShadowWalletRecreator? = null,
    /**
     * One-shot [WalletHistoryFacts] reader for the startup
     * `WalletHistoryFacts` line; null (tests' default) disables the log.
     * The production wiring reads the display DB + the SDK store + the
     * dashj wallet — see the @Inject constructor.
     */
    private val historyFacts: (suspend () -> WalletHistoryFacts)? = null,
    /**
     * Enables the settle-edge `WalletBalanceFacts` snapshot
     * ([logWalletBalanceFacts]). Tests' default false keeps the snapshot's
     * [L1ShadowSource.sdkBalanceDuffs] read from polluting the fakes'
     * probe counters (the parity tests count that exact call); the @Inject
     * constructor turns it on.
     */
    private val balanceFactsEnabled: Boolean = false,
    /** How long [startIfEnabled] waits for the DashPay bring-up before starting SPV anyway. */
    private val bringUpBudgetMs: Long = BRING_UP_BUDGET_MS,
    /** How long a stop waits for a cancelled bring-up to actually end — see [stopInternal]. */
    private val bringUpStopJoinMs: Long = BRING_UP_STOP_JOIN_MS,
    /**
     * How long a destructive step that can be refused ([recoverByRecreatingWallet],
     * a hard [resetShadowState]) waits for a cancelled bring-up to leave its
     * native call before giving up — see [quiesceBringUpForDestruction].
     */
    private val destructiveBringUpJoinMs: Long = DESTRUCTIVE_BRING_UP_JOIN_MS,
    /**
     * The binder's scan-start gate for a failed address-window widening
     * whose rescan debt could not be recorded
     * ([SdkWalletBinder.ensureScanMayAdvance]). False holds SPV back; the
     * next start asks again. Default open for tests.
     */
    private val scanMayAdvance: suspend (walletIdHex: String) -> Boolean = { true },
    /** First retry delay after the scan gate declines a start; doubles up to [scanGateRetryMaxMs]. */
    private val scanGateRetryInitialMs: Long = SCAN_GATE_RETRY_INITIAL_MS,
    private val scanGateRetryMaxMs: Long = SCAN_GATE_RETRY_MAX_MS,
    /**
     * How many times a start refused over an unfinished SPV teardown stops
     * the client again and retries, and how long it waits when that stop
     * reports the teardown still running — see [startSpvFinishingTeardown].
     */
    private val spvTeardownRetryRounds: Int = SPV_TEARDOWN_RETRY_ROUNDS,
    private val spvTeardownRetryDelayMs: Long = SPV_TEARDOWN_RETRY_DELAY_MS,
    /** The wallet wipe's own, longer budget of such stops — see [clearForWalletWipe]. */
    private val spvTeardownWipeRetryRounds: Int = SPV_TEARDOWN_WIPE_RETRY_ROUNDS,
    /**
     * Where the latest [ParityBreakdown] is kept across restarts, for a report
     * to fall back on; null (tests' default) keeps it in memory only. See
     * [parityBreakdownForReport].
     */
    private val breakdownStore: ParityBreakdownStore? = null,
    /**
     * Drops the paid contact address history marker for an SDK wallet whose
     * transaction store is about to be deleted, and holds its recording until
     * the deletion is over; a failed drop refuses the deletion. Tests'
     * default: nothing to drop.
     */
    private val contactPaidHistory: ContactPaidHistoryInvalidation = ContactPaidHistoryInvalidation.NONE
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        sdkService: DashSdkService,
        walletData: WalletData,
        dashPayConfig: DashPayConfig,
        scope: CoroutineScope,
        sdkWalletBinder: SdkWalletBinder,
        // Provider breaks the Dagger cycle: ShieldedBalanceServiceImpl's
        // @Inject constructor takes L1ShadowSyncService (funding gate).
        shieldedBalanceService: javax.inject.Provider<ShieldedBalanceService>,
        nonInteractiveWalletUnlock: NonInteractiveWalletUnlock,
        txDisplayCacheDao: de.schildbach.wallet.database.dao.TxDisplayCacheDao
    ) : this(
        source = DashSdkL1ShadowSource(sdkService, walletData),
        dashPayConfig = dashPayConfig,
        scope = scope,
        // Lazy: Constants/native untouched at construction (inertness).
        spvDataDirPath = {
            val network = toSdkNetwork(Constants.NETWORK_PARAMETERS)
            File(context.filesDir, "l1_shadow_spv/${network.networkName}").absolutePath
        },
        recreator = DashSdkShadowWalletRecreator(
            sdkService = sdkService,
            binder = sdkWalletBinder,
            shielded = { shieldedBalanceService.get() },
            unlock = nonInteractiveWalletUnlock
        ),
        scanMayAdvance = { walletIdHex -> sdkWalletBinder.ensureScanMayAdvance(walletIdHex) },
        breakdownStore = ParityBreakdownStore(File(context.filesDir, PARITY_BREAKDOWN_FILE)),
        historyFacts = {
            WalletHistoryFacts(
                oldestTxTimeMs = txDisplayCacheDao.oldestTimeMs(),
                txCount = txDisplayCacheDao.getCount(),
                // The display DB carries no heights: the first-use height
                // floor comes from the SDK store's transactions rows (the
                // table is not wallet-scoped, but this app binds one wallet).
                firstUseHeight = sdkService.databaseOrNull()?.let { db ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        db.openHelper.readableDatabase.query(
                            androidx.sqlite.db.SimpleSQLiteQuery(
                                "SELECT MIN(blockHeight) FROM transactions WHERE blockHeight > 0"
                            )
                        ).use { c ->
                            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                        }
                    }
                },
                dashjEarliestKeyTimeSecs = walletData.wallet?.earliestKeyCreationTime
            )
        },
        balanceFactsEnabled = true,
        contactPaidHistory = ContactPaidHistoryInvalidation.of { PaidContactAddressStore.app(context.filesDir) }
    )

    /** Serializes [startIfEnabled]/[stop] — the single-flight guarantee. */
    private val mutex = Mutex()

    /**
     * Serializes [recoverByRecreatingWallet] passes. Separate from [mutex]
     * (which is NOT reentrant and is taken by the [stop] and locked steps
     * INSIDE a recovery pass); lock order is always recoveryMutex → mutex.
     */
    private val recoveryMutex = Mutex()

    /** Running latch: the wallet id the probe compares, null when stopped. */
    private val runningWalletIdHex = MutableStateFlow<String?>(null)

    /** Whether the engine is up (the running latch is set). Non-suspending; any thread. */
    fun isEngineRunning(): Boolean = runningWalletIdHex.value != null

    /**
     * The DashPay bring-up once it has outlived its budget and [startIfEnabled]
     * has stopped awaiting it — service-owned so [stop] can end it.
     *
     * It runs on the long-lived injected [scope], not as a child of the start
     * that created it, so neither a cancelled start nor [stop]'s teardown of
     * the loop jobs touches it. Held here so both can.
     */
    @Volatile
    private var detachedBringUp: Deferred<Result<String?>>? = null

    private var monitorJob: Job? = null
    private var parityJob: Job? = null
    private var watchdogJob: Job? = null
    private var eventTapJob: Job? = null
    private var durableHeightJob: Job? = null

    /**
     * The filter-stall watchdog's restart, held so a second decision cannot
     * stack a concurrent teardown on top of one already in flight. Lives on
     * the service [scope], NOT on `watchdogJob`, because `stop()` cancels
     * that one.
     */
    private var stallRestartJob: Job? = null

    /**
     * The retry a scan-gate refusal scheduled (review, 2026-09-29). Nothing
     * else re-invokes the start once the one-shot post-bind starter has spent
     * itself, so without this a refusal could leave sync stopped after the
     * widening or the debt write recovers. Cancelled by an external [stop].
     */
    @Volatile
    private var scanGateRetryJob: Job? = null

    /** Consecutive scan-gate refusals, for the retry backoff; reset when the gate opens or on [stop]. */
    @Volatile
    private var scanGateRefusals = 0

    /**
     * Bumped by every external [stop]. A filter-stall restart samples it when
     * it is launched and refuses to start the engine again if it has moved by
     * the time its own stop has finished: the foreground service (or a wallet
     * wipe's `stopSdkEngines`) said stop in the meantime, and a restart that
     * outlived that stop would leave the engine running after shutdown
     * (review, 2026-09-23).
     */
    @Volatile
    private var externalStopGeneration = 0L

    /**
     * The current [externalStopGeneration], for a start decided outside this
     * class (the bind-heal waiter) to pass back to [startIfEnabled].
     */
    fun stopGeneration(): Long = externalStopGeneration

    /**
     * When the engine last delivered ANY wallet event, monotonic-ish wall
     * clock via [nowMs]; 0 until the first one of this run.
     *
     * The filter-stall watchdog's liveness signal. The cursor going still
     * and the ENGINE going still are different failures — see the note in
     * [FilterStallWatchdogDecider.onCheck] — and this is what tells them
     * apart. Stamped on every event the tap sees, parsed or not: an event
     * arriving at all proves the engine is producing.
     */
    @Volatile
    private var lastWalletEventMs: Long = 0L

    /**
     * [lastWalletEventMs] for readers outside the watchdog: when the engine
     * last delivered any wallet event this run, on [nowMs]'s clock, 0 before
     * the first one. The progress snapshot carries no block-download
     * sub-phase, so during a long block tail this is the only sign that the
     * engine is still working — [SdkBlockchainStateService]'s stall clock
     * reads it so that tail does not raise "unable to connect".
     */
    fun lastEngineActivityMs(): Long = lastWalletEventMs

    /**
     * Whether the filter-stall watchdog has stood down on a wedged filter
     * cursor ([FilterStallWatchdogDecider.standingDown]): the replay reads as
     * in progress, but nothing this process will do moves it. The blockchain
     * service stops holding the CPU awake for it.
     */
    fun filterScanWedged(): Boolean = filterStallDecider.standingDown

    /**
     * Counts [filterScanWedged] clearing ([FilterStallWatchdogDecider.standDownClears]):
     * the blockchain service re-takes the replay wake lock on every increase.
     */
    val filterScanWedgeClears: StateFlow<Long> get() = filterStallDecider.standDownClears

    /**
     * When the in-flight engine start began, on [nowMs]'s clock; 0 when no
     * start is in progress. Set once [startIfEnabled] is committed to bringing
     * the engine up (wallet bound, scan gate open) and cleared when it returns;
     * the in-place restart in [ensureSpvRunning] and the restart at the end of
     * [resetShadowState] hold it across their `startSpv` too. Every path goes
     * through [holdingEngineStart].
     *
     * That span has no progress to show: the DashPay bring-up runs first, then
     * the SPV client loads its stored header chain before it reports anything.
     * On a large chain that load is long — field report, 2026-09-30: the
     * client was constructed at 22:24:31 and its header manager came up at
     * 22:37:54. The idle rule read the empty progress as idle and stopped the
     * service at 22:26:01 with the start still running; with no foreground
     * service left, the process was frozen until the user reopened the app.
     * [de.schildbach.wallet.service.BlockchainServiceImpl] reads this to keep
     * the service up through the start.
     *
     * The hold ends when `startSpv` returns, not at first progress: the native
     * start constructs the SPV client, header-chain load included, before it
     * returns, and only then spawns the sync loop. In the same report the
     * header manager came up at 22:37:54 and the start returned at 22:38:04.
     */
    @Volatile
    private var engineStartingSinceMs: Long = 0L

    /** See [engineStartingSinceMs]. */
    fun engineStartingSinceMs(): Long = engineStartingSinceMs

    /**
     * Start the SPV client, first finishing an earlier teardown the SDK is
     * still tracking. Call only while holding [mutex].
     *
     * `stopSpv` waits a bounded time for the native teardown. When that runs
     * out it throws, the SDK keeps the teardown tracked, and it refuses every
     * `startSpv` until another `stopSpv` has seen the teardown through. A
     * start that only logged the refusal left the engine down for the rest
     * of the process (field report, 2026-11-18: a filter-stall restart whose
     * stop timed out; each start over the next two days was refused, though
     * the native teardown had finished within a minute).
     *
     * So a refused start stops the client again and retries, at most
     * [spvTeardownRetryRounds] times, waiting [spvTeardownRetryDelayMs] after
     * a stop that reports the teardown still running. Past that the refusal
     * is thrown to [startIfEnabled], which schedules another start. Any
     * other failure, of the start or of the stop, is thrown at once.
     *
     * Returns false, having started nothing more, once an external stop has
     * moved [externalStopGeneration] past [startGeneration]: that stop is
     * queued on [mutex] behind this start and must not wait through further
     * rounds for an engine it will tear down.
     *
     * The native start is not cancellable. The SDK runs it on another
     * dispatcher, and a caller cancelled meanwhile (the scheduled retry is
     * cancelled by [stop]) would lose the result of a start that succeeded:
     * [runningWalletIdHex] would stay null and the queued stop would skip
     * `stopSpv`, leaving native SPV running. A true return is followed by
     * the caller setting that latch with no suspension point in between.
     *
     * Only [startIfEnabled] uses this. The restart inside [resetShadowState]
     * and the in-place one in [ensureSpvRunning] start the client as they
     * did before, so a reset whose own stop times out is still refused at
     * its start and leaves the engine stopped but marked running. That
     * reset has deleted SPV state by then; waiting its teardown out there
     * would start a scan on state the teardown may still be writing.
     */
    private suspend fun startSpvFinishingTeardown(dataDirPath: String, startGeneration: Long): Boolean {
        var round = 0
        while (true) {
            if (externalStopGeneration != startGeneration) return false
            try {
                withContext(NonCancellable) { source.startSpv(dataDirPath) }
                if (round > 0) {
                    log.info("L1 shadow SPV started once the earlier teardown finished (stop retries: {})", round)
                }
                return true
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (!source.isSpvTeardownIncomplete(t) || round >= spvTeardownRetryRounds) throw t
            }
            round++
            log.warn(
                "L1 shadow SPV start refused: an earlier teardown has not finished — stopping the client " +
                    "again before retrying (round {} of {})",
                round, spvTeardownRetryRounds
            )
            try {
                source.stopSpv()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (!source.isSpvTeardownIncomplete(t)) throw t
                delay(spvTeardownRetryDelayMs)
            }
        }
    }

    /**
     * Runs [block], an engine start, with [engineStartingSinceMs] set. Call
     * only while holding [mutex]: the marker is set and cleared inside the
     * same critical section, so a start queued on the lock can never have its
     * marker cleared by the one before it (review, 2026-10-01 — the clear used
     * to sit in a finally outside the lock). A nested call leaves the marker
     * to the enclosing start that set it.
     */
    private inline fun <T> holdingEngineStart(block: () -> T): T {
        if (engineStartingSinceMs != 0L) return block()
        engineStartingSinceMs = nowMs()
        try {
            return block()
        } finally {
            engineStartingSinceMs = 0L
        }
    }

    /**
     * Parsed per-transaction engine events ([L1TxEvent]), live while the
     * shadow runs — the INSTANT receive feed [CutoverUiDataService]'s tx
     * pipeline consumes to insert mempool receives / flip IS-lock state
     * without waiting for a block (or for the engine's Room persistence
     * pass). Replay 0: consumers back-fill from the Room snapshot flow,
     * so a pre-subscription event is never lost, only slower.
     */
    private val _txEvents = MutableSharedFlow<L1TxEvent>(
        replay = 0,
        extraBufferCapacity = TX_EVENT_BUFFER_CAPACITY
    )

    /** Hot stream of wallet-relevant engine tx events (see [_txEvents]). */
    val txEvents: SharedFlow<L1TxEvent> = _txEvents.asSharedFlow()

    private val _chainLockHeight = MutableStateFlow(0)

    /**
     * The highest GLOBAL chainlock height the SDK L1 engine has applied
     * this session ([parseL1ChainLockHeight]), 0 before the first
     * chainlock event lands. MONOTONIC — a later event never lowers it.
     *
     * This is the post-cutover replacement for dashj's
     * `chainLockHandler.bestChainLockBlockHeight`, which stops advancing
     * the moment the peergroup is held: [SdkBlockchainStateService] carries
     * it into the persisted `BlockchainState.chainlockHeight` so
     * [de.schildbach.wallet.payments.ChainLockedCoinSelector] and the
     * transaction-status readouts keep working. A LOWER BOUND on the true
     * chainlock tip (see [parseL1ChainLockHeight]) — safe because every
     * consumer treats it as "proven chainlocked at or below this height".
     */
    val chainLockHeight: StateFlow<Int> = _chainLockHeight.asStateFlow()

    /**
     * The wallet's committed scan cursor for
     * [ShadowSyncProgress.walletSyncedHeight]: seeded from the durable
     * `WalletEntity.syncedHeight` at shadow start
     * ([L1ShadowSource.sdkWalletSyncedHeight]), then LATEST-WINS updated
     * from `SyncHeightAdvanced` events ([parseL1SyncHeightAdvanced]) — not
     * monotonic, because an armed rescan rewinds the engine cursor and the
     * follow-up events re-climb from the rewound floor (a max() here would
     * hide exactly the replay churn the drain predicate exists to see).
     * 0 = unknown. Reset on [stop]; re-seeded on the next start.
     */
    private val _engineWalletSyncedHeight = MutableStateFlow(0L)

    /**
     * The SDK's DURABLE `WalletEntity.syncedHeight` — where a restart would
     * resume — cached for synchronous readers; 0 = unknown. Seeded at start
     * and refreshed by [durableHeightLoop] every [DURABLE_HEIGHT_REFRESH_MS],
     * so a reader on the main thread never touches the database. Reset on
     * [stop].
     *
     * It trails [_engineWalletSyncedHeight] by however much the SDK has not yet
     * persisted, and on a large restore that is a lot: field report,
     * 2026-09-30, the scan reported SYNCED at 22:16 with the durable height
     * ~176,000 blocks behind, still catching up at ~10,000 blocks a minute when
     * the service idle-stopped at 22:23 — 126,694 blocks behind, all re-walked
     * on the next start.
     */
    @Volatile
    private var durableSyncedHeight: Long = 0L

    /**
     * Guards [durableSyncedHeight] against a refresh that read before [stop]
     * and writes after it: [stop] bumps [durableHeightGeneration] and resets
     * the height under this lock, and a refresh writes only for the
     * generation it was launched in.
     */
    private val durableHeightLock = Any()
    private var durableHeightGeneration = 0L

    /** See [durableSyncedHeight]. */
    fun durableSyncedHeight(): Long = durableSyncedHeight

    /** The committed scan cursor ([ShadowSyncProgress.walletSyncedHeight]); 0 = unknown. */
    fun engineCommittedHeight(): Long = _engineWalletSyncedHeight.value

    /**
     * Whether the wallet-event tap coroutine feeding [txEvents] is live.
     * Observability seam for [CutoverUiDataService]: the tap is gated on
     * USE_KOTLIN_SDK_L1_SHADOW ([startIfEnabled]) while the cutover UI
     * gates on CUTOVER_STATE, so a committed cutover with the shadow flag
     * off would silently degrade instant receives to block cadence — the
     * consumer checks this once and WARNs on the mismatch.
     */
    val isTapActive: Boolean get() = eventTapJob?.isActive == true

    /**
     * Wakes [parityLoop] early on the progress feed's transition INTO
     * SYNCED. The funding gate needs a FRESH parity report
     * (ShieldedBalanceServiceImpl's evaluateWalletFundingGate), and after
     * every dashj idle-restart the shadow re-syncs in seconds while the
     * next [parityIntervalMs] tick was up to a minute away — measured 53s
     * of gate-closed per idle cycle. CONFLATED: at most one ping is ever
     * pending, so a flapping phase can never queue a probe storm.
     */
    private val syncedEdgeSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * Heartbeat: wall-clock time of the last parity-loop iteration START
     * (stamped even when the probe itself fails — the watchdog measures
     * loop LIVENESS, not probe success).
     */
    @Volatile
    private var lastProbeHeartbeatMs = 0L

    /** The once-per-process probe-loop restart state (see [ProbeWatchdogDecider]). */
    private val watchdogDecider = ProbeWatchdogDecider(probeStallThresholdMs)

    /** MO-1022: the filter-cursor stall watchdog (see [FilterStallWatchdogDecider]). */
    private val filterStallDecider = FilterStallWatchdogDecider(filterStallThresholdMs)

    /** Judges each stall restart by whether the cursor then passed the stuck height (D-901b). */
    internal val filterStallRestartVerifier = FilterStallRestartVerifier()

    /**
     * Wall-clock ms of the last app-initiated SDK L1 SELF-SPEND broadcast
     * ([SdkL1SendService], Phase 5b), 0 when none. While fresh
     * ([SELF_SPEND_GRACE_MS]) the reset decider must not act on an
     * INFLATED parity mismatch — the spend legitimately inflates the SDK
     * view until it is mined and filter-scanned (see the
     * [ShadowResetDecider.onProbe] `recentSelfSpendMarker` doc).
     */
    @Volatile
    private var lastSelfSpendMs = 0L

    /**
     * Record that the app just broadcast an L1 transaction THROUGH THE SDK
     * spending the shared wallet's UTXOs ([SdkL1SendService]). In-memory
     * only: after a process death the SDK's own state already reflects the
     * spend, so no cross-process marker is needed.
     */
    fun noteSelfSpendBroadcast() {
        lastSelfSpendMs = nowMs()
    }

    private val _progress = MutableStateFlow(ShadowSyncProgress.IDLE)

    /**
     * The session floors behind [ShadowSyncProgress.sessionHeaderStart] /
     * [ShadowSyncProgress.sessionFilterStart]: the lowest non-zero cursor
     * each feed has reported since the engine last started. 0 = none yet.
     */
    @Volatile private var sessionHeaderStart = 0L
    @Volatile private var sessionFilterStart = 0L

    /**
     * [DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET] as this process knows it: read when a
     * session starts, set when the record is written, cleared with it.
     */
    @Volatile private var firstSyncDoneWalletIdHex: String? = null

    /**
     * Whether the running session may write the first-sync record. Set when a session
     * starts ([startIfEnabled], under [mutex]), cleared by [forgetFirstSyncDone]: the monitor
     * keeps running
     * through a reset, and a caught-up sample of the scan being torn down must not put back
     * the record that was just removed for the rows about to be deleted (pre-review,
     * 2026-11-19). Read and written under [firstSyncRecordMutex], with the record itself.
     */
    private var firstSyncRecordingAllowed = false
    private val firstSyncRecordMutex = Mutex()

    /** Serializes [publishProgress]; taken before [firstSyncRecordMutex], never after it. */
    private val progressPublishMutex = Mutex()

    /** This session's latest SPV snapshot, as received; under [progressPublishMutex]. */
    private var latestSpvSnapshot: ShadowSyncProgress? = null

    /** Live shadow SPV progress ([ShadowSyncProgress.IDLE] while stopped). */
    val progress: StateFlow<ShadowSyncProgress> = _progress.asStateFlow()

    /**
     * The newest breakdown's findings, in memory only, for the dashj diagnostic
     * verdict. A StateFlow rather than [latestParityBreakdown] because that one
     * reads a file on first call and the verdict runs on a progress callback.
     * Null means "no breakdown has run in this process", which must never be
     * read as parity.
     */
    private val _latestBreakdownFindings = MutableStateFlow<TimedBreakdownFindings?>(null)
    val latestBreakdownFindings: StateFlow<TimedBreakdownFindings?> = _latestBreakdownFindings.asStateFlow()

    private val _latestParity = MutableStateFlow<ParityReport?>(null)

    /** The most recent parity measurement, for a future debug UI. */
    val latestParity: StateFlow<ParityReport?> = _latestParity.asStateFlow()

    /**
     * Phase 5d: bounded parity-observation window feeding the cutover
     * readiness evaluator ([evaluateCutoverReadiness]) — recorded once per
     * probe on the MONOTONIC clock, cleared on shadow reset so pre-reset
     * evidence never counts toward a cutover.
     */
    val parityStreakRecorder = ParityStreakRecorder()

    /**
     * The current [parityProbePolicy], re-resolved at the top of every
     * [parityLoop] iteration (the config reads are DataStore I/O, far too
     * expensive for the 1 Hz progress monitor to repeat). Starts at the
     * pre-cutover "everything allowed" value so behaviour is unchanged for
     * the fraction of a second before the loop's first — immediate —
     * iteration lands.
     */
    @Volatile
    private var parityPolicy = ParityProbePolicy(
        probe = true,
        driveVerification = true,
        allowSelfHeal = true
    )

    /**
     * Resolve [parityProbePolicy] from persisted state. Fails OPEN to the
     * pre-cutover policy on a read error — probing when it turns out to be
     * meaningless only costs a wasted comparison, whereas silently not
     * probing during a real dual-run would starve the cutover streak.
     */
    private suspend fun resolveParityPolicy(): ParityProbePolicy {
        val committed = readCutoverCommitted()
        val diagnostic = readDashjDiagnostic()
        dashjDiagnosticOn = diagnostic
        return parityProbePolicy(committed, diagnostic)
    }

    /** The cutover is committed; an unreadable state reads as dual-run (see [resolveParityPolicy]). */
    private suspend fun readCutoverCommitted(): Boolean = try {
        !dashjEngineMayStart(CutoverState.fromStored(dashPayConfig.get(DashPayConfig.CUTOVER_STATE)))
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("parity policy: cutover state unreadable; assuming dual-run", t)
        false
    }

    /** The Tools "dashj sync (diagnostic)" toggle; unreadable reads as off. */
    private suspend fun readDashjDiagnostic(): Boolean = try {
        dashPayConfig.getDashjSyncDiagnostic()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        false
    }

    /** The Tools "dashj sync (diagnostic)" toggle as [resolveParityPolicy] last read it. */
    @Volatile
    private var dashjDiagnosticOn = false

    private val _verificationStatus = MutableStateFlow(L1VerificationStatus.UNKNOWN)

    /**
     * The coarse user-observable verification verdict (see
     * [L1VerificationStatus]). Fed by the progress monitor (SCANNING ↔
     * PROBING), the parity probe (VERIFIED/PROBING once synced) and the
     * decider/watchdog stand-downs (FAILED — terminal per process).
     */
    val verificationStatus: StateFlow<L1VerificationStatus> = _verificationStatus.asStateFlow()

    /** FAILED is terminal per process; everything else may transition freely. */
    private fun updateVerificationStatus(next: L1VerificationStatus) {
        if (_verificationStatus.value == L1VerificationStatus.FAILED) return
        _verificationStatus.value = next
    }

    /**
     * Fingerprints of synced-MISMATCH states whose outpoint diff was
     * already logged — once per process per distinct state, so a stable
     * mismatch doesn't re-dump the diff every 60s probe.
     */
    private val loggedDiffFingerprints = HashSet<String>()

    /** The auto-reset decision state (see [ShadowResetDecider] for the table). */
    private val resetDecider = ShadowResetDecider()

    /**
     * SDK engine loop-lifecycle ledger — see [logEngineDowntimeIfResuming].
     *
     * MO-995: `startIfEnabled`/`stop` tear down and relaunch FOUR long-lived
     * loops (progress monitor, parity probe, watchdog, wallet-event tap), and
     * nothing recorded how long the engine was actually down. Reconstructing a
     * 5h28m outage meant diffing timestamps by hand across a 60k-line log.
     */
    @Volatile
    private var startedAtMs = 0L

    @Volatile
    private var lastStopAtMs = 0L

    @Volatile
    private var stopCount = 0

    /** Once-per-process latch for the startup `WalletHistoryFacts` line. */
    @Volatile
    private var historyFactsLogged = false

    /**
     * The display DB was EMPTY when the startup facts line logged (fresh
     * restore, pre-sync) — re-log the real line once at the first
     * sync-settle edge (the same edge the replay memory telemetry uses).
     */
    @Volatile
    private var historyFactsAwaitingSettle = false

    /**
     * Log the one-shot `WalletHistoryFacts` line ([walletHistoryFactsLine])
     * — once per process, at wallet load (the shadow start that follows the
     * bind), never on a sync tick. An empty display DB logs its empty state
     * and arms the settle-edge re-log ([maybeLogHistoryFactsAtSettle]). A
     * failed read un-latches so the next start trigger retries. Never
     * throws (except cancellation).
     */
    private suspend fun logWalletHistoryFactsOnce() {
        val read = historyFacts ?: return
        if (historyFactsLogged) return
        historyFactsLogged = true
        try {
            val facts = read()
            log.info(walletHistoryFactsLine(facts))
            if (facts.oldestTxTimeMs == null || facts.txCount == 0) {
                historyFactsAwaitingSettle = true
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            historyFactsLogged = false
            log.warn("WalletHistoryFacts read failed; will retry on the next shadow start", t)
        }
    }

    /**
     * Contain one component read of the balance-facts snapshot: null on
     * failure (the line prints `unavailable` for it), cancellation
     * propagates. One WARN per failed component, so a single dead surface
     * never hides the others.
     */
    private suspend fun <T> balanceFactOrNull(what: String, block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("WalletBalanceFacts: {} read failed (printed as unavailable)", what, t)
        null
    }

    /**
     * Emit one `WalletBalanceFacts` snapshot line ([walletBalanceFactsLine])
     * — called at every sync-settle edge, and once at shadow start when the
     * engine is ALREADY caught up (so a rescan run logs a BEFORE line at
     * launch and an AFTER line at the post-replay settle; the before/after
     * total diff answers whether the rescan recovered missing funds, the
     * per-family map answers where they sit). All reads are local
     * (native balance(), manager account snapshot, one COUNT(*)) and run on
     * their own IO dispatchers inside the source; every component is
     * failure-contained ([balanceFactOrNull]) — the line always prints,
     * with `unavailable` for whatever could not be read. Never throws
     * (except cancellation).
     */
    private suspend fun logWalletBalanceFacts() {
        if (!balanceFactsEnabled) return
        val walletIdHex = runningWalletIdHex.value ?: return
        try {
            val split = balanceFactOrNull("native balance") { source.sdkBalanceDuffs(walletIdHex) }
            val accountFamilies = balanceFactOrNull("account balances") {
                source.sdkAccountBalancesJson(walletIdHex)
            }?.let(::parseAccountBalanceMap)
            val txCount = balanceFactOrNull("tx row count") { source.sdkStoredTxRowCount() }
            log.info(
                walletBalanceFactsLine(
                    WalletBalanceFacts(
                        totalDuffs = split?.let { it.first + it.second },
                        confirmedDuffs = split?.first,
                        unconfirmedDuffs = split?.second,
                        accountFamilies = accountFamilies,
                        txCount = txCount
                    )
                )
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("WalletBalanceFacts snapshot failed", t)
        }
    }

    /** The settle-edge re-log for a startup that found the display DB empty. */
    private suspend fun maybeLogHistoryFactsAtSettle() {
        if (!historyFactsAwaitingSettle) return
        historyFactsAwaitingSettle = false
        val read = historyFacts ?: return
        try {
            log.info(walletHistoryFactsLine(read()))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("WalletHistoryFacts settle-edge read failed", t)
        }
    }

    /** Fire-and-forget [startIfEnabled] for call sites that must not wait. */
    fun startInBackground(): Job = scope.launch { startIfEnabled() }

    /**
     * Start the shadow SPV sync + parity probe if (and only if) the flag
     * is on and the app wallet is bound to the SDK. Never throws (see
     * class KDoc); returns whether the shadow is running afterwards.
     */
    /**
     * [expectedExternalStopGeneration]: a filter-stall restart passes the
     * [externalStopGeneration] it sampled when it was decided, and this start
     * refuses under [mutex] if it has moved since. The check has to live
     * HERE, inside the critical section: the enablement read above suspends
     * on DataStore, and an external stop can arrive and complete in that gap
     * (review, 2026-09-23). Ordinary callers pass nothing.
     */
    suspend fun startIfEnabled(expectedExternalStopGeneration: Long? = null): Boolean {
        // The generation this start belongs to, sampled BEFORE any suspending
        // work (review, 2026-09-29): a scan-gate retry scheduled below carries
        // it, so a stop() that lands while this start is suspended (in the
        // enable read, on the mutex, or inside the gate) supersedes the retry
        // too, instead of the retry adopting the stop's new generation.
        val startGeneration = expectedExternalStopGeneration ?: externalStopGeneration
        if (!isEnabled()) return false
        return try {
            mutex.withLock {
                if (runningWalletIdHex.value != null) return true
                if (expectedExternalStopGeneration != null &&
                    externalStopGeneration != expectedExternalStopGeneration
                ) {
                    log.info(
                        "L1 shadow sync not started: an external stop() arrived after this restart was " +
                            "decided — the engine stays down"
                    )
                    return false
                }

                val walletIdHex = source.boundWalletIdOrNull()
                if (walletIdHex == null) {
                    log.info("L1 shadow sync not started: app wallet not bound to the SDK yet")
                    return false
                }
                // Bounded: this runs under [mutex], which stop() also takes.
                val gateOpen = withTimeoutOrNull(SCAN_GATE_TIMEOUT_MS) { scanMayAdvance(walletIdHex) } == true
                if (!gateOpen) {
                    if (externalStopGeneration != startGeneration) {
                        log.info("L1 shadow sync not started: an external stop() arrived during the scan gate")
                        return false
                    }
                    val retryInMs = scheduleScanGateRetry(startGeneration)
                    log.warn(
                        "L1 shadow sync not started: the address windows are narrow and their rescan " +
                            "debt is unrecorded (see the binder's scan gate); retrying in {}s",
                        retryInMs / 1000
                    )
                    return false
                }
                currentCoroutineContext()[Job].let { self -> scanGateRetryJob?.takeIf { it !== self }?.cancel() }

                holdingEngineStart {
                    val dataDir = File(spvDataDirPath()).apply { mkdirs() }
                    if (!source.isSpvRunning()) {
                        // Ordered DashPay bring-up BEFORE SPV: register the
                        // contact receival/external accounts so their DIP-15
                        // addresses are in the very first filter set, instead of
                        // registering them in a post-sync drain that the scan has
                        // already run past (FIXES-restored-wallets.md #1). Runs
                        // once per process here (guarded by runningWalletIdHex
                        // above). Best-effort: it returns a status rather than
                        // throwing, and any failure must not hold back SPV — Core
                        // sync is the wallet's primary function.
                        //
                        // Phase 1b item 10 (docs/upgrade-memory-and-sync-plan.md):
                        // …and with a BUDGET. The bring-up needs the seed, and the
                        // seed needs the lock-bound keystore (§12): on the reference
                        // install's locked overnight starts it ran 766 s, 1,438 s
                        // and 10,139 s with the filter position frozen, 0 of 177
                        // accounts drained, and the idle rule tore the service down
                        // before SPV ever began. Past the budget SPV starts; the
                        // bring-up finishes in the background and logs when it
                        // does, and the SDK marks late accounts covered at
                        // synced_height=0 so the next scan picks them up.
                        // A bring-up DETACHED by an earlier start may still be
                        // running. The runningWalletIdHex guard above does not
                        // cover that: a start which detached one and then failed
                        // (startSpv throwing, say) leaves it in flight with
                        // runningWalletIdHex still null. Adding a second
                        // startWalletSubsystems on top of it is exactly the
                        // overlap this must not create, so join the one in flight.
                        // A bring-up an earlier start left behind comes in two kinds:
                        // still ACTIVE (its start detached it at the budget), or
                        // CANCELLED but not COMPLETED — a stop() cancelled it and its
                        // native call has not returned yet. `isActive` is false for
                        // the second kind, and that is precisely the straggler a new
                        // bring-up must not run alongside (review, 2026-09-24), so
                        // the test is "not completed".
                        //
                        // Owned by the service from the moment one is created — not
                        // only once its budget expires. A caller cancelled during the
                        // wait (BindHealL1Starter.cancel() from shutdown, say) used to
                        // rethrow with the deferred neither recorded nor cancelled,
                        // so stop() saw nothing to stop while startWalletSubsystems
                        // was still live (review, 2026-09-23).
                        val straggler = detachedBringUp?.takeIf { !it.isCompleted }
                        val (bringUp, joined) = when {
                            straggler == null -> newBringUp(walletIdHex) to false
                            straggler.isCancelled -> {
                                log.info(
                                    "a cancelled DashPay bring-up is still inside its native call; waiting up to " +
                                        "{} ms for it before starting another",
                                    bringUpBudgetMs
                                )
                                val ended = withTimeoutOrNull(bringUpBudgetMs) { straggler.join(); true } == true
                                if (ended) {
                                    if (detachedBringUp === straggler) detachedBringUp = null
                                    newBringUp(walletIdHex) to false
                                } else {
                                    log.warn(
                                        "the cancelled DashPay bring-up is still running after the budget — starting " +
                                            "SPV without a new bring-up; it stays recorded until it ends"
                                    )
                                    null to false
                                }
                            }
                            else -> {
                                log.info("DashPay bring-up from an earlier start is still running; joining it")
                                straggler to true
                            }
                        }
                        if (bringUp != null) {
                            val outcome = try {
                                withTimeoutOrNull(bringUpBudgetMs) { bringUp.await() }
                            } catch (e: CancellationException) {
                                if (currentCoroutineContext().isActive) {
                                    // This caller is fine; the DEFERRED was cancelled —
                                    // a stop() took the bring-up down under us. No SPV.
                                    if (detachedBringUp === bringUp) detachedBringUp = null
                                    log.info("DashPay bring-up was cancelled by a stop; not starting SPV")
                                    return false
                                }
                                // Genuine caller cancellation: take the bring-up we
                                // created down with us; a joined one belongs to the
                                // start that detached it.
                                if (!joined) bringUp.cancel()
                                throw e
                            }
                            when {
                                outcome == null -> {
                                    log.warn(
                                        "DashPay bring-up before SPV exceeded its {} s budget — starting SPV now; " +
                                            "the bring-up continues in the background",
                                        bringUpBudgetMs / 1000
                                    )
                                    // Service-owned from here: nobody is awaiting it
                                    // any more, so stop() is the only thing that can
                                    // end it.
                                    detachedBringUp = bringUp
                                    scope.launch {
                                        bringUp.await()
                                            .onSuccess { if (it != null) log.info("DashPay bring-up (finished after SPV start): $it") }
                                            .onFailure { if (it !is CancellationException) log.warn("DashPay bring-up (after SPV start) failed", it) }
                                        if (detachedBringUp === bringUp) detachedBringUp = null
                                    }
                                }
                                outcome.isSuccess -> {
                                    if (detachedBringUp === bringUp) detachedBringUp = null
                                    outcome.getOrNull()?.let { log.info("DashPay bring-up before SPV: $it") }
                                }
                                else -> {
                                    if (detachedBringUp === bringUp) detachedBringUp = null
                                    val t = outcome.exceptionOrNull()
                                    if (t is CancellationException) throw t
                                    log.warn("DashPay bring-up before SPV failed; starting SPV anyway", t)
                                }
                            }
                        }
                        try {
                            if (!startSpvFinishingTeardown(dataDir.absolutePath, startGeneration)) {
                                log.info("L1 shadow sync not started: an external stop() arrived during the start")
                                return false
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            if (!source.isSpvTeardownIncomplete(t)) throw t
                            // Still refused after every round. A filter-stall
                            // restart has already torn its loops down, so
                            // nothing else would start the engine again: this
                            // refusal carries its own retry, as the scan
                            // gate's does.
                            if (externalStopGeneration != startGeneration) {
                                log.info("L1 shadow sync not started: an external stop() arrived during the start")
                                return false
                            }
                            val retryInMs = scheduleScanGateRetry(startGeneration)
                            log.warn(
                                "L1 shadow sync not started: an earlier SPV teardown has still not finished; " +
                                    "retrying in {}s",
                                retryInMs / 1000
                            )
                            return false
                        }
                    }
                    runningWalletIdHex.value = walletIdHex
                    // Only now: a start still refused over an unfinished
                    // teardown shares this backoff, and it gets past the gate.
                    scanGateRefusals = 0
                    // Seed the committed-cursor tracker from the durable
                    // watermark so the drain predicate has evidence before the
                    // session's first SyncHeightAdvanced event; a failed read
                    // leaves 0 (= unknown, never treated as lagging).
                    _engineWalletSyncedHeight.value = runCatching {
                        source.sdkWalletSyncedHeight(walletIdHex) ?: 0L
                    }.getOrElse { t ->
                        log.warn("durable syncedHeight seed read failed; cursor starts unknown", t)
                        0L
                    }
                    val durableGeneration = synchronized(durableHeightLock) {
                        durableSyncedHeight = _engineWalletSyncedHeight.value
                        durableHeightGeneration
                    }
                    lastProbeHeartbeatMs = nowMs()
                    logEngineDowntimeIfResuming()
                    startedAtMs = nowMs()
                    // Here, under [mutex], and not in the monitor: a reset holds [mutex] from
                    // the record's removal to the rows' deletion, so a monitor that only gets
                    // to run then cannot switch recording back on (pre-review, 2026-11-19).
                    // Not cancellable: the scanner is already published as running above, and
                    // a cancellation in this read would leave it so without the jobs below, for
                    // the next start to find "already running" (thepastaclaw on #1721).
                    withContext(NonCancellable) {
                        firstSyncRecordMutex.withLock {
                            firstSyncDoneWalletIdHex = readFirstSyncDone()
                            firstSyncRecordingAllowed = true
                        }
                    }
                    monitorJob =scope.launch { monitorProgress() }.logCompletion("progress monitor")
                    parityJob = scope.launch { parityLoop(walletIdHex) }.logCompletion("parity probe loop")
                    watchdogJob = scope.launch { watchdogLoop() }.logCompletion("probe watchdog")
                    eventTapJob = scope.launch { tapWalletEvents() }.logCompletion("wallet-event tap")
                    durableHeightJob = scope.launch { durableHeightLoop(walletIdHex, durableGeneration) }
                        .logCompletion("durable-height refresh")
                    log.info(
                        "L1 shadow SPV started for SDK wallet {}… (dataDir={}, default peer discovery); " +
                            "debug-only instrumentation — two SPV engines are now running",
                        walletIdHex.take(8), dataDir.absolutePath
                    )
                    // One-shot wallet-history facts at wallet load (once per
                    // process; runs after this mutex-held block returns).
                    scope.launch { logWalletHistoryFactsOnce() }
                    true
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("L1 shadow sync start failed; dashj behavior unchanged", t)
            false
        }
    }

    /**
     * Stop the probe loops and the Rust SPV client; SPV storage stays on
     * disk so the next start resumes. Safe to call when not running.
     */
    /** Create and RECORD a DashPay bring-up — service-owned from birth (see [startIfEnabled]). */
    private fun newBringUp(walletIdHex: String): Deferred<Result<String?>> =
        scope.async { runCatching { source.startWalletSubsystems(walletIdHex) } }.also { detachedBringUp = it }

    /**
     * The EXTERNAL stop — the foreground service's teardown, `stopSdkEngines`
     * before a wallet wipe, the shadow recovery paths. Invalidates any
     * filter-stall restart in flight (see [externalStopGeneration]) and then
     * tears the engine down. The restart itself uses [stopInternal], which
     * does not invalidate anything.
     */
    suspend fun stop() {
        externalStopGeneration++
        scanGateRetryJob?.cancel()
        scanGateRetryJob = null
        scanGateRefusals = 0
        stopInternal()
    }

    /**
     * Schedule the start again after a scan-gate refusal, or a start still
     * refused over an unfinished SPV teardown, with backoff; one
     * retry in flight at a time. Returns the delay. The retry carries the
     * ORIGINATING start's external-stop generation, so any stop after that
     * start began, including one that landed while it was inside the gate,
     * keeps the engine down.
     */
    private suspend fun scheduleScanGateRetry(generation: Long): Long {
        val attempt = scanGateRefusals++
        val delayMs = (scanGateRetryInitialMs shl attempt.coerceAtMost(20)).coerceAtMost(scanGateRetryMaxMs)
        // A refusal inside the retry itself must not cancel the job it runs in.
        val self = currentCoroutineContext()[Job]
        scanGateRetryJob?.takeIf { it !== self }?.cancel()
        scanGateRetryJob = scope.launch {
            delay(delayMs)
            startIfEnabled(expectedExternalStopGeneration = generation)
        }
        return delayMs
    }

    private suspend fun stopInternal() {
        mutex.withLock {
            // BEFORE the early return. A bring-up that outlived its budget is
            // not one of the loop jobs, and it is not covered by
            // runningWalletIdHex either — a start that detached one and then
            // failed leaves it running with that still null, so the return
            // below would step straight over it and the next start would run a
            // second startWalletSubsystems alongside it.
            detachedBringUp?.let {
                log.info("cancelling a DashPay bring-up still running past its budget")
                it.cancel()
                // Bounded: a bring-up inside its native call cannot observe
                // the cancel until that call returns, and an ordinary stop
                // must not hang on it. The callers that go on to REMOVE the
                // SDK wallet or the dataDir cannot accept that: they wait for
                // it themselves, under the mutex, in
                // quiesceBringUpForDestruction (review, 2026-09-25).
                val ended = withTimeoutOrNull(bringUpStopJoinMs) { it.join(); true } == true
                if (ended) {
                    detachedBringUp = null
                } else {
                    log.warn(
                        "the cancelled DashPay bring-up is still inside its native call after {} ms; it " +
                            "stays recorded so the next start waits for it instead of running a second one",
                        bringUpStopJoinMs
                    )
                }
            }
            val walletIdHex = runningWalletIdHex.value ?: return
            // Phase 1b item 13 (docs/upgrade-memory-and-sync-plan.md): the
            // watermark the SDK will resume from vs. what the engine had
            // actually committed. The app CANNOT flush it — the SDK's WalletDao
            // exposes no synced-height setter and the value is owned by the
            // native engine — so every stop logs the gap as the evidence for
            // Phase 1c item 15 (persist on a fixed cadence and on stop). On the
            // reference install the durable value trailed the committed cursor
            // by up to 155,000 blocks at teardown.
            val committedAtStop = _engineWalletSyncedHeight.value
            val filterAtStop = _progress.value.filterHeight
            runningWalletIdHex.value = null
            monitorJob?.cancel()
            monitorJob = null
            parityJob?.cancel()
            parityJob = null
            watchdogJob?.cancel()
            watchdogJob = null
            eventTapJob?.cancel()
            eventTapJob = null
            durableHeightJob?.cancel()
            durableHeightJob = null
            synchronized(breakdownLock) { breakdownRun.also { breakdownRun = null } }?.cancel()
            runCatching { source.stopSpv() }
                .onFailure { log.warn("failed to stop the shadow SPV client", it) }
            logWatermarkAtStop(walletIdHex, committedAtStop, filterAtStop)
            clearPublishedProgress() // the next session measures its own work
            _engineWalletSyncedHeight.value = 0L // re-seeded on the next start
            synchronized(durableHeightLock) {
                durableHeightGeneration++
                durableSyncedHeight = 0L
            }
            lastWalletEventMs = 0L // a fresh run must not inherit this run's liveness
            filterStallDecider.onEngineStopped() // …nor its wedge (the watchdog only runs while up)
            lastStopAtMs = nowMs()
            stopCount++
            log.info(
                "L1ShadowLifecycle STOPPED after {} up; all five loops torn down " +
                    "(progress monitor, parity probe, watchdog, wallet-event tap, durable-height refresh); " +
                    "teardown #{} this process. Nothing runs until the next startIfEnabled().",
                if (startedAtMs == 0L) "unknown" else humanDuration(lastStopAtMs - startedAtMs),
                stopCount
            )
        }
    }

    /**
     * Item 13 diagnostic: after the SPV client stopped, compare the SDK's
     * durable `syncedHeight` (what the next start resumes from) with the
     * cursor the engine had committed in this session. WARN when progress
     * will be re-walked. Never throws.
     */
    /**
     * Re-read [durableSyncedHeight] every [durableHeightRefreshMs] for this
     * run. On its own clock, not the progress feed's: that feed only emits on
     * change, so once the scan reports SYNCED it goes quiet while the SDK is
     * still persisting what it scanned — exactly the drain the service's
     * durable-lag hold watches. Fed from progress, the cached height froze
     * there, read as a stalled persister after ten minutes, and released the
     * hold mid-drain.
     */
    private suspend fun durableHeightLoop(walletIdHex: String, generation: Long) {
        while (currentCoroutineContext().isActive) {
            delay(durableHeightRefreshMs)
            refreshDurableSyncedHeight(walletIdHex, generation)
        }
    }

    /**
     * One cached read for [durableSyncedHeight]. A failed read keeps the last
     * value; a read that finishes after [stop] (a newer [generation]) is dropped.
     */
    private suspend fun refreshDurableSyncedHeight(walletIdHex: String, generation: Long) {
        val height = try {
            source.sdkWalletSyncedHeight(walletIdHex) ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.debug("durable syncedHeight refresh failed; keeping {}", durableSyncedHeight, t)
            return
        }
        synchronized(durableHeightLock) {
            if (generation == durableHeightGeneration) durableSyncedHeight = height
        }
    }

    private suspend fun logWatermarkAtStop(walletIdHex: String, committed: Long, filter: Long) {
        val durable = runCatching { source.sdkWalletSyncedHeight(walletIdHex) }.getOrNull()
        when {
            durable == null || committed <= 0L -> log.info(
                "L1ShadowLifecycle watermark at stop: durable syncedHeight={} committed cursor={} filter={}",
                durable ?: "unknown", committed, filter
            )
            durable < committed -> log.warn(
                "L1ShadowLifecycle watermark at stop: durable syncedHeight {} is {} blocks BEHIND the " +
                    "committed cursor {} (filter {}). The SDK persists its synced height at 5,000-block " +
                    "steps and the app has no setter for it, so the next start re-walks those blocks " +
                    "(Phase 1c item 15)",
                durable, committed - durable, committed, filter
            )
            else -> log.info(
                "L1ShadowLifecycle watermark at stop: durable syncedHeight {} covers the committed cursor {} (filter {})",
                durable, committed, filter
            )
        }
    }

    /** Whether the Rust SPV client is currently up (independent of the running latch). */
    suspend fun isShadowSpvRunning(): Boolean = source.isSpvRunning()

    /**
     * Ensure the shadow SPV client is running so a shield-from-wallet
     * broadcast has a live SPV to submit its L1 asset lock through.
     *
     * ## Why a shield depends on this (interim, SDK issue #4065)
     *
     * `ShieldedBalanceServiceImpl.shieldFromWallet` builds and broadcasts
     * the L1 asset lock via the SDK's own SPV peers (`SpvBroadcaster`).
     * In this half-migrated app the SDK's SPV runs ONLY as this service's
     * debug shadow sync — there is no separate SDK wallet engine yet. The
     * funding-gate evidence proves the shadow is SYNCED at probe time, but
     * the SPV can still be stopped by a lifecycle teardown ([stop]) or a
     * recovery window ([resetShadowState]/[recoverByRecreatingWallet])
     * between the last probe and the broadcast — the live
     * "Transaction broadcast failed: SPV client not started" failure. A
     * shield therefore calls this immediately before spending to guarantee
     * the SPV is up. Post-cutover the SDK's SPV is the real wallet engine
     * and always running, so this coupling disappears.
     *
     * Idempotent and inert while the flag is off (returns false, touches
     * nothing — a shield already requires the L1-shadow flag on). Shares
     * [mutex] with [stop]/[startIfEnabled]/[resetShadowState] so it can
     * never interleave a teardown mid-check; the residual window between
     * this returning true and the caller's broadcast is covered by the
     * broadcaster's NotBroadcast/retryable classification of a stopped-SPV
     * failure. Never throws (except cancellation).
     *
     * @return true when the SPV is running afterwards; false when the flag
     *   is off, no wallet is bound, or a (re)start failed.
     */
    suspend fun ensureSpvRunning(): Boolean {
        if (!isEnabled()) return false
        // Idempotent bring-up: starts the SPV + probe loops when the latch
        // is unset, no-ops (true) when already latched. Covers the common
        // "a lifecycle teardown cleared everything before the shield" case.
        if (!startIfEnabled()) return false
        // The latch being set does not itself prove the Rust client is up:
        // a reset stops+restarts it under [mutex], and an external teardown
        // can have stopped it while the latch survived. Verify and restart
        // in place (NOT a reset — that would wipe the scan state) under the
        // same mutex stop()/reset take, so this cannot race a teardown.
        return try {
            mutex.withLock {
                if (runningWalletIdHex.value == null) return@withLock false
                if (source.isSpvRunning()) return@withLock true
                val dataDir = File(spvDataDirPath()).apply { mkdirs() }
                holdingEngineStart { source.startSpv(dataDir.absolutePath) }
                log.info("ensureSpvRunning: restarted the shadow SPV client for a shield-from-wallet broadcast")
                true
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("ensureSpvRunning: failed to restart the shadow SPV client for a shield", t)
            false
        }
    }

    /**
     * Whether a rescan to birth is owed ([ShadowSyncProgress.rescanOwed]); true when the flag
     * cannot be read, so the funding gate stays closed.
     */
    private suspend fun readRescanOwed(): Boolean = try {
        dashPayConfig.getPreservingErrors(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) == true
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not read the owed-rescan flag; sends stay closed", t)
        true
    }

    /** The saved record, or null when there is none or it cannot be read (strict gate). */
    private suspend fun readFirstSyncDone(): String? = try {
        dashPayConfig.get(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not read the first-sync record; sends keep the strict gate", t)
        null
    }

    /**
     * Saves that [walletIdHex] finished its first scan. False when nothing was saved: the write
     * failed, the SDK does not own L1 yet (before the cutover this scan is a shadow next to
     * dashj, whose own replay still blocks the send screens), or a rescan to birth is still owed
     * ([DashPayConfig.SDK_RECOVERY_RESCAN_OWED], or that flag cannot be read). Until that rewind
     * is durable a snapshot can still report the height the scan had before it, and the strict
     * gate passing on it does not mean the rescan reached the tip.
     */
    private suspend fun recordFirstSyncDone(walletIdHex: String): Boolean = try {
        firstSyncRecordMutex.withLock {
            if (!firstSyncRecordingAllowed || !readCutoverCommitted() ||
                // A failed read throws, and nothing is saved (the catch below).
                dashPayConfig.getPreservingErrors(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) == true
            ) {
                false
            } else {
                dashPayConfig.set(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET, walletIdHex)
                firstSyncDoneWalletIdHex = walletIdHex
                log.info(
                    "L1 first scan finished for SDK wallet {}…: a catch-up no longer blocks sending",
                    walletIdHex.take(8)
                )
                true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not save the first-sync record; sends keep the strict gate", t)
        false
    }

    /**
     * The one place [progress] is written while the scanner runs. Its two inputs arrive on
     * different feeds: the SPV snapshot from the monitor, the wallet cursor from the event tap.
     * Each used to act on its own copy of the other, so a snapshot and a cursor event that
     * overlapped could both see the other's old value, and a cursor that caught up after the last
     * snapshot never reached the funding gate (thepastaclaw on #1721). Under
     * [progressPublishMutex] the latest of both is combined, the first-sync record is written
     * the first time the strict gate passes, and the result is published.
     *
     * [snapshot] is a new SPV snapshot, or null for a cursor move, which republishes the latest
     * one. Null back when there is no snapshot of this session yet.
     */
    private suspend fun publishProgress(snapshot: ShadowSyncProgress?): ShadowSyncProgress? =
        progressPublishMutex.withLock {
            val raw = snapshot ?: latestSpvSnapshot ?: return@withLock null
            latestSpvSnapshot = raw
            // The session's work floor: a running MINIMUM, because
            // the first snapshot reads the wallet's stored height and
            // the DashPay backfill rewinds the filter cursor below it
            // a few seconds later (§38.2). Zeros carry no position.
            if (raw.headerHeight > 0 && (sessionHeaderStart == 0L || raw.headerHeight < sessionHeaderStart)) {
                sessionHeaderStart = raw.headerHeight
            }
            if (raw.filterHeight > 0 && (sessionFilterStart == 0L || raw.filterHeight < sessionFilterStart)) {
                sessionFilterStart = raw.filterHeight
            }
            val sessionWalletIdHex = runningWalletIdHex.value
            var mapped = raw.copy(
                walletSyncedHeight = _engineWalletSyncedHeight.value,
                sessionHeaderStart = sessionHeaderStart,
                sessionFilterStart = sessionFilterStart,
                firstSyncDone = sessionWalletIdHex != null && firstSyncDoneWalletIdHex == sessionWalletIdHex,
                rescanOwed = readRescanOwed()
            )
            // The first time the strict gate passes for this wallet, its first scan
            // is over: saved, so later catch-ups do not block sending.
            if (!mapped.firstSyncDone && sessionWalletIdHex != null &&
                evaluateWalletFundingGate(mapped).allowed &&
                recordFirstSyncDone(sessionWalletIdHex)
            ) {
                mapped = mapped.copy(firstSyncDone = true)
            }
            _progress.value = mapped
            mapped
        }

    /**
     * Back to [ShadowSyncProgress.IDLE] for a stop or a reset, and the latest snapshot forgotten,
     * so a cursor event that arrives afterwards cannot publish the ended scan again.
     */
    private suspend fun clearPublishedProgress() = progressPublishMutex.withLock {
        latestSpvSnapshot = null
        _progress.value = ShadowSyncProgress.IDLE
        sessionHeaderStart = 0L
        sessionFilterStart = 0L
    }

    /**
     * Removes the first-sync record before the SDK wallet's rows, or the wallet, are deleted:
     * the scan that rebuilds them is a first scan again. False when it could not be removed,
     * in which case nothing may be deleted. The session running now does not write the record
     * again ([firstSyncRecordingAllowed]); the next one may.
     *
     * [then] runs only once the record is gone, still under [firstSyncRecordMutex], and its
     * result is returned: see [forgetFirstSyncDoneThenOweRescan]. It must not take
     * [progressPublishMutex], which is taken before this lock, never after it.
     */
    private suspend fun forgetFirstSyncDone(what: String, then: suspend () -> Boolean = { true }): Boolean =
        firstSyncRecordMutex.withLock {
            val removed = try {
                // First, and kept even if the removal fails: only the next session writes it again.
                firstSyncRecordingAllowed = false
                dashPayConfig.remove(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET)
                firstSyncDoneWalletIdHex = null
                true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.warn("{}: could not remove the first-sync record; it does not go ahead", what, t)
                false
            }
            removed && then()
        }

    /**
     * Settings → Rescan Blockchain and the recovery reset keep the wallet's rows but rewind its
     * scan to birth, and every send waits for that scan to reach the tip again, as during the
     * wallet's first scan. So the first-sync record is removed ([forgetFirstSyncDone]) and only
     * then [oweRescan] records the rescan as owed. Both happen under [firstSyncRecordMutex], so
     * a session that starts between them cannot save the record before the owed flag is there
     * for [recordFirstSyncDone] to see. The live progress is then published again at once, so
     * the funding gate does not keep the removed record for up to a second.
     *
     * False, and [oweRescan] never run, when the record could not be removed: the rescan must
     * not be armed with the record still saved. Otherwise [oweRescan]'s result. Throws nothing
     * but a cancellation, as long as [oweRescan] does not.
     */
    internal suspend fun forgetFirstSyncDoneThenOweRescan(what: String, oweRescan: suspend () -> Boolean): Boolean {
        val owed = forgetFirstSyncDone(what, oweRescan)
        publishProgress(null)
        return owed
    }

    /**
     * Mirror the manager's 1 Hz progress feed into [progress], logging the
     * one-line summary at most every [progressLogIntervalMs] — except the
     * one-time transitions into SYNCED/ERROR, which always log (they are
     * the events the harness exists to observe).
     *
     * Never dies silently: a failing upstream flow is logged and
     * re-collected after [LOOP_RETRY_DELAY_MS] (the probe/scan loops were
     * observed going dark for an hour in the field — see [watchdogLoop]).
     */
    private suspend fun monitorProgress() {
        var lastLogMs = 0L
        var lastPhase = ShadowSyncPhase.IDLE
        var lastTelemetryMs = 0L
        var telemetryActive = false
        var balanceFactsStartLogged = false
        while (currentCoroutineContext().isActive) {
            try {
                source.spvProgress().collect { data ->
                    // Carry the committed wallet cursor (seeded durable
                    // watermark, live SyncHeightAdvanced events) so the
                    // caught-up predicate can see block/tx-pipeline churn
                    // the typed SPV progress hides (fed at ≤1s staleness —
                    // this feed ticks at 1 Hz while SPV runs).
                    val mapped = checkNotNull(publishProgress(toShadowSyncProgress(data)))
                    filterStallDecider.onFilterProgress(mapped.filterHeight)
                    // Verification verdict from the chain state: still
                    // scanning until SYNCED, then "probing" until a parity
                    // probe upgrades to VERIFIED (which progress ticks must
                    // not downgrade — only a probe result may).
                    if (!mapped.synced) {
                        updateVerificationStatus(L1VerificationStatus.SCANNING)
                    } else if (_verificationStatus.value != L1VerificationStatus.VERIFIED) {
                        // PROBING means "synced, waiting on a parity verdict".
                        // When no meaningful verdict is coming — the cutover has
                        // committed, so dashj is either held (frozen, guaranteed
                        // mismatch) or a still-catching-up diagnostic backup —
                        // the chain state IS the whole verdict. Leaving it at
                        // PROBING is what pinned the shielded screen's "Almost
                        // done" toast forever.
                        updateVerificationStatus(
                            if (parityPolicy.driveVerification) {
                                L1VerificationStatus.PROBING
                            } else {
                                L1VerificationStatus.VERIFIED
                            }
                        )
                    }
                    if (mapped.phase == ShadowSyncPhase.SYNCED && lastPhase != ShadowSyncPhase.SYNCED) {
                        // One ping per edge into SYNCED: the parity loop
                        // probes immediately instead of leaving the funding
                        // gate closed until its next interval tick.
                        syncedEdgeSignal.trySend(Unit)
                    }
                    val now = nowMs()
                    val terminalTransition = mapped.phase != lastPhase &&
                        (mapped.phase == ShadowSyncPhase.SYNCED || mapped.phase == ShadowSyncPhase.ERROR)
                    if (terminalTransition || now - lastLogMs >= progressLogIntervalMs) {
                        log.info(shadowProgressLine(mapped))
                        lastLogMs = now
                    }
                    // Replay memory telemetry: one structured line per
                    // [progressLogIntervalMs] while the engine is actively
                    // syncing/replaying, riding this same 1 Hz feed (no new
                    // ticker/thread), plus one final SETTLED line the moment
                    // the caught-up predicate holds — the instrument for
                    // localizing the native-heap surge against progress.
                    if (mapped.replayActive) {
                        if (now - lastTelemetryMs >= progressLogIntervalMs) {
                            lastTelemetryMs = now
                            logReplayMemTelemetry(mapped, settled = false)
                        }
                        telemetryActive = true
                    } else if (telemetryActive) {
                        telemetryActive = false
                        logReplayMemTelemetry(mapped, settled = true)
                        // A startup that found the display DB empty (fresh
                        // restore) re-logs the real WalletHistoryFacts line
                        // now that the first sync has settled.
                        maybeLogHistoryFactsAtSettle()
                        // Every settle edge gets a balance snapshot — the
                        // AFTER line of a rescan run.
                        balanceFactsStartLogged = true
                        logWalletBalanceFacts()
                    } else if (!balanceFactsStartLogged) {
                        // The engine was ALREADY caught up when this monitor
                        // session began (no replay edge will fire): log the
                        // rescan experiment's BEFORE snapshot once.
                        balanceFactsStartLogged = true
                        logWalletBalanceFacts()
                    }
                    lastPhase = mapped.phase
                }
                return // upstream flow completed normally
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("L1Shadow progress monitor failed; re-collecting in ${LOOP_RETRY_DELAY_MS}ms", t)
                delay(LOOP_RETRY_DELAY_MS)
            }
        }
    }

    /**
     * Emit one [replayMemTelemetryLine] with the CURRENT process memory:
     * native heap from `android.os.Debug` (the surge under investigation
     * lives there — the Rust engine allocates natively), JVM heap from
     * [Runtime]. Host-JVM tests run with `returnDefaultValues` so the
     * Debug statics read 0 there; the line itself is pure and tested.
     */
    private fun logReplayMemTelemetry(p: ShadowSyncProgress, settled: Boolean) {
        val rt = Runtime.getRuntime()
        log.info(
            replayMemTelemetryLine(
                p,
                nativeHeapAllocatedBytes = android.os.Debug.getNativeHeapAllocatedSize(),
                nativeHeapSizeBytes = android.os.Debug.getNativeHeapSize(),
                jvmUsedBytes = rt.totalMemory() - rt.freeMemory(),
                jvmMaxBytes = rt.maxMemory(),
                settled = settled
            )
        )
    }

    /**
     * Mirror the manager's wallet-event feed into [txEvents], dropping
     * every event kind [parseL1TxEvent] does not recognize. Same
     * never-dies-silently re-collect discipline as [monitorProgress]:
     * losing this feed only degrades receives back to the Room-snapshot
     * cadence, but it should not do so silently.
     */
    private suspend fun tapWalletEvents() {
        var afterFailure = false
        while (currentCoroutineContext().isActive) {
            // A history change in a gap reaches no invalidation: the feed has
            // no replay, SPV is started before this tap and stopped after it,
            // and a failed collect leaves a retry delay. So every
            // (re)subscription revokes the findings. A change between here and
            // the subscription itself is still unseen by the tap; the
            // fingerprint check ([breakdownFindingsStillCurrent]) catches that.
            //
            // The session's first subscription needs no settle window: nothing
            // is known to be arriving. After a failure it does: a feed failing
            // every retry would otherwise free the hourly slot each time and
            // buy a full breakdown per probe tick, every one of them fenced by
            // the next failure. With the window, a broken feed simply keeps
            // parity unestablished until it has stayed up for one window.
            expireParityFindingsForNewTx(
                if (afterFailure) "the wallet-event tap re-subscribing" else "the wallet-event tap subscribing",
                settle = afterFailure
            )
            try {
                source.walletEventStrings().collect { debug ->
                    // Liveness for the filter-stall watchdog, stamped before
                    // any parsing: an event the parsers all drop still proves
                    // the engine is alive and producing.
                    lastWalletEventMs = nowMs()
                    filterStallDecider.onWalletEvent()
                    // Chainlock feed first: it rides the SAME event stream but
                    // on OTHER variants (ChainLockProcessed / BlockProcessed),
                    // which parseL1TxEvent drops. Monotonic — a replayed or
                    // out-of-order event must never lower the reported height
                    // (consumers read it as "proven chainlocked up to here").
                    parseL1ChainLockHeight(debug)?.let { height ->
                        val previous = _chainLockHeight.value
                        if (height > previous) {
                            _chainLockHeight.value = height
                            log.info("L1 engine chainlock height {} -> {}", previous, height)
                        }
                    }
                    // Committed-cursor feed for the drain predicate.
                    // LATEST-WINS (see [_engineWalletSyncedHeight]): after an
                    // armed rescan the first event is legitimately LOWER than
                    // the tracked value and must replace it.
                    parseL1SyncHeightAdvanced(debug)?.let { height ->
                        _engineWalletSyncedHeight.value = height
                        publishProgress(snapshot = null)
                    }
                    // A block that stored or confirmed a wallet transaction, or
                    // a sweep that removed one, changes the history the
                    // findings compared (a shared tx unconfirmed on both sides
                    // was left out of the value comparison), though neither is
                    // an instant-receive event.
                    if (l1EventChangesTxHistory(debug)) {
                        expireParityFindingsForNewTx()
                        return@collect
                    }
                    val event = parseL1TxEvent(debug) ?: return@collect
                    log.info("L1 engine tx event: {}", event)
                    // A transaction the findings never saw makes them stale:
                    // they described the history without it.
                    expireParityFindingsForNewTx()
                    if (!_txEvents.tryEmit(event)) {
                        log.warn("L1 tx-event buffer full; dropped {} (Room snapshot will reconcile)", event)
                    }
                }
                // Upstream flow completed normally: no events from here on.
                expireParityFindingsForNewTx("the wallet-event feed ending", settle = false)
                return
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // The gap starts now, not at the re-subscription after the delay.
                expireParityFindingsForNewTx("the wallet-event tap failing")
                afterFailure = true
                log.warn("L1 wallet-event tap failed; re-collecting in ${LOOP_RETRY_DELAY_MS}ms", t)
                delay(LOOP_RETRY_DELAY_MS)
            }
        }
    }

    private suspend fun parityLoop(walletIdHex: String) {
        // A ping left over from a previous run (or a pre-start edge) must
        // not double the startup probe below.
        while (syncedEdgeSignal.tryReceive().isSuccess) { /* drain */ }
        var loggedSuspension = false
        while (currentCoroutineContext().isActive) {
            lastProbeHeartbeatMs = nowMs()
            try {
                // Re-resolved every tick so the Tools DASHJ_SYNC_DIAGNOSTIC
                // toggle (and the cutover commit itself) take effect on a live
                // loop without a restart.
                val policy = resolveParityPolicy()
                parityPolicy = policy
                if (policy.probe) {
                    loggedSuspension = false
                    probeParity(walletIdHex)
                    if (dashjDiagnosticOn) {
                        // Hourly, so a diagnostic run can be followed in the
                        // log; otherwise the breakdown runs only for a report.
                        maybeLaunchParityBreakdown(walletIdHex)
                    }
                } else if (!loggedSuspension) {
                    loggedSuspension = true
                    log.info(
                        "L1Parity probing suspended: the cutover is committed and the dashj " +
                            "engine is held, so its balance is frozen at the cutover snapshot — " +
                            "any comparison against it is a guaranteed MISMATCH that measures " +
                            "nothing. Turn on the Tools 'dashj sync (diagnostic)' toggle to " +
                            "un-hold dashj and resume probing."
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("L1Parity probe failed; will retry on the next tick", t)
            }
            // The interval tick OR one SYNCED-edge ping, whichever comes
            // first — the schedule is otherwise unchanged. ADAPTIVE cadence:
            // fast ([parityIntervalMs]) only while the streak/commit still
            // needs feeding, relaxed ([paritySlowIntervalMs]) after — a
            // multi-day large-wallet sync must not pay the probe every 10s
            // forever (see [slowParityCadenceActive]).
            val interval = if (slowParityCadenceActive()) paritySlowIntervalMs else parityIntervalMs
            withTimeoutOrNull(interval) { syncedEdgeSignal.receive() }
        }
    }

    /**
     * Once-per-process latch: the fast parity cadence has served its purpose.
     * See [slowParityCadenceActive].
     */
    @Volatile
    private var slowParityCadenceLatched = false

    /**
     * Whether the probe may relax to [paritySlowIntervalMs]. The 10s fast
     * cadence exists ONLY to fill the cutover auto-commit streak quickly
     * ([CutoverPolicy.MIN_PARITY_STREAK] consecutive caught-up MATCH probes ≈
     * 20-30s at 10s cadence — see the [PARITY_INTERVAL_MS] KDoc). So the
     * cadence relaxes as soon as EITHER latch condition holds, once per
     * process:
     * - the cutover is already COMMITTED (the streak's consumer fired — every
     *   probe after that is pure monitoring), or
     * - the first sustained caught-up MATCH streak completed (the evidence
     *   window is full; [CutoverPolicy.MAX_PARITY_AGE_MILLIS] = 5 min keeps
     *   60s-cadence evidence comfortably fresh for the auto-commit observer).
     *
     * Deliberately NOT reverted on a later mismatch (spec'd behavior — one
     * latch, no flapping): the only cost is that a NEW persistent mismatch
     * takes ~3 min of consecutive slow probes to reach the rebuild decider
     * instead of ~30s, which only delays a self-heal, never skips it. The
     * SYNCED-edge ping still forces an immediate probe on every re-sync edge.
     * Fail-open to the FAST cadence on any read error (probing too often is
     * safe; probing too rarely could starve the streak).
     */
    private suspend fun slowParityCadenceActive(): Boolean {
        if (slowParityCadenceLatched) return true
        val committed = try {
            !dashjEngineMayStart(
                CutoverState.fromStored(dashPayConfig.get(DashPayConfig.CUTOVER_STATE))
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            false
        }
        val streakDone = !committed && parityStreakRecorder.snapshot()
            .takeLastWhile { it.caughtUp && it.match }
            .size >= CutoverPolicy.MIN_PARITY_STREAK
        if (committed || streakDone) {
            slowParityCadenceLatched = true
            log.info(
                "L1Parity cadence relaxing {}ms -> {}ms ({})",
                parityIntervalMs, paritySlowIntervalMs,
                if (committed) "cutover already committed" else "first sustained MATCH streak complete"
            )
            return true
        }
        return false
    }

    /**
     * The probe-loop watchdog. The parity loop died silently in the field
     * (no `L1Parity` line for an hour; cause unknown — an uncaught error
     * or a cancelled scope). Every [watchdogIntervalMs] this loop checks
     * the heartbeat [lastProbeHeartbeatMs] the parity loop stamps at each
     * iteration; if it goes stale for [probeStallThresholdMs] while the
     * service believes it is running, it logs ERROR and relaunches the
     * probe loop — ONCE per process ([ProbeWatchdogDecider]). A stall is
     * possible without the loop being dead (a probe call hung inside the
     * SDK); cancelling the old job before relaunching covers both.
     */
    private suspend fun watchdogLoop() {
        while (currentCoroutineContext().isActive) {
            delay(watchdogIntervalMs)
            try {
                checkProbeHeartbeat()
                checkFilterStall()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("L1Shadow watchdog check failed; will retry on the next tick", t)
            }
        }
    }

    private suspend fun checkProbeHeartbeat() {
        if (runningWalletIdHex.value == null) return
        val decision = watchdogDecider.onCheck(nowMs(), lastProbeHeartbeatMs)
        if (decision == ProbeWatchdogDecider.Decision.NONE) return
        mutex.withLock {
            val walletIdHex = runningWalletIdHex.value ?: return
            when (decision) {
                ProbeWatchdogDecider.Decision.RESTART -> {
                    log.error(
                        "L1Shadow watchdog: no parity probe for {}ms while the shadow is " +
                            "supposedly running — the probe loop died or hung silently; " +
                            "restarting it (once per process)",
                        nowMs() - lastProbeHeartbeatMs
                    )
                    parityJob?.cancel()
                    lastProbeHeartbeatMs = nowMs()
                    parityJob = scope.launch { parityLoop(walletIdHex) }
                        .logCompletion("parity probe loop (watchdog restart)")
                }
                ProbeWatchdogDecider.Decision.EXHAUSTED -> {
                    // No probe loop means parity can never be confirmed:
                    // surface the stand-down to the verification consumers.
                    _verificationStatus.value = L1VerificationStatus.FAILED
                    log.error(
                        "L1Shadow watchdog: the probe loop stalled again after its one " +
                            "watchdog restart — standing down (no further automatic " +
                            "restarts this process)"
                    )
                }
                ProbeWatchdogDecider.Decision.NONE -> Unit
            }
        }
    }

    /**
     * MO-1022: restart the SPV engine when the FILTER cursor is wedged.
     *
     * See [FilterStallWatchdogDecider] for the measured failures. Two shapes
     * are known (plan §34, corrected 2026-09-22). Inside one commit batch of
     * the target: the final batch's commit is held behind dash_spv's
     * committed-range sweep, which a restart only begins again — the decider
     * reports it and holds. Further out: the engine is honestly
     * `WaitingForConnections` on a device that has lost its network
     * (2026-09-22, 21 minutes), where a restart buys nothing until the
     * network returns; the watchdog does not check connectivity today.
     *
     * DELIBERATELY OUTSIDE [mutex]. Both [stop] and [startIfEnabled] take it
     * themselves, so taking it here would deadlock the watchdog against the
     * restart it is trying to perform. The cost is that a concurrent stop
     * can land between the two calls; [startIfEnabled] re-reads the enable
     * gate and the bound wallet, so the worst case is a start that declines.
     */
    private suspend fun checkFilterStall() {
        if (runningWalletIdHex.value == null) return
        val p = _progress.value
        filterStallRestartVerifier.onProgress(p.filterHeight, nowMs())?.let(::logStallRestartVerdict)
        val decision = filterStallDecider.onCheck(
            nowMs(), p.filterHeight, p.filterTarget, lastWalletEventMs, p.walletSyncedHeight
        )
        if (decision == FilterStallWatchdogDecider.Decision.NONE) return
        if (decision != FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH) {
            // About to act on a stall again: the previous restart, if any, did not recover it.
            filterStallRestartVerifier.onStallDecision(p.filterHeight, nowMs())?.let(::logStallRestartVerdict)
        }
        when (decision) {
            FilterStallWatchdogDecider.Decision.RESTART -> {
                log.error(
                    "L1Shadow filter-stall watchdog: the filter cursor has sat at {} of {} " +
                        "({} blocks short) for {}s — past the {}s threshold for a wallet whose " +
                        "durable watermark is {} ({} blocks from the target, so a restart " +
                        "re-walks that much) — restarting the SPV engine. Known shape (plan section 34): " +
                        "the device offline with the engine honestly WaitingForConnections, where this " +
                        "restart buys nothing until the network returns.",
                    p.filterHeight, p.filterTarget, p.filterTarget - p.filterHeight,
                    filterStallDecider.lastStillMs / 1000,
                    filterStallDecider.lastThresholdMs / 1000,
                    p.walletSyncedHeight, p.filterTarget - p.walletSyncedHeight
                )
                // THE RESTART MUST NOT RUN IN THIS COROUTINE. `stop()`
                // cancels `watchdogJob`, and this check runs INSIDE it — so
                // doing the restart inline cancels the very coroutine
                // performing it: `startIfEnabled()` throws
                // CancellationException at its first suspension point, the
                // engine stays stopped, and the watchdog has turned a
                // stalled-but-running engine into a dead one. Strictly worse
                // than no watchdog at all.
                //
                // Launching on the service [scope] (which `stop()` does NOT
                // cancel — it cancels the loop jobs only) is what
                // [checkProbeHeartbeat] already does for its own restart.
                // The new run installs a fresh watchdogJob.
                launchStallRestart(stuckAt = p.filterHeight)
            }
            FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH -> {
                // NO RESTART. Logged once per process, with everything needed
                // to recognise it in a support bundle without reading source.
                //
                // THE COST CLAIM HAS TO BE COMPUTED, NOT ASSUMED. A restart's
                // re-walk is the distance from the cursor BACK to the durable
                // watermark — not the cursor's distance to the target. Near the
                // tip the two values are often equal, and then a restart is
                // CHEAP and only the "useless" half of the argument holds.
                // The first version of this line reported
                // `filterTarget - walletSyncedHeight` as "blocks back" and so
                // claimed a 2,167-block re-walk on a release build where the
                // watermark and the cursor were both 1,555,999 and a restart
                // would have cost nothing. Suppression is still right there;
                // overstating why is not.
                val reWalk = p.filterHeight - p.walletSyncedHeight
                val costClause = when {
                    p.walletSyncedHeight <= 0L ->
                        "the durable watermark is not known yet, so the re-walk cost cannot be stated"
                    reWalk > 0L ->
                        "a restart resumes from the durable watermark ${p.walletSyncedHeight}, " +
                            "re-walking $reWalk blocks to get back here"
                    else ->
                        "a restart would be cheap here — the durable watermark " +
                            "${p.walletSyncedHeight} is level with the cursor — but no less useless"
                }
                log.error(
                    "L1Shadow filter-stall watchdog: SDK-FINAL-BATCH — the filter cursor has " +
                        "sat at {} of {} ({} blocks short, inside one {}-block dash_spv commit " +
                        "batch) for {}s with the wallet-event stream quiet. This is the " +
                        "final-batch park (plan section 34): the last batch's commit is held behind " +
                        "dash_spv's committed-range sweep — every filter since wallet birth re-tested " +
                        "against the scripts derived during the scan, inline on the filter task, " +
                        "dominated by BIP158 false positives — which a phone does not finish before " +
                        "something stops the engine. NOT restarting — a restart throws the walk away " +
                        "and begins it again; {}. It clears only when the sweep completes and its " +
                        "matched blocks are processed. Fixed upstream by dropping the sweep " +
                        "(rust-dashcore#1016); the engine's own run.log (files/sdk-logs/dash_spv/run.log, " +
                        "attached to support reports) carries the 'Rescan committed filters' line.",
                    p.filterHeight, p.filterTarget, p.filterTarget - p.filterHeight,
                    SDK_FILTER_BATCH_BLOCKS,
                    filterStallDecider.lastStillMs / 1000,
                    costClause
                )
            }
            FilterStallWatchdogDecider.Decision.EXHAUSTED -> {
                // No claim about the shape: a final-batch park that outlasts
                // FINAL_BATCH_RESTART_HOLD_MS falls through to this ladder too
                // (review nitpick, 2026-09-22), so the distance alone is stated.
                log.error(
                    "L1Shadow filter-stall watchdog: the filter cursor is still wedged at {} of " +
                        "{} ({} blocks short) after every restart this process was willing to " +
                        "spend — standing down. Needs an SDK-side fix.",
                    p.filterHeight, p.filterTarget, p.filterTarget - p.filterHeight
                )
            }
            FilterStallWatchdogDecider.Decision.NONE -> Unit
        }
    }

    /**
     * The RESTART verdict's action, on the service [scope] (which [stop] does
     * not cancel — see the comment at the call site). Internal so the ordering
     * against an external [stop] can be pinned by test.
     *
     * The generation is sampled HERE, when the restart is decided, not when
     * its coroutine gets to run: an external stop that lands in between is
     * just as much a stop as one that lands while our own [stopInternal] is
     * inside `stopSpv()`. In both cases the check after [stopInternal] sees a
     * moved generation and the engine stays down. The external stop's own
     * [stopInternal] queues behind ours on [mutex] and finds nothing running.
     */
    internal fun launchStallRestart(stuckAt: Long): Job {
        val generation = externalStopGeneration
        stallRestartJob?.cancel()
        val job = scope.launch {
            runCatching {
                stopInternal()
                if (externalStopGeneration != generation) {
                    log.info(
                        "L1Shadow filter-stall watchdog: an external stop() arrived during the restart — " +
                            "leaving the engine stopped (was stuck at {})",
                        stuckAt
                    )
                    return@runCatching null
                }
                // Re-validated under the start's own mutex: the enablement
                // read inside suspends, and a stop can land in that gap too.
                startIfEnabled(expectedExternalStopGeneration = generation)
            }.onSuccess { started ->
                when (started) {
                    true -> {
                        // The engine is up again; that is not yet a recovery (D-901b).
                        filterStallRestartVerifier.onRestarted(stuckAt, nowMs())
                        log.info(
                            "L1Shadow filter-stall watchdog: engine restarted (was stuck at {}) — not a " +
                                "recovery yet; judged by whether the filter cursor passes {}",
                            stuckAt, stuckAt
                        )
                    }
                    false -> log.info(
                        "L1Shadow filter-stall watchdog: engine restart declined to start (was stuck at {})",
                        stuckAt
                    )
                    null -> Unit
                }
            }.onFailure {
                if (it is CancellationException) throw it
                log.warn("L1Shadow filter-stall watchdog: the engine restart failed", it)
            }
        }.logCompletion("filter-stall engine restart")
        stallRestartJob = job
        return job
    }

    private fun logStallRestartVerdict(verdict: FilterStallRestartVerifier.Verdict) {
        when (verdict) {
            is FilterStallRestartVerifier.Verdict.Recovered -> log.info(
                "L1Shadow filter-stall watchdog: RECOVERED — the filter cursor passed {} (now {}) " +
                    "{}s after the restart",
                verdict.stuckAt, verdict.nowAt, verdict.elapsedMs / 1000
            )
            is FilterStallRestartVerifier.Verdict.NotRecovered -> log.error(
                "L1Shadow filter-stall watchdog: the restart did NOT recover — {}s later the filter " +
                    "cursor is at {}, {} the stuck height {} ({} consecutive restart(s) failed at this " +
                    "height).{}",
                verdict.elapsedMs / 1000,
                verdict.nowAt,
                if (verdict.sameHeight) "wedged again AT" else "still short of",
                verdict.stuckAt,
                verdict.consecutiveAtThisHeight,
                if (verdict.sameHeight) {
                    " A re-walk that wedges at the same height points at persisted SPV state, not a " +
                        "transient network or peer condition (QA D-901)."
                } else {
                    ""
                }
            )
        }
    }

    /**
     * Report the downtime that is ending, on the start that ends it.
     *
     * WHY A CONSUMER-SIDE GAP LINE AND NOT JUST THE STOP LINE: the stop is
     * already logged, but a stop is only a problem if nothing restarts — and
     * "nothing restarted" has no log line by construction, because the thing
     * that would log it is the thing that did not run. Measuring the gap on
     * the NEXT start needs no timer and no watchdog, and names the outage in
     * one greppable line.
     *
     * MO-995 field evidence (2026-09-02, launch 07:31:56 → 16:09):
     * `BlockchainServiceImpl - idling detected, stopping service` at 10:38:00
     * stopped this service, cancelling the progress monitor, the parity probe
     * loop, the watchdog and the event tap. [progress] is a StateFlow fed by
     * the cancelled monitor, so it froze at its last value and its consumers
     * simply stopped being called — for 5h28m, with no line from any of them.
     * `CutoverAutoCommitObserver` was armed and waiting that whole time and
     * emitted nothing, which is why the cutover fell through to the next
     * process start ten hours after the upgrade.
     *
     * SURVIVES THE DASHJ RETIREMENT (MO-992): post-retirement these loops are
     * not a debug shadow's, they are THE engine's, so an unnoticed teardown
     * stops being a lost readiness signal and becomes a wallet with no L1 at
     * all. This line is the instrument for that class of bug either way.
     *
     * Caller holds [mutex]; called before the loops relaunch. WARN past
     * [LONG_ENGINE_DOWNTIME_MS] because a routine idle-detector bounce is
     * seconds-to-minutes — hours means nothing brought the engine back.
     */
    private fun logEngineDowntimeIfResuming() {
        if (lastStopAtMs == 0L) return // first start of this process — no gap to report
        val downMs = nowMs() - lastStopAtMs
        val message = "L1ShadowLifecycle RESUMING after {} down (teardown #{} this process); " +
            "the progress feed and every consumer of it were silent for that whole span"
        if (downMs >= LONG_ENGINE_DOWNTIME_MS) {
            log.warn(message, humanDuration(downMs), stopCount)
        } else {
            log.info(message, humanDuration(downMs), stopCount)
        }
    }

    /**
     * Attach a completion logger so no shadow loop ever dies silently:
     * normal completion and cancellation log at INFO, an escaped failure
     * logs the cause at WARN (loop bodies catch-and-continue, so a WARN
     * here means the loop machinery itself broke).
     */
    private fun Job.logCompletion(name: String): Job = apply {
        invokeOnCompletion { cause ->
            when (cause) {
                null -> log.info("L1Shadow {} completed", name)
                is CancellationException ->
                    log.info("L1Shadow {} cancelled ({})", name, cause.message ?: "no reason given")
                else -> log.warn("L1Shadow $name DIED with an escaped failure", cause)
            }
        }
    }

    /**
     * One parity measurement (see class KDoc for semantics). Internal so
     * tests drive single probes without the 10s ([PARITY_INTERVAL_MS])
     * loop. Returns null when
     * the dashj wallet is not available (probe skipped, nothing published).
     */
    internal suspend fun probeParity(walletIdHex: String): ParityReport? {
        val (sdkConfirmed, sdkUnconfirmed) = source.sdkBalanceDuffs(walletIdHex)
        val sdkTxCount = source.sdkTxCount(walletIdHex)
        val dashjBalances = source.dashjBalanceDuffs()
        val dashjTxCount = source.dashjTxCount()
        if (dashjBalances == null || dashjTxCount == null) {
            log.info("L1Parity probe skipped: dashj wallet not available")
            return null
        }
        val report = buildParityReport(
            sdkConfirmedDuffs = sdkConfirmed,
            sdkUnconfirmedDuffs = sdkUnconfirmed,
            dashjEstimatedDuffs = dashjBalances.first,
            dashjAvailableDuffs = dashjBalances.second,
            sdkTxCount = sdkTxCount,
            dashjTxCount = dashjTxCount,
            sdkSynced = _progress.value.synced,
            timestampMs = nowMs()
        )
        _latestParity.value = report
        // The cutover parity streak counts an observation only when the SDK's
        // filter scan has caught up to the tip — NOT the never-latching SYNCED
        // flag (see ParityObservation.caughtUp / ShadowSyncProgress.scanCaughtUpToTip).
        parityStreakRecorder.record(
            report,
            caughtUp = _progress.value.scanCaughtUpToTip,
            atElapsedMillis = android.os.SystemClock.elapsedRealtime()
        )
        if (BuildConfig.DEBUG) {
            // Verbose parity ticker — debug/QA builds only (owner's decision:
            // the shadow FEATURE ships in release, its chatty logging doesn't).
            // Everything above (latestParity, streak, verification status)
            // still runs in ALL builds — release consumers depend on it.
            log.info(parityLogLine(report))
        }
        // Post-cutover the SDK is the wallet of record and dashj is at best a
        // catching-up diagnostic backup, so a disagreement is evidence about
        // DASHJ, not about the SDK — it must not move the user-facing verdict
        // (see parityProbePolicy). Pre-cutover this is the original behaviour.
        if (report.sdkSynced && parityPolicy.driveVerification) {
            // The same evidence the funding gate requires: BOTH balance
            // variants matching (see evaluateWalletFundingGate). A synced
            // mismatch stays PROBING unless the decider below makes it
            // terminal (FAILED).
            updateVerificationStatus(
                if (report.balancesMatch && report.confirmedBalancesMatch) {
                    L1VerificationStatus.VERIFIED
                } else {
                    L1VerificationStatus.PROBING
                }
            )
        }

        if (BuildConfig.DEBUG && report.sdkSynced && !report.balancesMatch) {
            // The outpoint-level dump exists purely as log evidence for the
            // SDK bug report — debug/QA builds only, like the ticker above.
            maybeLogOutpointDiff(walletIdHex, report)
        }
        if (!parityPolicy.allowSelfHeal) {
            // Post-cutover the SDK wallet IS the ledger of record. Rebuilding
            // it (or standing down to FAILED) because a diagnostic dashj
            // engine that is still catching up disagrees would destroy the
            // authoritative side on the word of the unauthoritative one.
            // The report/streak/logging above still publish — the diagnostic
            // stays fully useful, it just cannot act.
            return report
        }
        // The inflated auto-reset rule only means anything once dashj's own
        // initial sync is genuinely complete (see isDashjChainCaughtUp — the
        // live 02:38 incident: a dashj chain replay made a CORRECT SDK view
        // read as inflated and the hard reset destroyed it).
        val progressSnapshot = _progress.value
        val dashjChainHead = source.dashjChainHeadHeight()
        val dashjCaughtUp = isDashjChainCaughtUp(dashjChainHead, progressSnapshot.bestKnownTipHeight)
        if (report.sdkSynced && !report.balancesMatch &&
            report.sdkDuffs > report.dashjDuffs && !dashjCaughtUp
        ) {
            log.info(
                "L1Parity inflated-mismatch self-heal suppressed: dashj chain head {} vs SDK " +
                    "tip {} (must be within {} blocks) — dashj is still mid-initial-sync/replay, " +
                    "so sdk > dashj is expected until it catches up; not counted toward the " +
                    "rebuild streak",
                dashjChainHead, progressSnapshot.bestKnownTipHeight, DASHJ_TIP_TOLERANCE_BLOCKS
            )
        }
        val decision = resetDecider.onProbe(
            report,
            scanLooksComplete = progressSnapshot.scanLooksComplete,
            recentSelfSpendMarker =
                lastSelfSpendMs != 0L && nowMs() - lastSelfSpendMs <= SELF_SPEND_GRACE_MS,
            dashjChainCaughtUp = dashjCaughtUp
        )
        when (decision) {
            ShadowResetDecider.Decision.REBUILD_WALLET -> {
                // ADVISORY ONLY. This used to run recreateWalletInBackground():
                // unbind the SDK wallet, clear all SDK persistence, delete the
                // SPV data dir, re-bind and rescan from birth. Retired with the
                // dashj fallback (Phase 1a item 2): the SDK wallet is the ledger
                // of record, and on the emulator upgrade test this wiped a
                // just-synced wallet on a transient inflation. Log the evidence
                // for the SDK bug report; L1ShadowDebugReset is the manual path.
                val direction = if (report.sdkDuffs > report.dashjDuffs) "INFLATED" else "DEFICIT"
                log.warn(
                    "L1Parity {} MISMATCH persisted for {} consecutive synced probes " +
                        "(sdk={} vs dashj={} duffs, delta={}, sdkTx={} dashjTx={}) — the SDK " +
                        "L1 wallet ledger disagrees with dashj. Automatic SDK-wallet rebuild is " +
                        "DISABLED (no-fallback cutover policy); not acting. Use the debug reset " +
                        "or a seed restore if the mismatch is real",
                    direction, ShadowResetDecider.RESET_CONSECUTIVE_PROBES,
                    report.sdkDuffs, report.dashjDuffs, report.sdkDuffs - report.dashjDuffs,
                    report.sdkTxCount, report.dashjTxCount
                )
            }
            ShadowResetDecider.Decision.STAND_DOWN -> {
                _verificationStatus.value = L1VerificationStatus.FAILED
                log.error(
                    "L1Parity MISMATCH SURVIVED the full SDK-wallet rebuild (sdk={} vs " +
                        "dashj={} duffs, delta={}) — this is a DETERMINISTIC SDK ledger bug that " +
                        "no APK-side self-heal can fix; it must be fixed upstream (rust dash-spv " +
                        "/ key-wallet). Standing down: NO further automatic rebuilds this process, " +
                        "dashj stays primary and the parity gate keeps the cutover blocked " +
                        "(the correct safety). Verification marked FAILED",
                    report.sdkDuffs, report.dashjDuffs, report.sdkDuffs - report.dashjDuffs
                )
            }
            ShadowResetDecider.Decision.NONE -> Unit
        }
        return report
    }

    /**
     * Log the outpoint-level SDK-vs-dashj diff for a synced MISMATCH, once
     * per process per distinct (balances, tx counts) state — the evidence
     * block for the SDK bug report. Failures propagate to [parityLoop]'s
     * catch (best-effort diagnostics must not kill the probe).
     */
    private suspend fun maybeLogOutpointDiff(walletIdHex: String, report: ParityReport) {
        val fingerprint =
            "${report.sdkDuffs}:${report.dashjDuffs}:${report.sdkTxCount}:${report.dashjTxCount}"
        if (!loggedDiffFingerprints.add(fingerprint)) return
        val dashjUtxos = source.dashjUnspentUtxos()
        if (dashjUtxos == null) {
            log.info("L1ParityDiff skipped: dashj wallet not available")
            loggedDiffFingerprints.remove(fingerprint) // retry next probe
            return
        }
        val sdkUtxos = source.sdkUnspentUtxos(walletIdHex)
        log.warn(l1OutpointDiffLog(computeL1OutpointDiff(sdkUtxos, dashjUtxos)))
    }

    // ── Transaction-level parity breakdown ────────────────────────────

    /**
     * The latest breakdown, this process's or the one [breakdownStore] held at
     * the first read — for whichever SDK wallet it was computed for; readers
     * only ever see it for that wallet ([latestParityBreakdown]). Written
     * under [breakdownLock].
     */
    @Volatile
    private var latestBreakdown: StoredParityBreakdown? = null

    @Volatile
    private var breakdownStoreLoaded = false

    /** Guards the breakdown state and serializes every [breakdownStore] write and clear. */
    private val breakdownLock = Any()

    /**
     * Bumped by [discardParityBreakdown] (wallet wipe, ledger rebuild); under
     * [breakdownLock]. A run, or a first [breakdownStore] read, that began in
     * an earlier epoch keeps nothing, so a run that finishes after the wipe
     * cannot write the wiped wallet's txids back.
     */
    private var breakdownEpoch = 0L

    /**
     * Advanced by every wallet transaction event, every block that stored or
     * confirmed one, every sweep that removed one and every app-side repair
     * that changed a stored net ([expireParityFindingsForNewTx],
     * [storedNetsRepaired]);
     * under [breakdownLock]. A run that began under an older generation read a
     * history without that transaction: it may still keep its text, but it
     * must not publish findings or touch the hourly cadence, or a clean sheet
     * for the old history would come back as the verdict for the new one.
     */
    private var txHistoryGeneration = 0L

    /**
     * How many wallet wipes and SDK ledger rebuilds are in progress
     * ([closeParityBreakdown]); under [breakdownLock]. While above zero no run
     * is admitted ([startParityBreakdown]).
     *
     * The epoch alone is not enough: [discardParityBreakdown] fences the runs
     * that exist when it is called, but a reset still has to stop SPV before
     * it deletes the rows, and the shadow still reads as running and caught up
     * meanwhile. A report or probe in that gap started a run under the NEW
     * epoch that read the OLD ledger and, finishing after the deletion, passed
     * every check — clean findings for a ledger that no longer existed, and
     * the hourly slot spent on them.
     */
    private var breakdownClosedBy = 0

    /**
     * The run in flight, if any: at most one at a time, shared by the hourly
     * diagnostic run and a report (a report joins a run already going). Kept
     * until it has COMPLETED, not just while active: it is published before
     * it is started ([startParityBreakdown]). Cancelled by [stop] and by a
     * wallet wipe.
     */
    @Volatile
    private var breakdownRun: Deferred<ParityBreakdownRunResult>? = null

    /** When this process last completed a run — the hourly cadence. In memory only. */
    @Volatile
    private var lastBreakdownRunMs: Long? = null

    /**
     * When dashj last reached 100 % this stretch, as
     * `BlockchainServiceImpl.dashjCaughtUpAtMs` stamped it — or null while it
     * is still behind (or the diagnostic is off).
     *
     * The breakdown has two gates and they used to disagree. This one decides
     * whether a run is WORTH STARTING; the diagnostic's own freshness check
     * decides whether its result may be used, and only accepts findings
     * computed at or after this moment. A run launched while dashj was behind
     * therefore produced findings the verdict could never accept — and still
     * consumed the hourly slot, so the readout said "full parity not
     * established" for up to an hour after it was. Measured at 49 and 52
     * minutes on two wallets in QA run 27.
     *
     * Volatile rather than locked: written from the service's publish path,
     * read from the probe loop and the breakdown's own completion.
     */
    @Volatile
    private var dashjCaughtUpAtMs: Long? = null

    /**
     * Tell the harness when dashj reached 100 % ([atMs]), or that it is behind
     * again (null). Called by the diagnostic as it stamps its own catch-up
     * moment, so both gates read one fact instead of two.
     */
    fun dashjCaughtUp(atMs: Long?) {
        val released = synchronized(breakdownLock) {
            val previous = dashjCaughtUpAtMs
            if (previous == atMs) return
            dashjCaughtUpAtMs = atMs
            // A catch-up moment that moved FORWARD invalidates whatever was
            // computed against the old one — the verdict applies the same test
            // and will reject it. Without releasing the slot the findings are
            // rejected and no replacement may run for the rest of the hour,
            // which is the same defect this change set out to fix, reached from
            // the other side: dashj falls behind, catches up again, and the
            // readout holds at "full parity not established".
            //
            // Under [breakdownLock] with the completion that assigns the slot,
            // so the two cannot interleave: a run finishing after this point
            // sees the new stamp and finds itself unusable, and one that
            // finished before it has its slot cleared here.
            if (atMs != null && (previous == null || atMs > previous) && lastBreakdownRunMs != null) {
                lastBreakdownRunMs = null
                true
            } else {
                false
            }
        }
        log.info(
            "ParityBreakdown: dashj caught-up stamp {}{}",
            atMs ?: "cleared (dashj is behind)",
            if (released) " — hourly slot released, the next probe recomputes" else ""
        )
    }

    /** After a failed or skipped run, no hourly attempt before this (wall clock, [nowMs]). */
    @Volatile
    private var breakdownRetryNotBeforeMs = 0L

    @Volatile
    private var breakdownUnavailableLogged = false

    /**
     * The latest [ParityBreakdown] for SDK wallet [walletIdHex] as its log
     * text, from this process or — after a restart — from [breakdownStore];
     * null when none was computed for that wallet. The first call reads a
     * small file: call off the main thread.
     */
    internal fun latestParityBreakdown(walletIdHex: String): StoredParityBreakdown? {
        if (!breakdownStoreLoaded) {
            val epoch = synchronized(breakdownLock) { breakdownEpoch }
            val loaded = breakdownStore?.load()
            synchronized(breakdownLock) {
                // A wipe since the read: what was read is the wiped wallet's.
                if (epoch == breakdownEpoch && !breakdownStoreLoaded) {
                    val current = latestBreakdown
                    if (loaded != null && (current == null || loaded.computedAtMs > current.computedAtMs)) {
                        latestBreakdown = loaded
                    }
                    breakdownStoreLoaded = true
                }
            }
        }
        return latestBreakdown?.takeIf { it.walletIdHex == walletIdHex }
    }

    /**
     * A new transaction arrived, or a block stored or confirmed one, or a
     * sweep removed one ([l1EventChangesTxHistory]): the completed findings described a
     * history without that change, so they can no longer establish parity for
     * the history with it. Dropping them makes the verdict fall back to "not
     * established" until a run has compared the new state.
     *
     * A run IN FLIGHT is just as stale — it may already have read its inputs —
     * so the event also advances [txHistoryGeneration]. A run started under an
     * older generation still keeps its text (it is a true account of the
     * moment it read), but publishes no findings and leaves the cadence alone
     * ([keepParityBreakdown], [runParityBreakdown]). That applies to the
     * first run of the process too: nothing completed is needed for the
     * generation to move.
     *
     * Unlike [discardParityBreakdown] this keeps the stored breakdown text —
     * it is timestamped and remains a valid account of the moment it was
     * computed, which is what a support report wants. Only the verdict's
     * input goes.
     *
     * The cadence is reset so the next probe tick can recompute rather than
     * waiting out the hour, held off by [PARITY_BREAKDOWN_TX_SETTLE_MS] past
     * the LATEST event, so a burst (one event per CoinJoin record) produces
     * one run after it ends, not one per transaction.
     *
     * Also the conservative answer when a change may have gone unreported:
     * a gap in the event tap ([tapWalletEvents]) and a store that no longer
     * matches the findings' fingerprint ([breakdownFindingsStillCurrent]).
     *
     * @param settle hold the next run off by the settle window. False for the
     *   tap's first subscription of a session and a feed that ended: nothing
     *   is known to be arriving, so a recompute need not wait.
     * @param onlyIfStill expire only while these exact findings are the
     *   published ones. A check that read them may finish after a newer run
     *   replaced them, and must not revoke findings it never checked.
     */
    private fun expireParityFindingsForNewTx(
        cause: String = "a new transaction",
        settle: Boolean = true,
        onlyIfStill: TimedBreakdownFindings? = null
    ) {
        val expired = synchronized(breakdownLock) {
            if (onlyIfStill != null && _latestBreakdownFindings.value !== onlyIfStill) return
            txHistoryGeneration++
            val hadSomething = _latestBreakdownFindings.value != null ||
                lastBreakdownRunMs != null ||
                inFlightParityBreakdown(breakdownRun) != null
            _latestBreakdownFindings.value = null
            lastBreakdownRunMs = null
            if (settle) {
                breakdownRetryNotBeforeMs = maxOf(
                    breakdownRetryNotBeforeMs,
                    nowMs() + PARITY_BREAKDOWN_TX_SETTLE_MS
                )
            }
            hadSomething
        }
        // Logged only when something was expired, so a burst normally logs
        // once: its later events find nothing left (unless a run is still in
        // flight) and only extend the settle window.
        if (expired) {
            log.info("ParityBreakdown: findings expired by {}; recomputing after the settle window", cause)
        }
    }

    /**
     * The app itself rewrote [count] stored transaction nets in the SDK store
     * (`SdkTxStoreWalker`'s reattribution write-back, reached from the display
     * pipeline and its paged reconcile walk). The breakdown compares exactly
     * those nets, but the write is not the engine's, so no wallet event
     * reports it: without this call a breakdown that read the wrong net kept
     * its VALUES_DIFFER for the rest of the hour, and one that read it while
     * the repair committed could still publish. Same invalidation as an engine
     * event ([expireParityFindingsForNewTx]): findings cleared, generation
     * advanced, hourly slot released, settle window. Zero changes nothing.
     *
     * Called synchronously after the repair's transaction has committed, from
     * whichever thread ran it; never blocks beyond [breakdownLock].
     */
    fun storedNetsRepaired(count: Int) {
        if (count <= 0) return
        expireParityFindingsForNewTx("$count stored net(s) repaired in the SDK store")
    }

    /**
     * Whether [findings] still describe the SDK store, checked against the
     * store itself rather than against the events that report changes to it.
     *
     * Every other invalidation needs an event to reach the tap, and events can
     * be lost: the SDK's event buffer drops when full, and the tap is not
     * subscribed while it starts, stops or recovers. So before the findings
     * may support a verdict, the diagnostic pass re-reads the store's
     * [SdkTxStoreFingerprint] and compares it with the one the run recorded
     * from its own input. Equal means the SDK side the run compared is still
     * exactly the store's state.
     *
     * Not equal expires the findings, as a lost event would have
     * ([expireParityFindingsForNewTx], settle window included: a lost event
     * usually means a burst), and returns false; the next probe recomputes.
     * Findings without a fingerprint, or for a wallet other than the one
     * running, are not current, and neither is a store that cannot be read
     * now (that one is left in place: if the store reads the same later, the
     * findings are still true of it).
     *
     * One aggregate over the wallet's txid set per call; call off the main
     * thread. Never throws, except cancellation.
     */
    suspend fun breakdownFindingsStillCurrent(findings: TimedBreakdownFindings): Boolean {
        val expected = findings.storeFingerprint ?: return false
        val walletIdHex = findings.walletIdHex ?: return false
        val running = runningWalletIdHex.value
        if (running != null && running != walletIdHex) {
            expireParityFindingsForNewTx("a different SDK wallet running", settle = false, onlyIfStill = findings)
            return false
        }
        val current = try {
            source.sdkTxStoreFingerprint(walletIdHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.debug("ParityBreakdown: SDK store fingerprint unreadable", t)
            null
        } ?: return false
        if (current == expected) return true
        expireParityFindingsForNewTx(
            "an SDK store change no event reported (wallet txids ${expected.rows} -> ${current.rows})",
            onlyIfStill = findings
        )
        return false
    }

    /**
     * Forget the breakdown (memory and [breakdownStore]) and cancel a run in
     * flight. The epoch bump fences a run that cannot be stopped in time — it
     * finishes without keeping or logging anything.
     *
     * Two callers, one rule: the breakdown describes a ledger that is about to
     * stop existing.
     *
     *  - a wallet wipe ([clearForWalletWipe]) — the stored breakdown carries
     *    this wallet's txids and amounts and must never reach the next
     *    wallet's support report;
     *  - an SDK LEDGER REBUILD: `resetShadowState()` deletes the L1 rows and
     *    `recoverByRecreatingWallet()` removes and restores the SDK wallet.
     *    Neither is a wipe, so neither used to come through here and completed
     *    findings survived both. With dashj still at 100 % a pre-rebuild clean
     *    sheet stayed eligible, so a rebuilt ledger with matching balances and
     *    counts but a wrong stored net could be published as MATCH without any
     *    value comparison of the rebuilt state — until the next hourly run.
     *
     * Clearing the findings makes the verdict fall back to "not established",
     * and resetting the cadence lets a fresh breakdown run immediately rather
     * than waiting out the hour.
     */
    private suspend fun discardParityBreakdown(why: String) {
        val run = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(breakdownLock) {
                breakdownEpoch++
                latestBreakdown = null
                // The findings described the ledger that is going away.
                // Clearing them means the verdict falls back to "not
                // established" rather than carrying a stale clean sheet over.
                _latestBreakdownFindings.value = null
                breakdownStoreLoaded = true // the file is gone; nothing to load
                lastBreakdownRunMs = null
                breakdownRetryNotBeforeMs = 0L
                breakdownStore?.clear()
                breakdownRun.also { breakdownRun = null }
            }
        }
        run?.cancel()
        log.info("ParityBreakdown: discarded — {}", why)
    }

    /**
     * Refuse new runs until the matching [reopenParityBreakdown] — for the
     * whole of a wipe or ledger rebuild, from before its
     * [discardParityBreakdown] to after its last destructive step. Not
     * suspending, so the caller can pair it with a `finally` that is sure to
     * run: a failed reset must not leave the breakdown closed for good.
     */
    private fun closeParityBreakdown() {
        synchronized(breakdownLock) { breakdownClosedBy++ }
    }

    /**
     * Undo one [closeParityBreakdown]. The epoch moves again on the way out,
     * so nothing that began while closed — a first [breakdownStore] read
     * included — survives into the rebuilt ledger.
     */
    private fun reopenParityBreakdown() {
        synchronized(breakdownLock) {
            breakdownClosedBy--
            breakdownEpoch++
        }
    }

    /**
     * The SDK's txid set is complete enough to compare: the same caught-up
     * test the parity streak uses. Not sufficient on its own — that test
     * ignores the block/transaction pipeline, so [runParityBreakdown] also
     * waits for the committed wallet height ([sdkStillProcessingReason]).
     */
    private fun sdkCaughtUpForBreakdown(): Boolean =
        _progress.value.let { it.synced || it.scanCaughtUpToTip }

    /**
     * The hourly diagnostic run ([ParityBreakdownTrigger.PROBE]), called from
     * the probe loop while the dashj sync diagnostic is on, so a diagnostic
     * run can be followed in the log. Only once the SDK has caught up. Never
     * blocks the probe loop: the run is its own job on [scope].
     */
    private fun maybeLaunchParityBreakdown(walletIdHex: String) {
        if (!sdkCaughtUpForBreakdown()) return
        // dashj still behind: the comparison would be against a partial dashj
        // set — every transaction it has not reached yet counts as sdk-only —
        // and the verdict would reject the result anyway for being older than
        // the catch-up moment. Starting it would spend the hourly slot on an
        // answer nobody can use.
        if (dashjCaughtUpAtMs == null) return
        if (inFlightParityBreakdown(breakdownRun) != null) return
        val now = nowMs()
        if (now < breakdownRetryNotBeforeMs) return
        if (!parityBreakdownDue(now, lastBreakdownRunMs)) return
        startParityBreakdown(walletIdHex, ParityBreakdownTrigger.PROBE)
    }

    /**
     * Start a run, or return the one already in flight (started or not) — or,
     * while a wipe or ledger rebuild is in progress ([breakdownClosedBy]), an
     * already-completed [ParityBreakdownRunResult.Unavailable].
     */
    private fun startParityBreakdown(
        walletIdHex: String,
        trigger: ParityBreakdownTrigger
    ): Deferred<ParityBreakdownRunResult> {
        val run = synchronized(breakdownLock) {
            if (breakdownClosedBy > 0) {
                return kotlinx.coroutines.CompletableDeferred(
                    ParityBreakdownRunResult.Unavailable(PARITY_BREAKDOWN_LEDGER_REBUILD)
                )
            }
            inFlightParityBreakdown(breakdownRun)?.let { return it }
            val epoch = breakdownEpoch
            // Taken before the run reads anything, so a transaction that
            // arrives at any point during the run makes it stale.
            val generation = txHistoryGeneration
            // LAZY so the field is set before the body runs (an Unconfined
            // scope would otherwise run it inside this lock). Published
            // unstarted: callers in the gap below see it as in flight
            // ([inFlightParityBreakdown]), not as finished.
            scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                runParityBreakdown(walletIdHex, trigger, epoch, generation)
            }.also { breakdownRun = it }
        }
        run.start()
        return run
    }

    /**
     * A fresh [ParityBreakdown] for a support report (Report Issue / Contact
     * Support), waiting at most [timeoutMs].
     *
     * Applies once the cutover is committed, and before it only with the dashj
     * sync diagnostic on ([parityBreakdownAppliesToReport]). When no fresh run
     * is possible — the SDK has not caught up or is still processing
     * transactions, the run timed out or failed — the last stored result for
     * the running SDK wallet is returned with the reason (none when the
     * shadow is not running: no wallet to match it to). A timed-out run is
     * not cancelled: it finishes in the background, logs its block and stores
     * it for the next report. Never throws, except to propagate the caller's
     * own cancellation.
     */
    internal suspend fun parityBreakdownForReport(
        timeoutMs: Long = PARITY_BREAKDOWN_REPORT_TIMEOUT_MS
    ): ReportParityBreakdown {
        if (!parityBreakdownAppliesToReport(readCutoverCommitted(), readDashjDiagnostic())) {
            return ReportParityBreakdown.NOT_APPLICABLE
        }
        val walletIdHex = runningWalletIdHex.value
        val reason = when {
            walletIdHex == null -> "SDK sync not running"
            !sdkCaughtUpForBreakdown() -> "SDK not synced"
            else -> {
                val run = startParityBreakdown(walletIdHex, ParityBreakdownTrigger.REPORT)
                val result = withTimeoutOrNull(timeoutMs) {
                    try {
                        run.await()
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive() // our own cancellation propagates
                        ParityBreakdownRunResult.Failed("cancelled")
                    }
                }
                when (result) {
                    is ParityBreakdownRunResult.Done -> return ReportParityBreakdown(result.stored, null)
                    is ParityBreakdownRunResult.Unavailable -> result.what
                    is ParityBreakdownRunResult.Failed -> "failed (${result.what})"
                    null -> {
                        log.info(
                            "ParityBreakdown for the report timed out after {}; it continues in the background",
                            humanDuration(timeoutMs)
                        )
                        "timed out after ${humanDuration(timeoutMs)}"
                    }
                }
            }
        }
        val fallback = try {
            walletIdHex?.let {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { latestParityBreakdown(it) }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        }
        return ReportParityBreakdown(fallback, reason)
    }

    /**
     * One breakdown run: the SDK txid set (one SQL pass), then one pass over
     * dashj's transactions, then the pure [computeParityBreakdown]. Both
     * inputs are dropped when this returns; only the text is kept (in memory
     * and in [breakdownStore]), and only if no wallet wipe happened since
     * [epoch]. Its findings and its cadence update count only if no
     * transaction arrived since [generation] ([txHistoryGeneration]). Never
     * throws, except cancellation.
     *
     * Waits for the SDK's transaction processing, not just its filter scan:
     * a transaction below dashj's comparison height that the SDK has matched
     * but not yet imported would otherwise read as dashj-only. The committed
     * wallet height is read BEFORE the SDK txid set, so every transaction at
     * or below it is already in the store when the set is read.
     */
    private suspend fun runParityBreakdown(
        walletIdHex: String,
        trigger: ParityBreakdownTrigger,
        epoch: Long,
        generation: Long
    ): ParityBreakdownRunResult {
        val result = try {
            val startedMs = nowMs()
            val startedNanos = System.nanoTime()
            val sdkWalletHeight = _engineWalletSyncedHeight.value
            // Cheap early answer (dashj's last block seen) before the two
            // full reads; the dashj pass below re-checks with its own height.
            val stillProcessing = source.dashjChainHeadHeight()?.let { sdkStillProcessingReason(sdkWalletHeight, it) }
            if (stillProcessing != null) {
                log.info("ParityBreakdown skipped: {}", stillProcessing)
                ParityBreakdownRunResult.Unavailable(stillProcessing)
            } else {
                val sdkTxids = source.sdkTxidHeights(walletIdHex)
                val dashj = sdkTxids?.let { source.dashjBreakdownFacts(it.keys) }
                if (sdkTxids == null || dashj == null) {
                    val what = if (sdkTxids == null) "SDK txid set not available" else "dashj wallet not available"
                    if (!breakdownUnavailableLogged) {
                        breakdownUnavailableLogged = true
                        log.info("ParityBreakdown skipped: {}", what)
                    }
                    ParityBreakdownRunResult.Unavailable(what)
                } else {
                    val processing = sdkStillProcessingReason(sdkWalletHeight, dashj.lastBlockSeenHeight)
                    if (processing != null) {
                        log.info("ParityBreakdown skipped: {}", processing)
                        ParityBreakdownRunResult.Unavailable(processing)
                    } else {
                        val breakdown = computeParityBreakdown(dashj.txs, sdkTxids, dashj.lastBlockSeenHeight)
                        // What the findings are true of: the SDK side exactly as
                        // this run read it, from the same single query.
                        val storeFingerprint = fingerprintOf(sdkTxids)
                        val tookMs = (System.nanoTime() - startedNanos) / 1_000_000
                        val text = parityBreakdownLog(breakdown, startedMs, tookMs, trigger.label, dashj.classifyFailures)
                        val stored = StoredParityBreakdown(walletIdHex, startedMs, text, findingsOf(breakdown))
                        when (keepParityBreakdown(stored, storeFingerprint, epoch, generation)) {
                            BreakdownKept.PUBLISHED -> {
                                log.info(text)
                                ParityBreakdownRunResult.Done(stored)
                            }
                            BreakdownKept.STALE_HISTORY -> {
                                log.info(text)
                                log.info(
                                    "ParityBreakdown: a new transaction arrived while it ran — kept for reports, " +
                                        "but its findings are not the verdict; recomputing after the settle window"
                                )
                                ParityBreakdownRunResult.Done(stored)
                            }
                            BreakdownKept.WIPED -> {
                                log.info("ParityBreakdown discarded: the wallet was wiped while it ran")
                                ParityBreakdownRunResult.Unavailable(PARITY_BREAKDOWN_WIPED)
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // The class only, in the log and the result: wallet.log and the
            // parity attachment (parityBreakdownForReport) both go out with the
            // support report, and a message can carry a path.
            log.warn("ParityBreakdown failed ({})", t.javaClass.simpleName)
            ParityBreakdownRunResult.Failed(t.javaClass.simpleName)
        }
        synchronized(breakdownLock) {
            // A wipe (epoch) or a new transaction (generation) since the start:
            // the cadence belongs to whatever replaces this run. A stale run
            // must neither take the hour nor push the settle window out to the
            // retry back-off.
            if (epoch == breakdownEpoch && generation == txHistoryGeneration) {
                if (result is ParityBreakdownRunResult.Done) {
                    // Spend the hourly slot only on a result the verdict can
                    // accept. The stamp can move WHILE a run is in flight —
                    // after an app restart the run and the stamp land in the
                    // same second — and a run that lost that race must not
                    // lock the next one out for an hour.
                    if (parityBreakdownIsUsable(result.stored.computedAtMs, dashjCaughtUpAtMs)) {
                        lastBreakdownRunMs = result.stored.computedAtMs
                    } else {
                        log.info(
                            "ParityBreakdown: computed at {} but dashj caught up at {} — not recorded " +
                                "against the hourly cadence, the next probe recomputes",
                            result.stored.computedAtMs,
                            dashjCaughtUpAtMs
                        )
                    }
                } else {
                    breakdownRetryNotBeforeMs = nowMs() + PARITY_BREAKDOWN_RETRY_MS
                }
            }
        }
        return result
    }

    /** What [keepParityBreakdown] did with a finished run. */
    private enum class BreakdownKept {
        /** Kept, and its findings are the verdict's input. */
        PUBLISHED,

        /** Kept as text for reports; a transaction arrived since it started, so no findings. */
        STALE_HISTORY,

        /** A wallet wipe or ledger rebuild since it started: nothing kept. */
        WIPED
    }

    /**
     * Keep [stored] as the latest result (memory and [breakdownStore]) unless
     * a wallet wipe happened since [epoch], and publish its findings, with the
     * [storeFingerprint] of the SDK state they describe, unless a transaction
     * arrived since [generation]. The checks and the writes are one step under
     * [breakdownLock], so neither a wipe nor a transaction event can slip in
     * between the check and the publication.
     */
    private suspend fun keepParityBreakdown(
        stored: StoredParityBreakdown,
        storeFingerprint: SdkTxStoreFingerprint,
        epoch: Long,
        generation: Long
    ): BreakdownKept =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(breakdownLock) {
                if (epoch != breakdownEpoch) {
                    BreakdownKept.WIPED
                } else {
                    latestBreakdown = stored
                    breakdownStore?.save(stored)
                    if (generation == txHistoryGeneration) {
                        stored.findings?.let {
                            _latestBreakdownFindings.value = TimedBreakdownFindings(
                                stored.computedAtMs,
                                it,
                                stored.walletIdHex,
                                storeFingerprint
                            )
                        }
                        BreakdownKept.PUBLISHED
                    } else {
                        BreakdownKept.STALE_HISTORY
                    }
                }
            }
        }

    /**
     * Under [mutex], after the caller's stop. That stop only logs a
     * `stopSpv` whose native teardown outlived its wait, and the teardown's
     * last persist can write the old client's files back into an SPV dataDir
     * deleted meanwhile; the next start, which waits such a teardown out
     * ([startSpvFinishingTeardown]), would then open them. So the callers
     * that delete stop the client again here until the SDK reports the
     * teardown through, and delete only after that.
     *
     * Only a stop that returns is that report. One that fails for any other
     * reason proves nothing about the client's writers — after a native
     * panic the SDK answers every stop with `SpvProcessRestartRequired` for
     * the rest of the process — so it is not retried and refuses the caller.
     *
     * @param rounds how many more stops to try, [spvTeardownRetryDelayMs]
     *   apart, while the SDK reports the teardown still running.
     * @return whether the caller may delete. False means no stop succeeded:
     *   the caller must leave the SDK wallet and the dataDir alone.
     */
    private suspend fun confirmSpvTeardownForDestruction(what: String, rounds: Int): Boolean {
        var round = 0
        while (true) {
            try {
                source.stopSpv()
                return true
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (!source.isSpvTeardownIncomplete(t)) {
                    log.error(
                        "{}: the SPV stop failed, so its teardown is unconfirmed — refusing to remove the " +
                            "SDK wallet or the SPV dataDir underneath it; nothing was touched",
                        what, t
                    )
                    return false
                }
            }
            if (round >= rounds) {
                log.error(
                    "{}: the SPV teardown is still running after {} more stops — refusing to remove the " +
                        "SDK wallet or the SPV dataDir underneath it; nothing was touched",
                    what, round
                )
                return false
            }
            round++
            log.warn("{}: the SPV teardown has not finished — waiting before stopping again (round {})", what, round)
            delay(spvTeardownRetryDelayMs)
        }
    }

    /**
     * Under [mutex]. A bring-up that [stopInternal] cancelled but could not
     * join is still INSIDE `startWalletSubsystems` — still using the SDK
     * wallet and the SPV dataDir the caller is about to remove. A stop may
     * leave it be; a destructive step may not: removing the wallet row or the
     * directory underneath a native call is a use-after-free with extra
     * steps (review, 2026-09-25). So the destructive callers wait for it
     * here, holding the mutex so no start can create another meanwhile.
     *
     * @param budgetMs how long to wait; null waits as long as it takes,
     *   logging every [DESTRUCTION_WAIT_LOG_SLICE_MS] so the log shows what
     *   the caller is waiting on.
     * @return whether the bring-up has ended and the caller may proceed.
     *   False means it is still running when the budget expired: the caller
     *   must leave the SDK wallet and the dataDir alone.
     */
    private suspend fun quiesceBringUpForDestruction(what: String, budgetMs: Long?): Boolean {
        val live = detachedBringUp?.takeIf { !it.isCompleted } ?: return true
        live.cancel()
        log.warn(
            "{}: a cancelled DashPay bring-up is still inside its native call — waiting {} for it " +
                "before touching the SDK wallet or the SPV dataDir",
            what,
            budgetMs?.let { "up to $it ms" } ?: "as long as it takes"
        )
        var waitedMs = 0L
        while (!live.isCompleted) {
            val slice = if (budgetMs == null) {
                DESTRUCTION_WAIT_LOG_SLICE_MS
            } else {
                minOf(DESTRUCTION_WAIT_LOG_SLICE_MS, budgetMs - waitedMs)
            }
            if (slice <= 0) break
            val ended = withTimeoutOrNull(slice) { live.join(); true } == true
            if (ended) break
            waitedMs += slice
            if (budgetMs != null && waitedMs >= budgetMs) break
            log.warn("{}: still waiting on the DashPay bring-up's native call after {} s", what, waitedMs / 1000)
        }
        if (!live.isCompleted) {
            log.error(
                "{}: the DashPay bring-up is still inside its native call after {} ms — refusing to " +
                    "remove the SDK wallet or the SPV dataDir underneath it; nothing was touched",
                what, waitedMs
            )
            return false
        }
        if (detachedBringUp === live) detachedBringUp = null
        return true
    }

    /**
     * Tear down and rebuild the shadow SPV's PERSISTED state, then restart
     * SPV for a fresh full scan (the scan start comes from the wallet's
     * stored birth height Rust-side — no height override). Sequencing:
     *
     * 1. stop the Rust client;
     * 2. destroy the SPV storage —
     *    - `hard = true` (the default and the only reliable mode): delete
     *      the shadow dataDir (`filesDir/l1_shadow_spv/<network>`)
     *      RECURSIVELY at the filesystem level, logging the directory and
     *      deleted file count. This is app-owned storage nothing else
     *      touches, and the client was just stopped (Rust unlocks the dir
     *      on stop), so the delete is safe;
     *    - `hard = false` (legacy): the SDK's `clearSpvStorage`, which is
     *      a GUARANTEED no-op at this point in the sequence — the Rust
     *      runtime drops the client (and with it the only reference to
     *      the dataDir) on stop, so the call errors without touching a
     *      file and the surviving header store + scan watermark suppress
     *      the rescan (the live sdk=0 deficit incident; full trace on
     *      [L1ShadowSource.clearSpvStorage]). Kept only so a future fixed
     *      SDK can be exercised;
     * 3. delete the SDK wallet's L1 TXO/transaction rows (see
     *    [L1ShadowSource.clearSdkL1Rows] for why raw Room deletes are the
     *    only SDK surface for this);
     * 4. stamp the persisted reset marker
     *    ([DashPayConfig.L1_SHADOW_LAST_RESET]) so a post-reset sdk=0
     *    deficit is recognizable as reset-aftermath, even across a
     *    process death ([ShadowResetDecider]);
     * 5. restart SPV.
     *
     * NOTE: this is NO LONGER called automatically by the parity probe —
     * an inflated mismatch now only detects and blocks (see the
     * [ShadowResetDecider] KDoc), never wipes. It remains a MANUAL debug
     * tool, reachable via the debug broadcast ([L1ShadowDebugReset]) and
     * callable directly for a debug screen. NOTE: the live Rust wallet's
     * in-memory TXO view is NOT rebuilt by this call (the SDK offers no
     * in-process reload short of `removeWallet`'s destructive cascade —
     * which is exactly what [recoverByRecreatingWallet] runs); the
     * persisted rows are clean immediately and the in-memory view is
     * rebuilt from them on the next app start.
     *
     * Returns whether the reset ran (false when the shadow isn't running
     * or a step failed; failures are logged, never thrown).
     */
    suspend fun resetShadowState(hard: Boolean = true): Boolean {
        // No breakdown may START until the rows are gone: one started in
        // between would read the old ledger and publish it as the new one's.
        closeParityBreakdown()
        return try {
            mutex.withLock {
                val walletIdHex = runningWalletIdHex.value
                if (walletIdHex == null) {
                    log.info("L1 shadow reset skipped: shadow sync not running")
                    return false
                }
                // BEFORE the L1 rows go: a clean sheet describes the ledger that
                // is about to stop existing.
                discardParityBreakdown("L1 shadow state reset")
                log.warn(
                    "L1 shadow {} reset: stopping SPV, {}, clearing L1 rows, rescanning",
                    if (hard) "HARD" else "soft",
                    if (hard) "deleting the SPV dataDir" else "clearing SPV storage via the SDK"
                )
                // A hard reset deletes the dataDir a straggling bring-up may
                // still be using (a start that found one running past its
                // budget starts SPV next to it). Refuse rather than delete
                // underneath it; nothing has been touched yet.
                if (hard && !quiesceBringUpForDestruction("shadow hard reset", destructiveBringUpJoinMs)) {
                    return false
                }
                // The L1 rows below are what a paid-history marker vouches
                // for: it is dropped, and not recorded again until they are
                // gone (or the reset failed); nothing is deleted if it cannot
                // be dropped.
                try {
                    if (!beginPaidHistoryInvalidation(walletIdHex, "shadow reset")) {
                        return false
                    }
                    if (!forgetFirstSyncDone("shadow reset")) return false
                    runCatching { source.stopSpv() }
                        .onFailure { log.warn("shadow reset: SPV stop failed; continuing", it) }
                    clearPublishedProgress() // the rescan is a new session's work
                    // Pre-reset parity evidence must never count toward a cutover.
                    parityStreakRecorder.clear()
                    if (hard) {
                        deleteSpvDataDir()
                    }
                    source.clearSdkL1Rows(walletIdHex)
                } finally {
                    endPaidHistoryInvalidation(walletIdHex, "shadow reset")
                }
                if (!hard) {
                    source.clearSpvStorage()
                }
                runCatching { dashPayConfig.set(DashPayConfig.L1_SHADOW_LAST_RESET, nowMs()) }
                    .onFailure { log.warn("shadow reset: failed to persist the reset marker", it) }
                val dataDir = File(spvDataDirPath()).apply { mkdirs() }
                holdingEngineStart { source.startSpv(dataDir.absolutePath) }
                log.info(
                    "L1 shadow SPV restarted after reset (dataDir={}, fresh full scan from the " +
                        "wallet's stored birth height)",
                    dataDir.absolutePath
                )
                true
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error("L1 shadow reset failed; the shadow may need a manual restart", t)
            false
        } finally {
            reopenParityBreakdown()
        }
    }

    /**
     * Drop the paid contact address history marker for [walletIdHex] before
     * its SDK transaction store is deleted, holding its recording until
     * [endPaidHistoryInvalidation] ([ContactPaidHistoryInvalidation.begin]);
     * false (logged) when it could not be dropped, or the drop threw. Call
     * inside a `try` whose `finally` runs [endPaidHistoryInvalidation].
     */
    private suspend fun beginPaidHistoryInvalidation(walletIdHex: String, what: String): Boolean {
        val dropped = try {
            contactPaidHistory.begin(walletIdHex)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("{}: dropping the paid contact address history marker failed", what, e)
            false
        }
        if (!dropped) {
            log.error(
                "{}: the paid contact address history marker for wallet {}… could not be dropped; " +
                    "refusing to delete the SDK transaction store it vouches for",
                what, walletIdHex.take(8)
            )
        }
        return dropped
    }

    /**
     * Ends [beginPaidHistoryInvalidation], whether the deletion completed,
     * failed or was cancelled ([ContactPaidHistoryInvalidation.end]): drops
     * the marker again — a lookup that read the old store's state just before
     * the first drop may have recorded it since — and lets it be recorded
     * once more. Runs even in a cancelled coroutine: skipped, the marker could
     * not be recorded again in this process. Best effort — logged, never
     * throws.
     */
    private suspend fun endPaidHistoryInvalidation(walletIdHex: String, what: String) {
        val dropped = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                contactPaidHistory.end(walletIdHex)
            }
        } catch (e: Exception) {
            log.warn("{}: re-dropping the paid contact address history marker failed", what, e)
            return
        }
        if (!dropped) log.warn("{}: re-dropping the paid contact address history marker failed", what)
    }

    /** Fire-and-forget hard [resetShadowState], for the debug broadcast trigger. */
    fun hardResetInBackground(): Job = scope.launch { resetShadowState(hard = true) }

    /**
     * Fire-and-forget [recoverByRecreatingWallet] — the entry point for
     * the probe decision (which must not await it: the recovery cancels
     * the very parity loop the decision fires from) and for the debug
     * broadcast trigger (`--ez recreate true`, [L1ShadowDebugReset]).
     */
    fun recreateWalletInBackground(): Job = scope.launch { recoverByRecreatingWallet() }

    /**
     * The DEFINITIVE shadow-state recovery: full SDK-wallet RE-CREATION.
     *
     * ## Why the hard reset is not enough — where the watermark really lives
     *
     * Live evidence (third failure mode): after a hard reset (shadow SPV
     * dataDir recursively deleted AND the wallet's Room TXO/tx rows
     * deleted) a full header/filter re-download completed but the wallet
     * re-discovered NOTHING — sdk=0 duffs / 0 TXOs / 0 txs vs dashj
     * 154427919 / 128 / 436. Traced through the SDK sources: the
     * per-wallet filter-scan watermark is `WalletEntity.syncedHeight`
     * (`kotlin-sdk/.../persistence/entities/WalletEntity.kt:50`), written
     * back on every changeset header
     * (`PlatformWalletPersistenceHandler.onWalletChangesetHeader`, :424)
     * and rehydrated on `loadPersistedWallets` into the Rust wallet's
     * `WalletMetadata.synced_height`
     * (`onLoadWalletList` → `buildUtxoRestoreData`, handler :1312/:1405 →
     * `rs-platform-wallet-ffi/src/persistence.rs:2914`, overriding the
     * `from_wallet` default; struct field `key-wallet/src/wallet/
     * metadata.rs:21`). The SPV filter scanner then starts at
     * `synced_height + 1` (`dash-spv/src/sync/filters/manager.rs:187`)
     * and drops any wallet with `synced_height >= batch_end` before its
     * scripts are ever matched (`manager.rs:739-752`) — so the re-download
     * re-fetches every filter and MATCHES NONE of them. The watermark
     * lives in the WALLET's persisted state (the Room `wallets` row +
     * the rehydrated Rust wallet object), NOT in the SPV dataDir (which
     * holds only chain data — headers/filters/masternodes/peers and one
     * chain-global `last_target_height`, `dash-spv/src/storage/
     * metadata.rs:11`). No combination of dataDir + TXO/tx row deletion
     * can ever clear it; destroying and re-creating the wallet is the
     * only SDK surface that does.
     *
     * ## Sequence
     *
     * 1. [stop] the shadow (probe loops cancelled, Rust SPV client
     *    stopped) and stop the shielded runtime — nothing may touch the
     *    wallet's rows mid-removal;
     * 2. [DashSdkService.removeAppWallet]: the SDK's full removal cascade
     *    (Room wallet/identity/TXO/address/shielded rows — including the
     *    `wallets` row carrying `syncedHeight` — plus the Keystore-backed
     *    identity keys and mnemonic, and the native wallet handle; full
     *    trace on that KDoc);
     * 3. delete the shadow SPV dataDir (same filesystem-level wipe as the
     *    hard reset — the chain data is per-wallet-cheap and this
     *    guarantees the fresh wallet's first scan starts from a clean
     *    filter store);
     * 4. stamp the persisted reset marker
     *    ([DashPayConfig.L1_SHADOW_LAST_RESET]) so a still-empty deficit
     *    after the re-creation remains recognizable as recovery aftermath
     *    across a process death;
     * 5. clear the binder latch ([SdkWalletBinder.resetForWalletRecreation])
     *    and fire the full bind pass with the same non-interactive unlock
     *    recipe as startup ([NonInteractiveWalletUnlock]): `createWallet`
     *    re-derives the SAME deterministic wallet id from the same seed —
     *    this time with the checkpoint-mapped birth height — then identity
     *    discovery + key heal re-attach the app identity;
     * 6. once the bind pass finishes, restart the shadow SPV
     *    ([startIfEnabled]) — the fresh wallet's `synced_height` starts at
     *    `birth_height - 1`, so the filter scan actually re-matches and
     *    repopulates every TXO/tx row.
     *
     * ## Safety: SDK-side state ONLY — dashj is untouchable from here
     *
     * Every step operates exclusively on SDK-owned state: the SDK's Room
     * database, the SDK's Keystore-backed `WalletStorage`, the app-owned
     * shadow SPV dataDir (`filesDir/l1_shadow_spv/<network>`), and the
     * SDK shielded runtime. The dashj wallet — the L1 source of truth
     * holding user funds — its wallet file, block store and keys are not
     * reachable through ANY collaborator on this path
     * ([ShadowWalletRecreator] exposes no dashj surface; [L1ShadowSource]
     * only READS dashj balances). The user's seed is never destroyed: the
     * canonical copy lives encrypted in the dashj wallet; only the SDK's
     * `WalletStorage` COPY is deleted by the cascade, and the rebind
     * re-stores it from freshly-decrypted words. The wallet's SHIELDED
     * note state IS wiped by the cascade (all four `shielded_*` tables —
     * wallet-scoped, deleted explicitly by `deleteWalletData`), so any
     * shielded balance needs a full shielded re-sync afterwards —
     * acceptable (0 on the incident device), and the shielded runtime's
     * next `ensureShieldedReady` pass rebuilds from the network.
     *
     * Once-per-process automation is the DECIDER's job: it fires
     * [ShadowResetDecider.Decision.REBUILD_WALLET] on a persistent parity
     * mismatch (either direction) so a user who simply installs the updated
     * build self-heals automatically (see the [ShadowResetDecider] KDoc).
     * Also reachable as a MANUAL debug tool via the [L1ShadowDebugReset]
     * broadcast (`--ez recreate true`); this method itself is re-runnable.
     * Returns whether the destructive phase completed and the rebind was
     * launched (false when no wallet is bound, the recreator isn't wired,
     * or a step failed — failures are logged, never thrown).
     */
    suspend fun recoverByRecreatingWallet(): Boolean {
        val recreator = this.recreator ?: run {
            log.warn("L1 shadow wallet re-creation skipped: no recreator wired (test construction?)")
            return false
        }
        // Closed until the wallet is removed: the stop() below cancels a run,
        // but one started between the discard and that stop would read the
        // old ledger, and could keep it before the cancel reached it.
        closeParityBreakdown()
        return try {
            recoveryMutex.withLock {
                val walletIdHex = runningWalletIdHex.value ?: source.boundWalletIdOrNull()
                if (walletIdHex == null) {
                    log.info("L1 shadow wallet re-creation skipped: no SDK wallet bound")
                    return false
                }
                // stop() cancels an in-flight breakdown but keeps completed
                // findings; the wallet is about to be removed and restored.
                discardParityBreakdown("SDK wallet re-creation")
                log.warn(
                    "L1 shadow RECOVERY BY WALLET RE-CREATION for SDK wallet {}…: stopping " +
                        "shadow + shielded sync, removing the SDK wallet (full cascade — this " +
                        "destroys the persisted scan watermark row deletion cannot reach), " +
                        "deleting the SPV dataDir, re-binding from the app seed, re-scanning. " +
                        "SDK-side state only; dashj is untouched",
                    walletIdHex.take(8)
                )
                stop() // takes the main mutex itself; cancels loops + stops the Rust client
                runCatching { recreator.stopShieldedSync() }
                    .onFailure { log.warn("wallet re-creation: shielded stop failed; continuing", it) }
                mutex.withLock {
                    if (runningWalletIdHex.value != null) {
                        log.warn("wallet re-creation aborted: the shadow was restarted concurrently")
                        return false
                    }
                    // stop() above joins a cancelled bring-up for a bounded
                    // time only. Removing the wallet under a native call still
                    // using it is not an option, so wait here — and refuse if
                    // it outlasts the budget: this path is re-runnable.
                    if (!quiesceBringUpForDestruction("wallet re-creation", destructiveBringUpJoinMs)) {
                        return false
                    }
                    // …and the same for an SPV teardown that outlived the stop.
                    if (!confirmSpvTeardownForDestruction("wallet re-creation", spvTeardownRetryRounds)) {
                        return false
                    }
                    // The re-created wallet has the same id, so a paid-history
                    // marker would vouch for the empty store that replaces this
                    // one. Dropped first, and not recorded again until the
                    // store and the binder latch are gone (or this failed);
                    // nothing is deleted if it cannot be dropped.
                    try {
                        if (!beginPaidHistoryInvalidation(walletIdHex, "wallet re-creation")) {
                            return false
                        }
                        if (!forgetFirstSyncDone("wallet re-creation")) return false
                        recreator.removeSdkWallet(walletIdHex)
                        deleteSpvDataDir()
                        runCatching { dashPayConfig.set(DashPayConfig.L1_SHADOW_LAST_RESET, nowMs()) }
                            .onFailure { log.warn("wallet re-creation: failed to persist the reset marker", it) }
                        recreator.resetBinderLatch()
                    } finally {
                        endPaidHistoryInvalidation(walletIdHex, "wallet re-creation")
                    }
                }
                val bindJob = recreator.rebindInBackground()
                scope.launch {
                    bindJob.join()
                    val started = startIfEnabled()
                    log.info(
                        "post-re-creation shadow restart: started={} (false = bind pass did not " +
                            "complete a wallet bind yet; the next binding trigger retries and the " +
                            "shadow starts on the next start trigger)",
                        started
                    )
                }.logCompletion("post-re-creation restart")
                log.info(
                    "L1 shadow wallet re-creation: destructive phase complete for wallet {}…; " +
                        "rebind launched in the background",
                    walletIdHex.take(8)
                )
                true
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error(
                "L1 shadow wallet re-creation FAILED — the SDK wallet may be partially removed; " +
                    "the next binding trigger re-creates it (createWallet is deterministic on the " +
                    "seed), and dashj state is unaffected either way",
                t
            )
            false
        } finally {
            reopenParityBreakdown()
        }
    }

    /**
     * Wallet-wipe ("Reset this wallet") cleanup: destroy ALL SDK-side
     * wallet state so the NEXT wallet the user sets up binds FRESH and
     * cannot inherit this wallet's SDK bound-id or discovered identity.
     * Same destructive collaborators as [recoverByRecreatingWallet] —
     * stop shadow + shielded, [ShadowWalletRecreator.removeSdkWallet]
     * (full Room + Keystore cascade), delete the SPV dataDir,
     * [ShadowWalletRecreator.resetBinderLatch] — but WITHOUT the rebind /
     * shadow restart: after a wipe there is no seed to bind until the user
     * creates or restores the next wallet, whose setup runs its own first
     * bind.
     *
     * This closes the reset-time resurrection race for the SDK path — the
     * SDK twin of the [PlatformSyncService] guard in
     * [de.schildbach.wallet.WalletApplicationExt] `clearDatabasesInner`. A
     * stale binder latch (`completed == true` with the previous
     * `boundWalletIdHex`) or a lingering SDK wallet row let the PREVIOUS
     * wallet's discovered identity keep driving the DashPay UI on the next
     * (identity-less) wallet — observed live as the "Join DashPay" entry
     * points staying hidden after a reset because the old DONE creation
     * state never cleared (the app kept reading the old SDK wallet). The
     * intermittence matches a race: whether an in-flight bind/discovery
     * pass re-attaches before the clears win depends on process lifecycle.
     *
     * SDK-side state ONLY — dashj is untouched (see
     * [recoverByRecreatingWallet]'s safety contract: no collaborator here
     * exposes a dashj surface, and the seed's canonical copy lives in the
     * dashj wallet, which the wipe removes separately). Never throws;
     * every step is failure-contained so one failure cannot abort the
     * rest (a partial clear is exactly the resurrection bug).
     *
     * @return false only when the SPV client's stop could not be confirmed
     *   ([confirmSpvTeardownForDestruction]): the SDK wallet, the SPV
     *   dataDir and the binder latch were then left in place, and the
     *   caller must keep the wipe pending so a fresh process finishes it.
     *   A cleanup that fails before reaching the stop still returns true.
     */
    suspend fun clearForWalletWipe(): Boolean {
        // Closed until the SDK wallet is gone, or a run started before the
        // stop() below could keep this wallet's txids after the discard.
        closeParityBreakdown()
        return try {
            clearForWalletWipeWithBreakdownClosed()
        } finally {
            reopenParityBreakdown()
        }
    }

    private suspend fun clearForWalletWipeWithBreakdownClosed(): Boolean {
        // First and unconditionally: the stored parity breakdown carries this
        // wallet's txids and amounts, and must never reach the next wallet's
        // support report.
        discardParityBreakdown("the wallet wipe")
        val recreator = this.recreator ?: run {
            log.info("wallet-wipe SDK cleanup skipped: no recreator wired (test construction?)")
            return true
        }
        return try {
            recoveryMutex.withLock {
                val walletIdHex = runningWalletIdHex.value ?: source.boundWalletIdOrNull()
                log.warn(
                    "wallet-wipe SDK cleanup for wallet {}: stopping shadow + shielded sync, " +
                        "removing the SDK wallet (full cascade), deleting the SPV dataDir, clearing " +
                        "the binder latch — NO rebind (the next wallet setup binds fresh). " +
                        "SDK-side state only; dashj is untouched",
                    walletIdHex?.take(8) ?: "none"
                )
                stop() // takes the main mutex itself; cancels loops + stops the Rust client
                // Pre-wipe parity evidence must never count toward the NEXT
                // (restored/new) wallet's cutover — the restored wallet re-earns
                // its own streak from scratch.
                parityStreakRecorder.clear()
                runCatching { recreator.stopShieldedSync() }
                    .onFailure { log.warn("wipe cleanup: shielded stop failed; continuing", it) }
                mutex.withLock {
                    // The wipe cannot be refused and cannot be retried later
                    // against a directory the NEXT wallet may by then own, so
                    // it waits for a straggling bring-up as long as that takes.
                    // The wipe already runs for minutes and survives process
                    // death through its marker; a native call that never
                    // returns is the process's problem, not a reason to delete
                    // underneath it.
                    quiesceBringUpForDestruction("wallet-wipe SDK cleanup", budgetMs = null)
                    // An SPV teardown that outlived the stop gets a budget
                    // instead: the SDK bounds one stop, not the teardown, and
                    // the reset screen is waiting on this call. Unconfirmed,
                    // nothing below runs and the caller keeps the wipe marker,
                    // so the next launch finishes the wipe in a process whose
                    // SPV client never started.
                    val wipeWhat = "wallet-wipe SDK cleanup"
                    if (!confirmSpvTeardownForDestruction(wipeWhat, spvTeardownWipeRetryRounds)) {
                        return false
                    }
                    if (walletIdHex != null) {
                        runCatching { recreator.removeSdkWallet(walletIdHex) }
                            .onFailure { log.warn("wipe cleanup: removeSdkWallet failed; continuing", it) }
                    }
                    runCatching { deleteSpvDataDir() }
                        .onFailure { log.warn("wipe cleanup: dataDir delete failed; continuing", it) }
                    runCatching { recreator.resetBinderLatch() }
                        .onFailure { log.warn("wipe cleanup: binder latch reset failed; continuing", it) }
                }
                log.info(
                    "wallet-wipe SDK cleanup complete for wallet {}: the next wallet binds fresh",
                    walletIdHex?.take(8) ?: "none"
                )
                true
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error(
                "wallet-wipe SDK cleanup FAILED — the next wallet's first bind still re-derives " +
                    "from the new seed, so a fresh (identity-less) wallet recovers; a stale bound " +
                    "identity could linger until then",
                t
            )
            // Not a reason to keep the wipe pending, as before: this is
            // thrown ahead of the stop (every later step contains its own
            // failure), typically by an SDK that cannot load its database,
            // and a relaunch would fail the same way with no wallet to
            // create or restore into.
            true
        }
    }

    /**
     * The hard-reset destroy step: recursively delete the shadow SPV
     * dataDir at the filesystem level — the only reset that provably
     * removes the Rust header store and scan watermark (the SDK's
     * `clearSpvStorage` cannot once the client is stopped; see
     * [L1ShadowSource.clearSpvStorage]). Logs the directory and the file
     * count it held.
     */
    private fun deleteSpvDataDir() {
        val dir = File(spvDataDirPath())
        if (!dir.exists()) {
            log.info("L1 shadow hard reset: dataDir {} already absent", dir.absolutePath)
            return
        }
        val fileCount = dir.walkBottomUp().count { it.isFile }
        val deleted = dir.deleteRecursively()
        if (deleted) {
            log.warn(
                "L1 shadow hard reset: deleted SPV dataDir {} ({} files) — header store and " +
                    "scan watermark gone; the restart re-scans from the wallet's birth height",
                dir.absolutePath, fileCount
            )
        } else {
            log.error(
                "L1 shadow hard reset: FAILED to fully delete SPV dataDir {} ({} files before " +
                    "the attempt) — leftover scan state may again suppress the rescan",
                dir.absolutePath, fileCount
            )
        }
    }

    private suspend fun isEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_L1_SHADOW; treating as off", e)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(L1ShadowSyncService::class.java)

        /**
         * FAST parity probe cadence — in force only until the cutover commits
         * or the first sustained MATCH streak completes, after which the loop
         * relaxes to [PARITY_SLOW_INTERVAL_MS] ([slowParityCadenceActive]).
         *
         * Kept short so the cutover-readiness streak fills promptly: the probe
         * feeds [parityStreakRecorder], and the upgrade auto-commit needs
         * [CutoverPolicy.MIN_PARITY_STREAK] consecutive caught-up parity-MATCH
         * samples — at this 10s cadence that is ~20s of sustained parity, so a
         * genuinely caught-up SDK flips within ~20-30s (was minutes at 60s).
         * The probe is a cheap in-memory SDK-vs-dashj balance/txcount compare
         * (no network I/O — see [probeParity]), so a 10s cadence is fine on the
         * debug/QA builds this shadow harness runs on.
         *
         * SIDE EFFECT (checked): this cadence also clocks [ShadowResetDecider]'s
         * consecutive-probe counting, so a hard reset now fires after ~30s of a
         * sustained synced mismatch instead of ~3 min. That is safe — the
         * decider's benign-transient guards are cadence-INDEPENDENT (the 15-min
         * wall-clock [SELF_SPEND_GRACE_MS] and the dashj-caught-up block
         * tolerance), so faster probing only speeds recovery from a genuine,
         * guarded, sustained divergence; it never resets a healthy view sooner.
         */
        internal const val PARITY_INTERVAL_MS = 10_000L

        /**
         * Phase 1b item 10: the most [startIfEnabled] waits for the DashPay
         * bring-up before starting SPV. 20 s is what the bring-up took on the
         * reference install's one unlocked foreground launch; every locked
         * background start ran into the minutes-to-hours range.
         */
        internal const val BRING_UP_BUDGET_MS = 20_000L

        /** How often [durableHeightLoop] re-reads the durable synced height (one indexed row). */
        internal const val DURABLE_HEIGHT_REFRESH_MS = 30_000L

        /**
         * Downtime past which [logEngineDowntimeIfResuming] escalates to WARN.
         * A routine `BlockchainServiceImpl` idle bounce is seconds to minutes
         * (three in the MO-995 log were ~30s, ~3min and 5h28m); ten minutes
         * cleanly separates the bounce from the outage.
         */
        internal const val LONG_ENGINE_DOWNTIME_MS = 10 * 60 * 1000L

        /** `5h28m` / `3m12s` / `47s` — durations a human reads at a glance. */
        internal fun humanDuration(ms: Long): String {
            if (ms < 0) return "${ms}ms"
            val totalSeconds = ms / 1000
            val h = totalSeconds / 3600
            val m = (totalSeconds % 3600) / 60
            val sec = totalSeconds % 60
            return when {
                h > 0 -> "${h}h${m}m"
                m > 0 -> "${m}m${sec}s"
                else -> "${sec}s"
            }
        }

        /**
         * Relaxed probe cadence once the fast cadence's job is done — the
         * cutover committed or the first sustained MATCH streak completed
         * ([slowParityCadenceActive]). Restores the original pre-streak 60s
         * monitoring cost for the long tail of a multi-day sync.
         */
        internal const val PARITY_SLOW_INTERVAL_MS = 60_000L

        /** Progress one-liner throttle (the SDK feed itself ticks at 1 Hz). */
        internal const val PROGRESS_LOG_INTERVAL_MS = 30_000L

        /** Watchdog heartbeat-check cadence. */
        internal const val WATCHDOG_INTERVAL_MS = 60_000L

        /**
         * A probe-loop heartbeat older than this while the service claims
         * to be running means the loop died/hung: 5 minutes = thirty missed
         * 10s probes.
         */
        internal const val PROBE_STALL_THRESHOLD_MS = 5 * 60_000L

        /**
         * Filter cursor frozen this long, while demonstrably behind its
         * target, means the engine is wedged rather than working: normal
         * batch cadence moves it well inside a minute, and the MO-1022
         * stall held for 44 minutes. Ten minutes is far above the former
         * and far below the latter.
         */
        internal const val FILTER_STALL_THRESHOLD_MS = 10 * 60_000L

        /** The binder's scan gate may widen and write to DataStore; never hold [mutex] longer than this for it. */
        internal const val SCAN_GATE_TIMEOUT_MS = 15_000L

        /** Retry backoff after a scan-gate refusal: 30 s doubling to 5 min. */
        internal const val SCAN_GATE_RETRY_INITIAL_MS = 30_000L
        internal const val SCAN_GATE_RETRY_MAX_MS = 5 * 60_000L

        /**
         * WITHDRAWN: a short first wait for wallets where a restart looked
         * cheap. See [FilterStallWatchdogDecider.waitBeforeAttempt] for the
         * measurement that retired it — the cheapness was judged from the
         * engine's in-memory cursor, while a restart resumes from the durable
         * watermark, and on a Samsung SM-S901U the two differed by 20,000
         * blocks and the "cheap" restart started a re-walk loop.
         *
         * Kept as a comment rather than a constant so the idea is not
         * re-invented without the durable watermark to back it.
         */

        /**
         * Engine restarts the filter-stall watchdog will spend before
         * standing down. A restart demonstrably clears the MO-1022 wall
         * (45,000 blocks in 90 s after a relaunch), but it is not free, and
         * a wall that survives three of them is not ours to fix from here.
         */
        internal const val FILTER_STALL_MAX_RESTARTS = 3

        /**
         * `dash_spv`'s filter-commit batch size — `BATCH_PROCESSING_SIZE` in
         * `dash-spv/src/sync/filters/manager.rs`.
         *
         * Mirrored here, not published by the FFI, and used for exactly one
         * purpose: recognising the final-partial-batch stall
         * ([FilterStallWatchdogDecider.isFinalBatchSignature]), whose cursor
         * always parks inside one batch of the target. If the SDK retunes its
         * constant this copy goes silently stale, which is a known weakness
         * of the approach and is argued in that function's KDoc.
         */
        internal const val SDK_FILTER_BATCH_BLOCKS = 5_000L

        /**
         * How long a reported final-batch park ([FilterStallWatchdogDecider.Decision.SDK_FINAL_BATCH])
         * suppresses the watchdog's restart before the stall falls through to
         * the ordinary restart ladder.
         *
         * Thirty minutes — the third backoff rung ([FilterStallWatchdogDecider.waitBeforeAttempt]),
         * and about three times the longest final-batch park measured today
         * (10 m 40 s, Samsung SM-S901U, 2026-09-21 16:46–16:57). A final-batch
         * park clears when the engine's committed-range sweep completes (plan
         * §34, corrected 2026-09-22): seconds to ~10 minutes on testnet, and on
         * a mainnet wallet with 13k derived scripts never yet observed to
         * finish — so on that wallet the restart this falls through to only
         * restarts the same sweep. Not retuned: the fix is upstream
         * (rust-dashcore#1016 drops the sweep), and until it ships no hold
         * length is right.
         */
        internal const val FINAL_BATCH_RESTART_HOLD_MS = 30 * 60_000L

        /** How long a stop waits for a cancelled DashPay bring-up to actually end before moving on. */
        internal const val BRING_UP_STOP_JOIN_MS = 5_000L

        /**
         * See [startSpvFinishingTeardown]. Each round is one `stopSpv`, which
         * the SDK bounds itself (15 s observed), plus the delay; the teardown
         * in the field report took 68 s.
         */
        internal const val SPV_TEARDOWN_RETRY_ROUNDS = 4
        internal const val SPV_TEARDOWN_RETRY_DELAY_MS = 5_000L

        /**
         * The wallet wipe's budget for the same wait. Longer than a start's,
         * because the wipe is the user's one request to erase and the next
         * chance is the next launch; bounded, because the reset screen waits
         * on it and a teardown that never ends must not hold it for ever.
         */
        internal const val SPV_TEARDOWN_WIPE_RETRY_ROUNDS = 12

        /**
         * How long a refusable destructive step waits for that bring-up to
         * leave its native call — see [quiesceBringUpForDestruction]. A
         * minute: long enough for a bind that is merely slow, short enough
         * that a wedged one (§37's ran 50 minutes) does not hold the
         * recovery mutex for the rest of the process.
         */
        internal const val DESTRUCTIVE_BRING_UP_JOIN_MS = 60_000L

        /** How often an unbounded destructive wait says what it is waiting on. */
        internal const val DESTRUCTION_WAIT_LOG_SLICE_MS = 30_000L

        /** Retry backoff for a failed progress-monitor collection. */
        internal const val LOOP_RETRY_DELAY_MS = 5_000L

        /**
         * [txEvents] buffer: absorbs a burst of per-record events (one per
         * affected account per tx) without suspending the tap collector.
         * A drop is logged and recovered by the Room snapshot pass.
         */
        internal const val TX_EVENT_BUFFER_CAPACITY = 64

        /**
         * How long a [noteSelfSpendBroadcast] marker suppresses the
         * INFLATED auto-reset. Sized to comfortably cover the legitimate
         * inflation window of a Phase 5b self-spend — mempool broadcast →
         * next mined block (~2.5 min target, occasionally much longer) →
         * the SDK's filter scan applying it — while staying far shorter
         * than any organic corruption timescale. At the 60s probe cadence
         * this masks at most ~15 mismatch probes.
         */
        internal const val SELF_SPEND_GRACE_MS = 15 * 60_000L

        /** The latest [ParityBreakdown] text, under `filesDir` (see [ParityBreakdownStore]). */
        internal const val PARITY_BREAKDOWN_FILE = "l1_parity_breakdown.txt"

        /** After a failed or skipped breakdown run, the wait before the next attempt. */
        internal const val PARITY_BREAKDOWN_RETRY_MS = 10 * 60_000L

        /**
         * After a new transaction, how long to let the two stacks settle
         * before recomputing the findings it invalidated. Long enough to
         * absorb a CoinJoin burst (one event per record), short enough that
         * the verdict comes back in the same sitting.
         */
        internal const val PARITY_BREAKDOWN_TX_SETTLE_MS = 60_000L
    }
}
