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

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ContactAddressSource
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddress
import de.schildbach.wallet.service.platform.sdk.ContactPaymentTarget
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Address
import org.bitcoinj.core.ECKey
import org.bitcoinj.params.TestNet3Params
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A payment link's DashPay username: a contact who wrote to us is paid at their contact address,
 * anyone else at the link's address (with their profile when found), and an unreadable lookup
 * pays nothing ([PayeeLookup.Unavailable]).
 */
class ContactPayeeLookupTest {
    private fun request(from: String, to: String, accountReference: Int, timestamp: Long) =
        DashPayContactRequest(from, to, accountReference, ByteArray(0), 0, 0, timestamp, null, null)

    private val ourId = "ourId"
    private val aliceProfile = DashPayProfile("aliceId", "Alice")
    private val aliceContact = UsernameSearchResult("Alice", aliceProfile, null, request("aliceId", ourId, 1, 10))
    private val aliceStranger = UsernameSearchResult("Alice", aliceProfile, null, null)
    private val address = Address.fromKey(TestNet3Params.get(), ECKey())

    private val askedLocal = mutableListOf<String>()
    private val askedTargets = mutableListOf<ContactPaymentTarget>()

    private fun lookup(
        hasIdentity: Boolean = true,
        ownUsername: String? = "me",
        local: suspend (String) -> UsernameSearchResult? = { null },
        localById: suspend (String) -> UsernameSearchResult? = { null },
        network: suspend (String) -> UsernameSearchResult? = { null },
        nextAddress: suspend (ContactPaymentTarget) -> Address? = { address }
    ) = ContactPayeeLookup(
        hasIdentity = { hasIdentity },
        ownUsername = { ownUsername },
        localUser = { askedLocal += it; local(it) },
        localUserById = localById,
        networkUser = network,
        contactTarget = { ContactPaymentTarget(ourId, it.dashPayProfile.userId, 1) },
        nextAddress = { target ->
            askedTargets += target
            nextAddress(target)?.let { ContactPaymentAddress(target, it, ContactAddressSource.SDK) }
        },
        // DPNS-like: case-insensitive, with the lookalike substitutions.
        normalize = { it.lowercase().replace('l', '1').replace('i', '1').replace('o', '0') }
    )

    @Test
    fun `a contact who wrote to us is paid at their contact address`() = runBlocking {
        val result = lookup(local = { aliceContact }).lookup("alice")
        assertTrue(result is PayeeLookup.Contact)
        result as PayeeLookup.Contact
        assertEquals(aliceContact, result.userData)
        assertEquals(address, result.address.address)
        assertEquals(listOf(ContactPaymentTarget(ourId, "aliceId", 1)), askedTargets)
    }

    @Test
    fun `usernames are compared as DPNS normalizes them`() = runBlocking {
        lookup(local = { if (it == "a11ce") aliceContact else null }).lookup("ALICE")
        assertEquals(listOf("a11ce"), askedLocal)
        // Our own username, in another case, looks nothing up.
        assertEquals(PayeeLookup.NotContact(null), lookup(ownUsername = "Me").lookup("me"))
        assertEquals(listOf("a11ce"), askedLocal)
    }

    @Test
    fun `anyone else is paid at the link's address, with their profile when found`() = runBlocking {
        assertEquals(PayeeLookup.NotContact(aliceStranger), lookup(local = { aliceStranger }).lookup("alice"))
        assertEquals(PayeeLookup.NotContact(aliceStranger), lookup(network = { aliceStranger }).lookup("alice"))
        assertEquals(PayeeLookup.NotContact(null), lookup().lookup("alice"))
        // A failed profile search only loses the profile: the local data says "not a contact".
        assertEquals(PayeeLookup.NotContact(null), lookup(network = { throw IOException("offline") }).lookup("alice"))
        // Without an identity of ours nothing is looked up.
        assertEquals(PayeeLookup.NotContact(null), lookup(hasIdentity = false, local = { aliceContact }).lookup("alice"))
        assertTrue(askedTargets.isEmpty())
    }

    @Test
    fun `an unreadable lookup pays nothing`() = runBlocking {
        assertEquals(PayeeLookup.Unavailable, lookup(local = { throw IOException("database") }).lookup("alice"))
        // A contact whose address cannot be resolved is not paid at the link's address either.
        assertEquals(PayeeLookup.Unavailable, lookup(local = { aliceContact }, nextAddress = { null }).lookup("alice"))
        assertEquals(
            PayeeLookup.Unavailable,
            lookup(local = { aliceContact }, nextAddress = { throw IOException("sdk") }).lookup("alice")
        )
    }

    @Test
    fun `a contact chosen by id is paid at their contact address, anyone else not at all`() = runBlocking {
        val contact = lookup(localById = { if (it == "aliceId") aliceContact else null }).lookupUserId("aliceId")
        assertTrue(contact is PayeeLookup.Contact)
        assertEquals(PayeeLookup.NotContact(aliceStranger), lookup(localById = { aliceStranger }).lookupUserId("aliceId"))
        assertEquals(PayeeLookup.NotContact(null), lookup().lookupUserId("aliceId"))
        assertEquals(PayeeLookup.Unavailable, lookup(localById = { throw IOException("database") }).lookupUserId("aliceId"))
        assertEquals(
            PayeeLookup.Unavailable,
            lookup(localById = { aliceContact }, nextAddress = { null }).lookupUserId("aliceId")
        )
    }

    @Test
    fun `the contact's channel is the newest request they addressed to us`() = runBlocking {
        val dao = mockk<DashPayContactRequestDao> {
            coEvery { loadToOthers("aliceId") } returns listOf(
                request("aliceId", ourId, 1, 10),
                request("aliceId", ourId, 3, 30),
                // To someone else: never our channel, however new.
                request("aliceId", "otherId", 9, 90)
            )
        }
        assertEquals(
            ContactPaymentTarget(ourId, "aliceId", 3),
            ContactPayeeLookup.contactTargetOf(aliceContact, dao)
        )
    }
}
