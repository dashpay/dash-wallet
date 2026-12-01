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

package de.schildbach.wallet.service

import de.schildbach.wallet.database.dao.planSeed
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the two display-cache rebuild decisions
 * ([dashjMayWriteDisplayRows] and [decideCacheRebuild]) — the pure cores
 * of [TxDisplayCacheService.forceRebuildTransactionCache] and its
 * sync-complete completeness check.
 *
 * Post-cutover the dashj wallet is HELD with zero transactions while the SDK
 * feeds both caches, which breaks the two paths in opposite ways: the rebuild
 * would erase every visible row (it re-populates from the empty dashj wallet),
 * and the completeness check could never fire (it measured SDK-fed caches
 * against that same empty wallet). The tester's live numbers are used
 * throughout so the regressions are recognisable.
 */
class TxDisplayCacheRebuildGuardTest {

    // ── The rebuild guard (fix 1) ─────────────────────────────────────

    @Test
    fun postCutoverRebuildFromDashjIsRefused() {
        // Whatever the held wallet holds: every SDK send is bridged into it, so it is
        // not empty, and a rebuild would re-render each of them from dashj's view.
        assertFalse(dashjMayWriteDisplayRows(cutoverCommitted = true))
    }

    @Test
    fun preCutoverRebuildIsAllowed() {
        // The refusal is scoped to the cutover, or a fresh pre-cutover wallet would
        // stop rebuilding as it syncs.
        assertTrue(dashjMayWriteDisplayRows(cutoverCommitted = false))
    }

    @Test
    fun emptyCacheRebuildSeedsFromDashjOnlyUntilTheFirstSdkSyncFinished() {
        assertEquals(DashjRebuildMode.REPLACE, dashjRebuildMode(cutoverCommitted = false, postCutoverCheckDone = false))
        // The upgrade launch: add what is missing, replace nothing.
        assertEquals(
            DashjRebuildMode.SEED_MISSING,
            dashjRebuildMode(cutoverCommitted = true, postCutoverCheckDone = false)
        )
        // From then on the SDK is the only source.
        assertEquals(DashjRebuildMode.NONE, dashjRebuildMode(cutoverCommitted = true, postCutoverCheckDone = true))
    }

    @Test
    fun groupRowTakesItsFirstMembersMemo() {
        fun member(groupId: String, txId: String, order: Int, type: String = TxGroupCacheEntry.TYPE_COINJOIN) =
            TxGroupCacheEntry(groupId, txId, type, "2026-03-01", order)
        val memos = mapOf("a" to "first", "b" to "second", "c" to "single")
        val plan = planGroupMemoUpdates(
            listOf(
                member("coinjoin_2026-03-01", "a", 0),
                // Not the first member: the group row does not show its memo.
                member("coinjoin_2026-03-01", "b", 1),
                // A single-transaction entry is not a group; its own row is decorated by id.
                member("c", "c", 0, TxGroupCacheEntry.TYPE_SINGLE)
            )
        ) { memos[it] ?: "" }
        assertEquals(mapOf("coinjoin_2026-03-01" to "first"), plan)
        // A cleared memo clears the group row's.
        assertEquals(
            mapOf("coinjoin_2026-03-01" to ""),
            planGroupMemoUpdates(listOf(member("coinjoin_2026-03-01", "x", 0))) { "" }
        )
    }

    private fun seedMember(groupId: String, txId: String, order: Int, type: String = TxGroupCacheEntry.TYPE_COINJOIN) =
        TxGroupCacheEntry(groupId, txId, type, "2026-03-01", order)

    private fun seedRow(rowId: String) = mockk<de.schildbach.wallet.database.entity.TxDisplayCacheEntry> {
        every { this@mockk.rowId } returns rowId
    }

    @Test
    fun seedWithNothingGroupedYet_writesEverything() {
        val memberships = listOf(
            seedMember("coinjoin_2026-03-01", "a", 0),
            seedMember("coinjoin_2026-03-01", "b", 1),
            seedMember("c", "c", 0, TxGroupCacheEntry.TYPE_SINGLE)
        )
        val rows = listOf(seedRow("coinjoin_2026-03-01"), seedRow("c"))

        val plan = planSeed(rows, memberships, existingGroupOf = emptyMap(), nextOrderOf = emptyMap())

        assertEquals(memberships, plan.memberships)
        assertEquals(rows, plan.rows)
    }

    @Test
    fun seedDoesNotExtendAGroupTheSdkAlreadyShows() {
        // The SDK pass already put "b" in the same group and wrote its row, which
        // totals "b" alone. The seed cannot change that row, so it adds no members.
        val memberships = listOf(
            seedMember("coinjoin_2026-03-01", "a", 0),
            seedMember("coinjoin_2026-03-01", "b", 1),
            seedMember("s", "s", 0, TxGroupCacheEntry.TYPE_SINGLE)
        )
        val plan = planSeed(
            listOf(seedRow("coinjoin_2026-03-01"), seedRow("s")),
            memberships,
            existingGroupOf = mapOf("b" to "coinjoin_2026-03-01"),
            nextOrderOf = mapOf("coinjoin_2026-03-01" to 1),
            groupsWithRow = setOf("coinjoin_2026-03-01")
        )

        // "a" is left for the SDK pass; the single is seeded as usual.
        assertEquals(listOf(memberships[2]), plan.memberships)
    }

    @Test
    fun seedJoiningAGroupWithoutItsRow_ordersItsMembersAfterTheExistingOnes() {
        // "b" is in the group at sort order 0, and the group has no row.
        val memberships = listOf(
            seedMember("coinjoin_2026-03-01", "a", 0),
            seedMember("coinjoin_2026-03-01", "b", 1),
            seedMember("coinjoin_2026-03-01", "c", 2)
        )
        val plan = planSeed(
            listOf(seedRow("coinjoin_2026-03-01")),
            memberships,
            existingGroupOf = mapOf("b" to "coinjoin_2026-03-01"),
            nextOrderOf = mapOf("coinjoin_2026-03-01" to 1)
        )

        // "b" stays as it is; "a" and "c" follow it, so no two members share an order.
        assertEquals(
            listOf(seedMember("coinjoin_2026-03-01", "a", 1), seedMember("coinjoin_2026-03-01", "c", 2)),
            plan.memberships
        )
        assertEquals(listOf("coinjoin_2026-03-01"), plan.rows.map { it.rowId })
    }

    @Test
    fun seedDropsADashjGroupTheSdkGroupedUnderAnotherDay_rowIncluded() {
        // dashj has a, b and d on 03-01; the SDK pass already grouped a and b under 03-02.
        val memberships = listOf(
            seedMember("coinjoin_2026-03-01", "a", 0),
            seedMember("coinjoin_2026-03-01", "b", 1),
            seedMember("coinjoin_2026-03-01", "d", 2),
            seedMember("coinjoin_2026-03-05", "e", 0),
            seedMember("s", "s", 0, TxGroupCacheEntry.TYPE_SINGLE)
        )
        val rows = listOf(seedRow("coinjoin_2026-03-01"), seedRow("coinjoin_2026-03-05"), seedRow("s"))

        val plan = planSeed(
            rows,
            memberships,
            existingGroupOf = mapOf("a" to "coinjoin_2026-03-02", "b" to "coinjoin_2026-03-02"),
            nextOrderOf = emptyMap()
        )

        // No row for the 03-01 group (it would total members it does not get), and
        // "d" is left for the SDK pass. The unrelated group and the single are seeded.
        assertEquals(listOf(memberships[3], memberships[4]), plan.memberships)
        assertEquals(listOf("coinjoin_2026-03-05", "s"), plan.rows.map { it.rowId })
    }

    @Test
    fun seedOfAGroupWhoseMembersAreAllMembersAlready_stillSeedsItsRow() {
        // Memberships committed without their row (a process death in a version
        // that wrote the two tables separately): the seed must bring the row back.
        // The insert ignores a row that exists, so an intact group is unaffected.
        val memberships = listOf(seedMember("coinjoin_2026-03-01", "a", 0))
        val plan = planSeed(
            listOf(seedRow("coinjoin_2026-03-01")),
            memberships,
            existingGroupOf = mapOf("a" to "coinjoin_2026-03-01"),
            nextOrderOf = mapOf("coinjoin_2026-03-01" to 1)
        )

        assertEquals(emptyList<TxGroupCacheEntry>(), plan.memberships)
        assertEquals(listOf("coinjoin_2026-03-01"), plan.rows.map { it.rowId })
    }

    @Test
    fun unrenderedListsAreNeverWrittenAsAnEmptyWallet() {
        // Rendered rows may be written in any mode.
        DashjRebuildMode.values().forEach { assertTrue(canWriteRebuild(it, rendered = true)) }
        // The first read failed (counted as NONE, nothing rendered) and the read under
        // the lock succeeded: the rebuild renders and decides again, it does not write.
        assertFalse(canWriteRebuild(DashjRebuildMode.REPLACE, rendered = false))
        assertFalse(canWriteRebuild(DashjRebuildMode.SEED_MISSING, rendered = false))
        assertTrue(canWriteRebuild(DashjRebuildMode.NONE, rendered = false))
    }

    // ── The completeness check (fix 2) ────────────────────────────────

    /** The tester's live post-cutover numbers, which the old check called complete. */
    private fun postCutover(
        sdkRecordCount: Int?,
        displayRowCount: Int
    ) = decideCacheRebuild(
        cutoverCommitted = true,
        postCutoverCheckDone = false,
        sdkRecordCount = sdkRecordCount,
        walletTxCount = 0,
        cachedTxCount = 28_291,
        groupCount = 321,
        displayRowCount = displayRowCount
    )

    @Test
    fun postCutoverGapIsDetectedFromTheSdkRecordCount() {
        val decision = postCutover(sdkRecordCount = 5_100, displayRowCount = 4_810)
        assertEquals(CacheRebuildAction.SDK_RECONCILE, decision.action)
        assertTrue(decision.reason.contains("5100"))
        assertTrue(decision.reason.contains("4810"))
    }

    @Test
    fun postCutoverGapNeverAsksForTheDashjRebuildThatWouldEraseTheRows() {
        // The old check's remedy — forceRebuildTransactionCache — is exactly
        // what the guard above refuses, so a post-cutover gap must route to
        // the SDK's own reconcile and to nothing else, whatever the dashj-side
        // numbers say.
        for (walletTxCount in listOf(0, 5)) {
            for (groupCount in listOf(0, 321, 99_999)) {
                val decision = decideCacheRebuild(
                    cutoverCommitted = true,
                    postCutoverCheckDone = false,
                    sdkRecordCount = 5_100,
                    walletTxCount = walletTxCount,
                    cachedTxCount = 28_291,
                    groupCount = groupCount,
                    displayRowCount = 4_810
                )
                assertEquals(CacheRebuildAction.SDK_RECONCILE, decision.action)
            }
        }
    }

    @Test
    fun postCutoverCompleteCacheDoesNothing() {
        assertEquals(CacheRebuildAction.NONE, postCutover(4_810, 4_810).action)
    }

    @Test
    fun postCutoverCollapsedRowsAreNotReadAsAGap() {
        // Historical-mixing records collapse into per-day rows, so FEWER rows
        // than records is the only detectable gap; the reverse must stay quiet.
        assertEquals(CacheRebuildAction.NONE, postCutover(4_000, 4_810).action)
    }

    @Test
    fun postCutoverWithoutAnSdkCountJudgesNothing() {
        val decision = postCutover(sdkRecordCount = null, displayRowCount = 4_810)
        assertEquals(CacheRebuildAction.NONE, decision.action)
        assertTrue(decision.reason.contains("unavailable"))
    }

    // ── Waiting for the SDK count (fix 3) ─────────────────────────────

    @Test
    fun sdkCountThatArrivesAfterTheBindIsWaitedFor() = runBlocking {
        // The live failure: the check is edge-triggered and fires ~3 s BEFORE
        // the cutover tx pipeline binds, so the one-shot read always missed
        // and every device reported "SDK=unavailable records" forever.
        var reads = 0
        var announced = 0
        val count = awaitSdkRecordCount(
            polls = 5,
            intervalMs = 0,
            onFirstMiss = { announced++ },
            read = { if (++reads < 3) null else 28_291 }
        )
        assertEquals(28_291, count)
        assertEquals(3, reads)
        assertEquals(1, announced)
    }

    @Test
    fun sdkCountThatNeverArrivesGivesUpRatherThanWaitingForever() = runBlocking {
        var reads = 0
        val count = awaitSdkRecordCount(
            polls = 4,
            intervalMs = 0,
            read = { reads++; null }
        )
        assertEquals(null, count)
        // One eager read plus one per poll — a bounded window, so a wallet the
        // SDK never binds (flags off, orphaned wallet) still frees the check.
        assertEquals(5, reads)
    }

    @Test
    fun sdkCountAlreadyAvailableIsNotAnnouncedAsAWait() = runBlocking {
        var announced = 0
        val count = awaitSdkRecordCount(
            polls = 5,
            intervalMs = 0,
            onFirstMiss = { announced++ },
            read = { 0 }
        )
        // Zero is an ANSWER (a genuinely empty SDK wallet), never a miss.
        assertEquals(0, count)
        assertEquals(0, announced)
    }

    @Test
    fun postCutoverFreshWalletIsQuiet() {
        assertEquals(
            CacheRebuildAction.NONE,
            decideCacheRebuild(
                cutoverCommitted = true,
                postCutoverCheckDone = false,
                sdkRecordCount = 0,
                walletTxCount = 0,
                cachedTxCount = 0,
                groupCount = 0,
                displayRowCount = 0
            ).action
        )
    }

    @Test
    fun preCutoverMissingGroupCacheEntriesStillRebuildFromDashj() {
        val decision = decideCacheRebuild(
            cutoverCommitted = false,
            postCutoverCheckDone = false,
            sdkRecordCount = null,
            walletTxCount = 500,
            cachedTxCount = 400,
            groupCount = 120,
            displayRowCount = 120
        )
        assertEquals(CacheRebuildAction.DASHJ_REBUILD, decision.action)
        assertTrue(decision.reason.contains("txsMissing=true"))
    }

    @Test
    fun preCutoverPartialDisplayCacheStillRebuildsFromDashj() {
        val decision = decideCacheRebuild(
            cutoverCommitted = false,
            postCutoverCheckDone = false,
            sdkRecordCount = null,
            walletTxCount = 500,
            cachedTxCount = 500,
            groupCount = 120,
            displayRowCount = 90
        )
        assertEquals(CacheRebuildAction.DASHJ_REBUILD, decision.action)
        assertTrue(decision.reason.contains("displayIncomplete=true"))
    }

    @Test
    fun preCutoverCompleteCacheDoesNothing() {
        assertEquals(
            CacheRebuildAction.NONE,
            decideCacheRebuild(
                cutoverCommitted = false,
                postCutoverCheckDone = false,
                sdkRecordCount = null,
                walletTxCount = 500,
                cachedTxCount = 500,
                groupCount = 120,
                displayRowCount = 120
            ).action
        )
    }

    @Test
    fun preCutoverFreshInstallDoesNothing() {
        assertEquals(
            CacheRebuildAction.NONE,
            decideCacheRebuild(
                cutoverCommitted = false,
                postCutoverCheckDone = false,
                sdkRecordCount = null,
                walletTxCount = 0,
                cachedTxCount = 0,
                groupCount = 0,
                displayRowCount = 0
            ).action
        )
    }

    @Test
    fun preCutoverSdkCountIsIgnoredEvenIfSupplied() {
        // The non-cutover path is byte-for-byte the original rule set: a
        // stray SDK count must not change any of its verdicts.
        assertEquals(
            CacheRebuildAction.NONE,
            decideCacheRebuild(
                cutoverCommitted = false,
                postCutoverCheckDone = false,
                sdkRecordCount = 99_999,
                walletTxCount = 500,
                cachedTxCount = 500,
                groupCount = 120,
                displayRowCount = 120
            ).action
        )
    }

    // ── The rescan wipe (MO-1054) ─────────────────────────────────────

    @Test
    fun postCutoverRescanKeepsTheHistoryRows() {
        // The SDK keeps its transactions across a rescan (only the scan
        // watermark rewinds), so a wipe emptied the history until the next
        // reconcile walk — the "no trxs after rescan" report.
        assertFalse(rescanMayClearHistoryCache(cutoverCommitted = true))
    }

    @Test
    fun preCutoverRescanStillWipesTheHistoryRows() {
        // dashj drops its transactions on a rescan and re-adds them as the
        // replay proceeds; keeping the rows there would show stale history.
        assertTrue(rescanMayClearHistoryCache(cutoverCommitted = false))
    }

    // ── D-M-01 §4b: the post-cutover check runs once ──────────────────

    /** Run 17, Wallet B: 7460 SDK records folded into 434 CoinJoin-grouped rows. */
    private fun steadyStateCoinJoinWallet(postCutoverCheckDone: Boolean) = decideCacheRebuild(
        cutoverCommitted = true,
        postCutoverCheckDone = postCutoverCheckDone,
        sdkRecordCount = 7_460,
        walletTxCount = 0,
        cachedTxCount = 7_461,
        groupCount = 434,
        displayRowCount = 434
    )

    @Test
    fun firstPostCutoverCheckOnACoinJoinWalletRequestsOneReconcile() {
        assertEquals(
            CacheRebuildAction.SDK_RECONCILE,
            steadyStateCoinJoinWallet(postCutoverCheckDone = false).action
        )
    }

    @Test
    fun postCutoverCheckNeverRequestsAgainOnceItHasRun() {
        // Before the latch, every sync-complete tick re-requested a full walk
        // here, because grouped rows are always fewer than records.
        val decision = steadyStateCoinJoinWallet(postCutoverCheckDone = true)
        assertEquals(CacheRebuildAction.NONE, decision.action)
        assertTrue(decision.reason.contains("already ran once"))
    }

    @Test
    fun theLatchDoesNotTouchThePreCutoverRules() {
        // A stale latch on a not-yet-cut-over wallet must not mute its dashj rebuild.
        assertEquals(
            CacheRebuildAction.DASHJ_REBUILD,
            decideCacheRebuild(
                cutoverCommitted = false,
                postCutoverCheckDone = true,
                sdkRecordCount = null,
                walletTxCount = 500,
                cachedTxCount = 400,
                groupCount = 120,
                displayRowCount = 120
            ).action
        )
    }

    @Test
    fun metadataDecoratesEveryChangedRowOnceDashjWritesNone() {
        val changed = setOf("a", "b", "c")
        // Before the cutover a row dashj rebuilt is not decorated a second time.
        assertEquals(listOf("b", "c"), metadataDecorationTxIds(changed, setOf("a"), dashjWritesRows = true))
        // After it nothing is rebuilt from dashj, so every changed row is.
        assertEquals(listOf("a", "b", "c"), metadataDecorationTxIds(changed, emptySet(), dashjWritesRows = false))
        assertEquals(listOf("a", "b", "c"), metadataDecorationTxIds(changed, setOf("a"), dashjWritesRows = false))
    }
}
