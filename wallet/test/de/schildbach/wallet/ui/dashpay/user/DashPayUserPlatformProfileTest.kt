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

package de.schildbach.wallet.ui.dashpay.user

import de.schildbach.wallet.data.NotificationItemContact
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.SdkProfileMapping
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.work.SendContactRequestOperation
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * MO-1244: the profile sheet shows the profile as Platform has it now, for display only. Once
 * read, no other source brings an old name, message or avatar back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DashPayUserPlatformProfileTest {
    @get:Rule
    val mainRule = MainCoroutineRule(UnconfinedTestDispatcher())

    private val userId = Identifier.from(ByteArray(32) { 2 }).toString()
    private val otherId = Identifier.from(ByteArray(32) { 3 }).toString()
    private val contract = SdkProfileMapping.minimalDashPayContract(Identifier.from(ByteArray(32) { 9 }))
    private val newHash = ByteArray(32) { 7 }
    private val address = ByteArray(43) { 4 }

    private val cached = DashPayProfile(
        userId,
        "bob",
        "Old Bob",
        "old message",
        "https://old/avatar.png",
        ByteArray(32) { 1 },
        ByteArray(8) { 1 },
        updatedAt = 100
    )
    private val theirRequest = DashPayContactRequest(userId, "me", 0, ByteArray(0), 0, 0, 5L, null, null)

    private val platformRepo = mockk<PlatformRepo>()
    private val identityRepository = mockk<IdentityRepository>()
    private val sdkProfileQueries = mockk<SdkProfileQueries>()
    private val contacts = MutableStateFlow<List<UsernameSearchResult>>(emptyList())
    private val payChoices = MutableStateFlow(false)

    /** Answers of the local lookup, the username lookup and the Platform read, when each test says so. */
    private val local = CompletableDeferred<UsernameSearchResult?>()
    private val lookup = CompletableDeferred<List<UsernameSearchResult>>()
    private val platform = CompletableDeferred<OwnProfileRead?>()
    private val reads = AtomicInteger()

    @Before
    fun setUp() {
        mockkObject(SendContactRequestOperation.Companion)
        every { SendContactRequestOperation.hasActiveOperation(any(), any()) } returns false
        coEvery { platformRepo.addOrUpdateDashPayProfile(any()) } just runs
        coEvery { platformRepo.getLocalUserDataByUsername("bob") } coAnswers { local.await() }
        coEvery { identityRepository.getUser("bob") } coAnswers { lookup.await() }
        every { identityRepository.observeContacts(any(), any(), any()) } returns contacts
        every { identityRepository.blockchainIdentity } returns null
        coEvery { sdkProfileQueries.currentProfile(any()) } coAnswers {
            reads.incrementAndGet()
            platform.await()
        }
    }

    @After
    fun tearDown() {
        unmockkObject(SendContactRequestOperation.Companion)
    }

    private fun open(userData: UsernameSearchResult = user(cached)) = DashPayUserBottomSheetViewModel(
        context = mockk(relaxed = true),
        platformSyncService = mockk(relaxed = true),
        analytics = mockk(relaxed = true),
        platformRepo = platformRepo,
        identityRepository = identityRepository,
        dashSystemService = mockk(relaxed = true),
        walletData = mockk(relaxed = true) { every { observeMostRecentTransaction() } returns emptyFlow() },
        blockchainStateDao = mockk(relaxed = true) { every { observeState() } returns emptyFlow() },
        txDisplayCacheDao = mockk(relaxed = true) {
            every { observeByContactUserId(any()) } returns flowOf(emptyList())
            coEvery { getByContactUserId(any()) } returns emptyList()
        },
        displayCacheRefreshBus = DisplayCacheRefreshBus(),
        contactPayChoiceGate = mockk(relaxed = true) { every { observeEnabled() } returns payChoices },
        sdkProfileQueries = sdkProfileQueries,
        externalSendService = mockk(relaxed = true) { every { observeHasIdentity() } returns flowOf(true) }
    ).apply { initUserData(userData) }

    private fun user(profile: DashPayProfile, received: DashPayContactRequest? = null) =
        UsernameSearchResult(profile.username, profile, null, received)

    private fun json(vararg fields: Pair<String, Any>): OwnProfileRead? {
        val properties = fields.joinToString("") { (key, value) ->
            val text = if (value is ByteArray) Base64.getEncoder().encodeToString(value) else value
            ""","$key":"$text""""
        }
        val document = """[{"${'$'}id":"$userId","${'$'}ownerId":"$userId","${'$'}revision":2$properties}]"""
        return SdkProfileMapping.ownProfileFromJson(document, Identifier.from(userId), contract)
    }

    private val fresh = json(
        "displayName" to "Robert",
        "publicMessage" to "hi",
        "avatarUrl" to "https://new/avatar.png",
        "avatarHash" to newHash,
        "avatarFingerprint" to ByteArray(8) { 7 }
    )

    private suspend fun DashPayUserBottomSheetViewModel.await(
        what: (DashPayUserBottomSheetUIState) -> Boolean
    ): DashPayUserBottomSheetUIState = withTimeout(10_000) { uiState.first(what) }

    private val DashPayUserBottomSheetUIState.profile get() = checkNotNull(userData).dashPayProfile

    private fun assertFresh(profile: DashPayProfile) {
        assertEquals("Robert", profile.displayName)
        assertEquals("hi", profile.publicMessage)
        assertEquals("https://new/avatar.png", profile.avatarUrl)
        assertArrayEquals(newHash, profile.avatarHash)
        assertArrayEquals(ByteArray(8) { 7 }, profile.avatarFingerprint)
    }

    @Test
    fun theProfileOnPlatform_replacesTheCachedOne_andIsNotStored() = runBlocking {
        val vm = open()
        assertEquals("the cached profile shows at once", cached, vm.uiState.value.profile)

        platform.complete(fresh)

        assertFresh(vm.await { it.profile.displayName != "Old Bob" }.profile)
        assertEquals("bob", vm.uiState.value.profile.username)
        coVerify(exactly = 1) { platformRepo.addOrUpdateDashPayProfile(any()) }
        coVerify(exactly = 1) { platformRepo.addOrUpdateDashPayProfile(match { it.displayName == "Old Bob" }) }
    }

    @Test
    fun aClearedField_showsAsCleared_andAnOldRefreshDoesNotBringItBack() = runBlocking {
        val vm = open()
        platform.complete(json("publicMessage" to "hi"))
        val shown = vm.await { it.profile.publicMessage == "hi" }.profile
        assertEquals("", shown.displayName)
        assertEquals("", shown.avatarUrl)
        assertNull(shown.avatarHash)
        assertNull(shown.avatarFingerprint)

        local.complete(user(cached, theirRequest))

        val after = vm.await { it.userData?.requestReceived == true }.profile
        assertEquals("", after.displayName)
        assertEquals("", after.avatarUrl)
        assertNull(after.avatarHash)
    }

    @Test
    fun theReadFinishingFirst_winsOverEveryLaterRefresh() = runBlocking {
        val vm = open()
        platform.complete(fresh)
        vm.await { it.profile.displayName == "Robert" }

        local.complete(user(cached.copy(updatedAt = 200)))
        assertFresh(vm.await { it.profile.updatedAt == 200L }.profile)

        lookup.complete(listOf(user(cached.copy(updatedAt = 300))))
        assertFresh(vm.await { it.profile.updatedAt == 300L }.profile)

        // The contacts read again from Room, still holding the old profile: the contact status
        // follows it, the name and avatar do not, in the header and in the activity rows.
        contacts.value = listOf(user(cached.copy(updatedAt = 400), theirRequest))
        val state = vm.await { it.userData?.requestReceived == true && it.notifications.isNotEmpty() }
        assertEquals(400L, state.profile.updatedAt)
        assertFresh(state.profile)
        assertFresh((state.notifications.single() as NotificationItemContact).usernameSearchResult.dashPayProfile)
    }

    @Test
    fun theReadFinishingLast_winsOverTheRefreshesBeforeIt() = runBlocking {
        val vm = open()
        contacts.value = listOf(user(cached.copy(updatedAt = 200), theirRequest))
        // The contacts are read on another thread: wait for them, or they could land after the lookup.
        vm.await { it.profile.updatedAt == 200L && it.notifications.isNotEmpty() }
        local.complete(user(cached.copy(updatedAt = 200), theirRequest))
        lookup.complete(listOf(user(cached.copy(updatedAt = 300), theirRequest)))
        vm.await { it.profile.updatedAt == 300L }

        platform.complete(fresh)

        val state = vm.await { state ->
            state.profile.displayName == "Robert" && state.notifications.all {
                (it as NotificationItemContact).usernameSearchResult.dashPayProfile.displayName == "Robert"
            }
        }
        assertFresh(state.profile)
        assertTrue("still a contact", state.userData?.requestReceived == true)
    }

    @Test
    fun aFailedRead_orNoProfile_leavesTheOtherSourcesAsTheyWere() = runBlocking {
        val failures: List<() -> OwnProfileRead?> = listOf(
            { throw IllegalStateException("down") },
            { throw UnsatisfiedLinkError("no dashsdk") },
            { null }
        )
        failures.forEach { answer ->
            coEvery { sdkProfileQueries.currentProfile(any()) } answers { answer() }
            val partial = cached.copy(displayName = "Bobby", avatarUrl = "", avatarHash = null, updatedAt = 200)
            coEvery { platformRepo.getLocalUserDataByUsername("bob") } returns user(partial)

            // Pay choices on: Pay's own answer arrives after the read has ended.
            payChoices.value = true
            val vm = open()
            val state = vm.await {
                it.profile.updatedAt == 200L && it.shieldedAddressRead != ShieldedAddressRead.NOT_READ
            }

            assertNull(state.platformProfile)
            assertEquals("Bobby", state.profile.displayName)
            assertEquals("unknown is not empty", "https://old/avatar.png", state.profile.avatarUrl)
            assertArrayEquals(ByteArray(32) { 1 }, state.profile.avatarHash)
        }
    }

    @Test
    fun anotherIdentitysProfile_isIgnored() = runBlocking {
        val vm = open()
        platform.complete(fresh)
        vm.await { it.profile.displayName == "Robert" }

        // The name moved to someone else, then a lookup of the identity picked answers.
        local.complete(user(DashPayProfile(otherId, "bob", "Someone Else", updatedAt = 900)))
        lookup.complete(listOf(user(cached.copy(updatedAt = 300))))

        assertFresh(vm.await { it.profile.updatedAt == 300L }.profile)
        assertEquals(userId, vm.uiState.value.profile.userId)

        val someoneElse = user(DashPayProfile(otherId, "bob", "Someone Else"))
        assertEquals(someoneElse, someoneElse.withPlatformProfile(cached))
    }

    @Test
    fun aNonContactsPay_followsTheSameSingleRead() = runBlocking {
        payChoices.value = true
        val vm = open()
        val reading = vm.uiState.value
        assertFalse("still reading", showsPay(checkNotNull(reading.userData), reading.shieldedAddressRead))

        platform.complete(json("displayName" to "Robert", "shieldedAddress" to address))

        val state = vm.await { it.shieldedAddressRead != ShieldedAddressRead.NOT_READ }
        assertEquals(ShieldedAddressRead.PUBLISHED, state.shieldedAddressRead)
        assertTrue(showsPay(checkNotNull(state.userData), state.shieldedAddressRead))
        assertEquals("Robert", vm.await { it.profile.displayName != "Old Bob" }.profile.displayName)
        assertEquals("one read for both", 1, reads.get())
    }

    @Test
    fun aContactsPay_showsWhileTheProfileIsStillRead() = runBlocking {
        payChoices.value = true
        val state = open(user(cached, theirRequest)).uiState.value
        assertEquals(ShieldedAddressRead.NOT_READ, state.shieldedAddressRead)
        assertTrue(showsPay(checkNotNull(state.userData), state.shieldedAddressRead))
    }

    @Test
    fun payChoicesTurnedOnAfterTheReadEnded_readAgain() = runBlocking {
        val vm = open()
        platform.complete(fresh)
        vm.await { it.profile.displayName == "Robert" }
        assertEquals("off: Pay reads nothing", ShieldedAddressRead.NOT_READ, vm.uiState.value.shieldedAddressRead)

        // They published an address since.
        coEvery { sdkProfileQueries.currentProfile(any()) } returns
            json("displayName" to "Rob", "shieldedAddress" to address)
        // The first read's coroutine ends just after it is shown; wait for it to have.
        withTimeout(10_000) { while (vm.openingReadIsRunning()) delay(5) }
        payChoices.value = true

        val state = vm.await { it.shieldedAddressRead != ShieldedAddressRead.NOT_READ }
        assertEquals(ShieldedAddressRead.PUBLISHED, state.shieldedAddressRead)
        assertEquals("Rob", state.profile.displayName)
    }

    @Test
    fun aPictureReplacedAtTheSameUrl_isEmitted_thoughOnlyItsHashDiffers() = runBlocking {
        fun onlyHash(hash: ByteArray) = json(
            "displayName" to cached.displayName,
            "publicMessage" to cached.publicMessage,
            "avatarUrl" to cached.avatarUrl,
            "avatarHash" to hash
        )
        val vm = open()
        platform.complete(onlyHash(newHash))
        withTimeout(10_000) { while (vm.openingReadIsRunning()) delay(5) }
        val first = vm.uiState.value
        assertEquals("equal, as equals ignores the hash", cached, first.profile)
        assertArrayEquals(newHash, first.profile.avatarHash)

        // Replaced again while the sheet is open: a second read differs in nothing else. An equal
        // state would not be stored at all, so the old hash would stay.
        val newerHash = ByteArray(32) { 8 }
        coEvery { sdkProfileQueries.currentProfile(any()) } returns onlyHash(newerHash)
        payChoices.value = true
        val second = vm.await { it.shieldedAddressRead != ShieldedAddressRead.NOT_READ }
        assertArrayEquals(newerHash, second.profile.avatarHash)
        assertNotEquals("Compose sees a change", first, second.copy(shieldedAddressRead = first.shieldedAddressRead))
    }

    private fun DashPayUserBottomSheetViewModel.openingReadIsRunning(): Boolean =
        DashPayUserBottomSheetViewModel::class.java.getDeclaredField("openingProfileRead")
            .apply { isAccessible = true }
            .let { (it.get(this) as Job).isActive }
}
