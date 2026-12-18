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

import de.schildbach.wallet.database.entity.ShieldedNoteFirstSeen
import de.schildbach.wallet.database.entity.ShieldedTipRecipient

// ── Names and dates the SDK does not record (MO-1248) ────────────────
//
// Pure — host-testable. Both key off data that survives the SDK replacing an activity row
// (platform#6886 retires a row and writes corrected ones, possibly under another entry id): a
// send is named by the ADDRESS it paid, a receipt is dated by its NOTE's commitment. Neither
// keys off an entry id.
//
// Names: the SDK's Sent (3) row of a private payment to a username names only the 43-byte
// Orchard address it paid. The app records whom it paid there before sending
// ([ShieldedTipRecipient], written by [ShieldedBalanceServiceImpl.sendShieldedTip]); a Sent row
// to an address recorded for exactly one identity is "Sent to <name>", any other keeps the
// generic "Sent". Only sends are named: a receipt carries no payer, and nothing here suggests one.
//
// Dates: the SDK records every scan-found receipt undated (time 0). The app dates a receipt by
// when it first saw the receipt's note, and only for notes that arrived after the wallet's first
// shielded sync finished ([ShieldedHistoryBaseline]): what that first sync found (a restored
// wallet's history, or the receipts a wallet had before this version) stays "Date unknown".
// One row per receipt the SDK records, never grouped: the SDK has no payment boundaries.

/** Byte length of a raw Orchard payment address. */
private const val TIP_ADDRESS_BYTES = 43

/** Byte length of one note commitment in [ShieldedActivityEntry.noteCmxs]. */
private const val CMX_BYTES = 32

private fun hexOf(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): String = buildString((to - from) * 2) {
    for (i in from until to) append("%02x".format(bytes[i]))
}

/** The [ShieldedTipRecipient.addressHex] of a raw 43-byte Orchard address, or null for any other length. */
fun tipAddressHexOf(address: ByteArray): String? = address.takeIf { it.size == TIP_ADDRESS_BYTES }?.let { hexOf(it) }

/**
 * Whether [entry] is a payment this wallet sent to a shielded address that the app may have
 * recorded a recipient for: a Sent (3) whose counterparty is a 43-byte Orchard address.
 */
internal fun isNameableTipSend(entry: ShieldedActivityEntry): Boolean =
    entry.kindTag == ShieldedActivityKindTag.SENT && entry.counterparty.size == TIP_ADDRESS_BYTES

/**
 * The recorded recipient of [entry] among [recipientsByAddressHex] (every record, grouped by
 * [ShieldedTipRecipient.addressHex]), or null: not a nameable send, no record for its address,
 * or records of more than one identity for it. Two identities can publish one address, and the
 * Sent row does not say which was paid: it is then named after neither (fail closed).
 */
internal fun tipRecipientFor(
    entry: ShieldedActivityEntry,
    recipientsByAddressHex: Map<String, List<ShieldedTipRecipient>>
): ShieldedTipRecipient? {
    if (!isNameableTipSend(entry)) return null
    val records = tipAddressHexOf(entry.counterparty)?.let(recipientsByAddressHex::get) ?: return null
    return records.singleOrNull()
}

/**
 * The record of whom [request] pays, as written before it is sent: the reviewed recipient's
 * address and identity, the username paid and the display name the confirm sheet showed (none
 * when it is the username again), at [nowMs]. Null when the reviewed address is not a 43-byte
 * Orchard address (then nothing can be named by it).
 */
fun shieldedTipRecipientOf(request: ShieldedTipSendRequest, nowMs: Long): ShieldedTipRecipient? {
    val recipient = request.review.review.recipient
    val addressHex = tipAddressHexOf(recipient.address) ?: return null
    val username = request.username.trim().trimStart('@').trim()
    val displayName = request.displayName?.trim()?.takeIf {
        it.isNotEmpty() && !it.trimStart('@').equals(username, ignoreCase = true)
    }
    return ShieldedTipRecipient(
        addressHex = addressHex,
        identityId = org.bitcoinj.core.Base58.encode(recipient.identityId),
        username = username,
        displayName = displayName,
        updatedAtMs = nowMs
    )
}

/** [entry]'s own note at the smallest tree position, as (cmx hex, position); null when none is an own note. */
internal fun firstOwnNoteOf(entry: ShieldedActivityEntry, positionsByCmx: Map<String, Long>): Pair<String, Long>? {
    val cmxs = entry.noteCmxs
    if (cmxs.isEmpty() || cmxs.size % CMX_BYTES != 0 || positionsByCmx.isEmpty()) return null
    return (0 until cmxs.size / CMX_BYTES)
        .mapNotNull { i ->
            val hex = hexOf(cmxs, i * CMX_BYTES, (i + 1) * CMX_BYTES)
            positionsByCmx[hex]?.takeIf { it >= 0 }?.let { hex to it }
        }
        .minByOrNull { it.second }
}

/** The highest tree position among the wallet's notes, or -1 when it has none: a [ShieldedHistoryBaseline] position. */
internal fun maxNotePositionOf(positionsByCmx: Map<String, Long>): Long = positionsByCmx.values.maxOrNull() ?: -1L

/**
 * When each undated receipt was first seen: [datesByRowId] (keyed by
 * [shieldedHistoryRowId]) and the first sights to record now ([toRecord]).
 */
internal data class ReceiptFirstSeenPlan(
    val datesByRowId: Map<String, Long>,
    val toRecord: List<ShieldedNoteFirstSeen>
)

/**
 * Date the undated receipts of one snapshot (pure). A Received (2) with no SDK time is dated by
 * its first own note ([firstOwnNoteOf]): [storedFirstSeen] (cmx hex → first-seen ms) when that
 * note was seen before, else [nowMs] — recorded in [ReceiptFirstSeenPlan.toRecord] — when the
 * note lies above the wallet's [baselinePosition] (it arrived after the first sync finished).
 * Everything else stays undated: a dated entry, any other kind, a receipt with no own note, any
 * receipt while there is no baseline yet (the first sync has not finished: what it finds is the
 * wallet's history), and a note at or below the baseline.
 */
internal fun planReceiptFirstSeen(
    entries: List<ShieldedActivityEntry>,
    positionsByCmx: Map<String, Long>,
    baselinePosition: Long?,
    storedFirstSeen: Map<String, Long>,
    nowMs: Long
): ReceiptFirstSeenPlan {
    val dates = HashMap<String, Long>()
    val toRecord = LinkedHashMap<String, ShieldedNoteFirstSeen>()
    for (entry in entries) {
        if (entry.kindTag != ShieldedActivityKindTag.RECEIVED || entry.timestampMs > 0) continue
        val (cmx, position) = firstOwnNoteOf(entry, positionsByCmx) ?: continue
        val stored = storedFirstSeen[cmx]?.takeIf { it > 0 }
        val date = when {
            stored != null -> stored
            toRecord.containsKey(cmx) -> nowMs
            baselinePosition != null && position > baselinePosition -> {
                toRecord[cmx] = ShieldedNoteFirstSeen(cmx, nowMs)
                nowMs
            }
            else -> null
        } ?: continue
        dates[shieldedHistoryRowId(entry.accountIndex, entry.id)] = date
    }
    return ReceiptFirstSeenPlan(dates, toRecord.values.toList())
}

/** The first own note's cmx hex of every undated receipt in [entries], for the first-seen lookup. */
internal fun undatedReceiptCmxs(entries: List<ShieldedActivityEntry>, positionsByCmx: Map<String, Long>): List<String> =
    entries.asSequence()
        .filter { it.kindTag == ShieldedActivityKindTag.RECEIVED && it.timestampMs <= 0 }
        .mapNotNull { firstOwnNoteOf(it, positionsByCmx)?.first }
        .distinct()
        .toList()
