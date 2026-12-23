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
 * [ShieldedTipRecipient.addressHex]), or null (fail closed: the generic "Sent").
 *
 * A record names only the sends made at or after it was first recorded
 * ([ShieldedTipRecipient.firstRecordedAtMs] at or before the row's own time): the record is
 * written just before the payment reaches the SDK, which then records the row at its own,
 * later time. An older Sent to the same address (a payment from before this metadata existed,
 * or to another identity that published the address earlier) is not named by a newer record. Among the
 * records that qualify, exactly one identity must remain: two identities can publish one
 * address, and the Sent row does not say which was paid. An undated row (a restored send) is
 * never named.
 *
 * Known gap: a later plain Shielded Send (to a raw address, not a username) to an address a
 * username payment was recorded for is named too: the SDK records both as a Sent (3), with no
 * mark of which was a username payment.
 */
internal fun tipRecipientFor(
    entry: ShieldedActivityEntry,
    recipientsByAddressHex: Map<String, List<ShieldedTipRecipient>>
): ShieldedTipRecipient? {
    if (!isNameableTipSend(entry) || entry.timestampMs <= 0) return null
    val records = tipAddressHexOf(entry.counterparty)?.let(recipientsByAddressHex::get) ?: return null
    return records.filter { it.firstRecordedAtMs <= entry.timestampMs }.singleOrNull()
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
        updatedAtMs = nowMs,
        firstRecordedAtMs = nowMs
    )
}

/** [entry]'s own notes, as (cmx hex, tree position); empty when none is an own note or the cmx list is malformed. */
internal fun ownNotesOf(entry: ShieldedActivityEntry, positionsByCmx: Map<String, Long>): List<Pair<String, Long>> {
    val cmxs = entry.noteCmxs
    if (cmxs.isEmpty() || cmxs.size % CMX_BYTES != 0 || positionsByCmx.isEmpty()) return emptyList()
    return (0 until cmxs.size / CMX_BYTES).mapNotNull { i ->
        val hex = hexOf(cmxs, i * CMX_BYTES, (i + 1) * CMX_BYTES)
        positionsByCmx[hex]?.takeIf { it >= 0 }?.let { hex to it }
    }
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
 * Date the undated receipts of one snapshot (pure). Every own note of a Received (2) with no SDK
 * time ([ownNotesOf]) that lies above the wallet's [baselinePosition] (it arrived after the first
 * sync finished) and was not seen before ([storedFirstSeen]: cmx hex → first-seen ms) is first
 * seen now ([nowMs]), recorded in [ReceiptFirstSeenPlan.toRecord]: each note on its own, whatever
 * receipt the SDK groups it into. A receipt is dated only when EVERY one of its own notes has a
 * first sight, by the EARLIEST of them, so a payment the SDK regroups (platform#6886) never moves
 * later than when it was first seen, and a receipt that groups a historical note (at or below the
 * baseline, unseen) with a newer one never moves the historical amount into dated history.
 * Everything else stays undated: a dated entry, any other kind, a receipt with no own note, any
 * receipt while there is no baseline yet (the first sync has not finished: what it finds is the
 * wallet's history), and one with any note at or below the baseline unseen.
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
        // Every note is visited (each new sight is recorded on its own), and a null sight is
        // kept: a note with no dating evidence (found by the first sync) leaves the receipt undated.
        val sights = ownNotesOf(entry, positionsByCmx).map { (cmx, position) ->
            storedFirstSeen[cmx]?.takeIf { it > 0 }
                ?: toRecord[cmx]?.firstSeenMs
                ?: if (baselinePosition != null && position > baselinePosition) {
                    toRecord[cmx] = ShieldedNoteFirstSeen(cmx, nowMs)
                    nowMs
                } else {
                    null
                }
        }
        if (sights.isEmpty() || sights.any { it == null }) continue
        val date = sights.filterNotNull().minOrNull() ?: continue
        dates[shieldedHistoryRowId(entry.accountIndex, entry.id)] = date
    }
    return ReceiptFirstSeenPlan(dates, toRecord.values.toList())
}

/** Every own note's cmx hex of every undated receipt in [entries], for the first-seen lookup. */
internal fun undatedReceiptCmxs(entries: List<ShieldedActivityEntry>, positionsByCmx: Map<String, Long>): List<String> =
    entries.asSequence()
        .filter { it.kindTag == ShieldedActivityKindTag.RECEIVED && it.timestampMs <= 0 }
        .flatMap { ownNotesOf(it, positionsByCmx).asSequence().map { note -> note.first } }
        .distinct()
        .toList()
