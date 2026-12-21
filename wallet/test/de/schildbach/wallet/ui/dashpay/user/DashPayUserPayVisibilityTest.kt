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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    @Test
    fun theGateTurningOn_startsTheRead_andThenPayShowsForAPublishedAddress() = runBlocking {
        val gate = MutableStateFlow(false)
        var reads = 0
        val states = mutableListOf<ShieldedAddressRead>()
        val collecting = launch(Dispatchers.Unconfined) {
            shieldedAddressReads(gate) { reads++; ShieldedAddressRead.PUBLISHED }.collect { states += it }
        }

        assertEquals(listOf(ShieldedAddressRead.NOT_READ), states)
        assertEquals("no read while pay choices are off", 0, reads)
        assertFalse(showsPay(nonContact, states.last()))

        gate.value = true
        assertEquals(1, reads)
        assertEquals(ShieldedAddressRead.PUBLISHED, states.last())
        assertTrue(showsPay(nonContact, states.last()))

        gate.value = false
        assertEquals(ShieldedAddressRead.NOT_READ, states.last())
        gate.value = true
        assertEquals("the read runs once", 1, reads)
        assertEquals(ShieldedAddressRead.PUBLISHED, states.last())
        collecting.cancel()
    }

    @Test
    fun aNativeLibraryThatCannotLoad_isAFailedRead_notACrash() = runBlocking {
        val read = shieldedAddressReadOf { throw UnsatisfiedLinkError("dlopen failed: libdash_sdk.so") }
        assertEquals(ShieldedAddressRead.FAILED, read)
        assertEquals(ShieldedAddressRead.FAILED, shieldedAddressReadOf { throw IllegalStateException("down") })
        assertEquals(ShieldedAddressRead.NOT_PUBLISHED, shieldedAddressReadOf { null })
    }

    @Test
    fun anUnreadableIdentityRecord_keepsTheContactRequest_andFollowsTheRecordAfter() = runBlocking {
        // ExternalSendService.observeHasIdentity: null while the record is unreadable, then live.
        val hasIdentity = MutableSharedFlow<Boolean?>()
        val states = mutableListOf<Boolean>()
        val collecting = launch(Dispatchers.Unconfined) {
            contactRequestAllowed(hasIdentity).collect { states += it }
        }

        hasIdentity.emit(null)
        assertEquals("unknown is not \"no identity\"", listOf(true), states)
        hasIdentity.emit(false)
        assertEquals("the record recovered: no identity", listOf(true, false), states)
        hasIdentity.emit(true)
        assertEquals("an identity registered while the sheet is open", listOf(true, false, true), states)
        collecting.cancel()
    }
}
