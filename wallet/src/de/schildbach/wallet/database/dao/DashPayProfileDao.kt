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
     * Store a profile fetched from Platform, versioned, in one transaction, so a newer row written
     * by another path between the read and the write is never overwritten. Returns whether the
     * row changed ([mergeFetchedProfile] decides).
     *
     * [usernameIsCurrent]: whether [dashPayProfile]'s username comes from a current DPNS read (the
     * contact sync, a fetch by id). Writers holding only a snapshot of it (a profile opened from a
     * list) pass false, and the held row's username is kept, so a snapshot never reverts a newer
     * name.
     */
    @Transaction
    suspend fun insertIfNewer(dashPayProfile: DashPayProfile, usernameIsCurrent: Boolean): Boolean {
        val held = loadByUserId(dashPayProfile.userId)
        val merged = mergeFetchedProfile(held, dashPayProfile, usernameIsCurrent)
        if (merged == held) return false
        insert(merged)
        return true
    }

    /**
     * Set the username of the profile row of [userId], leaving its profile fields as they are (a
     * confirmed or won name). One statement, so a concurrent profile write is not reverted.
     */
    @Query("UPDATE dashpay_profile SET username = :username WHERE userId = :userId")
    suspend fun updateUsername(userId: String, username: String)

    /** As [updateUsername], only while the row has no username yet. */
    @Query("UPDATE dashpay_profile SET username = :username WHERE userId = :userId AND username = ''")
    suspend fun updateUsernameIfEmpty(userId: String, username: String)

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

/**
 * The row [DashPayProfileDao.insertIfNewer] stores for a [fetched] profile over the [held] one.
 * The username is not part of the profile document, so the two are versioned apart:
 * - the profile fields (name, message, avatar, timestamps) come from whichever is newer by the
 *   document's `updatedAt`; at an equal version, from [fetched] (the same document);
 * - the username comes from [fetched] when [usernameIsCurrent] (a current DPNS read, which also
 *   applies a rename that arrives with an unchanged profile version, or with a stale one), and
 *   stays [held]'s otherwise.
 */
internal fun mergeFetchedProfile(held: DashPayProfile?, fetched: DashPayProfile, usernameIsCurrent: Boolean): DashPayProfile {
    if (held == null) return fetched
    val fields = if (fetched.updatedAt >= held.updatedAt) fetched else held
    val username = if (usernameIsCurrent) fetched.username else held.username
    return fields.copy(username = username)
}
