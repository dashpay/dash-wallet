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
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkProfileMapping
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Base58
import org.bouncycastle.crypto.params.KeyParameter
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edit Profile ([PlatformDocumentBroadcastService.broadcastUpdatedProfile]) shares
 * [DashPayProfileWriteLock] with the automatic shielded address publish (MO-1243). A known
 * createdAt (the caller's or the local row's) means update with no Platform read; with neither,
 * one read of the profile on Platform decides create or update.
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
            createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.Ambiguous(IllegalStateException("unknown"))
    }

    private val lock = DashPayProfileWriteLock()

    private val platform = mockk<PlatformService>(relaxed = true)

    /** The bind the save joins before its write; already done unless a test gates it. */
    private var bindJob: Job = Job().apply { complete() }
    private val bindAsked = CompletableDeferred<Unit>()
    private val sdkWalletBinder = mockk<SdkWalletBinder> {
        every { bindInBackground(any<WalletUnlock>()) } answers {
            bindAsked.complete(Unit)
            bindJob
        }
    }

    private val platformRepo = mockk<de.schildbach.wallet.ui.dashpay.PlatformRepo>(relaxed = true)

    /** Platform has no profile unless a test says otherwise. */
    private val sdkProfileQueries = mockk<SdkProfileQueries> {
        coEvery { currentOwnProfile(ownId) } returns null
    }

    private val remoteCreatedAt = 1_700_000_000_000L

    /** The profile on Platform, as the SDK search returns it. */
    private fun remoteProfile(): OwnProfileRead = checkNotNull(
        SdkProfileMapping.ownProfileFromJson(
            "[{\"\$id\":\"$ownId\",\"\$ownerId\":\"$ownId\",\"\$createdAt\":$remoteCreatedAt," +
                "\"\$updatedAt\":$remoteCreatedAt,\"displayName\":\"Alice\"}]",
            Identifier.from(ownId),
            SdkProfileMapping.minimalDashPayContract(Identifier.from(ByteArray(32) { 9 }))
        )
    )

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = mockk(relaxed = true),
        platform = platform,
        identityRepository = identityRepository,
        platformRepo = platformRepo,
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(relaxed = true),
        platformSyncService = mockk(relaxed = true),
        sdkDashPayWrites = sdkDashPayWrites,
        sdkIdentityVerifyWrites = mockk(relaxed = true),
        sdkWalletBinder = sdkWalletBinder,
        sdkMasternodeQueries = mockk(relaxed = true),
        profileWriteLock = lock,
        sdkProfileQueries = sdkProfileQueries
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
        coVerify(exactly = 0) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }

        publishMayFinish.complete(Unit)
        publish.join()
        assertTrue(withTimeout(5_000) { edit.await() }.isFailure) // Ambiguous surfaces as an error
        coVerify(exactly = 1) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
        assertFalse(lock.isLocked)
    }

    @Test
    fun editProfile_holdsTheLockAcrossItsWrite() = runBlocking {
        var heldDuringWrite = false
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } answers {
            heldDuringWrite = lock.isLocked
            SdkWriteResult.Ambiguous(IllegalStateException("unknown"))
        }

        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32))) }

        assertTrue(heldDuringWrite)
        assertFalse(lock.isLocked)
    }

    @Test
    fun editProfile_aProfileOnPlatformTheLocalRowMissed_updates_andReconcilesTheRow() = runBlocking {
        // The publish created the document, but its read-back failed (or the process died)
        // before it reconciled the local row: the caller and the row both say createdAt 0.
        coEvery { sdkProfileQueries.currentOwnProfile(ownId) } returns remoteProfile()
        coEvery { identityRepository.getLocalUserProfile() } returns profile(createdAt = 0L)

        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32))) }

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), doCreate = false)
        }
        coVerify(exactly = 1) {
            platformRepo.updateDashPayProfile(match<DashPayProfile> { it.createdAt == remoteCreatedAt && it.userId == ownId })
        }
    }

    @Test
    fun editProfile_aKnownCreatedAt_updates_withoutReadingPlatform() = runBlocking {
        // The caller's createdAt is known (the local row says nothing).
        runCatching { service().broadcastUpdatedProfile(profile(createdAt = remoteCreatedAt), KeyParameter(ByteArray(32))) }
        // The local row's createdAt is known (the caller opened the edit with none: the publish
        // created and reconciled the profile while the edit waited for the lock).
        coEvery { identityRepository.getLocalUserProfile() } returns profile(createdAt = remoteCreatedAt)
        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32))) }

        coVerify(exactly = 2) {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), doCreate = false)
        }
        coVerify(exactly = 0) { sdkProfileQueries.currentOwnProfile(any()) }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
    }

    @Test
    fun editProfile_withNoProfileOnPlatform_creates() = runBlocking {
        runCatching { service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32))) }

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), doCreate = true)
        }
    }

    @Test
    fun editProfile_aFailedPlatformRead_failsTheSave_andWritesNothing() = runBlocking {
        val readFailure = IllegalStateException("profile read timed out")
        coEvery { sdkProfileQueries.currentOwnProfile(ownId) } throws readFailure

        val result = runCatching {
            service().broadcastUpdatedProfile(profile(createdAt = 0L), KeyParameter(ByteArray(32)))
        }

        assertEquals(readFailure, result.exceptionOrNull())
        coVerify(exactly = 0) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { blockchainIdentity.registerProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { blockchainIdentity.updateProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        assertFalse(lock.isLocked)
    }

    // ── Kotlin SDK only: read-back, NotBroadcast, avatar ─────────────────

    /** The SDK confirms the write and returns [mergedJson], the merged profile it wrote. */
    private fun broadcasts(mergedJson: String? = """{"displayName":"Alice"}""") {
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.Broadcast(mergedJson)
    }

    /** No dashj-platform call on the Edit Profile write path. */
    private fun verifyNoDashjProfileCalls() {
        verify(exactly = 0) { platform.profiles }
        verify(exactly = 0) { blockchainIdentity.registerProfile(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { blockchainIdentity.updateProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { platformRepo.ensureIdentityChainKeys(any(), any()) }
    }

    @Test
    fun editProfile_afterABroadcast_takesTheProfileReadBackThroughTheSdk() = runBlocking {
        broadcasts()
        coEvery { sdkProfileQueries.currentOwnProfile(ownId) } returns remoteProfile()

        val saved = service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32)))

        assertEquals(remoteCreatedAt, saved.createdAt)
        coVerify(exactly = 1) { platformRepo.updateDashPayProfile(saved) }
        verifyNoDashjProfileCalls()
    }

    @Test
    fun editProfile_aReadBackThatFailsAfterABroadcast_isStillSuccess_andTakesTheMergedProfileTheSdkWrote() =
        runBlocking {
            // The user cleared the display name; the SDK keeps a field sent as null, so Platform
            // still has "Alice", and the merged profile the write returned says so.
            broadcasts(
                """{"displayName":"Alice","publicMessage":"new message","avatarUrl":"https://x/a.png",""" +
                    """"avatarHash":"${"07".repeat(32)}","avatarFingerprint":"${"08".repeat(8)}"}"""
            )
            val local = profile(createdAt = remoteCreatedAt)
            coEvery { identityRepository.getLocalUserProfile() } returns local
            coEvery { sdkProfileQueries.currentOwnProfile(ownId) } throws IllegalStateException("profile read timed out")
            val edited = DashPayProfile(ownId, "alice", "", "new message", createdAt = 0L)

            val saved = service().broadcastUpdatedProfile(edited, KeyParameter(ByteArray(32)))

            assertEquals("Alice", saved.displayName)
            assertEquals("new message", saved.publicMessage)
            assertEquals("https://x/a.png", saved.avatarUrl)
            assertArrayEquals(ByteArray(32) { 7 }, saved.avatarHash)
            assertArrayEquals(ByteArray(8) { 8 }, saved.avatarFingerprint)
            assertEquals(remoteCreatedAt, saved.createdAt)
            assertNotEquals(0L, saved.updatedAt)
            coVerify(exactly = 1) { platformRepo.updateDashPayProfile(saved) }
            verifyNoDashjProfileCalls()
        }

    @Test
    fun editProfile_aReadBackThatFails_withNoMergedProfileEither_leavesTheLocalRowUntouched() = runBlocking {
        for (json in listOf(null, "not json", """{"avatarHash":"zz"}""")) {
            broadcasts(json)
            val local = profile(createdAt = remoteCreatedAt)
            coEvery { identityRepository.getLocalUserProfile() } returns local
            coEvery { sdkProfileQueries.currentOwnProfile(ownId) } throws IllegalStateException("profile read timed out")

            val saved = service().broadcastUpdatedProfile(
                DashPayProfile(ownId, "alice", "Bob", createdAt = 0L),
                KeyParameter(ByteArray(32))
            )

            assertSame(local, saved)
        }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
    }

    @Test
    fun editProfile_writesOnlyAfterTheBindJobCompletes() = runBlocking {
        val bind = Job()
        bindJob = bind
        var bindDoneAtWrite: Boolean? = null
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } answers {
            bindDoneAtWrite = bind.isCompleted
            SdkWriteResult.Broadcast("""{"displayName":"Alice"}""")
        }

        val save = async(Dispatchers.Default) {
            service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32)))
        }
        withTimeout(5_000) { bindAsked.await() }
        bind.complete()
        withTimeout(5_000) { save.await() }

        assertEquals(true, bindDoneAtWrite)
    }

    @Test
    fun editProfile_aBindThatFailed_stillRunsTheWrite_whichFailsWithItsReason() = runBlocking {
        bindJob = Job().apply { completeExceptionally(IllegalStateException("bind failed")) }
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.NotBroadcast("app wallet not bound to the SDK")

        val error = runCatching {
            service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32)))
        }.exceptionOrNull()

        assertTrue(error is ProfileNotSubmittedException)
        assertTrue(error?.message?.contains("app wallet not bound to the SDK") == true)
        coVerify(exactly = 1) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun editProfile_aReadBackThatFindsNothingAfterABroadcast_isStillSuccess() = runBlocking {
        broadcasts()
        // createdAt known from the caller: no Platform read before the write; none after either.
        val saved = service().broadcastUpdatedProfile(profile(createdAt = 5L), KeyParameter(ByteArray(32)))

        assertEquals("Alice", saved.displayName)
        assertEquals(5L, saved.createdAt)
        coVerify(exactly = 1) { platformRepo.updateDashPayProfile(saved) }
    }

    @Test
    fun editProfile_notBroadcast_failsTheSave_withItsReason_andNoDashjCall() = runBlocking {
        val cause = IllegalStateException("bind lookup failed")
        coEvery {
            sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.NotBroadcast("app wallet not bound to the SDK", cause)

        val result = runCatching {
            service().broadcastUpdatedProfile(profile(createdAt = 1L), KeyParameter(ByteArray(32)))
        }

        val error = result.exceptionOrNull()
        assertTrue(error is ProfileNotSubmittedException)
        assertTrue(error?.message?.contains("app wallet not bound to the SDK") == true)
        assertSame(cause, error?.cause)
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        verifyNoDashjProfileCalls()
        assertFalse(lock.isLocked)
    }

    @Test
    fun editProfile_anUnchangedAvatarWithoutItsBytes_goesThroughTheSdk_withNullBytes() = runBlocking {
        broadcasts()
        val url = "https://x/avatar.png"
        coEvery { identityRepository.getLocalUserProfile() } returns
            DashPayProfile(ownId, "alice", "Alice", avatarUrl = url, avatarHash = ByteArray(32), createdAt = 1L)
        val edited = DashPayProfile(ownId, "alice", "Bob", avatarUrl = url, avatarHash = ByteArray(32), createdAt = 1L)

        service().broadcastUpdatedProfile(edited, KeyParameter(ByteArray(32)), avatarBytes = null)

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(ownId, "Bob", null, url, null, false)
        }
        verifyNoDashjProfileCalls()
    }

    @Test
    fun editProfile_aChangedAvatarWithoutItsBytes_failsBeforeTheWrite() = runBlocking {
        broadcasts()
        coEvery { identityRepository.getLocalUserProfile() } returns
            DashPayProfile(ownId, "alice", "Alice", avatarUrl = "https://x/old.png", createdAt = 1L)
        val edited = DashPayProfile(ownId, "alice", "Alice", avatarUrl = "https://x/new.png", createdAt = 1L)

        val result = runCatching {
            service().broadcastUpdatedProfile(edited, KeyParameter(ByteArray(32)), avatarBytes = null)
        }

        assertTrue(result.exceptionOrNull() is ProfileNotSubmittedException)
        coVerify(exactly = 0) { sdkDashPayWrites.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
        verifyNoDashjProfileCalls()
    }

    @Test
    fun editProfile_aChangedAvatarWithItsBytes_goesThroughTheSdk() = runBlocking {
        broadcasts()
        coEvery { identityRepository.getLocalUserProfile() } returns
            DashPayProfile(ownId, "alice", "Alice", avatarUrl = "https://x/old.png", createdAt = 1L)
        val edited = DashPayProfile(ownId, "alice", "Alice", avatarUrl = "https://x/new.png", createdAt = 1L)
        val bytes = ByteArray(4) { 1 }

        service().broadcastUpdatedProfile(edited, KeyParameter(ByteArray(32)), avatarBytes = bytes)

        coVerify(exactly = 1) {
            sdkDashPayWrites.createOrUpdateProfile(ownId, "Alice", null, "https://x/new.png", bytes, false)
        }
    }
}
