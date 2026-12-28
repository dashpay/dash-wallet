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

import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.service.platform.sdk.PlatformContactRequest
import de.schildbach.wallet.service.platform.sdk.SdkContactRequestQueries
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Base58
import org.bouncycastle.crypto.params.KeyParameter
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Optional

/**
 * [PlatformDocumentBroadcastService.sendContactRequest] sends through the Kotlin SDK only. The
 * legacy client ([PlatformService]) is a strict mock here, so any call into it fails the test:
 * there is no second writer for a request the SDK did not send, and no legacy read of the one it
 * did.
 *
 * Once the SDK confirms the broadcast the operation HAS SUCCEEDED, and nothing that follows may
 * fail or stall it. Observed live (2026-08-09): the legacy read-back ground through retries for
 * 4+ minutes with the user on a spinner, and the old code then THREW for a request that was
 * already on Platform. The read-back is capped, and whatever it could not do is left to the
 * contact sync.
 */
class BroadcastContactRequestTest {

    private val ownId = Base58.encode(ByteArray(32) { 3 })
    private val contactId = Base58.encode(ByteArray(32) { 7 })
    private val key = KeyParameter(ByteArray(32))

    private val sentRequest = PlatformContactRequest(
        ownerId = Identifier.from(ownId),
        toUserId = Identifier.from(contactId),
        accountReference = 11,
        encryptedPublicKey = ByteArray(96) { 5 },
        senderKeyIndex = 4,
        recipientKeyIndex = 5,
        createdAt = 1700000000000L
    )

    private val legacyClient = mockk<PlatformService>()
    private val identityRepository = mockk<IdentityRepository>(relaxed = true) {
        every { blockchainIdentity } returns mockk<BlockchainIdentity> {
            every { uniqueIdString } returns ownId
        }
    }
    private val platformRepo = mockk<PlatformRepo>(relaxed = true)
    private val platformSyncService = mockk<PlatformSyncService>(relaxed = true)
    private val writes = mockk<SdkDashPayWrites> {
        coEvery { sendContactRequest(any(), any()) } returns SdkWriteResult.Broadcast(Unit)
    }
    private val contactRequests = mockk<SdkContactRequestQueries> {
        coEvery { sentContactRequestOrNull(any(), any()) } returns Optional.of(sentRequest)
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
        sdkProfileQueries = mockk(),
        sdkContactRequestQueries = contactRequests
    )

    private fun assertProvisional(result: DashPayContactRequest) {
        assertEquals(ownId, result.userId)
        assertEquals(contactId, result.toUserId)
        // No document-derived fields: this row is for the caller's success payload only.
        assertEquals(0, result.encryptedPublicKey.size)
        assertTrue(result.timestamp > 0)
        coVerify(exactly = 0) { identityRepository.updateDashPayContactRequest(any()) }
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
        verify(exactly = 0) { platformSyncService.fireContactsUpdatedListeners() }
    }

    // ── Sent and read back ───────────────────────────────────────────────

    @Test
    fun aSentRequest_isReadBackThroughTheSdk_andStoredAsPlatformHoldsIt() = runTest {
        val stored = slot<DashPayContactRequest>()
        coEvery { identityRepository.updateDashPayContactRequest(capture(stored)) } returns Unit

        val result = service().sendContactRequest(contactId, key)

        coVerify(exactly = 1) { writes.sendContactRequest(ownId, contactId) }
        coVerify(exactly = 1) { contactRequests.sentContactRequestOrNull(ownId, contactId) }
        assertSame(stored.captured, result)
        assertEquals(ownId, result.userId)
        assertEquals(contactId, result.toUserId)
        assertEquals(11, result.accountReference)
        assertArrayEquals(ByteArray(96) { 5 }, result.encryptedPublicKey)
        assertEquals(4, result.senderKeyIndex)
        assertEquals(5, result.recipientKeyIndex)
        assertEquals(1700000000000L, result.timestamp)
        coVerifyOrder {
            writes.sendContactRequest(ownId, contactId)
            identityRepository.updateDashPayContactRequest(any())
            platformRepo.updateDashPayProfile(contactId)
            // The contact sync's key-chain repair adds the wallet's receiving key chain.
            platformSyncService.requestContactUpdate()
            platformSyncService.fireContactsUpdatedListeners()
        }
    }

    @Test
    fun theWalletIsBoundForAnSdkOnlyWrite_whateverTheFlagsSay() = runTest {
        service().sendContactRequest(contactId, key)

        verify(exactly = 1) {
            binder.bindForSdkOnlyWriteInBackground(match { it is WalletUnlock.EncryptionKey && it.key === key })
        }
        verify(exactly = 0) { binder.bindInBackground(any<WalletUnlock>()) }
    }

    @Test
    fun aNodeThatDoesNotHoldTheRequestYet_isAskedAgain() = runTest {
        coEvery { contactRequests.sentContactRequestOrNull(any(), any()) } returnsMany listOf(
            Optional.empty(), // a node that has not seen the request yet
            null, // an answer that is unknown
            Optional.of(sentRequest)
        )

        val result = service().sendContactRequest(contactId, key)

        coVerify(exactly = 3) { contactRequests.sentContactRequestOrNull(ownId, contactId) }
        assertEquals(11, result.accountReference)
        coVerify(exactly = 1) { identityRepository.updateDashPayContactRequest(any()) }
    }

    // ── Sent, not read back: success, and the contact sync does the rest ─

    @Test
    fun aRequestThatIsNeverReadBack_isStillASuccess_leftToTheContactSync() = runTest {
        coEvery { contactRequests.sentContactRequestOrNull(any(), any()) } returns null

        val result = service().sendContactRequest(contactId, key)

        assertProvisional(result)
        coVerify(exactly = PlatformDocumentBroadcastService.SENT_REQUEST_READ_ATTEMPTS) {
            contactRequests.sentContactRequestOrNull(ownId, contactId)
        }
    }

    @Test
    fun aReadBackThatFails_isNonFatal_andDefersToContactSync() = runTest {
        coEvery { contactRequests.sentContactRequestOrNull(any(), any()) } throws RuntimeException("boom")

        assertProvisional(service().sendContactRequest(contactId, key))
    }

    @Test
    fun aReadBackThatHangs_isCapped_andDefersToContactSync() = runTest {
        // A read that never returns: the cap must cut it loose instead of holding the caller
        // (a Worker driving a UI spinner).
        coEvery { contactRequests.sentContactRequestOrNull(any(), any()) } coAnswers { awaitCancellation() }

        assertProvisional(service().sendContactRequest(contactId, key))
    }

    @Test
    fun aProfileRefreshThatFails_doesNotFailASentRequest_andTheRowStaysStored() = runTest {
        coEvery { platformRepo.updateDashPayProfile(any<String>()) } throws IllegalStateException("profile unavailable")

        val result = service().sendContactRequest(contactId, key)

        assertEquals(11, result.accountReference)
        coVerify(exactly = 1) { identityRepository.updateDashPayContactRequest(any()) }
        verify(exactly = 1) { platformSyncService.fireContactsUpdatedListeners() }
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
    }

    @Test
    fun aProfileRefreshThatHangs_isUnderTheSameCap_andTheRowStaysStored() = runTest {
        // The profile and the name reads each have a 45 s budget of their own: after a send
        // that succeeded they may not hold the caller past the one cap.
        coEvery { platformRepo.updateDashPayProfile(any<String>()) } coAnswers { awaitCancellation() }

        val result = service().sendContactRequest(contactId, key)

        assertEquals(11, result.accountReference)
        coVerify(exactly = 1) { identityRepository.updateDashPayContactRequest(any()) }
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
        assertTrue(testScheduler.currentTime <= PlatformDocumentBroadcastService.SDK_SEND_RECONCILE_CAP_MS)
    }

    @Test
    fun aRowThatCouldNotBeStored_doesNotFailASentRequest_leftToTheContactSync() = runTest {
        coEvery { identityRepository.updateDashPayContactRequest(any()) } throws IllegalStateException("database")

        val result = service().sendContactRequest(contactId, key)

        // Not stored, so not reported as stored: the provisional row, and no listener is told
        // of a contact the database does not hold.
        assertEquals(ownId, result.userId)
        assertEquals(contactId, result.toUserId)
        assertEquals(0, result.encryptedPublicKey.size)
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
        verify(exactly = 0) { platformSyncService.fireContactsUpdatedListeners() }
    }

    @Test
    fun aListenerThatThrows_doesNotFailASentRequest_norKeepTheContactSyncFromBeingAsked() = runTest {
        every { platformSyncService.fireContactsUpdatedListeners() } throws
            ConcurrentModificationException("a screen left while the listeners were told")

        val result = service().sendContactRequest(contactId, key)

        assertEquals(11, result.accountReference)
        verify(exactly = 1) { platformSyncService.requestContactUpdate() }
    }

    @Test
    fun cancellationDuringTheReadBack_isRethrown() {
        coEvery { contactRequests.sentContactRequestOrNull(any(), any()) } throws CancellationException("cancelled")

        assertThrows(CancellationException::class.java) {
            runBlocking<Unit> { service().sendContactRequest(contactId, key) }
        }
        coVerify(exactly = 0) { identityRepository.updateDashPayContactRequest(any()) }
    }

    // ── Not sent ─────────────────────────────────────────────────────────

    @Test
    fun aRequestTheSdkDidNotSend_isReportedAsNotSent_withNoSecondWriter() = runTest {
        val cause = DashSdkError.InvalidState("identity not managed")
        coEvery { writes.sendContactRequest(any(), any()) } returns
            SdkWriteResult.NotBroadcast("identity not managed by the SDK wallet", cause)

        try {
            service().sendContactRequest(contactId, key)
            fail("a request that was not sent must not be reported as sent")
        } catch (e: ContactRequestNotSentException) {
            assertEquals("identity not managed by the SDK wallet", e.reason)
            assertSame(cause, e.cause)
        }

        // The legacy client is a strict mock: reaching here means it was never asked to send.
        coVerify(exactly = 0) { contactRequests.sentContactRequestOrNull(any(), any()) }
        coVerify(exactly = 0) { identityRepository.updateDashPayContactRequest(any()) }
        verify(exactly = 0) { platformSyncService.requestContactUpdate() }
        // The SDK wallet may not manage the identity: one more scan is asked for.
        verify(exactly = 1) { binder.rearmIdentityDiscovery() }
    }

    @Test
    fun anIdentityThatIsNotLoaded_sendsNothing() = runTest {
        every { identityRepository.blockchainIdentity } returns null

        try {
            service().sendContactRequest(contactId, key)
            fail("no identity, no request")
        } catch (e: ContactRequestNotSentException) {
            assertEquals("the identity is not loaded", e.reason)
        }

        coVerify(exactly = 0) { writes.sendContactRequest(any(), any()) }
    }

    // ── May be sent ──────────────────────────────────────────────────────

    @Test
    fun aRequestThatMayHaveBeenSent_surfacesTheSdkError_andIsNotStoredOrSentAgain() = runTest {
        val cause = DashSdkError.NetworkError("dapi unreachable")
        coEvery { writes.sendContactRequest(any(), any()) } returns SdkWriteResult.Ambiguous(cause)

        try {
            service().sendContactRequest(contactId, key)
            fail("an unknown outcome must not be reported as sent")
        } catch (e: DashSdkError.NetworkError) {
            assertSame(cause, e)
        }

        coVerify(exactly = 1) { writes.sendContactRequest(any(), any()) }
        coVerify(exactly = 0) { contactRequests.sentContactRequestOrNull(any(), any()) }
        coVerify(exactly = 0) { identityRepository.updateDashPayContactRequest(any()) }
        verify(exactly = 0) { binder.rearmIdentityDiscovery() }
    }
}
