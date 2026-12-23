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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.dao.ShieldedDao
import org.dashfoundation.dashsdk.persistence.entities.ShieldedViewingKeyEntity
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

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
    }
    private val external = mockk<ExternalSendService> {
        every { observeHasIdentity() } answers { externalSource().observeOwnIdentityId().map { it.getOrThrow() != null } }
    }
    private val config by lazy {
        BlockchainIdentityConfig(ApplicationProvider.getApplicationContext(), mockk(relaxed = true), mockk(relaxed = true))
    }

    /** The External Send's production source, over the same identity record. */
    private fun externalSource() = DashSdkExternalSendSource(
        mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), config, mockk(), mockk()
    )

    private fun source() = DashSdkInternalTransferSource(mockk(), mockk(), shielded, mockk(), config, mockk())

    private fun service() = InternalTransferServiceImpl(
        external, source(), Dispatchers.Unconfined, retryDelayMs = { 0L }, fundingSelection = FundingSelectionLock()
    )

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
    fun aReconciliationRestoredFromItsMarker_offersNothing() = runBlocking {
        reconciling.value = true
        assertEquals(IdentityShieldedBalance.Unknown, source().observeIdentityShieldedBalance().first())
        assertNull(service().observeBalance(SendBalance.IDENTITY_SHIELDED).first())
    }

    @Test
    fun aRuntimeNotReady_offersNothing() = runBlocking {
        for (notReady in ShieldedSyncStatus.entries - ShieldedSyncStatus.READY) {
            status.value = notReady
            assertNull("$notReady", service().observeBalance(SendBalance.IDENTITY_SHIELDED).first())
            assertEquals("$notReady", IdentityShieldedBalance.Unknown, source().observeIdentityShieldedBalance().first())
        }
        status.value = ShieldedSyncStatus.READY
        assertEquals(Dash.COIN, service().observeBalance(SendBalance.IDENTITY_SHIELDED).filterNotNull().first())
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
            // The External Send, which the Identity balance and Identity -> Core / Platform go
            // through, means the same identity: never offered and then unknown or refused.
            assertEquals("$state", identityId, externalSource().ownIdentityIdOrThrow())
            assertEquals("$state", Result.success(identityId), externalSource().observeOwnIdentityId().first())
        }
    }

    @Test
    fun anUnreadableIdentityRecord_isUnknownToTheExternalSend_neverNoIdentity() = runBlocking {
        val unreadable = mockk<BlockchainIdentityConfig> {
            every { observePreservingErrors(BlockchainIdentityConfig.IDENTITY_ID) } returns flow { throw IOException("disk") }
        }
        val external = DashSdkExternalSendSource(
            mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), unreadable, mockk(), mockk()
        )
        assertTrue(runCatching { external.ownIdentityIdOrThrow() }.exceptionOrNull() is IOException)
        assertTrue(external.observeOwnIdentityId().first().isFailure)
    }

    @Test
    fun aLockIntoIdentityShielded_isResolved_whileTheRecoveryIsIncomplete() = runBlocking {
        config.clear()
        val address = ByteArray(43) { 9 }
        val account = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
        val manager = mockk<PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf("00".repeat(32) to sdkWallet))
            coEvery { shieldedIdentityBalance(any(), any()) } returns ShieldedIdentityBalance.Available(account, 1L)
            coEvery { shieldedDefaultAddress(any(), account) } returns address
        }
        val sdk = sdkOf(manager)
        assertEquals(IdentityShieldedAddressRead.NoIdentity, sdkIdentityShieldedAddress(sdk, config, ByteArray(32)))

        config.insert(BlockchainIdentityData(IdentityCreationState.IDENTITY_REGISTERING, null, null, null, identityId, true))
        val read = sdkIdentityShieldedAddress(sdk, config, ByteArray(32))
        assertTrue("$read", (read as? IdentityShieldedAddressRead.Address)?.raw43.contentEquals(address))
    }

    /** What the SDK wallet still holds: its identities and its shielded accounts' viewing keys. */
    private var identities: () -> List<ManagedPlatformWallet.IdentityState> = { emptyList() }
    private var viewingKeyAccounts: () -> List<Int> = { listOf(0) }
    private val sdkWallet = mockk<ManagedPlatformWallet> {
        coEvery { inMemoryIdentityStates() } answers { identities() }
    }

    private fun sdkOf(manager: PlatformWalletManager?, hasDatabase: Boolean = true): DashSdkService {
        val shieldedDao = mockk<ShieldedDao> {
            coEvery { getViewingKeysByWallet(any()) } answers {
                viewingKeyAccounts().map { ShieldedViewingKeyEntity(ByteArray(32), it, ByteArray(96)) }
            }
        }
        val database = mockk<DashDatabase> { every { shieldedDao() } returns shieldedDao }
        return mockk {
            every { walletManagerOrNull() } returns manager
            every { databaseOrNull() } returns database.takeIf { hasDatabase }
        }
    }

    private fun identityState(watched: Boolean) = ManagedPlatformWallet.IdentityState(
        ByteArray(32) { 1 }, if (watched) -1L else 0L, watched, ManagedPlatformWallet.IdentityStatus.ACTIVE
    )

    @Test
    fun aMissingIdentityId_isNoIdentity_onlyWhenTheSdkWalletShowsNone() = runBlocking {
        config.clear()
        val loaded = mockk<PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf("00".repeat(32) to sdkWallet))
        }
        suspend fun read(sdk: DashSdkService = sdkOf(loaded)) = sdkIdentityShieldedAddress(sdk, config, ByteArray(32))
        // No identity: decided. One the wallet only watches is not its own.
        assertEquals(IdentityShieldedAddressRead.NoIdentity, read())
        identities = { listOf(identityState(watched = true)) }
        assertEquals(IdentityShieldedAddressRead.NoIdentity, read())

        // After a rescan, either trace is enough.
        identities = { listOf(identityState(watched = false)) }
        assertEquals(IdentityShieldedAddressRead.Unknown, read())
        identities = { emptyList() }
        viewingKeyAccounts = { listOf(0, ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE) }
        assertEquals(IdentityShieldedAddressRead.Unknown, read())

        // Not readable now is unknown, never "none".
        viewingKeyAccounts = { listOf(0) }
        assertEquals(IdentityShieldedAddressRead.Unknown, read(sdkOf(null)))
        assertEquals(IdentityShieldedAddressRead.Unknown, read(sdkOf(loaded, hasDatabase = false)))
        val notLoaded = mockk<PlatformWalletManager> { every { wallets } returns MutableStateFlow(emptyMap()) }
        assertEquals(IdentityShieldedAddressRead.Unknown, read(sdkOf(notLoaded)))
        viewingKeyAccounts = { throw IOException("disk") }
        assertTrue(runCatching { read() }.exceptionOrNull() is IOException)
    }
}
