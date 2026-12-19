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

import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_COINJOIN
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_GIFT_CARD
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_MASTERNODE
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_REWARDS
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SENT
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_RECEIVED
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry.Companion.FLAG_SHIELDED_SENT
import de.schildbach.wallet.transactions.TxFilterCategory
import de.schildbach.wallet.transactions.TxFilterUiState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Home history query against the real schema: the category mask, the "everything
 * offered selected" fast path (rows without any flag included), the Rewards/Masternode
 * gates and the flags-only compare-and-set the legacy re-flag uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class TxDisplayCacheFilterQueryTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: TxDisplayCacheDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.txDisplayCacheDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(id: String, flags: Int, time: Long, source: Int = TxDisplayCacheEntry.SOURCE_L1) = TxDisplayCacheEntry(
        rowId = id,
        title = id,
        valueSatoshis = 1L,
        iconType = TxDisplayCacheEntry.ICON_RECEIVED,
        iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
        statusText = "",
        comment = "",
        transactionAmount = 1,
        time = time,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = null,
        exchangeRateFiatValue = null,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null,
        filterFlags = flags,
        source = source
    )

    private val history = listOf(
        row("sent", FLAG_SENT, 10),
        row("received", FLAG_RECEIVED, 9),
        row("reward", FLAG_REWARDS, 8),
        row("proreg", FLAG_MASTERNODE, 7),
        row("giftcard", FLAG_GIFT_CARD or FLAG_SENT, 6),
        row("shieldPayment", FLAG_SHIELDED_SENT or FLAG_SENT, 5),
        row("unshield", FLAG_SHIELDED_RECEIVED, 4),
        row("internal", 0, 3),
        row("mixing", FLAG_COINJOIN, 2),
        row("shielded:0:aa", FLAG_SHIELDED_SENT or FLAG_SHIELDED_RECEIVED, 1, TxDisplayCacheEntry.SOURCE_SHIELDED)
    )

    private suspend fun idsFor(mask: Int): List<String> {
        val result = dao.pagingSource(mask).load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 100, placeholdersEnabled = false)
        )
        return (result as PagingSource.LoadResult.Page).data.map { it.rowId }
    }

    @Test
    fun fastPath_showsEveryRow_theOnesWithoutACategoryToo_newestFirst() = runBlocking {
        dao.insertAll(history)
        assertEquals(history.map { it.rowId }, idsFor(TxFilterUiState().queryMask))
    }

    @Test
    fun mask_showsRowsSharingAnySelectedCategory() = runBlocking {
        dao.insertAll(history)
        val only = { c: TxFilterCategory -> TxFilterUiState().withOnly(c).queryMask }
        assertEquals(listOf("sent", "giftcard", "shieldPayment"), idsFor(only(TxFilterCategory.SENT)))
        assertEquals(listOf("received"), idsFor(only(TxFilterCategory.RECEIVED)))
        assertEquals(listOf("reward"), idsFor(only(TxFilterCategory.REWARDS)))
        assertEquals(listOf("proreg"), idsFor(only(TxFilterCategory.MASTERNODE)))
        assertEquals(listOf("giftcard"), idsFor(only(TxFilterCategory.GIFT_CARD)))
        assertEquals(listOf("shieldPayment", "shielded:0:aa"), idsFor(only(TxFilterCategory.SHIELDED_SENT)))
        assertEquals(listOf("unshield", "shielded:0:aa"), idsFor(only(TxFilterCategory.SHIELDED_RECEIVED)))
        val receivedOrRewards = TxFilterUiState().withOnly(TxFilterCategory.RECEIVED)
            .withToggled(TxFilterCategory.REWARDS).queryMask
        assertEquals(listOf("received", "reward"), idsFor(receivedOrRewards))
    }

    @Test
    fun allButOneOffered_hidesTheRowsWithoutACategory() = runBlocking {
        dao.insertAll(history)
        val state = TxFilterUiState().withToggled(TxFilterCategory.SENT)
        val ids = idsFor(state.queryMask)
        assertFalse(ids.contains("internal"))
        assertFalse(ids.contains("mixing"))
        assertFalse(ids.contains("sent"))
        assertTrue(ids.contains("giftcard"))
    }

    @Test
    fun gates_followTheRewardsAndMasternodeRows() = runBlocking {
        assertFalse(dao.observeAnyRowWithFlag(FLAG_REWARDS).first())
        assertFalse(dao.observeAnyRowWithFlag(FLAG_MASTERNODE).first())
        dao.insertAll(listOf(row("reward", FLAG_REWARDS or FLAG_GIFT_CARD, 1)))
        assertTrue(dao.observeAnyRowWithFlag(FLAG_REWARDS).first())
        assertFalse(dao.observeAnyRowWithFlag(FLAG_MASTERNODE).first())
        dao.insertAll(listOf(row("proreg", FLAG_MASTERNODE, 2)))
        assertTrue(dao.observeAnyRowWithFlag(FLAG_MASTERNODE).first())
    }

    @Test
    fun flagsCompareAndSet_writesOnlyAnUnchangedRow_andOnlyItsFlags() = runBlocking {
        val original = row("cb", FLAG_RECEIVED, 1)
        dao.insertAll(listOf(original))
        assertEquals(0, dao.updateFilterFlagsIfUnchanged("cb", FLAG_SENT, FLAG_REWARDS))
        assertEquals(1, dao.updateFilterFlagsIfUnchanged("cb", FLAG_RECEIVED, FLAG_REWARDS))
        assertEquals(original.copy(filterFlags = FLAG_REWARDS), dao.getEntriesByIds(listOf("cb")).single())
        assertEquals(0, dao.updateFilterFlagsIfUnchanged("missing", 0, FLAG_REWARDS))
    }
}
