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

package de.schildbach.wallet.ui.payments.contact

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileMapping
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import de.schildbach.wallet.ui.payments.username.UsernamePayExecution
import de.schildbach.wallet.ui.payments.username.UsernamePayExecutor
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContactPayChoiceViewModelTest {
    @get:Rule
    val mainRule = MainCoroutineRule(StandardTestDispatcher())

    private val contactId = Identifier.from(ByteArray(32) { 2 }).toString()
    private val contract = SdkProfileMapping.minimalDashPayContract(Identifier.from(ByteArray(32) { 9 }))
    private val cached = DashPayProfile(contactId, "bob", "Old Bob", "", "https://old/avatar.png")

    private val repository = mockk<ContactPayChoiceRepository>()

    private fun profileRead(
        address: ByteArray? = ByteArray(43) { 4 },
        displayName: String? = "Bob"
    ): OwnProfileRead? {
        val name = displayName?.let { ""","displayName":"$it"""" } ?: ""
        val field = address?.let { ""","shieldedAddress":"${java.util.Base64.getEncoder().encodeToString(it)}"""" } ?: ""
        val json = """[{"${'$'}id":"$contactId","${'$'}ownerId":"$contactId","${'$'}revision":2,
            "${'$'}createdAt":1700000000000,"${'$'}updatedAt":1700000005000$name$field}]"""
        return SdkProfileMapping.ownProfileFromJson(json, Identifier.from(contactId), contract)
    }

    private fun review(unresolved: Boolean = false) = ContactTipReview(
        "ab".repeat(32),
        ShieldedTipReview(
            recipient = ShieldedTipRecipient(ByteArray(32) { 2 }, ByteArray(43) { 4 }),
            change = ShieldedTipRecipientChange.New,
            unresolved = unresolved
        ),
        ShieldedPaySource.SHIELDED
    )

    private fun established() = mockk<UsernameSearchResult> {
        every { requestReceived } returns true
    }

    private fun givenReads(
        contact: UsernameSearchResult? = established(),
        profile: OwnProfileRead? = profileRead(),
        tip: ContactTipReview? = review(),
        resolved: ResolvedUsername? = ResolvedUsername("bob", "bob", contactId)
    ) {
        coEvery { repository.localContact(contactId, any()) } returns contact
        coEvery { repository.resolveUsername("bob") } returns resolved
        coEvery { repository.currentProfile(contactId) } returns profile
        coEvery { repository.reviewShieldedTip("bob", contactId) } returns tip
        coEvery { repository.reviewShieldedTip("bob", null) } returns tip
    }

    private val execution = MutableStateFlow<UsernamePayExecution>(UsernamePayExecution.Idle)
    private val executor = mockk<UsernamePayExecutor> { every { state } returns execution }

    private fun viewModel() = ContactPayChoiceViewModel(repository, executor)

    /** The app's payment to the identity made of 32 bytes of [id] ([contactId]'s are 2). */
    private fun paymentTo(id: Byte, username: String = "bob") = ShieldedTipSendRequest(
        ShieldedPaySource.SHIELDED,
        username,
        null,
        ContactTipReview(
            "ab".repeat(32),
            ShieldedTipReview(
                ShieldedTipRecipient(ByteArray(32) { id }, ByteArray(43) { 4 }),
                ShieldedTipRecipientChange.New,
                false
            ),
            ShieldedPaySource.SHIELDED
        ),
        plannedForTest(feeCredits = 1_000, recipientCredits = 5_000_000)
    )

    private val pending = ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING)

    @Test
    fun aRunningPaymentToTheSameIdentity_isPending_thoughTheSdkSaysResolved_andCoreStays() = runTest(mainRule.testDispatcher) {
        givenReads(tip = review(unresolved = false))
        // Another of the identity's usernames: the identity is what is compared.
        execution.value = UsernamePayExecution.Sending(paymentTo(2, username = "bobby"))
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(pending, vm.uiState.value.shielded)
        assertEquals(CoreAvailability.Available, vm.uiState.value.core)
        vm.recheck()
        advanceUntilIdle()
        assertEquals(pending, vm.uiState.value.shielded)
    }

    @Test
    fun aRunningPaymentToSomeoneElse_doesNotBlockThisRecipient() = runTest(mainRule.testDispatcher) {
        givenReads()
        // The same name shown, another identity.
        execution.value = UsernamePayExecution.Sending(paymentTo(7))
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
    }

    @Test
    fun aPaymentStartingWhileTheChoiceIsOpen_blocksIt_andItsEndReadsAgain() = runTest(mainRule.testDispatcher) {
        givenReads()
        val vm = viewModel()
        vm.open(cached)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)

        val request = paymentTo(2)
        execution.value = UsernamePayExecution.Sending(request)
        advanceUntilIdle()
        assertEquals(pending, vm.uiState.value.shielded)

        // Its outcome is unknown: the SDK's own record, read again, still blocks the recipient.
        givenReads(tip = review(unresolved = true))
        execution.value = UsernamePayExecution.Finished(request, ShieldedTipSendResult.MayHaveGoneThrough)
        advanceUntilIdle()
        assertEquals(pending, vm.uiState.value.shielded)
        coVerify(exactly = 2) { repository.reviewShieldedTip("bob", contactId) }
    }

    @Test
    fun aPaymentThatEnds_isOfferedAgainOnlyFromAFreshReview() = runTest(mainRule.testDispatcher) {
        givenReads()
        val request = paymentTo(2)
        execution.value = UsernamePayExecution.Sending(request)
        val vm = viewModel()
        vm.open(cached)
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.reviewShieldedTip(any(), any()) }

        execution.value = UsernamePayExecution.Finished(request, ShieldedTipSendResult.Sent)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
        coVerify(exactly = 1) { repository.reviewShieldedTip("bob", contactId) }
    }

    @Test
    fun aReviewStartedBeforeThePayment_neverWinsOverIt() = runTest(mainRule.testDispatcher) {
        givenReads()
        val answer = CompletableDeferred<ContactTipReview?>()
        coEvery { repository.reviewShieldedTip("bob", contactId) } coAnswers { answer.await() }
        val vm = viewModel()
        vm.open(cached)
        runCurrent()
        assertEquals(ShieldedAvailability.Checking, vm.uiState.value.shielded)
        val shown = mutableListOf<ShieldedAvailability>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect { shown += it.shielded } }

        // The review's answer is queued first, the payment's start right behind it.
        answer.complete(review(unresolved = false))
        execution.value = UsernamePayExecution.Sending(paymentTo(2))
        advanceUntilIdle()

        assertEquals(pending, vm.uiState.value.shielded)
        assertTrue("$shown", shown.none { it is ShieldedAvailability.Available })
    }

    @Test
    fun aPaymentThatStartsAndEndsUnseen_isReadAgain_andItsUnresolvedRecordBlocks() = runTest(mainRule.testDispatcher) {
        givenReads()
        val vm = viewModel()
        vm.open(cached)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)

        givenReads(tip = review(unresolved = true))
        val request = paymentTo(2)
        // No yield between them: the collector sees only the last.
        execution.value = UsernamePayExecution.Sending(request)
        execution.value = UsernamePayExecution.Finished(request, ShieldedTipSendResult.MayHaveGoneThrough)
        advanceUntilIdle()

        assertEquals(pending, vm.uiState.value.shielded)
        coVerify(exactly = 2) { repository.reviewShieldedTip("bob", contactId) }
    }

    @Test
    fun aReviewReadBeforeAPaymentThatStartedAndEndedUnseen_isNotShown() = runTest(mainRule.testDispatcher) {
        givenReads()
        val before = CompletableDeferred<ContactTipReview?>()
        val reviews = ArrayDeque<suspend () -> ContactTipReview?>(listOf({ before.await() }))
        coEvery { repository.reviewShieldedTip("bob", contactId) } coAnswers {
            reviews.removeFirstOrNull()?.invoke() ?: review(unresolved = true)
        }
        val vm = viewModel()
        vm.open(cached)
        runCurrent()
        val shown = mutableListOf<ShieldedAvailability>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect { shown += it.shielded } }

        // The old answer is queued first, the payment right behind it.
        before.complete(review(unresolved = false))
        val request = paymentTo(2)
        execution.value = UsernamePayExecution.Sending(request)
        execution.value = UsernamePayExecution.Finished(request, ShieldedTipSendResult.MayHaveGoneThrough)
        advanceUntilIdle()

        assertEquals(pending, vm.uiState.value.shielded)
        assertTrue("$shown", shown.none { it is ShieldedAvailability.Available })
    }

    @Test
    fun aPaymentThatFailsRightAfterItWasSeenByAReview_doesNotStayPending() = runTest(mainRule.testDispatcher) {
        givenReads()
        val request = paymentTo(2)
        val notSent = UsernamePayExecution.Finished(
            request,
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
        )
        val vm = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            // It ends in the very turn the choice shows it, before the choice's own collector runs.
            vm.uiState.collect { if (it.shielded == pending) execution.value = notSent }
        }
        coEvery { repository.reviewShieldedTip("bob", contactId) } coAnswers {
            if (execution.value == UsernamePayExecution.Idle) execution.value = UsernamePayExecution.Sending(request)
            review(unresolved = false)
        }
        vm.open(cached)
        advanceUntilIdle()

        assertEquals(notSent, execution.value)
        assertTrue("${vm.uiState.value.shielded}", vm.uiState.value.shielded is ShieldedAvailability.Available)
    }

    @Test
    fun acknowledgingAFinishedPayment_readsAtMostOnceMore_andAnotherRecipientsNever() = runTest(mainRule.testDispatcher) {
        givenReads()
        val request = paymentTo(2)
        execution.value = UsernamePayExecution.Finished(request, ShieldedTipSendResult.Sent)
        val vm = viewModel()
        vm.open(cached)
        advanceUntilIdle()

        execution.value = UsernamePayExecution.Acknowledging
        advanceUntilIdle()
        execution.value = UsernamePayExecution.Idle
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
        coVerify(atMost = 2) { repository.reviewShieldedTip("bob", contactId) }

        val other = paymentTo(7)
        execution.value = UsernamePayExecution.Sending(other)
        advanceUntilIdle()
        execution.value = UsernamePayExecution.Finished(other, ShieldedTipSendResult.Sent)
        advanceUntilIdle()
        execution.value = UsernamePayExecution.Idle
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
        coVerify(atMost = 2) { repository.reviewShieldedTip("bob", contactId) }
    }

    @Test
    fun aSecondIdenticalPaymentToTheRecipient_isAnotherPayment() = runTest(mainRule.testDispatcher) {
        givenReads()
        execution.value = UsernamePayExecution.Finished(paymentTo(2), ShieldedTipSendResult.Sent)
        val vm = viewModel()
        vm.open(cached)
        advanceUntilIdle()

        givenReads(tip = review(unresolved = true))
        execution.value = UsernamePayExecution.Finished(paymentTo(2), ShieldedTipSendResult.Sent)
        advanceUntilIdle()
        assertEquals(pending, vm.uiState.value.shielded)
    }

    @Test
    fun aPreviousProcessesPayment_orOneNotRestored_leavesTheSdksAnswer() = runTest(mainRule.testDispatcher) {
        for (state in listOf(UsernamePayExecution.Restoring, UsernamePayExecution.InterruptedByRestart)) {
            execution.value = state
            for (unresolved in listOf(true, false)) {
                givenReads(tip = review(unresolved))
                val vm = viewModel()
                vm.open(cached)
                advanceUntilIdle()
                assertEquals("$state $unresolved", unresolved, vm.uiState.value.shielded == pending)
            }
        }
    }

    @Test
    fun payable_establishedContact_withAPublishedAddress_offersBoth_andKeepsTheReviewWithTheContact() = runTest(mainRule.testDispatcher) {
        val tip = review()
        givenReads(tip = tip)
        val vm = viewModel()

        vm.open(cached)
        assertEquals(CoreAvailability.Checking, vm.uiState.value.core)
        assertEquals(ShieldedAvailability.Checking, vm.uiState.value.shielded)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(CoreAvailability.Available, state.core)
        // MO-1246: the amount screen gets the freshly read display name and the contact id.
        assertEquals(ShieldedAvailability.Available(tip, contactId, "Bob", contactId), state.shielded)
    }

    @Test
    fun noProfile_orNoAddress_isNotPublished_andTheReviewIsNotAsked() = runTest(mainRule.testDispatcher) {
        listOf(null, profileRead(address = null)).forEach { profile ->
            givenReads(profile = profile)
            val vm = viewModel()
            vm.open(cached)
            advanceUntilIdle()
            assertEquals(
                ShieldedAvailability.Unavailable(ShieldedUnavailableReason.NOT_PUBLISHED),
                vm.uiState.value.shielded
            )
        }
        coVerify(exactly = 0) { repository.reviewShieldedTip(any(), any()) }
    }

    @Test
    fun theContactIsReadWithTheChoicesUsername_soAnUncachedProfileStillShowsTheirName() = runTest(mainRule.testDispatcher) {
        givenReads()
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(CoreAvailability.Available, vm.uiState.value.core)
        coVerify { repository.localContact(contactId, "bob") }
        coVerify(exactly = 0) { repository.localContact(contactId, neq("bob")) }
    }

    @Test
    fun aFailedProfileRead_couldNotBeChecked_neverNotPublished() = runTest(mainRule.testDispatcher) {
        givenReads()
        coEvery { repository.currentProfile(contactId) } throws IllegalStateException("profile read timed out")
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)
        coVerify(exactly = 0) { repository.reviewShieldedTip(any(), any()) }
    }

    @Test
    fun reviewAnswers_mapToTheirReasons() = runTest(mainRule.testDispatcher) {
        val cases = listOf<Pair<suspend () -> ContactTipReview?, ShieldedAvailability>>(
            suspend { review(unresolved = true) } to
                ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING),
            suspend { null } to ShieldedAvailability.CouldNotCheck,
            suspend { throw DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("moved") } to
                ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_MOVED),
            suspend { throw DashSdkError.PlatformWallet.WalletOperation("no valid shielded address") } to
                ShieldedAvailability.CouldNotCheck
        )
        cases.forEach { (answer, expected) ->
            givenReads()
            coEvery { repository.reviewShieldedTip("bob", contactId) } coAnswers { answer() }
            val vm = viewModel()
            vm.open(cached)
            advanceUntilIdle()
            assertEquals(expected, vm.uiState.value.shielded)
        }
    }

    @Test
    fun noUsername_isUsernameUnknown_andReadsNothingFromPlatform() = runTest(mainRule.testDispatcher) {
        givenReads()
        val vm = viewModel()

        vm.open(cached.copy(username = ""))
        advanceUntilIdle()

        assertEquals(ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_UNKNOWN), vm.uiState.value.shielded)
        coVerify(exactly = 0) { repository.currentProfile(any()) }
    }

    @Test
    fun aReadPastTheDeadline_couldNotBeChecked() = runTest(mainRule.testDispatcher) {
        givenReads()
        coEvery { repository.currentProfile(contactId) } coAnswers { awaitCancellation() }
        val vm = viewModel()

        vm.open(cached)
        advanceTimeBy(ContactPayChoiceViewModel.READ_DEADLINE_MS - 1)
        runCurrent()
        assertEquals(ShieldedAvailability.Checking, vm.uiState.value.shielded)

        advanceTimeBy(2)
        runCurrent()
        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)
    }

    @Test
    fun aReviewThatNeverAnswers_endsInCouldNotCheck_atTheDeadline_andCanBeCheckedAgain() = runTest(mainRule.testDispatcher) {
        givenReads()
        coEvery { repository.reviewShieldedTip("bob", contactId) } coAnswers { awaitCancellation() }
        val vm = viewModel()

        vm.open(cached)
        advanceTimeBy(ContactPayChoiceViewModel.READ_DEADLINE_MS + 1)
        runCurrent()

        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)
        coEvery { repository.reviewShieldedTip("bob", contactId) } returns review()
        vm.recheck()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
    }

    @Test
    fun checkAgain_isOfferedOnlyAfterCouldNotCheck_andReadsAgain() = runTest(mainRule.testDispatcher) {
        givenReads()
        var reads = 0
        coEvery { repository.currentProfile(contactId) } coAnswers {
            reads++
            if (reads == 1) throw IllegalStateException("down") else profileRead()
        }
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()
        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)

        vm.recheck()
        assertEquals(ShieldedAvailability.Checking, vm.uiState.value.shielded)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)

        vm.recheck()
        advanceUntilIdle()
        assertEquals("no Check again once payable", 2, reads)
    }

    @Test
    fun checkAgain_whileAReadIsParked_doesNothing_andTheParkedReadStillAnswers() = runTest(mainRule.testDispatcher) {
        givenReads()
        val gate = CompletableDeferred<OwnProfileRead?>()
        coEvery { repository.currentProfile(contactId) } coAnswers { gate.await() }
        val vm = viewModel()

        vm.open(cached)
        runCurrent()
        vm.recheck()
        gate.complete(profileRead(address = null))
        advanceUntilIdle()

        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.NOT_PUBLISHED),
            vm.uiState.value.shielded
        )
        coVerify(exactly = 1) { repository.currentProfile(contactId) }
    }

    @Test
    fun checkAgain_afterAFailedContactRead_withShieldedAvailable_makesCorePayable() = runTest(mainRule.testDispatcher) {
        givenReads()
        var contactReads = 0
        val contact = established()
        coEvery { repository.localContact(contactId, any()) } coAnswers {
            contactReads++
            if (contactReads == 1) throw IllegalStateException("db") else contact
        }
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()
        assertEquals(CoreAvailability.CouldNotCheck, vm.uiState.value.core)
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)

        vm.recheck()
        assertEquals(CoreAvailability.Checking, vm.uiState.value.core)
        advanceUntilIdle()

        assertEquals(CoreAvailability.Available, vm.uiState.value.core)
        assertTrue("Shielded keeps its answer", vm.uiState.value.shielded is ShieldedAvailability.Available)
        coVerify(exactly = 1) { repository.currentProfile(contactId) }
        coVerify(exactly = 1) { repository.reviewShieldedTip(any(), any()) }
    }

    @Test
    fun checkAgain_reReadsOnlyThePartThatCouldNotBeChecked() = runTest(mainRule.testDispatcher) {
        givenReads()
        var profileReads = 0
        coEvery { repository.currentProfile(contactId) } coAnswers {
            profileReads++
            if (profileReads == 1) throw IllegalStateException("down") else profileRead()
        }
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()
        assertEquals(CoreAvailability.Available, vm.uiState.value.core)
        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)

        vm.recheck()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
        // One read for Core, one per Shielded check: Core was not read again.
        coVerify(exactly = 3) { repository.localContact(contactId, any()) }
        assertEquals(2, profileReads)
    }

    @Test
    fun aNonContact_getsNoCore_andIsReviewedWithoutAContactId() = runTest(mainRule.testDispatcher) {
        val tip = review()
        givenReads(contact = null, tip = tip)
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(CoreAvailability.NotOffered, vm.uiState.value.core)
        // A non-contact has no contact id.
        assertEquals(ShieldedAvailability.Available(tip, contactId, "Bob", null), vm.uiState.value.shielded)
        coVerify(exactly = 1) { repository.reviewShieldedTip("bob", null) }
        coVerify(exactly = 0) { repository.reviewShieldedTip("bob", contactId) }
    }

    @Test
    fun aPayerWithoutAnIdentity_holdsNoContacts_soOnlyShieldedIsOffered() = runTest(mainRule.testDispatcher) {
        // Without an identity the wallet holds no contact requests: the local read finds nobody.
        givenReads(contact = null)
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(CoreAvailability.NotOffered, vm.uiState.value.core)
        assertTrue(vm.uiState.value.shielded is ShieldedAvailability.Available)
    }

    @Test
    fun aUsernameThatDoesNotResolve_isNotFound_forContactsAndNonContacts() = runTest(mainRule.testDispatcher) {
        listOf(established(), null).forEach { contact ->
            givenReads(contact = contact, resolved = null)
            val vm = viewModel()
            vm.open(cached)
            advanceUntilIdle()
            assertEquals(
                ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_NOT_FOUND),
                vm.uiState.value.shielded
            )
        }
        coVerify(exactly = 0) { repository.currentProfile(any()) }
    }

    @Test
    fun aFailedNameLookup_couldNotBeChecked_neverNotFound() = runTest(mainRule.testDispatcher) {
        givenReads(contact = null)
        coEvery { repository.resolveUsername("bob") } throws IllegalStateException("username search timed out")
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()

        assertEquals(ShieldedAvailability.CouldNotCheck, vm.uiState.value.shielded)
    }

    @Test
    fun aNonContactWhoseNameNowResolvesElsewhere_orWhoseReviewNamesSomeoneElse_couldNotBeChecked() =
        runTest(mainRule.testDispatcher) {
            val other = Identifier.from(ByteArray(32) { 7 }).toString()
            givenReads(contact = null, resolved = ResolvedUsername("bob", "bob", other))
            val moved = viewModel()
            moved.open(cached)
            advanceUntilIdle()
            assertEquals(ShieldedAvailability.CouldNotCheck, moved.uiState.value.shielded)
            coVerify(exactly = 0) { repository.reviewShieldedTip(any(), any()) }

            val someoneElse = ContactTipReview(
                "ab".repeat(32),
                ShieldedTipReview(
                    recipient = ShieldedTipRecipient(ByteArray(32) { 7 }, ByteArray(43) { 4 }),
                    change = ShieldedTipRecipientChange.New,
                    unresolved = false
                ),
                ShieldedPaySource.SHIELDED
            )
            givenReads(contact = null, tip = someoneElse)
            val changed = viewModel()
            changed.open(cached)
            advanceUntilIdle()
            assertEquals(ShieldedAvailability.CouldNotCheck, changed.uiState.value.shielded)
        }

    @Test
    fun aNativeLibraryThatCannotLoad_couldNotBeChecked_notACrash() = runTest(mainRule.testDispatcher) {
        givenReads()
        coEvery { repository.resolveUsername("bob") } throws UnsatisfiedLinkError("dlopen failed: libdash_sdk.so")
        val lookup = viewModel()
        lookup.open(cached)
        advanceUntilIdle()
        assertEquals(ShieldedAvailability.CouldNotCheck, lookup.uiState.value.shielded)

        givenReads()
        coEvery { repository.reviewShieldedTip("bob", contactId) } throws UnsatisfiedLinkError("dlopen failed")
        val review = viewModel()
        review.open(cached)
        advanceUntilIdle()
        assertEquals(ShieldedAvailability.CouldNotCheck, review.uiState.value.shielded)
    }

    @Test
    fun core_notEstablished_orAFailedContactRead_isNotOffered() = runTest(mainRule.testDispatcher) {
        givenReads(contact = null)
        val gone = viewModel()
        gone.open(cached)
        advanceUntilIdle()
        assertEquals(CoreAvailability.NotOffered, gone.uiState.value.core)

        coEvery { repository.localContact(contactId, any()) } throws IllegalStateException("db")
        val failing = viewModel()
        failing.open(cached)
        advanceUntilIdle()
        assertEquals(CoreAvailability.CouldNotCheck, failing.uiState.value.core)
    }

    @Test
    fun aSecondOpen_ofTheSameChoice_readsNothingMore() = runTest(mainRule.testDispatcher) {
        givenReads()
        val vm = viewModel()

        vm.open(cached)
        advanceUntilIdle()
        vm.open(cached)
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.currentProfile(contactId) }
        // One read for Core, one for the Shielded check: nothing more on the second open.
        coVerify(exactly = 2) { repository.localContact(contactId, any()) }
    }
}
