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

import androidx.annotation.StringRes
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.transactions.TxInfoConverter
import de.schildbach.wallet_test.R
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.script.Script
import org.bitcoinj.script.ScriptException
import org.bitcoinj.script.ScriptPattern

// ── Shielded activity → Home history rows ─────────────────────────────
//
// Pure — host-testable. The Home history (Room `tx_display_cache`) shows L1
// rows and, since schema 23, one row per shielded-pool activity entry that
// has NO Core transaction of its own (a username paid from the pool, a
// shielded send, an unshield to a Platform address, …). The Home total is
// L1 + shielded, so each row's value is the entry's effect on that total.
//
// De-dup rule: kinds whose operation IS a wallet Core transaction already
// render as an L1 row, so they get no shielded row (two rows for one
// operation would double-count it).
// - ShieldFromAssetLock (1, Core asset lock → pool): the wallet broadcasts
//   the asset lock (stage a) BEFORE the Type 18 transition funds the pool,
//   so its L1 row always exists first — always skipped.
// - Withdrawal (5, pool → Core) to one of the wallet's OWN Core addresses:
//   the Core AssetUnlock payout can wait minutes in Platform's withdrawal
//   queue. Until the SDK holds the wallet's output paying that address
//   ([CounterpartyOwnership.OWN_PAID_ON_CORE]) the entry renders here as an
//   own "Unshielded" move; once it does, the L1 "Unshielded" row takes over
//   and this row is dropped on the next re-plan (the sync re-plans on L1
//   display writes too, so the overlap is at most one debounce window).
// - A withdrawal to a FOREIGN Core address never touches the wallet's L1, so
//   it renders here as a "Sent" row; one whose destination cannot be
//   resolved gets no row (a gap is better than a double count).
// Ids could not collide anyway: shielded ids carry the `shielded:` prefix,
// L1 ids are txid hex or group ids.
//
// Ownership ([CounterpartyOwnership], resolved app-side per entry against
// the SDK store) only matters for kinds whose counterparty may be someone
// else: Unshield (4, a Platform address), Withdrawal (5, a Core script) and
// IdentityTopUp (9, an identity). Shield (0), IdentityCreate (6) and
// ShieldFromIdentity (8) are own by construction — the wallet signed both
// ends (its own Platform addresses / the identity it creates / its own
// identity) — and Received (2) / Sent (3) are external by construction.
//
// Restored own shields ([ownShieldReceivedDuplicates]): a restored wallet has
// lost its live ShieldFromAssetLock (1) entries, and the SDK's scan deriver
// re-records each of those notes as a Received (2) — right next to the L1
// "Shielded" row of the same asset lock, a double count. Such a Received is
// dropped when its amount is EXACTLY the note value one of the wallet's own
// shield locks (funding type 5) credited; each lock accounts for at most one
// entry, and the live kind-1 entries still on file consume their locks first.
//
// ShieldedSpend (7) is re-read by its counterparty ([shieldedSpendTargetOf]):
// a Platform address → as an Unshield (4), a Core script → as a Withdrawal (5),
// an identity → an identity funding (6 when own, otherwise a send). It keeps
// the money rule: no recorded fee, no row. At the pinned SDK every kind-7 entry
// is counterparty-less (the live own-change spends and the restore deriver's
// residuals), so they all stay skipped.
//
// Unknown dates: entries whose SDK time is 0 (every scan-derived one) carry
// [unknownDateSortTime] — a negative sentinel ordered by chain position — so
// Room's `ORDER BY time DESC` puts them in a trailing "Date unknown" group
// ([isUnknownDateHistoryRow]) without a schema change.

/** Prefix of every shielded-activity row id in `tx_display_cache`. */
const val SHIELDED_HISTORY_ROW_PREFIX = "shielded:"

/** `shielded:<accountIndex>:<entryIdHex>` — the activity row's full key, never a txid. */
fun shieldedHistoryRowId(accountIndex: Int, entryIdHex: String): String =
    "$SHIELDED_HISTORY_ROW_PREFIX$accountIndex:${entryIdHex.lowercase()}"

/**
 * Whether a history row id names a shielded-activity row. Such ids must open
 * the Platform activity detail and must never reach `Sha256Hash.wrap`.
 */
fun isShieldedActivityRowId(rowId: String): Boolean = rowId.startsWith(SHIELDED_HISTORY_ROW_PREFIX)

/** The (accountIndex, entryIdHex) key of a shielded row id. */
data class ShieldedActivityRowKey(val accountIndex: Int, val entryIdHex: String)

private val ENTRY_ID_HEX = Regex("^[0-9a-f]{64}$")

/**
 * Parse a [shieldedHistoryRowId] back into its key, or null when [rowId] is
 * not a well-formed shielded row id (wrong prefix, non-numeric or negative
 * account, entry id not 64 lowercase hex chars).
 */
fun parseShieldedHistoryRowId(rowId: String): ShieldedActivityRowKey? {
    if (!isShieldedActivityRowId(rowId)) return null
    val parts = rowId.removePrefix(SHIELDED_HISTORY_ROW_PREFIX).split(':')
    if (parts.size != 2) return null
    val account = parts[0].takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null
    if (!ENTRY_ID_HEX.matches(parts[1])) return null
    return ShieldedActivityRowKey(account, parts[1])
}

/**
 * Whether an entry's counterparty belongs to the active wallet. [UNKNOWN]
 * (undecodable counterparty, no network parameters) is never treated as
 * either answer where the answer changes the row. A failed READ is not
 * UNKNOWN: it throws [ShieldedStoreReadException] so the caller retries
 * instead of acting on a guess.
 */
enum class CounterpartyOwnership {
    OWN,

    /**
     * Withdrawals only: an OWN Core address, and the SDK already holds the
     * wallet's output paying it — the L1 row renders the operation.
     */
    OWN_PAID_ON_CORE,
    EXTERNAL,
    UNKNOWN
}

/**
 * A read of the SDK store failed while resolving a counterparty: a transient
 * condition, never an answer. Carries no values (the cause may; log its class only).
 */
class ShieldedStoreReadException(cause: Throwable) : Exception("shielded store read failed", cause)

/** What has to be looked up to resolve one entry's [CounterpartyOwnership]. */
sealed class CounterpartyQuery {
    /** The kind's ownership is fixed (or irrelevant): no lookup. */
    object NotNeeded : CounterpartyQuery()

    /** The counterparty could not be decoded: the ownership is [CounterpartyOwnership.UNKNOWN]. */
    object Undecodable : CounterpartyQuery()

    /** A Core address (Base58, this network) — look it up in the SDK's `core_addresses`. */
    class CoreAddress(val address: String) : CounterpartyQuery() {
        override fun toString() = "CoreAddress(…)"
    }

    /** A Platform address hash (20 bytes) — look it up in the wallet's `platform_addresses`. */
    class PlatformAddressHash(val hash: ByteArray) : CounterpartyQuery() {
        override fun toString() = "PlatformAddressHash(…)"
    }

    /** An identity id (32 bytes) — look it up in `identities`. */
    class Identity(val identityId: ByteArray) : CounterpartyQuery() {
        override fun toString() = "Identity(…)"
    }
}

private const val HASH160_BYTES = 20
private const val IDENTITY_ID_BYTES = 32

/** Byte length of the minimal P2PKH template `76 a9 14 <20> 88 ac`. */
private const val P2PKH_SCRIPT_BYTES = 25

/**
 * Decode a Core output script to its Base58 address on [params]'s network (the
 * decoder [counterpartyQueryFor] is given in production): P2PKH (`76 a9 14 <20> 88 ac`) or P2SH
 * (`a9 14 <20> 87`) only, via [TxInfoConverter.standardAddressOf]; anything
 * else (including an unparseable script) is null. dashj's P2PKH pattern also
 * accepts a non-minimal push of the hash (`OP_PUSHDATA1 0x14 …`), so P2PKH is
 * held to the 25-byte template — exactly the scripts a Core output pays.
 */
internal fun decodeCoreScriptAddress(bytes: ByteArray, params: NetworkParameters): String? = try {
    val script = Script(bytes)
    if (ScriptPattern.isP2PKH(script) && bytes.size != P2PKH_SCRIPT_BYTES) {
        null
    } else {
        TxInfoConverter.standardAddressOf(script, params)
    }
} catch (e: ScriptException) {
    null
}

/**
 * The 20-byte hash of a serialized Platform address (`PlatformAddress::to_bytes`
 * in rs-dpp: one storage type byte — 0x00 P2PKH, 0x01 P2SH — then the hash),
 * or null for any other shape. Pure.
 */
internal fun platformAddressHashOf(counterparty: ByteArray): ByteArray? {
    if (counterparty.size != 1 + HASH160_BYTES) return null
    val type = counterparty[0].toInt() and 0xff
    if (type != 0x00 && type != 0x01) return null
    return counterparty.copyOfRange(1, 1 + HASH160_BYTES)
}

/**
 * What [entry] needs looked up to know whose its counterparty is. Pure given a
 * pure [coreScriptToAddress] (see [decodeCoreScriptAddress]; null = undecodable).
 */
internal fun counterpartyQueryFor(
    entry: ShieldedActivityEntry,
    coreScriptToAddress: (ByteArray) -> String?
): CounterpartyQuery =
    when (entry.kindTag) {
        ShieldedActivityKindTag.UNSHIELD -> platformAddressQuery(entry)
        ShieldedActivityKindTag.WITHDRAWAL -> coreAddressQuery(entry, coreScriptToAddress)
        ShieldedActivityKindTag.IDENTITY_TOP_UP -> identityQuery(entry)
        ShieldedActivityKindTag.SHIELDED_SPEND -> when (shieldedSpendTargetOf(entry)) {
            ShieldedSpendTarget.PLATFORM_ADDRESS -> platformAddressQuery(entry)
            ShieldedSpendTarget.CORE_SCRIPT -> coreAddressQuery(entry, coreScriptToAddress)
            ShieldedSpendTarget.IDENTITY -> identityQuery(entry)
            ShieldedSpendTarget.NONE -> CounterpartyQuery.NotNeeded
        }
        else -> CounterpartyQuery.NotNeeded
    }

private fun platformAddressQuery(entry: ShieldedActivityEntry): CounterpartyQuery =
    platformAddressHashOf(entry.counterparty)?.let { CounterpartyQuery.PlatformAddressHash(it) }
        ?: CounterpartyQuery.Undecodable

private fun coreAddressQuery(entry: ShieldedActivityEntry, coreScriptToAddress: (ByteArray) -> String?): CounterpartyQuery =
    coreScriptToAddress(entry.counterparty)?.let { CounterpartyQuery.CoreAddress(it) }
        ?: CounterpartyQuery.Undecodable

private fun identityQuery(entry: ShieldedActivityEntry): CounterpartyQuery =
    entry.identityId.takeIf { it.size == IDENTITY_ID_BYTES }?.let { CounterpartyQuery.Identity(it.copyOf()) }
        ?: CounterpartyQuery.Undecodable

/** Byte length of a raw Orchard payment address (a shielded recipient, never a Core script). */
private const val ORCHARD_ADDRESS_BYTES = 43

/** Where a ShieldedSpend (7) sent its value, read from its counterparty's shape ([shieldedSpendTargetOf]). */
internal enum class ShieldedSpendTarget {
    /** A serialized Platform address (21 bytes): read as an Unshield (4). */
    PLATFORM_ADDRESS,

    /** Any other non-Orchard counterparty: a Core output script, read as a Withdrawal (5). */
    CORE_SCRIPT,

    /** No counterparty but a 32-byte identity id: an identity funding (create / top-up). */
    IDENTITY,

    /** No usable target (no counterparty, an Orchard address, not outgoing): stays unshown. */
    NONE
}

/**
 * The target of a ShieldedSpend (7) entry, by the shape of its counterparty —
 * the same order dashwallet-ios uses: a Platform address, then a Core script,
 * then a 32-byte identity id. Only an OUTGOING (`direction` OUT) entry has a
 * target; a self-transfer (the restore deriver's unlinked self-pay) and an
 * Orchard counterparty are [ShieldedSpendTarget.NONE]. Pure. Whether a Core
 * script decodes is left to the ownership lookup: an undecodable one is
 * [CounterpartyOwnership.UNKNOWN], which a withdrawal never renders.
 */
internal fun shieldedSpendTargetOf(entry: ShieldedActivityEntry): ShieldedSpendTarget {
    if (entry.kindTag != ShieldedActivityKindTag.SHIELDED_SPEND || entry.direction != ShieldedActivityDirection.OUT) {
        return ShieldedSpendTarget.NONE
    }
    val counterparty = entry.counterparty
    return when {
        platformAddressHashOf(counterparty) != null -> ShieldedSpendTarget.PLATFORM_ADDRESS
        counterparty.isNotEmpty() && counterparty.size != ORCHARD_ADDRESS_BYTES -> ShieldedSpendTarget.CORE_SCRIPT
        counterparty.isEmpty() && entry.identityId.size == IDENTITY_ID_BYTES -> ShieldedSpendTarget.IDENTITY
        else -> ShieldedSpendTarget.NONE
    }
}

/**
 * How one surfaced kind renders. [outgoing] = it lowers the Home total by principal + fee.
 * [isSend] = a spend to someone else ([SENT_TO_OTHER]): titled "Sending" while in flight,
 * with no "Processing" status.
 */
private data class ShieldedKindSpec(
    @StringRes val rowTitleRes: Int,
    @StringRes val detailTitleRes: Int,
    val iconType: Int,
    val iconBgType: Int,
    val outgoing: Boolean,
    @StringRes val fromBalanceRes: Int?,
    @StringRes val toBalanceRes: Int?,
    val isSend: Boolean = false
)

/**
 * A pool spend to someone else (or to a destination whose owner is unknown,
 * where only the sign is certain): a neutral "Sent" with no "To" balance.
 */
private val SENT_TO_OTHER = ShieldedKindSpec(
    R.string.transaction_row_status_sent, R.string.transaction_details_amount_sent,
    TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true,
    R.string.external_send_balance_name_shielded, null, isSend = true
)

/**
 * How [entry] renders given its counterparty's [ownership], or null for no
 * row. A ShieldedSpend (7) renders as the kind its target reads as
 * ([shieldedSpendTargetOf]): an Unshield, a Withdrawal, or an identity funding
 * (the upgrade-fee look when the identity is provably OWN — a create and a
 * top-up cannot be told apart — otherwise a send); with no target it has no
 * row (an own spend with only self-change).
 */
private fun kindSpec(entry: ShieldedActivityEntry, ownership: CounterpartyOwnership): ShieldedKindSpec? =
    if (entry.kindTag == ShieldedActivityKindTag.SHIELDED_SPEND) {
        when (shieldedSpendTargetOf(entry)) {
            ShieldedSpendTarget.PLATFORM_ADDRESS -> kindSpec(ShieldedActivityKindTag.UNSHIELD, ownership)
            ShieldedSpendTarget.CORE_SCRIPT -> kindSpec(ShieldedActivityKindTag.WITHDRAWAL, ownership)
            ShieldedSpendTarget.IDENTITY ->
                if (ownership.isOwn()) fixedKindSpec(ShieldedActivityKindTag.IDENTITY_CREATE) else SENT_TO_OTHER
            ShieldedSpendTarget.NONE -> null
        }
    } else {
        kindSpec(entry.kindTag, ownership)
    }

/**
 * Whether [entry] renders as a withdrawal — a 5, or a 7 whose target is a
 * Core script — whose UNKNOWN destination owner means no row.
 */
private fun isWithdrawalLike(entry: ShieldedActivityEntry) =
    entry.kindTag == ShieldedActivityKindTag.WITHDRAWAL ||
        shieldedSpendTargetOf(entry) == ShieldedSpendTarget.CORE_SCRIPT

/**
 * How [kindTag] renders given its counterparty's [ownership], or null for no
 * row: 1 ShieldFromAssetLock and a 5 Withdrawal already paid on Core (their
 * Core tx is the row — see the de-dup rule above), a 5 Withdrawal of UNKNOWN
 * destination, 7 ShieldedSpend (handled by the entry-level [kindSpec]) and
 * any tag this app does not know. An Unshield (4) or identity
 * top-up (9) that is not provably OWN renders as [SENT_TO_OTHER] — its value
 * is the same either way, only the internal-move label would be wrong.
 */
private fun kindSpec(kindTag: Int, ownership: CounterpartyOwnership): ShieldedKindSpec? = when (kindTag) {
    ShieldedActivityKindTag.UNSHIELD -> if (ownership.isOwn()) unshieldToOwn else SENT_TO_OTHER
    ShieldedActivityKindTag.IDENTITY_TOP_UP -> if (ownership.isOwn()) topUpOwn else SENT_TO_OTHER
    ShieldedActivityKindTag.WITHDRAWAL -> when (ownership) {
        CounterpartyOwnership.OWN -> withdrawalToOwnCore
        CounterpartyOwnership.EXTERNAL -> SENT_TO_OTHER
        CounterpartyOwnership.OWN_PAID_ON_CORE, CounterpartyOwnership.UNKNOWN -> null
    }
    else -> fixedKindSpec(kindTag)
}

private fun CounterpartyOwnership.isOwn() =
    this == CounterpartyOwnership.OWN || this == CounterpartyOwnership.OWN_PAID_ON_CORE

/** An own withdrawal still in Platform's queue: the payout has no L1 row yet. */
private val withdrawalToOwnCore = ShieldedKindSpec(
    R.string.transaction_row_unshielded, R.string.transaction_row_unshielded,
    TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = true,
    R.string.external_send_balance_name_shielded, R.string.external_send_balance_name_core
)

private val unshieldToOwn = ShieldedKindSpec(
    R.string.transaction_row_unshielded, R.string.transaction_row_unshielded,
    TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = true,
    R.string.external_send_balance_name_shielded, R.string.external_send_balance_name_platform
)

private val topUpOwn = ShieldedKindSpec(
    R.string.dashpay_topup_fee, R.string.dashpay_topup_fee,
    TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true,
    R.string.external_send_balance_name_shielded, R.string.external_send_balance_name_identity
)

/** The kinds whose rendering does not depend on ownership. */
private fun fixedKindSpec(kindTag: Int): ShieldedKindSpec? = when (kindTag) {
    ShieldedActivityKindTag.SHIELD -> ShieldedKindSpec(
        R.string.transaction_row_shielded, R.string.transaction_row_shielded,
        TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = false,
        R.string.external_send_balance_name_platform, R.string.external_send_balance_name_shielded
    )
    ShieldedActivityKindTag.RECEIVED -> ShieldedKindSpec(
        R.string.transaction_row_status_received, R.string.transaction_details_amount_received,
        TxDisplayCacheEntry.ICON_RECEIVED, TxDisplayCacheEntry.BG_RECEIVED, outgoing = false,
        null, R.string.external_send_balance_name_shielded
    )
    ShieldedActivityKindTag.SENT -> SENT_TO_OTHER
    ShieldedActivityKindTag.IDENTITY_CREATE -> ShieldedKindSpec(
        R.string.dashpay_upgrade_fee, R.string.dashpay_upgrade_fee,
        TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true,
        R.string.external_send_balance_name_shielded, R.string.external_send_balance_name_identity
    )
    ShieldedActivityKindTag.SHIELD_FROM_IDENTITY -> ShieldedKindSpec(
        R.string.transaction_row_shielded, R.string.transaction_row_shielded,
        TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = false,
        R.string.external_send_balance_name_identity, R.string.external_send_balance_name_shielded
    )
    else -> null
}

/** Why [planShieldedHistoryRowOrSkip] produced no row (value-free, loggable). */
enum class ShieldedRowSkip {
    /** De-dup (Core tx row), no honest amount, or unknown kind — by design. */
    KIND_NOT_SHOWN,

    /** An outgoing kind without a known fee: the total would be understated. */
    FEE_UNKNOWN,

    /** The credit arithmetic overflowed. */
    OVERFLOW,

    /** A withdrawal whose destination's owner is unknown: skipped rather than risk a double count. */
    OWNERSHIP_UNKNOWN,

    /**
     * A Received (2) that is the restore scan's re-record of one of the
     * wallet's own Core → Shielded shields, whose L1 row already shows it
     * ([ownShieldReceivedDuplicates]).
     */
    OWN_SHIELD_DUPLICATE
}

/** Result of planning one entry: a row, or the reason there is none. */
sealed class ShieldedRowPlan {
    data class Row(val entry: TxDisplayCacheEntry) : ShieldedRowPlan()
    data class Skipped(val reason: ShieldedRowSkip) : ShieldedRowPlan()
}

/** [signedTotalDuffs]'s result: the signed value, or why there is none. */
private sealed class SignedTotal {
    data class Value(val duffs: Long) : SignedTotal()
    data class Skip(val reason: ShieldedRowSkip) : SignedTotal()
}

/**
 * The signed effect of [entry] on the Home total, in duffs: +principal for an
 * incoming kind, −(principal + fee) for an outgoing one, summed in credits
 * and THEN floored (2_796_148_800 + 203_851_200 credits = 3_000_000 duffs,
 * where flooring each part first would lose a duff). A [SignedTotal.Skip]
 * when an outgoing kind's fee is unknown or the sum overflows.
 */
private fun signedTotalDuffs(entry: ShieldedActivityEntry, outgoing: Boolean): SignedTotal {
    if (!outgoing) return SignedTotal.Value(creditsToDash(entry.amountCredits).duffs)
    val fee = entry.feeCredits ?: return SignedTotal.Skip(ShieldedRowSkip.FEE_UNKNOWN)
    val total = try {
        Math.addExact(entry.amountCredits, fee)
    } catch (e: ArithmeticException) {
        return SignedTotal.Skip(ShieldedRowSkip.OVERFLOW)
    }
    return SignedTotal.Value(-creditsToDash(total).duffs)
}

/**
 * Plan the Home history row for one shielded activity entry — pure.
 *
 * Fail closed: an outgoing kind whose fee is unknown gets NO row (a row must
 * not show a wrong amount), as does an overflowing sum. Pending and Unknown
 * entries render as in flight ("Sending" for a send, otherwise a "Processing"
 * status); Failed entries never reach here (the mapping drops them, so the
 * sync deletes their row on its next pass). An entry whose time is unknown
 * gets the [unknownDateSortTime] sentinel, ordered by [minNotePosition]
 * ([minNotePositionOf]; null when no own note is linked).
 */
internal fun planShieldedHistoryRowOrSkip(
    entry: ShieldedActivityEntry,
    ownership: CounterpartyOwnership,
    resolveString: (Int) -> String,
    minNotePosition: Long? = null
): ShieldedRowPlan {
    val spec = kindSpec(entry, ownership)
        ?: return ShieldedRowPlan.Skipped(
            if (isWithdrawalLike(entry) && ownership == CounterpartyOwnership.UNKNOWN) {
                ShieldedRowSkip.OWNERSHIP_UNKNOWN
            } else {
                ShieldedRowSkip.KIND_NOT_SHOWN
            }
        )
    val value = when (val total = signedTotalDuffs(entry, spec.outgoing)) {
        is SignedTotal.Value -> total.duffs
        is SignedTotal.Skip -> return ShieldedRowPlan.Skipped(total.reason)
    }
    val inFlight = entry.status != ShieldedActivityStatus.CONFIRMED
    val isSend = spec.isSend
    val titleRes = if (isSend && inFlight) R.string.transaction_row_status_sending else spec.rowTitleRes
    val statusText = if (inFlight && !isSend) resolveString(R.string.transaction_row_status_processing) else ""
    return ShieldedRowPlan.Row(
        TxDisplayCacheEntry(
            rowId = shieldedHistoryRowId(entry.accountIndex, entry.id),
            title = resolveString(titleRes),
            valueSatoshis = value,
            iconType = spec.iconType,
            iconBgType = spec.iconBgType,
            statusText = statusText,
            comment = "",
            transactionAmount = 1,
            time = historyRowTime(entry, minNotePosition),
            hasErrors = false,
            service = null,
            swapStatus = null,
            exchangeRateFiatCode = null,
            exchangeRateFiatValue = null,
            contactUsername = null,
            contactDisplayName = null,
            contactAvatarUrl = null,
            contactUserId = null,
            filterFlags = if (spec.outgoing) TxDisplayCacheEntry.FLAG_SENT else TxDisplayCacheEntry.FLAG_RECEIVED,
            customIconId = null,
            source = TxDisplayCacheEntry.SOURCE_SHIELDED
        )
    )
}

/** Every row planned from one activity snapshot, plus value-free skip counts for the log. */
internal data class ShieldedHistoryPlan(
    val rows: List<TxDisplayCacheEntry>,
    val skipped: Map<ShieldedRowSkip, Int>
)

/**
 * Plan all rows of one activity snapshot (pure). [ownership] is each entry's
 * resolved [CounterpartyOwnership] (an entry it does not answer for is
 * [CounterpartyOwnership.UNKNOWN]). [ownShieldDuplicates] are the row ids
 * [ownShieldReceivedDuplicates] found; [minNotePosition] each entry's chain
 * position ([minNotePositionOf]). Duplicate keys keep the first entry.
 */
internal fun planShieldedHistoryRows(
    entries: List<ShieldedActivityEntry>,
    ownership: (ShieldedActivityEntry) -> CounterpartyOwnership,
    resolveString: (Int) -> String,
    ownShieldDuplicates: Set<String> = emptySet(),
    minNotePosition: (ShieldedActivityEntry) -> Long? = { null }
): ShieldedHistoryPlan {
    val rows = LinkedHashMap<String, TxDisplayCacheEntry>()
    val skipped = HashMap<ShieldedRowSkip, Int>()
    for (entry in entries) {
        if (shieldedHistoryRowId(entry.accountIndex, entry.id) in ownShieldDuplicates) {
            skipped.merge(ShieldedRowSkip.OWN_SHIELD_DUPLICATE, 1, Int::plus)
            continue
        }
        when (val plan = planShieldedHistoryRowOrSkip(entry, ownership(entry), resolveString, minNotePosition(entry))) {
            is ShieldedRowPlan.Row -> rows.putIfAbsent(plan.entry.rowId, plan.entry)
            is ShieldedRowPlan.Skipped -> skipped.merge(plan.reason, 1, Int::plus)
        }
    }
    return ShieldedHistoryPlan(rows.values.toList(), skipped)
}

// ── Detail sheet model ────────────────────────────────────────────────

/**
 * What the transaction-detail sheet shows for a shielded-activity row
 * (`TransactionResultViewBinder.bindPlatformActivityDetail`). Amounts are
 * duffs floored from credits; the principal and the fee are floored
 * separately, so they are shown as recorded rather than as the Home row's
 * exact sum.
 *
 * @param principalDuffs |principal| (fees excluded).
 * @param outgoing true when the entry lowered the Home total ("−" sign).
 * @param feeDuffs the fee, or null when the SDK recorded none.
 * @param timestampMs the record time, or `<= 0` when unknown (shown as such).
 * @param fromBalanceRes / [toBalanceRes] balance names for the From / To
 *   rows; null where the counterparty is external (another wallet).
 */
data class PlatformActivityDetail(
    @StringRes val titleRes: Int,
    val iconType: Int,
    val principalDuffs: Long,
    val outgoing: Boolean,
    val feeDuffs: Long?,
    val timestampMs: Long,
    val pending: Boolean,
    val memo: String?,
    @StringRes val fromBalanceRes: Int?,
    @StringRes val toBalanceRes: Int?
) {
    /** Value-free: a detail carries amounts and a memo, which must never reach a log. */
    override fun toString(): String = "PlatformActivityDetail(titleRes=$titleRes, pending=$pending)"
}

/**
 * Map an entry to its detail-sheet model, or null for every entry that has no
 * Home row (the same rules and the same [ownership] as
 * [planShieldedHistoryRowOrSkip], including the fee-unknown and overflow
 * fail-closed cases) — a sheet is never built from data the row would not show.
 */
fun platformActivityDetailOf(entry: ShieldedActivityEntry, ownership: CounterpartyOwnership): PlatformActivityDetail? {
    val spec = kindSpec(entry, ownership) ?: return null
    if (signedTotalDuffs(entry, spec.outgoing) is SignedTotal.Skip) return null
    return PlatformActivityDetail(
        titleRes = spec.detailTitleRes,
        iconType = spec.iconType,
        principalDuffs = creditsToDash(entry.amountCredits).duffs,
        outgoing = spec.outgoing,
        feeDuffs = entry.feeCredits?.let { creditsToDash(it).duffs },
        timestampMs = entry.timestampMs,
        pending = entry.status != ShieldedActivityStatus.CONFIRMED,
        memo = entry.memo,
        fromBalanceRes = spec.fromBalanceRes,
        toBalanceRes = spec.toBalanceRes
    )
}

// ── Restored own shields ──────────────────────────────────────────────

/**
 * The note value, in credits, each own shield lock of [amountsDuffs] put into
 * the pool: `lock credits − (shieldFeeCredits + asset_lock_base_cost)`, the
 * exact `shield_amount = lock_value − pool_fee` rs-platform-wallet's
 * `fund_from_asset_lock.rs` pays the recipient, where
 * `pool_fee = compute_minimum_shielded_fee(2) + asset_lock_base_cost` and
 * [shieldFeeCredits] is the SDK's 2-action `FeeKind.TransferOrShield` estimate
 * (the same derivation as [shieldPoolFeeDuffs], kept in credits here so it is
 * exact). A lock that overflows or is not above the fee is left out (it can
 * have credited no note). Pure.
 */
internal fun shieldLockNoteCredits(amountsDuffs: List<Long>, shieldFeeCredits: Long): List<Long> {
    if (amountsDuffs.isEmpty() || shieldFeeCredits < 0) return emptyList()
    val poolFee = try {
        Math.addExact(
            shieldFeeCredits,
            Math.multiplyExact(ShieldedBalanceServiceImpl.ASSET_LOCK_BASE_COST_DUFFS, CREDITS_PER_DUFF)
        )
    } catch (e: ArithmeticException) {
        return emptyList()
    }
    return amountsDuffs.mapNotNull { duffs ->
        val credits = try {
            Math.multiplyExact(duffs, CREDITS_PER_DUFF)
        } catch (e: ArithmeticException) {
            return@mapNotNull null
        }
        (credits - poolFee).takeIf { duffs > 0 && it > 0 }
    }
}

/**
 * The row ids of the Received (2) entries that are a restored wallet's own
 * Core → Shielded shields — rendered already by the asset lock's L1 "Shielded"
 * row — so they get no shielded row. Pure.
 *
 * Evidence (the most exact the SDK store holds; see [ownShieldLockNoteCredits]):
 * a restore loses the live ShieldFromAssetLock (1) entry, and the scan deriver
 * re-records its note as Received with `amount` = the note's value
 * (rs-platform-wallet `activity.rs`, `derive_activity_from_scan_data`) — and
 * that value is exactly [ownShieldNoteCredits] of one of the wallet's own
 * funding-type-5 locks. Nothing else links the two: the Type 18 note carries
 * no reference to its lock, and the restored entry has no date or height.
 *
 * Matching is by EXACT credit amount, one lock per entry:
 * 1. each surfaced kind-1 entry (its live record is still on file, so no
 *    duplicate Received exists for it) consumes a lock of its own amount;
 * 2. each Received, in row-id order, consumes a remaining lock of its exact
 *    amount and is reported.
 *
 * A Received of any other amount is never matched. Residual risk: a genuine
 * third-party receive of EXACTLY a remaining lock's note value, while that
 * lock's own Received is absent (a scan batch merged it with another note, or
 * the lock shielded to ANOTHER wallet — funding type 5 cannot tell), is hidden.
 * A fee-constant change between the shield and now makes the lock match
 * nothing: the duplicate then shows (a double count, never a hidden receive).
 */
internal fun ownShieldReceivedDuplicates(
    entries: List<ShieldedActivityEntry>,
    ownShieldNoteCredits: List<Long>
): Set<String> {
    if (ownShieldNoteCredits.isEmpty()) return emptySet()
    val remaining = HashMap<Long, Int>()
    ownShieldNoteCredits.forEach { remaining.merge(it, 1, Int::plus) }
    fun consume(amount: Long): Boolean {
        val left = remaining[amount] ?: return false
        if (left <= 1) remaining.remove(amount) else remaining[amount] = left - 1
        return true
    }
    entries.filter { it.kindTag == ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK }
        .forEach { consume(it.amountCredits) }
    val duplicates = LinkedHashSet<String>()
    entries.filter { it.kindTag == ShieldedActivityKindTag.RECEIVED }
        .map { shieldedHistoryRowId(it.accountIndex, it.id) to it.amountCredits }
        .distinctBy { it.first }
        .sortedBy { it.first }
        .forEach { (rowId, amount) -> if (consume(amount)) duplicates += rowId }
    return duplicates
}

// ── Unknown dates ─────────────────────────────────────────────────────

/** Byte length of one note commitment in [ShieldedActivityEntry.noteCmxs]. */
private const val NOTE_CMX_BYTES = 32

/**
 * The smallest commitment-tree position among [entry]'s own notes — the SDK's
 * `min_note_position` chain-order key for undatable restored entries
 * (rs-platform-wallet `activity.rs`: tree positions are append-only chain
 * order), rebuilt app-side because the Kotlin SDK does not persist it: the
 * entry's [ShieldedActivityEntry.noteCmxs] joined to [positionsByCmx]
 * ([ShieldedBalanceService.notePositionsByCmx]). Null when no cmx is an own
 * note (an outgoing-only send) or the cmx list is malformed. Pure.
 */
internal fun minNotePositionOf(entry: ShieldedActivityEntry, positionsByCmx: Map<String, Long>): Long? {
    val cmxs = entry.noteCmxs
    if (cmxs.isEmpty() || cmxs.size % NOTE_CMX_BYTES != 0 || positionsByCmx.isEmpty()) return null
    return (0 until cmxs.size / NOTE_CMX_BYTES)
        .mapNotNull { i ->
            val hex = buildString(NOTE_CMX_BYTES * 2) {
                for (b in i * NOTE_CMX_BYTES until (i + 1) * NOTE_CMX_BYTES) append("%02x".format(cmxs[b]))
            }
            positionsByCmx[hex]
        }
        .filter { it >= 0 }
        .minOrNull()
}

/** Base of the [unknownDateSortTime] band: far below any real time (all values stay negative). */
private const val UNKNOWN_DATE_TIME_BASE = -(1L shl 62)

/** Positioned entries sort above (newer than) every unpositioned one. */
private const val UNKNOWN_DATE_POSITIONED_OFFSET = 1L shl 48

/** Upper bound (exclusive) of a usable tree position (Orchard's tree holds 2^32 leaves). */
private const val MAX_SORTABLE_NOTE_POSITION = 1L shl 39

/**
 * The `tx_display_cache.time` of a shielded row whose real time is unknown: a
 * NEGATIVE sentinel, so `ORDER BY time DESC` puts every such row after every
 * dated (L1 or shielded) row, in a stable order among themselves — the newest
 * chain position first, then the rows with no known position by entry id.
 * The account index breaks ties (an intra-wallet transfer's two entries share
 * one entry id and its notes). Never a date: [isUnknownDateHistoryRow].
 * Pure.
 */
internal fun unknownDateSortTime(entry: ShieldedActivityEntry, minNotePosition: Long?): Long {
    val account = (entry.accountIndex and 0xff).toLong()
    val position = minNotePosition?.takeIf { it in 0 until MAX_SORTABLE_NOTE_POSITION }
    val key = if (position != null) {
        UNKNOWN_DATE_POSITIONED_OFFSET + (position shl 8)
    } else {
        // The entry id's first 32 bits: stable across passes and devices.
        val prefix = entry.id.take(8).toLongOrNull(16) ?: 0L
        prefix shl 8
    }
    return UNKNOWN_DATE_TIME_BASE + key + account
}

/** The row time of [entry]: its record time, or [unknownDateSortTime] when that is unknown. */
private fun historyRowTime(entry: ShieldedActivityEntry, minNotePosition: Long?): Long =
    if (entry.timestampMs > 0) entry.timestampMs else unknownDateSortTime(entry, minNotePosition)

/**
 * Whether a Home history row's date is unknown: a shielded-activity row whose
 * time is not a real one ([unknownDateSortTime], or 0 as written before it).
 * L1 rows are never date-unknown, whatever their time.
 */
fun isUnknownDateHistoryRow(rowId: String, time: Long): Boolean =
    time <= 0 && isShieldedActivityRowId(rowId)
