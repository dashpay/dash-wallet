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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.dash.wallet.common.money.Dash

/**
 * Direction of one shielded activity entry, from the wallet's point of
 * view: [IN] funds arrived in the shielded pool, [OUT] funds left it,
 * [INTERNAL] a self-transfer (e.g. shielding the wallet's own credits
 * into its own pool).
 */
enum class ShieldedActivityDirection { IN, OUT, INTERNAL }

/**
 * One user-facing shielded activity entry, mapped from the SDK's Room
 * `shielded_activities` row into app-neutral types for the upcoming
 * shielded-balances UI. Deliberately small: the UI phase renders a
 * timeline of (direction, amount, time, optional memo).
 *
 * @param id stable row id — the SDK's `entryId` (sha256 of the entry's
 *   visible output commitments) as lowercase hex; usable as a list key.
 * @param direction see [ShieldedActivityDirection].
 * @param timestampMs record time, Unix milliseconds; `0` = UNKNOWN. The SDK
 *   stamps live-recorded entries with the wall clock, but every scan-derived
 *   entry (a restore, and every third-party receive) carries `created_at_ms: 0`
 *   — chain data has no per-note time (rs-platform-wallet `activity.rs`,
 *   `derive_activity_from_scan_data`). Never render it as the epoch.
 * @param memo decoded UTF-8 text memo, or null when the entry carries no
 *   (readable) memo. Never logged by the service.
 */
data class ShieldedActivityEntry(
    val id: String,
    val direction: ShieldedActivityDirection,
    val timestampMs: Long,
    val memo: String?,
    /**
     * The SDK's `ShieldedActivityKind::tag` (see [ShieldedActivityKindTag]).
     * Passed through unchanged: an unknown future tag is kept so a consumer
     * can decide to skip it rather than render it as a known kind.
     */
    val kindTag: Int,
    /** ZIP-32 account index of the sub-wallet the entry belongs to (part of the row key). */
    val accountIndex: Int,
    /** Principal amount in Platform credits (never negative), exact (the unfloored source of [amount]). */
    val amountCredits: Long,
    /**
     * The state-transition fee in Platform credits, or null when the SDK did
     * not record one (`hasFee == false`) or recorded an invalid (negative)
     * value. Null means UNKNOWN, never zero.
     */
    val feeCredits: Long?,
    /** Settlement state, as the SDK recorded it. */
    val status: ShieldedActivityStatus,
    /**
     * The SDK's raw counterparty bytes (43-byte Orchard address, 21-byte
     * serialized Platform address, or a Core output script), empty when none.
     * Address data: never logged (see [toString]).
     */
    val counterparty: ByteArray = ByteArray(0),
    /**
     * The identity the kind carries (created / funding / topped-up identity
     * for kinds 6 / 8 / 9), empty otherwise. Never logged.
     */
    val identityId: ByteArray = ByteArray(0),
    /**
     * The SDK's `noteCmxs`: the concatenated 32-byte commitments of the
     * entry's wallet-visible outputs (own notes and OVK-recovered sends).
     * Links an entry to its `shielded_notes` rows (see [minNotePositionOf]).
     */
    val noteCmxs: ByteArray = ByteArray(0),
    /**
     * The SDK's `spentNullifiers`: the concatenated 32-byte nullifiers of the entry's account's
     * own notes it spent (a live pool spend's selected notes, or a restored spend's rho-linked
     * ones); empty for an entry that spent no shielded notes (a shield, including one paying an
     * Orchard address from Platform or an identity) or whose spent notes the restore could not
     * link. Never logged.
     */
    val spentNullifiers: ByteArray = ByteArray(0),
    /** The Platform block height the SDK recorded the entry at, or null when it has none. */
    val blockHeight: Long? = null
) {
    /**
     * Principal amount (fees excluded), [amountCredits] converted from Platform
     * credits to [Dash] (floor at 1e11 credits / DASH → 1e8 duffs / DASH).
     */
    val amount: Dash
        get() = creditsToDash(amountCredits)

    /**
     * True while the entry's state transition has not been confirmed by a
     * shielded sync pass ([ShieldedActivityStatus.PENDING]).
     */
    val pending: Boolean
        get() = status == ShieldedActivityStatus.PENDING

    /** Value-free: amounts, memo, ids and counterparties never reach a log. */
    override fun toString(): String =
        "ShieldedActivityEntry(kindTag=$kindTag, direction=$direction, status=$status)"
}

/**
 * One [ShieldedBalanceService.observeShieldedActivityOrNotReady] emission: the
 * ready wallet's mapped activity, newest first. [walletIdHex] identifies the
 * wallet the rows belong to — never log it.
 */
class ShieldedActivitySnapshot(
    val walletIdHex: String,
    val entries: List<ShieldedActivityEntry>
) {
    override fun toString(): String = "ShieldedActivitySnapshot(entries=${entries.size})"
}

/**
 * Settlement state of a surfaced [ShieldedActivityEntry]: the SDK's own status
 * tag. [UNKNOWN] is its "cannot tell yet" state; [FAILED] a definitively failed
 * operation (its notes were never spent — it moved nothing), shown in the
 * history as such.
 */
enum class ShieldedActivityStatus { PENDING, CONFIRMED, UNKNOWN, FAILED }

/**
 * The value, in credits, of every note commitment the wallet's store knows, keyed
 * by cmx as lowercase hex: [own] = the wallet's own notes (`shielded_notes`, spent
 * or not), [outgoing] = the OVK-recovered notes it sent to others
 * (`shielded_outgoing_notes`). The evidence [reconstructedPrincipalCredits]
 * rebuilds an entry's principal from when the SDK recorded none.
 */
class ShieldedNoteValues(val own: Map<String, Long>, val outgoing: Map<String, Long>) {
    /** Value-free: note values never reach a log. */
    override fun toString(): String = "ShieldedNoteValues(own=${own.size}, outgoing=${outgoing.size})"

    companion object {
        val EMPTY = ShieldedNoteValues(emptyMap(), emptyMap())
    }
}

/**
 * The SDK's `ShieldedActivityKind::tag` values (`ShieldedActivityEntity.kindTag`
 * at the pinned SDK). Kept as plain ints because the column is an int and a
 * future SDK may add tags this app does not know.
 */
object ShieldedActivityKindTag {
    /** Type 15: the wallet's Platform addresses → its own pool. */
    const val SHIELD = 0

    /** Type 18: a Core asset lock → the pool (the Core tx renders as an L1 row). */
    const val SHIELD_FROM_ASSET_LOCK = 1

    /** A note received from another wallet. */
    const val RECEIVED = 2

    /** Type 16: pool → another Orchard address. */
    const val SENT = 3

    /** Type 17: pool → a transparent Platform address. */
    const val UNSHIELD = 4

    /** Type 19: pool → Core (the Core tx renders as an L1 row). */
    const val WITHDRAWAL = 5

    /** Type 20: pool → a new identity (username registration). */
    const val IDENTITY_CREATE = 6

    /**
     * An own spend the SDK could not classify further: live, an own-change-only
     * spend (amount 0, fee recorded); restored, the scan deriver's residual (no
     * fee — rs-platform-wallet `activity.rs`). At the pinned SDK it never
     * carries a counterparty.
     */
    const val SHIELDED_SPEND = 7

    /** Type 21: an identity → the pool. */
    const val SHIELD_FROM_IDENTITY = 8

    /** Type 22: pool → an existing identity (top-up). */
    const val IDENTITY_TOP_UP = 9
}

/**
 * Outcome payload of [ShieldedBalanceService.shieldFromWallet] on the
 * [SdkWriteResult.Broadcast] arm. The operation is TWO-staged Rust-side
 * (see the method KDoc): (a) an L1 asset-lock transaction is built from
 * the SDK wallet's Core UTXOs and broadcast, then (b) the Type 18
 * `ShieldFromAssetLock` transition consumes the lock into the shielded
 * pool. Stage (a) is the real L1 spend — once it happened the result is
 * `Broadcast` even if (b) still needs a retry.
 */
enum class ShieldFromWalletOutcome {
    /** Both stages done: lock broadcast AND the shield transition submitted. */
    COMPLETED,

    /**
     * The L1 asset lock was broadcast (funds left the spendable balance)
     * but the shield transition did not complete. The lock is tracked in
     * the SDK's persistence and [ShieldedBalanceService.resumePendingWalletShields]
     * retries stage (b) idempotently — the UI should tell the user the
     * transfer will finish automatically, and must NOT offer a manual
     * "send again".
     */
    SHIELD_PENDING_RETRY
}

/**
 * Outcome payload of [ShieldedBalanceService.shieldFromWalletToAddress] on the
 * [SdkWriteResult.Broadcast] arm: the staged [outcome] plus, best-effort, the txid of the L1
 * asset lock the call built ([lockTxIdOrNull], DISPLAY-order hex, the `AssetLockEntity` key).
 * It is only reported with [ShieldFromWalletOutcome.COMPLETED]; null when the lock could not be
 * identified, which never changes [outcome].
 */
data class ShieldToAddressOutcome(
    val outcome: ShieldFromWalletOutcome,
    val lockTxIdOrNull: String? = null
)

/**
 * Readiness/sync state of the shielded runtime, for UI that must not show a
 * bare "0" while the pool is still catching up:
 *
 * - [NOT_READY]: the flag is off, or [ShieldedBalanceService.ensureShieldedReady]
 *   has not yet completed a successful bring-up pass. The balance flow only
 *   emits `Dash.ZERO` here — a placeholder, not a real balance.
 * - [SYNCING]: the runtime is ready but a shielded sync pass is in flight
 *   (or the first pass since bring-up has not finished). A funded wallet can
 *   read `Dash.ZERO` here for minutes while the pool re-scans, so the UI
 *   should show a "syncing" placeholder rather than the zero.
 * - [READY]: bring-up done AND at least one sync pass has finished with no
 *   pass currently in flight — the balance is trustworthy (and may
 *   legitimately be zero for an empty pool).
 */
enum class ShieldedSyncStatus { NOT_READY, SYNCING, READY }

/**
 * Which pool-paid shielded transition a fee estimate is for
 * ([ShieldedBalanceService.estimateShieldedFeeCredits]); each maps to the SDK's
 * `ShieldedProver.FeeKind` of the same name.
 */
enum class ShieldedFeeKind {
    /** Type 16 shielded → shielded transfer (and Type 15/18 shield bundles). */
    TRANSFER,

    /** Type 17 shielded → Platform address. */
    UNSHIELD,

    /** Type 19 shielded → Core L1 withdrawal. */
    WITHDRAWAL,

    /** Type 22 shielded → existing identity top-up. */
    IDENTITY_TOP_UP
}

/**
 * Phase 4 service layer (`docs/kotlin-sdk-migration-plan.md`): the wallet's
 * SHIELDED (Orchard) balance runtime on the Dash Platform Kotlin SDK,
 * behind the runtime flag [de.schildbach.wallet.ui.dashpay.utils
 * .DashPayConfig.USE_KOTLIN_SDK_SHIELDED] (default OFF). This is the API
 * surface the Figma-based shielded UI will sit on — it has NO production
 * call sites yet.
 *
 * ## Lifecycle ([ensureShieldedReady])
 *
 * One successful pass (mirroring the SDK example app's
 * `AppContainer.rebindWalletScopedServices`) establishes, in order:
 *
 * 1. the SDK runtime is up ([DashSdkService.ensureStarted]),
 * 2. the per-network Orchard commitment-tree SQLite file is open
 *    (`configureShielded`, `shielded_tree_<network>.sqlite` under the
 *    app's files dir),
 * 3. the app's bound SDK wallet ([SdkWalletBinder] must have bound it —
 *    this service NEVER prompts for the seed; the SDK's mnemonic resolver
 *    serves the ZIP-32 derivation from its Keystore-backed store) has its
 *    shielded sub-wallet registered for account 0 (`bindShielded`),
 * 4. the background shielded sync loop is running (`startShieldedSync`,
 *    the Rust default 60s interval — the example app does not override it).
 *
 * Idempotent (a success latches; later calls no-op), single-flight
 * (concurrent callers serialize), and INERT while the flag is off: no
 * native call, no SQLite file, no sync loop, `false` returned.
 *
 * ## Reads
 *
 * [observeShieldedBalance] / [observeShieldedActivity] are cold app-neutral
 * flows over the SDK's Room store; they emit `Dash.ZERO` / empty until a
 * successful [ensureShieldedReady] pass and then live-update as sync
 * passes land notes. Balance is the sum of unspent notes — the same source
 * the example app's wallet screen reads.
 *
 * ## Writes (the [SdkWriteResult] no-double-broadcast contract)
 *
 * [shieldFromCredits] (Type 15), [transferShielded] (16),
 * [unshieldToCredits] (17) and [withdrawToCore] (19) return:
 *
 * - [SdkWriteResult.NotBroadcast] whenever nothing was (or could have
 *   been) submitted — flag off, runtime not ready, invalid inputs, or a
 *   provably pre-broadcast SDK rejection (including the SDK-documented
 *   definitive non-execution codes `ShieldedBroadcastFailed` /
 *   `ShieldedNoRecordedAnchor`, whose note reservations Rust releases);
 * - [SdkWriteResult.Broadcast] on confirmed broadcast;
 * - [SdkWriteResult.Ambiguous] when the outcome cannot be proven
 *   pre-broadcast. `ShieldedSpendUnconfirmed` is the load-bearing case:
 *   the SDK documents it as "broadcast accepted, execution unconfirmed,
 *   do NOT retry" — the spent notes stay reserved Rust-side and the next
 *   shielded sync pass reconciles the outcome. Callers must surface an
 *   Ambiguous result as a terminal "may have gone through, do not retry"
 *   state, never as a retryable error.
 *
 * **Proving time:** every spend blocks for a Halo 2 proof (~30s on-device;
 * first-ever proof also builds the proving key). The SDK exposes no
 * per-proof progress callback (`ShieldedProver` offers only `warmUp()` /
 * `isReady()`, and [ensureShieldedReady] already kicks the warm-up), so
 * UI callers MUST show indeterminate progress for the duration of the
 * call and keep the operation off the main thread.
 *
 * Nothing amount-, address- or memo-derived is ever logged by this
 * service.
 */
interface ShieldedBalanceService {

    /**
     * Bring the shielded runtime up (see class KDoc for the pass).
     * Never throws (except cancellation); returns true when the runtime
     * is ready, false when the flag is off, shielded support is absent
     * from the native build, the app wallet is not bound to the SDK yet,
     * or the pass failed (retryable — call again on the next trigger).
     */
    suspend fun ensureShieldedReady(): Boolean

    /**
     * Stop the background shielded sync loop and drop the ready latch.
     * Safe to call when not ready. The commitment-tree store stays on
     * disk; the next [ensureShieldedReady] re-binds and resumes.
     */
    suspend fun stop()

    /**
     * Best-effort immediate sync pass — for screen-entry refreshes, so a
     * balance surface shows fresh notes on arrival instead of on the next
     * ~60s background tick (Brian: the More card should refresh as soon
     * as the screen becomes active). No-op when the runtime isn't ready;
     * failures are logged and swallowed (the background loop remains the
     * source of truth).
     */
    suspend fun syncNow()

    /**
     * Phase 5d cutover evidence: how many tracked shielded-top-up asset
     * locks are still resumable (must be drained before a cutover). Null
     * when the runtime isn't ready or the count cannot be read — callers
     * must treat null as UNKNOWN (conservatively blocking), never as zero.
     */
    suspend fun pendingWalletShieldLockCount(): Int?

    /**
     * Like [pendingWalletShieldLockCount], but only the resumable locks that
     * are (or may be) funded from the CoinJoin account — the mixed-funds
     * migration's own drain. Unrelated BIP44 shield locks are excluded; a
     * lock whose funding source cannot be determined is counted. Null when
     * the runtime isn't ready or the locks cannot be read (UNKNOWN).
     */
    suspend fun pendingCoinJoinShieldLockCount(): Int?

    /**
     * [pendingCoinJoinShieldLockCount] without the locks Platform already reported consumed
     * ([PendingWalletShieldLock.retrySuppressed]) — except the outpoints of [settlingLockTxid]
     * (display hex), a migration's OWN settling lock, which still count. For gates a STRANGER
     * lock merely blocks (a fresh drain, the "no other lock pending" half of a migration's proof)
     * and for RELEASES back to the choice (never a success); a migration's own settling lock is
     * judged by its own row, never by this. Null when unknown.
     */
    suspend fun unsuppressedCoinJoinShieldLockCount(settlingLockTxid: String? = null): Int?

    /**
     * Tracked shield locks of ANY funding (CoinJoin or BIP44) that only an explicit user retry
     * ([resumePendingWalletShieldsOnUserRequest]) resumes: pending, and answered already-consumed
     * by Platform ([PendingWalletShieldLock.retrySuppressed]). Null when unknown.
     */
    suspend fun retrySuppressedShieldLockCount(): Int?

    /**
     * How many of [unsuppressedCoinJoinShieldLockCount]'s locks are RecoveredFromChain (5); null
     * when unknown. An unknown status is pending but never counted here: it is adopted like a
     * live `0..3` lock.
     */
    suspend fun recoveredCoinJoinShieldLockCount(): Int?

    /** Reset Wallet: the next wallet (even the same seed restored) gets a full resume budget. */
    fun resetForWalletWipe()

    /**
     * Live unspent shielded balance, credits summed from the SDK's note
     * store and floored to [Dash]. Emits [Dash.ZERO] until
     * [ensureShieldedReady] succeeds. Only the wallet's own account counts:
     * the identity accounts the SDK binds and scans with it are left out
     * (see [observeIdentityShieldedBalance]).
     */
    fun observeShieldedBalance(): Flow<Dash>

    /**
     * The Identity Shielded balance (MO-1242): the shielded account of the user's registered
     * identity (registered is enough; a username may not be recovered yet), which
     * [observeShieldedBalance] leaves out. [IdentityShieldedBalance.None] when no
     * identity is stored and the wallet holds no unspent notes outside its own account.
     * [IdentityShieldedBalance.Unknown] while the runtime is not ready, while such notes are
     * held but no identity is stored (a blockchain rescan clears it until it is recovered),
     * before the SDK has proved the identity's account (the first read proves it), while
     * its ledger is not established, and while a read is failing — never zero. Re-read after
     * every successful shielded sync pass of the bound wallet; a busy read keeps the last value.
     */
    fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance>

    /**
     * The default shielded address of the registered identity [identityIdBase58]'s own account
     * on the bound wallet, prepared by the SDK (`prepareShieldedIdentityAddress`: proves the
     * account, idempotent, publishes nothing, moves no funds) — the address the wallet
     * publishes on the identity's DashPay profile (MO-1243). The same proof
     * [observeIdentityShieldedBalance] runs. Null when the shielded runtime is not ready (flag
     * off, no bound wallet). Throws when the SDK refuses; never a guessed address.
     */
    suspend fun prepareIdentityShieldedAddress(identityIdBase58: String): PreparedIdentityShieldedAddress? = null

    /**
     * Review a shielded payment to the DashPay [username] from [paySource] on the bound wallet
     * (`reviewShieldedTip`, MO-1244/MO-1245): the SDK resolves the name and the shielded address
     * its profile publishes, with proof, and compares them with what is on file for that source
     * (the recipient it last confirmed for the name, an earlier tip from it that may have been
     * paid), so review from the source the payment will be paid from ([tipSourceOf]). For a
     * contact pass its identity id
     * [contactIdentityIdBase58], and the SDK refuses with
     * `DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch` when the name now belongs to
     * another identity; for anyone else pass null. Changes nothing and moves no funds, and never brings the shielded runtime
     * up: it uses the wallet of a runtime already ready ([ensureShieldedReady] ran), and returns
     * null otherwise (flag off, not bound, stopped, or [paySource] has no account to review from:
     * [ShieldedPaySource.IDENTITY_SHIELDED] without a registered identity): unknown, never "no
     * address". So a review left running after its caller gave up cannot start or restart the
     * runtime. Throws what the SDK throws.
     */
    suspend fun reviewShieldedTip(
        paySource: ShieldedPaySource,
        username: String,
        contactIdentityIdBase58: String?
    ): ContactTipReview? = null

    /**
     * Plan a shielded spend of [amount] from [paySource]'s account on the bound wallet
     * (`shieldedPlanSpend`): the notes the SDK would select now for a spend of [kind] and their
     * exact fee (MO-1246). For a withdrawal [amount] is the gross one and [coreFeePerByte] (its
     * Core fee rate) is needed; the SDK takes no rate for the other kinds. [ShieldedPaySource.SHIELDED]
     * is Orchard account [ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT];
     * [ShieldedPaySource.IDENTITY_SHIELDED] is the registered identity's own account as the SDK
     * reports it for that identity (`shieldedIdentityBalance`), the account a tip paid from the
     * identity spends. Reserves and sends nothing, and never brings the shielded runtime up, as
     * [reviewShieldedTip]. Null when there is nothing to plan from now: the runtime is not ready,
     * or for [ShieldedPaySource.IDENTITY_SHIELDED] there is no registered identity, or its account
     * is not proved in this session or its ledger not established. Throws what the SDK throws.
     */
    suspend fun planShieldedSpend(
        paySource: ShieldedPaySource,
        amount: org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount,
        kind: org.dashfoundation.dashsdk.wallet.ShieldedSpendKind =
            org.dashfoundation.dashsdk.wallet.ShieldedSpendKind.Transfer,
        coreFeePerByte: Int? = null
    ): PlannedShieldedSpend? = null

    /**
     * Send the private payment to a username the user confirmed (MO-1247): the SDK's plan-bound
     * `sendShieldedTip(…, plan = request.plan.sdkPlan)` with the plan's own amount, paid from
     * [ShieldedTipSendRequest.source] (Shielded: account 0; Identity Shielded: the registered
     * identity, whose account the SDK proves), to the reviewed recipient only. Never the unbound
     * tip, never a generic shielded transfer, and never a fresh plan: a plan that no longer holds
     * is [ShieldedTipNotSentReason.PLAN_CHANGED] for the user to confirm again.
     *
     * Uses a runtime already ready only, bound to the wallet the plan and the review were made on
     * ([ShieldedTipNotSentReason.NOT_READY], [ShieldedTipNotSentReason.WALLET_CHANGED]). The
     * pending reconciliation is recorded durably before anything is submitted, as for every
     * shielded spend. The SDK keeps the in-flight record of the tip itself (saved before its
     * first dispatch, surviving a restart), so a second tip to the recipient is refused
     * ([ShieldedTipNotSentReason.PENDING]) until a shielded sync resolves the first. One attempt;
     * never throws but [kotlinx.coroutines.CancellationException]. The default (fakes) sends
     * nothing.
     */
    suspend fun sendShieldedTip(request: ShieldedTipSendRequest): ShieldedTipSendResult =
        ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.NOT_READY)

    /**
     * Live shielded activity timeline, newest first. Emits an empty list
     * until [ensureShieldedReady] succeeds. Entries with an unrecognized
     * status or direction are not surfaced; failed ones are, as
     * [ShieldedActivityStatus.FAILED].
     */
    fun observeShieldedActivity(): Flow<List<ShieldedActivityEntry>>

    /**
     * Same timeline as [observeShieldedActivity], scoped to the ACTIVE (ready)
     * wallet, but with "not ready" kept distinct from "no activity": emits
     * `null` while no wallet is ready (flag off, before [ensureShieldedReady],
     * after a wipe reset) and the mapped list — possibly empty, which then
     * really means empty — once one is. Consumers that DELETE derived state on
     * an empty list (the Home history rows) must use this, never
     * [observeShieldedActivity]: unknown is not empty. Each snapshot names the
     * wallet it was read from, so a consumer can tell a wallet switch apart.
     */
    fun observeShieldedActivityOrNotReady(): Flow<ShieldedActivitySnapshot?>


    /**
     * Whose [entry]'s counterparty is, checked against the SDK store of the
     * wallet [walletIdHex] (the snapshot's wallet — never another): a Core
     * withdrawal address in that wallet's `core_addresses` accounts, an
     * unshield's Platform address in its `platform_addresses`, a topped-up
     * identity in its `identities`; an own withdrawal a wallet receipt on its
     * address pays (amount and time, one receipt per withdrawal:
     * [withdrawalsPaidOnCore]) is [CounterpartyOwnership.OWN_PAID_ON_CORE].
     * [CounterpartyOwnership.UNKNOWN] when the counterparty cannot be decoded
     * or the network is unknown. Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when a store read fails — transient,
     *   never an answer: callers keep what they show and retry.
     */
    suspend fun counterpartyOwnership(walletIdHex: String, entry: ShieldedActivityEntry): CounterpartyOwnership

    /**
     * [counterpartyOwnership] of every entry of one snapshot of [walletIdHex], keyed by
     * [shieldedHistoryRowId]. The own withdrawals' Core payouts are matched once per
     * destination address against [entries] themselves (no re-read of the activity
     * table), so [entries] must be the whole snapshot. Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when a store read fails.
     */
    suspend fun counterpartyOwnerships(
        walletIdHex: String,
        entries: List<ShieldedActivityEntry>
    ): Map<String, CounterpartyOwnership> {
        val result = HashMap<String, CounterpartyOwnership>()
        for (entry in entries) {
            result[shieldedHistoryRowId(entry.accountIndex, entry.id)] = counterpartyOwnership(walletIdHex, entry)
        }
        return result
    }

    /**
     * The note value, in credits, each of [walletIdHex]'s own Core → Shielded
     * asset locks (`fundingTypeRaw` 5, any status) put into the pool: the lock's
     * duffs × 1000 minus the Type 18 pool fee at the network's CURRENT protocol
     * version (`compute_minimum_shielded_fee(2) + asset_lock_base_cost`,
     * rs-platform-wallet `fund_from_asset_lock.rs` — the recipient receives
     * exactly `lock_value − pool_fee`). Evidence for
     * [ownShieldReceivedDuplicates]; a lock whose value is not above the fee is
     * left out. Empty when the wallet has no such lock. Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when the lock read or the fee estimate
     *   fails — transient, never "no locks".
     */
    suspend fun ownShieldLockNoteCredits(walletIdHex: String): List<Long> = emptyList()

    /**
     * The commitment-tree position of every note (spent or not) of
     * [walletIdHex], keyed by its cmx as lowercase hex — the chain-order
     * evidence for entries whose date is unknown ([minNotePositionOf]). Reads
     * off the main thread.
     *
     * @throws ShieldedStoreReadException when the note read fails.
     */
    suspend fun notePositionsByCmx(walletIdHex: String): Map<String, Long> = emptyMap()

    /**
     * The last commitment-tree position the wallet's own account has scanned, on the same scale
     * as [notePositionsByCmx] (one tree for every account). -1 when a scan completed in this
     * session and the tree was empty; null when none is known: nothing was scanned yet, or a
     * rescan is running. Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when the read fails: never "nothing scanned".
     */
    suspend fun lastScannedNotePosition(walletIdHex: String): Long? = null

    /**
     * The value of every own and OVK-recovered outgoing note of [walletIdHex]
     * ([ShieldedNoteValues]). Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when a note read fails — transient,
     *   never "no notes".
     */
    suspend fun noteValuesByCmx(walletIdHex: String): ShieldedNoteValues = ShieldedNoteValues.EMPTY

    /**
     * The raw 43-byte default Orchard address (account 0) of [walletIdHex]: the evidence
     * that a stored Sent (3) went to the wallet itself ([isOwnShieldedAddressSpend]).
     * Address data: never log it. Reads off the main thread.
     *
     * @throws ShieldedStoreReadException when the read fails or the address is unbound —
     *   transient, never "not own".
     */
    suspend fun ownShieldedDefaultAddress(walletIdHex: String): ByteArray? = null

    /**
     * The raw 43-byte default Orchard address of every identity shielded account (Identity
     * Shielded) of [walletIdHex] whose viewing key the SDK has stored, by account index: the
     * evidence that a send went to one ([ownShieldedAccountTransfers]). The SDK stores such a key
     * only for an account it derived from this wallet's own seed, so each is the wallet's own
     * whichever identity it belongs to, proved in this session or not: the answer does not change
     * with a restart. Empty when the wallet has none. Address data: never log it. Reads off the
     * main thread.
     *
     * @throws ShieldedStoreReadException when the read fails or a stored account's address is not
     * readable yet — transient, never "not own".
     */
    suspend fun ownIdentityShieldedAddresses(walletIdHex: String): Map<Int, ByteArray> = emptyMap()

    /**
     * Live [ShieldedSyncStatus] for the shielded runtime. Starts at
     * [ShieldedSyncStatus.NOT_READY] and stays there while the flag is off
     * (inert). After a successful [ensureShieldedReady] it reflects whether a
     * sync pass is in flight, flipping to [ShieldedSyncStatus.READY] once the
     * first pass has finished. UI reading [observeShieldedBalance] should
     * treat any non-[ShieldedSyncStatus.READY] value as "balance not yet
     * trustworthy" and show a syncing placeholder instead of the zero.
     */
    val shieldedSyncStatus: StateFlow<ShieldedSyncStatus>

    /**
     * The last shielded balance persisted while the runtime was fully
     * synced ([ShieldedSyncStatus.READY]), or null when none has been
     * persisted yet. Survives process death (DataStore-backed — see
     * [de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.LAST_SHIELDED_BALANCE_DUFFS]),
     * so a balance surface can render the known amount INSTANTLY on open
     * instead of a "Syncing…" placeholder while a background re-scan
     * re-binds the runtime on relaunch. Reads the persisted value only — no
     * SDK/native call — so it is safe to call before [ensureShieldedReady].
     */
    suspend fun lastKnownShieldedBalance(): Dash?

    /**
     * The shielded balance as the More card shows it: [observeShieldedBalance],
     * except that a transient post-spend zero is held — the iOS hold rule.
     * While a spend from this app (or an external executor's, see
     * [beginExternalShieldedSpend]) is reconciling, a store reading of zero
     * after a published balance above zero keeps showing that balance until
     * the store reads above zero, the reconciliation settles, or a fixed
     * window (about 40 s after the spend call returns; the hold forces no
     * passes) ends — then the reading is shown, zero included. With no local
     * spend, a zero after a balance above zero is held the same way (store
     * reads above zero, or the window ends) when the successful pass that
     * produced it reported newly spent notes of this wallet (a same-seed spend
     * from elsewhere, or one scanned in parts), and shows the last balance for
     * at most a couple of seconds while that pass's result is still on its
     * way. Nonzero intermediate readings show at once. Emits null (PENDING: show
     * "Syncing…") while a reconciliation runs with no in-process baseline — a
     * reconciliation restored after a restart — until it settles. Gate it on
     * [ShieldedSyncStatus.READY] exactly like [observeShieldedBalance]; it
     * fails (throws) while the store is unreadable, so a consumer's retry
     * path shows its placeholder. Never use it on a send / Max path or in a
     * total that adds another balance (the Home header): those read
     * [observeShieldedBalance] and treat the balance as unknown while
     * [shieldedSpendReconciling] is set.
     */
    fun observeDisplayedShieldedBalance(): Flow<Dash?>

    /**
     * True while [observeDisplayedShieldedBalance] is holding a pre-spend
     * figure over a transient post-spend zero (see there), including a zero
     * held on a pass result's evidence. Display state only; money paths read
     * the raw store and gate on [shieldedSpendReconciling], never on this. In-memory and per runtime: false in a new process, after a stop,
     * and while the flag is off.
     */
    val shieldedBalanceHeld: StateFlow<Boolean>

    /**
     * True from the start of a shielded spend from this app (or an external
     * executor's, see [beginExternalShieldedSpend]) until its reconciliation
     * settles (two stable passes with the spend reflected), and after a
     * restart while the durable reconcile marker is pending. While set the
     * note store can still count an ambiguous spend's reserved inputs as
     * unspent or read an intermediate balance, so a send / Max path must
     * treat the shielded balance as UNKNOWN (null), and so does the Home
     * header's total (a Shielded → own-Core withdrawal can reach Core before
     * the store reflects the debit). The More card reads
     * [observeDisplayedShieldedBalance] instead.
     */
    val shieldedSpendReconciling: StateFlow<Boolean>

    /**
     * An EXTERNAL executor (username creation, invite creation — the
     * Type-20 family) is about to spend shielded pool notes outside this
     * service's own write paths: call BEFORE its SDK spend. Durably records
     * the pending reconciliation (the cached balance is dropped, so nothing
     * trusts the pre-spend amount after a process death mid-spend) and
     * starts it in memory, which arms the display hold of
     * [observeDisplayedShieldedBalance].
     *
     * Returns the spend's start time, to pass to [endExternalShieldedSpend];
     * or null when the record could not be written — the caller must then
     * NOT spend (report it as not broadcast).
     */
    suspend fun beginExternalShieldedSpend(): Long?

    /**
     * The SDK spend [beginExternalShieldedSpend] announced has returned or
     * thrown, whatever the outcome — call from `finally`. Lets settlement
     * proceed (it waits while a spend is in flight, because the SDK writes
     * the spend's activity row during the call) and kicks a sync pass without
     * waiting for it, so the balance settles within seconds instead of on the
     * next 60-second pass (observed live: the shielded balance held the old
     * value for up to a minute after a shielded-funded username submit —
     * Brian, S21 2026-08-18).
     */
    suspend fun endExternalShieldedSpend(spendStartedAtMs: Long)

    /**
     * True when the wallet holds an ANCHORED (confirmed, `blockHeight > 0`)
     * unspent shielded note set whose total covers [denomination] — the
     * funding-note precondition the shielded-username create gate is keyed on.
     *
     * The pool `shieldedSyncStatus` reaching [ShieldedSyncStatus.READY] means
     * the sync loop caught up, but a note freshly minted by a wallet-shield is
     * not yet ANCHORED (has no recorded commitment-tree anchor / `blockHeight`)
     * at that instant, so a too-soon Type-20 create bounces
     * (`ShieldedNoRecordedAnchor`). Keying the gate on this read holds the calm
     * "still preparing" surface until the funding note is genuinely spendable.
     *
     * Reads the SDK note store only (no native spend). Returns false when the
     * runtime is not ready or the read fails (fail-closed / retryable).
     */
    suspend fun isFundingNoteAnchoredForDenomination(denomination: Dash): Boolean

    /**
     * The wallet's default shielded (Orchard) receive address for ZIP-32
     * account 0, bech32m-encoded for display (`dash1…` / `tdash1…`), or
     * null when the flag is off, the runtime is not ready, or the wallet
     * has no bound shielded sub-wallet. Never throws.
     */
    suspend fun shieldedReceiveAddress(): String?

    /**
     * The wallet's Platform (DIP-17) receive address to show to payers: the
     * lowest-index UNUSED address the SDK has stored — or null when the flag
     * is off, the runtime is not ready, or the store has no unused row for the
     * wallet (every row used, or none yet). Never a used address, so payments
     * cannot be linked through it. Never an address a pending Core → Platform
     * funding holds (its destination or remainder, [reservedPlatformAddressHashes]):
     * the sweep is about to credit it; null when that record is unreadable.
     * Self-payments never land on it ([withHeldOwnPlatformAddress]). Null is retryable:
     * Receive shows "unavailable" and reads again on its next resume. Never throws (except cancellation).
     */
    suspend fun platformReceiveAddress(): String?

    /**
     * Runs the self-payment [block] with an own Platform (DIP-17) address of the SDK wallet
     * [walletIdHex] as its destination, HELD for it ([heldSelfPaymentAddressHashes]) — the
     * internal transfer's Identity → Platform and Core → Platform. The address is never the row
     * [platformReceiveAddress] advertises, never a used one, never one a pending Core → Platform
     * funding or another self-payment holds ([unadvertisedOwnRowOrNull]: another unused row),
     * read straight from the SDK's address store. Unlike [platformReceiveAddress] it needs only
     * the SDK started, NOT the shielded flag or runtime, and it is pinned to the given wallet.
     *
     * Picking and holding are one step against [platformReceiveAddress] and every other own-row
     * pick, so while [block] runs, a sync marking the advertised row used cannot move Receive
     * onto this destination. [block] gets null — nothing held — when [walletIdHex] is malformed,
     * the store has no such row, the row is not P2PKH (no reservation can hold it), or the read
     * fails (fail closed): the caller refuses, nothing submitted.
     *
     * The hold is never released (as the self-unshield's): the row stays held for the life of
     * the process whatever [block] returns or throws, a refusal that submitted nothing included.
     * While it was held, Receive may have advanced past it and shown the next row to a payer;
     * releasing it would put it back in front of Receive, and a retry's pick would then take
     * that next row, which a payer has seen. The cost is one skipped row per refused attempt,
     * until restart. Only for a path that submits: a preview must not call this. Never throws
     * itself (except cancellation); exceptions from [block] propagate. The address is never logged.
     */
    suspend fun <T> withHeldOwnPlatformAddress(
        walletIdHex: String,
        block: suspend (address: String?) -> T
    ): T

    /**
     * Hex P2PKH hashes of own Platform addresses a self-payment of this process (a self-unshield,
     * an internal transfer via [withHeldOwnPlatformAddress], or a Core → Platform funding's
     * remainder via [pickAndHoldOwnPlatformRow]) picked as its destination — held
     * for the process lifetime, whatever its outcome — in the [reservedPlatformAddressHashes]
     * format: in memory, for this process.
     * [platformReceiveAddress], [withHeldOwnPlatformAddress] and [pickAndHoldOwnPlatformRow]
     * already skip them. A snapshot; never throws. Default empty for fakes.
     */
    fun heldSelfPaymentAddressHashes(): Set<String> = emptySet()

    /**
     * Picks an own Platform row for a self-payment whose rows are read outside this service (the
     * Core → Platform funding's remainder) and HOLDS it ([heldSelfPaymentAddressHashes]) for the
     * life of the process, whatever the payment's outcome — in one step under the selection lock
     * [platformReceiveAddress] and [withHeldOwnPlatformAddress] use, so no other pick can return
     * the same row and Receive never shows it, even after a durable funding record that also
     * names it is cleared. [pick] reads the rows itself and gets every hash it must skip:
     * [reservedHashes], the pending Core → Platform fundings' ([reservedPlatformAddressHashes])
     * and the held ones; it returns the row and its hex P2PKH hash ([holdHashHex], in the
     * [reservedPlatformAddressHashes] format), or null for none (nothing held). Throws when the
     * funding store or [pick] throws (callers fail closed). The default (for fakes) runs [pick]
     * over [reservedHashes] and [heldSelfPaymentAddressHashes] and holds nothing.
     */
    suspend fun <T : Any> pickAndHoldOwnPlatformRow(
        reservedHashes: Set<String>,
        holdHashHex: (T) -> String,
        pick: suspend (reservedHashes: Set<String>) -> T?
    ): T? = pick(reservedHashes + heldSelfPaymentAddressHashes())

    /**
     * Shield [amount] from the wallet's own Platform credit balance into
     * its own shielded pool (Type 15). Self-shield only — Rust always
     * targets this wallet's default Orchard address. Blocks for the ~30s
     * proof; the note arrives on the next shielded sync pass. With [expectedWalletIdHex] (the SDK wallet the
     * caller captured before its first suspension) the write is pinned to it: a runtime
     * bound to another wallet is a [SdkWriteResult.NotBroadcast] before anything is
     * submitted. Null (the default) uses whichever wallet is bound.
     */
    suspend fun shieldFromCredits(amount: Dash, expectedWalletIdHex: String? = null): SdkWriteResult<Unit>

    /**
     * Shield [amount] of the wallet's L1 (Core) balance into its own
     * shielded pool via a fresh asset lock + Type 18 `ShieldFromAssetLock`
     * — the "Dash Wallet → Shielded" direction. Self-shield only (the
     * recipient is the wallet's own default Orchard address).
     *
     * ## Architecture (decided from SDK sources — see the impl KDoc)
     *
     * The Kotlin SDK's `shieldedFundFromAssetLock` accepts NO externally
     * built transaction: the Rust side builds the asset lock from the SDK
     * wallet's OWN Core UTXOs and broadcasts it over the SDK's OWN SPV
     * peers. A dashj-built lock cannot be handed over. This op therefore
     * runs entirely on the SDK stack and is hard-gated on runtime
     * evidence that the SDK's OWN L1 view is complete and current:
     * [DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW] on and the SDK engine's
     * filter scan caught up to the chain tip
     * ([L1ShadowSyncService.progress] → [evaluateWalletFundingGate]; the
     * old dashj-parity requirement is retired). Any gate failure returns
     * [SdkWriteResult.NotBroadcast] BEFORE anything is spent.
     *
     * ## Funds safety / the staged contract
     *
     * - [SdkWriteResult.NotBroadcast] — provably nothing spent (flag off,
     *   gate refused, fee-floor preflight, or a definitive pre-broadcast
     *   SDK rejection with no tracked lock recorded).
     * - [SdkWriteResult.Broadcast] with [ShieldFromWalletOutcome.COMPLETED]
     *   — full pipeline done; the note arrives on the next shielded sync.
     * - [SdkWriteResult.Broadcast] with
     *   [ShieldFromWalletOutcome.SHIELD_PENDING_RETRY] — the L1 lock is
     *   out (evidenced by a new tracked-asset-lock row in the SDK's
     *   store) but the shield transition failed; it is retried
     *   idempotently by [resumePendingWalletShields].
     * - [SdkWriteResult.Ambiguous] — the call failed AND the tracked-lock
     *   evidence could not be read; the retry sweep still recovers any
     *   lock once the SDK's persistence catches up.
     *
     * The recipient receives `amount − pool fee` (the flat shielded fee
     * plus the protocol's asset-lock base cost come out of the locked
     * amount). Blocks for the ~30s Halo 2 proof. With [expectedWalletIdHex] (the SDK wallet the
     * caller captured before its first suspension) the write is pinned to it: a runtime
     * bound to another wallet is a [SdkWriteResult.NotBroadcast] before anything is
     * submitted. Null (the default) uses whichever wallet is bound.
     */
    suspend fun shieldFromWallet(
        amount: Dash,
        expectedWalletIdHex: String? = null
    ): SdkWriteResult<ShieldFromWalletOutcome>

    /**
     * [shieldFromWallet], but funded STRICTLY from the single funds account
     * named by [coinJoinAccountPath] (the DIP-9 CoinJoin account) instead of
     * the unmixed BIP44 account — the post-upgrade "move my previously mixed
     * funds into the shielded balance" migration.
     *
     * PRIVACY INVARIANT: single-account, NOT a union. The SDK's CoinJoin
     * drain (`shieldedFundFromCoinJoinDrain`) spends every input of the ONE
     * account [coinJoinAccountPath] names into the asset lock, with no
     * transparent change; BIP44 coins are never co-spent.
     *
     * @param coinJoinAccountPath the ACCOUNT-LEVEL BIP32 path string, `m/`
     *   prefixed and hardened with `'` — `m/9'/5'/4'/0'` on mainnet,
     *   `m/9'/1'/4'/0'` elsewhere. Built by
     *   [de.schildbach.wallet.service.platform.sdk.coinJoinAccountPath].
     *   A path naming no account is a clean pre-broadcast failure.
     * @param expectedWalletIdHex the migration's SDK wallet: re-checked against the
     *   ready wallet under the shield mutex right before the drain; a mismatch is a
     *   [SdkWriteResult.NotBroadcast] before [onSubmitting].
     * @param onSubmitting invoked once every preflight has passed, immediately
     *   before the native build+broadcast call — the caller's durable
     *   "submission may have happened" checkpoint. Not invoked when nothing
     *   reaches the native call (preflight rejections, an already pending
     *   CoinJoin lock), so a caller that never saw it run knows nothing was
     *   submitted. If it throws, nothing is submitted ([SdkWriteResult.NotBroadcast]).
     */
    suspend fun shieldMixedFundsFromWallet(
        amount: Dash,
        coinJoinAccountPath: String,
        expectedWalletIdHex: String,
        onSubmitting: suspend () -> Unit = {}
    ): SdkWriteResult<ShieldFromWalletOutcome>

    /**
     * Whether [shieldFromWallet]'s L1 funding gate would currently pass
     * (flag on + the SDK engine's filter scan caught up to the chain tip).
     * Cheap local read for UI gating; the write path re-checks. Never throws.
     *
     * One-shot snapshot — use it only for the pre-broadcast preflight. UI
     * that stays open while the gate can flip (the SDK filter scan catching
     * up to the tip) MUST observe [observeWalletShieldingAvailable] instead,
     * or the blocked-state UI never re-renders when the gate opens.
     */
    suspend fun isWalletShieldingAvailable(): Boolean

    /**
     * [isWalletShieldingAvailable] for [shieldMixedFundsFromWallet]. That shield drains the
     * whole CoinJoin account, so it needs the scan at the chain tip now, also after the
     * wallet's first scan; see [SdkL1SendService.probeFullScanGate].
     */
    suspend fun isMixedFundsShieldingAvailable(): Boolean = isWalletShieldingAvailable()

    /**
     * Live version of [isWalletShieldingAvailable] for open screens: emits
     * whether the L1 funding gate is currently open, re-deriving it from
     * the same [evaluateWalletFundingGate] logic on every
     * [L1ShadowSyncService.progress] emission (the engine re-emits its
     * sync progress ~1 Hz, so a gate that opens once the filter scan
     * catches up to the tip propagates without a screen re-entry).
     * [kotlinx.coroutines.flow.distinctUntilChanged]; conservative `false`
     * while the flag is off (inert — the progress flow stays IDLE) or
     * before the scan catches up. Never throws.
     */
    fun observeWalletShieldingAvailable(): Flow<Boolean>

    /**
     * Retry stage (b) of any interrupted [shieldFromWallet]: resume every
     * shielded-top-up asset lock (`fundingTypeRaw == 5`) still tracked
     * un-consumed in the SDK's persistence via the SDK's
     * resume-by-outpoint FFI. Idempotent — the Rust side re-derives the
     * same shield amount from the on-chain lock value, rebroadcasts of a
     * `Built` lock reuse the identical txid, and a consumed lock simply
     * fails that row. Runs automatically after a successful
     * [ensureShieldedReady] pass; safe to call any time.
     *
     * @return the number of locks successfully resumed (0 when the flag
     *   is off, the runtime is not ready, or nothing was pending).
     */
    suspend fun resumePendingWalletShields(): Int

    /**
     * [resumePendingWalletShields] for an explicit user retry: each resumable
     * lock gets ONE attempt even when the automatic per-process budget is
     * exhausted (the attempt still counts against it, so unattended sweeps
     * stay capped), including a lock Platform answered already-consumed
     * (unauthenticated; automatic sweeps skip it). Runs under the same mutex;
     * never builds a new lock.
     */
    suspend fun resumePendingWalletShieldsOnUserRequest(): Int

    /**
     * Emits the number of locks completed each time a
     * [resumePendingWalletShields] sweep finishes stage (b) of at least one
     * interrupted [shieldFromWallet] — the transfer the user was told would
     * "finish automatically". Counts only locks that paid this wallet's own pool:
     * a resumed [shieldFromWalletToAddress] lock pays its recorded payee instead.
     *
     * The sweep runs in the BACKGROUND with no UI (it is kicked from
     * [ensureShieldedReady]), so without this event nothing ever tells the
     * user their shielded transfer is done. Hot, no replay: only what
     * completes while a collector is attached is announced — a stale replay
     * would re-announce an old transfer on the next app start.
     */
    val walletShieldResumed: SharedFlow<Int>

    /**
     * Shielded → shielded transfer (Type 16) to [toAddress] (a bech32m
     * Orchard address; malformed / wrong-network input is rejected as
     * [SdkWriteResult.NotBroadcast]). [memo] is an optional UTF-8 text
     * memo of at most 32 bytes. Blocks for the ~30s proof.
     */
    suspend fun transferShielded(toAddress: String, amount: Dash, memo: String?): SdkWriteResult<Unit>

    /**
     * Unshield [amount] back to the wallet's OWN Platform credit balance
     * (Type 17) — the target is the wallet's lowest-index unused DIP-17
     * Platform receive address from the SDK's address store; no address
     * available yet is a [SdkWriteResult.NotBroadcast]. Blocks for the
     * ~30s proof. With [expectedWalletIdHex] (the SDK wallet the
     * caller captured before its first suspension) the write is pinned to it: a runtime
     * bound to another wallet is a [SdkWriteResult.NotBroadcast] before anything is
     * submitted. Null (the default) uses whichever wallet is bound.
     */
    suspend fun unshieldToCredits(amount: Dash, expectedWalletIdHex: String? = null): SdkWriteResult<Unit>

    /**
     * Runs [block] with an `unshield` that is [unshieldToCredits] pinned to [expectedWalletIdHex]
     * (null: whichever wallet is bound, as [unshieldToCredits]), except that every call in the
     * scope credits ONE own Platform destination: the first call that reaches the pick picks and
     * holds it (never released, as [unshieldToCredits]'s), and a
     * later call — a Max's single fee-adjusted retry of the same confirmed transfer after a
     * [SdkWriteResult.NotBroadcast] — reuses it instead of holding another row, so a wallet with
     * one eligible row left can still retry. A call after one that was not NotBroadcast, or once
     * the runtime is bound to another wallet (than [expectedWalletIdHex], or than the wallet the
     * destination was picked for), is NotBroadcast with nothing submitted. Calls are
     * serialized. The default (for fakes) calls [unshieldToCredits] each time.
     */
    suspend fun <T> withSelfUnshieldDestination(
        expectedWalletIdHex: String?,
        block: suspend (unshield: suspend (amount: Dash) -> SdkWriteResult<Unit>) -> T
    ): T = block { amount -> unshieldToCredits(amount, expectedWalletIdHex) }

    /**
     * Withdraw [amount] from the shielded pool to the Core L1 address
     * [addressBase58] (Type 19). The network converts credits → duffs at
     * the fixed 1000:1 rate; the L1 fee rate is the SDK's default withdrawal
     * rate ([WithdrawalCoreFeeRate], 144 duffs/byte on 5.2.0-int04), and
     * DPP takes the asset unlock's Core fee out of [amount]. Rust
     * re-validates the address against the wallet's network. Blocks for
     * the ~30s proof.
     */
    suspend fun withdrawToCore(addressBase58: String, amount: Dash): SdkWriteResult<Unit>

    // ── External sends (Advanced mode "External Send") ────────────────
    //
    // The same writes as above, to a destination the user typed, pinned to the
    // SDK wallet [expectedWalletIdHex] the caller captured before its first
    // suspension: a runtime bound to another wallet is a
    // [SdkWriteResult.NotBroadcast] before anything is submitted.

    /** [transferShielded] to an external Orchard address, no memo, pinned to [expectedWalletIdHex]. */
    suspend fun transferShieldedExternal(
        toAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /** [withdrawToCore] to an external Core address, pinned to [expectedWalletIdHex]. */
    suspend fun withdrawToCoreExternal(
        addressBase58: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * Unshield [amount] (Type 17) to the bech32m Platform address [toPlatformAddress]
     * (`dash1k…`/`dash1s…`, `tdash1…` off mainnet). Rust re-validates the address and
     * its network. Blocks for the ~30s proof.
     */
    suspend fun unshieldToPlatformAddress(
        toPlatformAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * Top up the existing identity [identityId] (32 bytes) with [amount] credits from
     * the shielded pool (Type 22). The identity does not have to be one this wallet
     * manages; the flat pool fee ([ShieldedFeeKind.IDENTITY_TOP_UP]) is spent on top of
     * [amount]. Blocks for the ~30s proof.
     */
    suspend fun topUpIdentityFromShielded(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * [shieldFromCredits] to an EXTERNAL Orchard recipient [toShieldedAddress] (Type 15,
     * `shieldedShieldToRecipient`): [amount] credits from the wallet's own Platform payment
     * addresses (account 0; the SDK selects the inputs, in ascending derivation order, and
     * reserves the flat shield fee on top) become a note of the recipient. An address this
     * wallet's own shielded account recognizes is refused by the SDK before anything is
     * built ([SdkWriteResult.NotBroadcast]); malformed / wrong-network input is refused
     * here. A spend that may have been submitted is [SdkWriteResult.Ambiguous] (never
     * retried). Blocks for the ~30s proof.
     */
    suspend fun shieldFromCreditsToAddress(
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * Shield [amount] credits from the wallet's managed identity [identityId] (32 bytes) to
     * the EXTERNAL Orchard recipient [toShieldedAddress] (Type 21,
     * `shieldedShieldFromIdentityToRecipient`). The identity pays [amount] plus the metered
     * transition fee and the shielded compute fee. Same refusals as
     * [shieldFromCreditsToAddress]; an earlier identity shield that is still unresolved is a
     * [SdkWriteResult.NotBroadcast] (the SDK built nothing). Blocks for the ~30s proof.
     */
    suspend fun shieldFromIdentityToAddress(
        identityId: ByteArray,
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * Shield [amount] credits from the wallet's managed identity [identityId] (32 bytes) into
     * the wallet's OWN shielded pool (Type 21 self-shield, `shieldedShieldFromIdentity`: Rust
     * always targets the default Orchard address of account 0, so there is no recipient — the
     * SDK refuses this wallet's own address on [shieldFromIdentityToAddress]). Otherwise as
     * [shieldFromIdentityToAddress]: the identity pays [amount] plus the metered transition fee
     * and the shielded compute fee, signed with the identity's transfer key by the SDK's
     * Keystore signer; the ready runtime must be bound to [expectedWalletIdHex]; an earlier
     * identity shield that is still unresolved is a [SdkWriteResult.NotBroadcast] (the SDK built
     * nothing); a spend that may have been submitted is [SdkWriteResult.Ambiguous] (never
     * retried). Blocks for the ~30s proof; the note arrives on the next shielded sync pass.
     */
    suspend fun shieldFromIdentity(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit>

    /**
     * [shieldFromWallet] to an EXTERNAL Orchard recipient [toShieldedAddress]: one fresh
     * L1 asset lock + Type 18 paying that address.
     *
     * The staged contract differs from the self-shield in one place.
     * [ShieldFromWalletOutcome.SHIELD_PENDING_RETRY] here means the lock is out and
     * stage (b) PROVABLY did not submit (its failure is a definitive pre-broadcast one):
     * the resume sweep ([resumePendingWalletShields]) re-derives the shield from the
     * tracked lock and pays the recipient the SDK recorded for it when it was built — this
     * external recipient (a lock tracked before the SDK recorded recipients pays the
     * sender's own default address instead). A stage (b) failure that may have submitted
     * is [SdkWriteResult.Ambiguous]: the recipient may have been paid, and if not the same
     * sweep completes it (the lock is single-use, so it is never paid twice).
     *
     * A [ShieldFromWalletOutcome.COMPLETED] result carries the new lock's display txid
     * ([ShieldToAddressOutcome.lockTxIdOrNull]) when it could be identified.
     */
    suspend fun shieldFromWalletToAddress(
        toShieldedAddress: String,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<ShieldToAddressOutcome>

    // ── Identity Shielded moves (MO-1269, the internal transfer) ──────
    //
    // Moves out of and into the Identity Shielded balance: the shielded account of the user's
    // registered identity ([observeIdentityShieldedBalance]). The account is the one the SDK
    // reports for that identity in this session (`shieldedIdentityBalance`), never a guessed
    // one: a spend needs it proved with its ledger established
    // ([org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance.Available]); a move into it
    // needs it proved ([org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance.Available] or
    // `Unavailable`). No registered identity, an account not proved, or a read that fails is a
    // [SdkWriteResult.NotBroadcast] with nothing submitted. Every write is pinned to
    // [expectedWalletIdHex] as the External Send's are, and blocks for the ~30s proof. The
    // defaults (fakes) send nothing.
    //
    // The moves OUT of a shielded balance (either one) take the [ShieldedSpendPlan.Planned] the
    // user confirmed and run exactly it, on the wallet it was made on: the SDK spends the plan's
    // own notes for its own amount and fee, or refuses with nothing reserved or sent
    // ([REASON_SHIELDED_PLAN_CHANGED]). One attempt, never with another amount. A plan of another
    // kind is a [SdkWriteResult.NotBroadcast].

    /**
     * A shielded transfer (Type 16) between the wallet's two own shielded accounts: from
     * [from]'s notes to the other one's default address — Shielded (account 0) → the identity's
     * prepared default address ([prepareIdentityShieldedAddress]), or Identity Shielded → account
     * 0's default address. The funds never leave the shielded pool.
     */
    suspend fun transferBetweenOwnShieldedAccounts(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /**
     * Withdraw [plan] (Type 19) from [from]'s notes to the wallet's own Core address
     * [addressBase58], at the plan's own Core fee rate.
     */
    suspend fun withdrawOwnShieldedToCore(
        from: ShieldedPaySource,
        addressBase58: String,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /**
     * Unshield [plan] (Type 17) from [from]'s notes to an own Platform address, picked and held as
     * [unshieldToCredits]'s (never released).
     */
    suspend fun unshieldOwnShieldedToPlatform(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /** Top up the identity [identityId] (32 bytes) with [plan] (Type 22) from [from]'s notes. */
    suspend fun topUpIdentityFromOwnShielded(
        from: ShieldedPaySource,
        identityId: ByteArray,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /**
     * [shieldFromWallet] into the Identity Shielded account: the staged asset lock whose shield
     * pays the identity's prepared default address (the recipient the SDK records for the lock,
     * so a resume pays it too). As [shieldFromWalletToAddress], the recipient receives the lock
     * less the pool fee.
     */
    suspend fun shieldFromWalletToIdentityShielded(
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<ShieldFromWalletOutcome> = SdkWriteResult.NotBroadcast("not supported")

    /** [shieldFromCredits] into the Identity Shielded account (a Type 15 self-shield into it). */
    suspend fun shieldFromCreditsToIdentityShielded(
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /** [shieldFromIdentity] into the Identity Shielded account (a Type 21 self-shield into it). */
    suspend fun shieldFromIdentityToIdentityShielded(
        identityId: ByteArray,
        amount: Dash,
        expectedWalletIdHex: String
    ): SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("not supported")

    /**
     * The consensus-pinned flat pool fee, in credits, of a single-note (2-action)
     * transition of [kind]; a spend selecting more notes pays more, so this is an
     * estimate, not the exact fee. Null when the flag is off or the SDK cannot tell.
     * Never throws (except cancellation).
     */
    suspend fun estimateShieldedFeeCredits(kind: ShieldedFeeKind): Long?
}
