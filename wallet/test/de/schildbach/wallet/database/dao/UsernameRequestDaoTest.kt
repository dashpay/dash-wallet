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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [UsernameRequestDao.updateKeepingLink] against a real table: a refresh that could not read a
 * contender's verification link must not change the link, and must not create a row.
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
}
