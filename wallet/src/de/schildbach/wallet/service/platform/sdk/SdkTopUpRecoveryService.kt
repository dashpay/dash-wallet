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

import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/** Wire-order (little-endian) txid bytes → the display-order hex logs/UI use. */
internal fun ByteArray.toTxidHex(): String = Utils.HEX.encode(reversedArray())

/** `<display txid>:<vout>` of a tracked lock: its identity in a set. */
internal fun TrackedAssetLock.outPointKey(): String = "${outpointTxid.toTxidHex()}:$outpointVout"

/**
 * Whether this is an unbound Core top-up lock whose row records [identityId] as the identity it
 * pays — what `IdentityCredits.topUpExternalIdentityFromCore` (platform#5931) builds.
 */
internal fun TrackedAssetLock.recordsExternalTopUpTo(identityId: ByteArray): Boolean =
    fundingType == TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND &&
        identityRecipient?.contentEquals(identityId) == true

/**
 * Whether resuming this top-up lock must go to the identity its row records
 * (`IdentityCredits.resumeTopUpToRecordedRecipient`) rather than to the wallet's own identity:
 * an unbound lock recording an identity, such as an external Core top-up's. Resuming such a lock
 * into the wallet's identity would pay the wrong one.
 */
internal fun TrackedAssetLock.hasRecordedTopUpRecipient(): Boolean =
    fundingType == TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND && identityRecipient != null

/**
 * Whether this is an unbound top-up lock recording no identity to pay
 * ([TrackedAssetLock.identityRecipientUnassigned]), as the SDK's restore scan rebuilds one from the
 * chain: an External Send Core top-up of someone else's identity, or a pre-cutover dashj top-up
 * (dashj funded top-ups from the unbound path m/9'/coin'/5'/2'). Its credit output names no
 * identity, so it is never resumed into the wallet's own identity (the SDK refuses that with
 * [DashSdkError.PlatformWallet.AssetLockRecipientUnknown] anyway) and never retried: it waits for
 * the user to assign a recipient (`IdentityCredits.assignTopUpRecipient`, then
 * `resumeTopUpToRecordedRecipient`). There is no UI for that yet. The wallet's own Core top-ups are
 * bound (funding type IDENTITY_TOP_UP at the identity's registration index) and never land here.
 * Fail closed: an unbound lock with no recipient counts even if the SDK flag is not set.
 */
internal fun TrackedAssetLock.awaitsTopUpRecipient(): Boolean =
    identityRecipientUnassigned ||
        (fundingType == TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND && identityRecipient == null)

/** `asset_locks.statusRaw` of a lock Platform refunded to the wallet (7): it paid nothing. */
internal const val ASSET_LOCK_STATUS_REFUNDED = 7

/**
 * `asset_locks.statusRaw` values of a lock still open for a top-up: built (0), broadcast (1),
 * InstantSend-locked (2), chain-locked (3), recovered from chain (5).
 */
internal val OPEN_TOP_UP_LOCK_STATUSES = setOf(0, 1, 2, 3, 5)

/**
 * How a top-up lock that left the recovery list while a request waited ended, from its stored
 * `asset_locks.statusRaw` (null: no row; [unreadable]: the read failed). Consumed (4, 6): the
 * earlier top-up completed. Refunded (7): it paid nothing. Still open: only no longer offered.
 * Anything else: whether it paid is unknown.
 */
internal enum class LeftLockOutcome { COMPLETED, REFUNDED, STILL_OPEN, UNKNOWN }

internal fun leftLockOutcome(statusRaw: Int?, unreadable: Boolean = false): LeftLockOutcome = when {
    unreadable || statusRaw == null -> LeftLockOutcome.UNKNOWN
    isShieldLockConsumed(statusRaw) -> LeftLockOutcome.COMPLETED
    statusRaw == ASSET_LOCK_STATUS_REFUNDED -> LeftLockOutcome.REFUNDED
    statusRaw in OPEN_TOP_UP_LOCK_STATUSES -> LeftLockOutcome.STILL_OPEN
    else -> LeftLockOutcome.UNKNOWN
}

/**
 * Whether a resume Platform rejected as already consumed found a lock already KNOWN stale, so the
 * request may skip it and build its own: the snapshot the gate resumed ([this], read before the
 * resume) was already "recovered from chain" (5) and so was the lock when the request began
 * ([statusAtStart]; null when it was not open then). The SDK records a lock "recovered from
 * chain" the first time Platform rejects it as consumed (with a ChainLock proof at hand), and a
 * phrase restore rebuilds chain-locked locks that way. Any other status means this rejection is
 * the first anyone learns the lock completed, or that a drain learned it while the request waited
 * for it: the earlier top-up answers this request.
 */
internal fun TrackedAssetLock.isKnownStaleWhenConsumed(statusAtStart: TrackedAssetLock.Status?): Boolean =
    status == TrackedAssetLock.Status.RECOVERED_FROM_CHAIN &&
        (statusAtStart == null || statusAtStart == TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)

/**
 * Whether a failed resume proves the lock's credits ALREADY landed — a
 * terminal outcome that must never be retried (WorkManager would otherwise
 * back off forever on a lock nothing can advance).
 *
 * Two shapes, because Platform's own rejection does NOT arrive as the SDK's
 * typed error: the local tombstone check throws
 * [DashSdkError.PlatformWallet.AssetLockAlreadyConsumed], while a lock
 * consumed Platform-side but not yet marked locally comes back as a Generic
 * protocol error reading "…output N already completely used" (observed live
 * 2026-08-04 after a mid-top-up process death; the same wording the legacy
 * dashj path matched on). Message-matched until the SDK reconciles the
 * local row (platform ask on MO-998), and matched down the cause chain
 * because the JNI wraps it.
 */
internal fun isAlreadyConsumed(t: Throwable): Boolean {
    if (t is DashSdkError.PlatformWallet.AssetLockAlreadyConsumed) return true
    // A typed unconfirmed outcome (dashpay/platform#5556) is not this answer, whatever its
    // unproven diagnostic says: the resume is retried, and a definite refusal comes back plain.
    if (isSubmissionOutcomeUnconfirmed(t)) return false
    var cause: Throwable? = t
    var hops = 0
    while (cause != null && hops < 8) {
        if (cause.message?.contains("already completely used", ignoreCase = true) == true) return true
        cause = cause.cause
        hops++
    }
    return false
}

// ── Source seam ───────────────────────────────────────────────────────

/**
 * Seam over the SDK's tracked-lock recovery surface, so the drain
 * orchestration in [SdkTopUpRecoveryService] is host-JVM unit-testable —
 * the real calls need `libdash_sdk`.
 */
interface SdkTopUpRecoverySource {
    /** Same contract as [SdkDashPayWriteSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * The Rust-authoritative tracked locks eligible for generic identity
     * recovery (`PlatformWalletManager.trackedIdentityRecoveryAssetLocks`):
     * funding types registration/top-up/top-up-not-bound, statuses
     * Built…ChainLocked. Consumed rows are never offered.
     */
    suspend fun trackedRecoveryLocks(walletIdHex: String): List<TrackedAssetLock>

    /**
     * Resume [lock] from its exact persisted outpoint
     * (`IdentityCredits.resumeTopUpWithExistingAssetLock`) — Rust owns
     * rebroadcast, proof acquisition, and consumption; no new funding
     * transaction is ever built. Returns the post-transition credit
     * balance; throws on failure (including the terminal
     * [DashSdkError.PlatformWallet.AssetLockAlreadyConsumed]).
     */
    suspend fun resumeTopUp(walletIdHex: String, identityId: ByteArray, lock: TrackedAssetLock): Long

    /**
     * Resume [lock] to the identity its row records
     * (`IdentityCredits.resumeTopUpToRecordedRecipient`, platform#5931), in this wallet or not;
     * never a new funding transaction. Returns the paid identity's new credit balance.
     */
    suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock): Long
}

/** Production [SdkTopUpRecoverySource]: boots the SDK on demand. */
internal class DashSdkTopUpRecoverySource(
    private val service: DashSdkService
) : SdkTopUpRecoverySource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun trackedRecoveryLocks(walletIdHex: String): List<TrackedAssetLock> =
        manager().trackedIdentityRecoveryAssetLocks(Utils.HEX.decode(walletIdHex))

    override suspend fun resumeTopUp(
        walletIdHex: String,
        identityId: ByteArray,
        lock: TrackedAssetLock
    ): Long {
        val manager = manager()
        val wallet = checkNotNull(manager.wallets.value[walletIdHex]) { "SDK wallet not loaded" }
        return manager.identityCredits.resumeTopUpWithExistingAssetLock(
            walletHandle = wallet.handle,
            identityId = identityId,
            lock = lock,
            coreSignerHandle = manager.mnemonicResolverHandle
        )
    }

    override suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock): Long {
        val manager = manager()
        val wallet = checkNotNull(manager.wallets.value[walletIdHex]) { "SDK wallet not loaded" }
        return manager.identityCredits.resumeTopUpToRecordedRecipient(
            walletHandle = wallet.handle,
            lock = lock,
            coreSignerHandle = manager.mnemonicResolverHandle
        ).newBalance
    }
}

// ── Drain report ──────────────────────────────────────────────────────

/**
 * One [SdkTopUpRecoveryService.drainPendingTopUps] pass over the SDK's
 * tracked top-up locks. [pending] is the count of top-up locks the
 * recovery surface offered; [resumed] completed their IdentityTopUp
 * transition this pass; [alreadyConsumed] were rejected as already
 * consumed Platform-side (terminal — retrying cannot help); [failed] hit
 * a retryable error; [awaitingRecipient] record no identity to pay
 * ([awaitsTopUpRecipient]) and were left alone — nothing a retry can
 * advance; [surfaceUnavailable] means the locks could not even be
 * enumerated.
 */
data class TopUpDrainReport(
    val pending: Int,
    val resumed: Int,
    val alreadyConsumed: Int,
    val failed: Int,
    val awaitingRecipient: Int = 0,
    val surfaceUnavailable: Boolean = false
) {
    /** Another pass can plausibly make progress — the worker should retry. */
    val retryNeeded: Boolean get() = surfaceUnavailable || failed > 0

    companion object {
        val NOTHING_TO_DO = TopUpDrainReport(0, 0, 0, 0)
        val UNAVAILABLE = TopUpDrainReport(0, 0, 0, 0, surfaceUnavailable = true)
    }
}

// ── The recovery service ──────────────────────────────────────────────

/**
 * Restart-surviving completion of interrupted SDK identity top-ups
 * (#1520 item 3 / MO-998, Phase B). [SdkTransparentTopUp] owns the
 * user-facing top-up (its resume gate handles the in-process retry when
 * the user taps again); THIS service is the background half: a
 * [de.schildbach.wallet.service.platform.work.ResumeTopUpsWorker] drain
 * pass completes any tracked top-up lock left behind by a crash or an
 * ambiguous outcome, without the user having to re-enter the flow. The
 * SDK's tracked-lock table is the queue — the worker carries no payload.
 */
@Singleton
class SdkTopUpRecoveryService internal constructor(
    private val source: SdkTopUpRecoverySource,
    /**
     * The bound identity's 32-byte id, or null when the wallet has no
     * registered identity. Injected so the orchestration is testable
     * without the identity database.
     */
    private val identityIdBytes: suspend () -> ByteArray?,
    /**
     * Whether the SDK runtime is ALREADY up — the no-boot guard for
     * [hasPendingTopUpLocks]. Default false (never boot from a probe).
     */
    private val sdkIsStarted: () -> Boolean = { false }
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        blockchainIdentityConfig: BlockchainIdentityConfig
    ) : this(
        source = DashSdkTopUpRecoverySource(sdkService),
        identityIdBytes = {
            blockchainIdentityConfig.get(BlockchainIdentityConfig.IDENTITY_ID)
                ?.takeIf { it.isNotEmpty() }
                ?.let { Identifier.from(it).toBuffer() }
        },
        sdkIsStarted = { sdkService.isStarted }
    )

    /**
     * One drain pass over the SDK's tracked top-up locks. Enumerates
     * `trackedIdentityRecoveryAssetLocks`, filters to the resumable
     * top-up funding types (IDENTITY_TOP_UP / IDENTITY_TOP_UP_NOT_BOUND —
     * registration locks belong to the registration recovery flow), and
     * resumes each from its exact persisted outpoint: a lock recording its
     * recipient ([hasRecordedTopUpRecipient], e.g. an External Send Core
     * top-up of someone else's identity) to that identity, a bound one to the
     * wallet's own identity. An unbound lock recording no recipient
     * ([awaitsTopUpRecipient], e.g. rebuilt by a restore) is skipped and
     * counted in [TopUpDrainReport.awaitingRecipient], never resumed into the
     * own identity and never a reason to retry. Rust owns
     * rebroadcast/proof/consumption, and consumed locks vanish from the
     * surface, so the pass is idempotent — a crash mid-drain or a double
     * enqueue is harmless.
     *
     * No flag gate and no L1 funding gate: tracked locks only exist
     * because an SDK top-up ran, and resume never builds a new funding
     * transaction — gating recovery would strand reserved funds. Never
     * throws (short of cancellation): every failure lands in the report
     * so the worker can decide success vs retry.
     *
     * The read of the tracked locks and each resume run under [drainLock]: never while a top-up
     * decides between resuming an earlier lock and building a new one ([excludingDrain]). The
     * read waits because a top-up may schedule this pass before its lock exists: a list read
     * before the top-up ended would miss that lock, and nothing would schedule another pass. The
     * lock is taken for the read and for each resume, not for the whole pass, so a top-up waits
     * behind one of them at most. A lock the top-up completed meanwhile is answered "already
     * consumed" by the SDK's own record. Not to be called from an [excludingDrain] block.
     */
    suspend fun drainPendingTopUps(): TopUpDrainReport {
        val walletIdHex = try {
            source.boundWalletIdOrNull()
                ?: return TopUpDrainReport.NOTHING_TO_DO.also {
                    log.info("drain: app wallet not bound to the SDK; no locks to resume")
                }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("drain: SDK bootstrap/bind lookup failed", t)
            return TopUpDrainReport.UNAVAILABLE
        }
        val locks = try {
            drainLock.withLock { source.trackedRecoveryLocks(walletIdHex) }.filter { it.isResumableTopUp() }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("drain: could not enumerate tracked locks", t)
            return TopUpDrainReport.UNAVAILABLE
        }
        if (locks.isEmpty()) return TopUpDrainReport.NOTHING_TO_DO

        var awaitingRecipient = 0
        val resumable = locks.filter { lock ->
            if (!lock.awaitsTopUpRecipient()) return@filter true
            awaitingRecipient++
            log.info("drain: top-up lock {}:{} records no recipient; it waits for one to be assigned", lock.outpointTxid.toTxidHex(), lock.outpointVout)
            false
        }

        // Only a bound lock is paid to the wallet's own identity.
        val identityId = if (resumable.all { it.hasRecordedTopUpRecipient() }) {
            null
        } else {
            try {
                identityIdBytes()?.takeIf { it.size == 32 }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
            }
        }

        var resumed = 0
        var alreadyConsumed = 0
        var failed = 0
        for (lock in resumable) {
            val recorded = lock.hasRecordedTopUpRecipient()
            if (!recorded && identityId == null) {
                // A lock but no identity to credit — an odd state (top-ups
                // require an identity) worth retrying, not dropping.
                failed++
                log.warn("drain: pending top-up lock {}:{} but no 32-byte identity id", lock.outpointTxid.toTxidHex(), lock.outpointVout)
                continue
            }
            try {
                if (recorded) {
                    // Someone else's identity possibly: its balance is not logged.
                    drainLock.withLock { source.resumeTopUpToRecordedRecipient(walletIdHex, lock) }
                    log.info(
                        "drain: resumed top-up lock {}:{} to its recorded identity",
                        lock.outpointTxid.toTxidHex(), lock.outpointVout
                    )
                } else {
                    val balance = drainLock.withLock {
                        source.resumeTopUp(
                            walletIdHex,
                            checkNotNull(identityId) { "no identity for an unrecorded lock" },
                            lock
                        )
                    }
                    log.info(
                        "drain: resumed top-up lock {}:{} — new credit balance {}",
                        lock.outpointTxid.toTxidHex(), lock.outpointVout, balance
                    )
                }
                resumed++
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (t is DashSdkError.PlatformWallet.AssetLockRecipientUnknown) {
                    // The SDK holds no recipient for it after all: waits like the skipped ones.
                    awaitingRecipient++
                    log.info("drain: top-up lock {}:{} records no recipient; it waits for one to be assigned", lock.outpointTxid.toTxidHex(), lock.outpointVout)
                } else if (isAlreadyConsumed(t)) {
                    // Terminal: the lock was burned by an earlier successful
                    // top-up; retrying can never help.
                    alreadyConsumed++
                    log.info("drain: lock {}:{} already consumed", lock.outpointTxid.toTxidHex(), lock.outpointVout)
                } else {
                    failed++
                    // Class names only: an SDK message can embed the recipient identity id.
                    log.warn(
                        "drain: resume failed for lock {}:{} ({})",
                        lock.outpointTxid.toTxidHex(), lock.outpointVout, safeErrorSummary(t)
                    )
                }
            }
        }
        return TopUpDrainReport(
            pending = locks.size,
            resumed = resumed,
            alreadyConsumed = alreadyConsumed,
            failed = failed,
            awaitingRecipient = awaitingRecipient
        )
    }

    /**
     * Run [block] with no drain resume in progress, and none starting until it returns; a drain
     * reads the tracked locks only before or after [block], never during it. A top-up
     * reads the tracked locks, then resumes one or builds a new lock, in [block]: a drain
     * consuming the earlier lock in between would make it build a second lock for a request the
     * earlier lock answers. A drain [block] schedules sees the lock [block] left behind, even
     * when it starts before that lock is built. Not reentrant: [block] must not drain.
     */
    suspend fun <T> excludingDrain(block: suspend () -> T): T = drainLock.withLock { block() }

    /** Held by a drain's read of the tracked locks, by each of its resumes and by [excludingDrain]. */
    private val drainLock = Mutex()

    /**
     * Whether the SDK currently tracks any resumable top-up locks — the
     * `checkTopUps` trigger predicate. A lock waiting for a recipient
     * ([awaitsTopUpRecipient]) is not one: a drain cannot advance it. Deliberately NO-BOOT: when the SDK
     * is not already running this returns false WITHOUT starting it
     * ([sdkIsStarted]) — a periodic sync sweep must never boot the SDK
     * stack for users who never used it. The DURABLE recovery path is the
     * WorkManager job enqueued at failure time, which survives app
     * restarts and is allowed to boot the SDK. Contained: false when
     * unreadable.
     */
    suspend fun hasPendingTopUpLocks(): Boolean = try {
        if (!sdkIsStarted()) {
            false
        } else {
            val walletIdHex = source.boundWalletIdOrNull()
            walletIdHex != null && source.trackedRecoveryLocks(walletIdHex).any {
                it.isResumableTopUp() && !it.awaitsTopUpRecipient()
            }
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("failed to check for pending top-up locks", t)
        false
    }

    /**
     * Whether the SDK top-up funded by the transaction with [txDisplayHex]
     * is still PENDING (its lock sits in the recovery surface awaiting the
     * credit transfer). False = no such pending lock — for a transaction
     * known to be an SDK top-up that means CREDITED. Null when unknowable
     * (SDK not running / surface unreadable). No-boot, read-only — safe
     * from UI screens.
     *
     * RESTORE CAVEAT: after a phrase restore the tracked-lock table starts
     * empty, so an actually-unclaimed top-up also reads "no pending lock"
     * here. Display-only signal — never gate a spend or a retry on it.
     * Chain rediscovery of tracked locks (pending platform change) will
     * make the restored table truthful.
     */
    suspend fun isTopUpPending(txDisplayHex: String): Boolean? = try {
        if (!sdkIsStarted()) {
            null
        } else {
            val walletIdHex = source.boundWalletIdOrNull() ?: return null
            val wanted = txDisplayHex.lowercase()
            source.trackedRecoveryLocks(walletIdHex).any {
                it.isResumableTopUp() && it.outpointTxid.toTxidHex() == wanted
            }
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("failed to check pending state for top-up {}", txDisplayHex, t)
        null
    }

    private fun TrackedAssetLock.isResumableTopUp(): Boolean =
        fundingType == TrackedAssetLock.FundingType.IDENTITY_TOP_UP ||
            fundingType == TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND

    companion object {
        private val log = LoggerFactory.getLogger(SdkTopUpRecoveryService::class.java)
    }
}
