/*
 * Copyright 2023 Dash Core Group.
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
import de.schildbach.wallet.database.entity.DashPayProfile
import kotlinx.coroutines.flow.Flow

@Dao
interface DashPayProfileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(dashPayProfile: DashPayProfile)

    @Query("SELECT * FROM dashpay_profile WHERE userId = :userId")
    suspend fun loadByUserId(userId: String): DashPayProfile?

    /**
     * Store [dashPayProfile] when no profile of its user is held or the held one is older
     * (`updatedAt`), in one transaction, so a newer profile written by another path (the contact
     * sync, the pay choice) between the read and the write is never overwritten. Returns whether
     * it was stored.
     */
    @Transaction
    suspend fun insertIfNewer(dashPayProfile: DashPayProfile): Boolean {
        val current = loadByUserId(dashPayProfile.userId)
        if (current != null && current.updatedAt >= dashPayProfile.updatedAt) return false
        insert(dashPayProfile)
        return true
    }

    @Query("SELECT * FROM dashpay_profile where userId = :userId")
    fun observeByUserId(userId: String): Flow<DashPayProfile?>

    @Query("SELECT * FROM dashpay_profile WHERE userId IN (:userIds)")
    fun observeByUserIds(userIds: List<String>): Flow<List<DashPayProfile>>

    @Query("SELECT * FROM dashpay_profile WHERE username = :username")
    suspend fun loadByUsername(username: String): DashPayProfile?

    @Query("SELECT * FROM dashpay_profile")
    suspend fun loadAll(): List<DashPayProfile>

    /**
     * Emits on every write to the profile table — Room re-runs the query on
     * each invalidation. For observers whose answer depends on which profiles
     * have been downloaded, not on any one profile.
     */
    @Query("SELECT COUNT(*) FROM dashpay_profile")
    fun observeCount(): Flow<Int>

    @Query("DELETE FROM dashpay_profile")
    suspend fun clear()
}
