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

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.payments.FundingSelectionLock
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [InternalTransferServiceImpl] over the production [DashSdkInternalTransferSource]: which
 * Identity Shielded balance it offers as spendable, and whose identity it means.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class DashSdkInternalTransferSourceTest {
    private val identityId = "G2HnoKSdqpTzcfd1HcU1RYk3R7Zmrc7yPYExrS3bXiDf"
    private val status = MutableStateFlow(ShieldedSyncStatus.READY)
    private val reconciling = MutableStateFlow(false)

    /** What the last completed read of the identity's account answered. */
    private val identityBalance = MutableStateFlow<IdentityShieldedBalance>(IdentityShieldedBalance.Known(Dash.COIN))

    private val shielded = mockk<ShieldedBalanceService> {
        every { shieldedSyncStatus } returns status
        every { shieldedSpendReconciling } returns reconciling
        every { observeIdentityShieldedBalance() } answers {
            identityBalance.onStart { emit(IdentityShieldedBalance.Unknown) }
        }
        coEvery { estimateShieldedFeeCredits(any()) } returns 1_000_000L
    }
    private val external = mockk<ExternalSendService> {
        // The External Send's own predicate, which follows the creation workflow.
        every { observeHasIdentity() } answers { flow { emit(ownRegisteredIdentity(config) != null) } }
    }
    private val config by lazy {
        BlockchainIdentityConfig(ApplicationProvider.getApplicationContext(), mockk(relaxed = true), mockk(relaxed = true))
    }

    private suspend fun ownRegisteredIdentity(config: BlockchainIdentityConfig) = config.ownIdentityIdOrThrow()

    private fun source() = DashSdkInternalTransferSource(mockk(), mockk(), shielded, mockk(), config, mockk())

    private fun service() = InternalTransferServiceImpl(
        external, source(), Dispatchers.Unconfined, retryDelayMs = { 0L }, fundingSelection = FundingSelectionLock()
    )

    private suspend fun maxNow(): Dash? = service().maxSendable(SendBalance.IDENTITY_SHIELDED, SendBalance.SHIELDED)

    @Test
    fun aKnownBalance_isNotOfferedWhileASpendReconciles_thenReadAgain() = runBlocking {
        val offered = mutableListOf<Dash?>()
        val job = launch(Dispatchers.Unconfined) {
            service().observeBalance(SendBalance.IDENTITY_SHIELDED).collect { offered += it }
        }
        assertEquals(listOf(null, Dash.COIN), offered)

        // A local spend: the last amount read still counts the notes it reserved.
        reconciling.value = true
        assertNull(offered.last())
        // The settling pass re-reads the account.
        identityBalance.value = IdentityShieldedBalance.Known(Dash(5_000))
        assertNull(offered.last())
        reconciling.value = false
        assertEquals(listOf(null, Dash.COIN, null, Dash(5_000)), offered)
        job.cancel()
    }

    @Test
    fun aReconciliationRestoredFromItsMarker_offersNothing_norItsMax() = runBlocking {
        reconciling.value = true
        assertEquals(IdentityShieldedBalance.Unknown, source().observeIdentityShieldedBalance().first())
        assertNull(service().observeBalance(SendBalance.IDENTITY_SHIELDED).first())

        // The Max waits for the settled balance, never the one on file.
        var max: Dash? = null
        val job = launch(Dispatchers.Unconfined) { max = maxNow() }
        assertNull(max)
        assertTrue(job.isActive)
        identityBalance.value = IdentityShieldedBalance.Known(Dash(5_000))
        reconciling.value = false
        job.join()
        assertEquals(Dash(4_000), max)
    }

    @Test
    fun aRuntimeNotReady_offersNothing() = runBlocking {
        for (notReady in ShieldedSyncStatus.entries - ShieldedSyncStatus.READY) {
            status.value = notReady
            assertNull("$notReady", service().observeBalance(SendBalance.IDENTITY_SHIELDED).first())
            assertEquals("$notReady", IdentityShieldedBalance.Unknown, source().observeIdentityShieldedBalance().first())
        }
        status.value = ShieldedSyncStatus.READY
        assertEquals(Dash(Dash.COIN.duffs - 1_000), maxNow())
    }

    @Test
    fun aRegisteredIdentity_isTheUsers_whereverItsCreationStands() = runBlocking {
        config.clear()
        assertEquals(false, service().observeHasIdentity().first())
        assertNull(source().ownIdentityIdOrThrow())
        // As RestoreIdentityWorker stores the identity it looked up, one step before IDENTITY_REGISTERED.
        config.insert(BlockchainIdentityData(IdentityCreationState.IDENTITY_REGISTERING, null, null, null, identityId, true))
        for (state in IdentityCreationState.entries) {
            config.updateCreationState(state, null)
            assertEquals("$state", true, service().observeHasIdentity().first())
            assertEquals("$state", identityId, source().ownIdentityIdOrThrow())
        }
    }

    @Test
    fun aLockIntoIdentityShielded_isResolved_whileTheRecoveryIsIncomplete() = runBlocking {
        config.clear()
        val address = ByteArray(43) { 9 }
        val account = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
        val manager = mockk<PlatformWalletManager> {
            coEvery { shieldedIdentityBalance(any(), any()) } returns ShieldedIdentityBalance.Available(account, 1L)
            coEvery { shieldedDefaultAddress(any(), account) } returns address
        }
        val sdk = mockk<DashSdkService> { every { walletManagerOrNull() } returns manager }
        assertEquals(IdentityShieldedAddressRead.NoIdentity, sdkIdentityShieldedAddress(sdk, config, ByteArray(32)))

        config.insert(BlockchainIdentityData(IdentityCreationState.IDENTITY_REGISTERING, null, null, null, identityId, true))
        val read = sdkIdentityShieldedAddress(sdk, config, ByteArray(32))
        assertTrue("$read", (read as? IdentityShieldedAddressRead.Address)?.raw43.contentEquals(address))
    }
}
