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

package de.schildbach.wallet.ui

import de.schildbach.wallet.livedata.Status
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The username search has no second route behind the Kotlin SDK, so a failed search must show as
 * a failure. Showing "There are no users that match" would tell the user a registered name does
 * not exist.
 */
class UserSearchOutcomeTest {

    @Test
    fun `a failed search is a failure, not no match`() {
        assertEquals(UserSearchOutcome.FAILED, userSearchOutcome(Status.ERROR, resultCount = null))
    }

    @Test
    fun `a search that returned an empty list is no match`() {
        assertEquals(UserSearchOutcome.NO_MATCH, userSearchOutcome(Status.SUCCESS, resultCount = 0))
    }

    @Test
    fun `a search that returned users shows them`() {
        assertEquals(UserSearchOutcome.MATCHES, userSearchOutcome(Status.SUCCESS, resultCount = 3))
    }

    @Test
    fun `a finished search without a list that did not fail keeps showing no match`() {
        assertEquals(UserSearchOutcome.NO_MATCH, userSearchOutcome(Status.SUCCESS, resultCount = null))
        assertEquals(UserSearchOutcome.NO_MATCH, userSearchOutcome(Status.CANCELED, resultCount = null))
    }
}
