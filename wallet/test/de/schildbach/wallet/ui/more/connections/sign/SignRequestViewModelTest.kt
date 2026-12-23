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

package de.schildbach.wallet.ui.more.connections.sign

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet.ui.more.connections.protocol.SignStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.document.Document
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SignRequestViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val signer = FakeSigner()
    private val store = FakeStore()
    private val network = DashConnectNetwork.TESTNET
    private val expiresAt = 2_000_000_000L
    private val link = "dashpay://sign?v=2&n=t&exp=$expiresAt&st=AQID&app=$OTHER_IDENTITY&cb=https%3A%2F%2Fa.example%2F"

    private var activeId: String? = OWNER
    private var walletNetwork = network
    private var unlocked = true
    private val startedAt = expiresAt * 1000 - 600_000
    private var clockShift = 0L

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val identityReady = MutableStateFlow<Result<Unit>?>(Result.success(Unit))
    private val identities = mockk<IdentityRepository>().also { repository ->
        every { repository.initializationResult } returns identityReady
        every { repository.blockchainIdentity } answers {
            activeId?.let { id ->
                mockk<BlockchainIdentity> {
                    every { uniqueIdString } returns id
                    every { uniqueIdentifier } returns mockk()
                }
            }
        }
        coEvery { repository.getUsername() } returns "al1ce"
        coEvery { repository.getLocalUserProfile() } returns null
    }
    private val usernames = mockk<SdkUsernameQueries>().also { queries ->
        coEvery { queries.getDomainDocumentsByOwnerOrNull(OWNER) } answers { registeredNames?.map(::domain) }
    }
    private var registeredNames: List<String>? = listOf("bob", "alice")

    private fun domain(label: String): Document = mockk { every { data } returns mapOf("label" to label) }

    /** The app's one processor, which outlives every screen. */
    private val processor = SignRequestProcessor(signer, store, CoroutineScope(dispatcher + SupervisorJob()))

    private fun viewModel(uri: String = link, openedFromUrl: Boolean = true) = SignRequestViewModel(
        SavedStateHandle(
            mapOf(SignRequestViewModel.ARG_URI to uri, SignRequestViewModel.ARG_OPENED_FROM_URL to openedFromUrl)
        ),
        signer,
        processor,
        identities,
        usernames
    ).also { viewModel ->
        // The expiry watch waits in virtual time, so the device clock follows it.
        viewModel.clock = { startedAt + clockShift + dispatcher.scheduler.currentTime }
        viewModel.walletNetwork = { walletNetwork }
    }

    private val SignRequestViewModel.state get() = uiState.value

    private fun test(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest(dispatcher) { block() }

    private fun store(state: SignRecordState) {
        store.records += SignRecord(network, transitionHash(TRANSITION), OWNER, TX_ID, SIGNED_BYTES, state, PROCESS, 1)
    }

    /** A request on the sheet that the user has read to its end. */
    private fun reviewing(viewModel: SignRequestViewModel = viewModel()): SignRequestViewModel {
        viewModel.start()
        dispatcher.scheduler.runCurrent()
        assertNotNull(viewModel.state.review)
        assertNull(viewModel.state.end)
        viewModel.onRequestSeen()
        return viewModel
    }

    private fun ended(viewModel: SignRequestViewModel = viewModel()): SignEnd? {
        viewModel.start()
        dispatcher.scheduler.runCurrent()
        return viewModel.state.end
    }

    @Test
    fun `nothing is read before start and start checks once`() = test {
        val viewModel = viewModel()
        runCurrent()
        assertEquals(0, signer.reviews)
        viewModel.start()
        viewModel.start()
        runCurrent()
        assertEquals(1, signer.reviews)
        viewModel.dismiss()
    }

    @Test
    fun `the review shows who signs, with what, for whom and for how long`() = test {
        val viewModel = reviewing()
        val review = viewModel.state.review!!
        assertEquals(OWNER, review.identityId)
        assertEquals("alice", review.username)
        assertEquals(OTHER_IDENTITY, review.claimedAppId)
        assertEquals(10, review.minutesLeft)
        assertEquals("a.example", viewModel.state.returnHost)
        assertTrue(signer.signedWith.isEmpty() && signer.submissions.isEmpty())
        advanceTimeBy(60_001)
        assertEquals(9, viewModel.state.review!!.minutesLeft)
        viewModel.dismiss()
    }

    @Test
    fun `the signer's name is the registered one, never its normalized form`() = test {
        fun shownName(): String? {
            val viewModel = reviewing()
            return viewModel.state.review!!.username.also { viewModel.dismiss() }
        }
        assertEquals("alice", shownName())
        registeredNames = emptyList()
        assertNull(shownName())
        registeredNames = null
        assertNull(shownName())
        coEvery { identities.getLocalUserProfile() } returns DashPayProfile(OTHER_IDENTITY, "olivia")
        assertNull(shownName())
        coEvery { identities.getLocalUserProfile() } returns DashPayProfile(OWNER, "alice")
        assertNull(shownName())
        registeredNames = listOf("alice")
        assertEquals("alice", shownName())
        for (error in listOf(IOException(), CancellationException())) {
            coEvery { usernames.getDomainDocumentsByOwnerOrNull(any()) } throws error
            assertNull(shownName())
        }
    }

    @Test
    fun `a review ends when it expires on the screen and cannot be approved`() = test {
        val viewModel = reviewing()
        advanceTimeBy(600_001)
        assertEquals(SignEnd.Expired, viewModel.state.end)
        viewModel.approve { true }
        runCurrent()
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `a review ends as too far ahead when the device clock moves back`() = test {
        val viewModel = reviewing()
        clockShift = -7_200_000
        advanceTimeBy(60_001)
        assertEquals(SignEnd.TooFarAhead, viewModel.state.end)
    }

    @Test
    fun `the network comes before the expiry and both before any read`() = test {
        clockShift = 601_000
        walletNetwork = DashConnectNetwork.MAINNET
        assertEquals(SignEnd.WrongNetwork(network, DashConnectNetwork.MAINNET), ended())
        walletNetwork = network
        assertEquals(SignEnd.Expired, ended())
        clockShift = -3_200_000
        assertEquals(SignEnd.TooFarAhead, ended())
        assertEquals(0, signer.reviews)
    }

    @Test
    fun `an identity that is not the active one is refused and never switched to`() = test {
        activeId = OTHER_IDENTITY
        assertEquals(SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY, requestedName = "bob"), ended())
        activeId = null
        assertEquals(SignEnd.WrongIdentity(OWNER, null, requestedName = "bob"), ended())
    }

    @Test
    fun `a request for an identity the wallet does not hold names both identities`() = test {
        signer.reviewError = AppTransitionException.NotHeld(OTHER_IDENTITY)
        coEvery { usernames.getDomainDocumentsByOwnerOrNull(OTHER_IDENTITY) } returns listOf(domain("olivia"))
        assertEquals(SignEnd.WrongIdentity(OTHER_IDENTITY, OWNER, "olivia", "alice"), ended())
        // Without the names the two ids are left.
        coEvery { usernames.getDomainDocumentsByOwnerOrNull(any()) } throws IOException()
        assertEquals(SignEnd.WrongIdentity(OTHER_IDENTITY, OWNER), ended())
        activeId = null
        assertEquals(SignEnd.NotHeld(OTHER_IDENTITY), ended())
    }

    @Test
    fun `each refusal has its own end`() = test {
        mapOf(
            AppTransitionException.Unsupported() to SignEnd.Unsupported,
            AppTransitionException.Invalid() to SignEnd.Invalid,
            AppTransitionException.NotHeld(OWNER) to SignEnd.NotHeld(OWNER),
            AppTransitionException.NoEligibleKey() to SignEnd.NoEligibleKey,
            AppTransitionException.SigningFailed() to SignEnd.SigningFailed,
            AppTransitionException.NoEligibleKey(OWNER) to SignEnd.NoEligibleKey,
            AppTransitionException.NoEligibleKey(OTHER_IDENTITY) to
                SignEnd.WrongIdentity(OTHER_IDENTITY, OWNER, activeName = "alice"),
            AppTransitionException.Unavailable() to SignEnd.Unavailable,
            IllegalStateException() to SignEnd.Unavailable
        ).forEach { (error, end) ->
            signer.reviewError = error
            assertEquals(end, ended())
        }
        signer.reviewError = null
        signer.transition = transfer(complete = false)
        assertEquals(SignEnd.Unsupported, ended())
        assertEquals(SignEnd.Invalid, ended(viewModel("dashpay://sign?v=2")))
        assertEquals(SignEnd.Unsupported, ended(viewModel(link.replace("v=2", "v=9"))))
        store.readError = IOException("corrupt")
        assertEquals(SignEnd.RecordsUnavailable, ended())
    }

    @Test
    fun `approving goes through signing and sending to confirmed`() = test {
        val broadcast = CompletableDeferred<Unit>()
        signer.onSubmit = { broadcast.await() }
        val viewModel = reviewing()
        viewModel.approve { true }
        assertEquals(SignStep.SIGNING, viewModel.state.step)
        viewModel.dismiss()
        assertFalse("the sheet stays until the signed bytes are stored", viewModel.state.isClosed)
        runCurrent()
        assertEquals(SignStep.SENDING, viewModel.state.step)
        assertTrue(viewModel.state.isWorking)
        viewModel.approve { true }
        broadcast.complete(Unit)
        runCurrent()
        assertEquals(SignEnd.Confirmed, viewModel.state.end)
        assertEquals("https://a.example/?ac=ok", viewModel.returnUrl())
        assertEquals(1, signer.submissions.size)
    }

    @Test
    fun `closing while the network confirms is no refusal and keeps the outcome`() = test {
        val broadcast = CompletableDeferred<Unit>()
        signer.onSubmit = { broadcast.await() }
        val viewModel = reviewing()
        viewModel.approve { true }
        runCurrent()
        viewModel.dismiss()
        assertTrue(viewModel.state.isClosed)
        assertNull(viewModel.state.declinedReturnUrl)
        broadcast.complete(Unit)
        runCurrent()
        assertEquals(SignEnd.AlreadyDone, ended())
        assertEquals(1, signer.submissions.size)
    }

    @Test
    fun `the checks run again right before the signature`() = test {
        val changes = listOf<Pair<() -> Unit, SignEnd>>(
            { activeId = OTHER_IDENTITY } to SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY, requestedName = "bob"),
            { walletNetwork = DashConnectNetwork.MAINNET } to
                SignEnd.WrongNetwork(network, DashConnectNetwork.MAINNET),
            { clockShift = 700_000 } to SignEnd.Expired
        )
        changes.forEach { (change, end) ->
            activeId = OWNER
            walletNetwork = network
            clockShift = 0
            val viewModel = reviewing()
            change()
            viewModel.approve { true }
            runCurrent()
            assertEquals(end, viewModel.state.end)
        }
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `a request that expires while it is signed is not stored or sent`() = test {
        val viewModel = reviewing()
        signer.onSign = { clockShift = 700_000 }
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.Expired, viewModel.state.end)
        assertEquals(1, signer.signedWith.size)
        assertTrue(store.records.isEmpty() && signer.submissions.isEmpty())
    }

    @Test
    fun `credits are bought only for the identity that signs`() = test {
        store(SignRecordState.SENT)
        signer.outcome = { SubmitOutcome.InsufficientCredits }
        val viewModel = viewModel()
        assertEquals(SignEnd.NotEnoughCredits, ended(viewModel))
        assertTrue(viewModel.canBuyCredits())
        activeId = OTHER_IDENTITY
        assertFalse(viewModel.canBuyCredits())
        assertEquals(SignEnd.WrongIdentity(OWNER, OTHER_IDENTITY, requestedName = "bob"), viewModel.state.end)
    }

    @Test
    fun `a wallet that locks before the signature goes back to the review`() = test {
        val viewModel = reviewing()
        viewModel.approve { false }
        assertEquals(SignStep.REVIEW, viewModel.state.step)
        viewModel.approve { unlocked.also { unlocked = false } }
        runCurrent()
        assertEquals(SignStep.REVIEW, viewModel.state.step)
        assertNull(viewModel.state.end)
        assertTrue(signer.signedWith.isEmpty())
        viewModel.dismiss()
    }

    @Test
    fun `a wallet that locks while the identity loads signs nothing and goes back to the review`() = test {
        val viewModel = reviewing()
        identityReady.value = null
        viewModel.approve { unlocked }
        runCurrent()
        assertEquals(SignStep.SIGNING, viewModel.state.step)
        unlocked = false
        identityReady.value = Result.success(Unit)
        runCurrent()
        assertTrue(signer.signedWith.isEmpty())
        assertEquals(SignStep.REVIEW, viewModel.state.step)
        assertNotNull(viewModel.state.review)
        assertNull(viewModel.state.end)
        viewModel.dismiss()
    }

    @Test
    fun `a key that did not sign can be tried again and leaves no record`() = test {
        val viewModel = reviewing()
        signer.signError = AppTransitionException.SigningFailed()
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.SigningFailed, viewModel.state.end)
        assertEquals("https://a.example/?ac=failed", viewModel.returnUrl())
        assertTrue(store.records.isEmpty())
        viewModel.retry()
        runCurrent()
        assertNotNull(viewModel.state.review)
        assertNull(viewModel.state.end)
        viewModel.dismiss()
    }

    @Test
    fun `a changed key is reviewed again instead of used`() = test {
        val viewModel = reviewing()
        signer.signError = AppTransitionException.KeyChanged()
        signer.key = signer.key.copy(id = 9, securityLevel = SecurityLevel.MASTER)
        viewModel.approve { true }
        runCurrent()
        val review = viewModel.state.review!!
        assertTrue(review.keyChanged)
        assertEquals(9, review.key.id)
        assertEquals(SignStep.REVIEW, viewModel.state.step)
        signer.signError = null
        viewModel.approve { true }
        runCurrent()
        assertTrue("the new review has not been read yet", signer.signedWith.isEmpty())
        viewModel.onRequestSeen()
        viewModel.approve { true }
        runCurrent()
        assertEquals(listOf(9), signer.signedWith)
    }

    @Test
    fun `a request cannot be approved before all of it has been on the screen`() = test {
        val viewModel = viewModel()
        viewModel.start()
        runCurrent()
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignStep.REVIEW, viewModel.state.step)
        assertTrue(signer.signedWith.isEmpty())
        viewModel.onRequestSeen()
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.Confirmed, viewModel.state.end)
    }

    @Test
    fun `nothing is stored when the network changed while signing`() = test {
        val viewModel = reviewing()
        signer.onSign = { walletNetwork = DashConnectNetwork.MAINNET }
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.WrongNetwork(network, DashConnectNetwork.MAINNET), viewModel.state.end)
        assertTrue(store.records.isEmpty())
        assertTrue(signer.submissions.isEmpty())
    }

    @Test
    fun `what is signed is bound to the review that was on the sheet`() = test {
        val shown = signer.hash
        val viewModel = reviewing()
        signer.hash = byteArrayOf(8)
        viewModel.approve { true }
        runCurrent()
        assertSame(shown, signer.signedHashes.single())
    }

    @Test
    fun `each outcome has its own end and return status`() = test {
        listOf(
            Triple(SubmitOutcome.Pending, SignEnd.Pending, SignStatus.PENDING),
            Triple(SubmitOutcome.NotSent, SignEnd.NotSent, SignStatus.FAILED),
            Triple(SubmitOutcome.Stale, SignEnd.Stale, SignStatus.STALE),
            Triple(SubmitOutcome.InsufficientCredits, SignEnd.NotEnoughCredits, SignStatus.FAILED),
            Triple(SubmitOutcome.Rejected("a\u202eb"), SignEnd.Rejected("a\\u{202e}b"), SignStatus.FAILED)
        ).forEach { (outcome, end, status) ->
            store.reset()
            signer.outcome = { outcome }
            val viewModel = reviewing()
            viewModel.approve { true }
            runCurrent()
            assertEquals(end, viewModel.state.end)
            assertEquals("https://a.example/?ac=${status.code}", viewModel.returnUrl())
        }
    }

    @Test
    fun `checking a pending request again sends the same bytes, also after it expired`() = test {
        signer.outcome = { SubmitOutcome.Pending }
        val viewModel = reviewing()
        viewModel.approve { true }
        runCurrent()
        clockShift = 10_000_000
        signer.outcome = { SubmitOutcome.Confirmed }
        viewModel.retry()
        viewModel.retry()
        runCurrent()
        assertEquals(SignEnd.Confirmed, viewModel.state.end)
        assertEquals(listOf(SIGNED_BYTES.toList() to false, SIGNED_BYTES.toList() to true), signer.submissions)
        assertEquals(1, signer.signedWith.size)
    }

    @Test
    fun `a pending request stays pending for the app when its record cannot be read again`() = test {
        signer.outcome = { SubmitOutcome.Pending }
        val viewModel = reviewing()
        viewModel.approve { true }
        runCurrent()
        store.readError = IOException("corrupt")
        viewModel.retry()
        runCurrent()
        assertEquals(SignEnd.RecordsUnavailable, viewModel.state.end)
        assertEquals("https://a.example/?ac=pending", viewModel.returnUrl())
    }

    @Test
    fun `a pending request whose record is gone stays pending and is not offered for approval again`() = test {
        signer.outcome = { SubmitOutcome.Pending }
        val viewModel = reviewing()
        viewModel.approve { true }
        runCurrent()
        store.reset()
        viewModel.retry()
        runCurrent()
        assertEquals(SignEnd.Pending, viewModel.state.end)
        assertEquals("https://a.example/?ac=pending", viewModel.returnUrl())
        viewModel.approve { true }
        runCurrent()
        assertEquals(1, signer.signedWith.size)
    }

    @Test
    fun `a request whose records could not be read is not offered for approval when its record is gone`() = test {
        store.readError = IOException("corrupt")
        val viewModel = viewModel()
        assertEquals(SignEnd.RecordsUnavailable, ended(viewModel))
        store.readError = null
        viewModel.retry()
        runCurrent()
        assertEquals(SignEnd.RecordsUnavailable, viewModel.state.end)
        assertNull(viewModel.state.review)
        assertEquals(0, signer.reviews)
    }

    @Test
    fun `an approval signs nothing when the records can no longer be read`() = test {
        val viewModel = reviewing()
        store.readError = IOException("corrupt")
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.RecordsUnavailable, viewModel.state.end)
        assertEquals("https://a.example/?ac=pending", viewModel.returnUrl())
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `retrying when nothing was signed reviews again and needs a new approval`() = test {
        signer.reviewError = AppTransitionException.Unavailable()
        val viewModel = viewModel()
        assertEquals(SignEnd.Unavailable, ended(viewModel))
        signer.reviewError = null
        viewModel.retry()
        runCurrent()
        assertNotNull(viewModel.state.review)
        assertNull(viewModel.state.end)
        assertTrue(signer.signedWith.isEmpty())
        viewModel.dismiss()
    }

    @Test
    fun `reopening a sent request looks its result up without a new approval`() = test {
        store(SignRecordState.SENT)
        clockShift = 10_000_000
        assertEquals(SignEnd.Confirmed, ended())
        assertEquals(listOf(SIGNED_BYTES.toList() to true), signer.submissions)
        assertEquals(0, signer.reviews)
        assertEquals(SignEnd.AlreadyDone, ended())
        assertEquals(1, signer.submissions.size)
    }

    @Test
    fun `reopening a request that was signed but never sent waits for a tap`() = test {
        signer.outcome = { SubmitOutcome.NotSent }
        reviewing().approve { true }
        runCurrent()
        val reopened = viewModel()
        assertEquals(SignEnd.NotSent, ended(reopened))
        assertEquals(1, signer.submissions.size)
        signer.outcome = { SubmitOutcome.Confirmed }
        reopened.retry()
        runCurrent()
        assertEquals(SignEnd.Confirmed, reopened.state.end)
        assertEquals(1, signer.signedWith.size)
    }

    @Test
    fun `a signed record of an earlier run reads as pending and waits for a tap`() = test {
        store(SignRecordState.SIGNED)
        val viewModel = viewModel()
        assertEquals(SignEnd.Pending, ended(viewModel))
        assertTrue(signer.submissions.isEmpty())
        viewModel.retry()
        runCurrent()
        assertEquals(listOf(SIGNED_BYTES.toList() to true), signer.submissions)
    }

    @Test
    fun `check again shows a refusal that came after the wait gave up`() = test {
        signer.outcome = { SubmitOutcome.Pending }
        val viewModel = reviewing()
        viewModel.approve { true }
        runCurrent()
        assertEquals(SignEnd.Pending, viewModel.state.end)

        signer.outcome = { SubmitOutcome.Rejected("code 1") }
        processor.resume(store.records.single())
        viewModel.retry()
        runCurrent()
        assertEquals(SignEnd.Rejected("code 1"), viewModel.state.end)
        assertEquals("https://a.example/?ac=failed", viewModel.returnUrl())
    }

    @Test
    fun `a refusal after the sheet was closed is shown whenever the link is opened again`() = test {
        listOf(
            Triple(SubmitOutcome.Stale, SignEnd.Stale, SignStatus.STALE),
            Triple(SubmitOutcome.Rejected("code 1"), SignEnd.Rejected("code 1"), SignStatus.FAILED)
        ).forEach { (outcome, end, status) ->
            store.reset()
            signer.signedWith.clear()
            clockShift = 0
            val broadcast = CompletableDeferred<Unit>()
            signer.onSubmit = { broadcast.await() }
            signer.outcome = { outcome }
            val closed = reviewing()
            val other = reviewing()
            closed.approve { true }
            runCurrent()
            closed.dismiss()
            closed.viewModelScope.cancel()
            broadcast.complete(Unit)
            runCurrent()

            other.approve { true }
            runCurrent()
            assertEquals("a sheet that was already open cannot sign it again", end, other.state.end)
            clockShift = 10_000_000
            repeat(2) {
                val reopened = viewModel()
                assertEquals(end, ended(reopened))
                assertEquals("https://a.example/?ac=${status.code}", reopened.returnUrl())
            }
            assertEquals(1, signer.signedWith.size)
        }
    }

    @Test
    fun `after buying credits the same request can be approved again`() = test {
        signer.outcome = { SubmitOutcome.InsufficientCredits }
        reviewing().approve { true }
        runCurrent()
        val reopened = viewModel()
        assertEquals(SignEnd.NotEnoughCredits, ended(reopened))
        assertTrue(reopened.canBuyCredits())
        reopened.retry()
        runCurrent()
        assertNotNull(reopened.state.review)
        reopened.onRequestSeen()
        signer.outcome = { SubmitOutcome.Confirmed }
        reopened.approve { true }
        runCurrent()
        assertEquals(SignEnd.Confirmed, reopened.state.end)
        assertEquals(SignEnd.AlreadyDone, ended())
    }

    @Test
    fun `declining offers the return link of an opened request`() = test {
        val viewModel = reviewing()
        viewModel.dismiss()
        assertEquals("https://a.example/?ac=declined", viewModel.state.declinedReturnUrl)
        assertFalse(viewModel.state.isClosed)
        viewModel.onReturnPromptClosed()
        assertTrue(viewModel.state.isClosed)
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `an authentication that ends after declining signs nothing`() = test {
        listOf(true, false).forEach { openedFromUrl ->
            val viewModel = reviewing(viewModel(openedFromUrl = openedFromUrl))
            viewModel.dismiss()
            viewModel.approve { true }
            runCurrent()
            assertEquals(SignStep.REVIEW, viewModel.state.step)
        }
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `a scanned request never offers its return link`() = test {
        val declined = reviewing(viewModel(openedFromUrl = false))
        assertNull(declined.state.returnHost)
        declined.dismiss()
        assertNull(declined.state.declinedReturnUrl)
        assertTrue(declined.state.isClosed)

        val confirmed = reviewing(viewModel(openedFromUrl = false))
        confirmed.approve { true }
        runCurrent()
        assertEquals(SignEnd.Confirmed, confirmed.state.end)
        assertNull(confirmed.returnUrl())

        val refused = viewModel(link.replace("v=2", "v=9"), openedFromUrl = false)
        assertEquals(SignEnd.Unsupported, ended(refused))
        assertNull(refused.returnUrl())
    }

    @Test
    fun `closing while the request is still being checked is not a refusal`() = test {
        val viewModel = viewModel()
        viewModel.start()
        viewModel.dismiss()
        assertTrue(viewModel.state.isClosed)
        assertNull(viewModel.state.declinedReturnUrl)
        runCurrent()
        assertNull(viewModel.state.review)
    }

    @Test
    fun `the size cap follows the origin`() = test {
        val large = link + "&x=" + "a".repeat(9_000)
        assertEquals(SignEnd.Invalid, ended(viewModel(large, openedFromUrl = false)))
        reviewing(viewModel(large, openedFromUrl = true)).dismiss()
    }
}
