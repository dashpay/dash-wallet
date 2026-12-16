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
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Base58
import org.bouncycastle.crypto.params.KeyParameter
import org.dashj.platform.dashpay.BlockchainIdentity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edit Profile ([PlatformDocumentBroadcastService.broadcastUpdatedProfile]) shares
 * [DashPayProfileWriteLock] with the automatic shielded address publish (MO-1243), and does not
 * create a profile the publish already created.
 */
class PlatformBroadcastProfileLockTest {

    private val ownId = Base58.encode(ByteArray(32) { 3 })

    private val blockchainIdentity = mockk<BlockchainIdentity>(relaxed = true) {
        every { uniqueIdString } returns ownId
    }
    private val identityRepository = mockk<IdentityRepository>(relaxed = true) {
        every { blockchainIdentity } returns this@PlatformBroadcastProfileLockTest.blockchainIdentity
        coEvery { getLocalUserProfile() } returns null
    }

    /** Ambiguous ends the edit right after the SDK write (no reconcile to fake). */
    private val sdkDashPayWrites = mockk<SdkDashPayWrites> {
        coEvery {
            createOrUpdateProfile(any(), any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.Ambiguous(IllegalStateException("unknown"))
    }

    private val lock = DashPayProfileWriteLock()

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = mockk(relaxed = true),
        platform = mockk(relaxed = true),
        identityRepository = identityRepository,
        platformRepo = mockk(relaxed = true),
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(relaxed = true),
        platformSyncService = mockk(relaxed = true),
        sdkDashPayWrites = sdkDashPayWrites,
        sdkIdentityVerifyWrites = mockk(relaxed = true),
        sdkWalletBinder = mockk(relaxed = true),
        sdkMasternodeQueries = mockk(relaxed = true),
        profileWriteLock = lock
    )

    private fun profile(createdAt: Long) = DashPayProfile(ownId, "alice", "Alice", createdAt = createdAt)

    @Test
    fun editProfile_waitsForAPublishThatHoldsTheProfileLock() = runBlocking {
        val publishHolds = CompletableDeferred<Unit>()
        val publishMayFinish = CompletableDeferred<Unit>()
        val publish = launch(Dispatchers.Default) {
            lock.withLock {
                publishHolds.complete(Unit)
                publishMayFinish.await()
            }
        }
        publishHolds.await()

        val edit = async(Dispatchers.Default) {
            runCatching { service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32))) }
        }
        delay(200)
        coVerify(exactly = 0) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any(), any()) }

        publishMayFinish.complete(Unit)
        publish.join()
        assertTrue(withTimeout(5_000) { edit.await() }.isFailure) // Ambiguous surfaces as an error
        coVerify(exactly = 1) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any(), any()) }
        assertFalse(lock.isLocked)
    }

    @Test
    fun editProfile_holdsTheLockAcrossItsWrite() = runBlocking {
        var heldDuringWrite = false
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any(), any())
        } answers {
            heldDuringWrite = lock.isLocked
            SdkWriteResult.Ambiguous(IllegalStateException("unknown"))
        }

        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32))) }

        assertTrue(heldDuringWrite)
        assertFalse(lock.isLocked)
    }

    @Test
    fun editProfile_openedBeforeThePublishCreatedTheProfile_updatesInsteadOfCreating() = runBlocking {
        // The edit was opened with no profile (createdAt 0); the publish created the document and
        // reconciled the local row while the edit waited for the lock.
        coEvery { identityRepository.getLocalUserProfile() } returns profile(createdAt = 1_700_000_000_000L)

        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32))) }

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any(), doCreate = false)
        }
    }

    @Test
    fun editProfile_withNoProfileAnywhere_creates() = runBlocking {
        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32))) }

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any(), doCreate = true)
        }
    }
}
