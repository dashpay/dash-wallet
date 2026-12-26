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
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.AppForegroundMonitor
import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.Utils
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.util.readRetryDelayMs
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.funding.ShieldedProver
import org.dashfoundation.dashsdk.persistence.entities.ShieldedActivityEntity
import org.dashfoundation.dashsdk.persistence.entities.ShieldedNoteEntity
import org.dashfoundation.dashsdk.persistence.entities.ShieldedOutgoingNoteEntity
import org.dashfoundation.dashsdk.persistence.entities.TxoEntity
import org.dashfoundation.dashsdk.wallet.ShieldedBalanceSource
import org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance
import org.dashfoundation.dashsdk.wallet.ShieldedLocalAccountBalance
import org.dashfoundation.dashsdk.wallet.ShieldedLocalBalanceState
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.dashfoundation.dashsdk.wallet.ShieldedTipSource
import org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount as SdkShieldedSpendAmount
import org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan as SdkShieldedSpendPlan
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

// ── Pure mapping helpers ──────────────────────────────────────────────
//
// No native, no Android, no I/O — the credits/activity/address mapping is
// unit-testable on the host JVM (the SDK's Room entity classes are plain
// data classes, constructible without Room).

/** Platform credits per duff: 1 DASH = 1e11 credits = 1e8 duffs. */
internal const val CREDITS_PER_DUFF = 1_000L

/** Floor-convert a non-negative credit amount to [Dash] (sub-duff credits are dropped). */
internal fun creditsToDash(credits: Long): Dash {
    require(credits >= 0) { "credits must be non-negative" }
    return Dash(credits / CREDITS_PER_DUFF)
}

/**
 * Whether [account] completed a scan in this session that ended at index 0: the tree held no note
 * then, so every note is newer. A rescan never looks like this: it rewinds the stored index to 0
 * but keeps the last completed scan's index here, and an index restored from storage (a rewound
 * one included) is `RESTORED`, not scanned. Pure.
 */
internal fun isCompletedEmptyScan(account: ShieldedLocalAccountBalance?): Boolean =
    account != null && account.source == ShieldedBalanceSource.SCANNED_THIS_SESSION && account.lastScannedIndex == 0L

/**
 * The credits of [notes] that belong to the wallet's own shielded account
 * ([ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT], the one the app binds). A bind also
 * binds and scans the account of every identity the wallet holds, and an ordinary send cannot
 * spend those notes, so they are not the wallet's Shielded balance (the SDK's own sync result
 * reports the same ordinary-only total); see [ShieldedBalanceService.observeIdentityShieldedBalance].
 */
internal fun walletAccountCredits(notes: List<ShieldedNoteEntity>): Long =
    notes.filter { it.accountIndex == ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT }.sumOf { it.value }

/**
 * Exact-convert a [Dash] amount to Platform credits.
 * @throws ArithmeticException on overflow (amounts above ~92M DASH).
 */
internal fun dashToCredits(amount: Dash): Long =
    Math.multiplyExact(amount.duffs, CREDITS_PER_DUFF)

/**
 * Maximum UTF-8 byte length of a shielded text memo — the 32-byte payload
 * of the 36-byte on-chain `DashMemo` (`rs-dpp::shielded::MEMO_PAYLOAD_SIZE`).
 * Rust re-validates.
 */
internal const val MAX_SHIELDED_MEMO_BYTES = 32

/**
 * Decode the SDK's raw activity memo bytes to display text, or null when
 * there is nothing readable. The on-chain `DashMemo` is exactly 36 bytes:
 * a little-endian u32 `kind` tag (0 = empty, 1 = UTF-8 text zero-padded
 * to 32 bytes, anything else = opaque) followed by the 32-byte payload.
 * Unknown kinds and malformed UTF-8 decode to null rather than garbage.
 */
internal fun decodeShieldedMemo(memo: ByteArray): String? {
    if (memo.size != 36) return null
    val kind = (memo[0].toInt() and 0xff) or
        ((memo[1].toInt() and 0xff) shl 8) or
        ((memo[2].toInt() and 0xff) shl 16) or
        ((memo[3].toInt() and 0xff) shl 24)
    if (kind != 1) return null
    var end = memo.size
    while (end > 4 && memo[end - 1] == 0.toByte()) end--
    if (end == 4) return null
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(memo, 4, end - 4))
            .toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        null
    }
}

/**
 * Map one SDK `shielded_activities` row to the app-side entry, or null
 * when the row should not be surfaced: status and direction tags this app
 * does not know (defensive — a future SDK tag must not silently render as a
 * known one). Failed entries (status 2) are surfaced as
 * [ShieldedActivityStatus.FAILED].
 */
internal fun toShieldedActivityEntry(entity: ShieldedActivityEntity): ShieldedActivityEntry? {
    val status = when (entity.status) {
        0 -> ShieldedActivityStatus.PENDING
        1 -> ShieldedActivityStatus.CONFIRMED
        2 -> ShieldedActivityStatus.FAILED
        3 -> ShieldedActivityStatus.UNKNOWN
        else -> return null
    }
    val direction = when (entity.direction) {
        0 -> ShieldedActivityDirection.IN
        1 -> ShieldedActivityDirection.OUT
        2 -> ShieldedActivityDirection.INTERNAL
        else -> return null
    }
    if (entity.amount < 0) return null
    return ShieldedActivityEntry(
        id = entity.entryId.joinToString("") { "%02x".format(it) },
        direction = direction,
        timestampMs = entity.createdAtMs,
        memo = decodeShieldedMemo(entity.memo),
        kindTag = entity.kindTag,
        accountIndex = entity.accountIndex,
        amountCredits = entity.amount,
        // Unknown, never zero: no recorded fee, or a value no fee can have.
        feeCredits = entity.fee.takeIf { entity.hasFee && it >= 0 },
        status = status,
        counterparty = entity.counterparty.copyOf(),
        identityId = entity.identityId.copyOf(),
        noteCmxs = entity.noteCmxs.copyOf(),
        spentNullifiers = entity.spentNullifiers.copyOf(),
        blockHeight = entity.blockHeight.takeIf { entity.hasBlockHeight && it >= 0 }
    )
}

/** Byte length of one Orchard nullifier / note commitment in an activity row's concatenated lists. */
private const val NOTE_KEY_BYTES = 32

/** `ShieldedActivityEntity.status` of a definitively failed op (its notes were never spent). */
private const val ACTIVITY_STATUS_FAILED = 2

/**
 * The settlement gate's store fact — pure, host-testable: every local spend
 * recorded since [sinceMs] is fully reflected in the note store.
 *
 * An activity row counts when it was created at or after [sinceMs] and is
 * not Failed (a Failed op's notes legitimately stay unspent). Only the SDK's
 * own, protocol-backed status ever releases a row — never its age: an
 * ambiguous spend stays Pending until a scan sees its outputs (Confirmed),
 * Platform rejects it, or its recorded anchor is pruned so it can never
 * execute (Failed, `prefetch_stranded_release` at the pinned SDK). A row the
 * SDK can never resolve (a shield whose outcome stayed ambiguous, an
 * abandoned identity debit left Unknown, a spend whose process died before
 * its anchor was recorded) keeps the gate closed: "Syncing…" is the honest
 * state for an amount nothing can prove. Every counted row must have:
 *
 * 1. none of its `spentNullifiers` among the UNSPENT notes in [notes] — the
 *    store no longer counts the spend's inputs; and
 * 2. every one of its `noteCmxs` present among [notes] (spent or unspent)
 *    or [outgoingCmxs] — a scan has processed the block that holds the
 *    spend's outputs, so its change note is in the store.
 *
 * Why (2) is "every cmx is in notes ∪ outgoing" and not "some cmx is a note
 * of ours": `noteCmxs` is the bundle's wallet-visible outputs — own outputs
 * the IVK decrypts (change, self-sends, a shield's new note) AND sends the
 * wallet's OVK recovers. The scan records the first kind as notes (zero-value
 * change included: it stores every decrypted note, no value filter) and the
 * second as outgoing notes, so once the outputs' block is scanned every cmx
 * is in one of the two. A single shielded transfer that spends its inputs
 * exactly has NO change output (`build_shielded_transfer_transition` omits
 * it), so its only cmx is the recipient's — never one of our notes.
 *
 * A row whose lists are not a whole number of 32-byte entries is unreadable
 * and keeps the gate closed.
 */
internal fun shieldedSpendsReflected(
    activity: List<ShieldedActivityEntity>,
    notes: List<ShieldedNoteEntity>,
    outgoingCmxs: List<ByteArray>,
    sinceMs: Long
): Boolean {
    val relevant = activity.filter { it.createdAtMs >= sinceMs && it.status != ACTIVITY_STATUS_FAILED }
    if (relevant.isEmpty()) return true
    val unspentNullifiers = notes.filter { !it.isSpent }.mapTo(HashSet()) { ByteBuffer.wrap(it.nullifier) }
    val knownCmxs = HashSet<ByteBuffer>()
    notes.mapTo(knownCmxs) { ByteBuffer.wrap(it.cmx) }
    outgoingCmxs.mapTo(knownCmxs) { ByteBuffer.wrap(it) }
    return relevant.all { row ->
        val nullifiers = splitNoteKeys(row.spentNullifiers) ?: return@all false
        val cmxs = splitNoteKeys(row.noteCmxs) ?: return@all false
        nullifiers.none { it in unspentNullifiers } && cmxs.all { it in knownCmxs }
    }
}

/** Split a concatenated list of 32-byte keys, or null when its length is not a whole number of them. */
private fun splitNoteKeys(bytes: ByteArray): List<ByteBuffer>? {
    if (bytes.size % NOTE_KEY_BYTES != 0) return null
    return (bytes.indices step NOTE_KEY_BYTES).map { ByteBuffer.wrap(bytes, it, NOTE_KEY_BYTES).slice() }
}

/** Bech32m type byte marking an Orchard payload (DIP-0018). */
private const val ORCHARD_TYPE_BYTE = 0x10

/** Size of a raw Orchard payment address: 11-byte diversifier + 32-byte pk_d. */
internal const val ORCHARD_RAW_ADDRESS_SIZE = 43

/** DIP-0018 HRP: `dash` on mainnet, `tdash` everywhere else. */
internal fun shieldedHrp(network: Network): String =
    if (network == Network.MAINNET) "dash" else "tdash"

/**
 * Encode a raw 43-byte Orchard payment address (11-byte diversifier +
 * 32-byte pk_d) as its bech32m display string: prepend the 0x10 type
 * byte, encode under [hrp]. Null for a wrong-length input.
 */
internal fun encodeOrchardAddress(raw43: ByteArray, hrp: String): String? {
    if (raw43.size != 43) return null
    return Bech32m.encode(hrp, byteArrayOf(ORCHARD_TYPE_BYTE.toByte()) + raw43)
}

/**
 * Decode a bech32m Orchard address back to its raw 43 bytes, or null when
 * the input is not a well-formed Orchard address under [hrp] (wrong HRP =
 * wrong network, wrong payload length, or a non-Orchard type byte).
 * Detection only — Rust re-validates on send.
 */
internal fun decodeOrchardAddress(input: String, hrp: String): ByteArray? {
    val decoded = Bech32m.decode(input.trim()) ?: return null
    if (decoded.hrp != hrp) return null
    val data = decoded.data
    if (data.size != 44 || (data[0].toInt() and 0xff) != ORCHARD_TYPE_BYTE) return null
    return data.copyOfRange(1, 44)
}

/**
 * Parse an SDK `asset_locks` row key (`"<txid display hex>:<vout>"`, see
 * [org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity]) into
 * the (raw txid, vout) pair the resume FFI wants. Display txid hex is
 * byte-REVERSED from wire order, and
 * `PlatformWalletManager.shieldedResumeFundFromAssetLock` documents its
 * `outPointTxid` as "32-byte raw txid (little-endian wire order)" — so the
 * decoded bytes are reversed here. Null for malformed input.
 */
internal fun parseOutPointHex(outPointHex: String): Pair<ByteArray, Int>? {
    val sep = outPointHex.lastIndexOf(':')
    if (sep != 64) return null
    val vout = outPointHex.substring(sep + 1).toIntOrNull() ?: return null
    if (vout < 0) return null
    val displayBytes = walletIdFromHex(outPointHex.substring(0, sep)) ?: return null
    return displayBytes.reversedArray() to vout
}

/** Ceil-convert a non-negative credit amount to duffs (1 duff = 1000 credits). */
internal fun ceilCreditsToDuffs(credits: Long): Long {
    require(credits >= 0) { "credits must be non-negative" }
    return (credits + CREDITS_PER_DUFF - 1) / CREDITS_PER_DUFF
}

/**
 * Decision of the L1 funding gate shared by
 * [ShieldedBalanceService.shieldFromWallet] and [SdkL1SendService].
 * [allowed] only when runtime evidence shows the SDK's OWN Core wallet has
 * a complete, current view of the chain to spend from.
 */
internal data class WalletFundingGate(val allowed: Boolean, val reason: String)

/**
 * Evaluate the L1 funding gate from the SDK engine's OWN live sync
 * progress — pure, host-testable.
 *
 * The SDK builds and broadcasts the L1 asset lock / send from its OWN SPV
 * wallet, so spending is only allowed once that SPV has a complete,
 * current view of the chain. The old design required SDK-vs-dashj balance
 * PARITY (estimated AND confirmed both matching dashj). That requirement
 * is RETIRED here for two independent reasons, both confirmed on device:
 *
 * 1. Parity is unsatisfiable post-cutover. The held dashj wallet is frozen
 *    at its migration state and can never learn of a new external receive,
 *    so the SDK (live) and dashj (frozen) balances diverge permanently —
 *    the persistent `MISMATCH-PRESYNC … sdk > dashj`. Requiring parity
 *    closed the gate FOREVER (the bricked wallet→shielded transfer).
 *
 * 2. The SYNCED flag is unreachable for a live shadow. See
 *    [ShadowSyncProgress.scanCaughtUpToTip]: the SDK's overall SYNCED state
 *    never latches while the shadow perpetually chases the moving tip, so
 *    `synced=false` reads forever even with headers at the tip.
 *
 * The replacement preconditions still FAIL CLOSED on every real problem,
 * using SDK-internal signals only ([progress] is [L1ShadowSyncService]'s
 * live 1 Hz feed, which resets to [ShadowSyncProgress.IDLE] the moment the
 * engine stops — so IDLE IS the "stale/not running" state, no clock
 * needed):
 * - engine running and connected: phase is not [ShadowSyncPhase.IDLE] or
 *   [ShadowSyncPhase.CONNECTING];
 * - no sync error: phase is not [ShadowSyncPhase.ERROR];
 * - chain view current: [ShadowSyncProgress.scanCaughtUpToTip] — the header
 *   chain is at a known tip AND the wallet-relevant filter scan has caught
 *   up to it. Deliberately NOT phase==SYNCED (a live shadow may never
 *   report it) and NOT dashj parity (retired above); an all-zero snapshot
 *   or a filter scan short of the tip still keeps the gate closed;
 * - filter scan within [ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS] of the
 *   tip: the HEIGHT rule, even where the display's aggregate rule says
 *   caught up;
 * - wallet cursor known: [ShadowSyncProgress.walletSyncedHeight] above 0;
 * - block pipeline drained: not [ShadowSyncProgress.blockPipelineLagging],
 *   and the wallet cursor within tolerance of the tip.
 *
 * The chain-view rules (everything after the first three) apply until the
 * wallet has finished its FIRST scan. Once it has
 * ([ShadowSyncProgress.firstSyncDone]) a running, connected, error-free
 * engine is enough: an ordinary catch-up does not block a payment.
 *
 * Wallet binding is NOT re-checked here: every caller already preflights
 * the bound wallet, and an unbound wallet cannot produce a non-IDLE
 * progress feed anyway.
 */
internal fun evaluateWalletFundingGate(
    progress: ShadowSyncProgress
): WalletFundingGate = when {
    progress.phase == ShadowSyncPhase.IDLE ->
        WalletFundingGate(false, "SDK L1 engine not running")
    // Waiting for peers: after a route loss or a restart the snapshot can keep
    // the previous session's heights, which would pass every height rule below
    // while the engine cannot see a single new block (PastaClaw on #1632). The
    // display already reads this phase as offline (SdkBlockchainStateMapper).
    progress.phase == ShadowSyncPhase.CONNECTING ->
        WalletFundingGate(false, "SDK L1 engine is waiting for peers")
    progress.phase == ShadowSyncPhase.ERROR ->
        WalletFundingGate(false, "SDK L1 engine reported a sync error")
    // The wallet's first scan is over (a saved record, [ShadowSyncProgress.firstSyncDone]):
    // from here the engine is at most catching up on blocks mined while the app was away,
    // and that does not block a payment, as on 11.9 (which blocked only a replay) and iOS
    // (only a restored wallet's first sync). A coin an unscanned block already spent makes
    // a transaction the network rejects; it is reported as not sent. The rules below are
    // for the first scan: a restore, or the first one after the upgrade, where most of the
    // wallet's history is still unknown.
    progress.firstSyncDone ->
        WalletFundingGate(true, "SDK L1 engine running; the wallet's first scan is finished")
    !progress.scanCaughtUpToTip ->
        WalletFundingGate(false, "SDK L1 filter scan has not caught up to the chain tip yet")
    // THIS GATE STARTS A SPEND, so it keeps the HEIGHT rule too.
    // `scanCaughtUpToTip` also passes on the iOS aggregate rule, which
    // tolerates a filter shortfall of up to 0.3% of chain height (~4,600
    // blocks on testnet) — right for a label, wrong for funding: an unscanned
    // block can hold a spend of a UTXO this wallet still reads unspent, or a
    // receive the balance is missing. The cursor rules below close that gap
    // too (an unknown cursor, or one the §34 stall parks with the filter
    // cursor), but this check names the cause and does not depend on the
    // cursor feed. The funds-safety argument of SCAN_TIP_TOLERANCE_BLOCKS
    // needs the scan itself within tolerance.
    // Measured against the HIGHEST tip the snapshot knows, not headerTarget
    // alone: dash-spv restores the header target from the last peer report
    // at engine start, which can sit below the stored header tip until a peer
    // raises it, while the filter target is already that stored tip.
    fundingTipHeight(progress) - progress.filterHeight > ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS ->
        WalletFundingGate(false, "SDK L1 filter scan is still short of the chain tip")
    // …and it keeps the veto the DISPLAY predicate
    // dropped on 2026-09-21. `scanCaughtUpToTip` now also accepts the iOS
    // aggregate rule and no longer requires the block pipeline drained; that
    // is right for a label and wrong for funding. Matched blocks still being
    // processed means SPENDS not yet applied to the ledger — a UTXO this
    // wallet already spent still reads unspent, and a transfer built on it is
    // a double-spend the network rejects (the 48.86 DASH incident's shape).
    // The wallet cursor within tolerance of the tip is the evidence those
    // blocks are through; until then the gate stays closed.
    //
    // An UNKNOWN cursor (0) is no evidence either way, so it closes too
    // (PastaClaw on #1632: filters at the tip with the cursor unknown opened a
    // spend over a UTXO view nothing proved current). It cannot wedge a synced
    // wallet: the cursor is seeded at engine start from the SDK's durable
    // `WalletEntity.syncedHeight`, and dash-spv emits `SyncHeightAdvanced` for
    // every wallet a committed filter batch covered, matches or not, which is
    // also what the durable value is written from. A fresh testnet wallet on
    // the emulator (2026-10-24) logged a non-zero cursor from its first batch
    // on, and its restart was seeded from the durable value. Unknown is left
    // for a failed seed read before the next batch commits, or a wallet no
    // batch has covered yet.
    progress.walletSyncedHeight <= 0L ->
        WalletFundingGate(false, "SDK L1 wallet scan cursor is not known yet")
    // Measured against the same highest-known tip as the height rule above:
    // `blockPipelineLagging` reads headerTarget alone, which a restart can
    // leave below the stored tip while the filters already reach it.
    progress.blockPipelineLagging ||
        fundingTipHeight(progress) - progress.walletSyncedHeight >
        ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS ->
        WalletFundingGate(false, "SDK L1 block pipeline is still processing matched blocks")
    else -> WalletFundingGate(true, "SDK L1 filter scan caught up to the chain tip")
}

/** The highest chain tip a progress snapshot knows: the reference both spend-gate height checks measure against. */
private fun fundingTipHeight(progress: ShadowSyncProgress): Long =
    maxOf(progress.bestKnownTipHeight, progress.filterTarget)

/**
 * Pure [ShieldedSyncStatus] decision — host-testable. [ready] is the bring-up
 * latch; [firstPassCompleted] latches once a full sync pass has finished since
 * bring-up; [passInFlight] is the live "a pass is scanning right now" signal.
 *
 * SYNCING means the FIRST catch-up since bring-up has not finished — the
 * window where the note store can read a placeholder zero ("funded wallet
 * shows 0 for minutes"). Once that first pass completes, the persisted note
 * store stays trustworthy THROUGH routine background passes (a pass adds
 * notes; it does not blank the store), so [passInFlight] no longer demotes
 * the status: the old `passInFlight → SYNCING` arm made every 60-second
 * background pass yank READY away for its 2–4s duration, and every surface
 * gated on READY flickered with it (observed live as the username submit
 * button dropping back to "Preparing shielded balance…" mid-typing, S21
 * 2026-08-18). Consumers that must not run concurrently with a pass poll
 * [ShieldedSource.isShieldedSyncing] directly — that is its job, not this
 * status's.
 */
internal fun mapShieldedSyncStatus(
    ready: Boolean,
    firstPassCompleted: Boolean,
    passInFlight: Boolean
): ShieldedSyncStatus = when {
    !ready -> ShieldedSyncStatus.NOT_READY
    !firstPassCompleted -> ShieldedSyncStatus.SYNCING
    else -> ShieldedSyncStatus.READY
}

/**
 * When to force a shielded pass on top of the SDK's own ~60-second loop — the
 * iOS `ShieldedSyncFreshnessPolicy` (`PlatformAddressSyncCoordinator.swift`),
 * pure and host-testable. Spends from another device on the same seed raise no
 * local signal, and a stalled or failing loop would otherwise leave the
 * balance old for minutes, so a watchdog checks the age of the last full scan.
 *
 * All times are MONOTONIC milliseconds (`SystemClock.elapsedRealtime`), never
 * the wall clock: a clock step must not make a scan look fresh or ancient.
 * The baseline is the last SUCCEEDED (not skipped) pass of the bound wallet,
 * or, before the first one, when monitoring started. Nothing is forced while
 * a pass is running or a forced refresh is already in flight.
 */
internal object ShieldedSyncFreshnessPolicy {
    /** How often the foreground watchdog checks the scan age. */
    const val WATCHDOG_INTERVAL_MS = 15_000L

    /** The watchdog forces a pass once the last full scan is this old. */
    const val MAXIMUM_FULL_SCAN_AGE_MS = 90_000L

    /** Coming to the foreground forces a pass once the last full scan is this old. */
    const val FOREGROUND_FRESHNESS_GRACE_MS = 30_000L

    fun shouldRefreshForWatchdog(
        nowMs: Long,
        lastFullScanAtMs: Long?,
        monitoringStartedAtMs: Long,
        isSyncing: Boolean,
        refreshInFlight: Boolean
    ): Boolean = isOlderThan(
        MAXIMUM_FULL_SCAN_AGE_MS, nowMs, lastFullScanAtMs, monitoringStartedAtMs, isSyncing, refreshInFlight
    )

    fun shouldRefreshOnForeground(
        nowMs: Long,
        lastFullScanAtMs: Long?,
        monitoringStartedAtMs: Long,
        isSyncing: Boolean,
        refreshInFlight: Boolean
    ): Boolean = isOlderThan(
        FOREGROUND_FRESHNESS_GRACE_MS, nowMs, lastFullScanAtMs, monitoringStartedAtMs, isSyncing, refreshInFlight
    )

    private fun isOlderThan(
        thresholdMs: Long,
        nowMs: Long,
        lastFullScanAtMs: Long?,
        monitoringStartedAtMs: Long,
        isSyncing: Boolean,
        refreshInFlight: Boolean
    ): Boolean {
        if (isSyncing || refreshInFlight) return false
        val baselineMs = lastFullScanAtMs ?: monitoringStartedAtMs
        return nowMs - baselineMs >= thresholdMs
    }
}

/** What [ShieldedBalanceServiceImpl.observeDisplayedShieldedBalance] currently shows. */
internal sealed class ShieldedDisplayState {
    data class Shown(val balance: Dash) : ShieldedDisplayState()

    /** The note store can't be read: consumers fail closed. */
    object Unreadable : ShieldedDisplayState()

    /**
     * A local spend is reconciling and this runtime has no in-process baseline (a
     * reconciliation restored from the durable marker after a restart, or nothing
     * published yet): the store reading is not trusted, so consumers show "Syncing…".
     */
    object Pending : ShieldedDisplayState()
}

/** What the display-hold state machine does with one reading (see [decideShieldedDisplay]). */
internal enum class ShieldedDisplayDecision {
    /** Show the store reading (and end any hold). */
    PUBLISH,

    /** Start holding the last published balance through a local spend's transient zero. */
    START_HOLD,

    /**
     * Start holding the last published balance through a zero that a successful pass
     * reported as a spend ([ShieldedPassSignal.SPENT_TO_ZERO]), with no local spend involved.
     */
    START_PASS_HOLD,

    /**
     * Keep showing the last published balance for a short grace while the pass result
     * that explains a zero is still on its way ([ShieldedHoldKind.AWAITING_PASS]).
     */
    AWAIT_PASS_RESULT,

    /** Keep showing the held balance. */
    KEEP_HOLDING,

    /** Show nothing yet ([ShieldedDisplayState.Pending]); the reading does not become the baseline. */
    PENDING
}

/** Why the display is holding the last published balance (see [decideShieldedDisplay]). */
internal enum class ShieldedHoldKind {
    /** A local spend's transient zero; also released when the reconciliation settles. */
    RECONCILIATION,

    /** A zero from a pass that reported newly spent notes; released only by the store or the window. */
    PASS_EVIDENCE,

    /** A zero outside a local spend, waiting (a short grace) for the pass result that explains it. */
    AWAITING_PASS
}

/** What the latest completed pass, not yet matched to a reading, says about a zero reading. */
internal enum class ShieldedPassSignal {
    /**
     * No unmatched pass result within the grace that read zero itself (a result that
     * read above zero is an earlier pass's and explains no zero).
     */
    NONE,

    /** A successful pass of this wallet spent notes and read zero ([ShieldedPassResult.spentToZero]). */
    SPENT_TO_ZERO,

    /** A completed pass that read zero without spending notes: it explains the zero as a real one. */
    OTHER
}

/**
 * The display half of the shielded balance — the iOS
 * `handleShieldedBalanceResult` hold rule, pure and host-testable.
 *
 * A spend's spent nullifiers and its change note can land in the note store in
 * different passes (a spend that straddles a chunk boundary has its nullifier
 * processed before its change note), so mid-spend the store can read ZERO for
 * a wallet that still has funds. Showing that zero makes the funds look gone;
 * showing "Syncing…" for the whole reconciliation (up to a minute on testnet)
 * hides a balance the user just saw. So, with a [storeReading] of zero after a
 * published balance above zero ([lastPublished]):
 *
 * - A local spend is [reconciling] (which includes one still in flight): START_HOLD.
 * - Otherwise the pass result decides, the iOS `balance == 0 && newlySpent > 0 &&
 *   previous > 0` rule. The note store commits a pass before the SDK emits that
 *   pass's result, but the two reach this collector in either order, so:
 *   [ShieldedPassSignal.SPENT_TO_ZERO] (a same-seed spend from another device or
 *   another app, a partly scanned spend): START_PASS_HOLD;
 *   [ShieldedPassSignal.OTHER]: PUBLISH; no result yet: AWAIT_PASS_RESULT, a
 *   short bounded grace that shows the last balance until a result arrives
 *   ([holdWindowEnded] then publishes the zero).
 *
 * Every other reading publishes at once, nonzero intermediate readings included.
 *
 * - Holding ([hold]): release (publish the reading) as soon as the store reads
 *   above zero or the bounded window has ended ([holdWindowEnded]) — a genuine
 *   spend of everything must end at zero. A [ShieldedHoldKind.RECONCILIATION]
 *   hold is also released when the reconciliation settles; a
 *   [ShieldedHoldKind.PASS_EVIDENCE] hold has no reconciliation to wait for, so
 *   only the store and the window end it. A [ShieldedHoldKind.AWAITING_PASS]
 *   grace is re-decided on every input like a fresh reading.
 * - Not holding, [reconciling], and no in-process baseline ([lastPublished]
 *   null: a reconciliation restored from the durable marker after a restart,
 *   or one that began before this runtime published anything): PENDING. The
 *   store can still count the spend's reserved inputs or read an intermediate
 *   balance, and there is no earlier figure that is known to be right, so
 *   nothing is shown (and nothing becomes the baseline) until the
 *   reconciliation settles.
 */
internal fun decideShieldedDisplay(
    storeReading: Dash,
    reconciling: Boolean,
    lastPublished: Dash?,
    hold: ShieldedHoldKind?,
    holdWindowEnded: Boolean,
    passSignal: ShieldedPassSignal
): ShieldedDisplayDecision = when {
    hold == ShieldedHoldKind.RECONCILIATION || hold == ShieldedHoldKind.PASS_EVIDENCE ->
        if (storeReading.isPositive || holdWindowEnded || (hold == ShieldedHoldKind.RECONCILIATION && !reconciling)) {
            ShieldedDisplayDecision.PUBLISH
        } else {
            ShieldedDisplayDecision.KEEP_HOLDING
        }
    reconciling && lastPublished == null -> ShieldedDisplayDecision.PENDING
    storeReading.isZero && lastPublished != null && lastPublished.isPositive -> when {
        reconciling -> ShieldedDisplayDecision.START_HOLD
        passSignal == ShieldedPassSignal.SPENT_TO_ZERO -> ShieldedDisplayDecision.START_PASS_HOLD
        passSignal == ShieldedPassSignal.OTHER -> ShieldedDisplayDecision.PUBLISH
        hold == ShieldedHoldKind.AWAITING_PASS && holdWindowEnded -> ShieldedDisplayDecision.PUBLISH
        hold == ShieldedHoldKind.AWAITING_PASS -> ShieldedDisplayDecision.KEEP_HOLDING
        else -> ShieldedDisplayDecision.AWAIT_PASS_RESULT
    }
    else -> ShieldedDisplayDecision.PUBLISH
}

/**
 * App-neutral view of one tracked shielded-top-up asset lock
 * (`asset_locks` row with `fundingTypeRaw == 5`).
 * [statusRaw]: 0 Built, 1 Broadcast, 2 InstantSendLocked, 3 ChainLocked,
 * 4 Consumed, 5 RecoveredFromChain (SDK `AssetLockEntity.statusRaw`).
 */
/**
 * App-neutral view of one completed shielded sync pass
 * (`WalletSyncEvent.ShieldedResult`).
 *
 * [balanceCredits] is the balance THAT pass observed (the SDK's per-pass
 * spendable total, credits) — settlement compares these, never a later
 * re-read, so buffered results can't make two different passes look stable.
 *
 * [newlySpent] is how many of this wallet's notes the pass found spent (the
 * SDK's wallet-scoped count): with a zero [balanceCredits] it is the display
 * hold's evidence that a zero came from a spend ([decideShieldedDisplay]).
 */
class ShieldedPassResult(
    val walletId: ByteArray,
    val outcome: Outcome,
    val balanceCredits: Long,
    val newlySpent: Int
) {
    /**
     * The iOS `balance == 0 && newlySpent > 0` evidence: a successful pass that
     * spent notes of this wallet and left it reading zero.
     */
    val spentToZero: Boolean
        get() = outcome == Outcome.SUCCEEDED && newlySpent > 0 && balanceCredits == 0L

    enum class Outcome {
        /** The pass walked Platform and succeeded: settlement evidence. */
        SUCCEEDED,

        /** The pass failed: breaks the stability streak. */
        FAILED,

        /**
         * Skipped or cooldown-skipped (no Platform fetch): neither evidence nor
         * a break — the caught-up loop emits these between real passes.
         */
        SKIPPED
    }
}

data class PendingWalletShieldLock(
    val outPointHex: String,
    val statusRaw: Int,
    val amountDuffs: Long,
    /**
     * Whether the lock transaction spends DIP-9 CoinJoin account-0 outputs
     * (the mixed-funds drain) — see [classifyCoinJoinFunding]. Null when
     * that cannot be determined; callers guarding the CoinJoin drain must
     * treat null as CoinJoin-funded (fail closed), never as BIP44.
     */
    val coinJoinFunded: Boolean? = null,
    /**
     * A resume got Platform's typed `AssetLockAlreadyConsumed` ([DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED]).
     * That answer is unauthenticated (it does not prove this wallet's credit exists), so it only
     * stops automatic resume retries ([retrySuppressed]); it never makes a lock settled.
     */
    val platformConsumed: Boolean = false,
    /**
     * The raw 43-byte Orchard recipient the SDK recorded for this lock when it was built
     * (`AssetLockEntity.shieldedRecipientRaw43`): the sender's own address for a self-shield,
     * the payee's for an External Send. A resume must pay it (the SDK refuses any other with
     * `AssetLockRecipientMismatch`). Null for a lock tracked before the SDK recorded recipients;
     * only such a lock is resumed to the wallet's default address. Kept out of [toString].
     */
    val shieldedRecipientRaw43: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean =
        other is PendingWalletShieldLock &&
            outPointHex == other.outPointHex &&
            statusRaw == other.statusRaw &&
            amountDuffs == other.amountDuffs &&
            coinJoinFunded == other.coinJoinFunded &&
            platformConsumed == other.platformConsumed &&
            shieldedRecipientRaw43.contentEquals(other.shieldedRecipientRaw43)

    override fun hashCode(): Int {
        var result = outPointHex.hashCode()
        result = 31 * result + statusRaw
        result = 31 * result + amountDuffs.hashCode()
        result = 31 * result + coinJoinFunded.hashCode()
        result = 31 * result + platformConsumed.hashCode()
        result = 31 * result + shieldedRecipientRaw43.contentHashCode()
        return result
    }

    /** Never prints the recipient. */
    override fun toString(): String =
        "PendingWalletShieldLock(outPointHex=$outPointHex, statusRaw=$statusRaw, amountDuffs=$amountDuffs, " +
            "coinJoinFunded=$coinJoinFunded, platformConsumed=$platformConsumed, " +
            "recipientRecorded=${shieldedRecipientRaw43 != null})"

    /**
     * Resumable = pending: the SDK row is not `Consumed` (4), the ONLY terminal
     * status. Includes `Built` (0): a persisted Built row only survives an
     * AMBIGUOUS broadcast or a crash mid-operation (a definitively rejected
     * broadcast untracks the row Rust-side), and resuming re-broadcasts the
     * SAME persisted transaction bytes — same txid, so it completes the
     * user-authorized spend rather than creating a new one.
     *
     * `RecoveredFromChain` (5) is NOT terminal (Platform consumption unknown;
     * dropping it let build 41 drain twice). Neither is a Platform
     * already-consumed record ([platformConsumed]): the SDK keeps such a lock at
     * 2, 3 or 5, so it stays pending — blocking a fresh CoinJoin drain and every
     * success, release or clearing proof — and only stops being retried. Any
     * status this build does not know (a newer SDK's row after a downgrade, or a
     * corrupted one) may still own its inputs, so it stays pending (fail closed).
     */
    val resumable: Boolean get() = statusRaw != ASSET_LOCK_STATUS_CONSUMED

    /**
     * A pending final (2, 3, 5) lock Platform already reported consumed: the
     * AUTOMATIC resume sweeps skip it (another attempt likely repeats that
     * answer); an explicit user retry still resumes it, since the answer is
     * unauthenticated. Retry suppression ONLY — the lock stays [resumable],
     * i.e. pending.
     */
    val retrySuppressed: Boolean get() =
        platformConsumed && statusRaw in setOf(2, 3, ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN)

    /**
     * Cutover evidence keeps the `0..3` semantics for known statuses: restore/scan
     * rebuilds every historical shield as 5, and the SDK keeps such a lock resumable
     * after cutover. A [retrySuppressed] lock does not block it either: its inputs
     * are final on L1 and no automatic resume will run, so blocking would only wedge cutover.
     * An unknown status blocks it like `0..3`: restore never writes one, so it cannot
     * wedge a restored wallet, and nothing proves its inputs spent.
     */
    val blocksCutover: Boolean get() =
        resumable && !retrySuppressed && statusRaw != ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN

    /**
     * A resumable lock that holds (or may hold) CoinJoin inputs. Ordinary BIP44
     * "transfer to shielded" locks own their own inputs and are not. A Platform
     * already-consumed record does not clear it (see [resumable]); only
     * [blocksFreshDrain] sets such a stranger aside.
     */
    val pendingCoinJoinDrain: Boolean get() = resumable && coinJoinFunded != false

    /**
     * A [pendingCoinJoinDrain] lock that blocks a FRESH drain: not [retrySuppressed]. A
     * Platform-consumed lock's inputs are final on L1 (2, 3, 5), so a new drain cannot select
     * them; it never stops a migration whose own settling lock it is from waiting for Consumed.
     */
    val blocksFreshDrain: Boolean get() = pendingCoinJoinDrain && !retrySuppressed

    /** Whether this lock's outpoint is in transaction [txid] (display hex). */
    fun isOfTransaction(txid: String?): Boolean =
        txid != null && outPointHex.substringBefore(':').equals(txid, ignoreCase = true)
}

/**
 * The typed `AssetLockAlreadyConsumed`, down the JNI cause chain — deliberately
 * not [isAlreadyConsumed]'s message match: only the SDK's outpoint-matched answer
 * may stop a lock's resume retries ([PendingWalletShieldLock.retrySuppressed]).
 */
internal fun isAssetLockAlreadyConsumed(t: Throwable): Boolean {
    var cause: Throwable? = t
    var hops = 0
    while (cause != null && hops++ < 8) {
        if (cause is DashSdkError.PlatformWallet.AssetLockAlreadyConsumed) return true
        cause = cause.cause
    }
    return false
}

/** SDK `AssetLockStatus::RecoveredFromChain` — non-terminal (see [PendingWalletShieldLock.resumable]). */
internal const val ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN = 5

/** SDK `AssetLockStatus::Consumed` — the ONLY terminal status (see [PendingWalletShieldLock.resumable]). */
internal const val ASSET_LOCK_STATUS_CONSUMED = 4

/**
 * Classify a lock's funding source from its [inputOutpoints] (36-byte
 * wire-order outpoints parsed from the lock transaction) and the wallet's
 * TXO rows for them ([inputRows]): true when ANY input is a CoinJoin
 * account-0 output (by account id or a CoinJoin pool address), false when
 * every input resolved and none is, null when an input row is missing
 * (not yet persisted) — unknown, NOT "BIP44".
 */
internal fun classifyCoinJoinFunding(
    inputOutpoints: List<ByteArray>,
    inputRows: List<TxoEntity>,
    coinJoinAccountId: Long,
    coinJoinAddresses: Set<String>
): Boolean? {
    if (inputOutpoints.isEmpty()) return null
    val rows = inputRows.associateBy { Utils.HEX.encode(it.outpoint) }
    var allResolved = true
    for (outpoint in inputOutpoints) {
        val row = rows[Utils.HEX.encode(outpoint)]
        if (row == null) {
            allResolved = false
            continue
        }
        if (row.accountId == coinJoinAccountId || row.address in coinJoinAddresses) return true
    }
    return if (allResolved) false else null
}

// ── Source seam ───────────────────────────────────────────────────────

/**
 * The lowest-[index] row of [rows] that is not [isUsed], or null when every row is used (or
 * there are none). No fallback to a used row: see [ShieldedSource.unusedPlatformAddressOrNull].
 */
internal fun <T, K : Comparable<K>> lowestUnusedOrNull(rows: List<T>, isUsed: (T) -> Boolean, index: (T) -> K): T? =
    rows.filter { !isUsed(it) }.minByOrNull(index)

/**
 * The row Receive advertises ([ShieldedBalanceService.platformReceiveAddress]): [lowestUnusedOrNull]
 * over the rows that are not [isReserved] — held by a pending Core → Platform funding
 * ([reservedPlatformAddressHashes]), whose sweep is about to credit them, so they are never shown
 * to payers (checklist 4.15). The one rule both Receive and [unadvertisedOwnRowOrNull] use, so the
 * row a self-payment avoids is the row Receive actually shows. Pure — host-testable.
 */
internal fun <T, K : Comparable<K>> advertisedRowOrNull(
    rows: List<T>,
    isUsed: (T) -> Boolean,
    isReserved: (T) -> Boolean,
    index: (T) -> K
): T? = lowestUnusedOrNull(rows.filterNot(isReserved), isUsed, index)

/**
 * An own Platform address row for a SELF-payment (internal transfer destination, self-unshield
 * target, asset-lock remainder) that Receive never advertises (checklist 4.15): never the row
 * [advertisedRowOrNull] picks over ALL of [rows] with the same [isReserved] (the one
 * [ShieldedBalanceService.platformReceiveAddress] shows), so pass the wallet's whole address list,
 * not a pre-filtered one. Never an [isReserved] row either: a pending Core → Platform funding is
 * still to credit it. Among the other rows that are [eligible]: the lowest-index UNUSED one. Never
 * a used row: a used address was advertised and paid before, so a payer who had it could link the
 * self-payment to the wallet. Null when there is no such row; every caller then refuses before
 * submitting anything. Pure — host-testable.
 */
internal fun <T, K : Comparable<K>> unadvertisedOwnRowOrNull(
    rows: List<T>,
    isUsed: (T) -> Boolean,
    isReserved: (T) -> Boolean,
    index: (T) -> K,
    eligible: (T) -> Boolean = { true }
): T? {
    val advertised = advertisedRowOrNull(rows, isUsed, isReserved, index)
    return rows.filter { it !== advertised && !isUsed(it) && !isReserved(it) && eligible(it) }.minByOrNull(index)
}

/**
 * An own Platform address row picked for a self-payment ([ShieldedSource.ownPlatformAddressOrNull]):
 * its bech32m [address] and [reservationHashHex], the hex P2PKH hash the reservation sets
 * ([reservedPlatformAddressHashes], [isReservedPlatformRow]) key it on — null for a row that is
 * not P2PKH, which no reservation can hold. Never logged: [toString] is redacted.
 */
class OwnPlatformAddress(val address: String, val reservationHashHex: String?) {
    override fun toString(): String = "OwnPlatformAddress(<redacted>)"
}

/**
 * Seam over the Kotlin SDK's shielded surface
 * ([org.dashfoundation.dashsdk.wallet.PlatformWalletManager]'s shielded
 * section + the shielded Room DAOs + [ShieldedProver]), so the
 * flag/lifecycle/no-double-broadcast orchestration in
 * [ShieldedBalanceServiceImpl] is host-JVM unit-testable — the real calls
 * need `libdash_sdk`.
 */
interface ShieldedSource {
    /** Whether the native library was built with shielded (Orchard) support. */
    suspend fun hasShieldedSupport(): Boolean

    /** Same contract as [SdkDashPayWriteSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * [boundWalletIdOrNull] from the running SDK only: null when it is not running, or when not
     * exactly one wallet is loaded; never a start. Default throws: only the production source
     * (and fakes that exercise it) need it.
     */
    suspend fun runningBoundWalletIdOrNull(): String? =
        throw UnsupportedOperationException("running binding not supported by this source")

    /** Open (or create) the per-network commitment-tree SQLite file. Idempotent per path. */
    suspend fun configureShielded(dbPath: String)

    /**
     * Register the wallet's ZIP-32 [accounts] on the shielded coordinator.
     * The manager-owned mnemonic resolver serves the Orchard key
     * derivation from the SDK's Keystore-backed store — no prompt, no
     * seed hand-off. Idempotent (re-bind replaces the prior binding).
     */
    suspend fun bindShielded(walletId: ByteArray, accounts: List<Int>)

    /** Whether the background shielded sync LOOP is alive (not "a pass is in flight"). */
    suspend fun isShieldedSyncRunning(): Boolean

    /**
     * Whether a shielded sync PASS is currently in flight — distinct from
     * [isShieldedSyncRunning] (loop alive, which stays true between passes).
     * This is the signal the "syncing…" UI indicator polls.
     */
    suspend fun isShieldedSyncing(): Boolean

    suspend fun startShieldedSync()

    suspend fun stopShieldedSync()

    /**
     * Trigger an immediate shielded sync pass (instead of waiting for the
     * ~60s background loop tick) so a just-completed op's balance change
     * shows up right away. Best-effort — callers swallow failures.
     */
    suspend fun syncShieldedNow()

    /**
     * One event per COMPLETED shielded sync pass per wallet (the SDK's
     * `WalletSyncEvent.ShieldedResult`) — hot, no replay. This is the
     * settlement evidence for a local spend's reconciliation: unlike polling
     * [isShieldedSyncing], it says whether the pass actually succeeded, and it
     * never misses a pass that started and finished between two polls.
     */
    fun shieldedSyncResults(): Flow<ShieldedPassResult>

    /** Kick the ~30s Halo 2 proving-key build onto a background thread. Idempotent. */
    suspend fun warmUpProver()

    /** Live unspent notes for the wallet, from the SDK's Room store. */
    fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>>

    /**
     * Every note of the wallet, spent or not (`shieldedDao().observeNotesByWallet`)
     * — the settlement gate reads the unspent set and the known cmxs from ONE
     * snapshot of it.
     */
    fun observeAllNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>>

    /**
     * How many commitment-tree positions [account] has scanned, i.e. the next one to scan
     * (`shieldedDao().getSyncState`), or null when the SDK has stored none. Stored by the SDK in
     * the transaction of the pass's notes, before it reports the pass completed. 0 is either a
     * completed scan of an empty tree or the rewound start of a rescan: [completedEmptyScan].
     */
    suspend fun lastSyncedNoteIndex(walletId: ByteArray, account: Int): Long?

    /**
     * Whether the SDK last announced that [account] completed a scan in this session and the
     * tree was empty ([isCompletedEmptyScan]); false while nothing was announced.
     */
    suspend fun completedEmptyScan(walletId: ByteArray, account: Int): Boolean

    /**
     * The wallet's OVK-recovered sent notes (`shieldedDao().observeOutgoingNotesByWallet`)
     * — evidence that a scan has processed a spend's outputs to another wallet.
     */
    fun observeOutgoingNotes(walletId: ByteArray): Flow<List<ShieldedOutgoingNoteEntity>>

    /**
     * One-shot unspent, ANCHORED notes for the wallet (the SDK's
     * `shieldedDao().getUnspentAnchoredNotesByWallet`) — the funding-note
     * anchor gate reads these and keeps only `blockHeight > 0` rows.
     */
    suspend fun unspentAnchoredNotes(walletId: ByteArray): List<ShieldedNoteEntity>

    /**
     * The lowest anchored block height among the wallet's unspent notes
     * (`shieldedDao().minUnspentAnchoredBlockHeight`), or null when none is
     * anchored yet — a cheap "is anything anchored at all" probe.
     */
    suspend fun minUnspentAnchoredBlockHeight(walletId: ByteArray): Long?

    /** Live activity rows for the wallet, from the SDK's Room store. */
    fun observeActivity(walletId: ByteArray): Flow<List<ShieldedActivityEntity>>

    /**
     * Whether the Core [address] is one of [walletId]'s own: its `core_addresses`
     * row exists and its account belongs to that wallet and is not a contact's
     * watch-only DashPay external account (DIP-15, [sdkIsOwnCoreAddress]).
     */
    suspend fun isOwnCoreAddress(walletId: ByteArray, address: String): Boolean

    /**
     * The transactions RECEIVING on the Core [address] for [walletId] — one per txid:
     * the total of the wallet's `txos` paying [address] and the transaction's time.
     * Only incoming AssetUnlock transactions (`transactions.direction` 0,
     * `transactionTypeKind` [TX_TYPE_KIND_ASSET_UNLOCK]): change of the wallet's own send
     * is not a receipt, and neither is an ordinary payment to the address — only a
     * withdrawal's payout can settle a withdrawal. The SDK's not-yet-written parent stubs (no time at all) are
     * left out until the transaction lands.
     */
    suspend fun coreReceiptsTo(walletId: ByteArray, address: String): List<CoreReceiptCandidate>

    /** Whether [walletId] has a `platform_addresses` row with [addressHash]. */
    suspend fun isOwnPlatformAddress(walletId: ByteArray, addressHash: ByteArray): Boolean

    /** Whether the identity [identityId] is stored and belongs to [walletId]. */
    suspend fun isOwnIdentity(walletId: ByteArray, identityId: ByteArray): Boolean

    /** Raw 43-byte default Orchard address for account 0, or null when unbound. */
    suspend fun shieldedDefaultAddress(walletId: ByteArray): ByteArray?

    /**
     * Raw 43-byte default Orchard address of the bound [account] of [walletId] (an identity's
     * shielded account, say), from the RUNNING SDK only: null when it is not running or the
     * account is not bound. Default throws: only the production source (and fakes that exercise
     * it) need it.
     */
    suspend fun runningShieldedDefaultAddress(walletId: ByteArray, account: Int): ByteArray? =
        throw UnsupportedOperationException("account default addresses not supported by this source")

    /**
     * The identity shielded accounts of [walletId] whose viewing key the SDK has stored
     * (`shieldedDao().getViewingKeysByWallet`), proved in this session or not. Default throws, as
     * [runningShieldedDefaultAddress].
     */
    suspend fun storedIdentityShieldedAccounts(walletId: ByteArray): List<Int> =
        throw UnsupportedOperationException("stored identity accounts not supported by this source")

    /**
     * Prove the shielded account of the wallet identity [identityId] for this session
     * (`prepareShieldedIdentityAddress`; idempotent, publishes nothing, moves no funds) and
     * return the account's raw 43-byte default address. Until it has run,
     * [identityShieldedBalance] reads `Unverified`. Requires a prior bind. Default throws: only
     * the production source (and fakes that exercise it) need it.
     */
    suspend fun prepareIdentityAccount(walletId: ByteArray, identityId: ByteArray): ByteArray =
        throw UnsupportedOperationException("identity shielded accounts not supported by this source")

    /**
     * The SDK's review of a shielded payment from [walletId]'s [tipSource] to [username], whose
     * contact is [contactIdentityId] (`reviewShieldedTip`). Requires a prior bind; uses the
     * running SDK only and starts nothing (throws when it is not running). Default throws: only
     * the production source (and fakes that exercise it) need it.
     */
    suspend fun reviewShieldedTip(
        walletId: ByteArray,
        tipSource: ShieldedTipSource,
        username: String,
        contactIdentityId: ByteArray?
    ): ShieldedTipReview = throw UnsupportedOperationException("shielded tip reviews not supported by this source")

    /**
     * The shielded balance of the wallet identity [identityId]'s own account, as the SDK
     * vouches for it (`shieldedIdentityBalance`, local state only). Throws
     * `ShieldedBalanceBusy` when the read should be retried later. Default throws: only the
     * production source (and fakes that exercise it) need it.
     */
    suspend fun identityShieldedBalance(walletId: ByteArray, identityId: ByteArray): ShieldedIdentityBalance =
        throw UnsupportedOperationException("identity shielded accounts not supported by this source")

    /**
     * [identityShieldedBalance] from the running SDK only: null when it is not running, never a
     * start (a plan is no reason to start the SDK). Default throws: only the production source
     * (and fakes that exercise it) need it.
     */
    suspend fun runningIdentityShieldedBalance(walletId: ByteArray, identityId: ByteArray): ShieldedIdentityBalance? =
        throw UnsupportedOperationException("identity shielded accounts not supported by this source")

    /**
     * The SDK's plan of a spend of [kind] of [amount] from [account]'s notes on [walletId]
     * (`shieldedPlanSpend`): the notes it would select now and their exact fee. [coreFeePerByte]
     * is a withdrawal's only. Reserves and sends nothing. Requires a prior bind; uses the running SDK
     * only and starts nothing (throws when it is not running). Default throws: only the
     * production source (and fakes that exercise it) need it.
     */
    suspend fun planShieldedSpend(
        walletId: ByteArray,
        account: Int,
        amount: SdkShieldedSpendAmount,
        kind: ShieldedSpendKind,
        coreFeePerByte: Int?
    ): SdkShieldedSpendPlan =
        throw UnsupportedOperationException("shielded spend plans not supported by this source")

    /**
     * The SDK's plan-bound shielded tip (`sendShieldedTip(…, plan = plan)`) from [walletId]:
     * [amount] (the plan's own amount) from [tipSource] to [expectedRecipient], the reviewed
     * recipient of [username], with [contactIdentityId] for a contact. Uses the running SDK only
     * and starts nothing (throws when it is not running). Throws what the SDK throws. Default
     * throws: only the production source (and fakes that exercise it) need it.
     */
    @Suppress("LongParameterList")
    suspend fun sendShieldedTip(
        walletId: ByteArray,
        tipSource: ShieldedTipSource,
        username: String,
        expectedRecipient: ShieldedTipRecipient,
        amount: Long,
        contactIdentityId: ByteArray?,
        plan: SdkShieldedSpendPlan
    ): Unit = throw UnsupportedOperationException("shielded tips not supported by this source")

    /**
     * An own DIP-17 Platform address (bech32m) for self-payments — the
     * unshield-to-self target and the internal transfers' Platform
     * destination — that is never the one Receive advertises
     * ([unadvertisedOwnRowOrNull]), never a used one and never one held by
     * [reservedHashes] ([reservedPlatformAddressHashes]). Null when the SDK's
     * address store has no such row for the wallet.
     */
    suspend fun ownPlatformAddressOrNull(walletId: ByteArray, reservedHashes: Set<String>): OwnPlatformAddress?

    /**
     * The wallet's lowest-index UNUSED DIP-17 Platform address (bech32m) not held by
     * [reservedHashes] ([advertisedRowOrNull]), or null when the SDK's address store has no such
     * row for the wallet. Neither this nor [ownPlatformAddressOrNull] ever returns a used address:
     * this one is shown to payers, and reusing an address would link their payments.
     */
    suspend fun unusedPlatformAddressOrNull(walletId: ByteArray, reservedHashes: Set<String>): String?

    /** Type 15: shield credits into the wallet's own pool. Blocks for the proof. */
    suspend fun shield(walletId: ByteArray, amountCredits: Long)

    /**
     * Type 15 to a THIRD PARTY: shield credits from the wallet's Platform payment addresses
     * to [recipientRaw43] (the SDK refuses an address of this wallet's own shielded account).
     * Blocks for the proof. Default throws: only the production source (and fakes that
     * exercise it) need it.
     */
    suspend fun shieldToRecipient(walletId: ByteArray, recipientRaw43: ByteArray, amountCredits: Long): Unit =
        throw UnsupportedOperationException("shield to a recipient not supported by this source")

    /**
     * Type 21 to a THIRD PARTY: shield credits from the managed identity [identityId]
     * (32 bytes) to [recipientRaw43]. Blocks for the proof. Default throws: only the
     * production source (and fakes that exercise it) need it.
     */
    suspend fun shieldFromIdentityToRecipient(
        walletId: ByteArray,
        identityId: ByteArray,
        recipientRaw43: ByteArray,
        amountCredits: Long
    ): Unit = throw UnsupportedOperationException("identity shield to a recipient not supported by this source")

    /**
     * Type 21 self-shield: shield credits from the managed identity [identityId] (32 bytes)
     * into this wallet's OWN shielded pool (account 0's default Orchard address; the SDK has no
     * recipient parameter here and refuses an own address on the to-recipient entry point).
     * Blocks for the proof. Default throws: only the production source (and fakes that
     * exercise it) need it.
     */
    suspend fun shieldFromIdentity(walletId: ByteArray, identityId: ByteArray, amountCredits: Long): Unit =
        throw UnsupportedOperationException("identity self-shield not supported by this source")

    /**
     * Type 18: build an L1 asset lock of [amountDuffs] from the SDK
     * wallet's OWN Core UTXOs, broadcast it over the SDK's SPV peers,
     * then shield the lock (minus the pool fee) to [recipientRaw43].
     * Blocks for the IS/CL proof AND the ~30s Halo 2 proof.
     */
    suspend fun fundFromAssetLock(walletId: ByteArray, recipientRaw43: ByteArray, amountDuffs: Long)

    /**
     * Drain the DIP-9 CoinJoin account named by [fundingPath] directly into
     * a shielded asset lock. [amountDuffs] is the UI estimate; the SDK computes
     * the actual lock value from all account inputs minus the L1 fee. No BIP44
     * inputs or transparent change are used. Unsupported paths fail before
     * starting the SDK operation.
     *
     * Default throws: only the production source (and fakes that exercise
     * the mixed-funds migration) need it.
     */
    suspend fun fundFromAssetLockFromAccount(
        walletId: ByteArray,
        recipientRaw43: ByteArray,
        amountDuffs: Long,
        fundingPath: String
    ): Unit = throw UnsupportedOperationException(
        "single-account asset-lock funding not supported by this source"
    )

    /**
     * Resume a stuck Type 18 from an already-tracked lock outpoint.
     * [outPointTxid] is the 32-byte RAW txid (little-endian wire order).
     */
    suspend fun resumeFundFromAssetLock(
        walletId: ByteArray,
        outPointTxid: ByteArray,
        outPointVout: Int,
        recipientRaw43: ByteArray
    )

    /**
     * Every tracked shielded-top-up asset lock (`fundingTypeRaw == 5`)
     * of the wallet, ANY status, from the SDK's Room store.
     */
    suspend fun walletShieldLocks(walletId: ByteArray): List<PendingWalletShieldLock>

    /**
     * The locked amount, in duffs, of every shielded-top-up asset lock
     * (`fundingTypeRaw == 5`) of the wallet, ANY status — [walletShieldLocks]
     * without the CoinJoin funding classification.
     */
    suspend fun walletShieldLockAmountsDuffs(walletId: ByteArray): List<Long> =
        walletShieldLocks(walletId).map { it.amountDuffs }

    /**
     * The flat shielded fee in credits for a 2-action Shield bundle
     * (consensus-pinned; the asset-lock base cost is NOT included).
     */
    suspend fun estimateShieldFeeCredits(): Long

    /** Type 16: shielded → shielded transfer. Blocks for the proof. */
    suspend fun transfer(walletId: ByteArray, recipientRaw43: ByteArray, amountCredits: Long, memo: String?)

    /** Type 17: shielded → Platform credits. Blocks for the proof. */
    suspend fun unshield(walletId: ByteArray, toPlatformAddress: String, amountCredits: Long)

    /** Type 19: shielded → Core L1. Blocks for the proof. */
    suspend fun withdraw(walletId: ByteArray, toCoreAddress: String, amountCredits: Long, coreFeePerByte: Int)

    /**
     * Type 22: shielded → existing identity [identityId] (32 bytes). Blocks for the proof.
     * Default throws: only the production source (and fakes that exercise it) need it.
     */
    suspend fun identityTopUpFromPool(walletId: ByteArray, identityId: ByteArray, amountCredits: Long): Unit =
        throw UnsupportedOperationException("identity top-up from the pool not supported by this source")

    /**
     * The flat 2-action pool fee in credits for [kind]. Default throws: only the
     * production source (and fakes that exercise it) need it.
     */
    suspend fun estimateSpendFeeCredits(kind: ShieldedFeeKind): Long =
        throw UnsupportedOperationException("fee estimate not supported by this source")

    // ── Account-explicit writes (MO-1269: the Identity Shielded balance) ──
    //
    // The writes above use account 0. These name the Orchard account: the one a spend takes its
    // notes from, or the one a self-shield credits. The caller passes an account the SDK
    // reported for the user's identity in this session, never a guessed one. The spends are the
    // SDK's plan-bound overloads: exactly [plan]'s notes, amount and fee, or `ShieldedPlanChanged`
    // with nothing reserved or sent. Default throws: only the production source (and fakes that
    // exercise them) need them.

    /** Type 16 of [plan] from [account]'s notes to [recipientRaw43]. Blocks for the proof. */
    suspend fun transferFromAccount(
        walletId: ByteArray,
        account: Int,
        recipientRaw43: ByteArray,
        plan: SdkShieldedSpendPlan
    ): Unit = throw UnsupportedOperationException("account transfers not supported by this source")

    /** Type 17 of [plan] from [account]'s notes to [toPlatformAddress]. Blocks for the proof. */
    suspend fun unshieldFromAccount(
        walletId: ByteArray,
        account: Int,
        toPlatformAddress: String,
        plan: SdkShieldedSpendPlan
    ): Unit = throw UnsupportedOperationException("account unshields not supported by this source")

    /** Type 19 of [plan] (its own Core fee rate) from [account]'s notes to [toCoreAddress]. Blocks for the proof. */
    suspend fun withdrawFromAccount(
        walletId: ByteArray,
        account: Int,
        toCoreAddress: String,
        plan: SdkShieldedSpendPlan
    ): Unit = throw UnsupportedOperationException("account withdrawals not supported by this source")

    /** Type 22 of [plan] from [account]'s notes to the identity [identityId]. Blocks for the proof. */
    suspend fun identityTopUpFromAccount(
        walletId: ByteArray,
        account: Int,
        identityId: ByteArray,
        plan: SdkShieldedSpendPlan
    ): Unit = throw UnsupportedOperationException("account identity top-ups not supported by this source")

    /** Type 15 self-shield into [account]'s default address. Blocks for the proof. */
    suspend fun shieldIntoAccount(walletId: ByteArray, account: Int, amountCredits: Long): Unit =
        throw UnsupportedOperationException("account shields not supported by this source")

    /** Type 21 self-shield from the managed identity [identityId] into [account]'s default address. */
    suspend fun shieldFromIdentityIntoAccount(
        walletId: ByteArray,
        account: Int,
        identityId: ByteArray,
        amountCredits: Long
    ): Unit = throw UnsupportedOperationException("account identity shields not supported by this source")
}

/**
 * [SdkWriteResult.NotBroadcast] reason of a shielded transfer to the wallet's own Shielded
 * address ([NotSentReason.OWN_SHIELDED_ADDRESS]). Value-free.
 */
internal const val REASON_OWN_SHIELDED_RECIPIENT = "the recipient is this wallet's own shielded address"

/** Production [ShieldedSource]: boots the SDK on demand. */
internal class DashSdkShieldedSource(
    private val service: DashSdkService
) : ShieldedSource {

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

    override suspend fun hasShieldedSupport(): Boolean {
        service.ensureStarted()
        return Sdk.hasShielded()
    }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun runningBoundWalletIdOrNull(): String? =
        service.walletManagerOrNull()?.wallets?.value?.keys?.singleOrNull()

    override suspend fun configureShielded(dbPath: String) =
        manager().configureShielded(dbPath)

    override suspend fun bindShielded(walletId: ByteArray, accounts: List<Int>) =
        manager().bindShielded(walletId, accounts)

    override suspend fun isShieldedSyncRunning(): Boolean =
        manager().isShieldedSyncRunning()

    override suspend fun isShieldedSyncing(): Boolean =
        manager().isShieldedSyncing()

    override suspend fun startShieldedSync() = manager().startShieldedSync()

    override suspend fun stopShieldedSync() = manager().stopShieldedSync()

    override suspend fun syncShieldedNow() = manager().syncShieldedNow()

    override fun shieldedSyncResults(): Flow<ShieldedPassResult> = flow {
        emitAll(
            manager().syncEvents
                .filterIsInstance<org.dashfoundation.dashsdk.wallet.WalletSyncEvent.ShieldedResult>()
                .map {
                    val outcome = when {
                        !it.success -> ShieldedPassResult.Outcome.FAILED
                        it.skipped || it.cooldownSkip -> ShieldedPassResult.Outcome.SKIPPED
                        else -> ShieldedPassResult.Outcome.SUCCEEDED
                    }
                    ShieldedPassResult(it.walletId, outcome, it.balance, it.newlySpent)
                }
        )
    }

    override suspend fun warmUpProver() = ShieldedProver.warmUp()

    override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
        flow { emitAll(database().shieldedDao().observeUnspentNotesByWallet(walletId)) }

    override fun observeAllNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
        flow { emitAll(database().shieldedDao().observeNotesByWallet(walletId)) }

    override suspend fun lastSyncedNoteIndex(walletId: ByteArray, account: Int): Long? =
        database().shieldedDao().getSyncState(walletId, account)?.lastSyncedIndex

    override suspend fun completedEmptyScan(walletId: ByteArray, account: Int): Boolean {
        val state = manager().shieldedBalances.value[wireHexOf(walletId)]?.state
        return isCompletedEmptyScan((state as? ShieldedLocalBalanceState.Ready)?.snapshot?.accounts?.get(account))
    }

    override fun observeOutgoingNotes(walletId: ByteArray): Flow<List<ShieldedOutgoingNoteEntity>> =
        flow { emitAll(database().shieldedDao().observeOutgoingNotesByWallet(walletId)) }

    override suspend fun unspentAnchoredNotes(walletId: ByteArray): List<ShieldedNoteEntity> =
        database().shieldedDao().getUnspentAnchoredNotesByWallet(walletId)

    override suspend fun minUnspentAnchoredBlockHeight(walletId: ByteArray): Long? =
        database().shieldedDao().minUnspentAnchoredBlockHeight(walletId)

    override fun observeActivity(walletId: ByteArray): Flow<List<ShieldedActivityEntity>> =
        flow { emitAll(database().shieldedDao().observeActivityByWallet(walletId)) }

    override suspend fun isOwnCoreAddress(walletId: ByteArray, address: String): Boolean =
        sdkIsOwnCoreAddress(database(), walletId, address)

    override suspend fun coreReceiptsTo(walletId: ByteArray, address: String): List<CoreReceiptCandidate> =
        sdkCoreReceiptsTo(database(), walletId, address)

    override suspend fun isOwnPlatformAddress(walletId: ByteArray, addressHash: ByteArray): Boolean =
        database().platformAddressDao().getByWalletAndAddressHash(walletId, addressHash) != null

    override suspend fun isOwnIdentity(walletId: ByteArray, identityId: ByteArray): Boolean =
        database().identityDao().getByIdentityId(identityId)?.walletId?.contentEquals(walletId) == true

    override suspend fun shieldedDefaultAddress(walletId: ByteArray): ByteArray? =
        manager().shieldedDefaultAddress(walletId, account = 0)

    override suspend fun storedIdentityShieldedAccounts(walletId: ByteArray): List<Int> =
        database().shieldedDao().getViewingKeysByWallet(walletId)
            .map { it.accountIndex }
            .filter(::isIdentityShieldedAccount)

    override suspend fun runningShieldedDefaultAddress(walletId: ByteArray, account: Int): ByteArray? =
        service.walletManagerOrNull()?.shieldedDefaultAddress(walletId, account)

    override suspend fun prepareIdentityAccount(walletId: ByteArray, identityId: ByteArray): ByteArray =
        manager().prepareShieldedIdentityAddress(walletId, identityId)

    override suspend fun reviewShieldedTip(
        walletId: ByteArray,
        tipSource: ShieldedTipSource,
        username: String,
        contactIdentityId: ByteArray?
    ): ShieldedTipReview {
        // The running manager only, never ensureStarted(): a review is no reason to start the SDK.
        val manager = checkNotNull(service.walletManagerOrNull()) { "SDK wallet manager is not running" }
        return manager.reviewShieldedTip(walletId, tipSource, username, contactIdentityId)
    }

    override suspend fun identityShieldedBalance(walletId: ByteArray, identityId: ByteArray): ShieldedIdentityBalance =
        manager().shieldedIdentityBalance(walletId, identityId)

    override suspend fun runningIdentityShieldedBalance(
        walletId: ByteArray,
        identityId: ByteArray
    ): ShieldedIdentityBalance? = service.walletManagerOrNull()?.shieldedIdentityBalance(walletId, identityId)

    override suspend fun planShieldedSpend(
        walletId: ByteArray,
        account: Int,
        amount: SdkShieldedSpendAmount,
        kind: ShieldedSpendKind,
        coreFeePerByte: Int?
    ): SdkShieldedSpendPlan {
        // The running manager only, never ensureStarted(): a plan is no reason to start the SDK.
        val manager = checkNotNull(service.walletManagerOrNull()) { "SDK wallet manager is not running" }
        return manager.shieldedPlanSpend(walletId, kind, amount, account, coreFeePerByte)
    }

    override suspend fun sendShieldedTip(
        walletId: ByteArray,
        tipSource: ShieldedTipSource,
        username: String,
        expectedRecipient: ShieldedTipRecipient,
        amount: Long,
        contactIdentityId: ByteArray?,
        plan: SdkShieldedSpendPlan
    ) {
        // The running manager only, never ensureStarted(): the plan and the review were made on it.
        val manager = checkNotNull(service.walletManagerOrNull()) { "SDK wallet manager is not running" }
        // The plan-bound overload only: the SDK spends exactly the plan's notes for its fee, or
        // refuses with ShieldedPlanChanged with nothing reserved or sent. No memo.
        manager.sendShieldedTip(
            walletId = walletId,
            source = tipSource,
            username = username,
            expectedRecipient = expectedRecipient,
            amount = amount,
            memo = null,
            contactIdentityId = contactIdentityId,
            plan = plan
        )
    }

    override suspend fun ownPlatformAddressOrNull(
        walletId: ByteArray,
        reservedHashes: Set<String>
    ): OwnPlatformAddress? {
        // Never the row Receive advertises (unusedPlatformAddressOrNull): a self-payment must
        // not land on the address shown to payers (checklist 4.15).
        val rows = database().platformAddressDao().observeByWallet(walletId).first()
        return unadvertisedOwnRowOrNull(
            rows,
            isUsed = { it.isUsed },
            isReserved = { isReservedPlatformRow(reservedHashes, it.addressType, it.addressHash) },
            index = { it.addressIndex }
        )?.let { row ->
            OwnPlatformAddress(row.address, Utils.HEX.encode(row.addressHash).takeIf { row.addressType == 0 })
        }
    }

    override suspend fun unusedPlatformAddressOrNull(walletId: ByteArray, reservedHashes: Set<String>): String? {
        val rows = database().platformAddressDao().observeByWallet(walletId).first()
        return advertisedRowOrNull(
            rows,
            isUsed = { it.isUsed },
            isReserved = { isReservedPlatformRow(reservedHashes, it.addressType, it.addressHash) },
            index = { it.addressIndex }
        )?.address
    }

    override suspend fun shield(walletId: ByteArray, amountCredits: Long) =
        manager().shieldedShield(walletId = walletId, amount = amountCredits)

    override suspend fun shieldToRecipient(walletId: ByteArray, recipientRaw43: ByteArray, amountCredits: Long) =
        manager().shieldedShieldToRecipient(
            walletId = walletId,
            recipientRaw43 = recipientRaw43,
            amount = amountCredits
        )

    override suspend fun shieldFromIdentityToRecipient(
        walletId: ByteArray,
        identityId: ByteArray,
        recipientRaw43: ByteArray,
        amountCredits: Long
    ) {
        // The proven post-debit identity balance is not needed: the identity balance
        // reads re-fetch it.
        manager().shieldedShieldFromIdentityToRecipient(
            walletId = walletId,
            identityId = identityId,
            recipientRaw43 = recipientRaw43,
            amount = amountCredits
        )
    }

    override suspend fun shieldFromIdentity(walletId: ByteArray, identityId: ByteArray, amountCredits: Long) {
        // As [shieldFromIdentityToRecipient]: the proven post-debit identity balance is not
        // needed, the identity balance reads re-fetch it. Account 0 (the SDK default), the
        // account [shieldedDefaultAddress] and every other shielded write here use.
        manager().shieldedShieldFromIdentity(
            walletId = walletId,
            identityId = identityId,
            amount = amountCredits
        )
    }

    override suspend fun fundFromAssetLock(
        walletId: ByteArray,
        recipientRaw43: ByteArray,
        amountDuffs: Long
    ) = manager().shieldedFundFromAssetLock(
        walletId = walletId,
        recipientRaw43 = recipientRaw43,
        amountDuffs = amountDuffs
    )

    override suspend fun fundFromAssetLockFromAccount(
        walletId: ByteArray,
        recipientRaw43: ByteArray,
        amountDuffs: Long,
        fundingPath: String
    ): Unit {
        require(fundingPath == "m/9'/5'/4'/0'" || fundingPath == "m/9'/1'/4'/0'") {
            "unsupported CoinJoin funding path: $fundingPath"
        }
        require(amountDuffs > 0) { "CoinJoin shield estimate must be positive" }
        // The ordinary asset-lock API selects BIP44 only. Use the dedicated
        // drain so CoinJoin UTXOs fund the lock without transparent change.
        manager().shieldedFundFromCoinJoinDrain(
            walletId = walletId,
            recipientRaw43 = recipientRaw43,
            coinJoinAccountIndex = 0
        )
    }

    override suspend fun resumeFundFromAssetLock(
        walletId: ByteArray,
        outPointTxid: ByteArray,
        outPointVout: Int,
        recipientRaw43: ByteArray
    ) = manager().shieldedResumeFundFromAssetLock(
        walletId = walletId,
        outPointTxid = outPointTxid,
        outPointVout = outPointVout,
        recipientRaw43 = recipientRaw43
    )

    override suspend fun walletShieldLockAmountsDuffs(walletId: ByteArray): List<Long> =
        database().assetLockDao()
            .observeByWalletAndFundingType(walletId, ASSET_LOCK_FUNDING_TYPE_SHIELDED_TOPUP)
            .first()
            .map { it.amountDuffs }

    override suspend fun walletShieldLocks(walletId: ByteArray): List<PendingWalletShieldLock> {
        val db = database()
        val rows = db.assetLockDao()
            .observeByWalletAndFundingType(walletId, ASSET_LOCK_FUNDING_TYPE_SHIELDED_TOPUP)
            .first()
        val locks = rows.map {
            PendingWalletShieldLock(
                it.outPointHex, it.statusRaw, it.amountDuffs, shieldedRecipientRaw43 = it.shieldedRecipientRaw43
            )
        }
        if (locks.none { it.resumable }) return locks
        // Only resumable locks matter to the CoinJoin drain guard; classify
        // them by whether their transaction spends CoinJoin account-0 TXOs.
        // Best-effort: any failure leaves the funding source unknown (null).
        val coinJoin = try {
            db.accountDao().getByKey(walletId, ACCOUNT_TYPE_TAG_COIN_JOIN, 0).singleOrNull()?.let { account ->
                account.id to db.coreAddressDao().observeByAccount(account.id).first().map { it.address }.toSet()
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        } ?: return locks
        return rows.zip(locks) { row, lock ->
            if (!lock.resumable) return@zip lock
            val funded = try {
                val inputs = Transaction(Constants.NETWORK_PARAMETERS, row.transactionBytes)
                    .inputs.map { it.outpoint.bitcoinSerialize() }
                classifyCoinJoinFunding(inputs, db.txoDao().getByOutpoints(inputs), coinJoin.first, coinJoin.second)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
            }
            lock.copy(coinJoinFunded = funded)
        }
    }

    override suspend fun estimateShieldFeeCredits(): Long =
        // v42int5: fee estimation moved from the ShieldedProver companion to the
        // manager surface (PlatformWalletManager.estimateShieldedFee); FeeKind
        // itself still lives on ShieldedProver.
        manager().estimateShieldedFee(ShieldedProver.FeeKind.TransferOrShield, SHIELD_NUM_ACTIONS)

    private companion object {
        /** On-wire Orchard action count of a single-output Shield bundle. */
        const val SHIELD_NUM_ACTIONS = 2
    }

    override suspend fun transfer(
        walletId: ByteArray,
        recipientRaw43: ByteArray,
        amountCredits: Long,
        memo: String?
    ) = manager().shieldedTransfer(
        walletId = walletId,
        recipientRaw43 = recipientRaw43,
        amount = amountCredits,
        memo = memo
    )

    override suspend fun unshield(walletId: ByteArray, toPlatformAddress: String, amountCredits: Long) =
        manager().shieldedUnshield(
            walletId = walletId,
            toPlatformAddress = toPlatformAddress,
            amount = amountCredits
        )

    override suspend fun withdraw(
        walletId: ByteArray,
        toCoreAddress: String,
        amountCredits: Long,
        coreFeePerByte: Int
    ) = manager().shieldedWithdraw(
        walletId = walletId,
        toCoreAddress = toCoreAddress,
        amount = amountCredits,
        coreFeePerByte = coreFeePerByte
    )

    override suspend fun identityTopUpFromPool(walletId: ByteArray, identityId: ByteArray, amountCredits: Long) =
        manager().shieldedIdentityTopUpFromPool(
            walletId = walletId,
            identityId = identityId,
            amount = amountCredits
        )

    override suspend fun transferFromAccount(
        walletId: ByteArray,
        account: Int,
        recipientRaw43: ByteArray,
        plan: SdkShieldedSpendPlan
    ) = manager().shieldedTransfer(
        walletId = walletId,
        recipientRaw43 = recipientRaw43,
        amount = plan.amount,
        account = account,
        plan = plan
    )

    override suspend fun unshieldFromAccount(
        walletId: ByteArray,
        account: Int,
        toPlatformAddress: String,
        plan: SdkShieldedSpendPlan
    ) = manager().shieldedUnshield(
        walletId = walletId,
        toPlatformAddress = toPlatformAddress,
        amount = plan.amount,
        account = account,
        plan = plan
    )

    override suspend fun withdrawFromAccount(
        walletId: ByteArray,
        account: Int,
        toCoreAddress: String,
        plan: SdkShieldedSpendPlan
    ) = manager().shieldedWithdraw(
        walletId = walletId,
        toCoreAddress = toCoreAddress,
        amount = plan.amount,
        coreFeePerByte = plan.coreFeePerByte,
        account = account,
        plan = plan
    )

    override suspend fun identityTopUpFromAccount(
        walletId: ByteArray,
        account: Int,
        identityId: ByteArray,
        plan: SdkShieldedSpendPlan
    ) = manager().shieldedIdentityTopUpFromPool(
        walletId = walletId,
        identityId = identityId,
        amount = plan.amount,
        account = account,
        plan = plan
    )

    override suspend fun shieldIntoAccount(walletId: ByteArray, account: Int, amountCredits: Long) =
        manager().shieldedShield(walletId = walletId, amount = amountCredits, shieldedAccount = account)

    override suspend fun shieldFromIdentityIntoAccount(
        walletId: ByteArray,
        account: Int,
        identityId: ByteArray,
        amountCredits: Long
    ) {
        // The proven post-debit identity balance is not needed (as [shieldFromIdentity]).
        manager().shieldedShieldFromIdentity(
            walletId = walletId,
            identityId = identityId,
            amount = amountCredits,
            shieldedAccount = account
        )
    }

    override suspend fun estimateSpendFeeCredits(kind: ShieldedFeeKind): Long =
        manager().estimateShieldedFee(
            when (kind) {
                ShieldedFeeKind.TRANSFER -> ShieldedProver.FeeKind.TransferOrShield
                ShieldedFeeKind.UNSHIELD -> ShieldedProver.FeeKind.Unshield
                ShieldedFeeKind.WITHDRAWAL -> ShieldedProver.FeeKind.Withdrawal
                ShieldedFeeKind.IDENTITY_TOP_UP -> ShieldedProver.FeeKind.IdentityTopUpFromPool
            },
            SHIELD_NUM_ACTIONS
        )
}

/**
 * Default [ShieldedBalanceService] implementation. See the interface for
 * the full contract; this class adds the orchestration mechanics:
 *
 * - **Flag gate first**: [DashPayConfig.USE_KOTLIN_SDK_SHIELDED] is
 *   re-read at the top of every entry point; while OFF nothing touches
 *   [ShieldedSource] (verified by unit test — the inertness contract).
 * - **Single-flight + latch**: [ensureShieldedReady] serializes under a
 *   [Mutex] and latches the bound wallet id on success ([readyWalletIdHex]),
 *   so later calls (and the write preflights) are cheap no-ops. A failed
 *   pass leaves the latch empty — the next trigger retries the whole
 *   configure/bind/start sequence, all of which is idempotent SDK-side.
 * - **Never prompts**: the wallet must already be bound by
 *   [SdkWalletBinder]; if it isn't, [ensureShieldedReady] reports false
 *   and writes return [SdkWriteResult.NotBroadcast].
 * - **Write discipline**: one broadcast attempt per call, classified by
 *   [classifyBroadcastFailure] (shared with [SdkDashPayWrites]); local
 *   preflight failures (malformed address, over-long memo, missing
 *   platform address) are [SdkWriteResult.NotBroadcast] by construction.
 *
 * ## The [shieldFromWallet] architecture decision (from SDK sources)
 *
 * "Dash Wallet → Shielded" should ideally have dashj (which owns the
 * synced L1 today) build and broadcast the asset lock, with the SDK only
 * consuming it. The SDK does not support that: **there is no external
 * asset-lock intake** in the Kotlin SDK.
 *
 * - `PlatformWalletManager.shieldedFundFromAssetLock` takes only
 *   `(walletId, recipientRaw43, amountDuffs, fundingAccountIndex,
 *   surplusOutput)` — no transaction bytes, no proof. The FFI doc says
 *   the lock is "built from the wallet balance"
 *   (kotlin-sdk `ffi/FundingNative.kt`, `shieldedFundFromAssetLock`).
 * - Rust-side, `AssetLockFunding::FromWalletBalance` "builds an asset
 *   lock from wallet UTXOs" of the SDK's own key-wallet, and
 *   `FromExistingAssetLock` requires the lock to "already be tracked by
 *   the AssetLockManager" (rs-platform-wallet
 *   `wallet/asset_lock/orchestration.rs`, `AssetLockFunding`). The lock
 *   is broadcast via `SpvBroadcaster` over the SDK's OWN SPV peers
 *   (rs-platform-wallet `manager/wallet_lifecycle.rs` / `broadcaster.rs`).
 * - The only external-transaction entry (`asset_lock_manager_recover`,
 *   rs-platform-wallet-ffi `asset_lock/sync.rs`) is NOT exposed through
 *   the unified JNI the Kotlin SDK uses.
 *
 * So [shieldFromWallet] runs the SDK's own pipeline and is hard-gated on
 * the SDK engine's live sync progress ([L1ShadowSyncService.progress]):
 * the SDK SPV must have its filter scan caught up to the chain tip (see
 * [evaluateWalletFundingGate] — the gate runs on SDK-only preconditions;
 * the old dashj-parity requirement is retired because the frozen held
 * wallet makes parity permanently unsatisfiable and the SDK's SYNCED flag
 * is unreachable for a live shadow) before the SDK is allowed to spend the
 * (shared-seed) L1 funds. The lock pays to
 * the SDK's own `AssetLockShieldedAddressTopUp` DIP-9 family and is
 * claimed by the same Rust wallet that derived it, so no dashj↔SDK
 * lock-key derivation parity is required; the UTXO/balance parity that
 * IS required is exactly what the gate measures. Stage-(b) recovery
 * state lives in the SDK's own Room `asset_locks` table (written before
 * broadcast Rust-side) rather than a parallel app-side record — one
 * source of truth for [resumePendingWalletShields].
 */
@Singleton
class ShieldedBalanceServiceImpl internal constructor(
    private val source: ShieldedSource,
    private val dashPayConfig: DashPayConfig,
    private val shieldedDbPath: () -> String,
    private val displayHrp: () -> String,
    /**
     * The SDK engine's live sync-progress snapshot — the [shieldFromWallet]
     * funding-gate evidence (see [evaluateWalletFundingGate]: the gate runs
     * on SDK-only preconditions, not dashj parity). Prod wires
     * [L1ShadowSyncService.progress]; the default ([ShadowSyncProgress.IDLE])
     * keeps the gate CLOSED (funds-safe) for constructions that don't
     * provide it.
     */
    private val l1Progress: () -> ShadowSyncProgress = { ShadowSyncProgress.IDLE },
    /**
     * Live SDK sync-progress feed, for [observeWalletShieldingAvailable].
     * Prod wires [L1ShadowSyncService.progress]; the default keeps the
     * observed gate CLOSED (funds-safe) for constructions that don't
     * provide it. Distinct from [l1Progress] (the one-shot snapshot the
     * write preflight reads) — the UI re-derives the gate on each emission.
     */
    private val l1ProgressFlow: () -> Flow<ShadowSyncProgress> = { flowOf(ShadowSyncProgress.IDLE) },
    /**
     * Ensure the SDK's SPV is running before a [shieldFromWallet]
     * broadcast. In this interim architecture the SDK builds and
     * broadcasts the L1 asset lock through its OWN SPV peers, and that SPV
     * runs only as [L1ShadowSyncService]'s shadow sync — which lifecycle
     * teardown and the recovery paths stop/restart. The funding gate
     * proves the shadow was SYNCED at the last probe, but the SPV can be
     * stopped between that probe and the broadcast (the live
     * "SPV client not started" failure), so the shield calls this
     * immediately before spending. Prod wires
     * [L1ShadowSyncService.ensureSpvRunning] (starts the SPV if the
     * L1-shadow flag is on and it isn't already running, without a reset);
     * the default `{ true }` keeps host-JVM tests decoupled. Returns false
     * when the SPV cannot be brought up → the shield is a clean,
     * retryable [SdkWriteResult.NotBroadcast]. Post-cutover the SDK SPV is
     * the real wallet engine and always running, so this coupling
     * disappears (SDK issue #4065 — no external asset-lock intake).
     */
    private val ensureL1SpvRunning: suspend () -> Boolean = { true },
    /**
     * Arms the L1-shadow parity grace before the asset-lock self-spend.
     * The SDK does not yet debit spent multi-account inputs at broadcast
     * time (PR #4074 follow-up), so its balance view reads inflated until
     * the spend confirms — without the grace the parity decider mistakes
     * that window for corruption and hard-resets the shadow state (seen
     * live: a clean 0.2 shield triggering a full rescan). Prod wires
     * [L1ShadowSyncService.noteSelfSpendBroadcast], the same marker the
     * SDK L1 send path arms. Armed BEFORE the attempt: a NotBroadcast
     * leaves a harmless grace, a broadcast without one risks the reset.
     */
    private val noteSelfSpendBroadcast: () -> Unit = {},
    /** [coinJoinOutputsAppLocked] for the CoinJoin shield drain; default `true` (fail closed). */
    private val hasAppLockedCoinJoinOutputs: () -> Boolean = { true },
    /** The seam side of [outputsAppLocked]: SDK-only locks [hasAppLockedCoinJoinOutputs] cannot see. */
    private val seamOutputLockRegistry: SeamOutputLockRegistry = SeamOutputLockRegistry(),
    /**
     * Scope for the post-[ensureShieldedReady] pending-shield retry sweep
     * ([resumePendingWalletShields]); null (tests' default) disables the
     * automatic trigger — the method itself stays callable.
     */
    private val sweepScope: CoroutineScope? = null,
    /**
     * How long [stop] waits for [lock] before tearing the Kotlin side down
     * without it — see [stop] for the 2026-09-22 field case. Injectable so a
     * test can exercise the bound without waiting the production five seconds.
     */
    private val stopLockTimeoutMs: Long = STOP_LOCK_TIMEOUT_MS,
    /**
     * How long [stopNativeLoop] waits for a forced pass to return after a native stop before
     * stopping again; see [stopNativeLoop]. Injectable so a test can run the rounds quickly.
     */
    private val forcedSyncDrainSliceMs: Long = FORCED_SYNC_DRAIN_SLICE_MS,
    /**
     * Test seam: runs inside the bring-up, holding [lock], after ready is
     * published and verified — the window where the thread can stall (a slow
     * log write) with no generation check left. No-op in production.
     */
    private val afterReadyCommitted: suspend () -> Unit = {},
    /**
     * Test seam: runs in [stop]'s fallback right after its final generation
     * bump, before the Kotlin teardown — the pause in which a newer bring-up
     * can publish. No-op in production.
     */
    private val afterStopFallbackBump: suspend () -> Unit = {},
    /**
     * True while an uncertain BIP70 payment's inputs are exposed to the engine's coin selection
     * ([de.schildbach.wallet.payments.PendingPaymentFundingGate]); a shield from the wallet (a fresh
     * asset-lock build) is then refused with [L1_PENDING_PAYMENT_UNPROTECTED_REASON].
     * [resumeFundFromAssetLock] re-consumes a tracked lock and is never asked. Default false keeps
     * the host-JVM tests inert.
     */
    private val freshFundingBlocked: suspend () -> Boolean = { false },
    /**
     * The process-wide wipe barrier, shared with a resubmission's reactivation; see
     * [de.schildbach.wallet.payments.FundingSelectionLock]. No default: a private instance is one
     * no wipe ever raises.
     */
    private val fundingSelection: de.schildbach.wallet.payments.FundingSelectionLock,
    /**
     * Wall clock (Unix millis) for spend start times. Injectable for tests.
     */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Test seam: runs in [onShieldedPassCompleted] right after the note store
     * was read, before the readiness-coverage decision — where a stopped
     * session's collector can still be running. No-op in production.
     */
    private val afterCoverageRead: suspend () -> Unit = {},
    /**
     * The Core → Platform funding store ([ExternalSendServiceImpl]'s, over the same
     * [DashPayConfig] keys): its pending addresses are never advertised nor picked for a
     * self-payment ([reservedPlatformAddressHashes]).
     */
    private val platformFundingStore: PlatformFundingStore = DashPayConfigPlatformFundingStore(dashPayConfig),
    /**
     * MONOTONIC clock (millis) for the freshness watchdog ([ShieldedSyncFreshnessPolicy]);
     * prod wires `SystemClock.elapsedRealtime`. Distinct from [clock], the wall clock for
     * spend rows. The host default is `System.nanoTime`, also monotonic.
     */
    private val elapsedRealtime: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * Whether the app is visible; the freshness watchdog runs only while it is. Prod wires
     * [AppForegroundMonitor.isForeground] (also the default, which stays false on the host
     * JVM, so existing tests never see a forced pass).
     */
    private val foreground: () -> StateFlow<Boolean> = { AppForegroundMonitor.isForeground },
    /** [ShieldedSyncFreshnessPolicy.WATCHDOG_INTERVAL_MS]; injectable so a test need not wait 15 s. */
    private val watchdogIntervalMs: Long = ShieldedSyncFreshnessPolicy.WATCHDOG_INTERVAL_MS,
    /** The display hold's fixed window ([DISPLAY_HOLD_WINDOW_MS]); injectable for tests. */
    private val displayHoldWindowMs: Long = DISPLAY_HOLD_WINDOW_MS,
    /** The display's pass-result grace ([PASS_RESULT_GRACE_MS]); injectable for tests. */
    private val passResultGraceMs: Long = PASS_RESULT_GRACE_MS,
    /** The display collector's retry delay after a store read error; injectable for tests. */
    private val displayReadRetryDelayMs: (Long) -> Long = ::readRetryDelayMs,
    /**
     * A shielded write that moves credits to or from a Platform address was submitted (or may
     * have been): prod wires [PlatformAddressSyncService.schedulePlatformResync]. No-op default.
     */
    private val onPlatformBalanceChanged: () -> Unit = {},
    /**
     * Decodes a withdrawal's destination Core script to its address on the
     * active network (null = undecodable). The default decodes nothing, which
     * makes every such lookup [CounterpartyOwnership.UNKNOWN] — fail closed.
     * Prod reads [Constants.NETWORK_PARAMETERS] lazily, on each call.
     */
    private val coreScriptToAddress: (ByteArray) -> String? = { null },
    /**
     * The user's registered identity id (base58), null when there is none; the flow throws
     * while the identity record is unreadable. The stored id alone, not the creation state or
     * the username: see [observeOwnRegisteredIdentityId]. Prod reads
     * [de.schildbach.wallet.database.entity.BlockchainIdentityConfig]. The default (no identity)
     * keeps constructions that do not exercise [observeIdentityShieldedBalance] inert.
     */
    private val ownIdentityId: () -> Flow<String?> = { flowOf(null) },
    /** Delay before re-reading a busy Identity Shielded balance; injectable for tests. */
    private val identityBalanceBusyRetryMs: Long = IDENTITY_BALANCE_BUSY_RETRY_MS,
    /** [observeIdentityShieldedBalance]'s retry delay after a failed read; injectable for tests. */
    private val identityBalanceRetryDelayMs: (Long) -> Long = ::readRetryDelayMs,
    /**
     * Where [sendShieldedTip] records whom a tip pays before sending it (MO-1248). Prod wires the
     * app database ([de.schildbach.wallet.database.dao.ShieldedHistoryMetaDao]); the default
     * records nothing, for constructions that do not exercise the tip.
     */
    private val tipRecipients: ShieldedTipRecipientRecorder = ShieldedTipRecipientRecorder.NONE
) : ShieldedBalanceService {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        sdkService: DashSdkService,
        dashPayConfig: DashPayConfig,
        l1ShadowSyncService: L1ShadowSyncService,
        applicationScope: CoroutineScope,
        walletData: de.schildbach.wallet.data.WalletData,
        seamOutputLockRegistry: SeamOutputLockRegistry,
        fundingGate: de.schildbach.wallet.payments.PendingPaymentFundingGate,
        platformAddressSyncService: dagger.Lazy<PlatformAddressSyncService>,
        identityConfig: dagger.Lazy<de.schildbach.wallet.database.entity.BlockchainIdentityConfig>,
        shieldedHistoryMetaDao: de.schildbach.wallet.database.dao.ShieldedHistoryMetaDao
    ) : this(
        source = DashSdkShieldedSource(sdkService),
        dashPayConfig = dashPayConfig,
        // Lazy: Constants/native untouched at construction (the service
        // must stay inert until a flag-gated call). Path mirrors the SDK
        // example app's ShieldedService.dbPath naming, rooted in filesDir.
        shieldedDbPath = {
            val network = toSdkNetwork(Constants.NETWORK_PARAMETERS)
            File(context.filesDir, "shielded_tree_${network.networkName}.sqlite").absolutePath
        },
        displayHrp = { shieldedHrp(toSdkNetwork(Constants.NETWORK_PARAMETERS)) },
        l1Progress = { l1ShadowSyncService.progress.value },
        l1ProgressFlow = { l1ShadowSyncService.progress },
        ensureL1SpvRunning = { l1ShadowSyncService.ensureSpvRunning() },
        noteSelfSpendBroadcast = { l1ShadowSyncService.noteSelfSpendBroadcast() },
        hasAppLockedCoinJoinOutputs = {
            @Suppress("DEPRECATION")
            coinJoinOutputsAppLocked(walletData.wallet)
        },
        seamOutputLockRegistry = seamOutputLockRegistry,
        sweepScope = applicationScope,
        freshFundingBlocked = { fundingGate.isFreshFundingBlocked() },
        fundingSelection = fundingGate.selectionLock,
        elapsedRealtime = SystemClock::elapsedRealtime,
        onPlatformBalanceChanged = { platformAddressSyncService.get().schedulePlatformResync() },
        coreScriptToAddress = { script -> decodeCoreScriptAddress(script, Constants.NETWORK_PARAMETERS) },
        ownIdentityId = { identityConfig.get().observeOwnRegisteredIdentityId() },
        tipRecipients = object : ShieldedTipRecipientRecorder {
            override suspend fun record(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) =
                shieldedHistoryMetaDao.recordTipRecipient(recipient)

            override suspend fun refresh(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) =
                shieldedHistoryMetaDao.refreshTipRecipient(recipient)

            override suspend fun forget(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) =
                shieldedHistoryMetaDao.deleteTipRecipient(recipient.addressHex, recipient.identityId)
        }
    )

    /**
     * Every pass result each session's settlement collector sees, re-published for readers
     * that outlive a session ([identityShieldedBalanceReads]). A direct
     * [ShieldedSource.shieldedSyncResults] subscription binds to the manager current when it
     * starts, and a manager replaced under the same wallet id (ready A -> null -> A can
     * conflate in [readyWalletIdHex]) would leave it listening to the closed one; the
     * settlement collector is started fresh for every bring-up. No replay: a reader only
     * needs "a pass happened" from now on, so the oldest is dropped rather than blocking
     * settlement.
     */
    private val passResults = MutableSharedFlow<ShieldedPassResult>(
        replay = 0,
        extraBufferCapacity = PASS_RESULTS_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Serializes [ensureShieldedReady]/[stop] — the single-flight guarantee. */
    private val lock = Mutex()

    /**
     * Bumped by every [stop]. A bring-up samples it before its native calls
     * and, on return, treats a changed value as "a stop happened while I was
     * away": it must not start the sync loop or report ready over a teardown
     * that already ran. The native bind cannot observe coroutine cancellation
     * (2026-09-22: it sat inside the SDK for an hour), so this is the only
     * signal that can reach it.
     */
    private val stopGeneration = AtomicInteger(0)

    /**
     * The generation of the bring-up that started or adopted the running
     * native sync loop, or [NO_GENERATION] when none is running. Set BEFORE
     * the native start; cleared by [stopNativeLoop]. Lets a later [stop] stop
     * a loop even when the ready latch was never published or already cleared,
     * and lets an owed stop tell an older runtime from a newer one.
     */
    private val loopOwnerGeneration = AtomicInteger(NO_GENERATION)

    /** The generation of the bring-up that published the ready latch, or [NO_GENERATION]. */
    private val readyGeneration = AtomicInteger(NO_GENERATION)

    /**
     * Makes "publish ready" and "tear ready down" atomic with respect to each
     * other, so a teardown can decide from [readyGeneration] whether the latch
     * it would clear belongs to a runtime older than its stop (review,
     * 2026-09-28): a fallback that paused after its final bump must not clear
     * the latch of a bring-up that sampled after that bump and published
     * meanwhile. Held only for field writes — never across a suspension.
     */
    private val readyMonitor = Any()

    /**
     * A [stop] fallback tore the Kotlin side down without the lock and could
     * not stop the native loop: every runtime from a generation BELOW this
     * value still owes its stop, and the next lock holder pays it (see
     * [stop]). [NO_GENERATION] when nothing is owed. A value, not a flag
     * (review, 2026-09-28): a flag could not tell the runtime the stop meant
     * from a newer bring-up that sampled after it, so paying it could tear
     * down a legitimate runtime while that bring-up reported ready.
     */
    private val nativeStopOwedThrough = AtomicInteger(NO_GENERATION)

    /**
     * Ready latch AND the flows' switchboard: the bound SDK wallet id
     * (lowercase hex) once a bring-up pass succeeded, null otherwise.
     */
    private val readyWalletIdHex = MutableStateFlow<String?>(null)

    /**
     * Live sync status for UI (see [ShieldedSyncStatus]). Driven by
     * [startSyncStatusPolling] once ready; stays [ShieldedSyncStatus.NOT_READY]
     * while the flag is off (nothing starts the poller).
     */
    private val _shieldedSyncStatus = MutableStateFlow(ShieldedSyncStatus.NOT_READY)
    override val shieldedSyncStatus: StateFlow<ShieldedSyncStatus> = _shieldedSyncStatus.asStateFlow()

    /**
     * The only writer of [_shieldedSyncStatus]; callers hold [readyMonitor].
     * Logs transitions only (the poller republishes the same value every
     * tick), so a report shows whether the pool was SYNCING or READY.
     */
    private fun publishSyncStatus(status: ShieldedSyncStatus) {
        val previous = _shieldedSyncStatus.value
        if (previous == status) return
        _shieldedSyncStatus.value = status
        log.info("shielded sync status: {} -> {}", previous, status)
    }

    /**
     * "A local spend is reconciling" latch: set by [beginLocalSpend] (before the
     * SDK spend call, together with the durable reconcile marker), cleared once
     * [onShieldedPassCompleted] sees the reconciliation settle. It gates
     * PERSISTENCE ([startBalancePersistence] never caches a pre- or mid-spend
     * balance) and arms the display hold ([decideShieldedDisplay]); it no longer
     * turns display surfaces into "Syncing…". In-memory only: a new process
     * restores it from the durable marker in [startSyncStatusPolling].
     */
    private val _spendReconciling = MutableStateFlow(false)

    override val shieldedSpendReconciling: StateFlow<Boolean> = _spendReconciling.asStateFlow()

    /** True while a local spend's SDK call is running ([spendsInFlight] > 0); the hold window waits for it. */
    private val _localSpendInFlight = MutableStateFlow(false)

    /**
     * What [observeDisplayedShieldedBalance] shows, published only by this
     * runtime's [runDisplayHold] collector; null while no collector has published
     * (not ready, torn down, no [sweepScope], or before the collector's first
     * reading), when the raw store passes through unless a local spend is
     * reconciling.
     */
    private val _displayState = MutableStateFlow<ShieldedDisplayState?>(null)

    private val _shieldedBalanceHeld = MutableStateFlow(false)
    override val shieldedBalanceHeld: StateFlow<Boolean> = _shieldedBalanceHeld.asStateFlow()

    /**
     * Background pending-shield completions — see [walletShieldResumed].
     * Buffered so the sweep never suspends on a slow/absent collector.
     */
    private val _walletShieldResumed = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    override val walletShieldResumed: SharedFlow<Int> = _walletShieldResumed.asSharedFlow()

    /** The sync-status poll loop (see [startSyncStatusPolling]); null until ready. */
    private var syncStatusJob: Job? = null

    /** The last-known-balance persistence collector (see [startBalancePersistence]); null until ready. */
    private var balancePersistJob: Job? = null

    /**
     * The pending wallet-shield sweep [ensureShieldedReady] launched, so a
     * teardown can cancel it (review, 2026-09-28): a sweep that read the latch
     * just before a stop must not go on to resume a shield after that stop.
     * Like the two jobs above, written and cancelled only under [readyMonitor].
     */
    private var sweepJob: Job? = null

    /** The foreground freshness watchdog ([startFreshnessWatchdog]); written and cancelled only under [readyMonitor]. */
    private var freshnessJob: Job? = null

    /**
     * [elapsedRealtime] of the bound runtime's last SUCCEEDED (not skipped) pass, or null
     * before its first — the watchdog's baseline. Written under [readyMonitor] by the
     * current session's collector only; reset by [tearDownReadyState].
     */
    @Volatile
    private var lastFullScanAtMs: Long? = null

    /** A watchdog-forced pass is running ([ShieldedSyncFreshnessPolicy]'s refreshInFlight). */
    private val freshnessRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Forced passes ([forcedShieldedSync]) that were admitted for a published runtime and
     * whose `syncShieldedNow()` has not returned yet. Incremented only under [readyMonitor]
     * while that runtime is current, so once [tearDownReadyState] has run the count can only
     * fall; [stopNativeLoop] does not return while it is above zero (bounded).
     */
    private val forcedSyncsInFlight = MutableStateFlow(0)

    override suspend fun lastKnownShieldedBalance(): Dash? = try {
        dashPayConfig.getLastShieldedBalanceDuffs()?.let { Dash(it) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("failed to read the last-known shielded balance; treating as absent", t)
        null
    }

    override suspend fun ensureShieldedReady(): Boolean {
        if (!isEnabled()) return false
        val readyGen = bringUpCommittedGeneration() ?: return false
        // The collectors and the sweep start under [readyMonitor], and only
        // while the runtime this pass committed is still the published one
        // (review, 2026-09-28). This runs after the lock is released, so a
        // stop can land in between; teardown takes the same monitor, so it
        // either runs first (the generations differ and nothing starts) or
        // after (and cancels what started here).
        return synchronized(readyMonitor) {
            if (!startObserversLocked(readyGen)) return@synchronized false
            // Staged-retry hook: finish any interrupted shieldFromWallet
            // (stage (b) after the L1 lock broadcast) in the background.
            // Cheap when nothing is pending (one Room query); serialized
            // with new wallet-shield writes by [walletShieldMutex]. One at a
            // time: a sweep still running covers this trigger too.
            if (sweepJob?.isActive != true) {
                sweepJob = sweepScope?.launch {
                    runCatching { resumePendingWalletShieldsInner() }
                        .onFailure {
                            if (it is CancellationException) throw it
                            log.warn("pending wallet-shield sweep failed; will retry on the next trigger", it)
                        }
                }
            }
            true
        }
    }

    /**
     * The internal callers' readiness (shieldFromWallet, the pending-shield
     * resumes): no sweep, but the same observers as [ensureShieldedReady]. A
     * runtime these bring up — after a stop, or after a wallet switch they
     * detected first — would otherwise publish ready with no status poller or
     * balance persistence until a screen asked.
     */
    private suspend fun ensureShieldedReadyInner(): Boolean {
        val readyGen = bringUpCommittedGeneration() ?: return false
        return synchronized(readyMonitor) { startObserversLocked(readyGen) }
    }

    /**
     * Starts (or keeps) the observers of the runtime committed at [readyGen],
     * only while it is still the published one; the caller holds
     * [readyMonitor], which teardown takes too. Returns false when it is not.
     */
    private fun startObserversLocked(readyGen: Int): Boolean {
        if (readyWalletIdHex.value == null || readyGeneration.get() != readyGen) return false
        // Begin (or keep) polling the SDK's pass-in-flight signal so the
        // UI can distinguish "still syncing" from a real zero balance.
        startSyncStatusPolling()
        // Persist the balance whenever it is trustworthy (READY) so the
        // last-known amount survives process death and the More card can
        // render it instantly on the next open (see [startBalancePersistence]).
        startBalancePersistence()
        // Force a pass when the last full scan is old while the app is
        // visible (the iOS freshness watchdog). The display hold (the iOS
        // hold rule) starts inside the status poller, after its restore.
        startFreshnessWatchdog()
        return true
    }

    /**
     * The bring-up under [lock]. Returns the generation of the runtime it
     * committed (its own, or the one already published), or null when it did
     * not commit or a stop superseded it.
     */
    private suspend fun bringUpCommittedGeneration(): Int? {
        try {
            lock.lock()
        } catch (c: CancellationException) {
            // Cancelled while queued, possibly AFTER the lock was already
            // handed to us (review, 2026-09-28): Mutex's prompt-cancellation
            // path then releases it itself, skipping [releaseLock], and a
            // debt the previous holder could not pay (its tryLock lost to
            // the handoff) would sit unpaid with the lock free. Pay it here.
            handOffOwedNativeStop()
            throw c
        }
        // The fence against a stop() that timed out on [lock] and tore the
        // Kotlin side down without us (review, 2026-09-23): the generation is
        // sampled FIRST, the moment the lock is ours — before the owed-stop
        // drain below, whose native stop can suspend while another stop times
        // out (review, 2026-09-28), and before hasShieldedSupport() and
        // boundWalletIdOrNull(), which can bootstrap the SDK. A stop landing
        // in any of those intervals must not be absorbed by a later snapshot.
        // It is re-checked after EVERY native step, so no path can publish
        // ready, start the collectors or the pending-shield sweep over a
        // teardown.
        var generation = stopGeneration.get()
        val committed = try {
            // A stop() that timed out while someone else held the lock may
            // have left an older runtime's native stop owed; pay it before
            // anything new starts.
            drainOwedNativeStopLocked()
            val current = endRuntimeOnAnotherWalletLocked(generation)
            if (current != null) {
                generation = current
                if (bringUpLocked(generation)) readyGeneration.get() else null
            } else {
                null
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("shielded bring-up failed; will retry on the next trigger", t)
            null
        } finally {
            releaseLock()
        }
        // A stop that landed after the last check inside bringUpLocked() has
        // been paid by releaseLock() (or will be by whoever holds the lock
        // next); either way this pass is not the runtime any more, so the
        // caller must not start the collectors or the sweep.
        return committed?.takeIf { stopGeneration.get() == generation }
    }

    /**
     * Ready means ready on the wallet the app is bound to NOW. A wallet that
     * replaced the previous one without a reset (MO-975: a stale onboarding
     * screen's Create) is bound by SdkWalletBinder, which removes the old SDK
     * wallet but never stops this runtime: it stayed latched on the removed
     * wallet, so every shielded call, the invite claim included, asked the new
     * wallet for a sub-wallet it never got.
     *
     * Any other binding — a different wallet, or none known (mid-replacement
     * both SDK wallets exist until the orphan is pruned, and pruning is
     * best-effort) — ends the runtime as a stop() does, inside this bring-up so
     * the same pass brings it up again on the bound wallet: a new generation
     * first, so the old session's collectors and poller (fenced on the
     * published generation) can never publish into the next one; then the
     * published state is withdrawn and the native loop stopped. A stop that
     * fails keeps its ownership at the now-older generation, which
     * [retryFailedNativeStopLocked] retries before any loop starts.
     *
     * The caller holds [lock] and sampled [generation] under it. Returns the
     * generation the bring-up continues under ([generation] when nothing
     * changed), or null when a stop() landed since the sample: the generation
     * moves by compare-and-set, so that stop is never absorbed.
     */
    private suspend fun endRuntimeOnAnotherWalletLocked(generation: Int): Int? {
        val readyHex = readyWalletIdHex.value ?: return generation
        // A binding that cannot be read is unknown, not unchanged: the old
        // runtime must not go on publishing READY and its balance.
        val boundHex = try {
            source.boundWalletIdOrNull()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("could not read the SDK wallet binding; treating it as unknown", t)
            null
        }
        if (boundHex != null && boundHex.equals(readyHex, ignoreCase = true)) return generation
        if (!stopGeneration.compareAndSet(generation, generation + 1)) return null
        log.warn(
            "shielded runtime is on SDK wallet {}… but the app wallet is bound to {} — restarting it",
            readyHex.take(8),
            boundHex?.let { "${it.take(8)}…" } ?: "no single SDK wallet"
        )
        tearDownReadyState()
        stopNativeLoop()
        return generation + 1
    }

    /** The bring-up proper; the caller holds [lock] and sampled [generation] under it. */
    private suspend fun bringUpLocked(generation: Int): Boolean {
        if (readyWalletIdHex.value != null) return true
        fun superseded() = stopGeneration.get() != generation

        if (!source.hasShieldedSupport()) {
            log.info("shielded runtime unavailable: native build has no shielded support")
            return false
        }
        val walletIdHex = source.boundWalletIdOrNull()
        if (walletIdHex == null) {
            log.info("shielded runtime not started: app wallet not bound to the SDK yet")
            return false
        }
        val walletId = walletIdFromHex(walletIdHex)
        if (walletId == null) {
            log.warn("shielded runtime not started: malformed SDK wallet id")
            return false
        }
        if (superseded()) {
            log.info("shielded bring-up abandoned before the bind: a stop() arrived while the SDK was starting")
            return false
        }
        if (!retryFailedNativeStopLocked(generation)) return false
        // The retry suspends in the native stop (up to the SDK's quiesce
        // budget), long enough for a stop() to time out on the lock and tear
        // the Kotlin side down (pre-review, 2026-10-27). Whether the retry
        // succeeded or not, nothing is left running for this pass to own:
        // a success cleared the stale ownership, and a failure returned above
        // with it retained for the next stop/bring-up (and for the owed-stop
        // drain on release, which stops only owners older than the debt). So
        // declining here needs no cleanup — but going on would enter the
        // native bind, which can park indefinitely (plan §37.2), after the
        // teardown it was abandoned by.
        if (superseded()) {
            log.info("shielded bring-up abandoned after retrying the failed stop: a stop() arrived meanwhile")
            return false
        }

        source.configureShielded(shieldedDbPath())
        // configureShielded() suspends in a native call too; the bind after
        // it is the step that can park, so the fence runs before it.
        if (superseded()) {
            log.info("shielded bring-up abandoned before the bind: a stop() arrived during the native configure")
            return false
        }
        source.bindShielded(walletId, listOf(DEFAULT_SHIELDED_ACCOUNT))
        if (superseded()) {
            log.warn(
                "shielded bring-up returned from the native bind after a stop() had abandoned " +
                    "it — not starting the sync loop or reporting ready; the next trigger binds afresh"
            )
            return false
        }
        // From here on a native loop is running (found or started), and
        // stopping it is owed by whoever tears down — including a stop()
        // whose fallback cannot reach it (see [loopOwnerGeneration]). Marked
        // BEFORE the start, so a fallback during the start knows too.
        if (source.isShieldedSyncRunning()) {
            loopOwnerGeneration.set(generation)
        } else if (!superseded()) {
            loopOwnerGeneration.set(generation)
            source.startShieldedSync()
        }
        if (superseded()) {
            // A stop() timed out while we were inside a native step
            // and could not reach the loop; whether we just started it
            // or found it running, the stop's intent is "runtime down".
            log.warn(
                "shielded bring-up superseded by a stop() around the sync-loop start — stopping " +
                    "the loop and not reporting ready"
            )
            stopNativeLoop()
            return false
        }
        // Best-effort: start building the Halo 2 proving key now so
        // the first spend doesn't pay the ~30s warm-up on top of its
        // own proof. Idempotent; runs on a background thread SDK-side.
        runCatching { source.warmUpProver() }
            .onFailure {
                if (it is CancellationException) throw it
                log.warn("shielded prover warm-up failed (spends will build it lazily)", it)
            }
        // warmUpProver() suspends too (review, 2026-09-27): a stop() that
        // times out on the lock while it is outstanding has already torn
        // the Kotlin side down, so the fence runs once more before
        // anything is published.
        if (superseded()) {
            log.warn(
                "shielded bring-up superseded by a stop() during the prover warm-up — stopping " +
                    "the loop and not reporting ready"
            )
            stopNativeLoop()
            return false
        }

        // Publish, THEN verify. stop()'s fallback bumps the generation
        // before it clears the latch, and runs on another thread without
        // the lock. If its bump lands after the check above, either this
        // verify sees it, or its clear lands after this publish and
        // removes it. Past this verify the thread can still stall (a slow
        // log write) with no check left; that window is covered by the
        // owed-stop handoff in [releaseLock], not by more checks.
        synchronized(readyMonitor) {
            readyGeneration.set(generation)
            readyWalletIdHex.value = walletIdHex
        }
        if (superseded()) {
            synchronized(readyMonitor) {
                if (readyGeneration.get() == generation) {
                    readyWalletIdHex.value = null
                    readyGeneration.set(NO_GENERATION)
                }
            }
            log.warn(
                "shielded bring-up superseded by a stop() as it published ready — withdrawing " +
                    "it and stopping the loop"
            )
            stopNativeLoop()
            return false
        }
        afterReadyCommitted()
        log.info(
            "shielded runtime ready on SDK wallet {}… (account {}, sync loop running)",
            walletIdHex.take(8), DEFAULT_SHIELDED_ACCOUNT
        )
        return true
    }

    /**
     * Tear the runtime down. Bounded: waits at most [stopLockTimeoutMs] for
     * [lock], because the holder may be a bring-up parked inside a native SDK
     * call that nothing can interrupt.
     *
     * 2026-09-22 (Andrei, SM-A536B, `12000017`): a blockchain reset cleared the
     * ready latch, the next start's bring-up entered `bindShielded`, and the
     * SDK parked that bind behind a resumed wallet shield waiting indefinitely
     * for a ChainLock (plan §37). When the idle detector then stopped the
     * service, this method waited on the lock forever, the service's
     * `onDestroy` never finished, every later start refused itself as a
     * "deadlock in onDestroy", and the engine stayed off for four hours. With
     * the bound, the Kotlin side is torn down regardless; [stopGeneration]
     * makes the abandoned bring-up inert when the SDK finally returns it.
     *
     * The native loop cannot be stopped from the fallback: the holder may be
     * anywhere, including past its last generation check with the loop
     * already running (review, 2026-09-27). So the fallback records the stop
     * as owed ([nativeStopOwedThrough]) and hands it to the lock: whoever releases
     * or next takes [lock] pays it. Both sides set-then-check — the fallback
     * sets the debt and then tries the lock; a holder unlocks and then checks
     * the debt — so one of them always sees the other. The debt carries the
     * stop's final generation, and paying it stops only a runtime from an
     * older generation: a bring-up that sampled after this stop is newer than
     * it and is left running.
     */
    override suspend fun stop() {
        // Before the lock: a bring-up holding it right now must see the bump
        // when it returns.
        stopGeneration.incrementAndGet()
        val acquired = tryLockWithin(stopLockTimeoutMs)
        if (!acquired) {
            // Bump AGAIN, after giving up (review, 2026-09-24): a second
            // bring-up queued on the lock can take it during the poll above —
            // a queued lock() waiter wins the handoff over our tryLock — and
            // snapshot the generation the first bump already produced. If it
            // then outlasts this timeout, only a snapshot older than the
            // CURRENT generation makes it decline, so the current generation
            // must move once more before we tear down.
            val owedThrough = stopGeneration.incrementAndGet()
            afterStopFallbackBump()
            log.warn(
                "shielded stop: a bring-up has held the lock for over {}s and is inside a call that " +
                    "cannot be cancelled — tearing the Kotlin side down without it; stopping the native " +
                    "loop is left to whoever releases or next takes the lock (plan §37)",
                stopLockTimeoutMs / 1000
            )
            // Only a runtime OLDER than this stop: a bring-up that sampled
            // after the bump above is newer than the stop and keeps its latch
            // (its loop is likewise spared by the owed-stop drain).
            tearDownReadyStateOlderThan(owedThrough)
            nativeStopOwedThrough.accumulateAndGet(owedThrough) { a, b -> maxOf(a, b) }
            handOffOwedNativeStop()
            return
        }
        try {
            drainOwedNativeStopLocked()
            if (readyWalletIdHex.value == null && loopOwnerGeneration.get() == NO_GENERATION) return
            tearDownReadyState()
            stopNativeLoop()
        } finally {
            releaseLock()
        }
    }

    /** Unlock [lock], then pay any native stop a timed-out [stop] left owed meanwhile. */
    private suspend fun releaseLock() {
        lock.unlock()
        handOffOwedNativeStop()
    }

    /**
     * The check half of the owed-stop handshake (see [stop]): while a stop is
     * owed and the lock is free, take it and pay. Loops because a fallback can
     * record a new debt while we pay and then fail its own tryLock against us.
     * Never waits for the lock: if someone holds it, their release pays.
     * Non-cancellable so a cancelled holder still settles before it leaves.
     */
    private suspend fun handOffOwedNativeStop() = withContext(NonCancellable) {
        while (nativeStopOwedThrough.get() != NO_GENERATION && lock.tryLock()) {
            try {
                drainOwedNativeStopLocked()
            } finally {
                lock.unlock()
            }
        }
    }

    /**
     * Pay an owed stop against every runtime older than it; the caller holds [lock].
     *
     * Cancellation-safe for every entry point (review, 2026-09-28): the bring-up
     * calls this from its caller's context (a view-model scope, say), and a
     * cancellation there must not drop the debt with the loop still running.
     * The native stop runs non-cancellably ([stopNativeLoop]), and the debt is
     * cleared only after the attempt, by compare-and-set, so a newer debt
     * recorded meanwhile survives for the next holder.
     */
    private suspend fun drainOwedNativeStopLocked() {
        val owedThrough = nativeStopOwedThrough.get()
        if (owedThrough == NO_GENERATION) return
        tearDownReadyStateOlderThan(owedThrough)
        val owner = loopOwnerGeneration.get()
        if (owner != NO_GENERATION && owner < owedThrough) {
            log.warn("shielded: stopping the sync loop a timed-out stop() could not reach")
            stopNativeLoop()
        }
        nativeStopOwedThrough.compareAndSet(owedThrough, NO_GENERATION)
    }

    /**
     * Retry a native stop that failed earlier, before this bring-up starts or
     * adopts a loop; the caller holds [lock] and sampled [generation] under it.
     * Returns false when the retry failed too, and the bring-up must not go on.
     *
     * 2026-10-27 (QA 12.0.1-qa01, Andrei): a stop() landed during a 40–75 s
     * pass, the SDK's quiesce gave up after its 10 s drain budget and threw,
     * and [stopNativeLoop] kept the ownership for "the next stop()". But the
     * SDK latches its quiescing gate on a timed-out quiesce, and only a later
     * SUCCESSFUL quiesce reopens it: until then every pass (background and
     * forced) returns an empty summary without a word, and the cancel took the
     * loop's registry token, so `isShieldedSyncRunning()` reads false. The
     * service restarted seconds later, this bring-up overwrote the ownership,
     * started the loop and reported ready over a loop that never synced again;
     * the shielded balance froze until the app was restarted.
     *
     * Inferred from [loopOwnerGeneration] rather than a separate flag, as the
     * owed-stop drain does: the ready latch is down here, and every bump of
     * [stopGeneration] is a stop, so an owner OLDER than this generation is a
     * loop some stop meant to end and could not — a failed in-lock stop, a
     * failed superseded-bring-up stop, or a failed owed-stop drain (which
     * clears its debt regardless). An owner from THIS generation (a bring-up
     * that threw after the start, with no stop since) was never meant to stop,
     * and is left to the adopt/start below. On a second failure the ownership
     * stays, so the next stop() or bring-up tries again.
     */
    private suspend fun retryFailedNativeStopLocked(generation: Int): Boolean {
        val owner = loopOwnerGeneration.get()
        if (owner == NO_GENERATION || owner >= generation) return true
        log.warn("shielded: retrying a native sync-loop stop that failed earlier, before starting the loop again")
        stopNativeLoop()
        if (loopOwnerGeneration.get() == owner) {
            log.warn(
                "shielded bring-up aborted: the native sync loop still cannot be stopped, and the SDK will " +
                    "not run a pass until a stop succeeds — not starting the loop or reporting ready; the " +
                    "next trigger retries"
            )
            return false
        }
        return true
    }

    /**
     * Stop the native sync loop; [loopOwnerGeneration] is cleared only once
     * the SDK call has returned. Non-cancellable (review, 2026-09-28): the SDK
     * dispatches the stop through `withContext(Dispatchers.IO)`, which a
     * cancelled caller would skip, leaving the loop running with nothing left
     * recording it. A failed stop keeps the ownership, so the next [stop]
     * tries again instead of returning early, and the next bring-up retries it
     * before starting a loop ([retryFailedNativeStopLocked]). Callers hold [lock].
     *
     * Forced passes ([forcedShieldedSync]) are fenced through the stop: it does not return
     * while one is still inside the SDK, so once it has returned no forced pass can be
     * admitted on the stopped manager. The SDK's quiesce fences only a pass that already
     * holds its pass slot. A forced `syncShieldedNow()` takes its cancellation token and the
     * slot on the runtime worker it was dispatched to
     * (`platform_wallet_manager_shielded_sync_sync_now` → `block_on_worker` →
     * `ShieldedSyncManager::sync_now` → `SyncLoop::admit`), so a request dispatched but not
     * yet admitted when the quiesce runs finds the gate reopened afterwards and runs a whole
     * pass under a fresh, uncancelled token. Every caller has taken this runtime's ready latch
     * down first (or none is published), so no new forced pass is admitted while this runs;
     * the count can only fall.
     *
     * Order: stop FIRST, then wait. The stop cancels and drains a forced pass that already
     * holds the slot, so it returns at once; waiting before the stop would instead wait out a
     * whole pass (tens of seconds). Nothing in the SDK makes a forced call wait for the slot
     * (a busy slot returns an empty summary at once), so the wait cannot deadlock on the loop
     * pass. A request admitted after the stop is cancelled by the next one: each round waits
     * [forcedSyncDrainSliceMs] for the count to reach zero and stops again if it has not.
     *
     * Bounded at [FORCED_SYNC_DRAIN_ROUNDS] extra stops, so a call that never returns cannot
     * hold the teardown forever (`BlockchainServiceImpl.onCreate` gives a previous instance's
     * cleanup 15 s). The rounds end on a successful stop, which drained the slot, so a call
     * still out after them is not running a pass: it has not been admitted yet (parked on the
     * IO dispatcher, the manager lookup or a runtime worker).
     * The loop is stopped, so the ownership is cleared as usual; a warning records that such
     * a call could still run one pass when it reaches the SDK. A failed native stop ends the
     * rounds at once (the SDK reports a pass it could not drain; the gate stays latched).
     */
    private suspend fun stopNativeLoop() {
        val owner = loopOwnerGeneration.get()
        val stopped = withContext(NonCancellable) {
            var stopped = nativeStopOnce()
            var stops = 1
            while (stopped && forcedSyncsInFlight.value > 0) {
                val returned = withTimeoutOrNull(forcedSyncDrainSliceMs) {
                    forcedSyncsInFlight.first { it == 0 }
                } != null
                if (returned) break
                // Cancels and drains whatever pass a late-admitted forced call started.
                stopped = nativeStopOnce()
                if (++stops > FORCED_SYNC_DRAIN_ROUNDS && stopped && forcedSyncsInFlight.value > 0) {
                    log.warn(
                        "shielded stop: a forced pass has not returned after {} native stops; if it has not " +
                            "reached the SDK yet it can still run one pass there",
                        stops
                    )
                    break
                }
            }
            stopped
        }
        if (stopped) loopOwnerGeneration.compareAndSet(owner, NO_GENERATION)
    }

    /** One native stop (the SDK's quiesce); false, logged, when it failed. The caller is non-cancellable. */
    private suspend fun nativeStopOnce(): Boolean = try {
        source.stopShieldedSync()
        true
    } catch (t: Throwable) {
        log.warn("failed to stop the shielded sync loop; the next stop() or bring-up retries it ({})", safeErrorSummary(t))
        false
    }

    /**
     * The single entry for every forced pass (settlement kicks, the post-spend immediate
     * sync, the freshness watchdog): calls `syncShieldedNow()` only while the runtime it
     * belongs to is still the published one — [sessionGeneration], or any published runtime
     * when null — and registers the call in [forcedSyncsInFlight] under [readyMonitor], so
     * [stopNativeLoop] can fence it. Returns false, with
     * nothing called, when that runtime is gone. Failures propagate to the caller.
     */
    private suspend fun forcedShieldedSync(sessionGeneration: Int?): Boolean {
        val admitted = synchronized(readyMonitor) {
            val current = if (sessionGeneration == null) {
                readyWalletIdHex.value != null && readyGeneration.get() != NO_GENERATION
            } else {
                isCurrentSessionLocked(sessionGeneration)
            }
            if (current) forcedSyncsInFlight.update { it + 1 }
            current
        }
        if (!admitted) return false
        try {
            source.syncShieldedNow()
        } finally {
            forcedSyncsInFlight.update { it - 1 }
        }
        return true
    }

    /**
     * Bounded, cancellation-safe acquisition of [lock].
     *
     * `withTimeoutOrNull { lock.lock() }` was wrong at the boundary (review,
     * 2026-09-23): when a contended acquisition resumes right at the
     * deadline, ownership can be delivered to this coroutine while the
     * timeout still wins the completion of `withTimeoutOrNull`, which then
     * returns null — the lock is held and nothing will ever release it.
     * Mutex's prompt-cancellation guarantee covers the suspension, not
     * ownership already handed to running code. On this singleton a leaked
     * lock parks every later bring-up forever and turns every later stop
     * into the timeout fallback. `tryLock` is non-suspending and atomic, so
     * ownership and the return value cannot disagree; the only suspension
     * here is the poll delay, during which nothing is held.
     */
    private suspend fun tryLockWithin(timeoutMs: Long): Boolean {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (lock.tryLock()) return true
            if (System.nanoTime() >= deadlineNs) return false
            delay(STOP_LOCK_POLL_MS)
        }
    }

    /** The Kotlin-side half of [stop]: the latch, the two loops, the UI flows. */
    /** [tearDownReadyState] only when the published latch predates [generation]; atomic with publication. */
    private fun tearDownReadyStateOlderThan(generation: Int) {
        synchronized(readyMonitor) {
            if (readyGeneration.get() < generation) tearDownReadyState()
        }
    }

    private fun tearDownReadyState() = synchronized(readyMonitor) {
        // Status FIRST: clearing the latch makes observeShieldedBalance() emit
        // ZERO, which a READY observer would briefly take as a known balance.
        publishSyncStatus(ShieldedSyncStatus.NOT_READY)
        readyWalletIdHex.value = null
        readyGeneration.set(NO_GENERATION)
        syncStatusJob?.cancel()
        syncStatusJob = null
        balancePersistJob?.cancel()
        balancePersistJob = null
        sweepJob?.cancel()
        sweepJob = null
        // A pending reconciliation is durable (its marker), so the next
        // bring-up restarts the driver; it must not force passes meanwhile.
        settlementKickJob?.cancel()
        settlementKickJob = null
        // The display hold and the watchdog belong to this runtime: no held
        // value or forced pass survives it (a wipe reaches here through stop()).
        freshnessJob?.cancel()
        freshnessJob = null
        lastFullScanAtMs = null
        _displayState.value = null
        _shieldedBalanceHeld.value = false
        publishSyncStatus(ShieldedSyncStatus.NOT_READY)
        _spendReconciling.value = false
    }

    /**
     * Poll the SDK's [ShieldedSource.isShieldedSyncing] pass-in-flight signal
     * and publish [shieldedSyncStatus]. Idempotent (a live loop is reused) and
     * scoped to [sweepScope] — with no scope (unit tests) the status stays at
     * its constructed value and callers exercise [mapShieldedSyncStatus]
     * directly.
     *
     * "First pass completed" latches only once THIS session's collector saw a
     * SUCCESSFUL pass result for the bound wallet whose balance the displayed
     * note store matches (see [onShieldedPassCompleted]); the latch is local to
     * the session, so a stopped session's collector can't set it for a newer
     * one. The store then covers the ledger, so its
     * balance, even a genuine zero, is authoritative. A failed or skipped pass,
     * a successful one the store doesn't reflect yet (its persistence failed or
     * lags), or the in-flight flag merely going idle never does: until then
     * the status stays SYNCING and surfaces show "Syncing…" or a last-known
     * balance, never a placeholder zero.
     */
    private fun startSyncStatusPolling() {
        val scope = sweepScope ?: return
        if (syncStatusJob?.isActive == true) return
        syncStatusJob = scope.launch {
            // This session's: the generation it was started for (the caller
            // holds [readyMonitor] with this runtime published), and its own
            // coverage latch — a stopped session's collector, still finishing a
            // pass, can set only its own.
            val sessionGeneration = readyGeneration.get()
            val ledgerCovered = java.util.concurrent.atomic.AtomicBoolean(false)
            var firstPassCompleted = false
            // A local spend that was still reconciling when the runtime stopped
            // or the process died: restore the settlement guard BEFORE the first
            // READY can be published, so that pass is not trusted (and not
            // persisted) until the balance is stable across two completed
            // passes — the same rule as a spend in this process.
            // The persisted since comes back with it, so the settlement gate
            // still checks the spends that started before the restart.
            // An unreadable marker counts as pending with since = 0 (fail
            // closed: every activity row counts): settlement then clears it
            // like any other, and until it can be cleared the balance stays
            // stale.
            val pendingSinceMs = runCatching { dashPayConfig.shieldedSpendReconcilePendingSinceMs() }
                .getOrElse {
                    if (it is CancellationException) throw it
                    log.warn("failed to read the pending shielded spend reconciliation; assuming pending", it)
                    0L
                }
            if (pendingSinceMs != null) {
                // A spend in this process may already have started a
                // reconciliation; restartReconciliation keeps the earlier since.
                reconcileMutex.withLock { restartReconciliation(pendingSinceMs) }
            }
            // The display hold starts only now, so its first reading is judged
            // with the restored flag: a pre-restore reading must never become
            // its baseline (a restored reconciliation shows "Syncing…").
            // This session's completed passes, for the display hold's pass-result rule;
            // fed by the settlement collector below (the one subscription to the results).
            val passObservations = MutableStateFlow<DisplayPassObservation?>(null)
            var passSeq = 0L
            // The highest seq the display matched to a zero reading or let expire.
            val retiredPassSeq = java.util.concurrent.atomic.AtomicLong(0L)
            val displayJob = launch { runDisplayHold(sessionGeneration, passObservations, retiredPassSeq) }
            // Settlement is driven by the SDK's per-pass RESULTS, not by polling
            // the in-flight flag: a polled busy→idle edge cannot tell a failed
            // pass from a successful one, and misses a pass that runs entirely
            // between two polls. Cancelled when this loop exits, so the job
            // completes and a later bring-up can start a fresh poller.
            val settlementJob = launch {
                source.shieldedSyncResults().collect { result ->
                    // Never suspends (DROP_OLDEST): settlement is not held up by a slow reader.
                    passResults.tryEmit(result)
                    // First, so the display matches the result to its reading without
                    // waiting for this pass's settlement reads.
                    if (isDisplayPassOfSession(result, sessionGeneration)) {
                        // The observation is a StateFlow, so results the display has not
                        // judged yet conflate: a newer result that also read zero carries
                        // forward the still-offered spend evidence of the one it replaces
                        // (never one that read above zero, never retired evidence).
                        val readZero = result.balanceCredits == 0L
                        val replaced = passObservations.value
                        val carried = readZero && replaced != null && replaced.spentToZero &&
                            replaced.seq > retiredPassSeq.get()
                        passObservations.value = DisplayPassObservation(
                            seq = ++passSeq,
                            readZero = readZero,
                            spentToZero = result.spentToZero || carried
                        )
                    }
                    recordFullScan(result, sessionGeneration)
                    if (onShieldedPassCompleted(result)) ledgerCovered.set(true)
                }
            }
            while (isActive) {
                val inFlight = runCatching { source.isShieldedSyncing() }
                    .getOrElse {
                        if (it is CancellationException) throw it
                        false
                    }
                if (ledgerCovered.get()) firstPassCompleted = true
                // Publish only while this session is still the published
                // runtime — atomic with teardown, which resets the status
                // under the same monitor — so a stopped poller never writes
                // over a newer session's status.
                val current = synchronized(readyMonitor) {
                    if (readyWalletIdHex.value == null || readyGeneration.get() != sessionGeneration) {
                        false
                    } else {
                        publishSyncStatus(
                            mapShieldedSyncStatus(
                                ready = true,
                                firstPassCompleted = firstPassCompleted,
                                passInFlight = inFlight
                            )
                        )
                        true
                    }
                }
                if (!current) break
                delay(SYNC_STATUS_POLL_INTERVAL_MS)
            }
            settlementJob.cancel()
            displayJob.cancel()
        }
    }

    /**
     * One completed shielded sync pass ([ShieldedSource.shieldedSyncResults]).
     *
     * Clearing the stale flag on the FIRST completed pass was not enough: a
     * Type-20 spend's note settlement spreads across MULTIPLE passes (observed
     * live: spent-nullifier, change note, and OVK outgoing recovery landing at
     * three separate pass completions — the More card marched through several
     * intermediate balances after a shielded username create; Brian, S21
     * 2026-08-18). So a reconciliation settles only when ALL of:
     *
     * 1. **Stable**: the balance THE PASSES THEMSELVES OBSERVED
     *    ([ShieldedPassResult.balanceCredits]) is equal across two consecutive
     *    successful passes of the bound wallet — never a re-read of the store,
     *    which a buffered pair of results would both see at the later value.
     *    A failed pass breaks the streak; a skipped / cooldown-skipped pass (no
     *    Platform fetch) is ignored.
     * 2. **Caught up**: the note store the surfaces display
     *    ([observeShieldedBalance]) equals that balance.
     * 3. **Spends reflected** ([shieldedSpendsReflected]): every SDK activity
     *    row created since the reconciliation started ([reconcileSinceMs]),
     *    and not Failed, has none of its
     *    spent nullifiers among the unspent notes AND every one of its output
     *    cmxs in the store (as a note of ours or an OVK-recovered sent note).
     *
     * Why (3) makes (1)+(2) causal. `ShieldedResult` carries no pass id and the
     * SDK buffers sync events, so results from passes that ran BEFORE the spend
     * finished can still be queued when it is marked — and forcing fresh passes
     * cannot fence them off (`sync_now()` returns at once while a pass is
     * running). The SDK writes every op's activity row — its spent nullifiers
     * and its wallet-visible output cmxs — before broadcast, so the row exists
     * before the spend call returns and is caught by the since. A buffered
     * result comes from one of two kinds of pass:
     *
     * - one that finished BEFORE the inputs were reserved: its balance counts
     *   the inputs (B0). Once (3) holds the store has dropped them, so B0 can
     *   never equal the store and (2) rejects it.
     * - one that finished DURING the ~30 s proof: the SDK's per-pass balance
     *   excludes reserved notes, so it reads B0 − inputs — exactly what the
     *   store reads after the spend marks its inputs spent and before a scan
     *   finds the change. The output half of (3) closes this: the gate stays
     *   shut until a scan has stored the spend's change note, after which the
     *   store reads B0 − inputs + change ≠ B0 − inputs. With no change (an
     *   exact-amount transfer), B0 − inputs IS the final balance, so settling
     *   on it is correct.
     *
     * The same output check covers spends that consume no notes (Type-15
     * shield-from-address, asset-lock funding): their row's cmx is the new
     * note, so a pre-shield result can no longer settle before it is stored.
     *
     * A Pending (ambiguous) or Unknown row keeps the flag set until the SDK
     * resolves it from protocol evidence (see [shieldedSpendsReflected]); its
     * age never does. The since relies on the device's wall clock (see
     * [SPEND_WINDOW_SKEW_MS]) only to pick which rows belong to this spend.
     *
     * If (2) or (3) fails the streak is kept and the next successful pass
     * re-checks. Any read failure keeps the reconciliation pending.
     */
    private suspend fun onShieldedPassCompleted(result: ShieldedPassResult): Boolean {
        val boundWalletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return false
        if (!result.walletId.contentEquals(boundWalletId)) return false
        if (result.outcome == ShieldedPassResult.Outcome.SKIPPED) return false
        val (generation, sinceMs) = reconcileMutex.withLock {
            reconcileGeneration to reconcileSinceMs.takeIf { _spendReconciling.value }
        }
        val passCredits = result.balanceCredits.takeIf { result.outcome == ShieldedPassResult.Outcome.SUCCEEDED }
        // The displayed sum and the gate's unspent set / known cmxs come from
        // ONE notes snapshot; activity and outgoing notes are separate reads,
        // so the three are not one consistent view. That is safe: for the rows
        // being reconciled every checked fact only moves towards "reflected"
        // (rows resolve, inputs get spent, outputs get stored; a released
        // input reappears only with its row turned Failed, read first here),
        // so mixing snapshots can delay settlement but not open the gate early.
        // A row newer than the activity read belongs to a spend not marked yet.
        val activity = if (passCredits != null && sinceMs != null) {
            readOrNull("shielded activity") { source.observeActivity(boundWalletId).first() }
        } else {
            null
        }
        val notes = if (passCredits != null) {
            readOrNull("shielded notes") { source.observeAllNotes(boundWalletId).first() }
        } else {
            null
        }
        val displayedCredits = notes?.filter { !it.isSpent }?.let(::walletAccountCredits)
        afterCoverageRead()
        // Initial readiness (see [startSyncStatusPolling]): the displayed store
        // covers a successful pass. Returned to the calling session's poller,
        // which alone owns its latch.
        val covered = passCredits != null && displayedCredits == passCredits
        // Only a pending reconciliation needs the gate (nothing to settle
        // otherwise); an unreadable store keeps it closed.
        val spendsReflected = when {
            notes == null -> false
            sinceMs == null -> true
            activity == null -> false
            else -> {
                val outgoing = readOrNull("shielded outgoing notes") {
                    source.observeOutgoingNotes(boundWalletId).first().map { it.cmx }
                }
                outgoing != null && shieldedSpendsReflected(activity, notes, outgoing, sinceMs)
            }
        }
        // Decide and apply atomically with beginLocalSpend / endLocalSpend: a spend that
        // started since [generation] owns the flag, the marker and the
        // stability window, so this pass's reading is dropped rather than
        // clearing (or seeding) them.
        reconcileMutex.withLock {
            if (generation != reconcileGeneration) return@withLock
            val stable = passCredits != null && passCredits == lastPassBalanceCredits
            if (stable && displayedCredits == passCredits && spendsReflected && spendsInFlight == 0) {
                // Settled: the durable marker goes with the flag. If the marker
                // can't be cleared the flag stays set — clearing it alone would
                // show a balance the persister then refuses to cache, and the
                // next bring-up would restore the reconciliation anyway. The
                // streak is kept, so the next stable pass retries the clear.
                val markerCleared = !_spendReconciling.value ||
                    runCatching { dashPayConfig.clearShieldedSpendReconcilePending() }
                        .onFailure {
                            if (it is CancellationException) throw it
                            log.warn("failed to clear the pending shielded spend reconciliation", it)
                        }
                        .isSuccess
                if (markerCleared) _spendReconciling.value = false
            }
            // A failed pass (null) resets the streak; a successful one seeds it
            // with the balance it observed.
            lastPassBalanceCredits = passCredits
        }
        return covered
    }

    /** [read]'s value, or null (logged) when the store can't be read; cancellation propagates. */
    private suspend fun <T> readOrNull(what: String, read: suspend () -> T): T? =
        runCatching { read() }.getOrElse {
            if (it is CancellationException) throw it
            log.warn("failed to read the {}; the reconciliation stays pending", what, it)
            null
        }

    /**
     * Persist the shielded balance whenever it is TRUSTWORTHY — a
     * [ShieldedSyncStatus.READY] runtime (bring-up done, first pass complete,
     * nothing in flight) — so [lastKnownShieldedBalance] survives process
     * death and the More card renders it instantly on the next open. Gating
     * on READY (never SYNCING) is what keeps the cache from being clobbered
     * by the transient zero the note store can read mid re-scan. Idempotent
     * (a live collector is reused) and scoped to [sweepScope] — with no scope
     * (unit tests) nothing is persisted and callers exercise the pure display
     * decision directly.
     */
    private fun startBalancePersistence() {
        val scope = sweepScope ?: return
        if (balancePersistJob?.isActive == true) return
        balancePersistJob = scope.launch {
            var lastPersisted: Long? = null
            combine(
                observeShieldedBalance(),
                _shieldedSyncStatus,
                _spendReconciling
            ) { balance, status, stale ->
                Triple(balance, status, stale)
            }.collect { (balance, status, stale) ->
                // READY persists through post-spend sync passes, so READY
                // alone is not settled: never persist while a local spend is
                // reconciling (see beginLocalSpend, which cleared the
                // cache). Forget lastPersisted so the settled value is written
                // even if it equals the pre-spend one.
                if (stale) {
                    lastPersisted = null
                    return@collect
                }
                if (status != ShieldedSyncStatus.READY) return@collect
                val duffs = balance.duffs
                if (duffs == lastPersisted) return@collect
                // The sampled `stale` above can be outdated by the time this
                // write lands (a spend may have dropped the cache in between),
                // so the write itself is conditional on the durable reconcile
                // marker, inside one DataStore transaction — a pre-spend
                // snapshot can never resurrect the cache.
                runCatching { dashPayConfig.setLastShieldedBalanceDuffsUnlessReconciling(duffs) }
                    .onSuccess { written -> if (written) lastPersisted = duffs }
                    .onFailure {
                        if (it is CancellationException) throw it
                        log.warn("failed to persist the last-known shielded balance", it)
                    }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeShieldedBalance(): Flow<Dash> =
        readyWalletIdHex.flatMapLatest { hex ->
            val walletId = hex?.let(::walletIdFromHex)
            if (walletId == null) {
                flowOf(Dash.ZERO)
            } else {
                source.observeUnspentNotes(walletId)
                    .map { notes -> creditsToDash(walletAccountCredits(notes)) }
            }
        }

    override suspend fun prepareIdentityShieldedAddress(identityIdBase58: String): PreparedIdentityShieldedAddress? {
        if (!ensureShieldedReady()) return null
        val walletIdHex = readyWalletIdHex.value ?: return null
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val identityId = requireNotNull(decodeIdentityId(identityIdBase58)) { "malformed identity id" }
        val address = withContext(Dispatchers.IO) { source.prepareIdentityAccount(walletId, identityId) }
        check(address.size == ORCHARD_RAW_ADDRESS_SIZE) { "prepared identity address has ${address.size} bytes" }
        return PreparedIdentityShieldedAddress(walletIdHex, address)
    }

    override suspend fun reviewShieldedTip(
        paySource: ShieldedPaySource,
        username: String,
        contactIdentityIdBase58: String?
    ): ContactTipReview? {
        // Never a bring-up: a review the pay choice abandoned at its deadline keeps running, and
        // must not start (or restart after a stop) the shielded runtime. Only a runtime already
        // published is used, the same predicate as a forced pass ([forcedShieldedSync]).
        val walletIdHex = synchronized(readyMonitor) {
            readyWalletIdHex.value?.takeIf { readyGeneration.get() != NO_GENERATION }
        } ?: return null
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val contactId = contactIdentityIdBase58?.let {
            requireNotNull(decodeIdentityId(it)) { "malformed contact identity id" }
        }
        // The identity is read only for Identity Shielded (as [planShieldedSpend]): a Shielded
        // review from account 0 needs no payer identity. An unreadable identity record is
        // unknown, as [observeIdentityShieldedBalance] reads it, never "no identity".
        val tipSource = tipSourceOf(paySource) {
            try {
                ownIdentityId().first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("tip review: identity record unreadable: {}", e.javaClass.simpleName)
                return null
            }
        } ?: return null
        val review = withContext(Dispatchers.IO) { source.reviewShieldedTip(walletId, tipSource, username, contactId) }
        return ContactTipReview(walletIdHex, review, paySource)
    }

    override suspend fun planShieldedSpend(
        paySource: ShieldedPaySource,
        amount: SdkShieldedSpendAmount,
        kind: ShieldedSpendKind,
        coreFeePerByte: Int?
    ): PlannedShieldedSpend? {
        // Never a bring-up, as [reviewShieldedTip]: a plan the amount screen abandoned keeps
        // running, and must not start (or restart after a stop) the shielded runtime.
        val walletIdHex = synchronized(readyMonitor) {
            readyWalletIdHex.value?.takeIf { readyGeneration.get() != NO_GENERATION }
        } ?: return null
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val account = when (paySource) {
            ShieldedPaySource.SHIELDED -> DEFAULT_SHIELDED_ACCOUNT
            // The identity's own account as the SDK reports it for the identity
            // ([observeIdentityShieldedBalance]'s read): the account a tip paid from the
            // identity spends, so the plan is one the tip accepts. Not proved in this session
            // or its ledger not established: nothing to plan from yet (the balance reader
            // proves it), never a guessed account. Read from the running SDK only: an SDK
            // stopped meanwhile is not started again for a plan.
            ShieldedPaySource.IDENTITY_SHIELDED -> {
                val identityId = ownIdentityId().first()?.let(::decodeIdentityId) ?: return null
                val read = withContext(Dispatchers.IO) { source.runningIdentityShieldedBalance(walletId, identityId) }
                when (read) {
                    is ShieldedIdentityBalance.Available -> read.account
                    is ShieldedIdentityBalance.Unavailable -> return null
                    ShieldedIdentityBalance.Unverified -> return null
                    null -> return null
                }
            }
        }
        val plan = withContext(Dispatchers.IO) {
            source.planShieldedSpend(walletId, account, amount, kind, coreFeePerByte)
        }
        return PlannedShieldedSpend(walletIdHex, account, plan)
    }

    override suspend fun sendShieldedTip(request: ShieldedTipSendRequest): ShieldedTipSendResult {
        val operation = "sendShieldedTip"
        fun notSent(reason: ShieldedTipNotSentReason, why: String): ShieldedTipSendResult {
            log.info("shielded {} not attempted ({})", operation, why)
            return ShieldedTipSendResult.NotSent(reason)
        }
        // Preflight: nothing is submitted if any of this fails. Nothing here suspends: a wipe that
        // completed during a suspension would leave this payment to a wallet restored from the
        // same seed, whose id is the same. Every read that suspends is inside the hold below.
        // Never a bring-up, as [reviewShieldedTip]: the plan and the review were made on a
        // runtime already ready, and the send runs on that same wallet or not at all.
        val walletIdHex = synchronized(readyMonitor) {
            readyWalletIdHex.value?.takeIf { readyGeneration.get() != NO_GENERATION }
        } ?: return notSent(ShieldedTipNotSentReason.NOT_READY, "shielded runtime not ready")
        if (!walletIdHex.equals(request.plan.walletIdHex, ignoreCase = true) ||
            !walletIdHex.equals(request.review.walletIdHex, ignoreCase = true)
        ) {
            return notSent(ShieldedTipNotSentReason.WALLET_CHANGED, "the shielded runtime is bound to another wallet")
        }
        val walletId = walletIdFromHex(walletIdHex)
            ?: return notSent(ShieldedTipNotSentReason.NOT_READY, "shielded runtime not ready")
        val contactId = request.contactIdentityIdBase58?.let {
            decodeIdentityId(it) ?: return notSent(ShieldedTipNotSentReason.GENERIC, "malformed contact identity id")
        }
        // The review compared the recipient with what is on file for the source it was made
        // from: one made from another source than this payment's is not the one to send on.
        if (request.review.source != request.source) {
            return notSent(ShieldedTipNotSentReason.GENERIC, "the review was made for another source")
        }
        // Under the wallet-wipe barrier every SDK submission holds shared
        // ([FundingSelectionLock.withSharedSubmission], as the External Send's
        // `submitUnderWipeBarrier` and [shieldFromWalletInternal]): a Reset Wallet either refuses
        // the tip before the final binding check, or cancels it and waits for it
        // (`awaitWipeDrained`) before tearing anything down. The flag and identity reads, the live
        // binding check, the reconcile marker, the SDK call and its cleanup all run inside the hold.
        // - Refused (a wipe was under way): nothing reached the SDK, Not sent.
        // - Cancelled by a wipe: Not sent before the SDK call was reached, unknown after it.
        return fundingSelection.withSharedSubmission(
            refused = { notSent(ShieldedTipNotSentReason.GENERIC, "a wallet wipe is under way") },
            cancelled = { _, submitted ->
                if (submitted) {
                    log.error("shielded {}: a wallet wipe cancelled it after submission; outcome unknown, NOT retried", operation)
                    ShieldedTipSendResult.MayHaveGoneThrough
                } else {
                    notSent(ShieldedTipNotSentReason.GENERIC, "a wallet wipe cancelled it before it was submitted")
                }
            }
        ) { mark ->
            if (!isEnabled()) {
                return@withSharedSubmission notSent(ShieldedTipNotSentReason.NOT_READY, "flag off")
            }
            // [tipSourceOf]: Shielded is account 0; Identity Shielded is the identity itself, never
            // its account number (the SDK refuses the account of a slot that holds an identity, and
            // proves the identity's account with the notes claimed). The plan was made for the
            // account the SDK reports for this identity ([planShieldedSpend]); a plan for another
            // account is ShieldedPlanChanged. No readable identity: nothing is sent.
            val ownIdentity = if (request.source == ShieldedPaySource.IDENTITY_SHIELDED) {
                try {
                    ownIdentityId().first()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("shielded {}: own identity unreadable ({})", operation, safeErrorSummary(e))
                    null
                }
            } else {
                null
            }
            val tipSource = tipSourceOf(request.source) { ownIdentity }
                ?: return@withSharedSubmission notSent(ShieldedTipNotSentReason.GENERIC, "no readable registered identity")
            // The running manager's own binding, read right before the spend (as the External
            // Send's `stillBound`), not the ready latch: a replacement wallet loaded meanwhile
            // must not have the captured plan of the old one spent. Read from the running SDK
            // only: never a start for a send. Unknown, ambiguous (not exactly one wallet) or
            // another wallet: nothing is sent.
            val bound = try {
                source.runningBoundWalletIdOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("shielded {}: bound wallet unreadable ({})", operation, safeErrorSummary(e))
                null
            }
            if (bound == null || !bound.equals(request.plan.walletIdHex, ignoreCase = true)) {
                return@withSharedSubmission notSent(
                    ShieldedTipNotSentReason.WALLET_CHANGED,
                    "the running SDK is not bound to the plan's wallet"
                )
            }
            // Whom the tip pays, durable before anything is submitted (MO-1248): the SDK's Sent
            // row names only the address, so History names it from this record, also after a
            // crash right after the send. Under the wipe barrier, so a Reset Wallet drains it
            // before it clears the table. A record that cannot be made: nothing is sent.
            val recipientRecord = shieldedTipRecipientOf(request, clock())
                ?: return@withSharedSubmission notSent(ShieldedTipNotSentReason.GENERIC, "malformed reviewed recipient")
            val recordCreated = try {
                withContext(Dispatchers.IO) { tipRecipients.record(recipientRecord) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("shielded {}: could not record the recipient ({})", operation, safeErrorSummary(e))
                return@withSharedSubmission notSent(ShieldedTipNotSentReason.GENERIC, "could not record the recipient")
            }
            val outcome = submitRecordedTip(operation, mark, walletId, tipSource, request, contactId)
            // Provably nothing sent: a record this attempt created names nothing, so it goes
            // again (one an earlier payment to the same recipient wrote is kept). A failed
            // delete leaves it: at worst an address shared by two recipients stays unnamed.
            if (recordCreated && outcome is ShieldedTipSendResult.NotSent) {
                try {
                    withContext(Dispatchers.IO) { tipRecipients.forget(recipientRecord) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("shielded {}: could not drop the unused recipient record ({})", operation, safeErrorSummary(e))
                }
            }
            // Sent, or it may have been: only now may a record an earlier payment wrote take this
            // payment's names. A failed refresh leaves the earlier names, and never changes the
            // outcome (NonCancellable: a wipe waits for it, it cannot turn Sent into unknown).
            if (!recordCreated && outcome !is ShieldedTipSendResult.NotSent) {
                withContext(NonCancellable) {
                    try {
                        withContext(Dispatchers.IO) { tipRecipients.refresh(recipientRecord) }
                    } catch (e: Exception) {
                        log.warn(
                            "shielded {}: could not refresh the recipient record ({})",
                            operation,
                            safeErrorSummary(e)
                        )
                    }
                }
            }
            outcome
        }
    }

    /**
     * The submission half of [sendShieldedTip], inside its wipe-barrier hold and after the
     * recipient was recorded: the pending reconciliation, then the plan-bound SDK call.
     */
    @Suppress("LongParameterList")
    private suspend fun submitRecordedTip(
        operation: String,
        mark: de.schildbach.wallet.payments.SubmissionMark,
        walletId: ByteArray,
        tipSource: ShieldedTipSource,
        request: ShieldedTipSendRequest,
        contactId: ByteArray?
    ): ShieldedTipSendResult {
        val sdkPlan = request.plan.sdkPlan
        // The pending reconciliation is durable before anything is submitted; any outcome
        // after that leaves it to settlement (as [runShieldedWrite]).
        val spendStartedAtMs = clock()
        if (!beginLocalSpend(spendStartedAtMs)) {
            log.info("shielded {} not attempted ({})", operation, "could not record the pending spend")
            return ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
        }
        return try {
                mark.submitting()
                withContext(Dispatchers.IO) {
                    source.sendShieldedTip(
                        walletId = walletId,
                        tipSource = tipSource,
                        username = request.username,
                        expectedRecipient = request.review.review.recipient,
                        amount = sdkPlan.amount,
                        contactIdentityId = contactId,
                        plan = sdkPlan
                    )
                }
                ShieldedTipSendResult.Sent
            } catch (t: Throwable) {
                // A wipe's cancellation is rethrown to the hold, which reports it ([cancelled]).
                if (t is CancellationException) throw t
                if (t is LinkageError) {
                    // The native library could not load: the native call was never entered.
                    log.warn("shielded {}: SDK native library unavailable; nothing sent", operation)
                    ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
                } else {
                    shieldedTipSendResultOf(t).also { classified ->
                        if (classified == ShieldedTipSendResult.MayHaveGoneThrough) {
                            log.error(
                                "shielded {} outcome unconfirmed — it MAY execute; do NOT retry ({})",
                                operation,
                                safeErrorSummary(t)
                            )
                        } else {
                            log.warn("shielded {} refused; nothing sent ({})", operation, safeErrorSummary(t))
                        }
                    }
                }
            } finally {
                endLocalSpend(spendStartedAtMs)
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance> =
        combine(ownIdentityId(), readyWalletIdHex) { identity, walletHex -> identity to walletHex }
            .distinctUntilChanged()
            .flatMapLatest { (identityBase58, walletHex) ->
                val walletId = walletHex?.let(::walletIdFromHex)
                val identityId = identityBase58?.let(::decodeIdentityId)
                when {
                    // No ready runtime, or a malformed stored id: unknown, never zero.
                    walletId == null -> flowOf(IdentityShieldedBalance.Unknown)
                    identityBase58 == null -> identityShieldedBalanceWithoutId(walletId)
                    identityId == null -> flowOf(IdentityShieldedBalance.Unknown)
                    else -> identityShieldedBalanceReads(walletId, identityId)
                }
            }
            .retryWhen { e, attempt ->
                if (e is CancellationException) throw e
                log.warn("identity shielded balance read failed (attempt {}); unknown", attempt, e)
                emit(IdentityShieldedBalance.Unknown)
                delay(identityBalanceRetryDelayMs(attempt))
                true
            }
            .distinctUntilChanged()

    /**
     * What a missing identity id means, live from [walletId]'s unspent notes. A blockchain rescan
     * clears the identity record but keeps the SDK wallet and its notes, so credits outside the
     * wallet's own account ([walletAccountCredits]) are an identity's whose id is not recovered
     * yet: Unknown. Without any, None. Unknown until the notes are read; an unreadable store
     * fails the flow.
     */
    private fun identityShieldedBalanceWithoutId(walletId: ByteArray): Flow<IdentityShieldedBalance> =
        source.observeUnspentNotes(walletId)
            .map { notes ->
                if (notes.sumOf { it.value } == walletAccountCredits(notes)) {
                    IdentityShieldedBalance.None
                } else {
                    IdentityShieldedBalance.Unknown
                }
            }
            .onStart { emit(IdentityShieldedBalance.Unknown) }

    /**
     * Unknown first, then one read of [identityId]'s account balance now and after every
     * successful sync pass of [walletId], as re-published in [passResults] (a newer pass cancels
     * a read still waiting). An `Unverified` read proves the account
     * ([ShieldedSource.prepareIdentityAccount], idempotent, no prompt) and reads again, at most
     * once per pass: one still `Unverified` after that is unknown until the next pass, which may
     * prove again. Nothing is remembered between passes, so an SDK manager replaced at any point
     * (it has not proved the account) is proved by its next successful pass. A busy read emits
     * nothing (the last value stands) and is retried after [identityBalanceBusyRetryMs]. Any
     * other failure, a failed proof included, fails the flow.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun identityShieldedBalanceReads(
        walletId: ByteArray,
        identityId: ByteArray
    ): Flow<IdentityShieldedBalance> = flow {
        emit(IdentityShieldedBalance.Unknown)
        // Through the settlement collectors (each session's own subscription), so a
        // replaced manager under the same wallet id still delivers its passes here.
        val passes = passResults
            .filter { it.walletId.contentEquals(walletId) && it.outcome == ShieldedPassResult.Outcome.SUCCEEDED }
            .map { }
        emitAll(
            merge(flowOf(Unit), passes).transformLatest {
                var provedInThisPass = false
                while (true) {
                    val read = try {
                        withContext(Dispatchers.IO) { source.identityShieldedBalance(walletId, identityId) }
                    } catch (e: DashSdkError.PlatformWallet.ShieldedBalanceBusy) {
                        delay(identityBalanceBusyRetryMs)
                        continue
                    }
                    if (read is ShieldedIdentityBalance.Unverified && !provedInThisPass) {
                        withContext(Dispatchers.IO) { source.prepareIdentityAccount(walletId, identityId) }
                        provedInThisPass = true
                        continue
                    }
                    emit(identityShieldedBalanceOf(read))
                    break
                }
            }
        )
    }

    /**
     * The display form of [observeShieldedBalance] — see the interface. While
     * this runtime's [runDisplayHold] collector runs it is that collector's
     * published value (held, live, or null while pending); otherwise the raw
     * store passes through (not ready: the `Dash.ZERO` placeholder consumers
     * already gate on [shieldedSyncStatus]; no [sweepScope]: no hold). An
     * unreadable store fails the flow, so consumers' retry paths show their
     * fail-closed placeholder instead of the last value.
     *
     * With nothing published yet and a local spend reconciling, it is pending
     * (null), exactly what [decideShieldedDisplay] decides with no baseline. The
     * collector is launched after the poller restores a reconciliation from the
     * durable marker but its first reading can lag the poller's first READY, so
     * the passthrough must not hand an unsettled reading to the More card,
     * where READY outranks the reconciling flag.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeDisplayedShieldedBalance(): Flow<Dash?> =
        _displayState.flatMapLatest { state ->
            when (state) {
                null -> _spendReconciling.flatMapLatest { reconciling ->
                    if (reconciling) flowOf<Dash?>(null) else observeShieldedBalance()
                }
                is ShieldedDisplayState.Shown -> flowOf(state.balance)
                ShieldedDisplayState.Pending -> flowOf(null)
                ShieldedDisplayState.Unreadable -> flow<Dash?> {
                    throw java.io.IOException("the shielded note store is unreadable")
                }
            }
        }

    /** Whether [sessionGeneration] is still the published runtime. Caller holds [readyMonitor]. */
    private fun isCurrentSessionLocked(sessionGeneration: Int): Boolean =
        readyWalletIdHex.value != null && readyGeneration.get() == sessionGeneration

    /**
     * Whether [result] is a completed (not skipped) pass of the bound wallet while
     * [sessionGeneration] is the published runtime — the results the display hold
     * matches to readings. Skipped passes touch no notes, so they explain no reading.
     */
    private fun isDisplayPassOfSession(result: ShieldedPassResult, sessionGeneration: Int): Boolean {
        if (result.outcome == ShieldedPassResult.Outcome.SKIPPED) return false
        val bound = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return false
        if (!result.walletId.contentEquals(bound)) return false
        return synchronized(readyMonitor) { isCurrentSessionLocked(sessionGeneration) }
    }

    /** A SUCCEEDED pass of the bound wallet moves the watchdog baseline, for the current session only. */
    private fun recordFullScan(result: ShieldedPassResult, sessionGeneration: Int) {
        if (result.outcome != ShieldedPassResult.Outcome.SUCCEEDED) return
        val bound = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return
        if (!result.walletId.contentEquals(bound)) return
        val now = elapsedRealtime()
        synchronized(readyMonitor) {
            if (isCurrentSessionLocked(sessionGeneration)) lastFullScanAtMs = now
        }
    }

    /**
     * One completed pass of this session ([isDisplayPassOfSession]), numbered in arrival
     * order. [readZero]: the pass's own balance was zero — only such a pass can explain a
     * zero reading; [spentToZero]: it also spent notes ([ShieldedPassResult.spentToZero]).
     */
    private class DisplayPassObservation(val seq: Long, val readZero: Boolean, val spentToZero: Boolean)

    /** One evaluation's inputs in [runDisplayHold]. */
    private data class DisplayHoldInputs(
        val reading: Dash,
        val reconciling: Boolean,
        val windowEnded: Long,
        val pass: DisplayPassObservation?
    )

    /**
     * Run the display hold ([decideShieldedDisplay]) for the runtime of
     * [sessionGeneration], so a spend's transient zero does not blank a funded
     * balance and a reconciliation no longer shows "Syncing…" for up to a minute.
     * Launched by this session's [startSyncStatusPolling] job AFTER it restored a
     * pending reconciliation from the durable marker, so the first reading is
     * judged with the restored flag (a pre-restore reading must not become the
     * baseline); cancelled with that job ([tearDownReadyState]).
     *
     * The hold state (last published value, hold ticket and kind, window job, the
     * last matched pass) is local to this collector — per runtime, in-memory only,
     * never persisted ([startBalancePersistence] stays gated on [_spendReconciling]);
     * [tearDownReadyState] clears what it published. A restored reconciliation has no
     * in-process baseline, so it publishes [ShieldedDisplayState.Pending] until it settles.
     *
     * Outside a local spend, a zero is held only on the evidence of [passResults]
     * (this session's completed passes of the bound wallet). The SDK commits a pass's
     * notes to Room before it emits the pass's result, but Room re-queries
     * asynchronously, so the reading and the result arrive here in either order:
     * - The latest result is offered for [passResultGraceMs] after it arrives, and is
     *   matched to (consumed by) the first ZERO reading judged with it — a result judged
     *   with a nonzero reading (it arrived first) stays offered for the zero to come. A
     *   consumed or expired result can't hold a later zero. Only a result whose OWN
     *   balance was zero judges a zero reading: a result that read a balance above zero
     *   belongs to an earlier pass than the zero (the next pass's result is still on its
     *   way), so for a zero it counts as no result at all and is not consumed.
     * - [passResults] is a StateFlow, so results not yet judged conflate. The settlement
     *   collector carries a replaced result's spend evidence onto a newer result that
     *   also read zero, unless that evidence is retired ([retiredPassSeq]: matched to a
     *   zero reading or expired here). Only the latest result is ever kept.
     * - A zero with no offered result shows the last balance for at most
     *   [passResultGraceMs] ([ShieldedHoldKind.AWAITING_PASS], the same ticket and
     *   window machinery); the result that arrives decides it, and with none the zero
     *   is published when the grace ends.
     * A pass hold ([ShieldedHoldKind.PASS_EVIDENCE]) then runs the same bounded window
     * as a local spend's: a genuine spend of everything ends at zero when it ends.
     *
     * The hold is purely local display state with a fixed deadline
     * ([runDisplayHoldWindow]): it forces no passes, so whether a hold started
     * (that is, whether the balance read zero) never changes what the wallet
     * asks the network. Post-spend passes come from the balance-independent
     * settlement driver ([startSettlementKicks]) and [requestImmediateShieldedSync].
     *
     * A read error publishes [ShieldedDisplayState.Unreadable] (no held or old
     * value stands in for an unreadable store) but keeps the active hold's
     * baseline, ticket and ORIGINAL deadline: a recovery before the deadline that
     * still reads zero shows the held value again, a positive reading publishes,
     * and the deadline still ends the hold.
     */
    private suspend fun runDisplayHold(
        sessionGeneration: Int,
        passResults: StateFlow<DisplayPassObservation?>,
        retiredPassSeq: java.util.concurrent.atomic.AtomicLong
    ) = coroutineScope {
        // Tickets of holds whose window ended; a combine input so the end re-evaluates.
        val windowEnded = MutableStateFlow(0L)
        var tickets = 0L
        var holdTicket = 0L
        var holdKind: ShieldedHoldKind? = null
        var holdWindow: Job? = null
        var lastPublished: Dash? = null
        // The seq of the last pass result matched to a zero reading.
        var matchedSeq = 0L
        // The latest pass result while it is offered (its grace), then null.
        val offeredPass = MutableStateFlow<DisplayPassObservation?>(null)
        val passGrace = launch {
            passResults.collectLatest { pass ->
                offeredPass.value = pass
                if (pass != null) {
                    delay(passResultGraceMs)
                    offeredPass.compareAndSet(pass, null)
                    retiredPassSeq.accumulateAndGet(pass.seq, ::maxOf)
                }
            }
        }

        fun publish(state: ShieldedDisplayState, held: Boolean): Boolean = synchronized(readyMonitor) {
            if (!isCurrentSessionLocked(sessionGeneration)) return@synchronized false
            _displayState.value = state
            _shieldedBalanceHeld.value = held
            true
        }

        fun endHold() {
            holdWindow?.cancel()
            holdWindow = null
            holdTicket = 0L
            holdKind = null
        }

        try {
            combine(
                observeShieldedBalance(),
                _spendReconciling,
                windowEnded,
                offeredPass,
                ::DisplayHoldInputs
            ).retryWhen { e, attempt ->
                if (e is CancellationException) return@retryWhen false
                log.warn("shielded display balance unreadable; retrying ({})", safeErrorSummary(e))
                // Fail closed while unreadable; the hold itself (baseline, ticket, deadline) stays.
                if (!publish(ShieldedDisplayState.Unreadable, held = false)) return@retryWhen false
                delay(displayReadRetryDelayMs(attempt))
                true
            }.catch { e ->
                // Not retried: this runtime is gone (or the collector is cancelled); end quietly.
                if (e is CancellationException) throw e
            }.collect { (reading, reconciling, ended, pass) ->
                val kind = holdKind
                // A pass that read above zero can't explain a zero reading (it is an
                // earlier pass's result): for the zero it is no result yet.
                val unmatched = pass?.takeIf { it.seq > matchedSeq && it.readZero }
                val passSignal = when {
                    unmatched == null -> ShieldedPassSignal.NONE
                    unmatched.spentToZero -> ShieldedPassSignal.SPENT_TO_ZERO
                    else -> ShieldedPassSignal.OTHER
                }
                val decision = decideShieldedDisplay(
                    storeReading = reading,
                    reconciling = reconciling,
                    lastPublished = lastPublished,
                    hold = kind,
                    holdWindowEnded = kind != null && ended == holdTicket,
                    passSignal = passSignal
                )
                // A result explains the one zero it is judged with, never a later one.
                if (unmatched != null && reading.isZero) {
                    matchedSeq = unmatched.seq
                    retiredPassSeq.accumulateAndGet(unmatched.seq, ::maxOf)
                }
                when (decision) {
                    // Republished, so a recovery from an unreadable store shows the held value again.
                    ShieldedDisplayDecision.KEEP_HOLDING ->
                        lastPublished?.let { publish(ShieldedDisplayState.Shown(it), held = true) }
                    ShieldedDisplayDecision.PENDING -> publish(ShieldedDisplayState.Pending, held = false)
                    ShieldedDisplayDecision.START_HOLD, ShieldedDisplayDecision.START_PASS_HOLD -> {
                        val held = lastPublished ?: return@collect
                        // An AWAITING_PASS grace becomes the hold, with a fresh window.
                        if (kind != null) endHold()
                        val ticket = ++tickets
                        if (!publish(ShieldedDisplayState.Shown(held), held = true)) return@collect
                        holdKind = if (decision == ShieldedDisplayDecision.START_HOLD) {
                            log.info("holding the shielded balance through a transient post-spend zero")
                            ShieldedHoldKind.RECONCILIATION
                        } else {
                            log.info("holding the shielded balance through a zero from a pass that spent notes")
                            ShieldedHoldKind.PASS_EVIDENCE
                        }
                        holdTicket = ticket
                        holdWindow = launch { runDisplayHoldWindow(ticket, windowEnded) }
                    }
                    ShieldedDisplayDecision.AWAIT_PASS_RESULT -> {
                        val held = lastPublished ?: return@collect
                        val ticket = ++tickets
                        if (!publish(ShieldedDisplayState.Shown(held), held = true)) return@collect
                        holdKind = ShieldedHoldKind.AWAITING_PASS
                        holdTicket = ticket
                        holdWindow = launch {
                            delay(passResultGraceMs)
                            windowEnded.value = ticket
                        }
                    }
                    ShieldedDisplayDecision.PUBLISH -> {
                        if (kind != null) endHold()
                        if (publish(ShieldedDisplayState.Shown(reading), held = false)) lastPublished = reading
                    }
                }
            }
        } finally {
            passGrace.cancel()
        }
    }

    /**
     * The bounded window of one display hold (see [runDisplayHold]), run in the hold's own
     * job; ends by publishing [ticket]. A fixed deadline, [displayHoldWindowMs] after no local
     * spend is in flight (iOS only ever sees the zero after the spend returned): nothing in it
     * forces a pass or waits on the network. Cancelling the hold's job (release, teardown)
     * ends it without publishing.
     */
    private suspend fun runDisplayHoldWindow(ticket: Long, windowEnded: MutableStateFlow<Long>) {
        _localSpendInFlight.first { !it }
        delay(displayHoldWindowMs)
        log.info("shielded display hold window ended; publishing the store reading")
        windowEnded.value = ticket
    }

    /**
     * The iOS freshness watchdog ([ShieldedSyncFreshnessPolicy]) for the runtime
     * just published: while the app is in the foreground, force a pass on each
     * entry when the last full scan is over 30 s old, then every
     * [watchdogIntervalMs] when it is over 90 s old. In the background nothing
     * runs ([collectLatest] cancels the loop on the foreground → background
     * edge). Idempotent and scoped to [sweepScope]; [tearDownReadyState] (so
     * [stop], and a wallet wipe through it) cancels it. Caller holds
     * [readyMonitor] with this runtime published.
     */
    private fun startFreshnessWatchdog() {
        val scope = sweepScope ?: return
        if (freshnessJob?.isActive == true) return
        val sessionGeneration = readyGeneration.get()
        val monitoringStartedAtMs = elapsedRealtime()
        freshnessJob = scope.launch {
            foreground().collectLatest { visible ->
                if (!visible) return@collectLatest
                refreshShieldedIfStale(sessionGeneration, monitoringStartedAtMs, onForeground = true)
                while (true) {
                    delay(watchdogIntervalMs)
                    refreshShieldedIfStale(sessionGeneration, monitoringStartedAtMs, onForeground = false)
                }
            }
        }
    }

    /** One watchdog check; forces at most one pass at a time. An unreadable syncing flag forces nothing. */
    private suspend fun refreshShieldedIfStale(sessionGeneration: Int, monitoringStartedAtMs: Long, onForeground: Boolean) {
        if (!synchronized(readyMonitor) { isCurrentSessionLocked(sessionGeneration) }) return
        val syncing = try {
            source.isShieldedSyncing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("shielded freshness check skipped: syncing state unreadable ({})", safeErrorSummary(e))
            return
        }
        val now = elapsedRealtime()
        val lastScan = lastFullScanAtMs
        val inFlight = freshnessRefreshInFlight.get()
        val stale = if (onForeground) {
            ShieldedSyncFreshnessPolicy.shouldRefreshOnForeground(now, lastScan, monitoringStartedAtMs, syncing, inFlight)
        } else {
            ShieldedSyncFreshnessPolicy.shouldRefreshForWatchdog(now, lastScan, monitoringStartedAtMs, syncing, inFlight)
        }
        if (!stale || !freshnessRefreshInFlight.compareAndSet(false, true)) return
        try {
            log.info("shielded balance is stale ({}); forcing a pass", if (onForeground) "foreground" else "watchdog")
            forcedShieldedSync(sessionGeneration)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("forced shielded freshness pass failed ({})", safeErrorSummary(e))
        } finally {
            freshnessRefreshInFlight.set(false)
        }
    }

    override suspend fun isFundingNoteAnchoredForDenomination(denomination: Dash): Boolean {
        // Snapshot read only — never force a bring-up here (the gate is polled
        // on every sync/balance emission). Not-ready → not anchored (fail-closed).
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return false
        return try {
            // Anchored = a recorded commitment-tree anchor, i.e. blockHeight > 0.
            // Require the confirmed unspent note set to cover the denomination:
            // a READY pool whose freshly-minted note is not yet anchored reads
            // false, holding the "still preparing" surface past READY.
            val anchoredCredits = walletAccountCredits(
                source.unspentAnchoredNotes(walletId).filter { it.blockHeight > 0 }
            )
            creditsToDash(anchoredCredits) >= denomination
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("funding-note anchor read failed; treating the note as not yet anchored", t)
            false
        }
    }

    override fun observeShieldedActivity(): Flow<List<ShieldedActivityEntry>> =
        observeShieldedActivityOrNotReady().map { it?.entries ?: emptyList() }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeShieldedActivityOrNotReady(): Flow<ShieldedActivitySnapshot?> =
        readyWalletIdHex.flatMapLatest { hex ->
            val walletId = hex?.let(::walletIdFromHex)
            if (hex == null || walletId == null) {
                flowOf(null)
            } else {
                source.observeActivity(walletId).map { rows ->
                    ShieldedActivitySnapshot(
                        walletIdHex = hex,
                        entries = rows.mapNotNull(::toShieldedActivityEntry)
                            .sortedByDescending { it.timestampMs }
                    )
                }
            }
        }

    override suspend fun counterpartyOwnership(
        walletIdHex: String,
        entry: ShieldedActivityEntry
    ): CounterpartyOwnership {
        val query = counterpartyQueryFor(entry, coreScriptToAddress)
        if (query is CounterpartyQuery.NotNeeded || query is CounterpartyQuery.Undecodable) {
            return CounterpartyOwnership.UNKNOWN
        }
        val walletId = walletIdFromHex(walletIdHex) ?: return CounterpartyOwnership.UNKNOWN
        return try {
            withContext(Dispatchers.IO) {
                when (query) {
                    is CounterpartyQuery.CoreAddress -> when {
                        !source.isOwnCoreAddress(walletId, query.address) -> CounterpartyOwnership.EXTERNAL
                        // Paid on Core already: the L1 row renders the withdrawal.
                        isOwnWithdrawalPaidOnCore(walletId, entry, query.address) ->
                            CounterpartyOwnership.OWN_PAID_ON_CORE
                        else -> CounterpartyOwnership.OWN
                    }
                    is CounterpartyQuery.PlatformAddressHash ->
                        ownOrExternal(source.isOwnPlatformAddress(walletId, query.hash))
                    is CounterpartyQuery.Identity -> ownOrExternal(source.isOwnIdentity(walletId, query.identityId))
                    else -> CounterpartyOwnership.UNKNOWN
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // A failed read is not an answer: the caller retries rather than
            // re-planning (and so deleting) the row on a guess.
            throw ShieldedStoreReadException(t)
        }
    }

    override suspend fun counterpartyOwnerships(
        walletIdHex: String,
        entries: List<ShieldedActivityEntry>
    ): Map<String, CounterpartyOwnership> {
        val walletId = walletIdFromHex(walletIdHex)
        return try {
            withContext(Dispatchers.IO) {
                val result = HashMap<String, CounterpartyOwnership>()
                val ownCoreAddress = HashMap<String, Boolean>()
                // Own withdrawals (non-failed) by destination: their payouts are matched once per address.
                val awaitingByAddress = LinkedHashMap<String, MutableList<String>>()
                for (entry in entries) {
                    val key = shieldedHistoryRowId(entry.accountIndex, entry.id)
                    val query = counterpartyQueryFor(entry, coreScriptToAddress)
                    result[key] = when {
                        walletId == null -> CounterpartyOwnership.UNKNOWN
                        query is CounterpartyQuery.CoreAddress -> {
                            val own = ownCoreAddress.getOrPut(query.address) {
                                source.isOwnCoreAddress(walletId, query.address)
                            }
                            if (own && entry.status != ShieldedActivityStatus.FAILED) {
                                awaitingByAddress.getOrPut(query.address) { mutableListOf() }.add(key)
                            }
                            ownOrExternal(own)
                        }
                        query is CounterpartyQuery.PlatformAddressHash ->
                            ownOrExternal(source.isOwnPlatformAddress(walletId, query.hash))
                        query is CounterpartyQuery.Identity ->
                            ownOrExternal(source.isOwnIdentity(walletId, query.identityId))
                        else -> CounterpartyOwnership.UNKNOWN
                    }
                }
                if (walletId != null) {
                    for ((address, keys) in awaitingByAddress) {
                        val receipts = source.coreReceiptsTo(walletId, address)
                        if (receipts.isEmpty()) continue
                        // Paid on Core already: the L1 row renders the withdrawal.
                        val paid = withdrawalsPaidOnCoreTo(address, receipts, entries)
                        keys.filter { it in paid }.forEach { result[it] = CounterpartyOwnership.OWN_PAID_ON_CORE }
                    }
                }
                result
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // A failed read is not an answer: the caller retries rather than
            // re-planning (and so deleting) the rows on a guess.
            throw ShieldedStoreReadException(t)
        }
    }

    /**
     * Whether a wallet receipt on the own Core [address] pays [entry] (dashwallet-ios
     * `hasMatchingCoreReceipt`), with every other own, non-failed withdrawal to it in the
     * store competing for the receipts ([withdrawalsPaidOnCoreTo]). A failed withdrawal is
     * never paid (its status is the SDK's; a later scan may correct it). Store reads; a
     * failure propagates (the caller maps it to [ShieldedStoreReadException]).
     */
    private suspend fun isOwnWithdrawalPaidOnCore(
        walletId: ByteArray,
        entry: ShieldedActivityEntry,
        address: String
    ): Boolean {
        if (entry.status == ShieldedActivityStatus.FAILED) return false
        val receipts = source.coreReceiptsTo(walletId, address)
        if (receipts.isEmpty()) return false
        val entryKey = shieldedHistoryRowId(entry.accountIndex, entry.id)
        val siblings = source.observeActivity(walletId).first()
            .mapNotNull(::toShieldedActivityEntry)
            .filterNot { shieldedHistoryRowId(it.accountIndex, it.id) == entryKey }
        // The entry itself competes even when the store's list no longer has it.
        return entryKey in withdrawalsPaidOnCoreTo(address, receipts, siblings + entry)
    }

    /**
     * Which of [entries]' own, non-failed withdrawals to the Core [address] the wallet's
     * [receipts] on it pay — one payout settles at most one withdrawal
     * ([withdrawalsPaidOnCore]). Returns their row ids. Pure. Duplicate keys keep the last.
     */
    private fun withdrawalsPaidOnCoreTo(
        address: String,
        receipts: List<CoreReceiptCandidate>,
        entries: List<ShieldedActivityEntry>
    ): Set<String> {
        val awaiting = entries.asSequence()
            .filter { it.status != ShieldedActivityStatus.FAILED }
            .filter { sibling ->
                val query = counterpartyQueryFor(sibling, coreScriptToAddress)
                query is CounterpartyQuery.CoreAddress && query.address == address
            }
            .associateBy { shieldedHistoryRowId(it.accountIndex, it.id) }
        val withdrawals = awaiting.map { (key, e) ->
            AwaitingCoreReceipt(key, e.timestampMs, expectedWithdrawalPayoutsDuffs(e.amountCredits))
        }
        return withdrawalsPaidOnCore(withdrawals, receipts)
    }

    private fun ownOrExternal(own: Boolean) =
        if (own) CounterpartyOwnership.OWN else CounterpartyOwnership.EXTERNAL

    override suspend fun ownShieldLockNoteCredits(walletIdHex: String): List<Long> {
        val walletId = walletIdFromHex(walletIdHex) ?: return emptyList()
        val (amountsDuffs, shieldFeeCredits) = try {
            withContext(Dispatchers.IO) {
                val amounts = source.walletShieldLockAmountsDuffs(walletId)
                // The fee is only needed (and only read) when there is a lock to price.
                amounts to (if (amounts.isEmpty()) 0L else source.estimateShieldFeeCredits())
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Unreadable is not "no locks": the caller keeps its rows and retries.
            throw ShieldedStoreReadException(t)
        }
        return shieldLockNoteCredits(amountsDuffs, shieldFeeCredits)
    }

    override suspend fun notePositionsByCmx(walletIdHex: String): Map<String, Long> {
        val walletId = walletIdFromHex(walletIdHex) ?: return emptyMap()
        return try {
            withContext(Dispatchers.IO) {
                source.observeAllNotes(walletId).first()
                    .associate { note -> note.cmx.joinToString("") { "%02x".format(it) } to note.position }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw ShieldedStoreReadException(t)
        }
    }

    override suspend fun lastScannedNotePosition(walletIdHex: String): Long? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        return try {
            withContext(Dispatchers.IO) {
                // The next index to scan, so the last one scanned is one below. 0 counts only
                // when a completed scan found the tree empty: a rescan rewinds to 0 too.
                source.lastSyncedNoteIndex(walletId, DEFAULT_SHIELDED_ACCOUNT)
                    ?.takeIf { it > 0 || source.completedEmptyScan(walletId, DEFAULT_SHIELDED_ACCOUNT) }
                    ?.minus(1)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw ShieldedStoreReadException(t)
        }
    }

    override suspend fun noteValuesByCmx(walletIdHex: String): ShieldedNoteValues {
        val walletId = walletIdFromHex(walletIdHex) ?: return ShieldedNoteValues.EMPTY
        return try {
            withContext(Dispatchers.IO) {
                val own = source.observeAllNotes(walletId).first()
                    .associate { note -> wireHexOf(note.cmx) to note.value }
                val outgoing = source.observeOutgoingNotes(walletId).first()
                    .associate { note -> wireHexOf(note.cmx) to note.value }
                ShieldedNoteValues(own, outgoing)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw ShieldedStoreReadException(t)
        }
    }

    override suspend fun ownShieldedDefaultAddress(walletIdHex: String): ByteArray? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val raw = try {
            withContext(Dispatchers.IO) { source.shieldedDefaultAddress(walletId) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw ShieldedStoreReadException(t)
        }
        // A ready wallet has a bound address: unbound is not an answer either.
        return raw ?: throw ShieldedStoreReadException(IllegalStateException("shielded address unbound"))
    }

    override suspend fun ownIdentityShieldedAddresses(walletIdHex: String): Map<Int, ByteArray> {
        val walletId = walletIdFromHex(walletIdHex) ?: return emptyMap()
        return try {
            withContext(Dispatchers.IO) {
                source.storedIdentityShieldedAccounts(walletId).associateWith { account ->
                    // The bind takes in every stored account, so unbound means not yet: no answer.
                    checkNotNull(source.runningShieldedDefaultAddress(walletId, account)) {
                        "identity shielded address unbound"
                    }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw ShieldedStoreReadException(t)
        }
    }

    override suspend fun shieldedReceiveAddress(): String? {
        if (!ensureShieldedReady()) return null
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            source.shieldedDefaultAddress(walletId)
                ?.let { raw -> encodeOrchardAddress(raw, displayHrp()) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("failed to derive the shielded receive address", t)
            null
        }
    }

    override suspend fun platformReceiveAddress(): String? {
        if (!ensureShieldedReady()) return null
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            // A pending Core → Platform funding's own addresses and an in-flight self-unshield's
            // destination are skipped; unreadable → null. Under the selection lock, so it never
            // reads the reservations before an unshield's pick and the rows after it.
            selfPaymentAddressLock.withLock {
                source.unusedPlatformAddressOrNull(walletId, reservedOwnPlatformHashes())
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("failed to read the platform receive address", t)
            null
        }
    }

    /** The hold is never released: see [heldSelfPaymentHashes]. */
    override suspend fun <T> withHeldOwnPlatformAddress(
        walletIdHex: String,
        block: suspend (address: String?) -> T
    ): T {
        val held = walletIdFromHex(walletIdHex)?.let { walletId ->
            try {
                pickAndHoldOwnPlatformAddress(walletId)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("failed to read the wallet's own platform address", t)
                null
            }
        }
        // A row that is not P2PKH cannot be held: refused like no row at all.
        val hashHex = held?.reservationHashHex
        // Held for the process lifetime, whatever [block] returns or throws.
        return block(held?.address?.takeIf { hashHex != null })
    }

    override suspend fun shieldFromCredits(amount: Dash, expectedWalletIdHex: String?): SdkWriteResult<Unit> =
        shieldFromCreditsInternal(amount, expectedWalletIdHex)

    private suspend fun shieldFromCreditsInternal(amount: Dash, expectedWalletIdHex: String?): SdkWriteResult<Unit> =
        runShieldedWrite("shieldFromCredits", amount, expectedWalletIdHex) { walletId, credits ->
            source.shield(walletId, credits)
        }.alsoResyncPlatform()

    /**
     * A Platform-address side that was submitted or may have been: schedule the Platform-address
     * resync (iOS `schedulePlatformResync`). Only on the own-address writes ([shieldFromCredits],
     * [unshieldToCredits]), whose callers (the invite overage top-up, the Internal Platform ↔
     * Shielded transfers of [InternalTransferServiceImpl]) bypass External Send. The
     * address-taking [shieldFromCreditsToAddress] / [unshieldToPlatformAddress] are reached only
     * through [ExternalSendServiceImpl] (External Send and the Advanced-mode transfers it serves),
     * whose `send` schedules it when the Platform side is this wallet's ([changesPlatformBalance]:
     * a Platform source, or a known own destination; a third party's address is left to the
     * ordinary cadence), so each route schedules at most once.
     */
    private fun <T> SdkWriteResult<T>.alsoResyncPlatform(): SdkWriteResult<T> = also {
        if (it is SdkWriteResult.NotBroadcast) return@also
        try {
            onPlatformBalanceChanged()
        } catch (e: Exception) {
            log.warn("platform address resync not scheduled ({})", safeErrorSummary(e))
        }
    }

    // ── Dash Wallet → Shielded (Type 18, staged) ──────────────────────

    /**
     * Serializes [shieldFromWallet] and the retry sweep so a resume can't
     * race a fresh fund (mirrors the Rust-side per-wallet `shield_guard`,
     * but also keeps our before/after tracked-lock evidence coherent).
     */
    private val walletShieldMutex = Mutex()

    /**
     * Per-process resume attempts per outpoint (each costs a ~30s proof). Replaced on
     * [resetForWalletWipe]: a running sweep keeps counting into the map it started with.
     */
    @Volatile
    private var resumeAttempts = ConcurrentHashMap<String, Int>()

    override fun resetForWalletWipe() {
        resumeAttempts = ConcurrentHashMap()
    }

    override suspend fun isWalletShieldingAvailable(): Boolean =
        isEnabled() && isL1FundingFlagOn() &&
            evaluateWalletFundingGate(safeProgress()).allowed

    override suspend fun isMixedFundsShieldingAvailable(): Boolean =
        isEnabled() && isL1FundingFlagOn() &&
            evaluateWalletFundingGate(safeProgress().copy(firstSyncDone = false)).allowed

    override fun observeWalletShieldingAvailable(): Flow<Boolean> =
        l1ProgressFlow()
            .map { progress ->
                // Same gate as isWalletShieldingAvailable(), re-derived per
                // progress emission so an open screen unblocks the instant
                // the SDK engine's filter scan catches up to the chain tip.
                // Flags-off inert: both reads short-circuit to false and the
                // progress flow itself stays IDLE while the shadow is not
                // running.
                isEnabled() && isL1FundingFlagOn() &&
                    evaluateWalletFundingGate(progress).allowed
            }
            .distinctUntilChanged()

    override suspend fun shieldFromWallet(
        amount: Dash,
        expectedWalletIdHex: String?
    ): SdkWriteResult<ShieldFromWalletOutcome> =
        shieldFromWalletInternal(amount, fundingPath = null, expectedWalletIdHex = expectedWalletIdHex)

    /** Tracked locks with [PendingWalletShieldLock.platformConsumed] applied; unreadable → none (fail closed). */
    private suspend fun trackedShieldLocks(walletId: ByteArray): List<PendingWalletShieldLock> {
        val locks = source.walletShieldLocks(walletId)
        val consumed = platformConsumedOutpoints()
        if (consumed.isEmpty()) return locks
        return locks.map { if (it.outPointHex in consumed) it.copy(platformConsumed = true) else it }
    }

    private suspend fun platformConsumedOutpoints(): Set<String> = try {
        dashPayConfig.getPreservingErrors(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED).orEmpty()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("Platform-consumed shield-lock record unreadable; treating every lock as pending", t)
        emptySet()
    }

    /** Durably record [outPointHex]; only called under [walletShieldMutex]. A failure records nothing. */
    private suspend fun recordPlatformConsumed(outPointHex: String) {
        try {
            val current = dashPayConfig.getPreservingErrors(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED).orEmpty()
            dashPayConfig.set(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED, current + outPointHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("could not record shield lock {} as Platform-consumed; it stays pending", outPointHex, t)
        }
    }

    /**
     * Drop [outPointHexes] from the Platform-consumed record: their lock was resumed successfully or
     * its row reached Consumed (4), so the unauthenticated answer no longer stands. Only called under
     * [walletShieldMutex]. A failure keeps the record (the lock is only retried less, never settled).
     */
    private suspend fun forgetPlatformConsumed(outPointHexes: Collection<String>) {
        if (outPointHexes.isEmpty()) return
        try {
            val current = dashPayConfig.getPreservingErrors(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED).orEmpty()
            if (current.none { it in outPointHexes }) return
            dashPayConfig.set(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED, current - outPointHexes.toSet())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("could not clear the Platform-consumed record of {}", outPointHexes, t)
        }
    }

    /** The send-all union ([outputsAppLocked]) narrowed on the dashj side to the CoinJoin keychain. */
    private fun coinJoinOutputsLocked(): Boolean =
        seamOutputLockRegistry.outputsAppLocked("shieldMixedFundsFromWallet", hasAppLockedCoinJoinOutputs)

    override suspend fun shieldMixedFundsFromWallet(
        amount: Dash,
        coinJoinAccountPath: String,
        expectedWalletIdHex: String,
        onSubmitting: suspend () -> Unit
    ): SdkWriteResult<ShieldFromWalletOutcome> = shieldFromWalletInternal(
        amount, fundingPath = coinJoinAccountPath, expectedWalletIdHex = expectedWalletIdHex,
        onSubmitting = onSubmitting
    )

    /**
     * The one staged Type-18 pipeline behind both [shieldFromWallet]
     * (`fundingPath == null` → the unmixed BIP44 account, today's behavior)
     * and [shieldMixedFundsFromWallet] (an explicit account-level path →
     * that ONE account). Everything else — gate, fee floor, mutex, tracked-
     * lock evidence, failure classification — is identical by construction,
     * so the mixed-funds migration inherits the hardened contract instead of
     * duplicating it.
     */
    private suspend fun shieldFromWalletInternal(
        amount: Dash,
        fundingPath: String?,
        expectedWalletIdHex: String? = null,
        onSubmitting: suspend () -> Unit = {},
        /**
         * An external Orchard recipient (raw 43 bytes) instead of the wallet's own default
         * address — [shieldFromWalletToAddress]. Changes the stage (b) classification, see
         * [classifyWalletShieldFailure].
         */
        externalRecipientRaw43: ByteArray? = null,
        /**
         * [externalRecipientRaw43] is the wallet's own Identity Shielded address, proved by the
         * SDK: classified as a shield into the default address is.
         */
        recipientIsOwn: Boolean = false,
        /**
         * Receives the display txid of the lock this call built, after a COMPLETED attempt,
         * when it can be identified (best-effort; [shieldFromWalletToAddress]). Never throws.
         */
        onLockTxId: (String) -> Unit = {}
    ): SdkWriteResult<ShieldFromWalletOutcome> {
        val operation = if (fundingPath == null) "shieldFromWallet" else "shieldMixedFundsFromWallet"
        if (!isEnabled()) return SdkWriteResult.NotBroadcast("flag off")
        if (!isL1FundingFlagOn()) {
            return notBroadcast(operation, "L1 shadow flag off", null)
        }
        if (!amount.isPositive) {
            return notBroadcast(operation, "non-positive amount", null)
        }
        // A shield from the wallet builds a fresh asset lock: refuse it while an uncertain
        // payment's inputs are exposed (fails closed). Nothing is spent; retry-safe.
        val fundingBlocked = try {
            freshFundingBlocked()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("could not check for unprotected pending payments; refusing $operation", t)
            true
        }
        if (fundingBlocked) return notBroadcast(operation, L1_PENDING_PAYMENT_UNPROTECTED_REASON, null)

        // Preflights — nothing has been submitted if any of this fails.
        if (!ensureShieldedReadyInner()) {
            return notBroadcast(operation, "shielded runtime not ready", null)
        }
        val walletIdHex = readyWalletIdHex.value
            ?: return notBroadcast(operation, "shielded runtime not ready", null)
        if (expectedWalletIdHex != null && !walletIdHex.equals(expectedWalletIdHex, ignoreCase = true)) {
            return notBroadcast(operation, "the shielded runtime is bound to another wallet", null)
        }
        val walletId = walletIdFromHex(walletIdHex)
            ?: return notBroadcast(operation, "shielded runtime not ready", null)

        // Funding gate: the SDK builds the lock from its OWN SPV wallet,
        // so require live evidence that its scan is caught up to the chain
        // tip (SDK-only preconditions — see evaluateWalletFundingGate).
        // The mixed-funds shield drains its whole account: the amount is whatever the account
        // holds when it runs, so it needs the scan at the tip even after the wallet's first
        // scan, like a send-all (pre-review, 2026-11-19). A shield of a fixed amount follows
        // the relaxed rule.
        val gate = safeProgress().let { progress ->
            evaluateWalletFundingGate(if (fundingPath != null) progress.copy(firstSyncDone = false) else progress)
        }
        if (!gate.allowed) {
            return notBroadcast(operation, "L1 funding gate closed: ${gate.reason}", null)
        }

        // Fee-floor preflight: the recipient receives `lock − pool fee`
        // (pool fee = flat shielded fee + the protocol's asset-lock base
        // cost); Rust refuses a lock at or below the fee, but only AFTER
        // our own gate — reject here so that path is never exercised.
        val poolFeeDuffs = try {
            ceilCreditsToDuffs(source.estimateShieldFeeCredits()) + ASSET_LOCK_BASE_COST_DUFFS
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast(operation, "shield fee estimate failed", t)
        }
        if (amount.duffs <= poolFeeDuffs) {
            return notBroadcast(
                operation, "amount does not cover the shield pool fee ($poolFeeDuffs duffs)", null
            )
        }

        val recipient = externalRecipientRaw43 ?: try {
            source.shieldedDefaultAddress(walletId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast(operation, "shielded address lookup failed", t)
        } ?: return notBroadcast(operation, "wallet has no bound shielded address", null)

        // Do not queue a fresh CoinJoin drain behind a recovery sweep. A
        // persisted CoinJoin-funded lock already owns those inputs, even if
        // the balance snapshot still includes them until confirmation. An
        // unrelated BIP44 shield lock holds its own inputs and does not block.
        if (fundingPath != null) {
            val pending = try {
                trackedShieldLocks(walletId).any { it.blocksFreshDrain }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return notBroadcast(operation, "cannot read the tracked asset-lock state", t)
            }
            if (pending) return SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY)
            if (coinJoinOutputsLocked()) {
                return notBroadcast(operation, "the CoinJoin account holds app-locked outputs", null)
            }
        }

        return walletShieldMutex.withLock {
            // Ensure the SDK's SPV is live immediately before spending: the
            // asset lock is built+broadcast through it, and in this interim
            // architecture that SPV is only the L1 shadow sync, which
            // lifecycle teardown and the recovery paths stop. The funding
            // gate proved the shadow was SYNCED at the last probe, but the
            // SPV can be stopped between that probe and here — the live
            // "SPV client not started" broadcast failure. Restart it in
            // place (no reset) so the broadcast has a running client; if it
            // can't be brought up, this is a clean, retryable NotBroadcast
            // (nothing was submitted). See [ensureL1SpvRunning] / SDK #4065.
            if (!ensureL1SpvRunning()) {
                return notBroadcast(operation, "L1 sync not running", null)
            }

            // Arm the parity self-spend grace BEFORE the attempt (see the
            // [noteSelfSpendBroadcast] seam doc): the asset lock is a
            // self-spend whose inputs the SDK doesn't debit until it
            // confirms, and without the grace the inflated-balance decider
            // hard-resets the shadow state right after a clean shield.
            noteSelfSpendBroadcast()

            // Evidence baseline: the tracked shielded-top-up locks BEFORE
            // the attempt. Refuse to spend if it cannot be read — the
            // post-failure classification below depends on it.
            val lockedBefore = try {
                val locks = trackedShieldLocks(walletId)
                if (fundingPath != null && locks.any { it.blocksFreshDrain }) {
                    return SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY)
                }
                locks.map { it.outPointHex }.toHashSet()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return notBroadcast(operation, "cannot read the tracked asset-lock state", t)
            }
            // Re-checked right before the native drain.
            if (fundingPath != null && coinJoinOutputsLocked()) {
                return notBroadcast(operation, "the CoinJoin account holds app-locked outputs", null)
            }
            // The runtime may have rebound since the preflight: spend only from the wallet checked above.
            if (!walletIdHex.equals(readyWalletIdHex.value, ignoreCase = true)) {
                return notBroadcast(operation, "the shielded runtime rebound to another wallet", null)
            }

            // The pending reconciliation is durable before anything is submitted — and before the
            // caller's submission checkpoint, so a spend that cannot be recorded leaves no
            // "submitted" record behind. Ended exactly once, on every path ([endSpend]).
            val spendStartedAtMs = clock()
            if (!beginLocalSpend(spendStartedAtMs)) {
                return notBroadcast(operation, "could not record the pending spend", null)
            }
            var spendOpen = true
            suspend fun endSpend() {
                if (spendOpen) {
                    spendOpen = false
                    endLocalSpend(spendStartedAtMs)
                }
            }
            try {
                // The funding gate is asked again under the shared selection lock, held through the
                // checkpoint and the build (review 4309551218): a resubmission's reactivation cannot
                // slip in between, and a wallet wipe waits for the native call to return. A refusal
                // comes before the checkpoint, so nothing is recorded as submitted. A wipe that
                // cancels the hold after the checkpoint leaves the outcome unknown (Ambiguous),
                // never a cancellation ([wipeCancelledWriteResult]).
                fundingSelection.withSharedSubmission<
                    de.schildbach.wallet.payments.FundingSelectionLock.Selected<SdkWriteResult<ShieldFromWalletOutcome>>?
                    >(
                    refused = { null },
                    cancelled = { e, submitted ->
                        de.schildbach.wallet.payments.FundingSelectionLock.Selected(
                            wipeCancelledWriteResult(operation, null, e, submitted)
                        )
                    }
                ) { mark ->
                    val blocked = try {
                        freshFundingBlocked()
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        true
                    }
                    if (blocked) return@withSharedSubmission null
                    de.schildbach.wallet.payments.FundingSelectionLock.Selected(
                    // The caller's durable submission checkpoint: from here on the
                    // native call may broadcast, so a caller interrupted after this
                    // point can no longer infer non-submission. A failed write means
                    // nothing is submitted. The CoinJoin drain (the only checkpointed
                    // route) then runs to completion: a cancellation in between would
                    // leave a "submitted" record for a shield that never went out.
                    withContext(if (fundingPath != null) NonCancellable else EmptyCoroutineContext) {
                        try {
                            onSubmitting()
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            return@withContext notBroadcast(operation, "could not record the submission checkpoint", t)
                        }
                        mark.submitting()

                        // The single staged attempt: (a) build+broadcast the L1 asset
                        // lock from the SDK wallet, (b) Halo 2 proof + Type 18 submit.
                        try {
                            try {
                                if (fundingPath == null) {
                                    source.fundFromAssetLock(walletId, recipient, amount.duffs)
                                } else {
                                    // SINGLE-ACCOUNT DRAIN of the DIP-9 CoinJoin account into
                                    // the lock: no BIP44 inputs, no transparent change.
                                    source.fundFromAssetLockFromAccount(walletId, recipient, amount.duffs, fundingPath)
                                }
                            } finally {
                                endSpend()
                            }
                            // No refresh here, as in [runShieldedWrite]: [endSpend] started the
                            // settlement passes, and the user is waiting on the send screen.
                            // The new lock is the outPointHex absent from lockedBefore; its txid
                            // part (before ':') is ALREADY display hex (AssetLockEntity keys on
                            // display). It is reported to [onLockTxId] (External Send's result
                            // screen). Its history row is classified from the recipient the SDK
                            // recorded with the lock row ([classifyShieldLock]).
                            val lockTxId = try {
                                source.walletShieldLocks(walletId)
                                    .map { it.outPointHex }
                                    .firstOrNull { it !in lockedBefore }
                                    ?.substringBefore(':')
                                    ?.takeIf { it.length == 64 }
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                log.warn("shield funding lock could not be identified ({})", safeErrorSummary(t))
                                null
                            }
                            lockTxId?.let(onLockTxId)
                            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            classifyWalletShieldFailure(
                                operation, walletId, lockedBefore, t,
                                externalRecipient = externalRecipientRaw43 != null && !recipientIsOwn
                            )
                        }
                    }
                    )
                }?.value ?: notBroadcast(operation, L1_PENDING_PAYMENT_UNPROTECTED_REASON, null)
            } finally {
                endSpend()
            }
        }
    }

    /**
     * Post-failure classification of a [shieldFromWallet] attempt, by
     * EVIDENCE first: a new tracked lock row proves stage (a) happened
     * (the row is written before broadcast Rust-side), so the failure is
     * stage (b) and the sweep will finish it. Only when no new row exists
     * does the shared error decision table decide, and its definitive
     * pre-broadcast codes map to NotBroadcast; everything else stays
     * Ambiguous because the SDK's persistence bridge is asynchronous —
     * the absence of a row is NOT proof that no lock was broadcast.
     */
    private suspend fun classifyWalletShieldFailure(
        operation: String,
        walletId: ByteArray,
        lockedBefore: Set<String>,
        failure: Throwable,
        /**
         * The lock pays someone else ([shieldFromWalletToAddress]). The resume sweep pays the
         * recipient the SDK recorded for the lock, so SHIELD_PENDING_RETRY ("the payment
         * finishes automatically") is reported only when stage (b) provably did not submit; a
         * stage (b) failure that may have reached Platform stays Ambiguous.
         */
        externalRecipient: Boolean = false
    ): SdkWriteResult<ShieldFromWalletOutcome> {
        val newLocks = try {
            trackedShieldLocks(walletId).filter { it.outPointHex !in lockedBefore && it.resumable }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error("shielded {} failed and the tracked-lock evidence is unreadable ({})", operation, safeErrorSummary(failure))
            return SdkWriteResult.Ambiguous(failure)
        }
        if (newLocks.isNotEmpty() && externalRecipient &&
            classifyBroadcastFailure(failure) !is SdkWriteResult.NotBroadcast
        ) {
            log.error(
                "shielded {}: the L1 asset lock is out and the shield transition to the external " +
                    "recipient may have been submitted — outcome unconfirmed; if it was not, the " +
                    "pending-shield sweep completes it to the recorded recipient ({})",
                operation,
                safeErrorSummary(failure)
            )
            return SdkWriteResult.Ambiguous(failure)
        }
        if (newLocks.isNotEmpty()) {
            log.error(
                "shielded {}: the L1 asset lock is out ({} tracked outpoint(s)) but the shield " +
                    "transition did not complete — it will be resumed automatically ({})",
                operation,
                newLocks.size,
                safeErrorSummary(failure)
            )
            return SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY)
        }
        return when (val classified = classifyBroadcastFailure(failure)) {
            is SdkWriteResult.NotBroadcast -> {
                log.warn("shielded {} rejected pre-broadcast (no lock tracked) ({})", operation, safeErrorSummary(failure))
                classified
            }
            else -> {
                log.error(
                    "shielded {} outcome unconfirmed and no lock tracked (yet) — the pending-shield " +
                        "sweep recovers any lock once the SDK persists it ({})",
                    operation,
                    safeErrorSummary(failure)
                )
                SdkWriteResult.Ambiguous(failure)
            }
        }
    }

    override suspend fun resumePendingWalletShields(): Int {
        if (!isEnabled()) return 0
        if (!ensureShieldedReadyInner()) return 0
        return resumePendingWalletShieldsInner()
    }

    override suspend fun resumePendingWalletShieldsOnUserRequest(): Int {
        if (!isEnabled()) return 0
        if (!ensureShieldedReadyInner()) return 0
        return resumePendingWalletShieldsInner(userRequested = true)
    }

    /**
     * The sweep body: resume every resumable ([PendingWalletShieldLock.resumable])
     * shielded-top-up lock, sequentially, isolating per-lock failures and
     * capping attempts per outpoint per process (each attempt costs a
     * ~30s proof). Requires the ready latch; does NOT require the L1
     * funding gate — the lock already exists, so completing the shield
     * spends nothing new and strands nothing.
     *
     * A lock Platform answered already-consumed ([PendingWalletShieldLock.retrySuppressed]) is
     * skipped by AUTOMATIC sweeps only: that answer is unauthenticated, so an explicit
     * [userRequested] retry resumes it again — the same tracked lock through the same recovery
     * call, never a new spend. A successful resume, or a row that reached Consumed, clears the
     * record; another already-consumed answer keeps it.
     */
    private suspend fun resumePendingWalletShieldsInner(userRequested: Boolean = false): Int {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return 0
        return walletShieldMutex.withLock {
            val attempted = resumeAttempts
            val pending = try {
                val locks = trackedShieldLocks(walletId)
                forgetPlatformConsumed(
                    locks.filter { it.platformConsumed && it.statusRaw == ASSET_LOCK_STATUS_CONSUMED }
                        .map { it.outPointHex }
                )
                locks.filter { it.resumable && (userRequested || !it.retrySuppressed) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("pending wallet-shield sweep: cannot read the tracked asset locks", t)
                return 0
            }
            if (pending.isEmpty()) return 0

            // The wallet's default address, looked up at most once per sweep and only when
            // needed: to resume a lock with no recorded recipient, and to tell whether a
            // resumed lock paid this wallet's own pool. Null when the lookup fails.
            var defaultLookedUp = false
            var cachedDefault: ByteArray? = null
            suspend fun defaultAddress(): ByteArray? {
                if (!defaultLookedUp) {
                    defaultLookedUp = true
                    cachedDefault = try {
                        source.shieldedDefaultAddress(walletId)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        log.warn("pending wallet-shield sweep: shielded address lookup failed", t)
                        null
                    }
                }
                return cachedDefault
            }

            // The identity's shielded account's default address (Identity Shielded, MO-1269),
            // looked up at most once per sweep and only for a lock that did not pay account 0:
            // a resumed Core → Identity Shielded transfer is an own-pool completion too.
            var identityLookedUp = false
            var cachedIdentity: ByteArray? = null
            suspend fun identityShieldedDefaultAddress(): ByteArray? {
                if (!identityLookedUp) {
                    identityLookedUp = true
                    cachedIdentity = runningIdentityShieldedDefaultAddressOrNull(walletId)
                }
                return cachedIdentity
            }

            var resumed = 0
            var resumedToOwnPool = 0
            for (lock in pending) {
                val attempts = attempted.getOrDefault(lock.outPointHex, 0)
                // An explicit user retry gets one attempt past the budget;
                // the counter still advances, so unattended sweeps stay capped.
                if (attempts >= MAX_RESUME_ATTEMPTS_PER_PROCESS && !userRequested) {
                    log.warn(
                        "pending wallet-shield lock {} skipped after {} failed attempts this " +
                            "process (retries resume on the next app start)",
                        lock.outPointHex, attempts
                    )
                    continue
                }
                val outPoint = parseOutPointHex(lock.outPointHex)
                if (outPoint == null) {
                    log.warn("pending wallet-shield lock has a malformed outpoint key; skipping")
                    continue
                }
                // The recipient the SDK recorded when it built the lock (an External Send's payee,
                // or this wallet's own address); only a lock tracked before recipients were
                // recorded falls back to the wallet's default address.
                val recipient = lock.shieldedRecipientRaw43 ?: defaultAddress()
                if (recipient == null) {
                    log.warn("pending wallet-shield lock {} not resumed: no shielded address to resume to", lock.outPointHex)
                    continue
                }
                // The pending reconciliation is durable before the resume
                // submits; if it can't be recorded the lock waits for a later
                // sweep (no attempt is spent).
                val spendStartedAtMs = clock()
                if (!beginLocalSpend(spendStartedAtMs)) {
                    log.warn("pending wallet-shield lock {} not resumed: the spend could not be recorded", lock.outPointHex)
                    continue
                }
                // Counted into the map this sweep started with ([resetForWalletWipe] replaces it).
                attempted[lock.outPointHex] = attempts + 1
                try {
                    try {
                        source.resumeFundFromAssetLock(walletId, outPoint.first, outPoint.second, recipient)
                    } finally {
                        endLocalSpend(spendStartedAtMs)
                    }
                    resumed++
                    if (lock.shieldedRecipientRaw43 == null ||
                        recipient.contentEquals(defaultAddress()) ||
                        identityShieldedDefaultAddress()?.contentEquals(recipient) == true
                    ) {
                        resumedToOwnPool++
                    }
                    log.info("pending wallet-shield lock {} resumed and consumed", lock.outPointHex)
                    // An earlier (unauthenticated) already-consumed answer no longer stands.
                    if (lock.platformConsumed) forgetPlatformConsumed(listOf(lock.outPointHex))
                    // Without this a shield completed via RESUME (interrupted
                    // stage (b)) sat on the ~60s tick before the balance appeared
                    // (observed live). Inline here, unlike the direct path, which
                    // leaves the refresh to the settlement passes [endLocalSpend]
                    // starts: the [walletShieldResumed] announcement below says the
                    // shielded balance is updated, and an explicit retry re-reads the
                    // amount when this sweep returns.
                    kickImmediateShieldedSync()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    if (isAssetLockAlreadyConsumed(t)) {
                        // Not a completion (our credit may not exist), but nothing left to resume.
                        log.warn(
                            "pending wallet-shield lock {}: Platform reports it already consumed",
                            lock.outPointHex
                        )
                        recordPlatformConsumed(lock.outPointHex)
                        continue
                    }
                    log.warn(
                        "pending wallet-shield lock {} resume failed (attempt {}); the lock stays " +
                            "tracked and is retried later",
                        lock.outPointHex, attempts + 1, t
                    )
                }
            }
            // The user was told this transfer "will finish automatically";
            // this sweep is the only place that knows it HAS, and it runs
            // with no UI attached — publish it so the app can say so (see
            // [walletShieldResumed]). tryEmit: announcing must never block
            // or fail the sweep.
            // Only locks that paid this wallet's own pool: an External Send's lock paid its
            // payee, and the announcement says the user's shielded balance is updated.
            if (resumedToOwnPool > 0 && !_walletShieldResumed.tryEmit(resumedToOwnPool)) {
                log.warn("pending wallet-shield completion event dropped ({} resumed)", resumedToOwnPool)
            }
            resumed
        }
    }

    private fun safeProgress(): ShadowSyncProgress = try {
        l1Progress()
    } catch (e: Exception) {
        log.warn("failed to read the SDK L1 sync progress; funding gate stays closed", e)
        ShadowSyncProgress.IDLE
    }

    private suspend fun isL1FundingFlagOn(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_L1_SHADOW; treating as off", e)
        false
    }

    override suspend fun transferShielded(
        toAddress: String,
        amount: Dash,
        memo: String?
    ): SdkWriteResult<Unit> = transferShieldedInternal(toAddress, amount, memo, expectedWalletIdHex = null)

    override suspend fun transferShieldedExternal(
        toAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> = transferShieldedInternal(toAddress, amount, memo = null, expectedWalletIdHex)

    override suspend fun withdrawToCoreExternal(
        addressBase58: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> = withdrawToCoreInternal(addressBase58, amount, expectedWalletIdHex)

    override suspend fun unshieldToPlatformAddress(
        toPlatformAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        val target = toPlatformAddress.trim()
        if (target.isEmpty()) {
            return notBroadcast("unshieldToPlatformAddress", "empty platform address", null)
        }
        return runShieldedWrite("unshieldToPlatformAddress", amount, expectedWalletIdHex) { walletId, credits ->
            source.unshield(walletId, target, credits)
        }
    }

    override suspend fun topUpIdentityFromShielded(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        if (identityId.size != IDENTITY_ID_LENGTH) {
            return notBroadcast("topUpIdentityFromShielded", "identity id is not 32 bytes", null)
        }
        val target = identityId.copyOf()
        return runShieldedWrite("topUpIdentityFromShielded", amount, expectedWalletIdHex) { walletId, credits ->
            source.identityTopUpFromPool(walletId, target, credits)
        }
    }

    override suspend fun shieldFromCreditsToAddress(
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        val recipientRaw43 = decodeOrchardAddress(toShieldedAddress, displayHrpSafe())
            ?: return notBroadcast("shieldFromCreditsToAddress", "malformed or wrong-network shielded address", null)
        return runShieldedWrite("shieldFromCreditsToAddress", amount, expectedWalletIdHex) { walletId, credits ->
            source.shieldToRecipient(walletId, recipientRaw43, credits)
        }
    }

    override suspend fun shieldFromIdentityToAddress(
        identityId: ByteArray,
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        if (identityId.size != IDENTITY_ID_LENGTH) {
            return notBroadcast("shieldFromIdentityToAddress", "identity id is not 32 bytes", null)
        }
        val recipientRaw43 = decodeOrchardAddress(toShieldedAddress, displayHrpSafe())
            ?: return notBroadcast("shieldFromIdentityToAddress", "malformed or wrong-network shielded address", null)
        val fromId = identityId.copyOf()
        return runShieldedWrite("shieldFromIdentityToAddress", amount, expectedWalletIdHex) { walletId, credits ->
            source.shieldFromIdentityToRecipient(walletId, fromId, recipientRaw43, credits)
        }
    }

    override suspend fun shieldFromIdentity(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        if (identityId.size != IDENTITY_ID_LENGTH) {
            return notBroadcast("shieldFromIdentity", "identity id is not 32 bytes", null)
        }
        val fromId = identityId.copyOf()
        return runShieldedWrite("shieldFromIdentity", amount, expectedWalletIdHex) { walletId, credits ->
            source.shieldFromIdentity(walletId, fromId, credits)
        }
    }

    override suspend fun shieldFromWalletToAddress(
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<ShieldToAddressOutcome> {
        val recipientRaw43 = decodeOrchardAddress(toShieldedAddress, displayHrpSafe())
            ?: return notBroadcast("shieldFromWallet", "malformed or wrong-network shielded address", null)
        val lockTxId = AtomicReference<String?>(null)
        return when (
            val result = shieldFromWalletInternal(
                amount,
                fundingPath = null,
                expectedWalletIdHex = expectedWalletIdHex,
                externalRecipientRaw43 = recipientRaw43,
                onLockTxId = { lockTxId.set(it) }
            )
        ) {
            is SdkWriteResult.Broadcast -> SdkWriteResult.Broadcast(
                ShieldToAddressOutcome(
                    result.value,
                    lockTxId.get().takeIf { result.value == ShieldFromWalletOutcome.COMPLETED }
                )
            )
            is SdkWriteResult.NotBroadcast -> result
            is SdkWriteResult.Ambiguous -> result
        }
    }

    // ── Identity Shielded moves (MO-1269) ────────────────────────────

    /** The registered identity's shielded account, as the SDK reports it now. Never logged. */
    private class IdentityShieldedAccount(val identityId: ByteArray, val account: Int) {
        override fun toString(): String = "IdentityShieldedAccount(<redacted>)"
    }

    /**
     * The registered identity's shielded account on [walletId], as the SDK reports it for that
     * identity in this session (`shieldedIdentityBalance`, the read [planShieldedSpend] and
     * [observeIdentityShieldedBalance] use), never a guessed one. [forSpend]: its ledger must be
     * established too ([ShieldedIdentityBalance.Available]), as a spend selects its notes; a move
     * into it needs the account proved only ([ShieldedIdentityBalance.Unavailable] also names it).
     * No registered identity, an account not proved in this session, an SDK not running, a read
     * that fails, or an account that is not an identity account → [PreBroadcastRejection]:
     * nothing is submitted. Called inside a [runShieldedWrite] block.
     */
    /**
     * The default address of the registered identity's shielded account on [walletId], as the
     * RUNNING SDK reports it (the account from `shieldedIdentityBalance`, proved in this session;
     * its address from `shieldedDefaultAddress`), or null when any of it is not known now or a read
     * fails: callers then treat a recipient as not this account's (fail closed, never guessed).
     * Starts nothing; never throws but cancellation.
     */
    private suspend fun runningIdentityShieldedDefaultAddressOrNull(walletId: ByteArray): ByteArray? = try {
        val identityId = ownIdentityId().first()?.let(::decodeIdentityId)
        val account = identityId?.let {
            when (val read = withContext(Dispatchers.IO) { source.runningIdentityShieldedBalance(walletId, it) }) {
                is ShieldedIdentityBalance.Available -> read.account
                is ShieldedIdentityBalance.Unavailable -> read.account
                ShieldedIdentityBalance.Unverified, null -> null
            }
        }?.takeIf { it >= SHIELDED_IDENTITY_ACCOUNT_BASE }
        account?.let { withContext(Dispatchers.IO) { source.runningShieldedDefaultAddress(walletId, it) } }
            ?.takeIf { it.size == ORCHARD_RAW_ADDRESS_SIZE }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("identity shielded address unreadable; not counted as an own-pool completion ({})", safeErrorSummary(t))
        null
    }

    private suspend fun identityShieldedAccount(walletId: ByteArray, forSpend: Boolean): IdentityShieldedAccount {
        val identityId = try {
            ownIdentityId().first()?.let(::decodeIdentityId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("own identity unreadable", t)
        } ?: throw PreBroadcastRejection("no readable registered identity")
        val read = try {
            withContext(Dispatchers.IO) { source.runningIdentityShieldedBalance(walletId, identityId) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("identity shielded account unreadable", t)
        }
        val account = when (read) {
            is ShieldedIdentityBalance.Available -> read.account
            is ShieldedIdentityBalance.Unavailable ->
                if (forSpend) throw PreBroadcastRejection("identity shielded ledger not established") else read.account
            ShieldedIdentityBalance.Unverified, null -> throw PreBroadcastRejection("identity shielded account not proved")
        }
        if (account < SHIELDED_IDENTITY_ACCOUNT_BASE) {
            throw PreBroadcastRejection("the SDK reported an account outside the identity range")
        }
        return IdentityShieldedAccount(identityId, account)
    }

    /**
     * The identity's prepared default address (`prepareShieldedIdentityAddress`, the address its
     * profile publishes; idempotent, moves no funds): where a move into Identity Shielded pays.
     * Throws [PreBroadcastRejection] when the SDK refuses or answers no address.
     */
    private suspend fun identityShieldedAddress(walletId: ByteArray, identity: IdentityShieldedAccount): ByteArray {
        val address = try {
            withContext(Dispatchers.IO) { source.prepareIdentityAccount(walletId, identity.identityId) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("identity shielded address unavailable", t)
        }
        if (address.size != ORCHARD_RAW_ADDRESS_SIZE) throw PreBroadcastRejection("identity shielded address malformed")
        return address
    }

    /** Account 0's default address, the Shielded balance's own. Throws [PreBroadcastRejection]. */
    private suspend fun walletShieldedAddress(walletId: ByteArray): ByteArray {
        val address = try {
            source.shieldedDefaultAddress(walletId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("own shielded address unreadable", t)
        } ?: throw PreBroadcastRejection("own shielded address unknown")
        if (address.size != ORCHARD_RAW_ADDRESS_SIZE) throw PreBroadcastRejection("own shielded address malformed")
        return address
    }

    /**
     * The account [from] spends from on [walletId]: account 0, or the identity's proved account
     * ([identityShieldedAccount]). Throws [PreBroadcastRejection].
     */
    private suspend fun spendingAccount(walletId: ByteArray, from: ShieldedPaySource): Int = when (from) {
        ShieldedPaySource.SHIELDED -> DEFAULT_SHIELDED_ACCOUNT
        ShieldedPaySource.IDENTITY_SHIELDED -> identityShieldedAccount(walletId, forSpend = true).account
    }

    override suspend fun transferBetweenOwnShieldedAccounts(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> =
        runPlannedWrite("transferBetweenOwnShieldedAccounts", plan, ShieldedSpendKind.Transfer) { walletId ->
            val account = spendingAccount(walletId, from)
            val to = when (from) {
                ShieldedPaySource.SHIELDED -> {
                    val address = identityShieldedAddress(walletId, identityShieldedAccount(walletId, forSpend = false))
                    // Never back into account 0: the identity's address must be its own.
                    if (address.contentEquals(walletShieldedAddress(walletId))) {
                        throw PreBroadcastRejection(REASON_OWN_SHIELDED_RECIPIENT)
                    }
                    address
                }
                ShieldedPaySource.IDENTITY_SHIELDED -> walletShieldedAddress(walletId)
            }
            source.transferFromAccount(walletId, account, to, plan.sdkPlan)
        }

    override suspend fun withdrawOwnShieldedToCore(
        from: ShieldedPaySource,
        addressBase58: String,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> {
        val operation = "withdrawOwnShieldedToCore"
        val address = addressBase58.trim()
        if (address.isEmpty()) return notBroadcast(operation, "empty core address", null)
        return runPlannedWrite(operation, plan, ShieldedSpendKind.Withdrawal) { walletId ->
            source.withdrawFromAccount(walletId, spendingAccount(walletId, from), address, plan.sdkPlan)
        }
    }

    /** The hold is never released: see [heldSelfPaymentHashes]. */
    override suspend fun unshieldOwnShieldedToPlatform(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> =
        runPlannedWrite("unshieldOwnShieldedToPlatform", plan, ShieldedSpendKind.Unshield) { walletId ->
            // The paying account first: an identity account not proved holds no destination.
            val account = spendingAccount(walletId, from)
            val target = reserveSelfUnshieldDestination(walletId).first
            source.unshieldFromAccount(walletId, account, target, plan.sdkPlan)
        }.alsoResyncPlatform()

    override suspend fun topUpIdentityFromOwnShielded(
        from: ShieldedPaySource,
        identityId: ByteArray,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> {
        val operation = "topUpIdentityFromOwnShielded"
        if (identityId.size != IDENTITY_ID_LENGTH) return notBroadcast(operation, "identity id is not 32 bytes", null)
        val target = identityId.copyOf()
        return runPlannedWrite(operation, plan, ShieldedSpendKind.IdentityTopUp) { walletId ->
            source.identityTopUpFromAccount(walletId, spendingAccount(walletId, from), target, plan.sdkPlan)
        }
    }

    override suspend fun shieldFromWalletToIdentityShielded(
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<ShieldFromWalletOutcome> {
        val operation = "shieldFromWalletToIdentityShielded"
        if (!isEnabled()) return SdkWriteResult.NotBroadcast("flag off")
        // The recipient is resolved before the staged shield (which re-checks all of this): a
        // runtime that is not ready, another wallet, or an identity account not proved → nothing
        // is built.
        if (!ensureShieldedReady()) return notBroadcast(operation, "shielded runtime not ready", null)
        val walletIdHex = readyWalletIdHex.value ?: return notBroadcast(operation, "shielded runtime not ready", null)
        if (!walletIdHex.equals(expectedWalletIdHex, ignoreCase = true)) {
            return notBroadcast(operation, "the shielded runtime is bound to another wallet", null)
        }
        val walletId = walletIdFromHex(walletIdHex) ?: return notBroadcast(operation, "shielded runtime not ready", null)
        val recipient = try {
            identityShieldedAddress(walletId, identityShieldedAccount(walletId, forSpend = false))
        } catch (e: PreBroadcastRejection) {
            return notBroadcast(operation, e.reason, e.cause)
        }
        return shieldFromWalletInternal(
            amount,
            fundingPath = null,
            expectedWalletIdHex = expectedWalletIdHex,
            externalRecipientRaw43 = recipient,
            recipientIsOwn = true
        )
    }

    override suspend fun shieldFromCreditsToIdentityShielded(
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> =
        runShieldedWrite("shieldFromCreditsToIdentityShielded", amount, expectedWalletIdHex) { walletId, credits ->
            val identity = identityShieldedAccount(walletId, forSpend = false)
            source.shieldIntoAccount(walletId, identity.account, credits)
        }.alsoResyncPlatform()

    override suspend fun shieldFromIdentityToIdentityShielded(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> {
        val operation = "shieldFromIdentityToIdentityShielded"
        if (identityId.size != IDENTITY_ID_LENGTH) return notBroadcast(operation, "identity id is not 32 bytes", null)
        val fromId = identityId.copyOf()
        return runShieldedWrite(operation, amount, expectedWalletIdHex) { walletId, credits ->
            val identity = identityShieldedAccount(walletId, forSpend = false)
            source.shieldFromIdentityIntoAccount(walletId, identity.account, fromId, credits)
        }
    }

    override suspend fun estimateShieldedFeeCredits(kind: ShieldedFeeKind): Long? {
        if (!isEnabled()) return null
        return try {
            source.estimateSpendFeeCredits(kind).takeIf { it >= 0 }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("shielded fee estimate failed; the fee is unknown ({})", safeErrorSummary(t))
            null
        }
    }

    private suspend fun transferShieldedInternal(
        toAddress: String,
        amount: Dash,
        memo: String?,
        expectedWalletIdHex: String?
    ): SdkWriteResult<Unit> {
        // Pure preflights first — provably nothing submitted.
        val recipientRaw43 = decodeOrchardAddress(toAddress, displayHrpSafe())
            ?: return notBroadcast("transferShielded", "malformed or wrong-network shielded address", null)
        val cleanMemo = memo?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanMemo != null && cleanMemo.toByteArray(Charsets.UTF_8).size > MAX_SHIELDED_MEMO_BYTES) {
            return notBroadcast("transferShielded", "memo exceeds $MAX_SHIELDED_MEMO_BYTES UTF-8 bytes", null)
        }
        return runShieldedWrite("transferShielded", amount, expectedWalletIdHex) { walletId, credits ->
            refuseOwnShieldedRecipient(walletId, recipientRaw43)
            source.transfer(walletId, recipientRaw43, credits, cleanMemo)
        }
    }

    /**
     * Refuse a shielded transfer to [walletId]'s own default Orchard address (the SDK's
     * `resolve_shield_recipient` rule for shields): the SDK would record it as a Sent to
     * someone else while its note lands back in this wallet. Fails closed: an unreadable
     * or unbound own address refuses too. Only the default address is known app-side; a
     * diversified own address is not detected. Throws [PreBroadcastRejection].
     */
    private suspend fun refuseOwnShieldedRecipient(walletId: ByteArray, recipientRaw43: ByteArray) {
        val own = try {
            source.shieldedDefaultAddress(walletId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("own shielded address unreadable", t)
        } ?: throw PreBroadcastRejection("own shielded address unknown")
        if (own.contentEquals(recipientRaw43)) throw PreBroadcastRejection(REASON_OWN_SHIELDED_RECIPIENT)
    }

    override suspend fun unshieldToCredits(amount: Dash, expectedWalletIdHex: String?): SdkWriteResult<Unit> =
        unshieldToCreditsInternal(amount, expectedWalletIdHex)

    private suspend fun unshieldToCreditsInternal(
        amount: Dash,
        expectedWalletIdHex: String?,
        scope: SelfUnshieldScope? = null
    ): SdkWriteResult<Unit> =
        runShieldedWrite("unshieldToCredits", amount, expectedWalletIdHex) { walletId, credits ->
            // Held for the process lifetime, whatever the outcome (see [heldSelfPaymentHashes]).
            val target = scope?.destination?.let { held ->
                if (!held.walletId.contentEquals(walletId)) {
                    throw PreBroadcastRejection("the held unshield destination belongs to another wallet")
                }
                held.address
            } ?: reserveSelfUnshieldDestination(walletId).first.also { picked ->
                scope?.destination = HeldUnshieldDestination(walletId.copyOf(), picked)
            }
            source.unshield(walletId, target, credits)
        }.alsoResyncPlatform()

    /** The hold is never released: see [heldSelfPaymentHashes]. */
    override suspend fun <T> withSelfUnshieldDestination(
        expectedWalletIdHex: String?,
        block: suspend (unshield: suspend (amount: Dash) -> SdkWriteResult<Unit>) -> T
    ): T {
        val scope = SelfUnshieldScope()
        return block { amount ->
            scope.lock.withLock {
                if (scope.closed) {
                    notBroadcast("unshieldToCredits", "an earlier unshield in this scope may have gone through", null)
                } else {
                    unshieldToCreditsInternal(amount, expectedWalletIdHex, scope).also { result ->
                        // Only a definitive refusal may be retried to the same destination.
                        if (result !is SdkWriteResult.NotBroadcast) scope.closed = true
                    }
                }
            }
        }
    }

    /** A self-unshield destination held for a [withSelfUnshieldDestination] scope. Never logged. */
    private class HeldUnshieldDestination(val walletId: ByteArray, val address: String) {
        override fun toString(): String = "HeldUnshieldDestination(<redacted>)"
    }

    /** [withSelfUnshieldDestination]'s state; read and written under [lock]. */
    private class SelfUnshieldScope {
        val lock = Mutex()
        var destination: HeldUnshieldDestination? = null
        var closed = false
    }

    // ── Self-payment destination reservations (in memory) ──────────────

    /**
     * Makes picking a self-payment destination and holding it ([heldSelfPaymentHashes]) one step
     * ([pickAndHoldOwnPlatformAddress]) with respect to [platformReceiveAddress] and every other
     * pick: they read the reservations and the address rows under it, so none of them can see
     * the reservations from before a pick and the rows from after it.
     */
    private val selfPaymentAddressLock = Mutex()

    /**
     * Hex P2PKH hashes of own Platform rows a self-payment picked as its destination — a
     * self-unshield, an internal transfer's Identity / Core → Platform
     * ([withHeldOwnPlatformAddress]), or a Core → Platform funding's remainder
     * ([pickAndHoldOwnPlatformRow]) — in the [reservedPlatformAddressHashes] format. Receive and
     * every own-row pick here skip them ([reservedOwnPlatformHashes]), so while the payment runs
     * (the unshield's ~30-second proof), a sync marking the advertised row used cannot move
     * Receive onto the address it is about to credit. Added under [selfPaymentAddressLock]; read
     * under its own monitor. A hash also in a Core → Platform funding's durable record is fine:
     * both sets are only ever unioned.
     *
     * Never removed: a hash stays held for the life of the process whatever the payment's
     * outcome — submitted, ambiguous, cancelled, or definitively refused with nothing submitted.
     * While it was held, Receive may have advanced past the held row and shown the next one to
     * a payer; releasing the hold would put the held row back in front of Receive, and a retry's
     * pick (the lowest unused row that is neither advertised nor held) would then take the row a
     * payer has seen. A submitted payment also needs the hold until the sync marks the row used.
     * The cost is one skipped unused row per refused attempt, until restart. In memory only:
     * after a restart a credited row is skipped once the sync has marked it used.
     */
    private val heldSelfPaymentHashes = HashSet<String>()

    override fun heldSelfPaymentAddressHashes(): Set<String> =
        synchronized(heldSelfPaymentHashes) { HashSet(heldSelfPaymentHashes) }

    /** The hold is never released: see [heldSelfPaymentHashes]. */
    override suspend fun <T : Any> pickAndHoldOwnPlatformRow(
        reservedHashes: Set<String>,
        holdHashHex: (T) -> String,
        pick: suspend (reservedHashes: Set<String>) -> T?
    ): T? = selfPaymentAddressLock.withLock {
        pick(reservedHashes + reservedOwnPlatformHashes())?.also { picked ->
            val hash = holdHashHex(picked)
            check(hash.length == 40 && hash == hash.lowercase()) { "own platform row cannot be held" }
            synchronized(heldSelfPaymentHashes) { heldSelfPaymentHashes.add(hash) }
        }
    }

    /**
     * Every own Platform address hash no self-payment may pick and Receive may not show: the
     * pending Core → Platform fundings' ([reservedPlatformAddressHashes]) and the self-payments'
     * held destinations ([heldSelfPaymentHashes]). Throws when the funding store is unreadable
     * (callers fail closed). The one set every own-row read here uses; the caller holds
     * [selfPaymentAddressLock].
     */
    private suspend fun reservedOwnPlatformHashes(): Set<String> =
        platformFundingStore.reservedPlatformAddressHashes() + heldSelfPaymentAddressHashes()

    /**
     * The self-unshield destination (bech32m address, reservation hash), already held in
     * [heldSelfPaymentHashes] when this returns. Throws [PreBroadcastRejection] when there is
     * none, the lookup fails, or the row cannot be held (not P2PKH).
     */
    private suspend fun reserveSelfUnshieldDestination(walletId: ByteArray): Pair<String, String> {
        val picked = try {
            pickAndHoldOwnPlatformAddress(walletId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw PreBroadcastRejection("platform address lookup failed", t)
        } ?: throw PreBroadcastRejection("no platform receive address in the SDK store yet")
        val hashHex = picked.reservationHashHex
            ?: throw PreBroadcastRejection("own platform address cannot be reserved")
        return picked.address to hashHex
    }

    /**
     * Picks an own self-payment row of [walletId] ([ShieldedSource.ownPlatformAddressOrNull] over
     * [reservedOwnPlatformHashes]) and, when it is P2PKH, adds it to [heldSelfPaymentHashes] — in
     * one step under [selfPaymentAddressLock]. A non-P2PKH pick is returned with a null
     * [OwnPlatformAddress.reservationHashHex] and NOT held: the caller must refuse it. Null when
     * there is no such row; throws when the lookup fails. The one pick every self-payment
     * destination here goes through (the self-unshield's and [withHeldOwnPlatformAddress]).
     */
    private suspend fun pickAndHoldOwnPlatformAddress(walletId: ByteArray): OwnPlatformAddress? =
        selfPaymentAddressLock.withLock {
            source.ownPlatformAddressOrNull(walletId, reservedOwnPlatformHashes())?.also { picked ->
                picked.reservationHashHex?.let { hash ->
                    synchronized(heldSelfPaymentHashes) { heldSelfPaymentHashes.add(hash) }
                }
            }
        }

    override suspend fun withdrawToCore(addressBase58: String, amount: Dash): SdkWriteResult<Unit> =
        withdrawToCoreInternal(addressBase58, amount, expectedWalletIdHex = null)

    private suspend fun withdrawToCoreInternal(
        addressBase58: String,
        amount: Dash,
        expectedWalletIdHex: String?
    ): SdkWriteResult<Unit> {
        val address = addressBase58.trim()
        if (address.isEmpty()) {
            return notBroadcast("withdrawToCore", "empty core address", null)
        }
        // The SDK's withdrawal rate (platform#6571), read before anything is submitted:
        // unreadable is unknown, never a guessed rate.
        val coreFeePerByte = WithdrawalCoreFeeRate.duffsPerByteOrNull()
            ?: return notBroadcast("withdrawToCore", "withdrawal Core fee rate unreadable", null)
        return runShieldedWrite("withdrawToCore", amount, expectedWalletIdHex) { walletId, credits ->
            source.withdraw(walletId, address, credits, coreFeePerByte)
        }
    }

    /**
     * Signals a failure that provably happened BEFORE anything could be
     * submitted, from inside a write block — mapped to
     * [SdkWriteResult.NotBroadcast] instead of the ambiguous default.
     */
    private class PreBroadcastRejection(
        val reason: String,
        cause: Throwable? = null
    ) : Exception(reason, cause)

    /**
     * Shared write orchestration: flag → amount conversion → runtime
     * ready → ONE broadcast attempt, classified by
     * [classifyBroadcastFailure] ([SdkDashPayWrites]' decision table —
     * it already places the shielded-specific codes: `ShieldedBroadcastFailed`
     * / `ShieldedNoRecordedAnchor` are definitive non-execution →
     * NotBroadcast; `ShieldedSpendUnconfirmed` is "may be on chain, notes
     * stay reserved, do NOT retry" → Ambiguous).
     */
    private suspend fun runShieldedWrite(
        operation: String,
        amount: Dash,
        /** When set, the ready runtime must be bound to this SDK wallet, else NotBroadcast. */
        expectedWalletIdHex: String? = null,
        block: suspend (walletId: ByteArray, amountCredits: Long) -> Unit
    ): SdkWriteResult<Unit> {
        if (!isEnabled()) return SdkWriteResult.NotBroadcast("flag off")
        if (!amount.isPositive) {
            return notBroadcast(operation, "non-positive amount", null)
        }
        val amountCredits = try {
            dashToCredits(amount)
        } catch (e: ArithmeticException) {
            return notBroadcast(operation, "amount out of range", e)
        }
        return runReadyShieldedWrite(operation, expectedWalletIdHex) { walletId -> block(walletId, amountCredits) }
    }

    /**
     * [runShieldedWrite] for the spend the user confirmed as [plan], which must be of [kind]: the
     * amount is the plan's own, in credits, and the write is pinned to the wallet it was made on.
     */
    private suspend fun runPlannedWrite(
        operation: String,
        plan: ShieldedSpendPlan.Planned,
        kind: ShieldedSpendKind,
        block: suspend (walletId: ByteArray) -> Unit
    ): SdkWriteResult<Unit> {
        if (!isEnabled()) return SdkWriteResult.NotBroadcast("flag off")
        if (plan.sdkPlan.kind != kind) return notBroadcast(operation, "a plan of another kind of spend", null)
        return runReadyShieldedWrite(operation, plan.walletIdHex, block)
    }

    /** [runShieldedWrite] from the runtime check on: the flag and the amount are checked. */
    private suspend fun runReadyShieldedWrite(
        operation: String,
        expectedWalletIdHex: String?,
        block: suspend (walletId: ByteArray) -> Unit
    ): SdkWriteResult<Unit> {
        // Preflight — nothing has been submitted if any of this fails.
        if (!ensureShieldedReady()) {
            return notBroadcast(operation, "shielded runtime not ready", null)
        }
        val walletIdHex = readyWalletIdHex.value
            ?: return notBroadcast(operation, "shielded runtime not ready", null)
        if (expectedWalletIdHex != null && !walletIdHex.equals(expectedWalletIdHex, ignoreCase = true)) {
            return notBroadcast(operation, "the shielded runtime is bound to another wallet", null)
        }
        val walletId = walletIdFromHex(walletIdHex)
            ?: return notBroadcast(operation, "shielded runtime not ready", null)

        // The single broadcast attempt (~30s Halo 2 proof — callers show
        // indeterminate progress; there is no per-proof progress callback).
        // The start time is taken BEFORE the SDK call: the SDK writes the
        // spend's activity row during it (see [onShieldedPassCompleted]).
        // The pending reconciliation is durable before anything is submitted;
        // a cancellation or any outcome after that leaves it to settlement.
        val spendStartedAtMs = clock()
        if (!beginLocalSpend(spendStartedAtMs)) {
            return notBroadcast(operation, "could not record the pending spend", null)
        }
        val result = try {
            block(walletId)
            SdkWriteResult.Broadcast(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (t is PreBroadcastRejection) {
                notBroadcast(operation, t.reason, t.cause)
            } else {
                classifyWriteFailure(operation, t)
            }
        } finally {
            endLocalSpend(spendStartedAtMs)
        }
        // No refresh of its own: [endLocalSpend] started the settlement passes that reconcile
        // the balance. Waiting on a pass here held the send screen for a whole network-driven
        // pass (14.5 s after a 12.1.0 mainnet send, longer than the proof and broadcast
        // together), and a background pass outside that driver is bound to no runtime: after
        // a restart it could take the new runtime's scan slot from the settlement passes.
        return result
    }

    /** [classifyBroadcastFailure] for [runShieldedWrite], logged. */
    private fun classifyWriteFailure(operation: String, t: Throwable): SdkWriteResult<Unit> {
            val classified = classifyBroadcastFailure(t)
            when (classified) {
                is SdkWriteResult.NotBroadcast ->
                    log.warn("shielded {} rejected pre-broadcast (notes released) ({})", operation, safeErrorSummary(t))
                is SdkWriteResult.Ambiguous -> {
                    log.error(
                        "shielded {} outcome unconfirmed — it MAY be on chain and the spent " +
                            "notes stay reserved; do NOT retry (the next shielded sync reconciles) ({})",
                        operation,
                        safeErrorSummary(t)
                    )
                    // The spend MAY have landed while the reserved notes still
                    // count as unspent: the reconciliation (stale + durable
                    // marker) started before the call stays until settlement,
                    // so no surface trusts the pre-spend amount.
                }
                is SdkWriteResult.Broadcast -> Unit // unreachable
            }
            return classified
    }

    /**
     * Best-effort immediate shielded sync pass after a successful op so the
     * balance/activity flows update right away instead of on the next ~60s
     * background tick (user-reported: credits took a minute to appear on
     * the More card after the first successful shield). Never affects the
     * op result — failures are logged and swallowed; the background loop
     * remains the source of truth.
     */
    override suspend fun syncNow() {
        if (readyWalletIdHex.value == null) return
        kickImmediateShieldedSync()
    }

    override suspend fun pendingWalletShieldLockCount(): Int? {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            trackedShieldLocks(walletId).count { it.blocksCutover }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("pending-lock count unavailable; cutover evidence stays UNKNOWN", t)
            null
        }
    }

    override suspend fun retrySuppressedShieldLockCount(): Int? {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            trackedShieldLocks(walletId).count { it.resumable && it.retrySuppressed }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("retry-suppressed shield-lock count unavailable; treating it as UNKNOWN", t)
            null
        }
    }

    override suspend fun recoveredCoinJoinShieldLockCount(): Int? {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            trackedShieldLocks(walletId).count {
                it.blocksFreshDrain && it.statusRaw == ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("recovered CoinJoin-lock count unavailable; treating it as UNKNOWN", t)
            null
        }
    }

    override suspend fun unsuppressedCoinJoinShieldLockCount(settlingLockTxid: String?): Int? {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            trackedShieldLocks(walletId).count {
                it.blocksFreshDrain || (it.pendingCoinJoinDrain && it.isOfTransaction(settlingLockTxid))
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("unsuppressed CoinJoin-lock count unavailable; treating it as UNKNOWN", t)
            null
        }
    }

    override suspend fun pendingCoinJoinShieldLockCount(): Int? {
        val walletId = readyWalletIdHex.value?.let(::walletIdFromHex) ?: return null
        return try {
            trackedShieldLocks(walletId).count { it.pendingCoinJoinDrain }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("pending CoinJoin-lock count unavailable; treating it as UNKNOWN", t)
            null
        }
    }

    /**
     * Start a local spend, BEFORE its SDK call: durably record the pending
     * reconciliation (drop the last-known balance, set the marker and its
     * since in one DataStore transaction), then mark the spend RECONCILING (see
     * [_spendReconciling]) and hold settlement until [endLocalSpend].
     *
     * Returns false — with nothing changed — when the durable record can't be
     * written. The caller must then NOT spend: a spend whose invalidation
     * isn't durable could, after a process death, leave the pre-spend cache
     * trusted on the next start. Only the WRITE paths call this — a plain
     * screen-entry [syncNow] refresh must NOT mark the balance stale.
     *
     * [spendStartedAtMs] is the wall clock captured BEFORE the SDK spend call;
     * less [SPEND_WINDOW_SKEW_MS], it becomes the reconciliation's since —
     * the earliest one when spends overlap.
     */
    private suspend fun beginLocalSpend(spendStartedAtMs: Long): Boolean {
        val sinceMs = sinceFor(spendStartedAtMs)
        return withContext(NonCancellable) {
            // Under [reconcileMutex], like settlement completion in
            // [onShieldedPassCompleted]: a settlement for an EARLIER spend that
            // is mid-flight (suspended clearing its marker) must not clear this
            // spend's flag, marker or stability window. The new generation makes
            // that earlier decision void once it re-enters the lock.
            reconcileMutex.withLock {
                // The flag is in-memory only (false in a new process, reset by
                // tearDownReadyState), so the record is durable FIRST: the
                // marker + since [startSyncStatusPolling] restores the guard from
                // on the next bring-up, and no last-known balance a stop or
                // process death could resurrect. [startBalancePersistence] skips
                // writes while stale, so only a settled balance makes the cache
                // valid again.
                val recorded = runCatching { dashPayConfig.markShieldedSpendReconcilePending(sinceMs) }
                    .onFailure { log.warn("failed to record the pending shielded spend; not spending", it) }
                    .isSuccess
                if (recorded) {
                    spendsInFlight++
                    _localSpendInFlight.value = true
                    restartReconciliation(sinceMs)
                }
                recorded
            }
        }
    }

    /**
     * The SDK call of a spend [beginLocalSpend] started has returned or thrown,
     * whatever the outcome — call it from `finally`. Releases the settlement
     * hold and restarts the stability window, so no pass that ran during the
     * call counts. A spend that definitively never broadcast simply settles
     * on the next stable passes (its row, if any, is Failed).
     */
    private suspend fun endLocalSpend(spendStartedAtMs: Long) {
        withContext(NonCancellable) {
            reconcileMutex.withLock {
                spendsInFlight--
                _localSpendInFlight.value = spendsInFlight > 0
                restartReconciliation(sinceFor(spendStartedAtMs))
            }
        }
    }

    private fun sinceFor(spendStartedAtMs: Long): Long = (spendStartedAtMs - SPEND_WINDOW_SKEW_MS).coerceAtLeast(0L)

    /** Caller holds [reconcileMutex]: a (new or continuing) reconciliation from [sinceMs]. */
    private fun restartReconciliation(sinceMs: Long) {
        reconcileGeneration++
        // An unsettled earlier spend keeps its (earlier) since: its row
        // must still be reflected before anything settles.
        reconcileSinceMs = if (_spendReconciling.value) {
            minOf(reconcileSinceMs, sinceMs)
        } else {
            sinceMs
        }
        _spendReconciling.value = true
        // Restart the two-pass stability window: the flag must survive
        // at least two completed passes with an unchanged balance.
        lastPassBalanceCredits = null
        // Under the mutex, so a newer reconciliation can't start between
        // our generation bump and our driver replacing the current one. Not
        // while a spend is in flight: nothing can settle before its call
        // returns, so forced passes would only compete with its proof; the
        // last [endLocalSpend] starts the driver.
        if (spendsInFlight == 0) startSettlementKicks(reconcileGeneration)
    }

    /** The running [startSettlementKicks] driver; replaced by each new reconciliation. */
    @Volatile
    private var settlementKickJob: Job? = null

    /**
     * Force [SETTLEMENT_EVIDENCE_PASSES] passes ([ShieldedSource.syncShieldedNow])
     * for [generation]'s reconciliation, so settlement evidence arrives promptly
     * instead of waiting out the caught-up cooldown; failed calls retry with
     * backoff. Only a kick: whether a result counts is decided causally in
     * [onShieldedPassCompleted], not by when these calls return.
     *
     * A newer reconciliation cancels and replaces this driver, and it stops
     * once [generation] is superseded. Scoped to the bound runtime:
     * [tearDownReadyState] cancels it, and with no runtime bound nothing
     * starts — the durable marker has the [startSyncStatusPolling] of the next
     * bring-up restart it. With no [sweepScope] (host unit tests) nothing runs.
     * The caller holds [reconcileMutex] and passes the current
     * [reconcileGeneration], so an older reconciliation can never cancel a
     * newer one's driver.
     */
    private fun startSettlementKicks(generation: Long): Unit = synchronized(readyMonitor) {
        val scope = sweepScope ?: return
        settlementKickJob?.cancel()
        settlementKickJob = null
        if (readyWalletIdHex.value == null) return
        val sessionGeneration = readyGeneration.get()
        settlementKickJob = scope.launch {
            var completed = 0
            var failures = 0
            while (completed < SETTLEMENT_EVIDENCE_PASSES) {
                if (reconcileMutex.withLock { reconcileGeneration } != generation) return@launch
                val ok = try {
                    // Not admitted: this runtime is gone, and the next bring-up restarts the driver.
                    if (!forcedShieldedSync(sessionGeneration)) return@launch
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("post-spend evidence pass failed; retrying ({})", safeErrorSummary(e))
                    false
                }
                if (ok) {
                    completed++
                } else {
                    delay(SETTLEMENT_RETRY_BASE_MS * (1L shl minOf(failures++, 5)))
                }
            }
        }
    }

    /**
     * Serializes a local spend's reconciliation start ([beginLocalSpend], [endLocalSpend])
     * with settlement completion in [onShieldedPassCompleted], covering the
     * in-memory flag, [reconcileSinceMs], [lastPassBalanceCredits] and the
     * durable marker together.
     */
    private val reconcileMutex = Mutex()

    /**
     * Bumped (under [reconcileMutex]) whenever a reconciliation starts. The
     * settlement collector captures it before reading a pass's balance and
     * drops its decision if a newer reconciliation began in the meantime.
     */
    private var reconcileGeneration = 0L

    /**
     * Wall-clock since (skew already subtracted) of the earliest spend in the
     * pending reconciliation — the settlement gate's activity-row cutoff (see
     * [onShieldedPassCompleted]). Guarded by [reconcileMutex]; meaningful only
     * while [_spendReconciling] is set.
     */
    private var reconcileSinceMs = 0L

    /**
     * Local spends between [beginLocalSpend] and [endLocalSpend]. Settlement
     * waits while any is in flight: the SDK writes a spend's activity row only
     * after its ~30 s proof, so until the call returns the settlement gate
     * could not yet see the spend. Guarded by [reconcileMutex]; in-memory only
     * (a new process restores from the durable marker).
     */
    private var spendsInFlight = 0

    /** Balance at the last completed sync pass — see the stability rule in [onShieldedPassCompleted]. */
    @Volatile
    private var lastPassBalanceCredits: Long? = null

    override suspend fun beginExternalShieldedSpend(): Long? {
        val spendStartedAtMs = clock()
        return spendStartedAtMs.takeIf { beginLocalSpend(it) }
    }

    override suspend fun endExternalShieldedSpend(spendStartedAtMs: Long) {
        endLocalSpend(spendStartedAtMs)
        // The network refresh is fire-and-forget: syncShieldedNow() blocks for
        // a whole network-driven pass, and the invite/username callers still
        // hold un-persisted recovery material (e.g. an invite's one-time key)
        // at this point — they must not wait on a slow scan before persisting it.
        requestImmediateShieldedSync()
    }

    /**
     * [kickImmediateShieldedSync] without making the caller wait for the pass:
     * launched on [sweepScope]. With no scope (host unit tests) it runs inline.
     */
    private suspend fun requestImmediateShieldedSync() {
        val scope = sweepScope
        if (scope != null) {
            scope.launch { kickImmediateShieldedSync() }
        } else {
            kickImmediateShieldedSync()
        }
    }

    private suspend fun kickImmediateShieldedSync() {
        try {
            // No runtime published (stopped meanwhile): nothing to refresh; the next bring-up's loop does.
            forcedShieldedSync(sessionGeneration = null)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("post-op immediate shielded sync failed; the 60s loop will catch up", t)
        }
    }

    private fun notBroadcast(operation: String, reason: String, cause: Throwable?): SdkWriteResult.NotBroadcast {
        log.info("shielded {} not attempted ({}; cause: {})", operation, reason, safeErrorSummary(cause))
        return SdkWriteResult.NotBroadcast(reason, cause)
    }

    /** [displayHrp] with failures contained (a throw must not escape a preflight). */
    private fun displayHrpSafe(): String = try {
        displayHrp()
    } catch (e: Exception) {
        "" // matches no valid address HRP → the caller rejects as malformed
    }

    private suspend fun isEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_SHIELDED; treating as off", e)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(ShieldedBalanceServiceImpl::class.java)

        /** The one ZIP-32 shielded account the app binds (example-app parity). */
        internal const val DEFAULT_SHIELDED_ACCOUNT = 0

        /**
         * The first Orchard account of the identity range (rs-platform-wallet
         * `SHIELDED_IDENTITY_ACCOUNT_BASE`): an identity's shielded account is this plus its
         * slot. An Identity Shielded move refuses any account the SDK reports below it.
         */
        internal const val SHIELDED_IDENTITY_ACCOUNT_BASE = 0x40000000

        /** Delay before re-reading an Identity Shielded balance the SDK reported busy. */
        internal const val IDENTITY_BALANCE_BUSY_RETRY_MS = 2_000L

        /** [passResults]' buffer: readers need only the latest "a pass happened" tick. */
        private const val PASS_RESULTS_BUFFER = 16

        /**
         * The protocol's asset-lock base cost in duffs
         * (`required_asset_lock_duff_balance_for_processing_start_for_address_funding`,
         * rs-platform-version `dpp_state_transition_versions` v1–v3: 50000).
         * Used ONLY as a preflight fee floor — Rust re-derives the exact
         * consensus value pre-broadcast.
         */
        internal const val ASSET_LOCK_BASE_COST_DUFFS = 50_000L

        /**
         * Resume attempts per stuck lock per process — each attempt costs
         * a ~30s Halo 2 proof, so a permanently failing lock must not be
         * re-proved on every screen open. The counter resets on app start.
         */
        internal const val MAX_RESUME_ATTEMPTS_PER_PROCESS = 3

        /**
         * [stop]'s bound on waiting for the bring-up lock. Short on purpose:
         * `BlockchainServiceImpl.onCreate` gives a previous instance's whole
         * cleanup 15 s before refusing to start, and the SPV stop ahead of
         * this one in that cleanup took 8 s on 2026-09-22.
         */
        internal const val STOP_LOCK_TIMEOUT_MS = 5_000L

        /** [stopNativeLoop]'s wait for a forced pass between two native stops. */
        internal const val FORCED_SYNC_DRAIN_SLICE_MS = 1_000L

        /** How many extra native stops [stopNativeLoop] issues for a forced pass that has not returned. */
        internal const val FORCED_SYNC_DRAIN_ROUNDS = 3

        /** Poll interval of [tryLockWithin]. */
        internal const val STOP_LOCK_POLL_MS = 25L

        /** "No runtime" / "nothing owed" for the generation-valued fields; below every real generation. */
        private const val NO_GENERATION = Int.MIN_VALUE

        /** How often the sync-status poller samples the pass-in-flight signal. */
        internal const val SYNC_STATUS_POLL_INTERVAL_MS = 500L


        /**
         * How long a display hold lasts at most, from the moment no local spend is in
         * flight: the span of iOS `scheduleShieldedBalanceReconciliation` (its 4/12/24 s
         * sleeps plus one 0.5 s delivery turn), covering Platform's usual indexing window.
         * The hold forces no passes of its own (see [runDisplayHold]).
         */
        internal const val DISPLAY_HOLD_WINDOW_MS = 40_500L

        /**
         * How long a zero reading outside a local spend waits for the pass result that
         * explains it, and how long a pass result stays offered to the reading it
         * explains ([runDisplayHold]). The SDK commits a pass's notes before it emits the
         * pass's result, so the two arrive within the Room invalidation and event
         * delivery latency of each other; this only bounds the wait when no result comes.
         */
        internal const val PASS_RESULT_GRACE_MS = 2_000L

        /** Forced passes after a spend, so settlement evidence arrives promptly. */
        internal const val SETTLEMENT_EVIDENCE_PASSES = 2

        /** Backoff base for a failed forced pass (doubles, capped at 32x). */
        internal const val SETTLEMENT_RETRY_BASE_MS = 1_000L

        /**
         * Allowance subtracted from a spend's start time before it becomes the
         * reconciliation's since: the SDK stamps the activity row's
         * `createdAtMs` from its own wall-clock read, so a small backwards
         * clock step between the two reads must not leave the row before the
         * since. Erring early only means older rows are checked too, which
         * pass unless still unresolved. A clock step back of more than this
         * would drop the row from the gate (settlement then falls back to
         * the stability rule alone).
         */
        internal const val SPEND_WINDOW_SKEW_MS = 5_000L
    }
}

/**
 * [ShieldedSource.isOwnCoreAddress] against the SDK store [db]: [address] has a
 * `core_addresses` row whose account belongs to [walletId] and is not a contact's
 * watch-only DashPay external account ([SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL],
 * DIP-15) — those are stored under the wallet's id but pay SOMEONE ELSE. Blocking reads.
 */
internal suspend fun sdkIsOwnCoreAddress(
    db: org.dashfoundation.dashsdk.persistence.DashDatabase,
    walletId: ByteArray,
    address: String
): Boolean {
    val accountId = db.coreAddressDao().getByAddress(address)?.accountId ?: return false
    val account = db.accountDao().getById(accountId) ?: return false
    return account.walletId.contentEquals(walletId) &&
        account.accountType != SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL
}

/** [ShieldedSource.coreReceiptsTo] against the SDK store [db]. Blocking read. */
internal fun sdkCoreReceiptsTo(
    db: org.dashfoundation.dashsdk.persistence.DashDatabase,
    walletId: ByteArray,
    address: String
): List<CoreReceiptCandidate> =
    db.openHelper.readableDatabase.query(
        androidx.sqlite.db.SimpleSQLiteQuery(
            "SELECT SUM(t.amount), tx.firstSeen, tx.blockTimestamp FROM txos t " +
                "JOIN transactions tx ON tx.txid = t.txid " +
                "$WALLET_ACCOUNTING_JOIN_SQL " +
                "WHERE t.walletId = ? AND t.address = ? AND ${walletFigureSql("direction")} = 0 " +
                "AND tx.transactionTypeKind = ? " +
                "AND (tx.firstSeen > 0 OR tx.blockTimestamp > 0) " +
                "GROUP BY t.txid",
            arrayOf<Any>(walletId, walletId, address, TX_TYPE_KIND_ASSET_UNLOCK)
        )
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                // The L1 row's own time rule (l1TxUiRecord): first seen, else the block time.
                val firstSeenSec = c.getLong(1)
                val blockSec = c.getLong(2)
                val timeMs = if (firstSeenSec > 0) firstSeenSec * 1000L else blockSec * 1000L
                add(CoreReceiptCandidate(c.getLong(0), timeMs))
            }
        }
    }
