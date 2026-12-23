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

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.service.platform.sdk.SdkDpnsMapping
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.DomainDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The contact list looks names up by the identity a name records, so each name has to be
 * attributed to that identity. Attributing it to the document's owner gives the name to the wrong
 * identity whenever the two differ, and leaves the contact it belongs to without one.
 */
class ContactNameByIdentityTest {
    private val contract = SdkDpnsMapping.minimalDpnsContract(Identifier.from(ByteArray(32) { 1 }))
    private val contact = Identifier.from(ByteArray(32) { 7 })
    private val otherOwner = Identifier.from(ByteArray(32) { 9 })

    private fun name(label: String, recordsIdentity: Identifier, owner: Identifier = recordsIdentity) =
        DomainDocument(
            checkNotNull(
                SdkDpnsMapping.documentsFromSearchJson(
                    """[{"label":"$label","normalizedLabel":"${DpnsNames.normalizeLabel(label)}",""" +
                        """"ownerId":"$owner","recordsIdentityId":"$recordsIdentity"}]""",
                    contract
                )
            ).single()
        )

    @Test
    fun `a name is attributed to the identity it records, not to the document's owner`() {
        val transferred = name("alice", recordsIdentity = contact, owner = otherOwner)

        assertEquals(contact, transferred.namedIdentityId())

        val byIdentity = contactNameByIdentity(listOf(transferred))
        assertEquals(setOf(contact), byIdentity.keys)
        assertEquals("alice", byIdentity.getValue(contact).label)
        assertFalse(byIdentity.containsKey(otherOwner))
    }

    @Test
    fun `an ordinary registration is attributed to its owner, which it also records`() {
        val byIdentity = contactNameByIdentity(listOf(name("alice", contact)))

        assertEquals("alice", byIdentity.getValue(contact).label)
    }

    @Test
    fun `an instant name registered next to a contested one gives way to it`() {
        // "alice2" is not contestable and contains "alice", the identity's contested name.
        val byIdentity = contactNameByIdentity(listOf(name("alice2", contact), name("alice", contact)))

        assertEquals("alice", byIdentity.getValue(contact).label)
    }

    @Test
    fun `two identities each keep their own name, whoever owns the documents`() {
        val byIdentity = contactNameByIdentity(
            listOf(
                name("alice", recordsIdentity = contact, owner = otherOwner),
                name("bob", recordsIdentity = otherOwner)
            )
        )

        assertEquals("alice", byIdentity.getValue(contact).label)
        assertEquals("bob", byIdentity.getValue(otherOwner).label)
    }
}
