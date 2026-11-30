/*
 * Copyright 2024 Dash Core Group.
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
import de.schildbach.wallet.database.entity.TxGroupCacheEntry

@Dao
interface TxGroupCacheDao {

    /**
     * Returns all rows ordered so that groups appear newest-first and txs within each
     * group appear in [sortOrder] (oldest tx first).  Callers should group the flat list
     * by [TxGroupCacheEntry.groupId] before processing — Kotlin's [groupBy] preserves
     * insertion order, so the groupDate DESC ordering is maintained.
     */
    @Query("SELECT * FROM tx_group_cache ORDER BY groupDate DESC, groupId, sortOrder ASC")
    suspend fun getAll(): List<TxGroupCacheEntry>

    /** Returns the number of distinct groups (not the total row count). */
    @Query("SELECT COUNT(DISTINCT groupId) FROM tx_group_cache")
    suspend fun getGroupCount(): Int

    /** Returns the total number of individual transactions tracked across all groups. */
    @Query("SELECT COUNT(*) FROM tx_group_cache")
    suspend fun getTotalTxCount(): Int

    /**
     * Returns only the "active" groups that may still receive new transactions:
     * CoinJoin groups dated [today] (today's mixing sessions).
     *
     * Used by [MainViewModel.initializeFactoriesFromCache] to seed factory state
     * at startup without loading the entire group history.
     */
    @Query(
        "SELECT * FROM tx_group_cache " +
            "WHERE wrapperType = 'coinjoin' AND groupDate = :today " +
            "ORDER BY groupId, sortOrder ASC"
    )
    suspend fun getActiveGroups(today: String): List<TxGroupCacheEntry>

    /**
     * Batch lookup: returns group entries whose [TxGroupCacheEntry.txId] is in [txIds].
     * Used to lazily resolve known transactions that are not yet in the in-memory wrapper
     * list, without a separate round-trip per transaction.
     */
    @Query("SELECT * FROM tx_group_cache WHERE txId IN (:txIds)")
    suspend fun getGroupsForTxIds(txIds: List<String>): List<TxGroupCacheEntry>

    /**
     * Returns all entries for a single group in sort order — used for on-demand wrapper
     * reconstruction when a user taps a group row before the full list is loaded.
     */
    @Query("SELECT * FROM tx_group_cache WHERE groupId = :groupId ORDER BY sortOrder ASC")
    suspend fun getGroupEntries(groupId: String): List<TxGroupCacheEntry>

    /**
     * The ids of every CoinJoin mixing group ("coinjoin_<date>") — one row per day
     * of historical mixing, so small. Used by the post-cutover group re-sum.
     */
    @Query("SELECT DISTINCT groupId FROM tx_group_cache WHERE wrapperType = 'coinjoin'")
    suspend fun getCoinJoinGroupIds(): List<String>

    /**
     * One keyset page (at most [limit]) of [groupId]'s member txids past [afterTxId],
     * in txId order — walks the primary key (groupId, txId), so a group of any size is
     * read in bounded windows. Pass "" for the first page.
     */
    @Query(
        "SELECT txId FROM tx_group_cache WHERE groupId = :groupId AND txId > :afterTxId " +
            "ORDER BY txId ASC LIMIT :limit"
    )
    suspend fun getGroupMemberTxIdsAfter(groupId: String, afterTxId: String, limit: Int): List<String>

    /**
     * How many members [groupId] has — an indexed count over the primary key. The
     * post-cutover group re-sum checks it before writing, to detect a group that
     * gained or lost members while its member nets were being read.
     */
    @Query("SELECT COUNT(*) FROM tx_group_cache WHERE groupId = :groupId")
    suspend fun countGroupMembers(groupId: String): Int

    /** The first member (sort order 0) of every multi-transaction group: the one whose memo its row shows. */
    @Query("SELECT * FROM tx_group_cache WHERE wrapperType != 'single' AND sortOrder = 0")
    suspend fun getFirstGroupMembers(): List<TxGroupCacheEntry>

    /**
     * The last member (highest sort order, the latest transaction) of every
     * multi-transaction group: the one whose historical exchange rate its row shows.
     */
    @Query(
        """SELECT * FROM tx_group_cache AS m WHERE wrapperType != 'single' AND sortOrder =
        (SELECT MAX(sortOrder) FROM tx_group_cache WHERE groupId = m.groupId)"""
    )
    suspend fun getLastGroupMembers(): List<TxGroupCacheEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<TxGroupCacheEntry>)

    @Query("DELETE FROM tx_group_cache")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(entries: List<TxGroupCacheEntry>) {
        deleteAll()
        if (entries.isNotEmpty()) insertAll(entries)
    }
}