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

import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.TopUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Sha256Hash
import org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Platform's minimum asset-lock value for an identity top-up from Core, in duffs (rs-dpp
 * `IdentityTopUpTransition::calculate_min_required_fee_v1`):
 * `fee_version.state_transition_min_fees.identity_topup_base_cost` (500 000 credits) +
 * `dpp_versions.state_transitions.identities.asset_locks
 * .required_asset_lock_duff_balance_for_processing_start_for_identity_top_up` (50 000 duffs)
 * × [CREDITS_PER_DUFF] = 50 500 000 credits. Platform rejects a top-up below it only AFTER the
 * lock is broadcast, so a NEW lock below it is refused before it is built; resuming an earlier,
 * already built lock is never gated by it.
 */
internal const val CORE_MIN_IDENTITY_TOP_UP_DUFFS = 50_500L

/** The [SdkWriteResult.NotBroadcast] reason of a new Core top-up lock below [CORE_MIN_IDENTITY_TOP_UP_DUFFS]. */
internal const val BELOW_IDENTITY_TOP_UP_MINIMUM_REASON = "below the identity top-up minimum"

// ── Source seam ───────────────────────────────────────────────────────

/**
 * The SDK-managed identity a top-up targets: its 32-byte [identityId] (the
 * bytes the SDK's own managed-identity list carries) and its DIP-9
 * [registrationIndex] on the identity chain. The registration index is the
 * key the resume gate matches a pending top-up asset lock on, so it MUST come
 * from the SDK's authoritative managed list — never inferred client-side.
 */
internal data class ManagedIdentityRef(
    val identityId: ByteArray,
    val registrationIndex: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ManagedIdentityRef) return false
        return identityId.contentEquals(other.identityId) &&
            registrationIndex == other.registrationIndex
    }

    override fun hashCode(): Int = 31 * identityId.contentHashCode() + registrationIndex
}

/**
 * The own-identity top-up resume gate's match:
 * - a bound top-up lock (IDENTITY_TOP_UP) at [registrationIndex] that records no recipient or
 *   [identityId];
 * - an unbound one (IDENTITY_TOP_UP_NOT_BOUND) that records [identityId], at whatever index: an
 *   External Send top-up of an identity this wallet manages only later (at its own registration
 *   index, while the lock sits at 0). The SDK resumes it as this identity's top-up whatever its
 *   index (platform `validate_existing_asset_lock_role`), and building instead would pay twice.
 * Never a lock recording another identity (an External Send top-up of someone else's identity,
 * platform#5931, which resuming here would pay to the wrong one), nor an unbound lock recording
 * none ([awaitsTopUpRecipient]): a restore may have rebuilt someone else's, and it waits for the
 * user to assign its recipient (no UI yet).
 */
internal fun TrackedAssetLock.isOwnTopUpResumeCandidate(registrationIndex: Int, identityId: ByteArray): Boolean =
    !awaitsTopUpRecipient() &&
        when (fundingType) {
            TrackedAssetLock.FundingType.IDENTITY_TOP_UP ->
                this.registrationIndex == registrationIndex &&
                    identityRecipient.let { it == null || it.contentEquals(identityId) }
            TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND -> identityRecipient?.contentEquals(identityId) == true
            else -> false
        }

/** Whether this lock is the one at [outPoint] (wire-order txid, vout); false for a null [outPoint]. */
internal fun TrackedAssetLock.isAt(outPoint: Pair<ByteArray, Int>?): Boolean =
    outPoint != null && outpointTxid.contentEquals(outPoint.first) && outpointVout == outPoint.second

/**
 * The asset lock of the own identity's top-up among [rows] (the bound wallet's `asset_locks` rows
 * at the identity's registration index), or null. Only a top-up row
 * ({IDENTITY_TOP_UP, IDENTITY_TOP_UP_NOT_BOUND}) that pays [identityId]: a bound row that records
 * no recipient or [identityId], an unbound row only when it records [identityId]
 * ([isOwnTopUpResumeCandidate]'s rule). An External Send top-up of someone else's identity is
 * stored at the same index (0) and records that identity, so it never matches. Of the matches,
 * the newest ([AssetLockEntity.createdAt]): the lock this top-up just built, not an earlier one.
 */
internal fun ownTopUpLockRow(rows: List<AssetLockEntity>, identityId: ByteArray): AssetLockEntity? =
    rows.filter { row ->
        val recipient = row.identityRecipientId
        when (row.fundingTypeRaw) {
            TrackedAssetLock.FundingType.IDENTITY_TOP_UP.raw -> recipient == null || recipient.contentEquals(identityId)
            TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND.raw -> recipient?.contentEquals(identityId) == true
            else -> false
        }
    }.maxByOrNull { it.createdAt.time }

/**
 * Seam over the Kotlin SDK's identity-CREDITS (top-up) surface
 * ([org.dashfoundation.dashsdk.credits.IdentityCredits]), so the
 * resume-gate / no-double-broadcast orchestration in [SdkTransparentTopUp] is
 * host-JVM unit-testable — the real calls need `libdash_sdk`.
 *
 * The sibling of [TransparentUsernameSource]: same wallet/handle plumbing,
 * but the funding call TOPS UP an EXISTING identity from the wallet's
 * transparent Core UTXOs instead of registering a new one. The top-up FFI
 * FUSES the L1 asset-lock build-from-Core with the Platform top-up
 * registration and returns the new credit balance — there is no intermediate
 * dashj transaction or txid.
 */
internal interface TransparentTopUpSource {
    /** Same contract as [SdkDashPayWriteSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * Resolve [identityIdBase58] against the bound SDK wallet's AUTHORITATIVE
     * managed-identity list, returning its 32-byte id + DIP-9 registration
     * index, or null when the SDK does not manage this identity (so its
     * registration index cannot be reliably obtained — the caller MUST then
     * refuse to build a fresh asset lock, since the resume gate could not
     * match a pending top-up without the index = double-pay risk).
     */
    suspend fun resolveManagedIdentity(walletIdHex: String, identityIdBase58: String): ManagedIdentityRef?

    /**
     * RESUME-GATE query: the UNRESOLVED top-up asset lock the SDK durably
     * tracks for [registrationIndex] (a killed prior attempt that already
     * built — and possibly broadcast — an asset lock), or null when none is
     * outstanding. Backed by
     * [org.dashfoundation.dashsdk.wallet.PlatformWalletManager.trackedIdentityRecoveryAssetLocks],
     * the SDK's RECOVERY query — it returns only locks whose funding has not
     * completed, so any returned lock of top-up [TrackedAssetLock.FundingType]
     * ({IDENTITY_TOP_UP, IDENTITY_TOP_UP_NOT_BOUND}) at
     * [TrackedAssetLock.getRegistrationIndex] == [registrationIndex] must be
     * RESUMED, never rebuilt (rebuilding selects fresh UTXOs = DOUBLE-PAY) — except a lock
     * whose row records a recipient other than [identityId] ([isOwnTopUpResumeCandidate]): an
     * External Send top-up of someone else's identity, which only its recorded-recipient resume
     * may pay.
     */
    suspend fun unresolvedTopUpAssetLock(
        walletIdHex: String,
        registrationIndex: Int,
        identityId: ByteArray
    ): TrackedAssetLock?

    /**
     * RELIABLE post-success txid capture: the DISPLAY-order txid hex of the
     * top-up asset lock of [identityId] the SDK persisted for [registrationIndex]
     * ([ownTopUpLockRow]: never another identity's External Send top-up at the
     * same index, the newest of its own), or null when none is found. Reads the
     * SDK's `asset_locks` Room table (which RETAINS consumed rows) rather than
     * the ELIGIBLE-ONLY native recovery surface ([unresolvedTopUpAssetLock])
     * that DROPS a lock the fresh top-up just consumed — the source of the
     * "Internal" mislabel. The table's `outPointHex` is already
     * `"<display-txid>:<vout>"`, so the returned value needs no wire→display
     * conversion.
     */
    suspend fun topUpAssetLockTxidDisplayHex(walletIdHex: String, registrationIndex: Int, identityId: ByteArray): String?

    /**
     * PLAIN build: top up [identityId] with [amountDuffs] Core duffs from
     * BIP44 [accountIndex], funded by a FRESH asset lock built from the
     * wallet's transparent Core UTXOs. Never consults existing tracked locks
     * — the caller MUST run the resume gate first. Returns the identity's new
     * credit balance, or null when the FFI reported no balance (an
     * unconfirmed outcome the caller treats as ambiguous).
     */
    suspend fun topUpFromCore(
        walletIdHex: String,
        identityId: ByteArray,
        amountDuffs: Long,
        accountIndex: Int
    ): Long?

    /**
     * RESUME build: top up [identityId] reusing the SAME [lock] a prior
     * attempt already built (no fresh UTXO selection — the only re-entry that
     * cannot double-pay). Returns the identity's new credit balance, or null
     * (treated as ambiguous, exactly like [topUpFromCore]).
     */
    suspend fun resumeTopUpFromAssetLock(
        walletIdHex: String,
        identityId: ByteArray,
        lock: TrackedAssetLock
    ): Long?

    /**
     * The `asset_locks.statusRaw` of [walletIdHex]'s asset lock [outPointHex]
     * (`"<display-txid>:<vout>"`), from the SDK's Room table, which keeps consumed rows; null
     * when that wallet has no such row. Throws when it cannot be read.
     */
    suspend fun topUpAssetLockStatus(walletIdHex: String, outPointHex: String): Int?
}

/** Production [TransparentTopUpSource]: boots the SDK on demand. */
internal class DashSdkTransparentTopUpSource(
    private val service: DashSdkService
) : TransparentTopUpSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    private suspend fun wallet(walletIdHex: String): org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet =
        checkNotNull(manager().wallets.value[walletIdHex]) { "SDK wallet not loaded" }

    private fun walletId(walletIdHex: String): ByteArray =
        checkNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun resolveManagedIdentity(
        walletIdHex: String,
        identityIdBase58: String
    ): ManagedIdentityRef? {
        // base58 → the raw 32-byte identity id used to match the SDK's own
        // managed-identity rows. A malformed id throws and is contained by the
        // caller's fail-closed lookup handling.
        val target = Identifier.from(identityIdBase58).toBuffer()
        val state = wallet(walletIdHex).inMemoryIdentityStates()
            .firstOrNull { it.identityId.contentEquals(target) }
            ?: return null
        // getIndex() is the DIP-9 identity-chain registration index; it is the
        // resume-gate key. Use the SDK's own identityId bytes for the calls.
        return ManagedIdentityRef(state.identityId, state.index.toInt())
    }

    override suspend fun unresolvedTopUpAssetLock(
        walletIdHex: String,
        registrationIndex: Int,
        identityId: ByteArray
    ): TrackedAssetLock? =
        manager().trackedIdentityRecoveryAssetLocks(walletId(walletIdHex))
            .firstOrNull { it.isOwnTopUpResumeCandidate(registrationIndex, identityId) }

    override suspend fun topUpAssetLockTxidDisplayHex(
        walletIdHex: String,
        registrationIndex: Int,
        identityId: ByteArray
    ): String? =
        service.databaseOrNull()?.assetLockDao()
            ?.observeByWalletAndIdentityIndex(walletId(walletIdHex), registrationIndex)
            ?.first()
            ?.let { ownTopUpLockRow(it, identityId) }
            ?.outPointHex?.substringBefore(':')

    override suspend fun topUpFromCore(
        walletIdHex: String,
        identityId: ByteArray,
        amountDuffs: Long,
        accountIndex: Int
    ): Long? {
        val manager = manager()
        return manager.identityCredits.topUpFromCore(
            wallet(walletIdHex).handle,
            identityId,
            amountDuffs,
            accountIndex,
            manager.mnemonicResolverHandle
        )
    }

    override suspend fun resumeTopUpFromAssetLock(
        walletIdHex: String,
        identityId: ByteArray,
        lock: TrackedAssetLock
    ): Long? {
        val manager = manager()
        return manager.identityCredits.resumeTopUpWithExistingAssetLock(
            wallet(walletIdHex).handle,
            identityId,
            lock,
            manager.mnemonicResolverHandle
        )
    }

    override suspend fun topUpAssetLockStatus(walletIdHex: String, outPointHex: String): Int? {
        val walletId = walletId(walletIdHex)
        val db = checkNotNull(service.databaseOrNull()) { "SDK database not available" }
        return db.assetLockDao().getByOutPointHex(outPointHex)
            ?.takeIf { it.walletId.contentEquals(walletId) }
            ?.statusRaw
    }
}

// ── Service ───────────────────────────────────────────────────────────

/**
 * [SdkTransparentTopUp.topUpReportingLockTxId]'s [SdkWriteResult.Broadcast] payload: the
 * identity's new [creditBalance] (or [SdkTransparentTopUp.BALANCE_ALREADY_CREDITED]) and,
 * best-effort, the top-up asset lock's DISPLAY-order txid hex.
 *
 * [resumedEarlier]: the resume gate found an EARLIER unresolved top-up lock for this identity and
 * completed THAT one (its amount, not the requested one); no new asset lock was built, so the
 * requested top-up was NOT executed.
 */
data class TopUpOutcome(
    val creditBalance: Long,
    val lockTxIdDisplayHexOrNull: String?,
    val resumedEarlier: Boolean = false
)

/**
 * What a Core top-up of an identity would do if it ran now ([SdkTransparentTopUp.coreTopUpRoute]):
 * the amount pages' preflight for [CORE_MIN_IDENTITY_TOP_UP_DUFFS], which gates only a NEW lock.
 */
enum class CoreTopUpRoute {
    /** No unresolved top-up lock for the identity: a new lock is built, so the minimum applies. */
    NEW_LOCK,

    /** The resume gate would complete an earlier, unresolved top-up lock: no minimum. */
    RESUMES_LOCK,

    /**
     * Could not be told (no bound wallet, an identity the SDK does not manage, or a failed read):
     * the amount page applies no minimum and the send decides ([SdkTransparentTopUp.topUpTransparent]).
     * [ExternalSendService.coreTopUpRoute] tells the route of an identity the wallet does not manage
     * from the external top-up's own resume gate.
     */
    UNKNOWN
}

/**
 * TRANSPARENT-funded identity TOP-UP ("Buy Credits") — the post-cutover
 * replacement for the dashj asset-lock funding path in
 * [de.schildbach.wallet.ui.send.BuyCreditsFragment] /
 * the deleted legacy TopupIdentityWorker. Once the
 * cutover is committed the dashj L1 engine is HELD (0 UTXOs), so building the
 * top-up asset lock with dashj fails `InsufficientMoneyException` — the funds
 * live in the SDK. This routes top-up funding through the SDK's
 * `topUpFromCore` (or, on re-entry, `resumeTopUpWithExistingAssetLock`) which
 * FUSES the asset-lock build-from-Core with the Platform top-up registration
 * and returns the new credit balance — so there is NO dashj tx/txid to feed
 * the legacy txId-keyed [TopupIdentityWorker] chain, and the app observes this
 * executor's direct [SdkWriteResult] outcome instead.
 *
 * Structural sibling of [SdkTransparentUsernameCreation] — same three-valued
 * [SdkWriteResult] contract, same MANDATORY resume gate, same fail-closed
 * discipline. Differences:
 * - it tops up an EXISTING identity rather than creating one, so the target's
 *   [ManagedIdentityRef.registrationIndex] is resolved from the SDK's
 *   AUTHORITATIVE managed-identity list ([TransparentTopUpSource.resolveManagedIdentity]);
 *   an identity the SDK does not manage (no reliable index) fails closed;
 * - the amount is the USER-ENTERED top-up value in Core duffs, not a fixed
 *   username-registration fee;
 * - there is no DPNS-name step and no username outcome — the payload is simply
 *   the new credit balance.
 *
 * Funds safety: there is NO dashj↔SDK fallback on a committed cutover. A
 * MANDATORY RESUME GATE runs before every plain funding call — the SDK commits
 * the asset lock at status Built to SQLite SYNCHRONOUSLY before broadcasting,
 * so a killed + retried top-up reliably finds the same tracked lock and RESUMES
 * it (re-consuming the SAME UTXOs) instead of building a second (different UTXO
 * selection = DOUBLE-PAY). A funding failure that is provably pre-broadcast is
 * [SdkWriteResult.NotBroadcast] (retry-safe — the resume gate re-consumes any
 * lock a retry finds); anything else (including a null FFI return that may have
 * broadcast) is [SdkWriteResult.Ambiguous] — STICKY: this process refuses any
 * further top-up until it restarts (only the resume gate may re-enter after a
 * restart), so the UI can never present a retry that double-pays.
 */
@Singleton
class SdkTransparentTopUp internal constructor(
    private val source: TransparentTopUpSource,
    /**
     * True once the cutover is COMMITTED (persisted CUT_OVER / SETTLED — the
     * dashj engine is held). This path is only ever ROUTED to post-cutover;
     * the gate is a belt-and-suspenders fail-closed so a stray pre-cutover
     * call submits nothing.
     */
    private val cutoverCommitted: suspend () -> Boolean,
    /**
     * Record a [TopUp] row keyed by the top-up asset-lock txid (DISPLAY-order
     * hex) for the given identity, so the app-side records can label this L1
     * asset lock as a "Topup" instead of the SDK's neutral "Internal"
     * classification (AssetLockKindResolver reads TopUpsDao.getByTxId). The SDK
     * top-up FFI fuses the asset-lock build with the Platform registration and
     * returns no dashj tx/txid, so nothing else records this row. Best-effort —
     * no-op default keeps the host-JVM tests (which have no Room) inert.
     */
    private val recordTopUp: suspend (txDisplayHex: String, toUserId: String) -> Unit = { _, _ -> },
    /**
     * Seed the asset-lock kind ([AssetLockKind.TOPUP]) in-memory the instant
     * the top-up funding txid is known, so the FIRST time the engine feed
     * classifies this L1 asset lock it already reads as "Topup" instead of
     * momentarily showing "Internal" until the [recordTopUp] Room insert lands
     * (the visible-flip fix). Best-effort — no-op default keeps the host-JVM
     * tests inert.
     */
    private val seedAssetLockKind: (displayHex: String, kind: AssetLockKind) -> Unit = { _, _ -> },
    /**
     * True while an uncertain BIP70 payment's inputs are exposed to the engine's coin selection
     * ([de.schildbach.wallet.payments.PendingPaymentFundingGate]); a FRESH funding build is then
     * refused with [L1_PENDING_PAYMENT_UNPROTECTED_REASON]. Resuming a tracked lock is not asked.
     * Default false: constructions that don't wire the gate keep their behavior.
     */
    private val freshFundingBlocked: suspend () -> Boolean = { false },
    /** Shared with a resubmission's reactivation; see [de.schildbach.wallet.payments.FundingSelectionLock]. */
    private val fundingSelection: de.schildbach.wallet.payments.FundingSelectionLock,
    /**
     * Runs the resume-or-build decision and its call with no top-up recovery drain pass in
     * progress ([SdkTopUpRecoveryService.excludingDrain]). Not reentrant. Default: no drain to
     * exclude (host tests that do not exercise it).
     */
    private val excludingDrain: suspend (suspend () -> SdkWriteResult<Long>) -> SdkWriteResult<Long> = { it() }
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        sdkL1SendService: SdkL1SendService,
        topUpsDao: TopUpsDao,
        assetLockKindResolver: AssetLockKindResolver,
        fundingGate: de.schildbach.wallet.payments.PendingPaymentFundingGate,
        topUpRecovery: SdkTopUpRecoveryService
    ) : this(
        source = DashSdkTransparentTopUpSource(sdkService),
        cutoverCommitted = { sdkL1SendService.cutoverCommitted() },
        recordTopUp = { txDisplayHex, toUserId ->
            topUpsDao.insert(TopUp(Sha256Hash.wrap(txDisplayHex), toUserId))
        },
        seedAssetLockKind = { displayHex, kind ->
            assetLockKindResolver.seed(displayHex, kind)
        },
        freshFundingBlocked = { fundingGate.isFreshFundingBlocked() },
        fundingSelection = fundingGate.selectionLock,
        excludingDrain = { block -> topUpRecovery.excludingDrain(block) }
    )

    /** Test seam: the funding call blocks on network I/O — keep it off main. */
    var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /** [freshFundingBlocked], failing closed. */
    private suspend fun isFreshFundingBlockedSafe(): Boolean = try {
        freshFundingBlocked()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("could not check for unprotected pending payments; refusing the fresh build", t)
        true
    }

    /**
     * Process-level guard shared across BuyCredits screen instances (this is a
     * [Singleton]): single-flight + STICKY-ambiguous. Guards every entry to
     * [topUp] under [this].
     */
    private enum class Guard { IDLE, IN_FLIGHT, AMBIGUOUS_STICKY }

    private var guard: Guard = Guard.IDLE
    private var stickyAmbiguousCause: Throwable? = null

    /**
     * Whether the cutover is committed — the routing signal the BuyCredits go
     * handler uses to pick this path over the dashj asset-lock path. Contained:
     * a read failure reads as NOT committed (dashj rules).
     */
    suspend fun isCutoverCommitted(): Boolean = try {
        cutoverCommitted()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        log.warn("failed to read the cutover state; treating as not committed", e)
        false
    }

    /**
     * Top up [identityIdBase58] by [amountDuffs] Core duffs (the user-entered
     * amount), resume-gated. The awaited entry point the BuyCredits go handler
     * calls inline; it observes the returned [SdkWriteResult] directly. Enforces
     * single-flight + sticky-ambiguous under [this]:
     * - a concurrent in-flight top-up → [SdkWriteResult.NotBroadcast] (nothing
     *   attempted);
     * - a prior AMBIGUOUS outcome this process → sticky [SdkWriteResult.Ambiguous]
     *   (never retried);
     * - a Broadcast/NotBroadcast outcome resets to IDLE so a later, deliberate
     *   top-up (or a retry after a provably-pre-broadcast refusal) is allowed.
     *
     * [newUserIntent] MUST be true only for the FIRST execution of a freshly
     * enqueued purchase (a deliberate user tap that has not reached the SDK
     * before). It is what legitimizes the fresh-build-on-consumed carve-out in
     * [topUpTransparent]: on a new intent, a tracked lock Platform rejects as
     * already consumed PREDATES this request (stale bookkeeping from an earlier
     * purchase) and may be ignored. On a WorkManager RERUN of the same purchase
     * (the process died after the SDK hand-off) it must be FALSE: the consumed
     * lock is then this purchase's OWN completed asset lock, and fresh-building
     * would broadcast a SECOND full-amount lock — one tap, two charges.
     * Deliberately no default: every caller must decide.
     */
    suspend fun topUp(
        identityIdBase58: String,
        amountDuffs: Long,
        newUserIntent: Boolean
    ): SdkWriteResult<Long> = topUpGuarded(identityIdBase58, amountDuffs, newUserIntent, onLockTxId = {})

    /**
     * [topUp], and on [SdkWriteResult.Broadcast] also the DISPLAY-order txid of the top-up's
     * asset lock ([TopUpOutcome.lockTxIdDisplayHexOrNull]) — the same post-success capture that
     * labels the lock "Topup". Best-effort: an unrecoverable txid is null and never changes the
     * outcome. [TopUpOutcome.resumedEarlier] says the Broadcast completed an EARLIER unresolved
     * top-up lock the resume gate found, not a new one of [amountDuffs]: the caller must not
     * report it as this request.
     */
    suspend fun topUpReportingLockTxId(
        identityIdBase58: String,
        amountDuffs: Long,
        newUserIntent: Boolean
    ): SdkWriteResult<TopUpOutcome> {
        val lockTxId = AtomicReference<String?>(null)
        val resumedEarlier = AtomicBoolean(false)
        return when (
            val result = topUpGuarded(
                identityIdBase58,
                amountDuffs,
                newUserIntent,
                onLockTxId = { lockTxId.set(it) },
                onResumedEarlier = { resumedEarlier.set(true) }
            )
        ) {
            is SdkWriteResult.Broadcast ->
                SdkWriteResult.Broadcast(TopUpOutcome(result.value, lockTxId.get(), resumedEarlier.get()))
            is SdkWriteResult.NotBroadcast -> result
            is SdkWriteResult.Ambiguous -> result
        }
    }

    private suspend fun topUpGuarded(
        identityIdBase58: String,
        amountDuffs: Long,
        newUserIntent: Boolean,
        onLockTxId: (String) -> Unit,
        onResumedEarlier: () -> Unit = {}
    ): SdkWriteResult<Long> {
        synchronized(this) {
            when (guard) {
                Guard.IN_FLIGHT -> {
                    log.warn("transparent top-up refused: an operation is already in flight")
                    return SdkWriteResult.NotBroadcast("a top-up is already in progress")
                }
                Guard.AMBIGUOUS_STICKY -> {
                    log.error("transparent top-up refused: a prior top-up outcome is unconfirmed (sticky)")
                    return SdkWriteResult.Ambiguous(
                        stickyAmbiguousCause
                            ?: IllegalStateException("previous top-up outcome unconfirmed")
                    )
                }
                Guard.IDLE -> guard = Guard.IN_FLIGHT
            }
        }
        val result = try {
            withContext(ioDispatcher) {
                topUpTransparent(
                    identityIdBase58,
                    amountDuffs,
                    newUserIntent,
                    onLockTxId = onLockTxId,
                    onResumedEarlier = onResumedEarlier
                )
            }
        } catch (t: Throwable) {
            // A thrown (non-cancellation) failure escaping the pipeline is, by
            // the money-path contract, treated as unconfirmed: it may have
            // broadcast. Make it sticky. Cancellation resets so a retry is
            // possible (nothing about a cancelled coroutine confirms a spend
            // beyond what the resume gate already covers).
            synchronized(this) {
                guard = if (t is CancellationException) Guard.IDLE else Guard.AMBIGUOUS_STICKY
                if (t !is CancellationException) stickyAmbiguousCause = t
            }
            throw t
        }
        synchronized(this) {
            when (result) {
                is SdkWriteResult.Ambiguous -> {
                    guard = Guard.AMBIGUOUS_STICKY
                    stickyAmbiguousCause = result.cause
                }
                // Both Broadcast (a real, completed top-up — repeatable) and
                // NotBroadcast (provably nothing spent) return to IDLE.
                else -> guard = Guard.IDLE
            }
        }
        return result
    }

    /**
     * Read-only preflight for the amount pages: whether a top-up of [identityIdBase58] would now
     * build a NEW asset lock ([CoreTopUpRoute.NEW_LOCK], refused below
     * [CORE_MIN_IDENTITY_TOP_UP_DUFFS]) or resume the unresolved one the resume gate finds
     * ([CoreTopUpRoute.RESUMES_LOCK], any amount). The same lookups, in the same order, as
     * [topUpTransparent]'s resume gate: the bound wallet, the identity's registration index from
     * the SDK's managed list, then [TransparentTopUpSource.unresolvedTopUpAssetLock].
     *
     * A lookup that fails, or an identity the SDK does not manage, is [CoreTopUpRoute.UNKNOWN],
     * never NEW_LOCK: [topUpTransparent] does not read a failed lookup as "no lock" either (it
     * refuses the send), so the page must not tell a user who may hold a resumable lock that the
     * amount is too small. Advisory only: takes no guard, and the send re-reads everything. A lock
     * Platform rejects as already consumed (the send's one fresh-build retry) still reads
     * RESUMES_LOCK here; the send then applies the minimum to that fresh build.
     */
    suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute = try {
        withContext(ioDispatcher) {
            val idBase58 = identityIdBase58.trim()
            val walletId = if (idBase58.isEmpty()) null else source.boundWalletIdOrNull()
            val ref = walletId?.let { source.resolveManagedIdentity(it, idBase58) }
            when {
                walletId == null || ref == null -> CoreTopUpRoute.UNKNOWN
                source.unresolvedTopUpAssetLock(walletId, ref.registrationIndex, ref.identityId) != null ->
                    CoreTopUpRoute.RESUMES_LOCK
                else -> CoreTopUpRoute.NEW_LOCK
            }
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("top-up preflight: lock lookup failed; unknown ({})", safeErrorSummary(t))
        CoreTopUpRoute.UNKNOWN
    }

    /**
     * The full pipeline. One funding attempt (resume-gated); the
     * [SdkWriteResult] three-valued contract holds
     * ([SdkWriteResult.Ambiguous] is never retried by anyone).
     */
    suspend fun topUpTransparent(
        identityIdBase58: String,
        amountDuffs: Long,
        /** See [topUp] — gates the fresh-build-on-consumed carve-out below. */
        newUserIntent: Boolean,
        /**
         * Internal: the outpoint of a tracked lock the resume gate must
         * IGNORE — set on the single self-retry taken after that lock was
         * rejected as already-consumed (see the catch below). Non-null also
         * means "this is the retry", so it can never loop.
         */
        skipLockOutpoint: Pair<ByteArray, Int>? = null,
        /**
         * Receives the DISPLAY-order txid of the top-up's asset lock once it is known on a
         * successful top-up (best-effort; see [topUpReportingLockTxId]). Must not throw.
         */
        onLockTxId: (String) -> Unit = {},
        /**
         * Called, on a [newUserIntent], before a [SdkWriteResult.Broadcast] that consumed an
         * EARLIER request's unresolved top-up lock the resume gate found (its amount, not
         * [amountDuffs]) instead of building a new one ([TopUpOutcome.resumedEarlier]). Must not
         * throw.
         */
        onResumedEarlier: () -> Unit = {}
    ): SdkWriteResult<Long> {
        // Fail closed unless the cutover is committed — pre-cutover this path
        // must submit nothing (the dashj path owns funding then).
        val committed = try {
            cutoverCommitted()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("cutover state read failed", t)
        }
        if (!committed) return SdkWriteResult.NotBroadcast("cutover not committed")

        if (amountDuffs <= 0L) {
            return notBroadcast("non-positive top-up amount", null)
        }
        val idBase58 = identityIdBase58.trim()
        if (idBase58.isEmpty()) {
            return notBroadcast("no identity to top up", null)
        }

        val walletId = try {
            source.boundWalletIdOrNull()
                ?: return notBroadcast("app wallet not bound to the SDK", null)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("SDK bootstrap/bind lookup failed", t)
        }

        // Resolve the target identity's id + DIP-9 registration index from the
        // SDK's AUTHORITATIVE managed list. Without a reliable registration
        // index the resume gate cannot match a pending top-up, so a lookup
        // FAILURE or a not-managed identity fails closed (never a fresh build).
        val ref = try {
            source.resolveManagedIdentity(walletId, idBase58)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("identity resolution failed", t)
        } ?: return notBroadcast("identity not managed by the SDK (no registration index)", null)

        // The lock open for this identity when this request began, read BEFORE waiting for a
        // drain pass: a pass already running may complete it while this request waits, and it
        // answers this request as much as a lock still open would ([resumeOrBuildTopUp]). A
        // failed read cannot prove no lock exists: nothing is built.
        val openAtStart = try {
            source.unresolvedTopUpAssetLock(walletId, ref.registrationIndex, ref.identityId)
                ?.takeUnless { it.isAt(skipLockOutpoint) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("resume-gate recovery lookup failed", t)
        }
        // The gate's own read and the resume or build it decides run with no recovery drain in
        // between (#1710): a drain consuming the lock found here would otherwise leave this
        // request rebuilding over it.
        return excludingDrain {
            resumeOrBuildTopUp(
                walletId,
                ref,
                idBase58,
                amountDuffs,
                newUserIntent,
                openAtStart,
                skipLockOutpoint,
                onLockTxId,
                onResumedEarlier
            )
        }
    }

    /**
     * [topUpTransparent]'s resume gate and funding spend, run under [excludingDrain]. The
     * self-retry after a consumed lock runs here again, inside the same exclusion (it is not
     * reentrant). [openAtStart]: the lock the read before the wait found, or null.
     */
    private suspend fun resumeOrBuildTopUp(
        walletId: String,
        ref: ManagedIdentityRef,
        idBase58: String,
        amountDuffs: Long,
        newUserIntent: Boolean,
        openAtStart: TrackedAssetLock?,
        skipLockOutpoint: Pair<ByteArray, Int>?,
        onLockTxId: (String) -> Unit,
        onResumedEarlier: () -> Unit
    ): SdkWriteResult<Long> {
        // MANDATORY RESUME GATE — runs BEFORE the plain funding call. If a
        // killed prior attempt already built (and maybe broadcast) a top-up
        // asset lock for THIS registration index, resume it (re-consumes the
        // SAME UTXOs); otherwise build fresh. Calling the plain path while an
        // unresolved lock exists would select DIFFERENT UTXOs = DOUBLE-PAY.
        val existingLock = try {
            source.unresolvedTopUpAssetLock(walletId, ref.registrationIndex, ref.identityId)
                // Drop a lock Platform already rejected as consumed on this
                // call's first pass: it is stale bookkeeping, not a resumable
                // candidate, and re-picking it would fail forever. The SDK does
                // not mark it consumed: it records it "recovered from chain"
                // (status 5, consumption unknown), which the recovery list
                // still offers.
                ?.takeUnless { it.isAt(skipLockOutpoint) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // A failed recovery lookup cannot prove no lock exists — refuse the
            // FRESH build rather than risk a double-pay. Retry-safe: nothing
            // was spent.
            return notBroadcast("resume-gate recovery lookup failed", t)
        }

        // The lock open when this request began is no longer the one the gate offers: it may
        // have left the open list while this request waited for a drain pass. Its stored status
        // decides, and nothing is built in any case but the first:
        // - still open (only no longer the first offered): the gate goes on with what it found;
        // - consumed: that earlier top-up completed and answers this request;
        // - refunded: it paid nothing and its coins came back; this request built nothing;
        // - no row, another status, or a status that cannot be read: whether it paid is unknown.
        //   Ambiguous, not "nothing sent": a later attempt reading "nothing sent" would build a
        //   second lock while this one may have been credited.
        if (openAtStart != null && existingLock?.isAt(openAtStart.outpointTxid to openAtStart.outpointVout) != true) {
            val outcome = try {
                leftLockOutcome(source.topUpAssetLockStatus(walletId, openAtStart.outPointKey()))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("top-up lock status unreadable after waiting for top-up recovery", t)
                return SdkWriteResult.Ambiguous(t)
            }
            when (outcome) {
                LeftLockOutcome.COMPLETED -> {
                    log.info("an earlier top-up lock at index {} was completed while this top-up waited", ref.registrationIndex)
                    labelCreditedLock(openAtStart, idBase58, onLockTxId)
                    if (newUserIntent) onResumedEarlier()
                    return SdkWriteResult.Broadcast(BALANCE_ALREADY_CREDITED)
                }
                LeftLockOutcome.STILL_OPEN -> if (existingLock == null) {
                    return notBroadcast("a tracked top-up lock is open but not offered for resume", null)
                }
                LeftLockOutcome.REFUNDED ->
                    return notBroadcast("the earlier top-up lock was refunded while this top-up waited", null)
                LeftLockOutcome.UNKNOWN -> return SdkWriteResult.Ambiguous(
                    IllegalStateException("an earlier top-up lock left the open list with an unknown outcome")
                )
            }
        }

        // A fresh lock below Platform's minimum would be broadcast and then rejected: refuse it
        // before it is built. Only a NEW lock: a resumed one is whatever was locked earlier.
        if (existingLock == null && amountDuffs < CORE_MIN_IDENTITY_TOP_UP_DUFFS) {
            return notBroadcast(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON, null)
        }

        // A fresh build selects new inputs; refuse it while an uncertain payment's are exposed.
        // Nothing has been spent, so the purchase is the user's to retry once that resolves.
        if (existingLock == null && isFreshFundingBlockedSafe()) {
            return SdkWriteResult.NotBroadcast(L1_PENDING_PAYMENT_UNPROTECTED_REASON)
        }

        // THE funding spend — one attempt (resume or fresh build).
        val newBalance: Long? = try {
            if (existingLock != null) {
                log.info(
                    "resuming transparent identity top-up at index {} from tracked asset lock (status={})",
                    ref.registrationIndex,
                    existingLock.status
                )
                source.resumeTopUpFromAssetLock(walletId, ref.identityId, existingLock)
            } else {
                // Asked again under the shared selection lock and held through the build (review
                // 4309551218): a resubmission's reactivation cannot slip in between.
                val selected = fundingSelection.selectIfAllowed({ isFreshFundingBlockedSafe() }) {
                    source.topUpFromCore(
                        walletIdHex = walletId,
                        identityId = ref.identityId,
                        amountDuffs = amountDuffs,
                        accountIndex = ACCOUNT_INDEX
                    )
                } ?: return SdkWriteResult.NotBroadcast(L1_PENDING_PAYMENT_UNPROTECTED_REASON)
                selected.value
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // A RESUME that Platform rejects as already-consumed is NOT
            // ambiguous: those credits provably landed on an earlier attempt.
            // What that MEANS depends on whose attempt it was:
            //
            // - NOT a new user intent (a WorkManager RERUN of this same
            //   purchase after a mid-flight process death): the consumed lock
            //   is this purchase's OWN asset lock — Platform consumed it
            //   before the death (the state observed live 2026-08-04), so the
            //   purchase COMPLETED. Terminal SUCCESS, never a fresh build:
            //   rebuilding here broadcast a SECOND full-amount asset lock for
            //   the same tap (one tap, two charges).
            //
            // - A NEW user intent (first execution of a fresh purchase): the
            //   consumed lock PREDATES this request. Not yet known stale (the
            //   lock was not "recovered from chain", status 5, both when this
            //   request began and in the snapshot resumed): this rejection is
            //   the first anyone learns it completed, so that earlier top-up
            //   answers this request and nothing is built. Known stale: the
            //   SDK records a lock so after Platform's first such rejection
            //   (or a restore rebuilt it), and the recovery list keeps
            //   offering it, so the resume gate would keep picking this dead
            //   lock and every future purchase would fail. Treat that one as
            //   "not a resumable candidate" and retry the pipeline ONCE, which
            //   then takes the fresh-build branch. Safe: the rejection proves
            //   the lock's outputs are spent, and the flag stops it from ever
            //   looping.
            if (existingLock != null && isAlreadyConsumed(t) && skipLockOutpoint == null) {
                if (!newUserIntent) {
                    log.warn(
                        "rerun resume hit this purchase's own already-consumed lock at index {} — " +
                            "its credits landed on the earlier attempt; terminal success, no fresh build",
                        ref.registrationIndex
                    )
                    // Same best-effort Topup labelling as the success tail —
                    // the attempt that actually credited died before recording.
                    labelCreditedLock(existingLock, idBase58, onLockTxId)
                    // The rejection proved consumption, not a balance — report
                    // the sentinel; the credits are on the identity regardless.
                    return SdkWriteResult.Broadcast(BALANCE_ALREADY_CREDITED)
                }
                // [existingLock] is the snapshot read before this resume. Not known stale
                // ([isKnownStaleWhenConsumed]): this rejection is the first anyone learns that
                // lock completed (a submission whose result was lost), or a drain learned it
                // while this request waited. That earlier top-up answers this request.
                val statusAtStart = openAtStart?.takeIf { it.isAt(existingLock.outpointTxid to existingLock.outpointVout) }?.status
                if (!existingLock.isKnownStaleWhenConsumed(statusAtStart)) {
                    log.info("an earlier top-up lock at index {} had already completed", ref.registrationIndex)
                    labelCreditedLock(existingLock, idBase58, onLockTxId)
                    onResumedEarlier()
                    return SdkWriteResult.Broadcast(BALANCE_ALREADY_CREDITED)
                }
                log.warn(
                    "resume hit a known stale already-consumed lock at index {}; " +
                        "ignoring that tracked lock and building fresh",
                    ref.registrationIndex
                )
                return resumeOrBuildTopUp(
                    walletId,
                    ref,
                    idBase58,
                    amountDuffs,
                    newUserIntent,
                    openAtStart = null,
                    skipLockOutpoint = existingLock.outpointTxid to existingLock.outpointVout,
                    onLockTxId = onLockTxId,
                    onResumedEarlier = onResumedEarlier
                )
            }
            return when (val classified = classifyBroadcastFailure(t)) {
                is SdkWriteResult.NotBroadcast -> {
                    log.warn("transparent identity top-up rejected pre-broadcast", t)
                    classified
                }
                else -> {
                    log.error(
                        "transparent identity top-up outcome unconfirmed — the asset lock MAY be on " +
                            "chain; it stays durably tracked and the resume gate re-consumes it. Do NOT retry",
                        t
                    )
                    SdkWriteResult.Ambiguous(t)
                }
            }
        }

        if (newBalance == null) {
            // The FFI returned without a balance and without throwing. It FUSES
            // build + broadcast + registration, so a null return after entering
            // the native call is genuinely unconfirmed — it may have broadcast
            // an asset lock (which is durably tracked and the resume gate covers
            // on the next deliberate attempt). Fail SAFE: ambiguous, never
            // auto-retry.
            log.error(
                "transparent identity top-up at index {} returned no balance — outcome unconfirmed; " +
                    "the asset lock MAY be on chain and stays tracked. Do NOT retry",
                ref.registrationIndex
            )
            return SdkWriteResult.Ambiguous(
                IllegalStateException("top-up returned no credit balance")
            )
        }

        log.info(
            "transparent-funded identity top-up at index {} — {} duffs, new credit balance {}",
            ref.registrationIndex,
            amountDuffs,
            newBalance
        )

        // Capture the top-up asset-lock txid so the app-side records can label
        // this L1 asset lock as a "Topup" instead of the SDK's neutral "Internal"
        // classification (AssetLockKindResolver reads TopUpsDao.getByTxId). The
        // resume branch already holds the lock; the fresh branch re-queries the
        // recovery/resume-gate query (committed to the SDK store at status Built
        // before broadcast). Best-effort and post-success: a top-up that cannot
        // cleanly recover the txid still succeeds — the row stays "Internal".
        try {
            // The resume branch already holds the lock (wire-order txid → display).
            // The fresh branch's top-up CONSUMED the lock, so the eligible-only
            // recovery query now DROPS it — read the retaining `asset_locks` Room
            // table instead (already display form, no displayHexOf conversion).
            val lockTxidDisplayHex = existingLock?.let { displayHexOf(it.outpointTxid) }
                ?: source.topUpAssetLockTxidDisplayHex(walletId, ref.registrationIndex, ref.identityId)
            if (lockTxidDisplayHex != null) {
                // Seed the kind in-memory FIRST (synchronous, same turn) so the
                // first feed classification already reads "Topup"; the Room
                // insert below is the durable backstop across restarts. Same
                // display-hex key the resolver hashes into TopUpsDao.getByTxId.
                onLockTxId(lockTxidDisplayHex)
                seedAssetLockKind(lockTxidDisplayHex, AssetLockKind.TOPUP)
                recordTopUp(lockTxidDisplayHex, idBase58)
            } else {
                log.warn(
                    "top-up at index {} succeeded but its asset-lock txid was not recoverable; " +
                        "the row stays labelled Internal",
                    ref.registrationIndex
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("failed to capture/record top-up asset-lock txid", t)
        }

        // On a new intent the resume branch completed an EARLIER request's lock (whatever amount
        // it locked), not a top-up of amountDuffs. (On a rerun the lock is this request's own.)
        if (existingLock != null && newUserIntent) onResumedEarlier()
        return SdkWriteResult.Broadcast(newBalance)
    }

    /**
     * Best-effort "Topup" labelling of the own top-up [lock] whose credits landed without this
     * call recording them: its txid to [onLockTxId], the kind seed and the `topups` row.
     */
    private suspend fun labelCreditedLock(lock: TrackedAssetLock, idBase58: String, onLockTxId: (String) -> Unit) {
        try {
            val lockTxidDisplayHex = displayHexOf(lock.outpointTxid)
            onLockTxId(lockTxidDisplayHex)
            seedAssetLockKind(lockTxidDisplayHex, AssetLockKind.TOPUP)
            recordTopUp(lockTxidDisplayHex, idBase58)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("failed to capture/record the already-credited top-up asset-lock txid", t)
        }
    }

    private fun notBroadcast(reason: String, cause: Throwable?): SdkWriteResult.NotBroadcast {
        log.info("transparent top-up not attempted ({})", reason, cause)
        return SdkWriteResult.NotBroadcast(reason, cause)
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkTransparentTopUp::class.java)

        /** BIP44 account the top-up asset lock is funded from (same as the SDK's plain send). */
        private const val ACCOUNT_INDEX = 0

        /**
         * [SdkWriteResult.Broadcast] value when a worker RERUN found this
         * purchase's own already-consumed asset lock: the credits provably
         * landed on the earlier attempt, but the rejected resume reported no
         * balance, so the new balance is unknown. The purchase itself is a
         * SUCCESS.
         */
        const val BALANCE_ALREADY_CREDITED = -1L
    }
}
