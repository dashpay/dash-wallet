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

import de.schildbach.wallet.database.entity.IdentityStatus
import de.schildbach.wallet.database.entity.UsernameRequestStatus
import de.schildbach.wallet.database.entity.UsernameStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.dashj.platform.dashpay.IdentityStatus as LegacyIdentityStatus
import org.dashj.platform.dashpay.UsernameRequestStatus as LegacyUsernameRequestStatus
import org.dashj.platform.dashpay.UsernameStatus as LegacyUsernameStatus

/**
 * The wallet-owned status enums must be the legacy ones constant for constant: values stored
 * through the legacy enums have to read back unchanged, and a state must survive the trip into a
 * legacy `BlockchainIdentity` and out again.
 */
class LegacyStatusConvertersTest {

    @Test
    fun `identity status matches the legacy enum by name and position`() {
        assertEquals(LegacyIdentityStatus.values().size, IdentityStatus.entries.size)
        LegacyIdentityStatus.values().forEach { legacy ->
            val own = legacy.toWallet()
            assertEquals(legacy.name, own.name)
            assertEquals(legacy.name, legacy.ordinal, own.ordinal)
            assertEquals(legacy, own.toLegacy())
        }
    }

    @Test
    fun `username status matches the legacy enum by name, position and code`() {
        assertEquals(LegacyUsernameStatus.values().size, UsernameStatus.entries.size)
        LegacyUsernameStatus.values().forEach { legacy ->
            val own = legacy.toWallet()
            assertEquals(legacy.name, own.name)
            assertEquals(legacy.name, legacy.ordinal, own.ordinal)
            assertEquals(legacy.name, legacy.value, own.value)
            assertEquals(legacy, own.toLegacy())
        }
    }

    @Test
    fun `username request status matches the legacy enum by name and position`() {
        assertEquals(LegacyUsernameRequestStatus.values().size, UsernameRequestStatus.entries.size)
        LegacyUsernameRequestStatus.values().forEach { legacy ->
            val own = legacy.toWallet()
            assertEquals(legacy.name, own.name)
            assertEquals(legacy.name, legacy.ordinal, own.ordinal)
            assertEquals(legacy, own.toLegacy())
        }
    }

    @Test
    fun `every wallet-owned state converts to the legacy state of the same name`() {
        IdentityStatus.entries.forEach { assertEquals(it.name, it.toLegacy().name) }
        UsernameStatus.entries.forEach { assertEquals(it.name, it.toLegacy().name) }
        UsernameRequestStatus.entries.forEach { assertEquals(it.name, it.toLegacy().name) }
    }
}
