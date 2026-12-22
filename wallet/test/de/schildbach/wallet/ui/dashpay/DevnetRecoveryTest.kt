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

package de.schildbach.wallet.ui.dashpay

import de.schildbach.wallet.service.platform.sdk.SdkIdentityQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.bitcoinj.crypto.DeterministicKey
import org.bitcoinj.params.OuzoDevNetParams
import org.bitcoinj.wallet.AuthenticationKeyChain
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dashpay.IdentityStatus
import org.dashj.platform.dashpay.UsernameStatus
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.identity.Identity
import org.junit.Assert.assertThrows
import org.junit.Test

class DevnetRecoveryTest {
    private val ids = mockk<SdkIdentityQueries>()
    private val names = mockk<SdkUsernameQueries>()
    private val repo = testPlatformRepo(sdkIdentityQueries = ids, sdkUsernameQueries = names)
    private val id = Identifier.from(ByteArray(32) { 7 })
    private val target = mockk<BlockchainIdentity>(relaxed = true) {
        every { params } returns OuzoDevNetParams.get()
        every { uniqueIdentifier } returns this@DevnetRecoveryTest.id
    }

    @Test
    fun verifiedIdentityIsReusedWithoutLegacyLookup() = runBlocking {
        val verified = mockk<Identity> { every { id } returns this@DevnetRecoveryTest.id }
        val auth = mockk<AuthenticationGroupExtension>()
        every { target.authenticationGroup } returns auth
        every { auth.currentKey(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY_FUNDING) } returns
            mockk<DeterministicKey>()
        repo.recoverIdentityAsync(target, ByteArray(20), verified)
        verify { target.identity = verified }
        verify { target.registrationStatus = IdentityStatus.REGISTERED }
        verify(exactly = 0) { target.recoverIdentity(any<ByteArray>()) }
        coVerify(exactly = 0) { ids.identityByPublicKeyHash(any()) }
    }

    @Test
    fun unconfirmedClaimCannotAdvanceOrRegisterAgain() {
        coEvery { ids.identityByPublicKeyHash(any()) } returns null
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.recoverIdentityAsync(target, ByteArray(20)) }
        }
        verify(exactly = 0) { target.registrationStatus = IdentityStatus.REGISTERED }
        verify(exactly = 0) { target.recoverIdentity(any<ByteArray>()) }
    }

    @Test
    fun namesUseTheSdkWithoutCallingTheLegacyBridge() = runBlocking {
        every { target.registrationStatus } returns IdentityStatus.REGISTERED
        every { target.usernameStatuses } returns linkedMapOf()
        val labels = listOf("a11ce-8492", "a11ce")
        coEvery { names.recoveryLabels(id) } returns labels
        repo.recoverUsernames(target)
        verify { target.primaryUsername = "a11ce" }
        verify { target.secondaryUsername = "a11ce-8492" }
        verify { target.saveUsernames(labels, UsernameStatus.CONFIRMED) }
        verify(exactly = 0) { target.recoverUsernames() }
    }
}
