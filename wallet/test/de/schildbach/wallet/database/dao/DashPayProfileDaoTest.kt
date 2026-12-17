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
import de.schildbach.wallet.database.entity.DashPayProfile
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

/** [DashPayProfileDao.insertIfNewer]: the "store when newer" of `PlatformRepo.addOrUpdateDashPayProfile`. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class DashPayProfileDaoTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: DashPayProfileDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.dashPayProfileDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun profile(name: String, updatedAt: Long, username: String = "bob") =
        DashPayProfile("contact", username, name, updatedAt = updatedAt)

    @Test
    fun aStaleFetch_neverOverwritesANewerRow() = runBlocking {
        assertTrue(dao.insertIfNewer(profile("first", 100), usernameIsCurrent = true))
        assertTrue(dao.insertIfNewer(profile("newer", 200), usernameIsCurrent = true))
        assertEquals("newer", dao.loadByUserId("contact")?.displayName)

        assertFalse("an older fetch never overwrites a newer row", dao.insertIfNewer(profile("older", 150), true))
        assertFalse("the same document changes nothing", dao.insertIfNewer(profile("newer", 200), true))
        assertEquals("newer", dao.loadByUserId("contact")?.displayName)
    }

    @Test
    fun aRename_appliesAtAnEqualProfileVersion_andWithAStaleOne() = runBlocking {
        dao.insertIfNewer(profile("Bob", 200), usernameIsCurrent = true)

        assertTrue(dao.insertIfNewer(profile("Bob", 200, username = "bob2"), usernameIsCurrent = true))
        assertEquals("bob2", dao.loadByUserId("contact")?.username)

        assertTrue(dao.insertIfNewer(profile("stale", 100, username = "bob3"), usernameIsCurrent = true))
        val row = dao.loadByUserId("contact")
        assertEquals("a current name applies", "bob3", row?.username)
        assertEquals("the stale fields do not", "Bob", row?.displayName)
    }

    @Test
    fun aSnapshotUsername_neverRevertsTheStoredName_butItsNewerFieldsApply() = runBlocking {
        dao.insertIfNewer(profile("Bob", 200, username = "bob2"), usernameIsCurrent = true)

        assertTrue(dao.insertIfNewer(profile("Robert", 300, username = "bob"), usernameIsCurrent = false))
        val row = dao.loadByUserId("contact")
        assertEquals("bob2", row?.username)
        assertEquals("Robert", row?.displayName)
    }

    @Test
    fun aBlankRow_neverReplacesAHeldProfile() = runBlocking {
        dao.insertIfNewer(profile("Bob", 200), usernameIsCurrent = true)

        assertFalse(dao.insertIfNewer(DashPayProfile("contact", "bob"), usernameIsCurrent = true))
        assertEquals("Bob", dao.loadByUserId("contact")?.displayName)
    }

    @Test
    fun usernameUpdates_touchOnlyTheUsername() = runBlocking {
        dao.insert(DashPayProfile("contact", "", "Bob", updatedAt = 200))

        dao.updateUsernameIfEmpty("contact", "bob")
        dao.updateUsernameIfEmpty("contact", "other")
        assertEquals("bob", dao.loadByUserId("contact")?.username)

        dao.updateUsername("contact", "bob2")
        val row = dao.loadByUserId("contact")
        assertEquals("bob2", row?.username)
        assertEquals("Bob", row?.displayName)
        assertEquals(200L, row?.updatedAt)
    }
}
