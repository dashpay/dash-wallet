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

package de.schildbach.wallet.ui.payments.send

import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.Base58
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A Core `dash:` link naming a user who has sent this wallet a contact request goes to the
 * contact payment flow; every other link, and a failed lookup, is an external send.
 */
class ContactPayeeLookupTest {
    private val network = AddressNetwork.DASH_TESTNET
    private val hash20 = ByteArray(20) { (it + 1).toByte() }
    private val coreAddress = Base58.encodeChecked(network.addressHeader, hash20)
    private val asked = mutableListOf<String>()

    private fun lookup(answer: suspend (String) -> Boolean) =
        ContactPayeeLookup({ username -> asked += username; answer(username) }, network)

    @Test
    fun `a Core link naming a contact who wrote to us takes the contact flow`() = runBlocking {
        val contacts = lookup { it == "alice" }
        assertTrue(contacts.paysContact("dash:$coreAddress?user=alice"))
        assertTrue(contacts.paysContact("dash:$coreAddress?amount=0.5&user=alice"))
        assertFalse(contacts.paysContact("dash:$coreAddress?user=bob"))
        assertEquals(listOf("alice", "alice", "bob"), asked)
    }

    @Test
    fun `links without a Core username never look anything up`() = runBlocking {
        val contacts = lookup { true }
        val shielded = requireNotNull(
            de.schildbach.wallet.service.platform.sdk.Bech32m.encode("tdash", byteArrayOf(0x10) + ByteArray(43))
        )
        for (input in listOf(coreAddress, "dash:$coreAddress", "dash:$shielded?user=alice", "garbage")) {
            assertFalse(input, contacts.paysContact(input))
        }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a failed lookup is an external send, never a blocked payment`() = runBlocking {
        val contacts = lookup { throw IOException("database") }
        assertFalse(contacts.paysContact("dash:$coreAddress?user=alice"))
    }
}
