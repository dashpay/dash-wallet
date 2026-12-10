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

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.CREATION_STATE
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.IDENTITY_ID
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.PREORDER_SALT
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.PREORDER_SALT_SECONDARY
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.USERNAME
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.USERNAME_REGISTRATION_STATUS
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.USERNAME_SECONDARY
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.USERNAME_SECONDARY_REGISTRATION_STATUS
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig.Companion.USING_INVITE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateSecondaryUsernameMigrationTest {
    private val migration = DuplicateSecondaryUsernameMigration

    private fun stored(
        secondary: String?,
        state: IdentityCreationState = IdentityCreationState.DONE,
        usingInvite: Boolean = false
    ): Preferences = preferencesOf(
        CREATION_STATE to state.name,
        USERNAME to "Alice",
        IDENTITY_ID to "6qKq6dvbcJ8fH8ekXCbrbQpNfKPRgcHLw1TEQSyx3KVy",
        USERNAME_REGISTRATION_STATUS to "CONFIRMED",
        PREORDER_SALT to "0101",
        USING_INVITE to usingInvite
    ).toMutablePreferences().apply {
        secondary?.let {
            this[USERNAME_SECONDARY] = it
            this[USERNAME_SECONDARY_REGISTRATION_STATUS] = "CONFIRMED"
            this[PREORDER_SALT_SECONDARY] = "0202"
        }
    }.toPreferences()

    @Test
    fun `a secondary that repeats the primary is dropped and the rest is kept`() = runBlocking {
        val before = stored(secondary = "Alice")
        assertTrue(migration.shouldMigrate(before))

        val after = migration.migrate(before)

        assertEquals(stored(secondary = null), after)
    }

    @Test
    fun `a secondary stored as the primary's normalized label is a repeat too`() = runBlocking {
        assertTrue(migration.shouldMigrate(stored(secondary = "a11ce")))
    }

    @Test
    fun `a distinct or missing secondary is left alone`() = runBlocking {
        assertFalse(migration.shouldMigrate(stored(secondary = "alice2")))
        assertFalse(migration.shouldMigrate(stored(secondary = null)))
    }

    @Test
    fun `an invite before its primary registers keeps its repeated secondary for the lost-primary repair`() =
        runBlocking {
            assertFalse(
                migration.shouldMigrate(
                    stored(secondary = "Alice", state = IdentityCreationState.USERNAME_REGISTERING, usingInvite = true)
                )
            )
            assertTrue(
                migration.shouldMigrate(
                    stored(secondary = "Alice", state = IdentityCreationState.VOTING, usingInvite = true)
                )
            )
            assertTrue(migration.shouldMigrate(stored(secondary = "Alice", usingInvite = true)))
        }

    @Test
    fun `an unreadable creation state is not migrated`() = runBlocking {
        val unknownState = stored(secondary = "Alice", usingInvite = true).toMutablePreferences().apply {
            this[CREATION_STATE] = "SOMETHING_NEW"
        }.toPreferences()

        assertFalse(migration.shouldMigrate(unknownState))
    }
}
