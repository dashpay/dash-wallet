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
import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.transactions.TxInfoConverter
import de.schildbach.wallet_test.R
import org.bitcoinj.core.Base58
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.script.Script
import org.bitcoinj.script.ScriptException
import org.bitcoinj.script.ScriptPattern

// ── Shielded activity → Home history rows ─────────────────────────────
//
// Pure — host-testable. The Home history (Room `tx_display_cache`) shows L1
// rows and, since schema 23, one row per shielded-pool activity entry that
// has NO Core transaction of its own (a username paid from the pool, a
// shielded send, an unshield to a Platform address, …).
//
// De-dup rule: kinds whose operation IS a wallet Core transaction already
// render as an L1 row, so they get no shielded row (two rows for one
// operation would double-count it).
// - ShieldFromAssetLock (1, Core asset lock → pool): the wallet broadcasts
//   the asset lock (stage a) BEFORE the Type 18 transition funds the pool,
//   so its L1 row always exists first — always skipped.
// - Withdrawal (5, pool → Core) to one of the wallet's OWN Core addresses:
//   the Core AssetUnlock payout can wait minutes in Platform's withdrawal
//   queue. Until the SDK holds a wallet receipt on that address that pays THIS
//   withdrawal ([withdrawalsPaidOnCore]: amount and time, one receipt per
//   withdrawal; [CounterpartyOwnership.OWN_PAID_ON_CORE]) the entry renders here as an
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
// dropped when every one of its notes has an OVK-recovered outgoing record
// (the wallet built them: never a third-party payment) and its amount is
// EXACTLY the note value one of the wallet's own shield locks (funding type 5)
// credited; each lock accounts for at most one entry, and the live kind-1
// entries still on file consume their locks first. A Core → someone else's
// Shielded payment comes back as an undated Sent (3) next to its L1 row and is
// NOT dropped: an amount match cannot tell it from an unrelated Platform-funded
// send, so both rows show (dashwallet-ios parity) until the SDK records the
// entry's funding lock (dashpay/platform#6566).
//
// ShieldedSpend (7) is re-read by its counterparty ([shieldedSpendTargetOf]):
// a Platform address → as an Unshield (4), a Core script → as a Withdrawal (5),
// an identity → an identity funding (6 when own, otherwise a send), an Orchard
// address → an unresolved "Shielded Spend". An OUTGOING one with neither a
// counterparty nor an identity — the restore deriver's rho-linked spend
// (rs-platform-wallet `activity.rs`: what left the pool, fee included) — is an
// unresolved "Shielded Spend" too. A self-transfer (the deriver's unlinked
// self-pay: maybe a shield to self, maybe change) has no principal and stays
// skipped.
//
// Sends to the wallet's own default Orchard address ([isOwnShieldedAddressSpend]):
// before the transfer guard, the app could pay its own default address, which the
// SDK recorded as a Sent (3) to someone else although the note came back. Such a
// Sent — and a 7 to that address — is a self-transfer: no row.
//
// Amounts (dashwallet-ios parity): a row's value is the entry's PRINCIPAL,
// never principal + fee — signed −/+ by direction, and flagged `signless` for
// a move between the wallet's own balances (shown without a sign; the stored
// sign stays for every consumer of `valueSatoshis`). An outgoing entry with no
// recorded fee is shown; one with no principal at all takes the value of its
// linked notes or gets no row ([reconstructedPrincipalCredits]) — only a Sent (3)
// is rebuilt from notes when outgoing: every other outgoing kind pays something
// that is not a note, so its linked outgoing notes are only the wallet's change.
// A Withdrawal (5) shows the recorded gross as the amount withdrawn: whether the
// asset unlock's Core fee came out of it depends on the protocol version that
// paid it, which the entry does not record.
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
     * Withdrawals only: an OWN Core address, and the SDK holds a wallet receipt on
     * it that pays THIS withdrawal ([withdrawalsPaidOnCore]) — the L1 row renders
     * the operation.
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

/**
 * One wallet Core transaction RECEIVING on an own withdrawal's destination address: the
 * total it pays that address and its time (0 = unknown). Amount data: never logged.
 */
data class CoreReceiptCandidate(val amountDuffs: Long, val timestampMs: Long) {
    override fun toString() = "CoreReceiptCandidate(…)"
}

/**
 * An own withdrawal (not failed) awaiting its Core payout to one address: [key] names the
 * entry, [timestampMs] is its time (0 = unknown) and [expectedAmountsDuffs] the payout
 * amounts it can have (empty when its principal is unknown). Amount data: never logged.
 */
internal data class AwaitingCoreReceipt(
    val key: String,
    val timestampMs: Long,
    val expectedAmountsDuffs: Set<Long>
) {
    override fun toString() = "AwaitingCoreReceipt(…)"
}

/** The receipt window around a withdrawal's time: one hour before to a day after (dashwallet-ios). */
private const val CORE_RECEIPT_WINDOW_BEFORE_MS = 3_600_000L
private const val CORE_RECEIPT_WINDOW_AFTER_MS = 86_400_000L

private fun isWithinCoreReceiptWindow(receiptMs: Long, activityMs: Long): Boolean {
    if (receiptMs <= 0 || activityMs <= 0) return false
    val delta = receiptMs - activityMs
    return delta >= -CORE_RECEIPT_WINDOW_BEFORE_MS && delta <= CORE_RECEIPT_WINDOW_AFTER_MS
}

/**
 * The Core fee rate, in duffs/byte, the wallet's withdrawals paid before SDK 5.2.0-int04
 * (platform#6571 moved them to [WithdrawalCoreFeeRate]). History only: withdrawals made then
 * keep their payout, so their Core receipts must still match.
 */
private const val PRE_INT04_WITHDRAWAL_CORE_FEE_PER_BYTE = 1L

/**
 * The payout amounts (duffs) an own withdrawal of [principalCredits] (the recorded gross) can
 * have: the gross itself (before protocol v14), or the gross less the asset unlock's Core fee,
 * which Platform carves out of it from v14: at today's rate ([withdrawalCoreFeeDuffs], left out
 * when the rate is unreadable) or at the 1 duff/byte the wallet paid before SDK 5.2.0-int04.
 * Empty when the principal is unknown (0).
 */
internal fun expectedWithdrawalPayoutsDuffs(principalCredits: Long): Set<Long> {
    if (principalCredits <= 0) return emptySet()
    val gross = principalCredits / CREDITS_PER_DUFF
    val coreFees = setOfNotNull(
        WithdrawalCoreFeeRate.duffsPerByteOrNull()?.let { ASSET_UNLOCK_TX_SIZE_BYTES * it },
        ASSET_UNLOCK_TX_SIZE_BYTES * PRE_INT04_WITHDRAWAL_CORE_FEE_PER_BYTE
    )
    return setOf(gross) + coreFees.mapNotNull { fee -> (gross - fee).takeIf { it > 0 } }
}

/**
 * dashwallet-ios `CoreWithdrawalReceiptMatchPolicy.selectedIndex`: which of [candidates]
 * (receipts on the withdrawal's address) pays the withdrawal, or null when none can be
 * picked without guessing. A single candidate is taken as is (the destination is a fresh
 * receive address; restored times and reconstructed amounts may be off). With several: the
 * one candidate of an expected amount inside the window, else the one candidate of an
 * expected amount, else the one candidate inside the window. An unknown time is never
 * inside the window. With [strict], only the amount rules apply. Pure.
 */
internal fun selectCoreReceiptIndex(
    expectedAmountsDuffs: Set<Long>,
    activityTimeMs: Long,
    candidates: List<CoreReceiptCandidate>,
    strict: Boolean = false
): Int? {
    if (candidates.isEmpty()) return null
    if (candidates.size == 1 && !strict) return 0
    val inWindow = candidates.indices.filter { isWithinCoreReceiptWindow(candidates[it].timestampMs, activityTimeMs) }
    if (expectedAmountsDuffs.isNotEmpty()) {
        inWindow.filter { candidates[it].amountDuffs in expectedAmountsDuffs }.singleOrNull()?.let { return it }
        candidates.indices.filter { candidates[it].amountDuffs in expectedAmountsDuffs }.singleOrNull()
            ?.let { return it }
    }
    if (strict) return null
    return inWindow.singleOrNull()
}

/**
 * Which of [withdrawals] (every own, non-failed withdrawal to ONE address) are paid by
 * [receipts] (the wallet's receipts on that address), each receipt paying at most one
 * withdrawal: two withdrawals to one address are never both hidden by one payout. Earliest
 * withdrawal first (Platform's queue order; unknown times last); a first pass assigns only by
 * amount ([selectCoreReceiptIndex] `strict`), a second applies the full policy to what is
 * left. Returns the paid [AwaitingCoreReceipt.key]s. Pure.
 */
internal fun withdrawalsPaidOnCore(
    withdrawals: List<AwaitingCoreReceipt>,
    receipts: List<CoreReceiptCandidate>
): Set<String> {
    val order = withdrawals.sortedWith(
        compareBy<AwaitingCoreReceipt> { it.timestampMs <= 0 }.thenBy { it.timestampMs }.thenBy { it.key }
    )
    val remaining = receipts.toMutableList()
    val paid = LinkedHashSet<String>()
    for (strict in listOf(true, false)) {
        for (withdrawal in order) {
            if (withdrawal.key in paid || remaining.isEmpty()) continue
            val index = selectCoreReceiptIndex(
                withdrawal.expectedAmountsDuffs,
                withdrawal.timestampMs,
                remaining,
                strict
            ) ?: continue
            remaining.removeAt(index)
            paid.add(withdrawal.key)
        }
    }
    return paid
}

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
            ShieldedSpendTarget.SHIELDED_ADDRESS, ShieldedSpendTarget.UNRESOLVED, ShieldedSpendTarget.NONE ->
                CounterpartyQuery.NotNeeded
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

    /**
     * A 43-byte Orchard address: a spend to a shielded address whose operation type
     * the restore could not recover — an unresolved "Shielded Spend".
     */
    SHIELDED_ADDRESS,

    /**
     * Outgoing, but no counterparty and no identity: the restore deriver's rho-linked
     * spend (an unshield, withdrawal or identity funding it could not tell apart) — an
     * unresolved "Shielded Spend" whose recorded amount includes the fee. The deriver
     * nets out change found in the same fetch batch, so that amount can be 0: then no
     * row (its outgoing notes are only that change, never what left the wallet).
     */
    UNRESOLVED,

    /** Not outgoing (a self-transfer): stays unshown — it may be change of an own spend. */
    NONE
}

/**
 * The target of a ShieldedSpend (7) entry, by the shape of its counterparty —
 * the same order dashwallet-ios uses: a Platform address, then an Orchard
 * address, then a Core script, then a 32-byte identity id, else
 * [ShieldedSpendTarget.UNRESOLVED]. Only an OUTGOING (`direction` OUT) entry has a
 * target; a self-transfer (the restore deriver's unlinked self-pay) is
 * [ShieldedSpendTarget.NONE]. Pure. Whether a Core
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
        counterparty.size == ORCHARD_ADDRESS_BYTES -> ShieldedSpendTarget.SHIELDED_ADDRESS
        counterparty.isNotEmpty() -> ShieldedSpendTarget.CORE_SCRIPT
        entry.identityId.size == IDENTITY_ID_BYTES -> ShieldedSpendTarget.IDENTITY
        else -> ShieldedSpendTarget.UNRESOLVED
    }
}

/**
 * Whether [entry] pays an Orchard address that may be the wallet's own default one: a
 * Sent (3), or a ShieldedSpend (7) to a shielded address. Only then is the wallet's
 * default address read ([isOwnShieldedAddressSpend]). Pure.
 */
internal fun paysOrchardAddress(entry: ShieldedActivityEntry): Boolean =
    entry.kindTag == ShieldedActivityKindTag.SENT ||
        shieldedSpendTargetOf(entry) == ShieldedSpendTarget.SHIELDED_ADDRESS

/**
 * Whether [entry] ([paysOrchardAddress]) went to [ownShieldedAddress], the wallet's raw
 * 43-byte default Orchard address: a self-transfer the SDK recorded as a send to someone
 * else (the app could once pay its own default address; the note came back). Such an
 * entry has no row, unless the identity's shielded account paid it (a move into Shielded:
 * [ownShieldedAccountTransfers], [baseKindSpec]). Null [ownShieldedAddress] matches nothing —
 * callers read it, failing closed, whenever a snapshot holds an entry [paysOrchardAddress]. Pure.
 */
internal fun isOwnShieldedAddressSpend(entry: ShieldedActivityEntry, ownShieldedAddress: ByteArray?): Boolean =
    ownShieldedAddress != null &&
        ownShieldedAddress.size == ORCHARD_ADDRESS_BYTES &&
        paysOrchardAddress(entry) &&
        entry.counterparty.contentEquals(ownShieldedAddress)

/** Which destination address a kind names in the detail sheet ([PlatformActivityDetail]). */
private enum class DestinationRole {
    /** None: the kind has no addressable destination, or names balances only. */
    NONE,

    /** One of the wallet's OWN addresses: a copyable "Address" row under the From / To balances. */
    OWN,

    /**
     * The counterparty (someone else's address, or one whose owner is unknown): a copyable
     * "To" row, and — shortened — the row's route pill when the kind names no route.
     */
    COUNTERPARTY,

    /**
     * The funded identity (someone else's, or one whose owner is unknown), as its Base58
     * id ([shownDestinationOf]): shown like [COUNTERPARTY].
     */
    IDENTITY
}

/**
 * How one surfaced kind renders (dashwallet-ios `ShieldedActivityItem` parity).
 *
 * @param outgoing it lowers the shielded balance: the row value is −principal.
 * @param signless a move between the wallet's own balances: the amount renders without
 *   a sign ([TxDisplayCacheEntry.signless]; the stored value keeps its sign).
 * @param routeRes the route pill ("Platform → Shielded", …; "Identity Shielded" for the
 *   identity's account, [withShieldedAccountOf]); null = the shortened destination address,
 *   else the balance's name. On a row a memo wins over it, except on an Identity Shielded
 *   receipt ([routeLabelOf]).
 * @param awaitsCorePayout an own withdrawal still in Platform's queue: "Pending" until
 *   its Core payout lands (unless the entry failed or is unknown).
 * @param showsIdentityId the detail names the funded identity (an identity registration).
 */
private data class ShieldedKindSpec(
    @StringRes val rowTitleRes: Int,
    @StringRes val detailTitleRes: Int,
    val iconType: Int,
    val iconBgType: Int,
    val outgoing: Boolean,
    val signless: Boolean,
    @StringRes val routeRes: Int?,
    @StringRes val fromBalanceRes: Int?,
    @StringRes val toBalanceRes: Int?,
    val destination: DestinationRole = DestinationRole.NONE,
    val awaitsCorePayout: Boolean = false,
    val showsIdentityId: Boolean = false
)

/**
 * A pool spend to someone else (or to a destination whose owner is unknown,
 * where only the sign is certain): "Sent", routed to the shortened recipient.
 */
private val SENT_TO_OTHER = ShieldedKindSpec(
    R.string.transaction_row_status_sent, R.string.transaction_details_amount_sent,
    TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = false,
    routeRes = null,
    fromBalanceRes = R.string.external_send_balance_name_shielded, toBalanceRes = null,
    destination = DestinationRole.COUNTERPARTY
)

/**
 * A Sent (3): the SDK records a payment to an Orchard address as one whatever paid it
 * — the pool, a Platform address (`shield_to`) or an identity
 * (`shield_from_identity_to`) — so it names no From balance.
 */
private val SENT_TO_SHIELDED_ADDRESS = SENT_TO_OTHER.copy(fromBalanceRes = null)

/**
 * A pool-funded top-up of someone else's identity (or one whose owner is unknown):
 * "Sent", to the identity's Base58 id.
 */
private val SENT_TO_IDENTITY = SENT_TO_OTHER.copy(destination = DestinationRole.IDENTITY)

/**
 * How [entry] renders given its counterparty's [ownership], or null for no
 * row. A ShieldedSpend (7) renders as the kind its target reads as
 * ([shieldedSpendTargetOf]): an Unshield, a Withdrawal, an identity funding
 * (the registration look when the identity is provably OWN — a create and a
 * top-up cannot be told apart — otherwise a send) or, to an Orchard address or
 * to no recorded target, an unresolved "Shielded Spend"; a self-transfer has no
 * row (it may be change of an own spend: no principal), and neither has a Sent (3)
 * or 7 from account 0 to its own default Orchard address [ownShieldedAddress]
 * ([isOwnShieldedAddressSpend]; from the identity's account, see [baseKindSpec]).
 */
private fun kindSpec(
    entry: ShieldedActivityEntry,
    ownership: CounterpartyOwnership,
    ownShieldedAddress: ByteArray?,
    ownTransfer: OwnShieldedTransferRole? = null
): ShieldedKindSpec? = when (ownTransfer) {
    is OwnShieldedTransferRole.Paid -> ownShieldedAccountTransferSpec(entry.accountIndex, ownTransfer.toAccount)
    OwnShieldedTransferRole.Received -> null
    null -> baseKindSpec(entry, ownership, ownShieldedAddress)?.let { spec ->
        if (isIdentityShieldedReceipt(entry)) {
            IDENTITY_SHIELDED_RECEIVED_OVERRIDE(spec)
        } else {
            spec.withShieldedAccountOf(entry)
        }
    }
}

/**
 * Whether [accountIndex] is an identity's shielded account (Identity Shielded): one of the
 * range the SDK reserves for identities ([ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE]
 * and up). The entry carries the account the SDK recorded it under. Pure.
 */
internal fun isIdentityShieldedAccount(accountIndex: Int): Boolean =
    accountIndex >= ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE

/** The balance name of the shielded account [accountIndex]: Shielded, or Identity Shielded. */
@StringRes
private fun shieldedBalanceNameRes(accountIndex: Int): Int =
    if (isIdentityShieldedAccount(accountIndex)) {
        R.string.username_pay_source_identity_shielded
    } else {
        R.string.external_send_balance_name_shielded
    }

/**
 * [this] with its shielded side named after the account the SDK recorded [entry] under
 * (MO-1269): an Identity Shielded entry's From / To "Shielded balance" reads "Identity
 * Shielded" (an unshield, withdrawal or top-up out of it, a shield into it), and so does its
 * route: the plain balance name, as its receipts and Core → Identity Shielded show it (there is
 * no two-sided text for it). A kind routed to its recipient's address keeps that. Every other
 * entry is unchanged.
 */
private fun ShieldedKindSpec.withShieldedAccountOf(entry: ShieldedActivityEntry): ShieldedKindSpec {
    if (!isIdentityShieldedAccount(entry.accountIndex)) return this
    val shielded = R.string.external_send_balance_name_shielded
    val name = shieldedBalanceNameRes(entry.accountIndex)
    return copy(
        routeRes = routeRes?.let { name },
        fromBalanceRes = if (fromBalanceRes == shielded) name else fromBalanceRes,
        toBalanceRes = if (toBalanceRes == shielded) name else toBalanceRes
    )
}

/**
 * A move between the wallet's own two shielded accounts (Shielded ↔ Identity Shielded,
 * [ownShieldedAccountTransfers]): one "Internal Transfer", unsigned, From / To and the route
 * named after the two accounts. It never leaves the pool.
 */
private fun ownShieldedAccountTransferSpec(fromAccount: Int, toAccount: Int) = ShieldedKindSpec(
    R.string.transaction_row_internal_transfer, R.string.transaction_row_internal_transfer,
    TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = true,
    routeRes = ownShieldedAccountTransferRouteRes(fromAccount, toAccount),
    fromBalanceRes = shieldedBalanceNameRes(fromAccount),
    toBalanceRes = shieldedBalanceNameRes(toAccount)
)

/** The route of a move between two own shielded accounts; "Shielded" between two of the same kind. */
@StringRes
private fun ownShieldedAccountTransferRouteRes(fromAccount: Int, toAccount: Int): Int {
    val fromIdentity = isIdentityShieldedAccount(fromAccount)
    return when {
        fromIdentity == isIdentityShieldedAccount(toAccount) -> R.string.transaction_route_shielded
        fromIdentity -> R.string.transaction_route_identity_shielded_to_shielded
        else -> R.string.transaction_route_shielded_to_identity_shielded
    }
}

/** The part an entry plays in a move between the wallet's own shielded accounts. */
sealed interface OwnShieldedTransferRole {
    /** The paying entry: it renders the move, to [toAccount]. */
    data class Paid(val toAccount: Int) : OwnShieldedTransferRole

    /** The receiving account's Received (2) of the same note: no row of its own. */
    data object Received : OwnShieldedTransferRole
}

/**
 * The moves between the wallet's own shielded accounts in [entries] (MO-1269), by row id
 * ([shieldedHistoryRowId]) — found from the SDK's own per-account records, no address read:
 * the SDK records such a transfer twice, as the paying account's send and as the receiving
 * account's Received (2) of the paid note (decrypted with that account's incoming key:
 * provably the wallet's own).
 *
 * The send must provably be a spend of the paying account's own shielded notes: a Sent (3) or
 * a ShieldedSpend (7) to an Orchard address that records the nullifiers of the notes it spent
 * ([ShieldedActivityEntry.spentNullifiers]) and whose [ShieldedActivityEntry.noteCmxs] list
 * every output it can see, the paid note included. A shield that pays an Orchard address from
 * Platform or an identity (an External Send to the user's own Identity Shielded address) is a
 * Sent too, but spends no notes: it is never linked and keeps its funding-neutral row.
 *
 * A Received of one account whose notes are ALL among the outputs of exactly one such send of
 * ANOTHER account, and whose amount is that send's whole principal, is that send's other half.
 * A smaller Received is not: a restore merges the sends of one block into one, so the rest may
 * have paid someone else, and an own move must never hide it. A Received linked to several
 * sends, or a send linked by several Receiveds, is left as it is (never guessed), as is
 * everything when the receiving half is not recorded yet (except as below), or
 * the send's spent notes could not be linked (a restored send the SDK found no nullifiers for),
 * or the send recorded no principal (its own row could not show the move: both halves would
 * vanish).
 *
 * A move needs no receiving half to be known as one when it pays the other account's own
 * default address: out of the identity's account to [ownShieldedAddress] (account 0's), or out of
 * account 0 to one of [identityShieldedAddresses] (its identity accounts', by account index;
 * [mayPayIdentityShielded]). None matches nothing. So it shows with its status while pending and
 * after it failed, when there is no Received. Only for a send the SDK recorded as it was made
 * ([isRecordedLive]), whose principal is that one payment's: a restored one may be several
 * merged. A private payment from Shielded to the user's own username pays that same address: it
 * is this move too, and keeps its memo.
 *
 * The predicate is this one function's, so History rows, the row sync's duplicate
 * exclusion and the detail sheet agree. Pure.
 */
internal fun ownShieldedAccountTransfers(
    entries: List<ShieldedActivityEntry>,
    ownShieldedAddress: ByteArray? = null,
    identityShieldedAddresses: Map<Int, ByteArray> = emptyMap()
): Map<String, OwnShieldedTransferRole> {
    // Each visible output commitment → the note-spending sends that list it.
    val sendsByCmx = HashMap<String, MutableList<ShieldedActivityEntry>>()
    for (send in entries) {
        if (!isNoteSpendingOrchardSend(send)) continue
        noteCmxSetOf(send)?.forEach { cmx -> sendsByCmx.getOrPut(cmx) { ArrayList(1) } += send }
    }
    val links = mutableListOf<Pair<ShieldedActivityEntry, ShieldedActivityEntry>>()
    for (receipt in entries) {
        if (receipt.kindTag != ShieldedActivityKindTag.RECEIVED) continue
        val cmxs = noteCmxSetOf(receipt) ?: continue
        // The sends of another account that list EVERY note of the receipt.
        var paying: Set<ShieldedActivityEntry>? = null
        for (cmx in cmxs) {
            val listing = sendsByCmx[cmx].orEmpty().filterTo(HashSet()) { it.accountIndex != receipt.accountIndex }
            paying = paying?.intersect(listing) ?: listing
            if (paying.isEmpty()) break
        }
        paying?.singleOrNull()?.let { send -> links += send to receipt }
    }
    val roles = HashMap<String, OwnShieldedTransferRole>()
    for ((send, receiptsOfSend) in links.groupBy({ it.first }, { it.second })) {
        val receipt = receiptsOfSend.singleOrNull() ?: continue
        if (receipt.amountCredits != send.amountCredits) continue
        roles[shieldedHistoryRowId(send.accountIndex, send.id)] = OwnShieldedTransferRole.Paid(receipt.accountIndex)
        roles[shieldedHistoryRowId(receipt.accountIndex, receipt.id)] = OwnShieldedTransferRole.Received
    }
    for (send in entries) {
        if (!isRecordedLive(send) || !isNoteSpendingOrchardSend(send)) continue
        val toAccount = when {
            isIdentityShieldedAccount(send.accountIndex) && isOwnShieldedAddressSpend(send, ownShieldedAddress) ->
                ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT
            mayPayIdentityShielded(send) ->
                identityShieldedAddresses.entries.firstOrNull { isOwnShieldedAddressSpend(send, it.value) }?.key
            else -> null
        } ?: continue
        roles.putIfAbsent(shieldedHistoryRowId(send.accountIndex, send.id), OwnShieldedTransferRole.Paid(toAccount))
    }
    return roles
}

/**
 * Whether [entry] can be a move out of Shielded into an identity's account that
 * [ownShieldedAccountTransfers] knows by its address alone: a send of account 0's own notes that
 * the SDK recorded as it was made. Only then are those addresses read. Pure.
 */
internal fun mayPayIdentityShielded(entry: ShieldedActivityEntry): Boolean =
    entry.accountIndex == ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT &&
        isRecordedLive(entry) &&
        isNoteSpendingOrchardSend(entry)

/**
 * Whether the SDK recorded [entry] when the operation ran, not from a scan of the chain: only
 * then does it have a record time. Pure.
 */
private fun isRecordedLive(entry: ShieldedActivityEntry): Boolean = entry.timestampMs > 0

/**
 * Whether [entry] pays an Orchard address ([paysOrchardAddress]) by spending its account's own
 * shielded notes — outgoing, with at least one well-formed spent nullifier recorded — and
 * records the principal its row shows. Pure.
 */
private fun isNoteSpendingOrchardSend(entry: ShieldedActivityEntry): Boolean {
    val nullifiers = entry.spentNullifiers
    return paysOrchardAddress(entry) &&
        entry.direction == ShieldedActivityDirection.OUT &&
        // The send must render the move itself: its recorded principal. A send with none (a
        // restored ShieldedSpend, or a Sent whose amount only notes could rebuild) is not
        // linked, so its receipt is never hidden behind a row that may not show.
        entry.amountCredits > 0 &&
        nullifiers.isNotEmpty() &&
        nullifiers.size % NULLIFIER_BYTES == 0
}

/**
 * Whether [entry] provably spent none of its account's notes: the SDK recorded it as it was made,
 * with every note it spent, and lists none (a shield paid by Platform or an identity). On a
 * restored entry an empty list only means that the scan could not link the notes, and a
 * malformed one proves nothing: unknown, so false. Pure.
 */
private fun isKnownToSpendNoNotes(entry: ShieldedActivityEntry): Boolean =
    isRecordedLive(entry) && entry.spentNullifiers.isEmpty()

/** Byte length of one nullifier in [ShieldedActivityEntry.spentNullifiers]. */
private const val NULLIFIER_BYTES = 32

/** [entry]'s note commitments as lowercase wire hex, or null when it links none or the list is malformed. */
private fun noteCmxSetOf(entry: ShieldedActivityEntry): Set<String>? {
    val cmxs = entry.noteCmxs
    if (cmxs.isEmpty() || cmxs.size % NOTE_CMX_BYTES != 0) return null
    return (0 until cmxs.size / NOTE_CMX_BYTES)
        .mapTo(HashSet()) { i -> wireHexOf(cmxs.copyOfRange(i * NOTE_CMX_BYTES, (i + 1) * NOTE_CMX_BYTES)) }
}

/**
 * A Received (2) into an account other than the default Shielded one (account
 * [ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT]): the wallet's other shielded account is its identity's
 * (Identity Shielded), so the receipt says where it landed and is never mistaken for one into
 * the Shielded balance. It names no payer: a shielded receipt carries none.
 */
internal fun isIdentityShieldedReceipt(entry: ShieldedActivityEntry): Boolean =
    entry.kindTag == ShieldedActivityKindTag.RECEIVED &&
        entry.accountIndex != ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT

private val IDENTITY_SHIELDED_RECEIVED_OVERRIDE: (ShieldedKindSpec) -> ShieldedKindSpec = { spec ->
    spec.copy(
        routeRes = R.string.username_pay_source_identity_shielded,
        toBalanceRes = R.string.username_pay_source_identity_shielded
    )
}

/**
 * How an entry that is no known move between the own shielded accounts renders. A send to
 * account 0's own default address has no row, except one the identity's account recorded that is
 * not known to have spent no notes ([isKnownToSpendNoNotes]): a restored one
 * [ownShieldedAccountTransfers] did not link may include a payment to someone else in the same
 * block, so it shows as any other send rather than vanish. Its receipt then keeps its own row.
 */
private fun baseKindSpec(
    entry: ShieldedActivityEntry,
    ownership: CounterpartyOwnership,
    ownShieldedAddress: ByteArray?
): ShieldedKindSpec? =
    if (isOwnShieldedAddressSpend(entry, ownShieldedAddress) &&
        !(isIdentityShieldedAccount(entry.accountIndex) && !isKnownToSpendNoNotes(entry))
    ) {
        null
    } else if (entry.kindTag == ShieldedActivityKindTag.SHIELDED_SPEND) {
        when (shieldedSpendTargetOf(entry)) {
            ShieldedSpendTarget.PLATFORM_ADDRESS -> kindSpec(ShieldedActivityKindTag.UNSHIELD, ownership)
            ShieldedSpendTarget.CORE_SCRIPT -> kindSpec(ShieldedActivityKindTag.WITHDRAWAL, ownership)
            ShieldedSpendTarget.IDENTITY ->
                if (ownership.isOwn()) fixedKindSpec(ShieldedActivityKindTag.IDENTITY_CREATE) else SENT_TO_IDENTITY
            ShieldedSpendTarget.SHIELDED_ADDRESS, ShieldedSpendTarget.UNRESOLVED -> unresolvedShieldedSpend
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
 * top-up (9) that is not provably OWN renders as a send ([SENT_TO_OTHER],
 * [SENT_TO_IDENTITY]) — its value is the same either way, only the
 * internal-move label would be wrong.
 */
private fun kindSpec(kindTag: Int, ownership: CounterpartyOwnership): ShieldedKindSpec? = when (kindTag) {
    ShieldedActivityKindTag.UNSHIELD -> if (ownership.isOwn()) unshieldToOwn else SENT_TO_OTHER
    ShieldedActivityKindTag.IDENTITY_TOP_UP -> if (ownership.isOwn()) topUpOwn else SENT_TO_IDENTITY
    ShieldedActivityKindTag.WITHDRAWAL -> when (ownership) {
        CounterpartyOwnership.OWN -> withdrawalToOwnCore
        CounterpartyOwnership.EXTERNAL -> WITHDRAWAL_TO_OTHER
        CounterpartyOwnership.OWN_PAID_ON_CORE, CounterpartyOwnership.UNKNOWN -> null
    }
    else -> fixedKindSpec(kindTag)
}

private fun CounterpartyOwnership.isOwn() =
    this == CounterpartyOwnership.OWN || this == CounterpartyOwnership.OWN_PAID_ON_CORE

/**
 * A withdrawal to someone else's Core address: "Sent", but its sheet names the
 * recorded gross as the amount WITHDRAWN — the recipient got that or that less the
 * asset unlock's Core fee, depending on the protocol version that paid it, which
 * the entry does not record.
 */
private val WITHDRAWAL_TO_OTHER = SENT_TO_OTHER.copy(detailTitleRes = R.string.transaction_details_amount_withdrawn)

/**
 * An own withdrawal still in Platform's queue (the payout has no L1 row yet):
 * an internal transfer, "Pending" until the payout lands. Its sheet names the
 * recorded gross as the amount withdrawn (see [WITHDRAWAL_TO_OTHER]).
 */
private val withdrawalToOwnCore = ShieldedKindSpec(
    R.string.transaction_row_internal_transfer, R.string.transaction_details_amount_withdrawn,
    TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = true,
    routeRes = R.string.transaction_route_shielded_to_transparent,
    fromBalanceRes = R.string.external_send_balance_name_shielded,
    toBalanceRes = R.string.external_send_balance_name_core,
    destination = DestinationRole.OWN,
    awaitsCorePayout = true
)

private val unshieldToOwn = ShieldedKindSpec(
    R.string.transaction_row_unshielded, R.string.transaction_row_unshielded,
    TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = true,
    routeRes = R.string.transaction_route_shielded_to_platform,
    fromBalanceRes = R.string.external_send_balance_name_shielded,
    toBalanceRes = R.string.external_send_balance_name_platform,
    destination = DestinationRole.OWN
)

/** An own identity top-up paid from the pool (no dashwallet-ios equivalent): a signed spend. */
private val topUpOwn = ShieldedKindSpec(
    R.string.transaction_row_identity_top_up, R.string.transaction_row_identity_top_up,
    TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = false,
    routeRes = R.string.transaction_route_shielded,
    fromBalanceRes = R.string.external_send_balance_name_shielded,
    toBalanceRes = R.string.external_send_balance_name_identity
)

/**
 * A restored spend whose operation type is unknown: to an Orchard address, or with
 * no recorded target. Its amount is as recorded (a rho-linked one's includes the
 * fee, which is not split out: no fee is recorded for it); with none recorded it
 * has no row — never rebuilt from notes ([reconstructedPrincipalCredits]).
 */
private val unresolvedShieldedSpend = ShieldedKindSpec(
    R.string.transaction_row_shielded_spend, R.string.transaction_row_shielded_spend,
    TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = false,
    routeRes = R.string.transaction_route_shielded,
    fromBalanceRes = R.string.external_send_balance_name_shielded, toBalanceRes = null,
    destination = DestinationRole.COUNTERPARTY
)

/** The kinds whose rendering does not depend on ownership. */
private fun fixedKindSpec(kindTag: Int): ShieldedKindSpec? = when (kindTag) {
    ShieldedActivityKindTag.SHIELD -> ShieldedKindSpec(
        R.string.transaction_row_shielded, R.string.transaction_row_shielded,
        TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = false, signless = true,
        routeRes = R.string.transaction_route_platform_to_shielded,
        fromBalanceRes = R.string.external_send_balance_name_platform,
        toBalanceRes = R.string.external_send_balance_name_shielded
    )
    ShieldedActivityKindTag.RECEIVED -> ShieldedKindSpec(
        R.string.transaction_row_status_received, R.string.transaction_details_amount_received,
        TxDisplayCacheEntry.ICON_RECEIVED, TxDisplayCacheEntry.BG_RECEIVED, outgoing = false, signless = false,
        routeRes = R.string.transaction_route_shielded,
        fromBalanceRes = null, toBalanceRes = null
    )
    ShieldedActivityKindTag.SENT -> SENT_TO_SHIELDED_ADDRESS
    ShieldedActivityKindTag.IDENTITY_CREATE -> ShieldedKindSpec(
        R.string.transaction_row_identity_registration, R.string.transaction_row_identity_registration,
        TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT, outgoing = true, signless = false,
        routeRes = R.string.transaction_route_shielded,
        fromBalanceRes = null, toBalanceRes = null,
        showsIdentityId = true
    )
    ShieldedActivityKindTag.SHIELD_FROM_IDENTITY -> ShieldedKindSpec(
        R.string.transaction_row_shielded, R.string.transaction_row_shielded,
        TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT, outgoing = false, signless = true,
        routeRes = R.string.transaction_route_identity_to_shielded,
        fromBalanceRes = R.string.external_send_balance_name_identity,
        toBalanceRes = R.string.external_send_balance_name_shielded
    )
    else -> null
}

/** Why [planShieldedHistoryRowOrSkip] produced no row (value-free, loggable). */
enum class ShieldedRowSkip {
    /**
     * De-dup (Core tx row), no honest amount, a self-transfer (including account 0's send to
     * its own default Orchard address, [isOwnShieldedAddressSpend]) or unknown
     * kind — by design.
     */
    KIND_NOT_SHOWN,

    /**
     * An outgoing kind with no principal: the SDK recorded none and no known note
     * value rebuilds it ([reconstructedPrincipalCredits]; only a Sent (3) is rebuilt).
     */
    AMOUNT_UNKNOWN,

    /** A withdrawal whose destination's owner is unknown: skipped rather than risk a double count. */
    OWNERSHIP_UNKNOWN,

    /**
     * The receiving half of a move between the wallet's own shielded accounts
     * ([ownShieldedAccountTransfers]): the paying half's row shows the move.
     */
    OWN_ACCOUNT_TRANSFER,

    /**
     * A Received (2) that is the restore scan's re-record of one of the wallet's
     * own Core → Shielded asset locks to itself, whose L1 row already shows it
     * ([ownShieldReceivedDuplicates]).
     */
    OWN_SHIELD_DUPLICATE
}

/** Result of planning one entry: a row, or the reason there is none. */
sealed class ShieldedRowPlan {
    data class Row(val entry: TxDisplayCacheEntry) : ShieldedRowPlan()
    data class Skipped(val reason: ShieldedRowSkip) : ShieldedRowPlan()
}

/**
 * The principal of [entry] in credits: the SDK's recorded amount when positive,
 * otherwise rebuilt from the notes its [ShieldedActivityEntry.noteCmxs] link —
 * the wallet's own notes for an incoming kind, and for an [outgoing] one only a
 * Sent (3), from the OVK-recovered outgoing notes (the note it paid; its own notes
 * there are change). Every other outgoing kind — an unshield, a withdrawal, an
 * identity funding, a ShieldedSpend (7) whatever its target — pays something that
 * is not a note (or, for a 7 to an Orchard address, a note its recovered change
 * cannot be told apart from), so its outgoing notes are never what left the wallet:
 * null. Null too when nothing rebuilds a positive value (or the sum overflows).
 * Pure.
 */
internal fun reconstructedPrincipalCredits(
    entry: ShieldedActivityEntry,
    outgoing: Boolean,
    noteValues: ShieldedNoteValues
): Long? {
    if (entry.amountCredits > 0) return entry.amountCredits
    if (outgoing && entry.kindTag != ShieldedActivityKindTag.SENT) return null
    val values = if (outgoing) noteValues.outgoing else noteValues.own
    val cmxs = entry.noteCmxs
    if (values.isEmpty() || cmxs.isEmpty() || cmxs.size % NOTE_CMX_BYTES != 0) return null
    var sum = 0L
    for (i in 0 until cmxs.size / NOTE_CMX_BYTES) {
        val value = values[wireHexOf(cmxs.copyOfRange(i * NOTE_CMX_BYTES, (i + 1) * NOTE_CMX_BYTES))] ?: continue
        if (value <= 0) continue
        sum = try {
            Math.addExact(sum, value)
        } catch (e: ArithmeticException) {
            return null
        }
    }
    return sum.takeIf { it > 0 }
}

/**
 * The principal of [entry] in duffs (floored from credits), or null when an
 * [outgoing] kind has none ([ShieldedRowSkip.AMOUNT_UNKNOWN]). Principal only:
 * a fee is never added (dashwallet-ios parity) — it is shown, when known, in
 * the detail sheet. A Withdrawal (5) shows the GROSS it recorded, as the amount
 * withdrawn: from protocol v14 Platform carves the asset unlock's Core fee out of
 * it, before v14 the whole gross pays out, and the entry does not say which
 * version paid it — so no recipient amount or fee split is invented. An incoming
 * kind with no rebuildable amount keeps its recorded 0.
 */
private fun principalDuffsOrNull(entry: ShieldedActivityEntry, outgoing: Boolean, noteValues: ShieldedNoteValues): Long? {
    val credits = reconstructedPrincipalCredits(entry, outgoing, noteValues)
        ?: return if (outgoing) null else 0L
    return creditsToDash(credits).duffs
}

/**
 * The row's trailing status: "Pending" / "Failed" / "Unknown" from the SDK's
 * status, none once confirmed — except an own withdrawal still awaiting its
 * Core payout, which stays "Pending" (unless failed or unknown).
 */
@StringRes
private fun rowStatusRes(entry: ShieldedActivityEntry, spec: ShieldedKindSpec): Int? = when (entry.status) {
    ShieldedActivityStatus.FAILED -> R.string.transaction_row_status_failed
    ShieldedActivityStatus.UNKNOWN -> R.string.transaction_row_status_unknown
    ShieldedActivityStatus.PENDING -> R.string.transaction_row_status_pending
    ShieldedActivityStatus.CONFIRMED -> if (spec.awaitsCorePayout) R.string.transaction_row_status_pending else null
}

/** A long address shortened for a row pill: the first and last six characters. */
internal fun shortenForRow(address: String): String = shortenMiddle(address, ROW_PILL_KEEP)

/** A long value shortened for a copyable detail row: the first and last eight characters. */
fun shortenForDetail(value: String): String = shortenMiddle(value, DETAIL_ROW_KEEP)

private const val ROW_PILL_KEEP = 6
private const val DETAIL_ROW_KEEP = 8

private fun shortenMiddle(value: String, keep: Int): String =
    if (value.length <= 2 * keep + 1) value else value.take(keep) + "…" + value.takeLast(keep)

/**
 * The route pill of a row of [spec] (dashwallet-ios `detailsText`): the memo when
 * there is one, else the kind's route, else the shortened [destinationAddress],
 * else the name of the entry's shielded balance. An Identity Shielded receipt
 * ([isIdentityShieldedReceipt]) always shows its route: the payer writes the memo, and it must
 * not hide which balance the funds landed in. Its sheet shows the memo ([platformActivityTypeText]).
 */
private fun routeLabelOf(
    spec: ShieldedKindSpec,
    entry: ShieldedActivityEntry,
    destinationAddress: String?,
    resolveString: (Int) -> String
): String =
    entry.memo?.takeIf { it.isNotBlank() && !isIdentityShieldedReceipt(entry) }
        ?: spec.routeRes?.let(resolveString)
        ?: destinationAddress?.let(::shortenForRow)
        ?: resolveString(shieldedRouteRes(isIdentityShieldedAccount(entry.accountIndex)))

/** The plain route of an entry with no other text: the name of its shielded balance. */
@StringRes
private fun shieldedRouteRes(identityShielded: Boolean): Int =
    if (identityShielded) R.string.username_pay_source_identity_shielded else R.string.transaction_route_shielded

/**
 * The recipient a row of [spec] names (its route pill and the sheet's copyable "To"
 * row): the counterparty's [destinationAddress], or the funded identity's Base58 id
 * (the encoding of the sheet's Identity ID row) for [DestinationRole.IDENTITY]; null
 * when the kind names none or it is unknown. Address data: never log the result.
 */
private fun shownDestinationOf(spec: ShieldedKindSpec, entry: ShieldedActivityEntry, destinationAddress: String?): String? =
    when (spec.destination) {
        DestinationRole.COUNTERPARTY -> destinationAddress
        DestinationRole.IDENTITY -> entry.identityId.takeIf { it.size == IDENTITY_ID_BYTES }?.let { Base58.encode(it) }
        DestinationRole.NONE, DestinationRole.OWN -> null
    }

/** Mainnet's DIP-18 HRP; every other network uses [TESTNET_DISPLAY_HRP]. */
private const val MAINNET_DISPLAY_HRP = "dash"
private const val TESTNET_DISPLAY_HRP = "tdash"

/**
 * The display address of [entry]'s counterparty on [params]'s network, or null
 * when it has none or it does not decode: a 43-byte Orchard address → bech32m
 * (type 0x10, DIP-0018), a 21-byte serialized Platform address → bech32m
 * (P2PKH 0xb0 / P2SH 0x80), anything else → a Core script's Base58 address
 * ([decodeCoreScriptAddress]). Address data: never log the result. Pure.
 */
fun counterpartyDisplayAddress(entry: ShieldedActivityEntry, params: NetworkParameters): String? {
    val counterparty = entry.counterparty
    if (counterparty.isEmpty()) return null
    val hrp = if (params.id == NetworkParameters.ID_MAINNET) MAINNET_DISPLAY_HRP else TESTNET_DISPLAY_HRP
    if (counterparty.size == ORCHARD_ADDRESS_BYTES) return encodeOrchardAddress(counterparty, hrp)
    platformAddressHashOf(counterparty)?.let { hash ->
        val typeByte = if (counterparty[0].toInt() == 0) PLATFORM_P2PKH_TYPE_BYTE else PLATFORM_P2SH_TYPE_BYTE
        return Bech32m.encode(hrp, byteArrayOf(typeByte.toByte()) + hash)
    }
    return decodeCoreScriptAddress(counterparty, params)
}

/**
 * Plan the Home history row for one shielded activity entry — pure.
 *
 * The value is the PRINCIPAL, signed by direction (−principal for an outgoing
 * kind, +principal otherwise) and never includes the fee; an internal move
 * keeps that signed value and is flagged [TxDisplayCacheEntry.signless] so it
 * renders without a sign. An outgoing kind with no recorded principal takes
 * the value of its linked notes ([reconstructedPrincipalCredits],
 * [noteValues]) or gets no row. The status is "Pending" / "Failed" / "Unknown"
 * ([rowStatusRes]); a failed entry also carries [TxDisplayCacheEntry.hasErrors]
 * (struck-through amount: it moved nothing). The route pill is
 * [routeLabelOf] ([destinationAddress] = [counterpartyDisplayAddress], null
 * when unknown). An entry whose time is unknown gets the
 * [unknownDateSortTime] sentinel, ordered by [minNotePosition]
 * ([minNotePositionOf]; null when no own note is linked). A send to
 * [ownShieldedAddress] (the wallet's raw default Orchard address, read whenever the
 * entry [paysOrchardAddress]) from account 0 is a self-transfer: no row
 * ([isOwnShieldedAddressSpend]).
 */
internal fun planShieldedHistoryRowOrSkip(
    entry: ShieldedActivityEntry,
    ownership: CounterpartyOwnership,
    resolveString: (Int) -> String,
    minNotePosition: Long? = null,
    destinationAddress: String? = null,
    noteValues: ShieldedNoteValues = ShieldedNoteValues.EMPTY,
    ownShieldedAddress: ByteArray? = null,
    firstSeenMs: Long? = null,
    tipRecipient: ShieldedTipRecipient? = null,
    ownTransfer: OwnShieldedTransferRole? = null
): ShieldedRowPlan {
    val spec = kindSpec(entry, ownership, ownShieldedAddress, ownTransfer)
        ?: return ShieldedRowPlan.Skipped(
            if (ownTransfer == OwnShieldedTransferRole.Received) {
                ShieldedRowSkip.OWN_ACCOUNT_TRANSFER
            } else if (isWithdrawalLike(entry) && ownership == CounterpartyOwnership.UNKNOWN) {
                ShieldedRowSkip.OWNERSHIP_UNKNOWN
            } else {
                ShieldedRowSkip.KIND_NOT_SHOWN
            }
        )
    val principal = principalDuffsOrNull(entry, spec.outgoing, noteValues)
        ?: return ShieldedRowPlan.Skipped(ShieldedRowSkip.AMOUNT_UNKNOWN)
    val shownAddress = shownDestinationOf(spec, entry, destinationAddress)
    // A private payment to a username: named from the app's own record of whom it paid, by the
    // address it went to ([tipRecipientFor]); no record, the generic "Sent".
    val named = tipRecipient?.takeIf { ownTransfer == null && isNameableTipSend(entry) }
    return ShieldedRowPlan.Row(
        TxDisplayCacheEntry(
            rowId = shieldedHistoryRowId(entry.accountIndex, entry.id),
            title = if (named != null) {
                String.format(resolveString(R.string.shielded_history_sent_to), named.shownName)
            } else {
                resolveString(spec.rowTitleRes)
            },
            valueSatoshis = if (spec.outgoing) -principal else principal,
            iconType = spec.iconType,
            iconBgType = spec.iconBgType,
            statusText = rowStatusRes(entry, spec)?.let(resolveString) ?: "",
            comment = "",
            transactionAmount = 1,
            time = historyRowTime(entry, minNotePosition, firstSeenMs),
            hasErrors = entry.status == ShieldedActivityStatus.FAILED,
            service = null,
            swapStatus = null,
            exchangeRateFiatCode = null,
            exchangeRateFiatValue = null,
            contactUsername = null,
            contactDisplayName = null,
            contactAvatarUrl = null,
            // The recipient's profile lists the payments to them by this id. Never the
            // username columns: a row with them renders as a Core contact row (the name
            // alone), not as "Sent to <name>".
            contactUserId = named?.identityId,
            // A move between the two own shielded accounts stays in the pool: both sides.
            filterFlags = shieldedRowFilterFlags(
                if (ownTransfer != null) ShieldedActivityDirection.INTERNAL else entry.direction,
                spec.outgoing
            ),
            customIconId = null,
            source = TxDisplayCacheEntry.SOURCE_SHIELDED,
            routeLabel = routeLabelOf(spec, entry, shownAddress, resolveString),
            signless = spec.signless
        )
    )
}

/**
 * The Home filter categories of a shielded-activity row (dashwallet-ios
 * `passesShieldedFilter`): only the shielded ones, never plain Sent/Received, which mean
 * Core movements. A self-transfer inside the pool ([ShieldedActivityDirection.INTERNAL])
 * is both; otherwise the side the row's sign shows: [outgoing] (the pool balance went
 * down) is Shielded sent, anything else Shielded received. A move between the pool and
 * another own balance therefore takes the pool's side (a Platform → Shielded shield is
 * Shielded received, an own unshield Shielded sent), as on iOS. Pure.
 */
internal fun shieldedRowFilterFlags(direction: ShieldedActivityDirection, outgoing: Boolean): Int = when {
    direction == ShieldedActivityDirection.INTERNAL ->
        TxDisplayCacheEntry.FLAG_SHIELDED_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED
    outgoing -> TxDisplayCacheEntry.FLAG_SHIELDED_SENT
    else -> TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED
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
 * position ([minNotePositionOf]); [destinationAddress] each entry's
 * [counterpartyDisplayAddress]; [noteValues] the note evidence for entries with
 * no recorded principal; [ownShieldedAddress] the wallet's raw default Orchard
 * address ([isOwnShieldedAddressSpend]; the caller reads it whenever an entry
 * [paysOrchardAddress]); [identityShieldedAddresses] its identity accounts', read when an entry
 * [mayPayIdentityShielded]. Duplicate keys keep the first entry.
 */
internal fun planShieldedHistoryRows(
    entries: List<ShieldedActivityEntry>,
    ownership: (ShieldedActivityEntry) -> CounterpartyOwnership,
    resolveString: (Int) -> String,
    ownShieldDuplicates: Set<String> = emptySet(),
    minNotePosition: (ShieldedActivityEntry) -> Long? = { null },
    destinationAddress: (ShieldedActivityEntry) -> String? = { null },
    noteValues: ShieldedNoteValues = ShieldedNoteValues.EMPTY,
    ownShieldedAddress: ByteArray? = null,
    firstSeenMs: (ShieldedActivityEntry) -> Long? = { null },
    tipRecipient: (ShieldedActivityEntry) -> ShieldedTipRecipient? = { null },
    identityShieldedAddresses: Map<Int, ByteArray> = emptyMap()
): ShieldedHistoryPlan {
    val rows = LinkedHashMap<String, TxDisplayCacheEntry>()
    val skipped = HashMap<ShieldedRowSkip, Int>()
    val ownTransfers = ownShieldedAccountTransfers(entries, ownShieldedAddress, identityShieldedAddresses)
    for (entry in entries) {
        if (shieldedHistoryRowId(entry.accountIndex, entry.id) in ownShieldDuplicates) {
            skipped.merge(ShieldedRowSkip.OWN_SHIELD_DUPLICATE, 1, Int::plus)
            continue
        }
        val plan = planShieldedHistoryRowOrSkip(
            entry,
            ownership(entry),
            resolveString,
            minNotePosition(entry),
            destinationAddress(entry),
            noteValues,
            ownShieldedAddress,
            firstSeenMs(entry),
            tipRecipient(entry),
            ownTransfers[shieldedHistoryRowId(entry.accountIndex, entry.id)]
        )
        when (plan) {
            is ShieldedRowPlan.Row -> rows.putIfAbsent(plan.entry.rowId, plan.entry)
            is ShieldedRowPlan.Skipped -> skipped.merge(plan.reason, 1, Int::plus)
        }
    }
    return ShieldedHistoryPlan(rows.values.toList(), skipped)
}

// ── Detail sheet model ────────────────────────────────────────────────

/**
 * What the transaction-detail sheet shows for a shielded-activity row
 * (`TransactionResultViewBinder.bindPlatformActivityDetail`; dashwallet-ios
 * `ShieldedActivityDetailsView` parity). Amounts are duffs floored from credits.
 *
 * @param principalDuffs |principal| (fees excluded) — the Home row's amount. A
 *   withdrawal's is the recorded gross, titled as the amount withdrawn.
 * @param outgoing true when the entry lowered the shielded balance ("−" sign).
 * @param signless an internal move: the amount is shown without a sign.
 * @param feeDuffs the fee, or null when the SDK recorded none (no fee row; the
 *   sheet also hides a zero fee). The recorded pool fee only: a withdrawal's asset
 *   unlock Core fee, when its protocol version took one, is inside its gross.
 * @param timestampMs the record time, or `<= 0` when unknown (shown as such).
 * @param statusRes "Pending" / "Failed" / "Unknown" / "Confirmed".
 * @param routeRes the kind's route ("Platform → Shielded", …), or null when it has none and
 *   the Type text is chosen from the rest of the detail ([platformActivityTypeText]).
 * @param fromBalanceRes / [toBalanceRes] balance names for the From / To rows;
 *   null where the kind names none.
 * @param toAddress the counterparty's full address, or a funded foreign identity's
 *   Base58 id — a copyable "To" row (it replaces [toBalanceRes]); null when unknown
 *   or not the kind's destination.
 * @param ownAddress the full address of the wallet's own destination (own
 *   unshield / withdrawal) — a copyable "Address" row.
 * @param blockHeight the Platform block height, or null when unknown.
 * @param identityId the registered identity (Base58) — a copyable "Identity ID" row.
 * @param restoredSpend a ShieldedSpend (7): the sheet adds the restore note.
 * @param toRecipient whom a private payment to a username paid, from the app's own record
 *   ([tipRecipientFor], the record History names the row "Sent to <name>" by); null for every
 *   other entry, and when the record could not be read. The sheet's To row then names the
 *   recipient and [toAddress] moves to its own copyable "Address" row.
 * @param shieldedTransfer a payment within the pool ([isShieldedTransfer]): a Received (2), a
 *   Sent (3) or a ShieldedSpend (7) to an Orchard address. The sheet's top icon is then the
 *   shield, not the direction arrow (the History row keeps [iconType]).
 * @param identityShielded the entry is of an Identity Shielded account ([isIdentityShieldedAccount]);
 *   a payment to a username names that balance in Type (a Sent has no [fromBalanceRes]).
 */
data class PlatformActivityDetail(
    @StringRes val titleRes: Int,
    val iconType: Int,
    val principalDuffs: Long,
    val outgoing: Boolean,
    val signless: Boolean,
    val feeDuffs: Long?,
    val timestampMs: Long,
    @StringRes val statusRes: Int,
    val memo: String?,
    @StringRes val routeRes: Int?,
    @StringRes val fromBalanceRes: Int?,
    @StringRes val toBalanceRes: Int?,
    val toAddress: String? = null,
    val ownAddress: String? = null,
    val blockHeight: Long? = null,
    val identityId: String? = null,
    val restoredSpend: Boolean = false,
    val toRecipient: ShieldedTipRecipient? = null,
    val shieldedTransfer: Boolean = false,
    val identityShielded: Boolean = false
) {
    /** Value-free: a detail carries amounts, addresses, ids and a memo, which must never reach a log. */
    override fun toString(): String = "PlatformActivityDetail(titleRes=$titleRes, statusRes=$statusRes)"
}

/**
 * This detail dated by its Home row's [rowTime] when the entry itself is undated: a receipt the
 * app dated by when it first saw it (MO-1248). A row time that is no date (the unknown-date
 * sentinel, or none) leaves it undated. Pure.
 */
fun PlatformActivityDetail.datedBy(rowTime: Long?): PlatformActivityDetail =
    if (timestampMs <= 0 && rowTime != null && rowTime > 0) copy(timestampMs = rowTime) else this

/**
 * The sheet's "Type" text: the memo when there is one, else the route, else the
 * shortened destination, else the shielded balance's name. This is the Home row's route pill,
 * except that:
 * - an Identity Shielded receipt's memo shows only here (its To row names the balance);
 * - a payment with a recorded recipient ([PlatformActivityDetail.toRecipient]) shows the name of
 *   the balance it was paid from ([PlatformActivityDetail.identityShielded]), where the pill shows
 *   the shortened address: the sheet has the full address in its own row;
 * - a Sent of Identity Shielded with neither a recipient nor an address reads "Shielded" here,
 *   as its detail has no [PlatformActivityDetail.fromBalanceRes], and "Identity Shielded" there.
 * Pure.
 */
fun platformActivityTypeText(detail: PlatformActivityDetail, resolveString: (Int) -> String): String =
    detail.memo?.takeIf { it.isNotBlank() }
        ?: detail.routeRes?.let(resolveString)
        ?: detail.toRecipient?.let { resolveString(shieldedRouteRes(detail.identityShielded)) }
        ?: detail.toAddress?.let(::shortenForRow)
        ?: resolveString(shieldedRouteRes(detail.fromBalanceRes == R.string.username_pay_source_identity_shielded))

/**
 * Map an entry to its detail-sheet model, or null for every entry that has no
 * Home row (the same rules, [ownership], [destinationAddress], [noteValues] and
 * [ownShieldedAddress] as [planShieldedHistoryRowOrSkip]) — a sheet is never built
 * from data the row would not show. [tipRecipient] is the entry's recorded recipient
 * ([tipRecipientFor]); kept only for a send History names by it ([isNameableTipSend]).
 */
fun platformActivityDetailOf(
    entry: ShieldedActivityEntry,
    ownership: CounterpartyOwnership,
    destinationAddress: String? = null,
    noteValues: ShieldedNoteValues = ShieldedNoteValues.EMPTY,
    ownShieldedAddress: ByteArray? = null,
    tipRecipient: ShieldedTipRecipient? = null,
    ownTransfer: OwnShieldedTransferRole? = null
): PlatformActivityDetail? {
    val spec = kindSpec(entry, ownership, ownShieldedAddress, ownTransfer) ?: return null
    val principal = principalDuffsOrNull(entry, spec.outgoing, noteValues) ?: return null
    return PlatformActivityDetail(
        titleRes = spec.detailTitleRes,
        iconType = spec.iconType,
        principalDuffs = principal,
        outgoing = spec.outgoing,
        signless = spec.signless,
        feeDuffs = entry.feeCredits?.let { creditsToDash(it).duffs }?.takeIf { it > 0 },
        timestampMs = entry.timestampMs,
        statusRes = rowStatusRes(entry, spec) ?: R.string.transaction_details_status_confirmed,
        memo = entry.memo,
        routeRes = spec.routeRes,
        fromBalanceRes = spec.fromBalanceRes,
        toBalanceRes = spec.toBalanceRes,
        toAddress = shownDestinationOf(spec, entry, destinationAddress),
        ownAddress = destinationAddress.takeIf { spec.destination == DestinationRole.OWN },
        blockHeight = entry.blockHeight,
        identityId = entry.identityId.takeIf { spec.showsIdentityId && it.size == IDENTITY_ID_BYTES }
            ?.let { Base58.encode(it) },
        restoredSpend = entry.kindTag == ShieldedActivityKindTag.SHIELDED_SPEND,
        toRecipient = tipRecipient?.takeIf { ownTransfer == null && isNameableTipSend(entry) },
        shieldedTransfer = isShieldedTransfer(entry),
        identityShielded = isIdentityShieldedAccount(entry.accountIndex)
    )
}

/**
 * Whether [entry] is a payment within the shielded pool — Orchard to Orchard: a Received (2)
 * (into either shielded account), a Sent (3), or a ShieldedSpend (7) to an Orchard address
 * ([ShieldedSpendTarget.SHIELDED_ADDRESS]). Every other kind leaves or enters the pool from
 * a transparent balance (shield, unshield, withdrawal, identity funding / registration) or
 * has an unknown target ([ShieldedSpendTarget.UNRESOLVED]): not a shielded transfer. Pure.
 */
internal fun isShieldedTransfer(entry: ShieldedActivityEntry): Boolean =
    entry.kindTag == ShieldedActivityKindTag.RECEIVED || paysOrchardAddress(entry)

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
 * Core → Shielded shields — rendered already by the asset lock's L1 row — so
 * they get no shielded row. Pure.
 *
 * Evidence (the most exact the SDK store holds; see [ownShieldLockNoteCredits]):
 * a restore loses the live ShieldFromAssetLock (1) entry, and the scan deriver
 * re-records its note as Received with `amount` = the note's value
 * (rs-platform-wallet `activity.rs`, `derive_activity_from_scan_data`) — and
 * that value is exactly [ownShieldNoteCredits] of one of the wallet's own
 * funding-type-5 locks. Nothing else links the two: the Type 18 note carries
 * no reference to its lock, and the restored entry has no date or height.
 *
 * Only a Received every one of whose notes this wallet BUILT is a candidate:
 * each of its [ShieldedActivityEntry.noteCmxs] must be in [ovkRecoveredCmxs],
 * the cmxs (lowercase wire hex) of the wallet's OVK-recovered outgoing notes
 * ([ShieldedNoteValues.outgoing]'s keys). Since platform#3839 every shield
 * output is encrypted under the sending wallet's OVK (rs-platform-wallet
 * `fund_from_asset_lock.rs`), so the restore scan recovers an own shield's note
 * as outgoing too; a third-party payment has no such record (the SDK's scan
 * deriver treats a cluster with no OVK pairing as a third-party receive). A
 * Received with no cmxs, a malformed cmx list, or any cmx without a record is
 * never matched. The record's recipient is not checked: a Received's notes are
 * the wallet's own by construction (decrypted with its IVK), and the record
 * proves the wallet built them.
 *
 * A restored Core → someone else's Shielded payment is re-recorded as an
 * undated Sent (3) whose amount is the foreign note's value, and is never
 * matched: an unrelated Platform-funded send of the same value would consume
 * the lock and be hidden, and a scan batch that merges outputs leaves the Core
 * payment duplicated anyway. Such a payment therefore shows both the asset
 * lock's L1 row and the shielded Sent row (dashwallet-ios does the same);
 * exact matching needs the SDK to record the entry's funding lock
 * (dashpay/platform#6566).
 *
 * Matching is by EXACT credit amount, one lock per entry:
 * 1. each surfaced kind-1 entry (its live record is still on file, so no
 *    duplicate exists for it) consumes a lock of its own amount;
 * 2. each candidate Received, in row-id order, consumes a remaining lock of
 *    its exact amount and is reported.
 *
 * A Received of any other amount is never matched. Residual risk: a
 * third-party receive can no longer be hidden. A restored own Platform →
 * Shielded shield (Type 15, also OVK-recovered, and re-recorded as Received
 * when its live entry is gone) of EXACTLY a remaining lock's note value, while
 * that lock's own Received is absent (a scan batch merged it with another note,
 * or the lock shielded to another wallet — funding type 5 cannot tell), can be
 * taken as the duplicate: an own move hidden, never lost income. A fee-constant
 * change between the shield and now makes the lock match nothing: the
 * duplicate then shows (a double count, never a hidden receive).
 */
internal fun ownShieldReceivedDuplicates(
    entries: List<ShieldedActivityEntry>,
    ownShieldNoteCredits: List<Long>,
    ovkRecoveredCmxs: Set<String>
): Set<String> {
    if (ownShieldNoteCredits.isEmpty() || ovkRecoveredCmxs.isEmpty()) return emptySet()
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
    entries.filter { it.kindTag == ShieldedActivityKindTag.RECEIVED && allNotesOvkRecovered(it, ovkRecoveredCmxs) }
        .map { shieldedHistoryRowId(it.accountIndex, it.id) to it.amountCredits }
        .distinctBy { it.first }
        .sortedBy { it.first }
        .forEach { (rowId, amount) -> if (rowId !in duplicates && consume(amount)) duplicates += rowId }
    return duplicates
}

/**
 * Whether [entry] links at least one note and every one of its
 * [ShieldedActivityEntry.noteCmxs] is in [ovkRecoveredCmxs] (lowercase wire
 * hex). False for an empty or malformed cmx list. Pure.
 */
private fun allNotesOvkRecovered(entry: ShieldedActivityEntry, ovkRecoveredCmxs: Set<String>): Boolean {
    val cmxs = entry.noteCmxs
    if (cmxs.isEmpty() || cmxs.size % NOTE_CMX_BYTES != 0) return false
    return (0 until cmxs.size / NOTE_CMX_BYTES).all { i ->
        wireHexOf(cmxs.copyOfRange(i * NOTE_CMX_BYTES, (i + 1) * NOTE_CMX_BYTES)) in ovkRecoveredCmxs
    }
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

/**
 * The row time of [entry]: its record time, else when the wallet first saw it ([firstSeenMs],
 * [planReceiptFirstSeen]), else [unknownDateSortTime].
 */
private fun historyRowTime(entry: ShieldedActivityEntry, minNotePosition: Long?, firstSeenMs: Long?): Long = when {
    entry.timestampMs > 0 -> entry.timestampMs
    firstSeenMs != null && firstSeenMs > 0 -> firstSeenMs
    else -> unknownDateSortTime(entry, minNotePosition)
}

/**
 * Whether a Home history row's date is unknown: a shielded-activity row whose
 * time is not a real one ([unknownDateSortTime], or 0 as written before it).
 * L1 rows are never date-unknown, whatever their time.
 */
fun isUnknownDateHistoryRow(rowId: String, time: Long): Boolean =
    time <= 0 && isShieldedActivityRowId(rowId)
