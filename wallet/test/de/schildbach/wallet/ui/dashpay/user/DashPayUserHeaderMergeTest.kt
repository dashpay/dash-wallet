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

package de.schildbach.wallet.ui.dashpay.user

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** MO-1244 AC3: the profile sheet's header follows the stored profile row ([headerWithProfileRow]). */
class DashPayUserHeaderMergeTest {
    private val userId = "contact"
    private val theirRequest = mockk<DashPayContactRequest>(relaxed = true)

    private val opened = UsernameSearchResult(
        "bob",
        DashPayProfile(userId, "bob", "Old Bob", "old message", "https://old/avatar.png", updatedAt = 100),
        null,
        theirRequest
    )

    @Test
    fun theHeader_showsTheStoredRow_keepingTheRelationship() {
        val row = DashPayProfile(userId, "bob", "Robert", "hi", "https://new/avatar.png", updatedAt = 300)

        val header = headerWithProfileRow(opened, row)

        assertEquals(row, header.dashPayProfile)
        assertEquals("Robert", header.dashPayProfile.displayName)
        assertSame("the contact requests stay", theirRequest, header.fromContactRequest)
        assertEquals(UsernameSearchResult.Type.REQUEST_RECEIVED, header.type)
    }

    @Test
    fun aFieldClearedInTheStoredRow_showsCleared() {
        val cleared = DashPayProfile(userId, "bob", "", "", "", updatedAt = 400)

        val header = headerWithProfileRow(opened, cleared)

        assertEquals("", header.dashPayProfile.displayName)
        assertEquals("", header.dashPayProfile.publicMessage)
        assertEquals("", header.dashPayProfile.avatarUrl)
    }

    @Test
    fun theUsername_comesFromTheStoredRow_notFromWhatTheSheetOpenedWith() {
        val renamed = DashPayProfile(userId, "bob2", "Old Bob", "old message", "https://old/avatar.png", updatedAt = 100)

        val header = headerWithProfileRow(opened, renamed)

        assertEquals("bob2", header.username)
        assertEquals("bob2", header.dashPayProfile.username)
    }
}
