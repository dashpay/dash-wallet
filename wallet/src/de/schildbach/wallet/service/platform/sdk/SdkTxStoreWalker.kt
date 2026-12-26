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

import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.dashfoundation.dashsdk.persistence.DashDatabase

/**
 * SQL fragment: the `txos` row aliased [alias] is FOREIGN — its address belongs
 * to a watch-only DIP-15 external friendship account
 * (`accounts.accountType = 13`, `dashpayExternalAccount`): the derivation chain
 * WE pay a contact on, whose private keys only the CONTACT holds. The SDK
 * mirrors those outputs into `txos` so an outgoing contact payment is
 * displayable/attributable, but they are NEVER this wallet's money — and their
 * `isSpent` can only ever be flipped by the CONTACT's own spend, so from this
 * wallet's point of view the row stays "unspent" forever.
 *
 * Verified live (S22 testnet `s22test63b`, 11.10.73): the 0.69998912 drain
 * output to the contact sat in `txos` as `isSpent = 0` on a type-13 account,
 * so every ownership-naive read over the mirror (SUM → the 1.69998912 ↔ 1.0
 * balance duel, COUNT, membership, isMine) silently counted the contact's
 * money as ours. Any read that means "this wallet's outputs" must exclude
 * these rows with `AND NOT (${txoIsForeignSql("t")})`.
 *
 * Expresses [isForeignTxo]'s own precedence BY CONSTRUCTION, not as a
 * separately-argued rule that happens to agree: `accountId` first (a row
 * whose own `accountId` names an external account is foreign outright), else
 * `coreAddressId` falling back to `address` (the persistence layer writes
 * friendship-send TXOs with `accountId` NULL — the same fallback
 * [SdkTxContactResolver.signedNetsFor] uses) joined against `core_addresses`
 * (PK = address) to find the account that address belongs to. A row whose
 * resolved address maps to no account (or no `core_addresses` row at all) is
 * treated as owned — the pre-existing behavior for unclassifiable rows.
 */
internal fun txoIsForeignSql(alias: String): String =
    "(($alias.accountId IS NOT NULL AND $alias.accountId IN " +
        "(SELECT id FROM accounts WHERE accountType = ${SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL})) " +
        "OR ($alias.accountId IS NULL AND EXISTS (SELECT 1 FROM core_addresses fca " +
        "JOIN accounts fa ON fa.id = fca.accountId " +
        "WHERE fca.address = COALESCE($alias.coreAddressId, $alias.address) " +
        "AND fa.accountType = ${SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL})))"

/**
 * SQL expression for ONE wallet's own [column] (`netAmount`, `direction` or `fee`) of the
 * `transactions` row aliased `tx`: its `transaction_accounting` row's when it has one
 * (platform#7456), else the shared column, which holds whatever wallet wrote last. Chosen per
 * row, not per column: a NULL fee in the wallet's row means unknown and is never filled from
 * the shared fee. The fallback is right because this app keeps ONE wallet in the store, so
 * the shared figures are that wallet's too. (A reset wallet's rows can stay behind for a
 * while, but matter only for a transaction both wallets took part in.) Without it, history
 * would lose its amounts from the upgrade until Rust's backfill ends, and for good where Rust
 * cannot account a transaction.
 * Needs [WALLET_ACCOUNTING_JOIN_SQL] in the same query.
 */
internal fun walletFigureSql(column: String): String =
    "CASE WHEN acc.walletId IS NULL THEN tx.$column ELSE acc.$column END"

/** The join [walletFigureSql] reads from. Binds ONE argument, the wallet id, at its own place in the query. */
internal const val WALLET_ACCOUNTING_JOIN_SQL =
    "LEFT JOIN transaction_accounting acc ON acc.walletId = ? AND acc.txid = tx.txid"

/**
 * The single Kotlin-side owner of the DIP-15 foreign-output rule
 * [txoIsForeignSql] encodes in SQL — consumed by [SdkTxDetailProvider.load]
 * (via [SdkTxDetailProvider.foreignContactTxoExclusion]) and
 * [SdkTxContactResolver.signedNetsFor]/[SdkTxContactResolver.ownedInvolvementFor].
 * `accountId` is the primary signal; a friendship-send TXO persists with
 * `accountId` NULL (see [txoIsForeignSql]'s KDoc), so `coreAddressId` — the
 * `core_addresses` PK, always populated — is the authoritative fallback,
 * with `address` covering a row that predates that column.
 *
 * [txoIsForeignSql] expresses this exact precedence in SQL by construction
 * (`accountId` first, else `coreAddressId ?: address` joined through
 * `core_addresses`) rather than a separately-argued rule that happens to
 * agree, so the two can never silently split apart. On every row where
 * `accountId` is NULL and `coreAddressId` is NULL or equal to `address` —
 * which is every Android row today — the two inputs to the fallback
 * coincide, so this fix moves no balance: it only widens correctness to the
 * case where `coreAddressId` differs from the row's own `address`.
 * `SdkTxStoreWalkerTest`'s
 * `isForeignTxo_and_txoIsForeignSql_agreeAcrossAccountIdAndAddressSignals`
 * pins the agreement across all four signal combinations, including a row
 * where `coreAddressId` and `address` resolve to different accounts.
 */
internal fun isForeignTxo(
    accountId: Long?,
    coreAddressId: String?,
    address: String?,
    externalAccountIds: Set<Long>,
    externalAddresses: Set<String>
): Boolean =
    (accountId != null && accountId in externalAccountIds) ||
        (accountId == null && (coreAddressId ?: address) in externalAddresses)

/**
 * The watch-only DIP-15 external friendship accounts' ids, and the
 * addresses they own, for [walletId] — the exclusion sets [isForeignTxo]
 * needs. Shared by [SdkTxDetailProvider.foreignContactTxoExclusion] and
 * [SdkTxContactResolver.foreignExclusionContext]; this function does no
 * fail-soft handling itself — a prerequisite failure (DB not started,
 * wallet not resolved) is the caller's concern, before this is reached.
 */
internal suspend fun foreignTxoExclusionSets(db: DashDatabase, walletId: ByteArray): Pair<Set<Long>, Set<String>> {
    val externalAccountIds = db.accountDao()
        .observeByWalletAndType(walletId, SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL)
        .first()
        .map { it.id }
        .toSet()
    val externalAddresses = HashSet<String>()
    for (accountId in externalAccountIds) {
        db.coreAddressDao().observeByAccount(accountId).first().mapTo(externalAddresses) { it.address }
    }
    return externalAccountIds to externalAddresses
}

/**
 * The real output/input shape of one transaction, parsed from the SDK store's
 * raw `transactionData` payload — the only ground truth that can tell a
 * wallet-internal self-move (EVERY output returns to owned addresses) apart
 * from an external send with change (some output value leaves the watched
 * set, so it never appears in `txos` at all).
 */
internal data class TxPayloadFacts(
    val outputsTotalDuffs: Long,
    val outputCount: Int,
    val inputCount: Int,
    /**
     * Per-output destination address (base58), index-aligned with vout; null
     * for an output with no resolvable address (OP_RETURN burns,
     * non-standard scripts). The mirror-completeness guard
     * ([firstUnmirroredKnownOutput]) matches these against `core_addresses`
     * to tell a `txos` row that is MISSING (the store dropped it) apart from
     * one that is legitimately absent (the output paid an external party).
     * Empty when the facts source cannot provide addresses — the guard is
     * then inert and the pre-guard behavior stands.
     */
    val outputAddresses: List<String?> = emptyList()
)

/**
 * Production [TxPayloadFacts] source: parse the consensus payload with dashj
 * (the same `Transaction(params, raw)` parse [SdkTxContactResolver] performs
 * on these very blobs). Null on any parse failure — the caller then degrades
 * to the payload-free classification (OUTGOING, never INTERNAL).
 */
internal fun dashjPayloadFacts(payload: ByteArray): TxPayloadFacts? = try {
    val tx = org.bitcoinj.core.Transaction(de.schildbach.wallet.Constants.NETWORK_PARAMETERS, payload)
    TxPayloadFacts(
        outputsTotalDuffs = tx.outputs.sumOf { it.value.value },
        outputCount = tx.outputs.size,
        inputCount = tx.inputs.size,
        outputAddresses = tx.outputs.map { out ->
            try {
                out.scriptPubKey.getToAddress(de.schildbach.wallet.Constants.NETWORK_PARAMETERS, true).toBase58()
            } catch (t: Throwable) {
                null
            }
        }
    )
} catch (t: Throwable) {
    null
}

/**
 * Mirror-completeness guard predicate: the vout of the FIRST payload output
 * that pays an address the wallet already tracks (`core_addresses`,
 * [knownWalletAddresses]) yet has NO `txos` row ([mirroredVouts]) — or null
 * when every wallet-known output is mirrored.
 *
 * A non-null result proves the TXO mirror is missing rows for this
 * transaction: an output to a tracked address is exactly what the store
 * mirrors into `txos` (owned chains and the watch-only DIP-15 contact
 * chains alike), so its absence means the rows were dropped or have not
 * landed yet — NOT that the value left the wallet. An output to an UNKNOWN
 * address never trips the guard: that is the ordinary external-payment
 * shape, whose absence from the mirror is what OUTGOING classification is
 * built on. Pure — host-testable.
 */
internal fun firstUnmirroredKnownOutput(
    payload: TxPayloadFacts,
    knownWalletAddresses: Set<String>,
    mirroredVouts: Set<Int>
): Int? {
    if (knownWalletAddresses.isEmpty()) return null
    payload.outputAddresses.forEachIndexed { vout, address ->
        if (address != null && address in knownWalletAddresses && vout !in mirroredVouts) return vout
    }
    return null
}

/**
 * Which of [candidates] are addresses THIS wallet tracks: scoped to
 * [walletId] (`core_addresses` carries no walletId of its own, only
 * accountId — another wallet's address must never read as ours, see
 * [SdkTxStoreWalker]'s own use below), excluding the watch-only DIP-15
 * `dashpayExternalAccount` chains (a contact's own funds, never ours). Same
 * scoped join [SdkTxStoreWalker] runs for its mirror-completeness probe
 * ([firstUnmirroredKnownOutput]); [SdkTxDetailProvider.load] reuses it with
 * one transaction's own output addresses as the candidate set.
 *
 * @param onQuery [SdkTxStoreWalker]'s own query-count test hook — passed
 *        through so this query is counted like every other one the walker
 *        issues (its own KDoc: "invoked once per SQL statement issued").
 *        The detail-provider call site has no such hook and leaves it null.
 */
internal fun knownWalletAddressesAmong(
    db: DashDatabase,
    walletId: ByteArray,
    candidates: Collection<String>,
    onQuery: ((String) -> Unit)? = null
): Set<String> {
    val result = HashSet<String>()
    for (chunk in candidates.distinct().chunked(SdkTxStoreWalker.TXID_IN_CHUNK)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = ArrayList<Any?>(1 + chunk.size)
        args.add(walletId)
        args.addAll(chunk)
        val sql = "SELECT ca.address FROM core_addresses ca " +
            "JOIN accounts a ON a.id = ca.accountId " +
            "WHERE a.walletId = ? " +
            "AND a.accountType != ${SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL} " +
            "AND ca.address IN ($placeholders)"
        onQuery?.invoke(sql)
        db.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args.toTypedArray()))
            .use { c -> while (c.moveToNext()) result += c.getString(0) }
    }
    return result
}

/**
 * Correct one PROVABLY-MISATTRIBUTED stored record. The SDK's persisted
 * `transactions.direction`/`netAmount` columns come pre-computed from the
 * Rust side, which counts outputs funded on the watch-only DIP-15
 * `dashpayExternalAccount` ([txoIsForeignSql]) as wallet receives — verified
 * live (S22 testnet, 11.10.73): a 4-input drain that PAID a contact
 * 0.69998912 was stored `direction=0 (incoming), netAmount=+69998912`, and
 * two account sweeps that never left the wallet were stored as incoming
 * receives of their own outputs. Rows authored from those records rendered
 * "Received" for money that was sent away, and no reconcile could ever fix
 * them because the "definitive" record itself was wrong.
 *
 * The caller invokes this for records that demonstrably SPENT the wallet's
 * own TXOs ([spentOwnedDuffs] > 0 over the foreign-excluded mirror), in
 * these stored shapes:
 *  - Standard `direction == INCOMING` — IMPOSSIBLE outright (an incoming tx
 *    never spends our outputs);
 *  - Standard `direction == OUTGOING` — possibly correct, but the engine can
 *    persist a multi-account spend with the net of only ONE account's slice
 *    (dashpay/platform#4387; S22 field wallet: a 15-input sweep stored as
 *    −0.005 instead of −2.61920199). The recompute below yields the
 *    whole-wallet net; an already-correct row round-trips unchanged. The
 *    caller applies it only when the payload facts let the completeness
 *    guard run, so a missing change row cannot stamp −(every input);
 *  - Standard `direction == INTERNAL` with a net >= 0 — IMPOSSIBLE (an
 *    internal move pays a fee): a replayed block re-recorded it with its
 *    change alone (D-SDK-06), or an earlier recompute saw only some of its
 *    inputs' spent marks. A negative correction is never flagged again, so
 *    the caller defers one until its payload facts are available and every
 *    input is marked spent;
 *  - AssetLock `direction == INTERNAL` with net 0 (dashpay/platform#4412),
 *    and AssetLock `direction == INCOMING` — the same D-SDK-06 change-only
 *    replay. A corrected (OUTGOING) AssetLock is never flagged again, so the
 *    caller defers one until its payload facts are available and every
 *    input is marked spent.
 * The truth is recomputed from the TXO mirror's (correct, verified) linkage:
 *
 *  - `net = fundedOwned − spentOwned` — the wallet's own Σout−Σin, the same
 *    convention [SdkTxContactResolver.signedNetsFor] computes;
 *  - net < 0 and EVERY output returns to owned addresses
 *    (`payload.outputsTotalDuffs == fundedOwnedDuffs`, no foreign output) →
 *    INTERNAL (the sweep shape, net ≈ −fee);
 *  - net < 0 otherwise → OUTGOING (value left the wallet: a foreign
 *    contact-payment output, or outputs absent from the mirror entirely);
 *  - net ≥ 0 → genuinely incoming after all (a co-funded receive) — the
 *    direction stands, only the net is corrected.
 *
 * The fee is recovered (`spentOwned − outputsTotal`) only when the payload
 * proves ALL inputs were ours (`inputCount == spentOwnedCount`) — otherwise
 * other participants funded part of the tx and the difference is not our fee.
 * Pure — host-testable.
 */
internal fun reattributeIncomingRecord(
    record: L1TxUiRecord,
    spentOwnedCount: Int,
    spentOwnedDuffs: Long,
    fundedOwnedDuffs: Long,
    fundedForeignDuffs: Long,
    payload: TxPayloadFacts?
): L1TxUiRecord {
    if (spentOwnedDuffs <= 0L) return record
    val net = fundedOwnedDuffs - spentOwnedDuffs
    if (net >= 0L) {
        return if (record.netAmountDuffs == net) record else record.copy(netAmountDuffs = net)
    }
    val fee = payload?.let { recoveredFeeDuffs(it, spentOwnedCount, spentOwnedDuffs) }
    val internal = fundedForeignDuffs == 0L && payload != null &&
        payload.outputsTotalDuffs == fundedOwnedDuffs
    return record.copy(
        direction = if (internal) L1TxUiDirection.INTERNAL else L1TxUiDirection.OUTGOING,
        netAmountDuffs = net,
        feeDuffs = fee ?: record.feeDuffs
    )
}

/**
 * Correct the NET of one CoinJoin mixing-round record (rust-dashcore#979
 * shape). When a restore processes a mixing round BEFORE the transactions
 * that funded its inputs, the engine does not yet know those inputs are the
 * wallet's and persists the round "income-only": `netAmount = +(our
 * outputs)` where the true net is Σout−Σin over our own coins (0 for a pure
 * denomination round). The TXO mirror's linkage proves the truth — verified
 * against two testnet wallets' stores, where `funded − spent`
 * equalled the correct net for every CoinJoin row (and on #979 stores every
 * row already matched it).
 *
 * Only the net changes: the direction stays [L1TxUiDirection.COINJOIN] and
 * the stored fee stands — a mixing round's inputs are co-funded by other
 * participants, so neither [reattributeIncomingRecord]'s direction rules nor
 * its fee recovery apply. An already-correct record round-trips EQUAL (no
 * persist, no log, no churn).
 *
 * MONOTONE — the net may only be LOWERED, never raised. Without #979 the
 * stored net is born too high, and every additional spent mark the mirror
 * gains only lowers the recompute, so corrections move down toward the truth.
 * With #979 the stored net already carries full input attribution, so a
 * recompute from a mirror whose spent marks are still incomplete (mid-restore,
 * or an input row that never lands — the rust-dashcore#1006 class) is HIGHER
 * and is refused: the walker never makes an engine-correct net worse.
 * Accepted cost: a CoinJoin net stored too LOW (an output missed at the time —
 * a different engine defect) is never raised here. Pure — host-testable.
 */
internal fun recomputeCoinJoinRecordNet(
    record: L1TxUiRecord,
    spentOwnedDuffs: Long,
    fundedOwnedDuffs: Long
): L1TxUiRecord {
    if (record.direction != L1TxUiDirection.COINJOIN || spentOwnedDuffs <= 0L) return record
    val net = fundedOwnedDuffs - spentOwnedDuffs
    return if (net >= record.netAmountDuffs) record else record.copy(netAmountDuffs = net)
}

/**
 * The fee this wallet paid for a transaction: `spentOwned − outputsTotal`,
 * or null when it cannot be known. Only valid when the payload proves ALL
 * inputs were ours (`inputCount == spentOwnedCount`) — otherwise other
 * participants funded part of the tx (a CoinJoin round) and the difference
 * is not our fee. Every output counts, a value-bearing OP_RETURN credit burn
 * included, so an AssetLock's fee is the miner fee, not the burn. Pure —
 * host-testable.
 */
internal fun recoveredFeeDuffs(payload: TxPayloadFacts, spentOwnedCount: Int, spentOwnedDuffs: Long): Long? =
    if (spentOwnedCount > 0 &&
        payload.inputCount == spentOwnedCount &&
        spentOwnedDuffs >= payload.outputsTotalDuffs
    ) {
        spentOwnedDuffs - payload.outputsTotalDuffs
    } else {
        null
    }

/**
 * Whether [record] is a send whose fee the store left unset and the walker
 * should recover ([recoveredFeeDuffs]). The SDK persists `transactions.fee`
 * as NULL for every row (run 17, Wallet B: 7460/7460), so the display — which
 * shows a send WITHOUT its fee, as dashj's `TransactionRowView` always has —
 * otherwise renders fee-included values. OUTGOING and INTERNAL only: a
 * COINJOIN-direction round is multi-party, so its fee is never ours to show,
 * and a receive has no fee to remove. Pure — host-testable.
 */
internal fun needsFeeRecovery(record: L1TxUiRecord): Boolean =
    record.feeDuffs == null &&
        record.netAmountDuffs < 0L &&
        (record.direction == L1TxUiDirection.OUTGOING || record.direction == L1TxUiDirection.INTERNAL)

/**
 * Rust `TransactionType` discriminant for a classic (Standard) transaction —
 * the main kind [reattributeIncomingRecord] is applied to; asset locks are
 * admitted only in their known-bad shapes ([TX_TYPE_KIND_ASSET_LOCK]). Other
 * special kinds (asset unlock, provider registrations, coinbase) keep their
 * stored record untouched: their display shape is owned by the asset-lock kind
 * resolver / special-kind paths, and `0xFF` (the not-yet-populated sentinel)
 * could be any of them.
 */
internal const val TX_TYPE_KIND_STANDARD = 0

/**
 * Rust `TransactionType` discriminant for a CoinJoin mixing round — admitted
 * to a NET-ONLY recompute ([recomputeCoinJoinRecordNet]) when its stored
 * direction is COINJOIN and it carries confirmed spent evidence.
 */
internal const val TX_TYPE_KIND_COINJOIN = 1

/**
 * Rust `TransactionType` discriminant for an AssetLock (credit-funding)
 * transaction — admitted to reattribution ONLY in its known-bad persisted
 * shapes: INTERNAL/net-0 (dashpay/platform#4412), and INCOMING with spent
 * evidence (a replayed block recorded it as its change alone, D-SDK-06);
 * every other special kind stays excluded per the note above.
 */
internal const val TX_TYPE_KIND_ASSET_LOCK = 6

/**
 * Rust `TransactionType` discriminant for an AssetUnlock — a Platform withdrawal's
 * Core payout (rs-platform-wallet-ffi `core_wallet_types.rs`). The SDK records it
 * INCOMING (direction 0) and it has no `asset_locks` row.
 */
internal const val TX_TYPE_KIND_ASSET_UNLOCK = 7

/** Rust `TransactionType` discriminant for a Coinbase — a mining or masternode payout. */
internal const val TX_TYPE_KIND_COINBASE = 8

/**
 * Rust `TransactionType` discriminants of the masternode special transactions:
 * ProviderRegistration (2), ProviderUpdateRegistrar (3), ProviderUpdateService (4) and
 * ProviderUpdateRevocation (5) — dashwallet-ios `providerKindRaws`.
 */
internal val TX_TYPE_KINDS_MASTERNODE: Set<Int> = setOf(2, 3, 4, 5)

/** `transactions.transactionTypeKind`'s not-yet-populated sentinel (the entity default). */
internal const val TX_TYPE_KIND_UNKNOWN = 0xFF

/**
 * BOUNDED reader over the Kotlin SDK's L1 Room store (`txos`,
 * `transactions` and this wallet's `transaction_accounting`) for the
 * post-cutover display/seam pipelines — the fix for
 * the release-blocking scalability defect where every snapshot rebuild
 * materialized the WHOLE wallet (a ~100k-tx CoinJoin mainnet wallet crossed
 * the OS kill threshold at ~97% sync and crash-looped on every launch:
 * `queryWalletTxoRefs` read the full TXO table into an ArrayList, then every
 * `transactions` row was fetched and re-planned, up to once per second).
 *
 * Design invariants (each method documents its own bound):
 * - **No full-table materialization, ever.** Every read is either a SQL
 *   aggregate, a point lookup, or a keyset-paginated window of at most
 *   [pageTxoRows] rows ([drainChanges], [walkAll]).
 * - **O(1)-class change detection.** [drainChanges] first computes a cheap
 *   [fingerprint] (index-only aggregates plus one O(tail) context probe);
 *   an unchanged store costs exactly those queries and touches zero rows.
 * - **Incremental by watermark.** New rows are found via `rowid >
 *   watermark` keyset pages; context/lock flips on already-known rows are
 *   found via a bounded RECENT-TAIL re-read ([tailRecords]) — recent
 *   transactions are the only ones whose context realistically still moves
 *   (mempool→islock→block→chainlock completes within minutes), and the
 *   pipeline's periodic FULL paged reconcile ([walkAll], the 60s ticker)
 *   converges any straggler.
 * - **Cooperative.** Page queries run on [Dispatchers.IO]; the paged walks
 *   suspend for [pageThrottleMs] between pages so a full walk over an
 *   arbitrarily large table never saturates a core or blocks first frame.
 *
 * Wallet membership rule: a transaction is wallet-relevant iff it FUNDED a
 * wallet-OWNED TXO (`txos.txid`) or SPENT one (`txos.spendingTxid`).
 * Watch-only DIP-15 contact-payment rows ([txoIsForeignSql]) are excluded
 * from membership on BOTH sides: a tx whose only mirror trace is the
 * contact-side output it funded (or spent — the CONTACT's own later spend of
 * such an output) is the contact's activity, not this wallet's, and
 * enumerating it produced garbage "Received" rows from the misattributed
 * store records (see [reattributeIncomingRecord]).
 *
 * A record's amount, direction and fee are THIS wallet's own accounting
 * ([walletFigureSql]), and a correction is written back to the row they came from.
 *
 * Records materialized here are additionally REATTRIBUTED when the stored
 * direction is provably wrong ([reattributeIncomingRecord]), and CoinJoin
 * rounds stored with a wrong net are re-netted ([recomputeCoinJoinRecordNet]).
 * Every consumer (display pipeline, reconcile walk, seam point reads) sees
 * the corrected shape from one place, and each correction is persisted back
 * into the store exactly once ([persistCorrections]), so an already-corrected record
 * is never re-processed on later passes or later launches.
 *
 * NOT thread-safe: watermark/fingerprint state is confined to the single
 * collector that owns the walker (each flow builds its own instance). The
 * synchronous point lookups ([recordFor], [isMineOutpoint], [spenderOf],
 * [allRecordsNow]) are stateless and safe from any thread.
 *
 * @param onQuery test hook, invoked once per SQL statement issued — the
 *        query-count spy the paging/skip regression tests assert against.
 * @param payloadFacts the [TxPayloadFacts] source for [reattributeIncomingRecord]'s
 *        internal-vs-outgoing discrimination (production: [dashjPayloadFacts];
 *        tests inject a deterministic fake).
 * @param onStoredNetsRepaired called after [persistCorrections] commits, with
 *        how many stored `netAmount` values it actually changed — never with
 *        zero. Those writes are the app's own and raise no engine event, yet
 *        the parity breakdown compares exactly that column, so production
 *        wires this to [L1ShadowSyncService.storedNetsRepaired]. Called on
 *        the walker's thread, after the transaction has ended.
 * @param onCorrectionsPersisted invoked (on the calling IO thread) with the
 *        display-hex txids of every correction batch [persistCorrections]
 *        committed — the signal the display pipeline re-sums the per-day
 *        "Mixing" group rows on when a grouped member's stored net changed.
 */
internal class SdkTxStoreWalker(
    private val db: DashDatabase,
    private val walletId: ByteArray,
    private val pageTxoRows: Int = PAGE_TXO_ROWS,
    private val tailRows: Int = RECENT_TAIL_ROWS,
    private val pageThrottleMs: Long = PAGE_THROTTLE_MS,
    private val onQuery: ((String) -> Unit)? = null,
    private val payloadFacts: (ByteArray) -> TxPayloadFacts? = ::dashjPayloadFacts,
    private val onStoredNetsRepaired: (Int) -> Unit = {},
    private val onCorrectionsPersisted: ((Set<String>) -> Unit)? = null
) {

    /**
     * Cheap change fingerprint of the wallet-relevant store state. Every
     * component is monotone non-decreasing under the SDK writer's patterns
     * (row inserts; context upgrades 0→1→2→3; spendingTxid null→set), so two
     * equal fingerprints mean "nothing the display pipeline cares about
     * changed". [tailContextSum] covers context-only UPDATEs (which move no
     * count/rowid) for the newest [FINGERPRINT_CONTEXT_TAIL] transactions —
     * the only rows whose context realistically still changes; older
     * stragglers converge via the periodic full walk.
     *
     * [pendingCount]/[pendingMaxRowid] track the `pending_inputs` side table
     * (outpoints RESERVED by an in-flight local spend at broadcast — see
     * [pendingSpentAggregates]): a reservation landing after the spender's
     * tx row was already drained must still re-trigger a pass, or the
     * display keeps serving the uncorrected INCOMING record until the 60s
     * reconcile. These two are not strictly monotone (rows are CASCADE-
     * deleted with their tx), but any insert/delete moves at least one of
     * them, which is all change DETECTION needs.
     *
     * [accountingCount]/[accountingMaxRowid] track this wallet's
     * `transaction_accounting` rows, which can land with no other change (Rust's
     * backfill at the first load after the upgrade). [accountingTailStamps] adds
     * the SDK's in-place updates of the newest [FINGERPRINT_CONTEXT_TAIL] of them:
     * the sum of `lastUpdated`, which every SDK write stamps, so no two changed
     * figures can cancel out. The walker's own corrections leave that column alone,
     * so they never trigger another drain. A drain only re-reads the recent tail;
     * older rows are re-read by the periodic full walk.
     */
    internal data class Fingerprint(
        val txoCount: Long,
        val txoMaxRowid: Long,
        val spendCount: Long,
        val spendMaxRowid: Long,
        val txCount: Long,
        val txMaxRowid: Long,
        val tailContextSum: Long,
        val pendingCount: Long,
        val pendingMaxRowid: Long,
        val accountingCount: Long,
        val accountingMaxRowid: Long,
        val accountingTailStamps: Long
    )

    private var txoWatermark = 0L
    private var txWatermark = 0L
    private var lastFingerprint: Fingerprint? = null

    // ── Low-level query plumbing ──────────────────────────────────────

    private fun <T> rawQuery(sql: String, args: Array<Any?>, read: (android.database.Cursor) -> T): T {
        onQuery?.invoke(sql)
        return db.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args)).use(read)
    }

    private fun twoLongs(sql: String, args: Array<Any?>): Pair<Long, Long> =
        rawQuery(sql, args) { c -> if (c.moveToFirst()) c.getLong(0) to c.getLong(1) else 0L to 0L }

    // ── Fingerprint ───────────────────────────────────────────────────

    /**
     * Seven queries, no row materialization: five index-only aggregates
     * (`index_txos_walletId`, `index_txos_spendingTxid`, the smallest
     * `transactions` index for COUNT, `index_pending_inputs_walletId` and
     * the `transaction_accounting` primary key) plus two bounded scans of the
     * newest [FINGERPRINT_CONTEXT_TAIL] rows, of `transactions` for the context
     * sum and of `transaction_accounting` for its write stamps.
     */
    internal fun fingerprint(): Fingerprint {
        val (txoCount, txoMaxRowid) = twoLongs(
            "SELECT COUNT(*), COALESCE(MAX(rowid), 0) FROM txos WHERE walletId = ?",
            arrayOf(walletId)
        )
        val (spendCount, spendMaxRowid) = twoLongs(
            "SELECT COUNT(*), COALESCE(MAX(rowid), 0) FROM txos WHERE spendingTxid IS NOT NULL",
            emptyArray()
        )
        val (txCount, txMaxRowid) = twoLongs(
            "SELECT COUNT(*), COALESCE(MAX(rowid), 0) FROM transactions",
            emptyArray()
        )
        val tailContextSum = rawQuery(
            "SELECT COALESCE(SUM(context), 0) FROM " +
                "(SELECT context FROM transactions ORDER BY rowid DESC LIMIT $FINGERPRINT_CONTEXT_TAIL)",
            emptyArray()
        ) { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        val (pendingCount, pendingMaxRowid) = twoLongs(
            "SELECT COUNT(*), COALESCE(MAX(id), 0) FROM pending_inputs WHERE walletId = ?",
            arrayOf(walletId)
        )
        val (accountingCount, accountingMaxRowid) = twoLongs(
            "SELECT COUNT(*), COALESCE(MAX(rowid), 0) FROM transaction_accounting WHERE walletId = ?",
            arrayOf(walletId)
        )
        // The wallet filter sits outside the LIMIT: inside, SQLite would read all of
        // the wallet's rows through the primary key and sort them.
        val accountingTailStamps = rawQuery(
            "SELECT COALESCE(SUM(lastUpdated), 0) FROM (SELECT walletId, lastUpdated FROM " +
                "transaction_accounting ORDER BY rowid DESC LIMIT $FINGERPRINT_CONTEXT_TAIL) WHERE walletId = ?",
            arrayOf(walletId)
        ) { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        return Fingerprint(
            txoCount, txoMaxRowid, spendCount, spendMaxRowid, txCount, txMaxRowid, tailContextSum,
            pendingCount, pendingMaxRowid, accountingCount, accountingMaxRowid, accountingTailStamps
        )
    }

    /**
     * Skip history: start the incremental watermarks at the store's CURRENT
     * max rowids, so [drainChanges] only ever surfaces rows written after
     * this call. Historical convergence belongs to the pipeline's paged
     * [walkAll] reconcile, not the change feed — without this split, a
     * fresh process with a fully-populated store would run the whole-table
     * walk TWICE at startup.
     */
    suspend fun primeWatermarks() = withContext(Dispatchers.IO) {
        txoWatermark = twoLongs(
            "SELECT COALESCE(MAX(rowid), 0), 0 FROM txos WHERE walletId = ?",
            arrayOf(walletId)
        ).first
        txWatermark = twoLongs("SELECT COALESCE(MAX(rowid), 0), 0 FROM transactions", emptyArray()).first
    }

    // ── Row projections ───────────────────────────────────────────────

    private class TxoRefPage(val fundedOrSpentWire: LinkedHashMap<String, ByteArray>, val rows: Int, val maxRowid: Long)

    /**
     * One keyset page of wallet TXO refs past [afterRowid] — at most
     * [pageTxoRows] rows. FOREIGN rows ([txoIsForeignSql]) still count toward
     * the page/watermark (paging semantics unchanged) but contribute NO refs:
     * neither the tx that funded the contact's output nor the contact's own
     * later spend of it gains wallet membership through such a row.
     */
    private fun queryTxoPage(afterRowid: Long): TxoRefPage =
        rawQuery(
            "SELECT rowid, txid, spendingTxid, (${txoIsForeignSql("txos")}) " +
                "FROM txos WHERE walletId = ? AND rowid > ? " +
                "ORDER BY rowid ASC LIMIT $pageTxoRows",
            arrayOf(walletId, afterRowid)
        ) { c ->
            val wire = LinkedHashMap<String, ByteArray>()
            var rows = 0
            var maxRowid = afterRowid
            while (c.moveToNext()) {
                rows++
                maxRowid = c.getLong(0)
                if (c.getInt(3) != 0) continue // foreign: no membership refs
                if (!c.isNull(1)) c.getBlob(1).let { wire[wireHexOf(it)] = it }
                if (!c.isNull(2)) c.getBlob(2).let { wire[wireHexOf(it)] = it }
            }
            TxoRefPage(wire, rows, maxRowid)
        }

    /**
     * One materialized `transactions` row plus the side facts the
     * reattribution pass needs ([reattributeIncomingRecord]): the stored type
     * kind and the owned-spend aggregates (computed IN the row query as
     * correlated subqueries, so the pass adds no statements for the common
     * all-clean case).
     */
    private class RecordRow(
        val record: L1TxUiRecord,
        val wireTxid: ByteArray,
        val typeKind: Int,
        val spentOwnedCount: Int,
        val spentOwnedDuffs: Long,
        /** The figures are the wallet's own accounting row's, so corrections go back there. */
        val fromAccounting: Boolean
    )

    /**
     * A CoinJoin mixing round with CONFIRMED spent evidence — admitted to the
     * net-only recompute ([recomputeCoinJoinRecordNet]) in [reattributed].
     */
    private fun RecordRow.isCoinJoinNetCandidate(): Boolean =
        typeKind == TX_TYPE_KIND_COINJOIN &&
            record.direction == L1TxUiDirection.COINJOIN &&
            spentOwnedDuffs > 0L

    /** The shared row projection of [queryTxPage]/[queryTxRecords]/[recordFor]. */
    private fun recordRowFrom(c: android.database.Cursor, startCol: Int): RecordRow {
        val txid = c.getBlob(startCol)
        return RecordRow(
            record = l1TxUiRecord(
                txidWireBytes = txid,
                netAmountDuffs = c.getLong(startCol + 1),
                feeDuffs = if (c.isNull(startCol + 2)) null else c.getLong(startCol + 2),
                contextCode = c.getInt(startCol + 3),
                directionCode = c.getInt(startCol + 4),
                firstSeenSec = c.getLong(startCol + 5),
                blockTimestampSec = c.getInt(startCol + 6),
                transactionTypeKind = c.getInt(startCol + 7)
            ),
            wireTxid = txid,
            typeKind = c.getInt(startCol + 7),
            spentOwnedCount = c.getInt(startCol + 8),
            spentOwnedDuffs = c.getLong(startCol + 9),
            fromAccounting = c.getInt(startCol + 10) != 0
        )
    }

    /**
     * The record columns + reattribution facts, over [recordTablesSql]. The two
     * correlated subqueries aggregate the wallet's OWN TXOs this tx spent
     * (foreign rows excluded) — indexed on `spendingTxid`, so a tx that
     * spent nothing costs two index misses. With [recordTablesSql] it binds
     * the wallet id [RECORD_WALLET_BINDS] times, before the WHERE clause's own arguments.
     */
    private fun recordColumnsSql(): String =
        "tx.txid, ${walletFigureSql("netAmount")}, ${walletFigureSql("fee")}, tx.context, " +
            "${walletFigureSql("direction")}, tx.firstSeen, " +
            "tx.blockTimestamp, tx.transactionTypeKind, " +
            "(SELECT COUNT(*) FROM txos t WHERE t.walletId = ? AND t.spendingTxid = tx.txid " +
            "AND NOT (${txoIsForeignSql("t")})), " +
            "(SELECT COALESCE(SUM(t.amount), 0) FROM txos t WHERE t.walletId = ? " +
            "AND t.spendingTxid = tx.txid AND NOT (${txoIsForeignSql("t")})), " +
            "acc.walletId IS NOT NULL"

    /** The FROM tables of [recordColumnsSql]. */
    private fun recordTablesSql(): String = "transactions tx $WALLET_ACCOUNTING_JOIN_SQL"

    private class TxRowPage(val rows: List<RecordRow>, val txidWireByHex: Map<String, ByteArray>, val rowCount: Int, val maxRowid: Long)

    /** One keyset page of `transactions` rows past [afterRowid] (payload column deliberately excluded). */
    private fun queryTxPage(afterRowid: Long): TxRowPage =
        rawQuery(
            "SELECT tx.rowid, ${recordColumnsSql()} " +
                "FROM ${recordTablesSql()} WHERE tx.rowid > ? ORDER BY tx.rowid ASC LIMIT $pageTxoRows",
            arrayOf(walletId, walletId, walletId, afterRowid)
        ) { c ->
            val rows = ArrayList<RecordRow>()
            val wireByHex = HashMap<String, ByteArray>()
            var rowCount = 0
            var maxRowid = afterRowid
            while (c.moveToNext()) {
                rowCount++
                maxRowid = c.getLong(0)
                val row = recordRowFrom(c, startCol = 1)
                rows += row
                wireByHex[row.record.txidHex] = row.wireTxid
            }
            TxRowPage(rows, wireByHex, rowCount, maxRowid)
        }

    /**
     * The wallet-relevant `transactions` rows for [wireTxids] (no payload
     * column), reattributed ([reattributeIncomingRecord]), chunked under
     * SQLite's 999-variable cap and sorted `firstSeen DESC` for parity with
     * the store's DAO ordering. Bounded by the caller: every caller passes at
     * most one page's worth of txids.
     */
    private fun queryTxRecords(wireTxids: Collection<ByteArray>): List<L1TxUiRecord> {
        val rows = ArrayList<RecordRow>(wireTxids.size)
        for (chunk in wireTxids.chunked(TXID_IN_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Any?>(RECORD_WALLET_BINDS + chunk.size)
            repeat(RECORD_WALLET_BINDS) { args.add(walletId) }
            args.addAll(chunk)
            rawQuery(
                "SELECT ${recordColumnsSql()} FROM ${recordTablesSql()} WHERE tx.txid IN ($placeholders)",
                args.toTypedArray()
            ) { c ->
                while (c.moveToNext()) rows += recordRowFrom(c, startCol = 0)
            }
        }
        val out = ArrayList(reattributed(rows))
        out.sortByDescending { it.timestampMs }
        return out
    }

    // ── Pending-input reservations (in-flight local spends) ───────────

    /** Owned-TXO aggregate a spender tx has RESERVED via `pending_inputs`. */
    internal class PendingSpent(val count: Int, val duffs: Long)

    /**
     * DISPLAY-side spent evidence for txs the store has not confirmed yet:
     * per spender txid (display hex), the count/sum of this wallet's OWN
     * TXOs whose outpoint the spender RESERVED in `pending_inputs` at
     * broadcast. The SDK only writes `txos.isSpent`/`spendingTxid` at
     * CONFIRMATION, so between broadcast and confirm a send's only
     * spent-evidence is its reservation — without it the stored
     * `INCOMING +change` record passes [reattributed]'s flag unchallenged
     * and the history renders a phantom receive for money already spent,
     * lingering until the block lands (the on-device "lingering receive").
     *
     * The display predicate, exactly: a TXO counts as PENDING-SPENT iff
     * `isSpent == 0` AND `spendingTxid IS NULL` AND its outpoint is
     * reserved in `pending_inputs` for this wallet. The two NULL/0 guards
     * are the precedence rule that makes stale reservations harmless: the
     * SDK never cleans `pending_inputs` up post-confirm (verified
     * on-device), but once the real marks land the row fails the guards,
     * the confirmed aggregates in [recordColumnsSql] take over, and nothing
     * is double-counted.
     *
     * ONE bounded query per [reattributed] batch (never per record — the
     * denormalized `pending_inputs.spendingTxid` has no index, so a
     * per-record correlated probe would scan the side table once per row):
     * an indexed walk of this wallet's `pending_inputs` rows joined to
     * `txos` on its PRIMARY KEY (`outpoint`). The inner GROUP BY dedups the
     * doc-permitted duplicate reservations of one outpoint. Foreign
     * (watch-only contact-account) rows are excluded like every other
     * owned-money read. Fail-soft: an empty map keeps today's behavior.
     */
    private fun pendingSpentAggregates(): Map<String, PendingSpent> =
        rawQuery(
            "SELECT s.spendingTxid, COUNT(*), COALESCE(SUM(s.amount), 0) FROM (" +
                "SELECT pi.spendingTxid AS spendingTxid, pi.outpoint AS outpoint, MAX(t.amount) AS amount " +
                "FROM pending_inputs pi JOIN txos t ON t.outpoint = pi.outpoint " +
                "WHERE pi.walletId = ? AND t.walletId = ? " +
                "AND t.isSpent = 0 AND t.spendingTxid IS NULL " +
                "AND NOT (${txoIsForeignSql("t")}) " +
                "GROUP BY pi.spendingTxid, pi.outpoint" +
                ") s GROUP BY s.spendingTxid",
            arrayOf(walletId, walletId)
        ) { c ->
            val out = HashMap<String, PendingSpent>()
            while (c.moveToNext()) {
                out[displayHexOf(c.getBlob(0))] = PendingSpent(c.getInt(1), c.getLong(2))
            }
            out
        }

    // ── Reattribution of provably-wrong stored records ────────────────

    /**
     * Apply [reattributeIncomingRecord] to the rows whose stored shape is
     * impossible (a Standard or AssetLock tx recorded INCOMING that spent the
     * wallet's own TXOs, or a Standard INTERNAL one with a positive net). Costs nothing when no row is flagged; a flagged set pays one
     * chunked funded-split aggregate plus (for the net<0 subset only) one
     * chunked payload fetch (internal-vs-send discrimination and fee recovery
     * need the tx's real shape — see [TxPayloadFacts]).
     *
     * CoinJoin rounds with confirmed spent evidence are flagged too, for a
     * NET-ONLY recompute ([recomputeCoinJoinRecordNet] — the income-only
     * rust-dashcore#979 shape). They pay the payload fetch only when their
     * stored net differs from the mirror recompute, never use pending-input
     * reservations, and are corrected only behind the completeness guard
     * below (no payload facts → deferred, since the guard cannot run).
     *
     * ## Durable — corrections are WRITTEN BACK to the store
     *
     * A computed correction is persisted into the SDK row it was read from,
     * this wallet's `transaction_accounting` row or else the shared
     * `transactions` row ([persistCorrections]), so the corrected row itself is the durable
     * per-record "already attributed" state: on every later pass — this
     * process or any future launch — it either no longer matches its flag
     * arm (an INCOMING row becomes OUTGOING or INTERNAL; an INTERNAL row with
     * a net >= 0 becomes negative), or it is a Standard OUTGOING row whose
     * stored net equals the mirror recompute, which skips the payload fetch
     * and is not persisted. Either way it costs NOTHING beyond the
     * correlated subqueries every row pays. Before this, the same ~1.4k
     * provably-wrong records were re-flagged, re-aggregated and re-parsed on
     * EVERY reconcile walk of every launch (field log: three identical
     * ~1.5k-line reattribution storms across three launches).
     *
     * Wipe/restore and armed-rescan re-runs need NO invalidation plumbing:
     * the only thing that can restore the wrong stored shape is the engine
     * itself rewriting the row (a re-scan re-persisting the misattributed
     * Rust record), which re-satisfies the flag condition and is simply
     * re-corrected and re-persisted — the invalidation is structural, not
     * keyed off time or a rescan marker.
     *
     * ## Guarded — no correction from a provably-INCOMPLETE mirror
     *
     * The recompute is only as good as the `txos` rows it sums. During the
     * 2026-08-19 device investigation the store had DROPPED change-output
     * rows (platform ecc6740ed4, owned-role index collisions in the
     * same-txid record fold), so the walker summed an incomplete funded set
     * and durably stamped born-wrong nets (5e4d7282: −0.98771 stamped when
     * the true net was −0.00000227) — turning a transient store gap into a
     * persisted wrong value that then FOUGHT any later correct engine
     * upsert (the still-incomplete mirror keeps "proving" the wrong net).
     * The guard: before applying a payload-informed correction, every
     * payload output that pays a wallet-tracked address (`core_addresses`)
     * must have a `txos` row ([firstUnmirroredKnownOutput]); a missing one
     * proves the mirror dropped or has not yet written rows for this tx, so
     * the record is SKIPPED — stored shape served, nothing persisted — and
     * simply retried on every later pass until the mirror is complete
     * (rows landing late is the common transient case; the flag condition
     * re-fires structurally). Outputs paying UNKNOWN addresses never trip
     * the guard — that is the ordinary external send, whose mirror absence
     * is exactly what OUTGOING classification rests on. The guard needs
     * payload facts: the payload-free degrade path and the net≥0 branch
     * (which stays flagged and is recomputed every pass anyway, so a gap
     * self-heals) are unchanged.
     */
    private fun reattributed(rows: List<RecordRow>): List<L1TxUiRecord> =
        withRecoveredFees(rows, reattributedStored(rows))

    /**
     * Fill the fee the store left NULL ([needsFeeRecovery]) on [records]
     * (index-aligned with [rows]), so the display can show a send without its
     * fee. One `pending_inputs` aggregate plus one chunked payload fetch, paid
     * only while some send is still missing a fee.
     *
     * Durable like [persistCorrections]: a fee recovered from CONFIRMED spent
     * marks alone is written into the store row (`fee IS NULL` guarded, so a
     * value the engine wrote is never replaced), and the row then never
     * qualifies again. A fee that needs a `pending_inputs` reservation is
     * served from memory only — the reservation is an in-flight claim, the
     * same rule as reattribution.
     *
     * A send whose fee could not be recovered is retried whenever its spend
     * evidence changes ([feeEvidenceTried]): a null fee may mean another
     * participant funded it, but equally that the mirror holds only some of
     * its spend marks so far, and the next mark must get another try.
     */
    private fun withRecoveredFees(rows: List<RecordRow>, records: List<L1TxUiRecord>): List<L1TxUiRecord> {
        val candidates = records.indices.filter { needsFeeRecovery(records[it]) }
        if (candidates.isEmpty()) return records
        val pending = pendingSpentAggregates()
        fun evidenceOf(i: Int) = FeeEvidence(
            spentOwnedCount = rows[i].spentOwnedCount,
            pendingCount = pending[records[i].txidHex]?.count ?: 0
        )
        val due = candidates.filter {
            val evidence = evidenceOf(it)
            evidence.inputCount > 0 && feeEvidenceTried[records[it].txidHex] != evidence
        }
        if (due.isEmpty()) return records

        val facts = HashMap<String, TxPayloadFacts>()
        val payloadSeen = HashSet<String>()
        for (chunk in due.chunked(TXID_IN_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            rawQuery(
                "SELECT txid, transactionData FROM transactions WHERE txid IN ($placeholders)",
                chunk.map<Int, Any?> { rows[it].wireTxid }.toTypedArray()
            ) { c ->
                while (c.moveToNext()) {
                    if (c.isNull(1)) continue
                    val hex = displayHexOf(c.getBlob(0))
                    payloadSeen += hex
                    payloadFacts(c.getBlob(1))?.let { facts[hex] = it }
                }
            }
        }

        val out = records.toMutableList()
        val toPersist = ArrayList<Pair<RecordRow, Long>>()
        for (i in due) {
            val row = rows[i]
            val hex = records[i].txidHex
            val pend = pending[hex]
            val fee = facts[hex]?.let {
                recoveredFeeDuffs(it, row.spentOwnedCount + (pend?.count ?: 0), row.spentOwnedDuffs + (pend?.duffs ?: 0L))
            }
            if (fee == null) {
                // A payload that is not there yet gets another try every pass;
                // one that is there was judged on this evidence.
                if (hex in payloadSeen) feeEvidenceTried[hex] = evidenceOf(i)
                continue
            }
            feeEvidenceTried.remove(hex)
            out[i] = records[i].copy(feeDuffs = fee)
            if (pend == null) toPersist += row to fee
        }
        persistRecoveredFees(toPersist)
        return out
    }

    /** The spend marks a fee-recovery attempt saw — see [feeEvidenceTried]. */
    private data class FeeEvidence(val spentOwnedCount: Int, val pendingCount: Int) {
        val inputCount: Int get() = spentOwnedCount + pendingCount
    }

    /**
     * Sends whose fee [withRecoveredFees] could not recover, with the evidence
     * that attempt saw. Skipped only while the evidence is unchanged. Per
     * walker: a fee is unrecoverable for good only when an input was not ours,
     * which is rare outside CoinJoin rounds (never candidates), so re-trying
     * those once per walker costs little. Bounded; an evicted txid costs one
     * re-parse. Synchronized: the point lookups ([recordFor]) reach it from
     * any thread.
     */
    private val feeEvidenceTried: MutableMap<String, FeeEvidence> =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, FeeEvidence>() {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FeeEvidence>): Boolean =
                    size > WALK_DEDUP_LRU_MAX
            }
        )

    /** Write recovered fees into the NULL `fee` of the row each was read from — see [withRecoveredFees]. */
    private fun persistRecoveredFees(fees: List<Pair<RecordRow, Long>>) {
        if (fees.isEmpty()) return
        try {
            val writable = db.openHelper.writableDatabase
            writable.beginTransaction()
            try {
                for ((row, fee) in fees) {
                    val sql = "UPDATE ${sourceTable(row.fromAccounting)} SET fee = ? WHERE txid = ? AND fee IS NULL" +
                        sourceWalletSql(row.fromAccounting)
                    onQuery?.invoke(sql)
                    writable.execSQL(
                        sql,
                        if (row.fromAccounting) arrayOf(fee, row.wireTxid, walletId) else arrayOf(fee, row.wireTxid)
                    )
                }
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
            log.info("persisted {} recovered fee(s) into the SDK store's NULL fee column", fees.size)
        } catch (t: Throwable) {
            log.warn("failed to persist recovered fees; served from memory, recovered again next pass", t)
        }
    }

    /** The table a record's figures were read from, and so the one its corrections are written to. */
    private fun sourceTable(fromAccounting: Boolean): String =
        if (fromAccounting) "transaction_accounting" else "transactions"

    /** Limits a [sourceTable] update to this wallet's row; binds the wallet id last, accounting only. */
    private fun sourceWalletSql(fromAccounting: Boolean): String =
        if (fromAccounting) " AND walletId = ?" else ""

    private fun reattributedStored(rows: List<RecordRow>): List<L1TxUiRecord> {
        // Pending-input reservations ([pendingSpentAggregates]) supplement the
        // confirmed spent marks for DISPLAY, so a just-broadcast send is
        // corrected the moment it is planned instead of after its block lands.
        // Fetched once per batch, and only when a row could be flagged at all.
        val pending = if (
            rows.any {
                it.typeKind == TX_TYPE_KIND_STANDARD && (
                    it.record.direction == L1TxUiDirection.INCOMING ||
                        it.record.direction == L1TxUiDirection.OUTGOING
                    )
            }
        ) {
            pendingSpentAggregates()
        } else {
            emptyMap()
        }
        fun pendingOf(row: RecordRow): PendingSpent? = pending[row.record.txidHex]

        // INCOMING rows are flagged on the impossible shape (an incoming tx
        // never spends our outputs). OUTGOING rows are flagged on the SAME
        // spent-evidence gate but for a different defect: the engine can
        // persist a multi-account spend with the net of only ONE account's
        // slice (dashpay/platform#4387 — verified on the S22 field wallet,
        // where a 15-input full-balance sweep was stored as −0.005 instead of
        // −2.619). [reattributeIncomingRecord]'s mirror math recomputes the
        // whole-wallet net either way, and a row whose stored net already
        // matches produces an EQUAL record — no persist, no log, no churn —
        // so flagging every spent-evidenced Standard row is idempotent.
        val flagged = rows.filter {
            (
                (
                    it.record.direction == L1TxUiDirection.INCOMING ||
                        it.record.direction == L1TxUiDirection.OUTGOING
                    ) &&
                    it.typeKind == TX_TYPE_KIND_STANDARD &&
                    it.spentOwnedDuffs + (pendingOf(it)?.duffs ?: 0L) > 0L
                ) ||
                // The known-bad AssetLock shape (dashpay/platform#4412): a credit
                // purchase persisted INTERNAL/net-0 because its value-bearing
                // OP_RETURN burn has no address and everything address-bearing is
                // change. The mirror math corrects it to OUTGOING/−(burn+fee)
                // (the burn is absent from the mirror, so `internal` can't
                // trigger), making the spend visible to EVERY consumer — UI,
                // CSV, balance reconciliation — from the one store row. Gated
                // narrowly on the exact defective shape so a store-side rust fix
                // (non-zero persisted net) makes this arm inert.
                (
                    it.typeKind == TX_TYPE_KIND_ASSET_LOCK &&
                        it.record.direction == L1TxUiDirection.INTERNAL &&
                        it.record.netAmountDuffs == 0L &&
                        it.spentOwnedDuffs > 0L
                    ) ||
                // Rows a replayed block re-recorded with its change alone
                // (D-SDK-06): a rescan resumed after a process death records
                // a spend whose coin was funded below the rescan as an
                // incoming payment of its change, because the engine reloaded
                // without that coin. An incoming tx never spends our coins,
                // and an internal move never gains value (nor breaks even:
                // it pays a fee), so a correct row never matches these. A
                // Standard INTERNAL row a recompute from only some of its
                // inputs' spent marks left at net 0 stays flagged, so it is
                // recomputed again once the rest land. An AssetLock, and a
                // Standard INTERNAL row whose recompute is negative, are only
                // corrected once every input is marked (see the loop below).
                (
                    it.typeKind == TX_TYPE_KIND_ASSET_LOCK &&
                        it.record.direction == L1TxUiDirection.INCOMING &&
                        it.spentOwnedDuffs > 0L
                    ) ||
                (
                    it.typeKind == TX_TYPE_KIND_STANDARD &&
                        it.record.direction == L1TxUiDirection.INTERNAL &&
                        it.record.netAmountDuffs >= 0L &&
                        it.spentOwnedDuffs > 0L
                    ) ||
                // CoinJoin rounds persisted "income-only" (rust-dashcore#979
                // shape — see [recomputeCoinJoinRecordNet]). Flagged on the
                // STRUCTURAL condition (kind + direction + confirmed spent
                // evidence), never on the stored value, so a row recomputed
                // from partial mid-sync evidence is simply recomputed again on
                // every later pass until the mirror's spent marks are complete;
                // a correct row costs only its share of the funded aggregate.
                it.isCoinJoinNetCandidate()
        }
        if (flagged.isEmpty()) return rows.map { it.record }

        // Funded sums AND mirror-completeness evidence come from ONE read per
        // chunk: the same rows, the same snapshot. As two statements they
        // left a window — a change row landing between the SUM and the
        // completeness probe made the probe approve a mirror the sum never
        // saw, and the guard below then passed exactly the born-wrong net it
        // exists to stop (review on #1559). Foreign rows count as mirrored:
        // the store mirrors contact-chain outputs into txos too, so their
        // presence is part of the completeness evidence.
        val fundedOwned = HashMap<String, Long>()
        val fundedForeign = HashMap<String, Long>()
        val mirroredVouts = HashMap<String, MutableSet<Int>>()
        for (chunk in flagged.chunked(TXID_IN_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Any?>(1 + chunk.size)
            args.add(walletId)
            chunk.forEach { args.add(it.wireTxid) }
            rawQuery(
                "SELECT t.txid, t.vout, t.amount, " +
                    "CASE WHEN ${txoIsForeignSql("t")} THEN 1 ELSE 0 END " +
                    "FROM txos t WHERE t.walletId = ? AND t.txid IN ($placeholders)",
                args.toTypedArray()
            ) { c ->
                while (c.moveToNext()) {
                    val hex = displayHexOf(c.getBlob(0))
                    val amount = c.getLong(2)
                    if (c.getInt(3) == 1) {
                        fundedForeign[hex] = (fundedForeign[hex] ?: 0L) + amount
                    } else {
                        fundedOwned[hex] = (fundedOwned[hex] ?: 0L) + amount
                    }
                    mirroredVouts.getOrPut(hex) { HashSet() } += c.getInt(1)
                }
            }
        }

        // Payload facts only for flagged rows whose recomputed net is
        // NEGATIVE: [reattributeIncomingRecord]'s net>=0 branch (a co-funded
        // receive — direction stands, only the net is corrected) never
        // consults the payload, and those rows stay flagged forever (their
        // stored direction legitimately remains INCOMING), so fetching +
        // dashj-parsing their payloads every pass was pure waste.
        val needsFacts = flagged.filter {
            if (it.isCoinJoinNetCandidate()) {
                // A CoinJoin row consults the payload ONLY for the
                // mirror-completeness guard, so only when a correction is
                // actually pending — the recompute is LOWER than the stored
                // net ([recomputeCoinJoinRecordNet] never raises one): a
                // correct store, and a #979 store whose spent marks still
                // lag, do no payload work. Confirmed evidence only — pending
                // reservations are never used for CoinJoin rows.
                return@filter (fundedOwned[it.record.txidHex] ?: 0L) - it.spentOwnedDuffs <
                    it.record.netAmountDuffs
            }
            val recomputed = (fundedOwned[it.record.txidHex] ?: 0L) -
                (it.spentOwnedDuffs + (pendingOf(it)?.duffs ?: 0L))
            recomputed < 0L &&
                // An OUTGOING row whose stored net already equals the mirror
                // recompute is CORRECT: no correction will be produced, so
                // fetching + dashj-parsing its payload every pass would be
                // pure waste — and would violate the durability rule that a
                // corrected store does no further reattribution work.
                (
                    it.record.direction != L1TxUiDirection.OUTGOING ||
                        it.record.netAmountDuffs != recomputed
                    )
        }
        val facts = HashMap<String, TxPayloadFacts>()
        for (chunk in needsFacts.chunked(TXID_IN_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            rawQuery(
                "SELECT txid, transactionData FROM transactions WHERE txid IN ($placeholders)",
                chunk.map<RecordRow, Any?> { it.wireTxid }.toTypedArray()
            ) { c ->
                while (c.moveToNext()) {
                    if (c.isNull(1)) continue
                    payloadFacts(c.getBlob(1))?.let { facts[displayHexOf(c.getBlob(0))] = it }
                }
            }
        }

        // Mirror-completeness probes for the payload-informed subset: which
        // of the payload output addresses the wallet tracks, and which vouts
        // the mirror actually holds rows for. Two bounded chunked queries,
        // paid only when a correction is pending at all.
        val knownAddressCandidates = HashSet<String>()
        for (row in needsFacts) {
            facts[row.record.txidHex]?.outputAddresses?.forEach { if (it != null) knownAddressCandidates += it }
        }
        // Scoped to THIS wallet, excluding DIP-15 external accounts — see
        // [knownWalletAddressesAmong]'s KDoc for why both matter.
        val knownWalletAddresses = knownWalletAddressesAmong(db, walletId, knownAddressCandidates, onQuery)
        // mirroredVouts was filled above, from the SAME read as the funded sums.

        val needsFactsHexes = needsFacts.mapTo(HashSet()) { it.record.txidHex }
        val correctedByHex = HashMap<String, L1TxUiRecord>(flagged.size)
        val toPersist = ArrayList<Pair<RecordRow, L1TxUiRecord>>()
        for (row in flagged) {
            val hex = row.record.txidHex
            val coinJoin = row.isCoinJoinNetCandidate()
            // A CoinJoin row whose recompute is not LOWER than its stored net
            // (already correct, or a refused raise) is served as stored:
            // nothing persisted, nothing logged.
            if (coinJoin && hex !in needsFactsHexes) continue
            // Likewise a Standard OUTGOING row is corrected only toward a
            // negative net that differs from the stored one (needsFacts). A
            // recompute that is not negative comes from spent marks that
            // have not all landed (a send never gains value), and applying
            // it would store a positive OUTGOING net that the missing-facts
            // deferral below would then keep from being repaired.
            if (row.typeKind == TX_TYPE_KIND_STANDARD &&
                row.record.direction == L1TxUiDirection.OUTGOING &&
                hex !in needsFactsHexes
            ) {
                continue
            }
            val fact = facts[hex]
            if (coinJoin && fact == null) {
                // No payload facts → the completeness guard cannot run, and a
                // CoinJoin recompute is only trusted behind it (a dropped
                // output row would stamp a born-wrong net). Serve the stored
                // record and retry next pass.
                if (reattributionDeferredLogged.add(hex)) {
                    log.info(
                        "CoinJoin net recompute of {} deferred: no payload facts to verify the TXO " +
                            "mirror is complete; serving the stored record",
                        hex
                    )
                }
                continue
            }
            if (row.typeKind == TX_TYPE_KIND_ASSET_LOCK &&
                (fact == null || row.spentOwnedCount < fact.inputCount)
            ) {
                // An AssetLock corrected to OUTGOING is never flagged again,
                // so it is corrected only from complete evidence. Without
                // payload facts the completeness guard cannot run (a missing
                // change row would stamp −(all inputs)); none are fetched
                // while the recompute is not negative, which an asset lock's
                // never is once complete. The wallet funds every input of its
                // own asset lock, so fewer confirmed spent marks than inputs
                // means some have not landed yet, and the net would be short
                // of them. Serve the stored record and retry next pass.
                if (reattributionDeferredLogged.add(hex)) {
                    log.info(
                        "AssetLock reattribution of {} deferred: {}; serving the stored record",
                        hex,
                        when {
                            fact != null -> "${row.spentOwnedCount} of ${fact.inputCount} input(s) marked spent"
                            hex in needsFactsHexes -> "no payload facts to verify the TXO mirror is complete"
                            else -> "the mirror recompute is not negative, so its spent marks are incomplete"
                        }
                    )
                }
                continue
            }
            if (row.typeKind == TX_TYPE_KIND_STANDARD &&
                row.record.direction == L1TxUiDirection.INTERNAL &&
                (fundedOwned[hex] ?: 0L) - row.spentOwnedDuffs < 0L &&
                (fact == null || row.spentOwnedCount < fact.inputCount)
            ) {
                // A Standard INTERNAL row corrected to a negative net is never
                // flagged again, so, like an AssetLock, it is corrected only
                // from complete evidence. Without payload facts neither the
                // completeness guard nor the INTERNAL check can run, and the
                // row would be stored as OUTGOING for good. An internal move
                // spends only the wallet's own coins, so fewer confirmed spent
                // marks than inputs means the net would be short of the rest.
                // A recompute that is not negative is still applied: the row
                // stays flagged. Serve the stored record and retry next pass.
                if (reattributionDeferredLogged.add(hex)) {
                    log.info(
                        "INTERNAL reattribution of {} deferred: {}; serving the stored record",
                        hex,
                        if (fact != null) {
                            "${row.spentOwnedCount} of ${fact.inputCount} input(s) marked spent"
                        } else {
                            "no payload facts to verify the TXO mirror is complete"
                        }
                    )
                }
                continue
            }
            if (row.typeKind == TX_TYPE_KIND_STANDARD &&
                row.record.direction == L1TxUiDirection.OUTGOING &&
                fact == null
            ) {
                // A Standard OUTGOING row is already sign-correct, so a
                // pending correction only moves its net, and a corrected row
                // whose net matches the mirror is never fetched again.
                // Without payload facts the completeness guard cannot run: a
                // change row the mirror dropped or has not written yet would
                // turn a small payment into −(every input it spent), served
                // and stored for good. Serve the stored record and retry
                // next pass, once the payload is there to verify the mirror.
                if (reattributionDeferredLogged.add(hex)) {
                    log.info(
                        "OUTGOING net recompute of {} deferred: no payload facts to verify the TXO " +
                            "mirror is complete; serving the stored record",
                        hex
                    )
                }
                continue
            }
            val unmirroredVout = if (fact == null) {
                null
            } else {
                firstUnmirroredKnownOutput(fact, knownWalletAddresses, mirroredVouts[hex] ?: emptySet())
            }
            if (unmirroredVout != null) {
                // The mirror is missing rows for this tx — any net summed
                // from it would be born wrong (the 2026-08-19 shape). Serve
                // the stored record, write nothing, retry next pass.
                if (reattributionDeferredLogged.add(hex)) {
                    log.info(
                        "reattribution of {} deferred: output {} pays wallet-tracked address {} " +
                            "but has no txos row — the TXO mirror is incomplete for this tx, so a " +
                            "recomputed net would be wrong; serving the stored record and retrying " +
                            "once the mirror rows land",
                        hex, unmirroredVout, fact?.outputAddresses?.getOrNull(unmirroredVout).orEmpty()
                    )
                }
                continue
            }
            if (coinJoin) {
                // NET-ONLY correction from CONFIRMED evidence (direction and
                // fee stand). Persisted with the compare-and-set against the
                // row's CURRENT stored values, so a later pass with more
                // complete spent marks moves it again from wherever it is.
                val corrected = recomputeCoinJoinRecordNet(
                    record = row.record,
                    spentOwnedDuffs = row.spentOwnedDuffs,
                    fundedOwnedDuffs = fundedOwned[hex] ?: 0L
                )
                if (corrected != row.record) {
                    correctedByHex[hex] = corrected
                    toPersist += row to corrected
                    if (reattributionLogged.add(hex)) {
                        log.info(
                            "stored SDK CoinJoin record for {} net corrected {} → {} duffs " +
                                "(fundedOwned={}, spentOwned={} over {} input(s))",
                            hex, row.record.netAmountDuffs, corrected.netAmountDuffs,
                            fundedOwned[hex] ?: 0L, row.spentOwnedDuffs, row.spentOwnedCount
                        )
                    }
                }
                continue
            }
            val pend = pendingOf(row)
            // DISPLAY shape: confirmed spent marks PLUS in-flight reservations,
            // so the correction lands at broadcast, not at confirmation.
            val corrected = reattributeIncomingRecord(
                record = row.record,
                spentOwnedCount = row.spentOwnedCount + (pend?.count ?: 0),
                spentOwnedDuffs = row.spentOwnedDuffs + (pend?.duffs ?: 0L),
                fundedOwnedDuffs = fundedOwned[hex] ?: 0L,
                fundedForeignDuffs = fundedForeign[hex] ?: 0L,
                payload = facts[hex]
            )
            correctedByHex[hex] = corrected
            // PERSISTED shape: CONFIRMED evidence only. A reservation is an
            // in-flight claim a re-org/drop can void, so a pending-derived
            // correction is served from memory each pass and never written
            // back — the store is only rewritten once the real spent marks
            // prove the same thing (the exact pre-existing durable rule).
            //
            // Nor is a negative correction the completeness guard could not
            // verify (no payload facts): a stored Standard INCOMING row served
            // as OUTGOING from a mirror missing its change row would be stored
            // as −(every input), and the OUTGOING deferral above would then
            // keep it. Left INCOMING it stays flagged, so it is served from
            // the current mirror on every pass and heals once the row lands.
            val verifiable = fact != null || hex !in needsFactsHexes
            val persistCorrected = if (row.spentOwnedDuffs > 0L && verifiable) {
                reattributeIncomingRecord(
                    record = row.record,
                    spentOwnedCount = row.spentOwnedCount,
                    spentOwnedDuffs = row.spentOwnedDuffs,
                    fundedOwnedDuffs = fundedOwned[hex] ?: 0L,
                    fundedForeignDuffs = fundedForeign[hex] ?: 0L,
                    payload = facts[hex]
                )
            } else {
                row.record
            }
            if (persistCorrected != row.record) toPersist += row to persistCorrected
            if (corrected.direction != row.record.direction &&
                reattributionLogged.add(hex)
            ) {
                log.info(
                    "stored SDK record for {} reattributed {} → {} (stored net {} → {} duffs; " +
                        "spentOwned={} over {} input(s), pendingReserved={} over {} input(s), " +
                        "fundedOwned={}, fundedForeign={})",
                    hex, row.record.direction, corrected.direction,
                    row.record.netAmountDuffs, corrected.netAmountDuffs,
                    row.spentOwnedDuffs, row.spentOwnedCount,
                    pend?.duffs ?: 0L, pend?.count ?: 0,
                    fundedOwned[hex] ?: 0L, fundedForeign[hex] ?: 0L
                )
            }
        }
        persistCorrections(toPersist)
        return rows.map { correctedByHex[it.record.txidHex] ?: it.record }
    }

    /** The SDK `transactions.direction` column code for [d] — the 0..3 convention [l1TxUiRecord] reads. */
    private fun directionCode(d: L1TxUiDirection): Int = when (d) {
        L1TxUiDirection.INCOMING -> 0
        L1TxUiDirection.OUTGOING -> 1
        L1TxUiDirection.INTERNAL -> 2
        L1TxUiDirection.COINJOIN -> 3
    }

    /**
     * Write computed corrections back to the rows they were read from
     * ([sourceTable]) — the durable stop for the every-launch reattribution churn (see
     * [reattributed]'s KDoc). Compare-and-set on the OLD (direction, net):
     * a row the engine concurrently rewrote no longer matches and is left
     * alone (the next pass re-evaluates the fresh shape). One transaction
     * per batch; a failed write only costs re-correcting in memory next
     * pass — the read path never depends on the write having landed.
     * Precedent for app-side raw writes to this store:
     * [L1ShadowSource.clearSdkL1Rows]'s reset deletes.
     *
     * A committed write that changed at least one stored net is reported to
     * [onStoredNetsRepaired]: the parity breakdown read the old value, so its
     * findings no longer describe the store. A row the compare-and-set missed,
     * or a correction that left the net as it was, does not count.
     */
    private fun persistCorrections(corrections: List<Pair<RecordRow, L1TxUiRecord>>) {
        if (corrections.isEmpty()) return
        val netsChanged = try {
            val writable = db.openHelper.writableDatabase
            var changed = 0
            writable.beginTransaction()
            try {
                for ((fromAccounting, batch) in corrections.groupBy { it.first.fromAccounting }) {
                    val sql = "UPDATE ${sourceTable(fromAccounting)} SET direction = ?, netAmount = ?, fee = ? " +
                        "WHERE txid = ? AND direction = ? AND netAmount = ?" + sourceWalletSql(fromAccounting)
                    // One compiled statement, rebound per row: execSQL reports no
                    // row count, and only a row that matched tells whether a net moved.
                    writable.compileStatement(sql).use { update ->
                        for ((row, corrected) in batch) {
                            onQuery?.invoke(sql)
                            update.clearBindings()
                            update.bindLong(1, directionCode(corrected.direction).toLong())
                            update.bindLong(2, corrected.netAmountDuffs)
                            val fee = corrected.feeDuffs
                            if (fee == null) update.bindNull(3) else update.bindLong(3, fee)
                            update.bindBlob(4, row.wireTxid)
                            update.bindLong(5, directionCode(row.record.direction).toLong())
                            update.bindLong(6, row.record.netAmountDuffs)
                            if (fromAccounting) update.bindBlob(7, walletId)
                            if (update.executeUpdateDelete() > 0 &&
                                corrected.netAmountDuffs != row.record.netAmountDuffs
                            ) {
                                changed++
                            }
                        }
                    }
                }
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
            log.info(
                "persisted {} reattribution correction(s) into the SDK store ({} stored net(s) " +
                    "changed) — these records are attributed durably and will not be re-processed",
                corrections.size, changed
            )
            changed
        } catch (t: Throwable) {
            log.warn(
                "failed to persist reattribution corrections; the corrected shapes still " +
                    "served from memory, re-corrected next pass",
                t
            )
            return
        }
        // Outside the try: a failing listener must not read as a failed write.
        // The parity signal goes first, so a failing display listener cannot
        // leave stale findings standing.
        if (netsChanged > 0) onStoredNetsRepaired(netsChanged)
        onCorrectionsPersisted?.invoke(corrections.mapTo(HashSet()) { it.first.record.txidHex })
    }

    /**
     * Which of [txidWireByHex]'s txids fund or spend a wallet-OWNED TXO —
     * chunked membership probe (foreign rows grant no membership, matching
     * [queryTxoPage]'s ref rule). A tx whose only trace is a `pending_inputs`
     * RESERVATION of an owned TXO is a member too: a just-broadcast
     * change-less send (max-send/drain) creates no owned TXO row and its
     * spent marks only land at confirmation, so without the reservation
     * probe the tx would be invisible to the store walk until its block —
     * the same lingering-spend window [pendingSpentAggregates] closes.
     */
    private fun walletRelevantSubset(txidWireByHex: Map<String, ByteArray>): Set<String> {
        if (txidWireByHex.isEmpty()) return emptySet()
        val relevant = HashSet<String>()
        for (chunk in txidWireByHex.entries.chunked(TXID_IN_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = ArrayList<Any?>(1 + chunk.size)
            args.add(walletId)
            chunk.forEach { args.add(it.value) }
            rawQuery(
                "SELECT DISTINCT t.txid FROM txos t WHERE t.walletId = ? AND t.txid IN ($placeholders) " +
                    "AND NOT (${txoIsForeignSql("t")})",
                args.toTypedArray()
            ) { c -> while (c.moveToNext()) if (!c.isNull(0)) relevant += displayHexOf(c.getBlob(0)) }
            rawQuery(
                "SELECT DISTINCT t.spendingTxid FROM txos t WHERE t.walletId = ? " +
                    "AND t.spendingTxid IN ($placeholders) AND NOT (${txoIsForeignSql("t")})",
                args.toTypedArray()
            ) { c -> while (c.moveToNext()) if (!c.isNull(0)) relevant += displayHexOf(c.getBlob(0)) }
            rawQuery(
                "SELECT DISTINCT pi.spendingTxid FROM pending_inputs pi " +
                    "JOIN txos t ON t.outpoint = pi.outpoint " +
                    "WHERE pi.walletId = ? AND pi.spendingTxid IN ($placeholders) " +
                    "AND t.walletId = pi.walletId AND NOT (${txoIsForeignSql("t")})",
                args.toTypedArray()
            ) { c -> while (c.moveToNext()) if (!c.isNull(0)) relevant += displayHexOf(c.getBlob(0)) }
        }
        return relevant
    }

    // ── The recent tail ───────────────────────────────────────────────

    /**
     * Fresh records of the RECENTLY-TOUCHED wallet transactions: the newest
     * TXO rows' funded txids plus the newest spend marks' spender txids
     * (each side over-sampled 4× before dedup — a CoinJoin transaction
     * creates many TXO rows per txid — then capped at [tailRows] txids).
     * Bounded: at most `8 × tailRows` index-ordered rows scanned, at most
     * `2 × tailRows` transaction rows fetched.
     */
    suspend fun tailRecords(): List<L1TxUiRecord> = withContext(Dispatchers.IO) { tailRecordsBlocking() }

    private fun tailRecordsBlocking(): List<L1TxUiRecord> {
        val wire = LinkedHashMap<String, ByteArray>()
        val overSample = tailRows * 4
        rawQuery(
            "SELECT t.txid FROM txos t WHERE t.walletId = ? AND t.txid IS NOT NULL " +
                "AND NOT (${txoIsForeignSql("t")}) ORDER BY t.rowid DESC LIMIT $overSample",
            arrayOf(walletId)
        ) { c ->
            while (c.moveToNext() && wire.size < tailRows) {
                val txid = c.getBlob(0)
                wire.putIfAbsent(wireHexOf(txid), txid)
            }
        }
        val fundedCap = wire.size + tailRows
        rawQuery(
            "SELECT t.spendingTxid FROM txos t WHERE t.walletId = ? AND t.spendingTxid IS NOT NULL " +
                "AND NOT (${txoIsForeignSql("t")}) ORDER BY t.rowid DESC LIMIT $overSample",
            arrayOf(walletId)
        ) { c ->
            while (c.moveToNext() && wire.size < fundedCap) {
                val txid = c.getBlob(0)
                wire.putIfAbsent(wireHexOf(txid), txid)
            }
        }
        // Newest RESERVING spenders (`pending_inputs`) — the recently-touched
        // set must include an in-flight change-less send, whose only store
        // trace pre-confirm is its reservation (no owned TXO row, no spent
        // marks). Keeps the pending-corrected record re-emitted while status
        // still moves, exactly like the confirmed spenders above. A wallet's
        // reservations are its OWN spends by construction, so no ownership
        // filter is needed beyond the wallet scope.
        val pendingCap = wire.size + tailRows
        rawQuery(
            "SELECT pi.spendingTxid FROM pending_inputs pi WHERE pi.walletId = ? " +
                "ORDER BY pi.id DESC LIMIT $overSample",
            arrayOf(walletId)
        ) { c ->
            while (c.moveToNext() && wire.size < pendingCap) {
                val txid = c.getBlob(0)
                wire.putIfAbsent(wireHexOf(txid), txid)
            }
        }
        return if (wire.isEmpty()) emptyList() else queryTxRecords(wire.values)
    }

    // ── Incremental drain ─────────────────────────────────────────────

    /**
     * ONE bounded incremental pass:
     * 1. [fingerprint] — unchanged store returns false after exactly the
     *    fingerprint queries (the O(1)-class skip);
     * 2. new `txos` rows past the watermark, keyset-paged → the records of
     *    the txids they fund/spend;
     * 3. new `transactions` rows past the watermark, keyset-paged and
     *    membership-filtered — catches a send that only SPENDS existing
     *    TXOs (no change output ⇒ no new TXO row);
     * 4. one bounded recent-tail re-read — catches context/lock flips
     *    (mempool→islock→block→chainlock) on already-emitted rows.
     *
     * Per-pass bound: `newRows + 2×tailRows` records across pages of at
     * most `2×pageTxoRows` records each, throttled [pageThrottleMs] apart.
     *
     * @return true when a change was detected and drained.
     */
    suspend fun drainChanges(onPage: suspend (List<L1TxUiRecord>) -> Unit): Boolean {
        val fp = withContext(Dispatchers.IO) { fingerprint() }
        if (fp == lastFingerprint) return false

        // New TXO rows → the txids they introduce.
        while (true) {
            val page = withContext(Dispatchers.IO) { queryTxoPage(txoWatermark) }
            if (page.rows == 0) break
            txoWatermark = page.maxRowid
            if (page.fundedOrSpentWire.isNotEmpty()) {
                val records = withContext(Dispatchers.IO) { queryTxRecords(page.fundedOrSpentWire.values) }
                if (records.isNotEmpty()) onPage(records)
            }
            if (page.rows < pageTxoRows) break
            delay(pageThrottleMs)
        }

        // New transaction rows (membership-filtered, then reattributed —
        // only the wallet-relevant subset pays the reattribution probes).
        while (true) {
            val page = withContext(Dispatchers.IO) { queryTxPage(txWatermark) }
            if (page.rowCount == 0) break
            txWatermark = page.maxRowid
            val relevant = withContext(Dispatchers.IO) { walletRelevantSubset(page.txidWireByHex) }
            if (relevant.isNotEmpty()) {
                val rows = page.rows.filter { it.record.txidHex in relevant }
                onPage(withContext(Dispatchers.IO) { reattributed(rows) })
            }
            if (page.rowCount < pageTxoRows) break
            delay(pageThrottleMs)
        }

        // Recent-tail refresh: context flips on already-known recent rows.
        val tail = withContext(Dispatchers.IO) { tailRecordsBlocking() }
        if (tail.isNotEmpty()) onPage(tail)

        lastFingerprint = fp
        return true
    }

    // ── Full paged reconcile ──────────────────────────────────────────

    /**
     * The FULL wallet walk as a sequence of bounded pages — the periodic
     * (60s-ticker) convergence reconcile. Never materializes the table:
     * each iteration reads one keyset page of TXO refs (≤ [pageTxoRows]
     * rows), fetches those txids' transaction rows (≤ `2×pageTxoRows`),
     * hands them to [onPage], then yields for [pageThrottleMs]. A bounded
     * recency LRU dedups txids that fund many TXO rows (CoinJoin
     * denominations) so most txids are emitted once per walk; a re-emission
     * past the LRU horizon is safe — every consumer pass is idempotent.
     */
    suspend fun walkAll(onPage: suspend (List<L1TxUiRecord>) -> Unit) {
        var watermark = 0L
        val seen = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
                size > WALK_DEDUP_LRU_MAX
        }
        while (true) {
            val page = withContext(Dispatchers.IO) { queryTxoPage(watermark) }
            if (page.rows == 0) break
            watermark = page.maxRowid
            val fresh = page.fundedOrSpentWire.filterKeys { seen.put(it, true) == null }
            if (fresh.isNotEmpty()) {
                val records = withContext(Dispatchers.IO) { queryTxRecords(fresh.values) }
                if (records.isNotEmpty()) onPage(records)
            }
            if (page.rows < pageTxoRows) break
            delay(pageThrottleMs)
        }
    }

    // ── Synchronous point/enumeration reads (seam lazy views) ─────────

    /**
     * Fresh SERVED records (reattributed — the same shapes every other read
     * here serves) for [displayHexes], WITHOUT the membership probe: the
     * caller already knows these txids belong to the wallet (the per-day
     * "Mixing" group re-sum reads its `tx_group_cache` members). A txid the
     * store does not hold is simply absent from the result. Chunked IN reads,
     * no payload column; bounded by the caller's batch size.
     */
    fun recordsFor(displayHexes: Collection<String>): List<L1TxUiRecord> {
        val wire = displayHexes.mapNotNull { hexToBytesOrNull(it.lowercase())?.reversedArray() }
        return if (wire.isEmpty()) emptyList() else queryTxRecords(wire)
    }

    /**
     * Point lookup of ONE wallet-relevant record — fresh from the store,
     * three indexed queries, zero retained state. Null when the tx is
     * unknown to the store or not wallet-relevant (parity with the old
     * materialized snapshot map, which only held wallet-relevant rows).
     */
    fun recordFor(displayHex: String): L1TxUiRecord? {
        val wire = hexToBytesOrNull(displayHex.lowercase())?.reversedArray() ?: return null
        val relevant = rawQuery(
            "SELECT EXISTS(SELECT 1 FROM txos t WHERE t.walletId = ? AND t.txid = ? " +
                "AND NOT (${txoIsForeignSql("t")})) " +
                "OR EXISTS(SELECT 1 FROM txos t2 WHERE t2.walletId = ? AND t2.spendingTxid = ? " +
                "AND NOT (${txoIsForeignSql("t2")})) " +
                // A pending_inputs RESERVATION of an owned TXO grants membership
                // too — pre-confirm a change-less send has no other trace (see
                // walletRelevantSubset).
                "OR EXISTS(SELECT 1 FROM pending_inputs pi JOIN txos t3 ON t3.outpoint = pi.outpoint " +
                "WHERE pi.walletId = ? AND pi.spendingTxid = ? " +
                "AND t3.walletId = pi.walletId AND NOT (${txoIsForeignSql("t3")}))",
            arrayOf(walletId, wire, walletId, wire, walletId, wire)
        ) { c -> c.moveToFirst() && c.getLong(0) != 0L }
        if (!relevant) return null
        val row = rawQuery(
            "SELECT ${recordColumnsSql()} FROM ${recordTablesSql()} WHERE tx.txid = ? LIMIT 1",
            arrayOf(walletId, walletId, walletId, wire)
        ) { c ->
            if (!c.moveToFirst()) return@rawQuery null
            recordRowFrom(c, startCol = 0)
        } ?: return null
        return reattributed(listOf(row)).single()
    }

    /**
     * Batch [recordFor]: the wallet-relevant records among [displayHexes], keyed
     * by lowercase display hex, with the same membership rule and corrections.
     *
     * Named for the keying, not just pluralised, because `recordsFor` is taken
     * by the group re-sum's unkeyed read, which deliberately SKIPS the
     * membership probe (its caller already knows the txids are the wallet's).
     * The two differ only in return type, which Kotlin cannot overload on, and
     * the difference that matters is not the return type but whether
     * membership is checked.
     * One reattribution pass for the whole set, so the wallet-wide
     * [pendingSpentAggregates] read runs once per call instead of once per txid
     * as N [recordFor] calls would. For bulk callers such as the metadata import
     * of a platform sync. Chunked like every `txid IN (…)` read.
     */
    fun recordsByHex(displayHexes: Collection<String>): Map<String, L1TxUiRecord> {
        val wireByHex = LinkedHashMap<String, ByteArray>()
        for (hex in displayHexes) {
            val lower = hex.lowercase()
            hexToBytesOrNull(lower)?.reversedArray()?.let { wireByHex[lower] = it }
        }
        val relevant = walletRelevantSubset(wireByHex)
        if (relevant.isEmpty()) return emptyMap()
        return queryTxRecords(relevant.mapNotNull { wireByHex[it] }).associateBy { it.txidHex }
    }

    /**
     * Whether the wallet owns output `displayHex:vout` — one indexed EXISTS.
     * A watch-only contact-payment output ([txoIsForeignSql]) is NOT mine:
     * dashj's `isMine` (the seam contract) means spendable-by-this-wallet,
     * and the contact's money never is.
     */
    fun isMineOutpoint(displayHex: String, vout: Int): Boolean {
        val wire = hexToBytesOrNull(displayHex.lowercase())?.reversedArray() ?: return false
        return rawQuery(
            "SELECT EXISTS(SELECT 1 FROM txos t WHERE t.walletId = ? AND t.txid = ? AND t.vout = ? " +
                "AND NOT (${txoIsForeignSql("t")}))",
            arrayOf(walletId, wire, vout)
        ) { c -> c.moveToFirst() && c.getLong(0) != 0L }
    }

    /** Display txid hex of the tx spending output `displayHex:vout`, or null — one indexed lookup. */
    fun spenderOf(displayHex: String, vout: Int): String? {
        val wire = hexToBytesOrNull(displayHex.lowercase())?.reversedArray() ?: return null
        return rawQuery(
            "SELECT spendingTxid FROM txos WHERE walletId = ? AND txid = ? AND vout = ? " +
                "AND spendingTxid IS NOT NULL LIMIT 1",
            arrayOf(walletId, wire, vout)
        ) { c -> if (c.moveToFirst() && !c.isNull(0)) displayHexOf(c.getBlob(0)) else null }
    }

    /**
     * ON-DEMAND full enumeration of the wallet-relevant records, for the
     * seam's rare `values`/`keys`/`getTransactions()` reads. Still paged at
     * the query level (bounded windows, never a whole-table cursor read)
     * and TRANSIENT — the list lives only as long as the caller's call, and
     * nothing on the 1 Hz pipeline path ever invokes it. Synchronous
     * because the `Map` facade it backs is synchronous; callers are
     * background-thread integrations.
     */
    fun allRecordsNow(): List<L1TxUiRecord> {
        var watermark = 0L
        val seen = HashSet<String>()
        val out = ArrayList<L1TxUiRecord>()
        while (true) {
            val page = queryTxoPage(watermark)
            if (page.rows == 0) break
            watermark = page.maxRowid
            val fresh = page.fundedOrSpentWire.filterKeys { seen.add(it) }
            if (fresh.isNotEmpty()) out += queryTxRecords(fresh.values)
            if (page.rows < pageTxoRows) break
        }
        out.sortByDescending { it.timestampMs }
        return out
    }

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(SdkTxStoreWalker::class.java)

        /**
         * Direction-changing reattributions already logged, process-wide
         * (walker instances are transient — one per walk/flow — so a
         * per-instance set would re-log every txid once a minute forever).
         * Bounded; an evicted txid merely re-logs, it never re-corrupts.
         */
        private val reattributionLogged: MutableSet<String> =
            java.util.Collections.synchronizedSet(
                java.util.Collections.newSetFromMap(
                    object : LinkedHashMap<String, Boolean>() {
                        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
                            size > 1_024
                    }
                )
            )

        /**
         * Incomplete-mirror deferrals already logged, process-wide — same
         * rationale and bound as [reattributionLogged]: the deferral repeats
         * every pass until the mirror rows land, and one line per txid is
         * all a log reader needs.
         */
        private val reattributionDeferredLogged: MutableSet<String> =
            java.util.Collections.synchronizedSet(
                java.util.Collections.newSetFromMap(
                    object : LinkedHashMap<String, Boolean>() {
                        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
                            size > 1_024
                    }
                )
            )

        /** TXO rows per keyset page — the bounded window every walk reads at a time. */
        const val PAGE_TXO_ROWS = 1_000

        /** Recent-tail txids re-read per incremental pass (per side, funded + spenders). */
        const val RECENT_TAIL_ROWS = 256

        /** Newest rows covered by each of the fingerprint's two tail sums. */
        const val FINGERPRINT_CONTEXT_TAIL = 512

        /** Suspension between pages — keeps a full walk from saturating a core. */
        const val PAGE_THROTTLE_MS = 100L

        /** Wallet-id arguments [recordColumnsSql] and [recordTablesSql] bind together. */
        private const val RECORD_WALLET_BINDS = 3

        /** Chunk size for raw `txid IN (…)` queries (SQLite's variable cap is 999). */
        const val TXID_IN_CHUNK = 500

        /** [walkAll]'s txid-dedup LRU — bounds memory; a past-horizon repeat is idempotent. */
        const val WALK_DEDUP_LRU_MAX = 8_192
    }
}
