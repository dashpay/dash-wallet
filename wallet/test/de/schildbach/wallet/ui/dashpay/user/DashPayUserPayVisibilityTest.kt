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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MO-1245: when the profile sheet shows Pay ([showsPay]). */
class DashPayUserPayVisibilityTest {
    private val profile = DashPayProfile("id", "bob")
    private val contact = UsernameSearchResult("bob", profile, null, mockk<DashPayContactRequest>(relaxed = true))
    private val nonContact = UsernameSearchResult("bob", profile, mockk<DashPayContactRequest>(relaxed = true), null)

    @Test
    fun aContact_alwaysShowsPay() {
        ShieldedAddressRead.values().forEach { assertTrue(it.name, showsPay(contact, it)) }
    }

    @Test
    fun aNonContact_showsPay_unlessTheReadDefinitivelyFoundNoAddress() {
        assertTrue(showsPay(nonContact, ShieldedAddressRead.PUBLISHED))
        assertTrue("a failed read: Pay shows, the choice re-checks", showsPay(nonContact, ShieldedAddressRead.FAILED))
        assertFalse("definitively no address", showsPay(nonContact, ShieldedAddressRead.NOT_PUBLISHED))
        assertFalse("still reading, or pay choices off", showsPay(nonContact, ShieldedAddressRead.NOT_READ))
        assertFalse(showsPay(UsernameSearchResult("bob", profile, null, null), ShieldedAddressRead.NOT_READ))
    }
}
