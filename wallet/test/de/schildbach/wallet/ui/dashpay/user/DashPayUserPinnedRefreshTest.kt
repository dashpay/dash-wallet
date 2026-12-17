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
import org.junit.Assert.assertSame
import org.junit.Test

/** MO-1245: the profile sheet stays on the identity it opened with ([pinnedRefresh]). */
class DashPayUserPinnedRefreshTest {
    private val opened = UsernameSearchResult("bob", DashPayProfile("identity-a", "bob", "Bob A"), null, null)
    private val sameIdentity = UsernameSearchResult("bob", DashPayProfile("identity-a", "bob", "Bob A2"), null, null)
    private val movedName = UsernameSearchResult("bob", DashPayProfile("identity-b", "bob", "Bob B"), null, null)

    @Test
    fun aRefreshForAnotherIdentity_isIgnored() {
        val result = pinnedRefresh("identity-a", opened, movedName) { _, fresh -> fresh }
        assertSame("the name moved to someone else: the header stays on the identity picked", opened, result)
    }

    @Test
    fun aRefreshForTheSameIdentity_isMerged() {
        val result = pinnedRefresh("identity-a", opened, sameIdentity) { _, fresh -> fresh }
        assertSame(sameIdentity, result)
    }
}
