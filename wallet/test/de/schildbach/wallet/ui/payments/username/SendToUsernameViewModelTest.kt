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

package de.schildbach.wallet.ui.payments.username

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SendToUsernameViewModelTest {
    @get:Rule
    val mainRule = MainCoroutineRule(StandardTestDispatcher())

    private val repository = mockk<SendToUsernameRepository>()
    private val contactChanges = MutableSharedFlow<Unit>()

    private fun contact(id: String, name: String) = UsernameSearchResult(
        name,
        DashPayProfile(id, name, "Display $name"),
        mockk<DashPayContactRequest>(relaxed = true),
        mockk<DashPayContactRequest>(relaxed = true)
    )

    private fun given(
        own: String? = "me",
        contacts: List<UsernameSearchResult> = emptyList(),
        found: List<ResolvedUsername> = emptyList()
    ) {
        every { repository.contactChanges() } returns contactChanges
        coEvery { repository.ownIdentityId() } returns own
        coEvery { repository.contacts(any()) } returns contacts
        coEvery { repository.contactRequests() } returns emptyList()
        coEvery { repository.searchUsernames(any()) } returns found
        coEvery { repository.profiles(any()) } returns mapOf("carol-id" to DashPayProfile("carol-id", "", "Carol C"))
    }

    @Test
    fun aSearch_listsContactsFirst_thenOtherUsernames_withoutYourselfOrAContactTwice() = runTest(mainRule.testDispatcher) {
        given(
            contacts = listOf(contact("bob-id", "bob")),
            found = listOf(
                ResolvedUsername("bob", "b0b", "bob-id"),
                ResolvedUsername("bobme", "b0bme", "me"),
                ResolvedUsername("carol", "car0l", "carol-id"),
                ResolvedUsername("carol2", "car0l2", "carol-id")
            )
        )
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("bob")
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(listOf("bob-id"), state.contacts.map { it.userId })
        val others = (state.network as NetworkResults.Loaded).rows
        assertEquals("not yourself, not a contact again, one row per identity", listOf("carol-id"), others.map { it.userId })
        assertEquals("carol", others.single().username)
        assertEquals("Carol C", others.single().displayName)
        coVerify { repository.profiles(listOf("carol-id")) }
    }

    @Test
    fun withoutAnIdentity_onlyOtherUsernamesShow() = runTest(mainRule.testDispatcher) {
        given(own = null, found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.contacts.isEmpty())
        assertEquals(listOf("carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })
    }

    @Test
    fun aFailedSearch_isAnError_notAnEmptyResult_andRetrySearchesAgain() = runTest(mainRule.testDispatcher) {
        given()
        coEvery { repository.searchUsernames("car") } throws IllegalStateException("username search timed out")
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()
        assertEquals(NetworkResults.Error, vm.uiState.value.network)

        coEvery { repository.searchUsernames("car") } returns listOf(ResolvedUsername("carol", "car0l", "carol-id"))
        vm.retry()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.network is NetworkResults.Loaded)
        coVerify(exactly = 2) { repository.searchUsernames("car") }
    }

    @Test
    fun anEmptyQuery_listsTheContacts_andSearchesNoNetwork() = runTest(mainRule.testDispatcher) {
        given(contacts = listOf(contact("bob-id", "bob")))
        val vm = SendToUsernameViewModel(repository)

        advanceUntilIdle()

        assertEquals(listOf("bob-id"), vm.uiState.value.contacts.map { it.userId })
        assertEquals(NetworkResults.Idle, vm.uiState.value.network)
        coVerify(exactly = 0) { repository.searchUsernames(any()) }
    }

    @Test
    fun typingQuickly_searchesOnlyTheLastQuery() = runTest(mainRule.testDispatcher) {
        given()
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("c")
        vm.onQueryChanged("ca")
        vm.onQueryChanged("car")
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.searchUsernames(any()) }
        coVerify { repository.searchUsernames("car") }
    }

    @Test
    fun anUnreadableIdentityRecord_isAnError_neverASearchAsAWalletWithoutOne() = runTest(mainRule.testDispatcher) {
        given()
        coEvery { repository.ownIdentityId() } throws java.io.IOException("identity record unreadable")
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        assertEquals(NetworkResults.Error, vm.uiState.value.network)
        assertTrue(vm.uiState.value.contacts.isEmpty())
        coVerify(exactly = 0) { repository.searchUsernames(any()) }
    }

    @Test
    fun underThreeCharacters_onlyContactsShow_withNoNetworkSearchAndNoError() = runTest(mainRule.testDispatcher) {
        given(contacts = listOf(contact("bob-id", "bob")))
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("bo")
        advanceUntilIdle()

        assertEquals(listOf("bob-id"), vm.uiState.value.contacts.map { it.userId })
        assertEquals(NetworkResults.Idle, vm.uiState.value.network)
        coVerify(exactly = 0) { repository.searchUsernames(any()) }
    }

    @Test
    fun theNetworkIsSearched500msAfterTheLastKeystroke_onlyForTheLastQuery() = runTest(mainRule.testDispatcher) {
        given()
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceTimeBy(SendToUsernameViewModel.DEBOUNCE_MS - 100)
        runCurrent()
        vm.onQueryChanged("carl")
        advanceTimeBy(SendToUsernameViewModel.DEBOUNCE_MS - 1)
        runCurrent()
        coVerify(exactly = 0) { repository.searchUsernames(any()) }

        advanceTimeBy(2)
        runCurrent()
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.searchUsernames(any()) }
        coVerify { repository.searchUsernames("carl") }
    }

    @Test
    fun anUnreadableEnrichment_stillShowsTheNamesFound_nameOnly() = runTest(mainRule.testDispatcher) {
        given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        coEvery { repository.profiles(any()) } returns emptyMap() // the repository's fallback on a failed read
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        val row = (vm.uiState.value.network as NetworkResults.Loaded).rows.single()
        assertEquals("carol", row.username)
        assertEquals("", row.displayName)
    }

    @Test
    fun theRepository_turnsAFailedOrTimedOutEnrichment_intoNoProfiles_neverAnError() = runTest(mainRule.testDispatcher) {
        val profiles = mockk<SdkProfileQueries>()
        val repository = SendToUsernameRepository(mockk(), mockk(), mockk(), profiles, mockk(), mockk())

        coEvery { profiles.getProfileDocumentsOrNull(any()) } throws IllegalStateException("down")
        assertEquals(emptyMap<String, DashPayProfile>(), repository.profiles(listOf(carolId)))

        coEvery { profiles.getProfileDocumentsOrNull(any()) } returns null // timed out, or unreadable
        assertEquals(emptyMap<String, DashPayProfile>(), repository.profiles(listOf(carolId)))
    }

    @Test
    fun aNativeLibraryThatCannotLoad_isASearchError_notACrash() = runTest(mainRule.testDispatcher) {
        given()
        coEvery { repository.searchUsernames("car") } throws UnsatisfiedLinkError("dlopen failed: libdash_sdk.so")
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        assertEquals(NetworkResults.Error, vm.uiState.value.network)
    }

    @Test
    fun theRepository_turnsANativeLibraryFailureInTheEnrichment_intoNoProfiles() = runTest(mainRule.testDispatcher) {
        val profiles = mockk<SdkProfileQueries>()
        coEvery { profiles.getProfileDocumentsOrNull(any()) } throws UnsatisfiedLinkError("dlopen failed")
        val repository = SendToUsernameRepository(mockk(), mockk(), mockk(), profiles, mockk(), mockk())

        assertEquals(emptyMap<String, DashPayProfile>(), repository.profiles(listOf(carolId)))
    }

    @Test
    fun aContactArrivingAfterTheScreenOpened_appears_withAnEmptyQuery() = runTest(mainRule.testDispatcher) {
        given()
        val vm = SendToUsernameViewModel(repository)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.contacts.isEmpty())

        coEvery { repository.contacts(any()) } returns listOf(contact("bob-id", "bob"))
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(listOf("bob-id"), vm.uiState.value.contacts.map { it.userId })
        assertEquals(NetworkResults.Idle, vm.uiState.value.network)
        coVerify(exactly = 0) { repository.searchUsernames(any()) }
    }

    @Test
    fun aContactArrivingAfterTheScreenOpened_appears_withATypedQuery_withoutSearchingAgain() = runTest(mainRule.testDispatcher) {
        given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        val vm = SendToUsernameViewModel(repository)
        vm.onQueryChanged("bob")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.contacts.isEmpty())

        coEvery { repository.contacts("bob") } returns listOf(contact("bob-id", "bob"))
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(listOf("bob-id"), vm.uiState.value.contacts.map { it.userId })
        assertEquals(listOf("carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })
        coVerify(exactly = 1) { repository.searchUsernames(any()) }
    }

    @Test
    fun aNetworkRowWhoseUserBecomesAContact_movesToTheContacts() = runTest(mainRule.testDispatcher) {
        given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        val vm = SendToUsernameViewModel(repository)
        vm.onQueryChanged("car")
        advanceUntilIdle()
        assertEquals(listOf("carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })

        coEvery { repository.contacts("car") } returns listOf(contact("carol-id", "carol"))
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(listOf("carol-id"), vm.uiState.value.contacts.map { it.userId })
        assertEquals(NetworkResults.Loaded(emptyList()), vm.uiState.value.network)
        coVerify(exactly = 1) { repository.searchUsernames(any()) }
    }

    @Test
    fun contactsThatCannotBeRead_areASearchError_neverOthersThatMayBeContacts() = runTest(mainRule.testDispatcher) {
        given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        coEvery { repository.contacts(any()) } throws IllegalStateException("contacts could not be read")
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        assertEquals(NetworkResults.Error, vm.uiState.value.network)
    }

    @Test
    fun aContactObservationThatEnds_isAnError_andTryAgainObservesContactsAgain() = runTest(mainRule.testDispatcher) {
        given()
        // The first observation ends at once (as observeContacts does after an unreadable identity).
        every { repository.contactChanges() } returnsMany listOf(emptyFlow(), contactChanges)
        val vm = SendToUsernameViewModel(repository)
        advanceUntilIdle()
        assertEquals("a lost observation offers Try again", NetworkResults.Error, vm.uiState.value.network)

        vm.retry()
        advanceUntilIdle()
        assertEquals(NetworkResults.Idle, vm.uiState.value.network)

        coEvery { repository.contacts(any()) } returns listOf(contact("bob-id", "bob"))
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals("a contact synced after the retry appears", listOf("bob-id"), vm.uiState.value.contacts.map { it.userId })
    }

    private fun request(from: String, to: String) =
        DashPayContactRequest(from, to, 0, ByteArray(0), 0, 0, 1L, null, null)

    @Test
    fun anIdentityRestoredAfterTheSearch_removesItsOwnRow_withoutSearchingAgain() = runTest(mainRule.testDispatcher) {
        given(
            own = null,
            found = listOf(ResolvedUsername("carme", "carme", "me"), ResolvedUsername("carol", "car0l", "carol-id"))
        )
        val vm = SendToUsernameViewModel(repository)
        vm.onQueryChanged("car")
        advanceUntilIdle()
        assertEquals(listOf("me", "carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })

        // The restore finishes, with no contacts.
        coEvery { repository.ownIdentityId() } returns "me"
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(listOf("carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })
        assertTrue(vm.uiState.value.contacts.isEmpty())
        coVerify(exactly = 1) { repository.searchUsernames(any()) }

        // An identity that can no longer be read is an error, never "no identity".
        coEvery { repository.ownIdentityId() } throws java.io.IOException("identity record unreadable")
        contactChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(NetworkResults.Error, vm.uiState.value.network)
    }

    @Test
    fun aFoundUserWhoseRequestIsHeld_withoutACachedProfile_isAContact_neverAnother() = runTest(mainRule.testDispatcher) {
        val received = request(from = "carol-id", to = "me")
        val sent = request(from = "me", to = "carol-id")
        given(
            contacts = listOf(contact("dan-id", "dancar")),
            found = listOf(
                ResolvedUsername("carol", "car0l", "carol-id"),
                ResolvedUsername("carl", "car1", "carl-id")
            )
        )
        // Only sent to carl: he is no contact until he writes back.
        coEvery { repository.contactRequests() } returns listOf(sent, received, request(from = "me", to = "carl-id"))
        val vm = SendToUsernameViewModel(repository)

        vm.onQueryChanged("car")
        advanceUntilIdle()

        assertEquals(listOf("carol", "dancar"), vm.uiState.value.contacts.map { it.username })
        val carol = vm.uiState.value.contacts.first()
        assertEquals("carol-id", carol.userId)
        assertEquals("the profile found", "Carol C", carol.displayName)
        assertEquals("carol", carol.result.dashPayProfile.username)
        assertEquals(received, carol.result.fromContactRequest)
        assertEquals(sent, carol.result.toContactRequest)
        assertEquals(listOf("carl-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })
        // A tap offers the choice, or pays on Core with the choice off, as for any contact.
        assertEquals(UsernameRowTap.PAY_CHOICE, usernameRowTap(payChoiceEnabled = true, carol))
        assertEquals(UsernameRowTap.CORE, usernameRowTap(payChoiceEnabled = false, carol))
    }

    @Test
    fun aRequestArrivingAfterTheSearch_withoutAProfile_movesTheUserToTheContacts() = runTest(mainRule.testDispatcher) {
        given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
        val vm = SendToUsernameViewModel(repository)
        vm.onQueryChanged("car")
        advanceUntilIdle()
        assertEquals(listOf("carol-id"), (vm.uiState.value.network as NetworkResults.Loaded).rows.map { it.userId })

        // Only the request is stored: the contacts listed do not change.
        val received = request(from = "carol-id", to = "me")
        coEvery { repository.contactRequests() } returns listOf(received)
        contactChanges.emit(Unit)
        advanceUntilIdle()

        assertEquals(NetworkResults.Loaded(emptyList()), vm.uiState.value.network)
        assertEquals(received, vm.uiState.value.contacts.single().result.fromContactRequest)
        coVerify(exactly = 1) { repository.searchUsernames(any()) }

        // Their profile arrives: the cached contact, still listed once.
        coEvery { repository.contacts(any()) } returns listOf(contact("carol-id", "carol"))
        contactChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Display carol"), vm.uiState.value.contacts.map { it.displayName })
        assertEquals(NetworkResults.Loaded(emptyList()), vm.uiState.value.network)
    }

    @Test
    fun contactRequestsThatCannotBeRead_areAnError_neverNotAContact_andTryAgainReadsThem() =
        runTest(mainRule.testDispatcher) {
            given(found = listOf(ResolvedUsername("carol", "car0l", "carol-id")))
            coEvery { repository.contactRequests() } throws IllegalStateException("requests unreadable")
            val vm = SendToUsernameViewModel(repository)
            vm.onQueryChanged("car")
            advanceUntilIdle()
            assertEquals(NetworkResults.Error, vm.uiState.value.network)

            coEvery { repository.contactRequests() } returns listOf(request(from = "carol-id", to = "me"))
            vm.retry()
            advanceUntilIdle()
            assertEquals(listOf("carol-id"), vm.uiState.value.contacts.map { it.userId })
            assertEquals(NetworkResults.Loaded(emptyList()), vm.uiState.value.network)
        }

    @Test
    fun theRepository_signalsARestoredIdentity_andARequestWithoutAProfile() = runTest(mainRule.testDispatcher) {
        val identityId = MutableStateFlow<String?>(null)
        // Room runs the count again on every write, whatever it counts.
        val requestWrites = MutableSharedFlow<Int>(replay = 1).apply { tryEmit(0) }
        val profileWrites = MutableSharedFlow<Int>(replay = 1).apply { tryEmit(0) }
        val repository = repositoryObserving(identityId, requestWrites, profileWrites)
        var signals = 0
        val job = launch { repository.contactChanges().collect { signals++ } }
        advanceUntilIdle()

        for (change in listOf<suspend () -> Unit>(
            { identityId.value = "me" }, // restored, with no contacts
            { requestWrites.emit(1) }, // no profile stored for it
            { requestWrites.emit(1) }, // a request replaced
            { profileWrites.emit(1) }
        )) {
            val before = signals
            change()
            advanceUntilIdle()
            assertTrue("a change is signalled", signals > before)
        }
        job.cancel()
    }

    @Test
    fun theRepository_endsTheSignal_whenAnyOfItsReadsFails() = runTest(mainRule.testDispatcher) {
        val live = MutableStateFlow(0)
        val failing = flow<Int> { throw java.io.IOException("unreadable") }
        for (repository in listOf(
            repositoryObserving(flow { throw java.io.IOException("identity record unreadable") }, live, live),
            repositoryObserving(MutableStateFlow("me"), failing, live),
            repositoryObserving(MutableStateFlow("me"), live, failing)
        )) {
            val job = launch { repository.contactChanges().collect { } }
            advanceUntilIdle()
            assertTrue("completes, never fails or stays silent", job.isCompleted)
            assertFalse(job.isCancelled)
        }
    }

    private fun repositoryObserving(identityId: Flow<String?>, requests: Flow<Int>, profiles: Flow<Int>) =
        SendToUsernameRepository(
            mockk(),
            mockk<BlockchainIdentityConfig> {
                every { observePreservingErrors(BlockchainIdentityConfig.IDENTITY_ID) } returns identityId
            },
            mockk(),
            mockk(),
            mockk<DashPayContactRequestDao> { every { observeCount() } returns requests },
            mockk<DashPayProfileDao> { every { observeCount() } returns profiles }
        )

    private val carolId = org.dashj.platform.dpp.identifier.Identifier.from(ByteArray(32) { 3 }).toString()
}
