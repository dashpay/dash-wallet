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
        // Read here, inside the transaction: what the SDK pass grouped meanwhile
        // decides what is seeded ([planSeed]).
        val existingGroupOf = memberships.map { it.txId }.chunked(500)
            .flatMap { getGroupOfTxIds(it) }
            .associate { it.txId to it.groupId }
        val nextOrderOf = memberships.map { it.groupId }.distinct().chunked(500)
            .flatMap { getNextSortOrders(it) }
            .associate { it.groupId to it.nextOrder }
        val groupsWithRow = nextOrderOf.keys.chunked(500)
            .flatMap { getEntriesByIds(it) }
            .mapTo(HashSet()) { it.rowId }
        val plan = planSeed(rows, memberships, existingGroupOf, nextOrderOf, groupsWithRow)
        insertMissing(plan.rows)
        insertGroupEntries(plan.memberships)
        // A transaction now inside a multi-transaction group is shown by its group
        // row. A row of its own, written by the SDK pass before this seed, would stay
        // beside it for good: later passes skip a grouped transaction.
        plan.memberships.filter { it.wrapperType != TxGroupCacheEntry.TYPE_SINGLE }
            .map { it.txId }
            .chunked(500)
            .forEach { deleteByIds(it) }
    }

    /** The multi-transaction group each of [txIds] is already a member of. */
    @Query("SELECT txId, groupId FROM tx_group_cache WHERE wrapperType != 'single' AND txId IN (:txIds)")
    suspend fun getGroupOfTxIds(txIds: List<String>): List<GroupedTxId>

    /** For each of the multi-transaction [groupIds] that has members: the sort order after its last one. */
    @Query(
        "SELECT groupId, MAX(sortOrder) + 1 AS nextOrder FROM tx_group_cache " +
            "WHERE wrapperType != 'single' AND groupId IN (:groupIds) GROUP BY groupId"
    )
    suspend fun getNextSortOrders(groupIds: List<String>): List<GroupNextOrder>

    @Query("DELETE FROM tx_group_cache")
    suspend fun deleteAllGroupEntries()

    /**
     * Replace both caches with a full dashj rebuild, in ONE transaction: the
     * [memberships] and the [rows] commit or roll back together. A membership
     * committed without its group row hides the transaction from every later SDK
     * pass, so a failure between two separate replacements must not be possible.
     */
    @Transaction
    suspend fun replaceAllWithMemberships(rows: List<TxDisplayCacheEntry>, memberships: List<TxGroupCacheEntry>) {
        deleteAllGroupEntries()
        if (memberships.isNotEmpty()) insertGroupEntries(memberships)
        deleteAll()
        if (rows.isNotEmpty()) insertAll(rows)
    }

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

/** One row of [TxDisplayCacheDao.getGroupOfTxIds]. */
data class GroupedTxId(val txId: String, val groupId: String)

/** One row of [TxDisplayCacheDao.getNextSortOrders]. */
data class GroupNextOrder(val groupId: String, val nextOrder: Int)

/** What the one-time seed writes ([planSeed]). */
internal data class SeedPlan(val rows: List<TxDisplayCacheEntry>, val memberships: List<TxGroupCacheEntry>)

/**
 * What the one-time seed of the history from the dashj wallet writes, given what
 * the SDK pass has grouped meanwhile: [existingGroupOf] is the multi-transaction
 * group a transaction is already in, [nextOrderOf] the next free sort order of a
 * group that already has members, [groupsWithRow] those of them that have their
 * display row. Each transaction ends in exactly one place:
 *
 * - A transaction already in a group stays there: neither its membership nor a
 *   row of its own is seeded.
 * - A dashj group with a member the SDK put in ANOTHER group (the two disagree on
 *   the day) is not seeded at all, row and memberships. Its row would total
 *   members it does not get. Its other members are left for the SDK pass.
 * - Members joining a group the SDK pass already shows (it has members and its
 *   row) are not seeded: the row totals the members it has, the insert leaves an
 *   existing row alone, and a membership added without its amount would make the
 *   row wrong for good. They are left for the SDK pass, which adds a member
 *   together with its amount.
 * - Members joining a group that has members but no row are ordered after them,
 *   in their own order, so no two members of a group share a sort order.
 * - The row of every other group is seeded, also when all its members are members
 *   already: the insert leaves an existing row alone, and a group whose
 *   memberships were committed without their row (a process death in a version
 *   that wrote the two tables separately) gets its row back. Without it those
 *   transactions stay hidden: every SDK pass skips a grouped transaction.
 *
 * Pure.
 */
internal fun planSeed(
    rows: List<TxDisplayCacheEntry>,
    memberships: List<TxGroupCacheEntry>,
    existingGroupOf: Map<String, String>,
    nextOrderOf: Map<String, Int>,
    groupsWithRow: Set<String> = emptySet()
): SeedPlan {
    val multi = memberships.filter { it.wrapperType != TxGroupCacheEntry.TYPE_SINGLE }
    val conflicted = multi.filter { m -> existingGroupOf[m.txId].let { it != null && it != m.groupId } }
        .mapTo(HashSet()) { it.groupId }
    val kept = memberships.filter {
        it.txId !in existingGroupOf && it.groupId !in conflicted &&
            (it.wrapperType == TxGroupCacheEntry.TYPE_SINGLE || it.groupId !in groupsWithRow)
    }
    val joining = kept.filter { it.wrapperType != TxGroupCacheEntry.TYPE_SINGLE && it.groupId in nextOrderOf }
    val appended = joining.groupBy { it.groupId }.flatMap { (groupId, members) ->
        val base = nextOrderOf.getValue(groupId)
        members.sortedBy { it.sortOrder }.mapIndexed { index, m -> m.copy(sortOrder = base + index) }
    }
    val notJoining = kept.filter {
        it.wrapperType == TxGroupCacheEntry.TYPE_SINGLE || it.groupId !in nextOrderOf
    }
    val seededRows = rows.filter { row -> row.rowId !in existingGroupOf && row.rowId !in conflicted }
    return SeedPlan(seededRows, notJoining + appended)
}
