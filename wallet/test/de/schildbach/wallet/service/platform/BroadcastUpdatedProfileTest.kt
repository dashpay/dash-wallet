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
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bouncycastle.crypto.params.KeyParameter
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test
import java.util.Optional

/**
 * [PlatformDocumentBroadcastService.broadcastUpdatedProfile] writes through the Kotlin SDK only.
 * The legacy client ([PlatformService]) is a strict mock here, so any call into it fails the
 * test: there is no second writer for a profile the SDK did not write, and no legacy read of
 * the one it did.
 *
 * Once the SDK confirms the write the operation HAS SUCCEEDED, and nothing that follows may fail
 * or stall it: the caller would write again a profile that is written.
 */
class BroadcastUpdatedProfileTest {

    private val ownUserId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val key = KeyParameter(ByteArray(32))
    private val pictureUrl = "https://example.org/alice.png"
    private val image = byteArrayOf(1, 2, 3, 4)

    /** An edit of a profile that exists: `createdAt` is set. */
    private val edited = DashPayProfile(ownUserId, "alice", displayName = "Alice A.", createdAt = 1700000000000L)
    private val committed = PlatformProfile(
        ownerId = Identifier.from(ownUserId),
        displayName = "Alice A.",
        createdAt = 1700000000000L,
        updatedAt = 1700000009000L
    )

    private val legacyClient = mockk<PlatformService>()
    private val identityRepository = mockk<IdentityRepository> {
        every { blockchainIdentity } returns mockk<BlockchainIdentity> {
            every { uniqueIdString } returns ownUserId
        }
    }
    private val platformRepo = mockk<PlatformRepo> {
        coEvery { updateDashPayProfile(any<DashPayProfile>()) } returns Unit
    }
    private val platformSyncService = mockk<PlatformSyncService>(relaxed = true)
    private val profiles = mockk<SdkProfileQueries> {
        coEvery { profileOfIdentityOrNull(any()) } returns Optional.of(committed)
    }
    private val writes = mockk<SdkDashPayWrites> {
        coEvery {
            createOrUpdateProfile(any(), any(), any(), any(), any(), any())
        } returns SdkWriteResult.Broadcast(Unit)
    }
    private val binder = mockk<SdkWalletBinder>(relaxed = true)

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = mockk(),
        platform = legacyClient,
        identityRepository = identityRepository,
        platformRepo = platformRepo,
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(),
        platformSyncService = platformSyncService,
        sdkDashPayWrites = writes,
        sdkIdentityVerifyWrites = mockk(),
        sdkWalletBinder = binder,
        sdkMasternodeQueries = mockk(),
        sdkVoteCasting = mockk(),
        sdkProfileQueries = profiles,
        sdkContactRequestQueries = mockk()
    )

    private fun published(avatarUrl: String) = PlatformProfile(
        ownerId = Identifier.from(ownUserId),
        displayName = "Alice",
        avatarUrl = avatarUrl,
        createdAt = 1700000000000L,
        updatedAt = 1700000001000L
    )

    /** The profile as it was asked for comes back, nothing is stored, and the contact sync is asked. */
    private fun assertLeftToTheContactSync(asked: DashPayProfile, result: DashPayProfile) {
        assertSame(asked, result)
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
    }

    private fun assertNothingWritten() {
        coVerify(exactly = 0) { writes.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        verify(exactly = 0) { platformSyncService.requestContactUpdate() }
    }

    // ── Written and read back ────────────────────────────────────────────

    @Test
    fun theCommittedProfile_isReadBackThroughTheSdk_andStoredUnderTheSameName() = runTest {
        val stored = service().broadcastUpdatedProfile(edited, key, null)

        assertEquals("alice", stored.username)
        assertEquals("Alice A.", stored.displayName)
        assertEquals(1700000009000L, stored.updatedAt)
        coVerifyOrder {
            writes.createOrUpdateProfile(ownUserId, "Alice A.", null, null, null, false)
            profiles.profileOfIdentityOrNull(ownUserId)
            platformRepo.updateDashPayProfile(match<DashPayProfile> { it.username == "alice" && it.updatedAt == 1700000009000L })
        }
        // Stored here, so there is nothing to leave to the contact sync.
        verify(exactly = 0) { platformSyncService.requestContactUpdate() }
        // A row with a creation time is an update: what is published is not asked for first.
        coVerify(exactly = 1) { profiles.profileOfIdentityOrNull(ownUserId) }
    }

    // ── Create or update ─────────────────────────────────────────────────

    /** A row with no creation time: the wallet has not seen a profile for the identity. */
    private val notSeen = DashPayProfile(ownUserId, "alice", displayName = "Alice", publicMessage = "hello")

    @Test
    fun aProfileTheWalletHasNotSeen_isCreated_whenPlatformPublishesNone() = runTest {
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returnsMany listOf(
            Optional.empty(), // what is published, before the write
            Optional.of(committed) // the read-back
        )

        service().broadcastUpdatedProfile(notSeen, key, null)

        coVerifyOrder {
            profiles.profileOfIdentityOrNull(ownUserId)
            writes.createOrUpdateProfile(ownUserId, "Alice", "hello", null, null, true)
        }
    }

    @Test
    fun aProfileTheWalletHasNotSeen_isUpdated_whenPlatformPublishesOne() = runTest {
        // Created a moment ago and not read back, or on another device: creating it again
        // would be refused.
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returnsMany listOf(
            Optional.of(published("")),
            Optional.of(committed)
        )

        service().broadcastUpdatedProfile(notSeen, key, null)

        coVerify(exactly = 1) { writes.createOrUpdateProfile(ownUserId, "Alice", "hello", null, null, false) }
    }

    @Test
    fun aProfileTheWalletHasNotSeen_isNotSent_whenWhatIsPublishedIsUnknown() = runTest {
        // Unknown is neither "none published" (create) nor "one published" (update).
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns null

        try {
            service().broadcastUpdatedProfile(notSeen, key, null)
            fail("an unknown published profile decides neither create nor update")
        } catch (e: ProfileNotSentException) {
            assertEquals(
                "the wallet has not seen a profile for the identity, and the published profile could not be read",
                e.reason
            )
        }
        assertNothingWritten()
    }

    @Test
    fun theWalletIsBoundForAnSdkOnlyWrite_whateverTheFlagsSay() = runTest {
        service().broadcastUpdatedProfile(edited, key, null)

        verify(exactly = 1) {
            binder.bindForSdkOnlyWriteInBackground(match { it is WalletUnlock.EncryptionKey && it.key === key })
        }
        verify(exactly = 0) { binder.bindInBackground(any<WalletUnlock>()) }
    }

    // ── The picture ──────────────────────────────────────────────────────

    @Test
    fun aPictureWithItsImage_isWrittenWithBoth_withoutAskingWhatIsPublished() = runTest {
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl, createdAt = 1700000000000L)

        service().broadcastUpdatedProfile(profile, key, image)

        coVerify(exactly = 1) { writes.createOrUpdateProfile(ownUserId, null, null, pictureUrl, image, false) }
        // One read: the read-back. The published profile was not asked for first.
        coVerify(exactly = 1) { profiles.profileOfIdentityOrNull(ownUserId) }
    }

    @Test
    fun aNewProfile_withAPictureAndItsImage_isCreatedWithBoth() = runTest {
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl)
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returnsMany listOf(
            Optional.empty(),
            Optional.of(committed)
        )

        service().broadcastUpdatedProfile(profile, key, image)

        coVerify(exactly = 1) { writes.createOrUpdateProfile(ownUserId, null, null, pictureUrl, image, true) }
    }

    @Test
    fun whatIsPublished_isReadOnceAtMostBeforeTheWrite() = runTest {
        // A row with no creation time and a picture without its image both ask what is
        // published. One answer serves both, so they cannot disagree.
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl)
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returnsMany listOf(
            Optional.of(published(pictureUrl)), // before the write
            Optional.of(committed) // the read-back
        )

        service().broadcastUpdatedProfile(profile, key, null)

        coVerify(exactly = 1) { writes.createOrUpdateProfile(ownUserId, null, null, null, null, false) }
        coVerify(exactly = 2) { profiles.profileOfIdentityOrNull(ownUserId) }
    }

    @Test
    fun thePublishedPicture_whoseImageCouldNotBeFetched_isLeftAsItIs_andTheRestIsWritten() = runTest {
        // The digests of the published picture stay with it: the update names no picture.
        val profile = DashPayProfile(
            ownUserId, "alice", displayName = "Alice A.", avatarUrl = pictureUrl,
            avatarHash = ByteArray(32) { 1 }, avatarFingerprint = ByteArray(8) { 2 }, createdAt = 1700000000000L
        )
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returnsMany listOf(
            Optional.of(published(pictureUrl)), // what is published, before the write
            Optional.of(committed) // the read-back
        )

        val stored = service().broadcastUpdatedProfile(profile, key, null)

        assertEquals(1700000009000L, stored.updatedAt)
        coVerifyOrder {
            profiles.profileOfIdentityOrNull(ownUserId)
            writes.createOrUpdateProfile(ownUserId, "Alice A.", null, null, null, false)
        }
    }

    @Test
    fun anotherPicture_whoseImageCouldNotBeFetched_isNotSent() = runTest {
        // A URL alone would be published with the digests of the previous picture, or with none.
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl, createdAt = 1700000000000L)
        val publishedAnswers = listOf(
            Optional.of(published("https://example.org/old.png")), // a different picture
            Optional.of(published("")), // no picture
            Optional.empty() // no profile
        )
        for (answer in publishedAnswers) {
            coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns answer

            try {
                service().broadcastUpdatedProfile(profile, key, null)
                fail("a picture without its image must not be written: published=$answer")
            } catch (e: ProfileNotSentException) {
                assertEquals("the picture could not be downloaded", e.reason)
            }
        }
        assertNothingWritten()
    }

    @Test
    fun aPictureWithoutItsImage_whenThePublishedProfileIsUnknown_isNotSent() = runTest {
        // Unknown is not "the same picture": the update could keep the digests of another one.
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl, createdAt = 1700000000000L)
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns null

        try {
            service().broadcastUpdatedProfile(profile, key, null)
            fail("an unknown published profile must not be taken for one with this picture")
        } catch (e: ProfileNotSentException) {
            assertEquals(
                "the picture could not be downloaded, and the published profile could not be read",
                e.reason
            )
        }
        assertNothingWritten()
    }

    @Test
    fun aNewProfile_withAPictureButNoImage_isNotSent() = runTest {
        val profile = DashPayProfile(ownUserId, "alice", avatarUrl = pictureUrl)
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns Optional.empty()

        try {
            service().broadcastUpdatedProfile(profile, key, null)
            fail("a new profile cannot publish a picture without its image")
        } catch (e: ProfileNotSentException) {
            assertEquals("the picture could not be downloaded", e.reason)
        }
        assertNothingWritten()
    }

    // ── Written, not read back: success, and the contact sync does the rest ─

    @Test
    fun aProfileThatCouldNotBeReadBack_isStillASuccess_leftToTheContactSync() = runTest {
        for (answer in listOf(null, Optional.empty<PlatformProfile>())) {
            coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns answer

            assertSame(edited, service().broadcastUpdatedProfile(edited, key, null))
        }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        verify(exactly = 2) { platformSyncService.requestContactUpdate() }
    }

    @Test
    fun aReadBackThatFails_isNonFatal_andDefersToTheContactSync() = runTest {
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } throws RuntimeException("boom")

        assertLeftToTheContactSync(edited, service().broadcastUpdatedProfile(edited, key, null))
    }

    @Test
    fun aReadBackThatHangs_isCapped_andDefersToTheContactSync() = runTest {
        // A read that never returns: the cap must cut it loose instead of holding the caller
        // (a Worker driving the edit screen).
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } coAnswers { awaitCancellation() }

        assertLeftToTheContactSync(edited, service().broadcastUpdatedProfile(edited, key, null))
    }

    @Test
    fun aRowThatCouldNotBeStored_doesNotFailAWrittenProfile_leftToTheContactSync() = runTest {
        coEvery { platformRepo.updateDashPayProfile(any<DashPayProfile>()) } throws IllegalStateException("db closed")

        assertLeftToTheContactSync(edited, service().broadcastUpdatedProfile(edited, key, null))
    }

    @Test
    fun aContactSyncThatCannotBeAsked_doesNotFailAWrittenProfile() = runTest {
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } returns null
        every { platformSyncService.requestContactUpdate() } throws IllegalStateException("sync stopped")

        assertSame(edited, service().broadcastUpdatedProfile(edited, key, null))
    }

    @Test
    fun cancellationDuringTheReadBack_isRethrown() {
        coEvery { profiles.profileOfIdentityOrNull(ownUserId) } throws CancellationException("cancelled")

        assertThrows(CancellationException::class.java) {
            runBlocking<Unit> { service().broadcastUpdatedProfile(edited, key, null) }
        }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
    }

    // ── Not sent ─────────────────────────────────────────────────────────

    @Test
    fun aProfileTheSdkDidNotWrite_isReportedAsNotSent_withNoSecondWriter() = runTest {
        val cause = DashSdkError.InvalidState("identity not managed")
        coEvery { writes.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) } returns
            SdkWriteResult.NotBroadcast("identity not managed by the SDK wallet", cause)

        try {
            service().broadcastUpdatedProfile(edited, key, null)
            fail("a profile that was not written must not be reported as written")
        } catch (e: ProfileNotSentException) {
            assertEquals("identity not managed by the SDK wallet", e.reason)
            assertSame(cause, e.cause)
        }

        // The legacy client is a strict mock: reaching here means it was never asked to write.
        coVerify(exactly = 0) { profiles.profileOfIdentityOrNull(any()) }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        verify(exactly = 0) { platformSyncService.requestContactUpdate() }
        // The SDK wallet may not manage the identity: one more scan is asked for.
        verify(exactly = 1) { binder.rearmIdentityDiscovery() }
    }

    @Test
    fun anIdentityThatIsNotLoaded_writesNothing() = runTest {
        every { identityRepository.blockchainIdentity } returns null

        try {
            service().broadcastUpdatedProfile(edited, key, null)
            fail("no identity, no profile")
        } catch (e: ProfileNotSentException) {
            assertEquals("the identity is not loaded", e.reason)
        }

        assertNothingWritten()
    }

    // ── May be written ───────────────────────────────────────────────────

    @Test
    fun aProfileThatMayHaveBeenWritten_surfacesTheSdkError_andIsNotStoredOrWrittenAgain() = runTest {
        val cause = DashSdkError.NetworkError("dapi unreachable")
        coEvery { writes.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) } returns
            SdkWriteResult.Ambiguous(cause)

        try {
            service().broadcastUpdatedProfile(edited, key, null)
            fail("an unknown outcome must not be reported as written")
        } catch (e: DashSdkError.NetworkError) {
            assertSame(cause, e)
        }

        coVerify(exactly = 1) { writes.createOrUpdateProfile(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { profiles.profileOfIdentityOrNull(any()) }
        coVerify(exactly = 0) { platformRepo.updateDashPayProfile(any<DashPayProfile>()) }
        verify(exactly = 0) { binder.rearmIdentityDiscovery() }
    }
}
