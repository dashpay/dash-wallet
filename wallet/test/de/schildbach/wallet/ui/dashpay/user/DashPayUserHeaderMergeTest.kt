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
import de.schildbach.wallet.database.entity.DashPayProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MO-1244 AC3: the profile sheet's header after its fresh Platform read ([mergeProfileForHeader]). */
class DashPayUserHeaderMergeTest {
    private val userId = "contact"

    private fun result(profile: DashPayProfile) = UsernameSearchResult("bob", profile, null, null)

    private val stale = DashPayProfile(userId, "bob", "Old Bob", "old message", "https://old/avatar.png", updatedAt = 100)

    @Test
    fun thePlatformRead_winsOverHeldDataNotNewerThanIt_soClearedFieldsStayCleared() {
        val platform = DashPayProfile(userId, "bob", "", "", "", updatedAt = 200)

        val merged = mergeProfileForHeader(result(platform), result(stale), platform)

        assertEquals("", merged.dashPayProfile.displayName)
        assertEquals("", merged.dashPayProfile.avatarUrl)
        assertEquals("", merged.dashPayProfile.publicMessage)
    }

    @Test
    fun heldDataNewerThanThePlatformRead_mergesAsBefore() {
        val platform = DashPayProfile(userId, "bob", "Bob", "", "", updatedAt = 50)
        val current = result(stale)
        val newer = DashPayProfile(userId, "bob", "Robert", "", "", updatedAt = 300)

        val merged = mergeProfileForHeader(current, result(newer), platform)

        assertEquals("Robert", merged.dashPayProfile.displayName)
        assertEquals("a partial newer profile keeps the shown avatar", "https://old/avatar.png", merged.dashPayProfile.avatarUrl)
    }

    @Test
    fun withoutAPlatformRead_partialProfilesKeepTheShownFields() {
        val partial = DashPayProfile(userId, "bob", "", "", "", updatedAt = 150)

        val merged = mergeProfileForHeader(result(stale), result(partial), platformProfile = null)

        assertEquals("Old Bob", merged.dashPayProfile.displayName)
        assertEquals("https://old/avatar.png", merged.dashPayProfile.avatarUrl)
    }

    @Test
    fun aPlatformReadOlderThanTheShownProfile_doesNotReplaceIt() {
        val shownNewer = result(DashPayProfile(userId, "bob", "Robert", "", "https://new/avatar.png", updatedAt = 300))
        val staleRead = DashPayProfile(userId, "bob", "Old Bob", "", "", updatedAt = 200)

        assertNull(headerWithPlatformProfile(shownNewer, staleRead))
        val replaced = headerWithPlatformProfile(result(stale), staleRead)
        assertEquals("a read not older than the shown profile replaces it", "Old Bob", replaced?.dashPayProfile?.displayName)
        assertEquals("", replaced?.dashPayProfile?.avatarUrl)
    }

    @Test
    fun merge_aPlatformReadOlderThanTheShownProfile_doesNotWin() {
        val shownNewer = result(DashPayProfile(userId, "bob", "Robert", "", "https://new/avatar.png", updatedAt = 300))
        val staleRead = DashPayProfile(userId, "bob", "", "", "", updatedAt = 200)
        val incoming = result(DashPayProfile(userId, "bob", "", "", "", updatedAt = 100))

        val merged = mergeProfileForHeader(shownNewer, incoming, staleRead)

        assertEquals("Robert", merged.dashPayProfile.displayName)
        assertEquals("https://new/avatar.png", merged.dashPayProfile.avatarUrl)
    }
}
