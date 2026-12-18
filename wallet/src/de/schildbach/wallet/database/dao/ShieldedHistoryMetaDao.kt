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

package de.schildbach.wallet.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import de.schildbach.wallet.database.entity.ShieldedHistoryBaseline
import de.schildbach.wallet.database.entity.ShieldedNoteFirstSeen
import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import kotlinx.coroutines.flow.Flow

/**
 * The app-side shielded history metadata (MO-1248, schema 26): whom a private payment paid
 * ([ShieldedTipRecipient]), when a received note was first seen ([ShieldedNoteFirstSeen]) and
 * where a wallet's first-seen dating began ([ShieldedHistoryBaseline]). Reset Wallet empties all
 * three with the history rows ([TxDisplayCacheDao.clearAllWithMemberships]).
 */
@Dao
interface ShieldedHistoryMetaDao {
    /** Record (or refresh: the latest snapshot per address and identity wins) whom a payment to an address paid. */
    @Upsert
    suspend fun upsertTipRecipient(recipient: ShieldedTipRecipient)

    @Query("SELECT * FROM shielded_tip_recipients WHERE addressHex = :addressHex AND identityId = :identityId LIMIT 1")
    suspend fun getTipRecipient(addressHex: String, identityId: String): ShieldedTipRecipient?

    /**
     * [upsertTipRecipient], in one transaction with the check whether it existed: true when this
     * created the (address, identity) record, false when it refreshed one (its
     * [ShieldedTipRecipient.firstRecordedAtMs] is kept).
     */
    @Transaction
    suspend fun recordTipRecipient(recipient: ShieldedTipRecipient): Boolean {
        val existing = getTipRecipient(recipient.addressHex, recipient.identityId)
        upsertTipRecipient(
            if (existing == null) recipient else recipient.copy(firstRecordedAtMs = existing.firstRecordedAtMs)
        )
        return existing == null
    }

    @Query("DELETE FROM shielded_tip_recipients WHERE addressHex = :addressHex AND identityId = :identityId")
    suspend fun deleteTipRecipient(addressHex: String, identityId: String)

    @Query("SELECT * FROM shielded_tip_recipients")
    suspend fun getTipRecipients(): List<ShieldedTipRecipient>

    /** Every recorded recipient, live: a re-plan trigger for History's names. */
    @Query("SELECT * FROM shielded_tip_recipients")
    fun observeTipRecipients(): Flow<List<ShieldedTipRecipient>>

    @Query("SELECT * FROM shielded_note_first_seen WHERE cmxHex IN (:cmxHexes)")
    suspend fun getFirstSeen(cmxHexes: List<String>): List<ShieldedNoteFirstSeen>

    /** Keeps an existing first sight: a note is first seen once. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFirstSeen(rows: List<ShieldedNoteFirstSeen>)

    @Query("SELECT * FROM shielded_history_baseline WHERE walletIdHex = :walletIdHex LIMIT 1")
    suspend fun getBaseline(walletIdHex: String): ShieldedHistoryBaseline?

    /** Keeps an existing baseline: a wallet's dating begins once. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBaseline(baseline: ShieldedHistoryBaseline)
}
