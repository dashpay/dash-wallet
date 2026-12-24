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

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.UsernameRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [UsernameRequestDao.updateKeepingLink] and [UsernameRequestDao.storePoll] against a real table:
 * a refresh that could not read a contender's verification link must not change the link and must
 * not create a row, and a poll with such a contender not stored yet is left exactly as it was.
 */
@RunWith(RobolectricTestRunner::class)
// a plain Application: this test needs only a Context for Room, and booting the real
// WalletApplication would drag in Hilt and Firebase
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class UsernameRequestDaoTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: UsernameRequestDao

    private val requestId = "contender-alice"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.usernameRequestDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun stored(link: String?) = UsernameRequest(
        requestId = requestId,
        username = "alice",
        normalizedLabel = "a11ce",
        createdAt = 1_000L,
        identity = "contender",
        link = link,
        votes = 1,
        lockVotes = 0,
        isApproved = false
    )

    private suspend fun refreshWithoutALink(): Int = dao.updateKeepingLink(
        requestId = requestId,
        username = "Alice",
        createdAt = 2_000L,
        votes = 7,
        lockVotes = 3,
        isApproved = true
    )

    @Test
    fun aRefreshWithoutALink_updatesTheRow_andLeavesItsLinkAlone() = runBlocking {
        dao.insert(stored(link = "https://example.org/alice"))

        assertEquals(1, refreshWithoutALink())

        val row = checkNotNull(dao.getRequest(requestId))
        assertEquals("https://example.org/alice", row.link)
        assertEquals("Alice", row.username)
        assertEquals(2_000L, row.createdAt)
        assertEquals(7, row.votes)
        assertEquals(3, row.lockVotes)
        assertEquals(true, row.isApproved)
        // What names the request is not part of a refresh.
        assertEquals("a11ce", row.normalizedLabel)
        assertEquals("contender", row.identity)
    }

    @Test
    fun aRefreshWithoutALink_keepsALinkStoredAfterTheRefreshBegan() = runBlocking {
        // The refresh began while the row had no link. Another refresh then stored one. The late
        // write carries no link of its own, so it cannot put the old "no link" back.
        dao.insert(stored(link = null))
        dao.insert(stored(link = "https://example.org/alice"))

        assertEquals(1, refreshWithoutALink())

        assertEquals("https://example.org/alice", checkNotNull(dao.getRequest(requestId)).link)
    }

    @Test
    fun aRefreshWithoutALink_createsNoRow() = runBlocking {
        assertEquals(0, refreshWithoutALink())

        assertNull(dao.getRequest(requestId))
    }

    private fun contender(n: Int, link: String?, votes: Int) = UsernameRequest(
        requestId = "contender-$n-alice",
        username = "alice",
        normalizedLabel = "a11ce",
        createdAt = 1_000L * n,
        identity = "contender-$n",
        link = link,
        votes = votes,
        lockVotes = 0,
        isApproved = false
    )

    /** Every column of a row. [UsernameRequest] itself compares equal on the request id alone. */
    private fun UsernameRequest.columns(): List<Any?> =
        listOf(requestId, username, normalizedLabel, createdAt, identity, link, votes, lockVotes, isApproved)

    private suspend fun storedRows(): List<List<Any?>> = dao.getAll().map { it.columns() }

    @Test
    fun aPollWithAnUnknownLinkForAStoredContender_isStoredWhole() = runBlocking {
        dao.insert(contender(1, link = "https://example.org/one", votes = 1))

        val stored = dao.storePoll(
            linkKnown = listOf(contender(2, link = "https://example.org/two", votes = 5)),
            // What a refresh that could not read the link carries: the new votes, and no link.
            linkUnknown = listOf(contender(1, link = null, votes = 9))
        )

        assertTrue(stored)
        assertEquals(
            listOf(
                // The new votes, and the link that was stored.
                contender(1, link = "https://example.org/one", votes = 9).columns(),
                contender(2, link = "https://example.org/two", votes = 5).columns()
            ),
            storedRows().sortedBy { it.first().toString() }
        )
    }

    @Test
    fun aPollWithAnUnknownLinkForAContenderNotStoredYet_changesNoRowOfThePoll() = runBlocking {
        // Contender 1 is stored, contender 2 is not, and neither link could be read. Refreshing
        // contender 1 before contender 2 turns out to be missing would leave the poll half-written.
        val before = contender(1, link = "https://example.org/one", votes = 1)
        dao.insert(before)

        val stored = dao.storePoll(
            linkKnown = listOf(contender(3, link = null, votes = 4)),
            linkUnknown = listOf(contender(1, link = null, votes = 9), contender(2, link = null, votes = 2))
        )

        assertFalse(stored)
        assertEquals(listOf(before.columns()), storedRows())
    }

    @Test
    fun aPollWhoseLinksAreAllKnown_replacesItsRows() = runBlocking {
        dao.insert(contender(1, link = "https://example.org/one", votes = 1))

        // A definite "no link" clears the stored one.
        assertTrue(dao.storePoll(linkKnown = listOf(contender(1, link = null, votes = 3)), linkUnknown = emptyList()))

        assertEquals(listOf(contender(1, link = null, votes = 3).columns()), storedRows())
    }
}
