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

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import kotlinx.coroutines.flow.Flow

@Dao
interface TxDisplayCacheDao {
    /**
     * Room-native PagingSource filtered by [filterFlag].
     * Pass [filterFlag] = 0 for ALL (no WHERE filtering).
     * Pass [TxDisplayCacheEntry.FLAG_SENT], [FLAG_RECEIVED], or [FLAG_GIFT_CARD] for filtered views.
     */
    @Query("SELECT * FROM tx_display_cache WHERE (:filterFlag = 0 OR (filterFlags & :filterFlag) != 0) ORDER BY time DESC")
    fun pagingSource(filterFlag: Int): PagingSource<Int, TxDisplayCacheEntry>

    @Query("SELECT COUNT(*) FROM tx_display_cache")
    suspend fun getCount(): Int

    /**
     * Epoch-millis of the OLDEST cached row, or null when the cache is empty —
     * the wallet's first-use date for the startup `WalletHistoryFacts` log
     * line (restore birth-date calibration; see
     * [de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService]).
     */
    @Query("SELECT MIN(time) FROM tx_display_cache")
    suspend fun oldestTimeMs(): Long?

    /** Fetch all entries ordered newest-first — used for in-memory snapshot on startup. */
    @Query("SELECT * FROM tx_display_cache ORDER BY time DESC")
    suspend fun getAll(): List<TxDisplayCacheEntry>

    /** Insert or replace entries (used for full rebuild and targeted metadata updates). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<TxDisplayCacheEntry>)

    /** Fetch specific entries by rowId — used to merge before a targeted upsert. */
    @Query("SELECT * FROM tx_display_cache WHERE rowId IN (:rowIds)")
    suspend fun getEntriesByIds(rowIds: List<String>): List<TxDisplayCacheEntry>

    /**
     * REACTIVE observation of every corrected display row attributed to one DashPay contact
     * (existing [TxDisplayCacheEntry.contactUserId] column — no schema change). Emits the current
     * rows immediately and re-emits whenever any of this contact's rows change (e.g. a just-sent
     * tx's direction/amount corrects, or its `statusText` flips "Sending"→"Sent" on IS-lock), so
     * the contact-detail payment rows update LIVE instead of being resolved once at list-build time.
     *
     * [CutoverUiDataService] populates `contactUserId` on exactly these contact send/receive rows
     * (contact-by-txid attribution), and that value is the same Base58 identity id the contact-detail
     * screen keys on — so filtering by it returns the same rows the one-shot txid lookup did.
     */
    @Query("SELECT * FROM tx_display_cache WHERE contactUserId = :userId ORDER BY time DESC")
    fun observeByContactUserId(userId: String): Flow<List<TxDisplayCacheEntry>>

    /**
     * One-shot fresh read of every corrected display row attributed to one DashPay contact.
     *
     * The reactive [observeByContactUserId] Flow relies on Room's InvalidationTracker to
     * re-emit, which on-device can miss a just-written flip (pending→confirmed) for minutes.
     * The contact-detail merge instead re-runs this suspend query on each
     * [de.schildbach.wallet.service.DisplayCacheRefreshBus] tick so it always sees the current
     * rows rather than a stale Flow snapshot.
     */
    @Query("SELECT * FROM tx_display_cache WHERE contactUserId = :userId ORDER BY time DESC")
    suspend fun getByContactUserId(userId: String): List<TxDisplayCacheEntry>

    /**
     * Synchronous (non-suspend) fetch of a single row's signed display value (satoshis,
     * negative = sent) by rowId (lowercase display-hex txid), or null when no cached row exists.
     *
     * Used only on the received-coins notification path, which runs on a bitcoinj wallet-listener
     * thread (never the main thread), where the SDK-corrected net is preferred over the dashj
     * misread. Callers MUST wrap this in a try/catch and fail-soft to the dashj value on any error.
     */
    @Query("SELECT valueSatoshis FROM tx_display_cache WHERE rowId = :rowId LIMIT 1")
    fun getValueSatoshisByIdSync(rowId: String): Long?

    /**
     * Rewrite ONLY a group row's value and member count — the per-day "Mixing" group
     * re-sum. A targeted UPDATE rather than a read-modify-write upsert, so a memo,
     * rate or title written concurrently by another writer is never clobbered.
     * Returns the number of rows updated (0 when the row is gone).
     */
    @Query(
        "UPDATE tx_display_cache SET valueSatoshis = :valueSatoshis, " +
            "transactionAmount = :transactionAmount WHERE rowId = :rowId"
    )
    suspend fun updateGroupValueAndCount(rowId: String, valueSatoshis: Long, transactionAmount: Int): Int

    /**
     * Give the row [rowId] its gift-card decoration, and nothing else. A targeted
     * UPDATE rather than a read-modify-write upsert: the SDK writer may correct the
     * row's value, status or direction bucket between a read and a write, and an
     * upsert of the earlier snapshot would undo that (or re-insert a row a wallet
     * wipe just deleted). Errored and swap rows keep their own shape. Returns the
     * number of rows updated.
     */
    @Query(
        "UPDATE tx_display_cache SET title = :title, iconType = :iconType, iconBgType = :iconBgType, " +
            "service = :service, filterFlags = filterFlags | :addFlags " +
            "WHERE rowId = :rowId AND hasErrors = 0 AND swapStatus IS NULL"
    )
    suspend fun updateGiftCardDecoration(
        rowId: String,
        title: String,
        iconType: Int,
        iconBgType: Int,
        service: String?,
        addFlags: Int
    ): Int

    /**
     * Set the row [rowId]'s memo, and its service tag and custom icon when the
     * metadata carries one: a null [service] or [customIconId] keeps the row's
     * current value, read by this statement and not by the caller beforehand, so
     * one the SDK writer set meanwhile is not cleared. Targeted for the same
     * reason as [updateGiftCardDecoration]. Returns the number of rows updated (0
     * when the row is gone).
     */
    @Query(
        "UPDATE tx_display_cache SET comment = :comment, service = COALESCE(:service, service), " +
            "customIconId = COALESCE(:customIconId, customIconId) WHERE rowId = :rowId"
    )
    suspend fun updateMetadataDecoration(rowId: String, comment: String, service: String?, customIconId: String?): Int

    /** Set only the historical exchange rate of the row [rowId] (a group row's). Returns the number of rows updated. */
    @Query(
        "UPDATE tx_display_cache SET exchangeRateFiatCode = :code, exchangeRateFiatValue = :value " +
            "WHERE rowId = :rowId"
    )
    suspend fun updateExchangeRate(rowId: String, code: String, value: Long): Int

    /** Set only the memo of the row [rowId] (a group row's). Returns the number of rows updated. */
    @Query("UPDATE tx_display_cache SET comment = :comment WHERE rowId = :rowId")
    suspend fun updateComment(rowId: String, comment: String): Int

    /**
     * Insert the [entries] whose row does not exist yet and leave every existing
     * row as it is. The one-time seeding of an empty history from the dashj wallet
     * at upgrade uses it, so it can never overwrite a row the SDK wrote meanwhile.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissing(entries: List<TxDisplayCacheEntry>)

    /** Group memberships of [seedMissing]; this DAO writes them so both tables commit together. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGroupEntries(entries: List<TxGroupCacheEntry>)

    /**
     * The one-time seeding of an empty history from the dashj wallet: the missing
     * [rows] in, the group [memberships] in and the grouped transactions' own rows
     * out, in ONE transaction. A membership without
     * its group row hides the transaction from the SDK pass for good, so a
     * cancellation or process death must not leave one table written.
     */
    @Transaction
    suspend fun seedMissing(rows: List<TxDisplayCacheEntry>, memberships: List<TxGroupCacheEntry>) {
        // A transaction the SDK pass already put in a group stays there. The key of
        // a membership is (group, transaction), so seeding it into dashj's group for
        // another day would not conflict: it would sit in two groups for good.
        val alreadyGrouped = memberships.map { it.txId }.chunked(500)
            .flatMapTo(HashSet()) { getGroupedTxIds(it) }
        val seeded = membershipsToSeed(memberships, alreadyGrouped)
        insertMissing(rows.filter { it.rowId !in alreadyGrouped })
        insertGroupEntries(seeded)
        // A transaction now inside a multi-transaction group is shown by its group
        // row. A row of its own, written by the SDK pass before this seed, would stay
        // beside it for good: later passes skip a grouped transaction.
        seeded.filter { it.wrapperType != TxGroupCacheEntry.TYPE_SINGLE }
            .map { it.txId }
            .chunked(500)
            .forEach { deleteByIds(it) }
    }

    /** Which of [txIds] are already members of a multi-transaction group. */
    @Query("SELECT txId FROM tx_group_cache WHERE wrapperType != 'single' AND txId IN (:txIds)")
    suspend fun getGroupedTxIds(txIds: List<String>): List<String>

    /**
     * Extend mixing groups: the new [memberships], the group [rows] in and the
     * members' own rows ([removeRowIds]) out, in ONE transaction. A membership
     * committed without its group row hides the transaction from every later pass.
     */
    @Transaction
    suspend fun upsertGroupRowsWithMemberships(
        memberships: List<TxGroupCacheEntry>,
        rows: List<TxDisplayCacheEntry>,
        removeRowIds: List<String>
    ) {
        insertGroupEntries(memberships)
        upsertGroupRows(rows, removeRowIds)
    }

    @Query("DELETE FROM tx_display_cache")
    suspend fun deleteAll()

    /** Delete specific rows by rowId. */
    @Query("DELETE FROM tx_display_cache WHERE rowId IN (:rowIds)")
    suspend fun deleteByIds(rowIds: List<String>)

    /**
     * Atomically upsert group rows while removing the individual rows their member
     * transactions previously rendered as — used when historical CoinJoin mixing
     * transactions collapse into their per-day "Mixing" group row. One transaction so
     * the pager never observes the intermediate state (both the group row AND the
     * individual member rows, or neither).
     */
    @Transaction
    suspend fun upsertGroupRows(rows: List<TxDisplayCacheEntry>, removeRowIds: List<String>) {
        if (rows.isNotEmpty()) insertAll(rows)
        if (removeRowIds.isNotEmpty()) deleteByIds(removeRowIds)
    }

    /**
     * Atomically replace the entire cache: delete all existing rows and insert the new ones
     * in a single transaction.  This prevents Room's InvalidationTracker from firing between
     * delete and insert, which would cause the PagingSource to briefly see an empty table.
     */
    @Transaction
    suspend fun replaceAll(entries: List<TxDisplayCacheEntry>) {
        deleteAll()
        if (entries.isNotEmpty()) insertAll(entries)
    }
}

/**
 * The [memberships] the one-time seed writes: all but those of a transaction
 * that is [alreadyGrouped] in a multi-transaction group. Pure.
 */
internal fun membershipsToSeed(
    memberships: List<TxGroupCacheEntry>,
    alreadyGrouped: Set<String>
): List<TxGroupCacheEntry> = memberships.filter { it.txId !in alreadyGrouped }
