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

import android.app.Application
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.more.connections.AppConnectKeyStateTest
import io.mockk.every
import io.mockk.mockk
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.WalletEx
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dashpay.UsernameStatus
import org.dashj.platform.sdk.platform.Platform
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [IdentityRepositoryImpl.initBlockchainIdentity] rebuilding the dashj identity from the saved record. */
@RunWith(RobolectricTestRunner::class)
@Config(
    application = Application::class,
    sdk = [29],
    manifest = Config.NONE,
    shadows = [AppConnectKeyStateTest.ShadowSdkEnums::class]
)
class IdentityHydrationTest {
    private val params = TestNet3Params.get()

    private fun hydrate(data: BlockchainIdentityData): BlockchainIdentity {
        val walletApplication = mockk<WalletApplication>(relaxed = true)
        every { walletApplication.authenticationGroupExtension } returns AuthenticationGroupExtension(params)
        val sdkPlatform = mockk<Platform>(relaxed = true)
        every { sdkPlatform.params } returns params
        val platformRepo = mockk<PlatformRepo>(relaxed = true)
        every { platformRepo.platform.platform } returns sdkPlatform
        val repository = IdentityRepositoryImpl(
            walletApplication, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), platformRepo,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        )
        return repository.initBlockchainIdentity(data, mockk<WalletEx>(relaxed = true))
    }

    private fun record(
        state: IdentityCreationState,
        secondary: String? = null,
        salt: ByteArray? = null,
        secondarySalt: ByteArray? = null
    ) = BlockchainIdentityData(
        creationState = state,
        creationStateErrorMessage = null,
        username = "alice",
        usernameSecondary = secondary,
        userId = "6qKq6dvbcJ8fH8ekXCbrbQpNfKPRgcHLw1TEQSyx3KVy",
        restoring = false,
        preorderSalt = salt,
        preorderSaltSecondary = secondarySalt
    )

    @Test
    fun `saved preorder salts are the ones the reveal uses after a restart`() {
        val salt = ByteArray(32) { 1 }
        val secondarySalt = ByteArray(32) { 2 }

        val identity = hydrate(record(IdentityCreationState.PREORDER_REGISTERED, "alice2", salt, secondarySalt))

        assertArrayEquals(salt, identity.saltForUsername("alice", false))
        assertArrayEquals(secondarySalt, identity.saltForUsername("alice2", false))
    }

    @Test
    fun `a one-name identity reloads without a secondary`() {
        val record = record(IdentityCreationState.DONE).apply { usernameStatus = UsernameStatus.CONFIRMED }

        val identity = hydrate(record)

        assertEquals("alice", identity.primaryUsername)
        assertNull(identity.secondaryUsername)
        assertEquals(UsernameStatus.CONFIRMED, identity.usernameStatuses["alice"]?.usernameStatus)
    }
}
