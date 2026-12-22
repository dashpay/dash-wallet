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

package de.schildbach.wallet.database.entity

import de.schildbach.wallet.database.BlockchainStateRoomConverters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the stored form of the wallet-owned status enums. The identity record stores each constant
 * by name and the Room converters by position, so a rename or a reorder would make a value an
 * earlier version wrote read back as a different state, or not at all.
 */
class IdentityStatusTypesTest {
    private val converters = BlockchainStateRoomConverters()

    @Test
    fun `identity status keeps its stored names and positions`() {
        assertEquals(
            listOf("UNKNOWN", "REGISTERING", "REGISTERED", "NOT_REGISTERED", "RETRY"),
            IdentityStatus.entries.map { it.name }
        )
    }

    @Test
    fun `username status keeps its stored names, positions and codes`() {
        assertEquals(
            listOf(
                "NOT_PRESENT" to 0,
                "INITIAL" to 1,
                "PREORDER_REGISTRATION_PENDING" to 2,
                "PREORDERED" to 3,
                "REGISTRATION_PENDING" to 4,
                "CONFIRMED" to 5,
                "TAKEN_ON_NETWORK" to 6,
                "VOTING_PERIOD" to 7,
                "LOCKED" to 8
            ),
            UsernameStatus.entries.map { it.name to it.value }
        )
        // The converter writes the code and reads by position, so the two must agree.
        UsernameStatus.entries.forEach { assertEquals(it.name, it.ordinal, it.value) }
    }

    @Test
    fun `username request status keeps its stored names and positions`() {
        assertEquals(
            listOf("NONE", "SUBMITTING", "SUBMITTED", "VOTING", "APPROVED", "LOST_VOTE", "LOCKED"),
            UsernameRequestStatus.entries.map { it.name }
        )
    }

    @Test
    fun `the Room converters read back what they wrote`() {
        UsernameStatus.entries.forEach {
            assertEquals(it, converters.toUsernameStatus(converters.fromUsernameStatus(it)))
        }
        IdentityStatus.entries.forEach {
            assertEquals(it, converters.toRegistrationStatus(converters.fromRegistrationStatus(it)))
        }
    }

    @Test
    fun `the Room converters keep the values earlier versions stored`() {
        assertEquals(UsernameStatus.CONFIRMED, converters.toUsernameStatus(5))
        assertEquals(UsernameStatus.LOCKED, converters.toUsernameStatus(8))
        assertEquals(0, converters.fromUsernameStatus(null))
        assertEquals(IdentityStatus.REGISTERED, converters.toRegistrationStatus(2))
        assertEquals(IdentityStatus.RETRY, converters.toRegistrationStatus(4))
        assertEquals(-1, converters.fromRegistrationStatus(null))
        assertNull(converters.toRegistrationStatus(-1))
    }
}
