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

package de.schildbach.wallet.database.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

// App-side history metadata the SDK does not record (MO-1248), schema 26. Per wallet: every
// table is emptied by Reset Wallet together with the history rows
// ([de.schildbach.wallet.database.dao.TxDisplayCacheDao.clearAllWithMemberships]), and kept by a
// rescan (the SDK keeps its shielded activity across one).

/**
 * Whom this wallet paid at one shielded (Orchard) address with a private payment to a username:
 * the SDK's Sent activity row names only the 43-byte [addressHex], and `sendShieldedTip`
 * returns no activity id, so History and the recipient's profile match Sent rows to this by
 * address. Written durably BEFORE the payment is handed to the SDK, and dropped again when that
 * attempt created it and provably sent nothing. An existing record is refreshed only once a
 * payment was, or may have been, sent: the latest such snapshot per address and identity wins
 * ([updatedAtMs]), and an attempt that sent nothing leaves it as it was.
 * Two identities can publish one address: keyed by both, and a Sent row
 * to an address recorded for more than one identity is named after none of them.
 *
 * @property addressHex the raw 43-byte Orchard address the payment went to, lowercase hex.
 * @property identityId the recipient identity's id, Base58 (as `tx_display_cache.contactUserId`).
 * @property username the username paid, as shown (no "@").
 * @property displayName the display name the recipient's profile published then, or null.
 *
 * Recipient data: [toString] is redacted, and nothing here is ever logged.
 */
@Entity(tableName = "shielded_tip_recipients", primaryKeys = ["addressHex", "identityId"])
data class ShieldedTipRecipient(
    val addressHex: String,
    val identityId: String,
    val username: String,
    val displayName: String?,
    val updatedAtMs: Long,
    /**
     * When the (address, identity) record was first written, kept by every refresh: it names
     * only the Sent rows the SDK recorded at or after it (no older payment to the address).
     */
    val firstRecordedAtMs: Long = updatedAtMs
) {
    /** The name History shows: the display name when there is one, else the username. */
    val shownName: String get() = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: username

    override fun toString(): String = "ShieldedTipRecipient(<redacted>)"
}

/**
 * When this wallet first saw the shielded note [cmxHex] (its commitment, lowercase hex): the date
 * of a received payment the SDK records undated (every scan-found receipt). A note's commitment
 * survives the SDK replacing the activity row that names it, so the date does too.
 */
@Entity(tableName = "shielded_note_first_seen")
data class ShieldedNoteFirstSeen(
    @PrimaryKey val cmxHex: String,
    val firstSeenMs: Long
) {
    override fun toString(): String = "ShieldedNoteFirstSeen(<redacted>)"
}

/**
 * Where a wallet's shielded history began to be dated by first sight: the highest commitment-tree
 * position known when its first shielded sync finished ([maxNotePosition]). Notes at or below it
 * are the wallet's history ("Date unknown"), whenever they are found; a note above it arrived
 * later.
 *
 * @property maxNotePosition the last tree position the wallet's own account had scanned, or its
 *   highest note's position if that is higher. The tree is shared by every account, so this also
 *   covers an identity's account whose old notes are found only later. -1 when that scan
 *   completed on an empty tree: every note is newer. A baseline saved before
 *   this covered the scan holds the highest note's position alone (-1 for none) and is kept.
 */
@Entity(tableName = "shielded_history_baseline")
data class ShieldedHistoryBaseline(
    @PrimaryKey val walletIdHex: String,
    val maxNotePosition: Long,
    val establishedAtMs: Long
) {
    override fun toString(): String = "ShieldedHistoryBaseline(position=$maxNotePosition)"
}
