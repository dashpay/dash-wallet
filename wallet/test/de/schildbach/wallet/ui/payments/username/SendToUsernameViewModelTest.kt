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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
        val repository = SendToUsernameRepository(mockk(), mockk(), mockk(), profiles)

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
        val repository = SendToUsernameRepository(mockk(), mockk(), mockk(), profiles)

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

    private val carolId = org.dashj.platform.dpp.identifier.Identifier.from(ByteArray(32) { 3 }).toString()
}
