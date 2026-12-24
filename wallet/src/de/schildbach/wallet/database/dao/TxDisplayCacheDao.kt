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
    companion object {
        /** Row ids per `IN (…)` delete, under SQLite's 999 bound-variable floor. */
        const val DELETE_CHUNK = 500
    }

    /**
     * Room-native PagingSource of the Home history, filtered by the category [mask]
     * ([de.schildbach.wallet.transactions.TxFilterUiState.queryMask]): a row shows when its
     * [TxDisplayCacheEntry.filterFlags] share a bit with [mask]. [mask] = 0 is the "every
     * offered category selected" fast path: no filtering, so the rows that fit no category
     * (internal transfers, CoinJoin groups) show too.
     */
    @Query("SELECT * FROM tx_display_cache WHERE (:mask = 0 OR (filterFlags & :mask) != 0) ORDER BY time DESC")
    fun pagingSource(mask: Int): PagingSource<Int, TxDisplayCacheEntry>

    /**
     * Whether any row, L1 or shielded, carries [flag] — the filter sheet's gate for the
     * Rewards ([TxDisplayCacheEntry.FLAG_REWARDS]) and Masternode
     * ([TxDisplayCacheEntry.FLAG_MASTERNODE]) rows. An EXISTS probe: at most one row is
     * looked at. Re-emits on every table change; Room runs the query off the main thread.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM tx_display_cache WHERE (filterFlags & :flag) != 0)")
    fun observeAnyRowWithFlag(flag: Int): Flow<Boolean>

    /**
     * Set the row [rowId]'s filter flags to [newFlags], only while they are still
     * [expectedFlags]: a flags-only compare-and-set, so a writer that re-authored the row
     * since it was read is never undone. Returns the number of rows updated (0 when the
     * row is gone or changed meanwhile).
     */
    @Query(
        "UPDATE tx_display_cache SET filterFlags = :newFlags WHERE rowId = :rowId AND filterFlags = :expectedFlags"
    )
    suspend fun updateFilterFlagsIfUnchanged(rowId: String, expectedFlags: Int, newFlags: Int): Int

    /**
     * Number of L1 ([TxDisplayCacheEntry.SOURCE_L1]) rows. Shielded rows are excluded:
     * every caller compares this against an L1 count (SDK records, dashj transactions,
     * the known-zero rebuild gate), and a shielded row must neither mask missing L1 rows
     * nor keep an empty L1 cache from being rebuilt.
     */
    @Query("SELECT COUNT(*) FROM tx_display_cache WHERE source = ${TxDisplayCacheEntry.SOURCE_L1}")
    suspend fun getCount(): Int

    /**
     * Epoch-millis of the OLDEST cached row, or null when the cache is empty —
     * the wallet's first-use date for the startup `WalletHistoryFacts` log
     * line (restore birth-date calibration; see
     * [de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService]).
     */
    @Query("SELECT MIN(time) FROM tx_display_cache WHERE source = ${TxDisplayCacheEntry.SOURCE_L1}")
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
     * Only the L1 rows are replaced: the shielded-activity rows stay (the wallet wipe
     * uses [clearAllWithMemberships]).
     */
    @Transaction
    suspend fun replaceAllWithMemberships(rows: List<TxDisplayCacheEntry>, memberships: List<TxGroupCacheEntry>) {
        deleteAllGroupEntries()
        if (memberships.isNotEmpty()) insertGroupEntries(memberships)
        // L1 rows only: the dashj rebuild knows nothing of the shielded-activity rows.
        deleteAllL1()
        if (rows.isNotEmpty()) insertAll(rows)
    }

    /**
     * The wallet wipe: EVERY display row, L1 and shielded, every group membership and
     * the app-side shielded history metadata (whom a private payment paid, when a note
     * was first seen, where the wallet's first-seen dating began:
     * [ShieldedHistoryMetaDao]), in ONE transaction. Every other clear is a dashj/L1 one
     * and goes through [replaceAllWithMemberships], which keeps the shielded rows and
     * their metadata.
     */
    @Transaction
    suspend fun clearAllWithMemberships() {
        deleteAllGroupEntries()
        deleteAll()
        deleteAllShieldedTipRecipients()
        deleteAllShieldedNoteFirstSeen()
        deleteAllShieldedHistoryBaselines()
    }

    /** Part of [clearAllWithMemberships] only (the wallet wipe). */
    @Query("DELETE FROM shielded_tip_recipients")
    suspend fun deleteAllShieldedTipRecipients()

    /** Part of [clearAllWithMemberships] only (the wallet wipe). */
    @Query("DELETE FROM shielded_note_first_seen")
    suspend fun deleteAllShieldedNoteFirstSeen()

    /** Part of [clearAllWithMemberships] only (the wallet wipe). */
    @Query("DELETE FROM shielded_history_baseline")
    suspend fun deleteAllShieldedHistoryBaselines()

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

    /**
     * Delete EVERY row, L1 and shielded — the wallet wipe's clear ([clearAllWithMemberships]).
     * L1-only rebuilds and rescans use [deleteAllL1] so they never drop the shielded rows,
     * which only the shielded sync re-writes (on its next activity emission).
     */
    @Query("DELETE FROM tx_display_cache")
    suspend fun deleteAll()

    /** Delete every L1 ([TxDisplayCacheEntry.SOURCE_L1]) row; shielded rows are kept. */
    @Query("DELETE FROM tx_display_cache WHERE source = ${TxDisplayCacheEntry.SOURCE_L1}")
    suspend fun deleteAllL1()

    /** Every shielded-activity row ([TxDisplayCacheEntry.SOURCE_SHIELDED]). */
    @Query("SELECT * FROM tx_display_cache WHERE source = ${TxDisplayCacheEntry.SOURCE_SHIELDED}")
    suspend fun getShieldedRows(): List<TxDisplayCacheEntry>

    /** Delete every shielded row. */
    @Query("DELETE FROM tx_display_cache WHERE source = ${TxDisplayCacheEntry.SOURCE_SHIELDED}")
    suspend fun deleteAllShielded()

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
        // L1 rows only: the dashj rebuild knows nothing of the shielded-activity rows.
        deleteAllL1()
        if (entries.isNotEmpty()) insertAll(entries)
    }

    /**
     * Atomically make the shielded rows exactly [rows], returning false (and writing
     * nothing) when they already are. Reads the stored shielded set once, deletes every
     * stored [TxDisplayCacheEntry.SOURCE_SHIELDED] row whose id is not in [rows] and
     * upserts only the rows that differ from (or are missing in) that set — all in one
     * transaction, so a reader never sees a half-applied set. L1 rows are never touched —
     * every row in [rows] must carry [TxDisplayCacheEntry.SOURCE_SHIELDED] and a
     * `shielded:` row id, so the upsert cannot overwrite an L1 row either.
     *
     * Each row's fiat rate is decided here, against the stored set read in this same
     * transaction ([withShieldedRowRates]): a stored row's rate is kept, and a row
     * without one takes the current rate ([currentFiatCode]/[currentFiatValue], both
     * null when no rate is loaded) — the rate of the moment the row is first written,
     * as the L1 rows get. A re-plan therefore never replaces a rate.
     */
    @Transaction
    suspend fun replaceShieldedRows(
        rows: List<TxDisplayCacheEntry>,
        currentFiatCode: String?,
        currentFiatValue: Long?
    ): Boolean {
        require(rows.all { it.source == TxDisplayCacheEntry.SOURCE_SHIELDED }) {
            "replaceShieldedRows accepts shielded rows only"
        }
        val stored = getShieldedRows()
        val rated = withShieldedRowRates(rows, stored.associateBy { it.rowId }, currentFiatCode, currentFiatValue)
        val storedSet = stored.toHashSet()
        val wanted = rated.toHashSet()
        if (storedSet == wanted) return false
        if (rated.isEmpty()) {
            deleteAllShielded()
            return true
        }
        // A `NOT IN (:keepIds)` delete would bind the whole keep-set, and SQLite caps
        // bound variables (999 on older devices): diff in memory, delete in chunks.
        val keepIds = rated.mapTo(HashSet()) { it.rowId }
        val staleIds = stored.map { it.rowId }.filterNot { it in keepIds }
        staleIds.chunked(DELETE_CHUNK).forEach { deleteByIds(it) }
        val changed = rated.filterNot { it in storedSet }
        if (changed.isNotEmpty()) insertAll(changed)
        return true
    }

    /** The row [rowId], live (null while it does not exist). */
    @Query("SELECT * FROM tx_display_cache WHERE rowId = :rowId LIMIT 1")
    fun observeEntryById(rowId: String): Flow<TxDisplayCacheEntry?>
}

/**
 * The fiat rate each planned shielded row is written with (pure). The rate is stable:
 * a row whose stored twin in [storedById] has a rate keeps that rate, whatever the
 * planner or the current quote says, so neither a re-plan nor a later quote nor a
 * change of the user's currency rewrites it. A row with no stored rate takes the
 * current rate of the selected currency ([currentFiatCode]/[currentFiatValue]), the
 * same first-seen policy the L1 rows follow (`planL1DisplaySync`); with no current
 * rate (both must be present) it is written as planned — no rate is invented — and
 * a later pass fills it once a rate is loaded.
 */
internal fun withShieldedRowRates(
    rows: List<TxDisplayCacheEntry>,
    storedById: Map<String, TxDisplayCacheEntry>,
    currentFiatCode: String?,
    currentFiatValue: Long?
): List<TxDisplayCacheEntry> = rows.map { row ->
    val stored = storedById[row.rowId]
    val storedCode = stored?.exchangeRateFiatCode
    val storedValue = stored?.exchangeRateFiatValue
    when {
        storedCode != null && storedValue != null ->
            if (row.exchangeRateFiatCode == storedCode && row.exchangeRateFiatValue == storedValue) {
                row
            } else {
                row.copy(exchangeRateFiatCode = storedCode, exchangeRateFiatValue = storedValue)
            }
        row.exchangeRateFiatCode != null && row.exchangeRateFiatValue != null -> row
        currentFiatCode != null && currentFiatValue != null ->
            row.copy(exchangeRateFiatCode = currentFiatCode, exchangeRateFiatValue = currentFiatValue)
        else -> row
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
