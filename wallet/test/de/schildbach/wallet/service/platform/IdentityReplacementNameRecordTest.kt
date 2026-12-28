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

import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.UsernameStatus
import de.schildbach.wallet.service.DashSystemService
import de.schildbach.wallet.service.platform.sdk.PlatformProfile
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dashpay.IdentityStatus
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dashpay.UsernameStatus as LegacyUsernameStatus
import org.junit.Assert.assertArrayEquals
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Optional

/**
 * A name-only retry after a lost or locked vote (match master): the requested replacement
 * becomes the primary/display name and the registered instant secondary stays the secondary.
 * Driven through the repository's real record update from the recovered dashj names, which is
 * what the recovery handed the identity after a name-only retry registers the replacement runs.
 */
class IdentityReplacementNameRecordTest {
    private val identityId = "6qKq6dvbcJ8fH8ekXCbrbQpNfKPRgcHLw1TEQSyx3KVy"

    private fun repository(): IdentityRepositoryImpl {
        val storage = mockk<BlockchainIdentityConfig>(relaxed = true)
        coEvery { storage.get(BlockchainIdentityConfig.CREATION_STATE) } returns IdentityCreationState.USERNAME_REGISTERING.name
        coEvery { storage.requestedNames() } returns null
        return IdentityRepositoryImpl(
            walletApplication = mockk<WalletApplication>(relaxed = true),
            appDatabase = mockk<AppDatabase>(relaxed = true),
            blockchainIdentityDataStorage = storage,
            walletDataProvider = mockk<WalletData>(relaxed = true),
            platformRepo = mockk<PlatformRepo>(relaxed = true),
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            dashSystemService = mockk<DashSystemService>(relaxed = true),
            sdkUsernameQueries = mockk<SdkUsernameQueries>(relaxed = true),
            sdkProfileQueries = mockk<SdkProfileQueries>(relaxed = true),
            sdkIdentityQueries = mockk(relaxed = true)
        )
    }

    /** What dashj's recoverUsernames() leaves behind: NORMALIZED labels. */
    private fun recovered(primary: String, secondary: String?): BlockchainIdentity =
        mockk(relaxed = true) {
            every { registrationStatus } returns IdentityStatus.REGISTERED
            every { primaryUsername } returns DpnsNames.normalizeLabel(primary)
            every { currentUsername } returns DpnsNames.normalizeLabel(primary)
            every { secondaryUsername } returns secondary?.let { DpnsNames.normalizeLabel(it) }
            every { uniqueIdString } returns identityId
        }

    private fun record(primary: String, secondary: String?) = BlockchainIdentityData(
        creationState = IdentityCreationState.USERNAME_REGISTERING,
        creationStateErrorMessage = null,
        username = primary,
        usernameSecondary = secondary,
        userId = identityId,
        restoring = true
    )

    @Test
    fun `a pending non-contestable replacement is not overwritten by the registered secondary`() = runBlocking {
        // before the name step: only the instant secondary is on chain
        val data = record(primary = "replacement22", secondary = "brimoztest3")
        repository().updateBlockchainIdentityData(data, recovered(primary = "brimoztest3", secondary = null))

        assertEquals("the requested label survives for the name step to read", "replacement22", data.username)
        assertEquals("brimoztest3", data.usernameSecondary)
    }

    @Test
    fun `a pending contestable replacement is not overwritten by the registered secondary`() = runBlocking {
        val data = record(primary = "replacement", secondary = "brimoztest3")
        repository().updateBlockchainIdentityData(data, recovered(primary = "brimoztest3", secondary = null))

        assertEquals("replacement", data.username)
        assertEquals("brimoztest3", data.usernameSecondary)
    }

    @Test
    fun `after it registers the replacement is the display name and the secondary stays`() = runBlocking {
        // both names on chain; dashj may adopt either one as "primary"
        val pickedSecondary = record(primary = "replacement22", secondary = "brimoztest3")
        repository().updateBlockchainIdentityData(
            pickedSecondary,
            recovered(primary = "brimoztest3", secondary = "replacement22")
        )
        assertEquals("replacement22", pickedSecondary.username)
        assertEquals("brimoztest3", pickedSecondary.usernameSecondary)

        val pickedReplacement = record(primary = "replacement22", secondary = "brimoztest3")
        repository().updateBlockchainIdentityData(
            pickedReplacement,
            recovered(primary = "replacement22", secondary = "brimoztest3")
        )
        assertEquals("replacement22", pickedReplacement.username)
        assertEquals("brimoztest3", pickedReplacement.usernameSecondary)
    }

    @Test
    fun `a registered replacement's status and salt replace the lost name's in the primary fields`() = runBlocking {
        val lostSalt = byteArrayOf(1, 1, 1)
        val replacementSalt = byteArrayOf(2, 2, 2)
        val secondarySalt = byteArrayOf(3, 3, 3)
        val data = record(primary = "replacement22", secondary = "brimoztest3").apply {
            usernameStatus = UsernameStatus.LOCKED
            preorderSalt = lostSalt
        }
        // dashj adopted the instant secondary as "primary" and calls the replacement "secondary"
        val identity = recovered(primary = "brimoztest3", secondary = "replacement22").apply {
            // keyed on the NORMALIZED labels, like dashj's maps
            every { statusOfUsername(DpnsNames.normalizeLabel("replacement22")) } returns LegacyUsernameStatus.CONFIRMED
            every { saltForUsername(DpnsNames.normalizeLabel("replacement22"), false) } returns replacementSalt
            every { statusOfUsername(DpnsNames.normalizeLabel("brimoztest3")) } returns LegacyUsernameStatus.CONFIRMED
            every { saltForUsername(DpnsNames.normalizeLabel("brimoztest3"), false) } returns secondarySalt
        }

        repository().updateBlockchainIdentityData(data, identity)

        assertEquals("replacement22", data.username)
        assertEquals(UsernameStatus.CONFIRMED, data.usernameStatus)
        assertArrayEquals(replacementSalt, data.preorderSalt)
        assertEquals("not duplicated into the secondary", "brimoztest3", data.usernameSecondary)
        assertArrayEquals(secondarySalt, data.preorderSaltSecondary)
    }

    @Test
    fun `a dual replacement in its vote is kept when recovery only finds the old instant name`() = runBlocking {
        // lost primary + registered instant alice2; the replacement is bobby (contested) + bobby2
        // (instant). bobby is in its vote, bobby2 failed: recovery sees only alice2, which is not
        // the record's secondary, and adopting it would drop the paid contest
        val storage = mockk<BlockchainIdentityConfig>(relaxed = true)
        coEvery { storage.get(BlockchainIdentityConfig.CREATION_STATE) } returns IdentityCreationState.USERNAME_REGISTERING.name
        coEvery { storage.requestedNames() } returns RequestedNameContext(identityId, "bobby", "bobby2")
        val repository = IdentityRepositoryImpl(
            walletApplication = mockk<WalletApplication>(relaxed = true),
            appDatabase = mockk<AppDatabase>(relaxed = true),
            blockchainIdentityDataStorage = storage,
            walletDataProvider = mockk<WalletData>(relaxed = true),
            platformRepo = mockk<PlatformRepo>(relaxed = true),
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            dashSystemService = mockk<DashSystemService>(relaxed = true),
            sdkUsernameQueries = mockk<SdkUsernameQueries>(relaxed = true),
            sdkProfileQueries = mockk<SdkProfileQueries>(relaxed = true),
            sdkIdentityQueries = mockk(relaxed = true)
        )
        val data = record(primary = "bobby", secondary = "bobby2")

        repository.updateBlockchainIdentityData(data, recovered(primary = "alice2", secondary = null))

        assertEquals("the requested replacement stays the name", "bobby", data.username)
        assertEquals("bobby2", data.usernameSecondary)
    }

    @Test
    fun `an unreadable requested-names read keeps the record's primary`() = runBlocking {
        // a failed read is not "nothing requested": adopting would drop a pending replacement
        val storage = mockk<BlockchainIdentityConfig>(relaxed = true)
        coEvery { storage.get(BlockchainIdentityConfig.CREATION_STATE) } returns IdentityCreationState.USERNAME_REGISTERING.name
        coEvery { storage.requestedNames() } throws java.io.IOException("datastore unreadable")
        val repository = IdentityRepositoryImpl(
            walletApplication = mockk<WalletApplication>(relaxed = true),
            appDatabase = mockk<AppDatabase>(relaxed = true),
            blockchainIdentityDataStorage = storage,
            walletDataProvider = mockk<WalletData>(relaxed = true),
            platformRepo = mockk<PlatformRepo>(relaxed = true),
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            dashSystemService = mockk<DashSystemService>(relaxed = true),
            sdkUsernameQueries = mockk<SdkUsernameQueries>(relaxed = true),
            sdkProfileQueries = mockk<SdkProfileQueries>(relaxed = true),
            sdkIdentityQueries = mockk(relaxed = true)
        )
        val data = record(primary = "bobby", secondary = "bobby2")

        repository.updateBlockchainIdentityData(data, recovered(primary = "alice2", secondary = null))

        assertEquals("bobby", data.username)
    }

    @Test
    fun `a genuine restore still adopts the recovered name`() = runBlocking {
        // no requested names on record: the on-chain name wins, as before
        val data = record(primary = "bobby", secondary = "bobby2")
        repository().updateBlockchainIdentityData(data, recovered(primary = "alice2", secondary = null))

        assertEquals("the recovered (normalized) name", DpnsNames.normalizeLabel("alice2"), data.username)
    }

    @Test
    fun `with no secondary the replacement is simply the recovered name`() = runBlocking {
        val data = record(primary = "replacement22", secondary = null)
        repository().updateBlockchainIdentityData(data, recovered(primary = "replacement22", secondary = null))

        assertEquals("replacement22", data.username)
    }

    // ── an ordinary recovery retry after the handoff worker failed (review r4301924854) ──

    /** The record an ordinary (not fromCreation) RestoreIdentityWorker run starts from. */
    private fun ordinaryRetrySeed(persisted: BlockchainIdentityData, requested: RequestedNameContext?) =
        recoverySeedRecord(persisted, requested, identityId, fromCreation = false)
            ?: BlockchainIdentityData(IdentityCreationState.NONE, null, null, null, null, true)

    @Test
    fun `an ordinary retry after a failed handoff keeps the replacement name and its contest`() = runBlocking {
        // the handoff worker failed before finishRestoration: the record is restoring, and the
        // tile retry (or the background discovery) runs the worker again without fromCreation
        val failedHandoff = record(primary = "replacement", secondary = "brimoztest3")
        val requested = RequestedNameContext(identityId, "replacement", null)

        val seed = ordinaryRetrySeed(failedHandoff, requested)
        // the replacement is still in its vote: only the instant secondary is a registered domain
        repository().updateBlockchainIdentityData(seed, recovered(primary = "brimoztest3", secondary = null))

        assertEquals("the replacement stays the requested name", "replacement", seed.username)
        assertEquals("brimoztest3", seed.usernameSecondary)
        // the contested-name scan reads that name (the USERNAME pref the record is saved to)
        val candidates = de.schildbach.wallet.service.platform.work.contestedNameCandidates(
            currentUsername = "brimoztest3",
            primaryUsername = "brimoztest3",
            secondaryUsername = null,
            usernameStatusKeys = emptyList(),
            requestedLabel = seed.username
        )
        assertTrue("its contest is scanned: $candidates", DpnsNames.normalizeLabel("replacement") in candidates)
    }

    @Test
    fun `a genuine restore, or another identity's requested names, starts from an empty record`() {
        val persisted = record(primary = "replacement", secondary = "brimoztest3")

        assertEquals(null, recoverySeedRecord(persisted, null, identityId, fromCreation = false))
        assertEquals(
            null,
            recoverySeedRecord(
                persisted,
                RequestedNameContext("8fLsPxiqXkZuS2Dhe3y5JVbbLpz8aVLPEkfZwcrGqZjk", "replacement", null),
                identityId,
                fromCreation = false
            )
        )
        assertEquals(null, recoverySeedRecord(null, RequestedNameContext(identityId, "x", null), identityId, false))
    }

    // ── the profile row of the identity after a replacement registered ──

    /** A repository whose own-profile read answers [ownProfile]; null is an unknown answer. */
    private fun repositoryRecoveringProfile(
        profileDao: de.schildbach.wallet.database.dao.DashPayProfileDao,
        ownProfile: Optional<PlatformProfile>?
    ): IdentityRepositoryImpl {
        val storage = mockk<BlockchainIdentityConfig>(relaxed = true)
        val record = record(primary = "replacement22", secondary = "brimoztest3")
        coEvery { storage.loadBase() } returns record
        // the stale cached wrapper (or the stored name) still says the old instant secondary
        coEvery { storage.get(BlockchainIdentityConfig.USERNAME) } returns "brimoztest3"
        val appDatabase = mockk<AppDatabase>(relaxed = true) {
            every { dashPayProfileDao() } returns profileDao
        }
        val platformRepo = mockk<PlatformRepo>(relaxed = true) {
            every { platform.hasApp("dashpay") } returns true
        }
        return IdentityRepositoryImpl(
            walletApplication = mockk<WalletApplication>(relaxed = true),
            appDatabase = appDatabase,
            blockchainIdentityDataStorage = storage,
            walletDataProvider = mockk<WalletData>(relaxed = true),
            platformRepo = platformRepo,
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            dashSystemService = mockk<DashSystemService>(relaxed = true),
            sdkUsernameQueries = mockk<SdkUsernameQueries>(relaxed = true),
            sdkProfileQueries = mockk<SdkProfileQueries> {
                coEvery { profileOfIdentityOrNull(identityId) } returns ownProfile
            },
            sdkIdentityQueries = mockk(relaxed = true)
        )
    }

    private fun recoveredWithBothNamesConfirmed() =
        recovered(primary = "brimoztest3", secondary = "replacement22").apply {
            every { statusOfUsername(DpnsNames.normalizeLabel("replacement22")) } returns LegacyUsernameStatus.CONFIRMED
            every { statusOfUsername(DpnsNames.normalizeLabel("brimoztest3")) } returns LegacyUsernameStatus.CONFIRMED
        }

    @Test
    fun `profile recovery names the profile after the registered replacement, not the old secondary`() = runBlocking {
        val profileDao = mockk<de.schildbach.wallet.database.dao.DashPayProfileDao>(relaxed = true)
        val repository = repositoryRecoveringProfile(profileDao, ownProfile = Optional.empty())

        repository.recoverDashPayProfile(recoveredWithBothNamesConfirmed())

        io.mockk.coVerify {
            // DashPayProfile.equals ignores the username: match it explicitly
            profileDao.insert(match { it.userId == identityId && it.username == "replacement22" })
        }
    }

    @Test
    fun `profile recovery stores the profile Platform holds, read through the Kotlin SDK`() = runBlocking {
        val profileDao = mockk<de.schildbach.wallet.database.dao.DashPayProfileDao>(relaxed = true)
        val held = PlatformProfile(
            ownerId = Identifier.from(identityId),
            displayName = "Replacement",
            publicMessage = "hello",
            avatarUrl = "https://x/y.png",
            createdAt = 1700000000000L,
            updatedAt = 1700000001000L
        )
        val repository = repositoryRecoveringProfile(profileDao, ownProfile = Optional.of(held))
        val identity = recoveredWithBothNamesConfirmed()

        repository.recoverDashPayProfile(identity)

        io.mockk.coVerify {
            profileDao.insert(
                match {
                    it.userId == identityId && it.username == "replacement22" &&
                        it.displayName == "Replacement" && it.publicMessage == "hello" &&
                        it.avatarUrl == "https://x/y.png" && it.updatedAt == 1700000001000L
                }
            )
        }
        // the legacy client's profile read is not used
        io.mockk.verify(exactly = 0) { identity.getProfile() }
    }

    @Test
    fun `profile recovery that could not read the profile fails and stores no blank one`() {
        // Unknown is not "no profile": a blank row would replace the profile the identity has.
        val profileDao = mockk<de.schildbach.wallet.database.dao.DashPayProfileDao>(relaxed = true)
        val repository = repositoryRecoveringProfile(profileDao, ownProfile = null)

        assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.recoverDashPayProfile(recoveredWithBothNamesConfirmed()) }
        }

        io.mockk.coVerify(exactly = 0) { profileDao.insert(any()) }
    }
}
