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
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.service.platform.sdk.DpnsName
import de.schildbach.wallet.service.platform.sdk.PlatformProfile
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.dashpay.testPlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Optional

/**
 * The profile reads have no legacy route, so a read the Kotlin SDK could not answer has to stay
 * "unknown" at every call site. Taking it for "no profile" would store a blank profile over the
 * one an identity has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ProfileReadsUnavailableTest {
    private val ownId = Identifier.from(ByteArray(32) { 1 })
    private val contactId = Identifier.from(ByteArray(32) { 7 })
    private val names = mockk<SdkUsernameQueries>()
    private val profiles = mockk<SdkProfileQueries>()
    private val profileDao = mockk<DashPayProfileDao>(relaxed = true)
    private val legacyClient = mockk<PlatformService>(relaxed = true)

    private fun nameOf(label: String, identity: Identifier = contactId) =
        DpnsName(label, DpnsNames.normalizeLabel(label), identity)

    private val held = PlatformProfile(
        ownerId = contactId,
        displayName = "Alice A.",
        publicMessage = "hello",
        avatarUrl = "https://x/y.png",
        avatarHash = ByteArray(32) { 3 },
        avatarFingerprint = ByteArray(8) { 4 },
        createdAt = 1700000000000L,
        updatedAt = 1700000001000L
    )

    // ── PlatformRepo.updateDashPayProfile ────────────────────────────────

    private fun platformRepo() = testPlatformRepo(
        sdkUsernameQueries = names,
        sdkProfileQueries = profiles,
        appDatabase = mockk<AppDatabase>(relaxed = true) {
            every { dashPayProfileDao() } returns profileDao
        },
        platform = legacyClient
    )

    @Test
    fun `a profile that could not be read fails the refresh and stores nothing`() = runBlocking {
        coEvery { profiles.profileOfIdentityOrNull(contactId.toString()) } returns null
        coEvery { names.namesOfIdentityOrNull(contactId.toString()) } returns listOf(nameOf("Alice"))

        assertFalse(platformRepo().updateDashPayProfile(contactId.toString()))

        coVerify(exactly = 0) { profileDao.insert(any()) }
    }

    @Test
    fun `the profile Platform holds is stored under the identity's name`() = runBlocking {
        coEvery { profiles.profileOfIdentityOrNull(contactId.toString()) } returns Optional.of(held)
        coEvery { names.namesOfIdentityOrNull(contactId.toString()) } returns listOf(nameOf("Alice"))

        assertTrue(platformRepo().updateDashPayProfile(contactId.toString()))

        coVerify(exactly = 1) {
            profileDao.insert(
                match {
                    it.userId == contactId.toString() && it.username == "Alice" &&
                        it.displayName == "Alice A." && it.publicMessage == "hello" &&
                        it.avatarUrl == "https://x/y.png" &&
                        it.avatarHash.contentEquals(ByteArray(32) { 3 }) &&
                        it.avatarFingerprint.contentEquals(ByteArray(8) { 4 }) &&
                        it.createdAt == 1700000000000L && it.updatedAt == 1700000001000L
                }
            )
        }
    }

    @Test
    fun `an identity with a name and no profile gets a blank one`() = runBlocking {
        coEvery { profiles.profileOfIdentityOrNull(contactId.toString()) } returns Optional.empty()
        coEvery { names.namesOfIdentityOrNull(contactId.toString()) } returns listOf(nameOf("Alice"))

        assertTrue(platformRepo().updateDashPayProfile(contactId.toString()))

        coVerify(exactly = 1) {
            profileDao.insert(
                match {
                    it.userId == contactId.toString() && it.username == "Alice" &&
                        it.displayName == "" && it.avatarUrl == "" && it.avatarHash == null
                }
            )
        }
    }

    @Test
    fun `an identity with no name gets no profile row, whether or not Platform holds a profile`() = runBlocking {
        coEvery { names.namesOfIdentityOrNull(contactId.toString()) } returns emptyList()

        for (answer in listOf(Optional.empty(), Optional.of(held))) {
            coEvery { profiles.profileOfIdentityOrNull(contactId.toString()) } returns answer

            assertFalse(platformRepo().updateDashPayProfile(contactId.toString()))
        }

        coVerify(exactly = 0) { profileDao.insert(any()) }
    }

    @Test
    fun `refreshing a profile never asks the legacy client`() = runBlocking {
        coEvery { names.namesOfIdentityOrNull(contactId.toString()) } returns listOf(nameOf("Alice"))

        for (answer in listOf(null, Optional.empty(), Optional.of(held))) {
            coEvery { profiles.profileOfIdentityOrNull(contactId.toString()) } returns answer
            platformRepo().updateDashPayProfile(contactId.toString())
        }

        verify(exactly = 0) { legacyClient.profiles }
        verify(exactly = 0) { legacyClient.getIdentity(any<String>()) }
    }

    // ── IdentityRepository.searchUsernames ───────────────────────────────

    /** An identity repository with an initialized identity, as `searchUsernames` requires. */
    private fun identityRepository(platformRepo: de.schildbach.wallet.ui.dashpay.PlatformRepo): IdentityRepositoryImpl {
        val identity = mockk<BlockchainIdentity>(relaxed = true)
        every { identity.uniqueIdentifier } returns ownId
        every { identity.uniqueIdString } returns ownId.toString()
        val contactRequestDao = mockk<DashPayContactRequestDao>(relaxed = true) {
            coEvery { loadToOthers(any()) } returns emptyList()
            coEvery { loadFromOthers(any()) } returns emptyList()
        }
        return IdentityRepositoryImpl(
            walletApplication = mockk(relaxed = true),
            appDatabase = mockk<AppDatabase>(relaxed = true) {
                every { dashPayContactRequestDao() } returns contactRequestDao
            },
            blockchainIdentityDataStorage = mockk(relaxed = true),
            walletDataProvider = mockk(relaxed = true),
            platformRepo = platformRepo,
            dashPayConfig = mockk(relaxed = true),
            dashSystemService = mockk(relaxed = true),
            sdkUsernameQueries = names,
            sdkProfileQueries = profiles,
            sdkIdentityQueries = mockk(relaxed = true)
        ).also { repository ->
            val field = IdentityRepositoryImpl::class.java.getDeclaredField("_blockchainIdentityFlow")
                .also { it.isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(repository) as MutableStateFlow<BlockchainIdentity?>).value = identity
        }
    }

    private fun legacyBackedPlatformRepo() = mockk<de.schildbach.wallet.ui.dashpay.PlatformRepo>(relaxed = true) {
        every { platform } returns legacyClient
    }

    @Test
    fun `a search whose profiles could not be read throws instead of showing blank profiles`() {
        // "zed" is its own normalized form, so the exact search matches it too
        coEvery { names.searchNamesOrNull(any(), any(), any()) } returns listOf(nameOf("zed"))
        coEvery { profiles.profilesOfIdentitiesOrNull(listOf(contactId)) } returns null
        val repository = identityRepository(legacyBackedPlatformRepo())

        for (exact in listOf(true, false)) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { repository.searchUsernames("zed", exact, 100) }
            }
        }
        coVerify(exactly = 2) { profiles.profilesOfIdentitiesOrNull(listOf(contactId)) }
        verify(exactly = 0) { legacyClient.profiles }
    }

    @Test
    fun `a search result carries the profile Platform holds, and a blank one for a name without`() = runBlocking {
        val nameless = Identifier.from(ByteArray(32) { 9 })
        coEvery { names.searchNamesOrNull(any(), any(), any()) } returns
            listOf(nameOf("alice"), nameOf("alicia", nameless))
        coEvery { profiles.profilesOfIdentitiesOrNull(any()) } returns listOf(held)
        val repository = identityRepository(legacyBackedPlatformRepo())

        val results = repository.searchUsernames("ali", false, 100).associateBy { it.username }

        assertEquals(setOf("alice", "alicia"), results.keys)
        val withProfile = results.getValue("alice").dashPayProfile
        assertEquals(contactId.toString(), withProfile.userId)
        assertEquals("Alice A.", withProfile.displayName)
        assertEquals("https://x/y.png", withProfile.avatarUrl)
        val without = results.getValue("alicia").dashPayProfile
        assertEquals(nameless.toString(), without.userId)
        assertEquals("", without.displayName)
        verify(exactly = 0) { legacyClient.profiles }
    }
}
