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

package de.schildbach.wallet.service.platform.sdk

import de.schildbach.wallet.service.platform.WALLET_UTILS_ID
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.IdentityState
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.IdentityStatus
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SdkTxMetadataIdentityTest {
    private fun key(
        id: Int,
        purpose: KeyPurpose = KeyPurpose.ENCRYPTION,
        level: SecurityLevel = SecurityLevel.MEDIUM,
        disabled: Boolean = false
    ) = PersistedIdentityKey(
        id, purpose.ffiValue.toString(), "0", level.ffiValue.toString(), disabled, ByteArray(33)
    )

    private val auth = key(2, KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH)

    @Test
    fun usesTheManagedOwnersIndexAndRejectsAmbiguousOrWatchedSlots() {
        val wallet = mockk<ManagedPlatformWallet>()
        val other = IdentityState(ByteArray(32), 0L, false, IdentityStatus.ACTIVE)
        val state = IdentityState(ByteArray(32) { 1 }, 7L, false, IdentityStatus.ACTIVE)
        val owner = Base58.encode(state.identityId)
        coEvery { wallet.inMemoryIdentityStates() } returns listOf(other, state)
        val managed = runBlocking { wallet.txMetadataIdentity(owner) }
        assertEquals(7, managed.registrationIndex)
        assertArrayEquals(state.identityId, managed.identityId)
        for (invalid in listOf(
            listOf(other), listOf(state.copy(watched = true)), listOf(state, state.copy(index = 8L)),
            listOf(state.copy(index = -1L)), listOf(state.copy(index = 1L shl 31))
        )) {
            coEvery { wallet.inMemoryIdentityStates() } returns invalid
            assertThrows(IllegalStateException::class.java) { runBlocking { wallet.txMetadataIdentity(owner) } }
        }
    }

    @Test
    fun picksFirstEnabledEncryptionKeyRegardlessOfDatabaseOrder() {
        val keys = listOf(auth, key(8), key(3, disabled = true), key(5), key(4))
        assertEquals(4, IdentityKeySnapshot(7, keys).txMetadataRootIndex(7))
    }

    @Test
    fun fallsBackToHighAuthenticationOnly() {
        val keys = listOf(
            key(0, KeyPurpose.AUTHENTICATION, SecurityLevel.MASTER),
            key(1, level = SecurityLevel.HIGH), key(4, disabled = true), key(5, KeyPurpose.DECRYPTION)
        )
        assertEquals(2, IdentityKeySnapshot(0, keys + auth).txMetadataRootIndex(0))
        assertThrows(IllegalStateException::class.java) {
            IdentityKeySnapshot(0, keys + auth.copy(disabled = true)).txMetadataRootIndex(0)
        }
    }

    @Test
    fun refusesMissingOrInconsistentIdentitySlots() {
        assertThrows(IllegalStateException::class.java) { IdentityKeySnapshot(0, listOf(auth)).txMetadataRootIndex(7) }
        assertThrows(IllegalStateException::class.java) { IdentityKeySnapshot(0, emptyList()).txMetadataRootIndex(0) }
        assertThrows(IllegalStateException::class.java) { IdentityKeySnapshot(0, listOf(key(-1))).txMetadataRootIndex(0) }
    }

    @Test
    fun idsAreExactly32BytesAndKeepLeadingZeros() {
        val id = ByteArray(32).apply { this[31] = 1 }
        assertArrayEquals(id, txMetadataIdBytes(Base58.encode(id)))
        assertEquals(WALLET_UTILS_ID, Base58.encode(txMetadataIdBytes(WALLET_UTILS_ID)))
        for (bad in listOf("1".repeat(31), "1".repeat(33), "0".repeat(32), "")) {
            assertThrows(Exception::class.java) { txMetadataIdBytes(bad) }
        }
    }
}
