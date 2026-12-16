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

    private fun profile(name: String, updatedAt: Long) = DashPayProfile("contact", "bob", name, updatedAt = updatedAt)

    @Test
    fun storesAnAbsentOrNewerProfile_andKeepsANewerOrEqualHeldOne() = runBlocking {
        assertTrue(dao.insertIfNewer(profile("first", 100)))
        assertEquals("first", dao.loadByUserId("contact")?.displayName)

        assertTrue(dao.insertIfNewer(profile("newer", 200)))
        assertEquals("newer", dao.loadByUserId("contact")?.displayName)

        assertFalse("an older profile never overwrites a newer one", dao.insertIfNewer(profile("older", 150)))
        assertFalse("an equal one changes nothing", dao.insertIfNewer(profile("same", 200)))
        assertEquals("newer", dao.loadByUserId("contact")?.displayName)
    }
}
