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

import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.PlatformProfile
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.params.KeyParameter
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Optional

/**
 * After the Kotlin SDK confirms a profile write, [PlatformDocumentBroadcastService] reads the
 * committed profile back through the Kotlin SDK. The legacy client ([PlatformService]) is a
 * strict mock here, so a read through it fails the test.
 */
class BroadcastUpdatedProfileTest {

    private val ownUserId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val edited = DashPayProfile(ownUserId, "alice", displayName = "Alice A.", createdAt = 1700000000000L)
    private val committed = PlatformProfile(
        ownerId = Identifier.from(ownUserId),
        displayName = "Alice A.",
        createdAt = 1700000000000L,
        updatedAt = 1700000009000L
    )

    private val legacyClient = mockk<PlatformService>()
    private val platformRepo = mockk<PlatformRepo> {
        coEvery { updateDashPayProfile(any<DashPayProfile>()) } returns Unit
    }
    private val profiles = mockk<SdkProfileQueries>()
    private val writes = mockk<SdkDashPayWrites> {
        coEvery {
            createOrUpdateProfile(ownUserId, any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.Broadcast(Unit)
    }

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = mockk(),
        platform = legacyClient,
        identityRepository = mockk {
            every { blockchainIdentity } returns mockk<BlockchainIdentity> {
                every { uniqueIdString } returns ownUserId
            }
        },
        platformRepo = platformRepo,
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(),
        platformSyncService = mockk(),
        sdkDashPayWrites = writes,
        sdkIdentityVerifyWrites = mockk(),
        sdkWalletBinder = mockk<SdkWalletBinder>(relaxed = true),
        sdkMasternodeQueries = mockk(),
        sdkVoteCasting = mockk(),
        sdkProfileQueries = profiles,
        sdkContactRequestQueries = mockk()
    )

    private fun broadcast() = runBlocking {
        service().broadcastUpdatedProfile(edited, KeyParameter(ByteArray(32)), null)
    }

    @Test
    fun theCommittedProfile_isReadBackThroughTheSdk_andStoredUnderTheSameName() {
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns Optional.of(committed)

        val stored = broadcast()

        assertEquals("alice", stored.username)
        assertEquals("Alice A.", stored.displayName)
        assertEquals(1700000009000L, stored.updatedAt)
        coVerify(exactly = 1) {
            platformRepo.updateDashPayProfile(match<DashPayProfile> { it.username == "alice" && it.updatedAt == 1700000009000L })
        }
    }

    @Test
    fun aReadBackThatIsUnknownOrEmpty_fails_andStoresNothing() {
        // The write is confirmed. What could not be read back is left to the next profile sync.
        for (answer in listOf(null, Optional.empty<PlatformProfile>())) {
            coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns answer

            assertThrows(IllegalStateException::class.java) { broadcast() }
        }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
    }
}
