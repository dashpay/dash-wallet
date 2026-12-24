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

import androidx.room.*
import de.schildbach.wallet.database.entity.UsernameRequest
import kotlinx.coroutines.flow.Flow

@Dao
interface UsernameRequestDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(usernameRequest: UsernameRequest)

    @Update
    suspend fun update(usernameRequest: UsernameRequest)

    /**
     * Refreshes the stored request [requestId] and leaves its verification link as it is: for a
     * refresh that could not read the link. One statement, so a link another writer stores at the
     * same moment is never overwritten by a copy read earlier. Returns the number of rows updated,
     * 0 when no request is stored under [requestId].
     */
    @Query(
        """
        UPDATE username_requests
            SET username = :username, createdAt = :createdAt, votes = :votes,
                lockVotes = :lockVotes, isApproved = :isApproved
            WHERE requestId = :requestId
        """
    )
    suspend fun updateKeepingLink(
        requestId: String,
        username: String,
        createdAt: Long,
        votes: Int,
        lockVotes: Int,
        isApproved: Boolean
    ): Int

    /**
     * Stores the requests a refresh read for one open poll, whole or not at all.
     *
     * [linkKnown] holds the requests whose verification link was answered, with a link or with
     * none: each replaces its stored row. [linkUnknown] holds those whose link could not be read:
     * each refreshes its stored row through [updateKeepingLink], which leaves the link alone.
     *
     * A request in [linkUnknown] that has no stored row can be neither stored with "no link" nor
     * left out of its poll. So when there is one, nothing is written for any request of the poll
     * and false is returned; what was stored stays. The check and the writes are one transaction:
     * no row is refreshed before the poll turns out to be refused, and no other writer can remove
     * a row between the check and the writes.
     *
     * @return true when the poll was stored, false when it was left as it was.
     */
    @Transaction
    suspend fun storePoll(linkKnown: List<UsernameRequest>, linkUnknown: List<UsernameRequest>): Boolean {
        if (linkUnknown.any { request -> getRequest(request.requestId) == null }) {
            return false
        }
        linkUnknown.forEach { request ->
            updateKeepingLink(
                requestId = request.requestId,
                username = request.username,
                createdAt = request.createdAt,
                votes = request.votes,
                lockVotes = request.lockVotes,
                isApproved = request.isApproved
            )
        }
        linkKnown.forEach { request -> insert(request) }
        return true
    }

    @Query("UPDATE username_requests SET votes = votes + :votesAmount, isApproved = 1 WHERE requestId IN (:requestIds)")
    suspend fun voteForRequests(requestIds: List<String>, votesAmount: Int)

    @Query("SELECT * FROM username_requests WHERE requestId = :requestId")
    suspend fun getRequest(requestId: String): UsernameRequest?

    @Query("SELECT * FROM username_requests WHERE normalizedLabel = :normalizedLabel")
    suspend fun getRequestsByNormalizedLabel(normalizedLabel: String): List<UsernameRequest>

    @Query("SELECT * FROM username_requests WHERE requestId = :requestId")
    fun observeRequest(requestId: String): Flow<UsernameRequest?>

    @Query(
        """
        SELECT * FROM username_requests 
            WHERE (:onlyWithLinks = 0) OR (:onlyWithLinks = 1 AND link IS NOT NULL)
        ORDER BY normalizedLabel COLLATE NOCASE ASC
         """
    )
    fun observeAll(onlyWithLinks: Boolean): Flow<List<UsernameRequest>>

    @Query(
        """
        SELECT * FROM username_requests 
            WHERE normalizedLabel IN (SELECT normalizedLabel FROM username_requests GROUP BY normalizedLabel HAVING COUNT(normalizedLabel) > 1)
            AND (:onlyWithLinks = 0) OR (:onlyWithLinks = 1 AND link IS NOT NULL) 
        ORDER BY normalizedLabel COLLATE NOCASE ASC
        """
    )
    fun observeDuplicates(onlyWithLinks: Boolean): Flow<List<UsernameRequest>>

    @Query("DELETE FROM username_requests")
    suspend fun clear()

    @Query(
        """
        DELETE FROM username_requests
            WHERE requestId = :requestId;
        """
    )
    suspend fun remove(requestId: String)

    @Query(
        """
        UPDATE username_requests
            SET isApproved = false
            WHERE normalizedLabel = :normalizedLabel;
        """
    )
    suspend fun removeApproval(normalizedLabel: String)

    @Query(
        """
        SELECT * FROM username_requests
         """
    )
    suspend fun getAll(): List<UsernameRequest>
}
