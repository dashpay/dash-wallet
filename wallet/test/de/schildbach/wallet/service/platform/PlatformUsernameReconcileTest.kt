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

import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.dao.UsernameVoteDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.IdentityRecordKey
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.UsernameRequestStatus
import de.schildbach.wallet.database.entity.UsernameStatus
import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.service.platform.sdk.DpnsName
import de.schildbach.wallet.service.platform.sdk.OpenVotePolls
import de.schildbach.wallet.service.platform.sdk.SdkIdentityVerifyQueries
import de.schildbach.wallet.service.platform.sdk.VoteContender
import de.schildbach.wallet.service.platform.sdk.VoteContenders
import de.schildbach.wallet.service.platform.sdk.VoteOutcome
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Optional

/**
 * Host-JVM tests for [PlatformSynchronizationService]'s username status
 * RECONCILE pass (`reconcileUsernameStatus`, reached through
 * [PlatformSyncService.checkUsernameVotingStatus]): a username that
 * platform truth shows registered to this identity must self-correct the
 * local NOT_PRESENT status to CONFIRMED (the live test12345 case — the
 * restore worker ran before Drive indexed the domain document and nothing
 * ever re-checked), while negative/uncertain evidence must never mutate
 * local state.
 */
class PlatformUsernameReconcileTest {

    private val myUserId = "G2HnoKSdqpTzcfd1HcU1RYk3R7Zmrc7yPYExrS3bXiDf"
    private val otherUserId = "6XqBkTZTUnDMcgGvKzs5NRotZbAMBjKhJ4bQzKzXcCwr"

    private fun nameOwnedBy(label: String, ownerId: String) =
        DpnsName(label, DpnsNames.normalizeLabel(label), Identifier.from(ownerId))

    private fun identityData(
        creationState: IdentityCreationState = IdentityCreationState.USERNAME_REGISTERING,
        username: String? = "test12345",
        usernameSecondary: String? = null
    ) = BlockchainIdentityData(
        creationState,
        null,
        username,
        usernameSecondary,
        myUserId,
        false
    )

    private val platformRepo = mockk<PlatformRepo>(relaxed = true)
    private val identityRepository = mockk<IdentityRepository>(relaxed = true)
    private val identityConfig = mockk<BlockchainIdentityConfig>(relaxed = true)
    private val dashPayProfileDao =
        mockk<de.schildbach.wallet.database.dao.DashPayProfileDao>(relaxed = true)

    private fun copyOf(record: BlockchainIdentityData) = BlockchainIdentityData(
        record.creationState,
        record.creationStateErrorMessage,
        record.username,
        record.usernameSecondary,
        record.userId,
        record.restoring,
        usernameRequested = record.usernameRequested,
        votingPeriodStart = record.votingPeriodStart
    ).also {
        it.usernameStatus = record.usernameStatus
        it.usernameSecondaryStatus = record.usernameSecondaryStatus
    }

    /** [data] is the stored record; the conditional write finds it unchanged. */
    private fun givenStored(data: BlockchainIdentityData) {
        coEvery { identityConfig.load() } returns data
        coEvery { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) } returns true
    }

    private val transparentUsernameCreation =
        mockk<de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation>(relaxed = true)

    private fun service(
        usernameVoteDao: UsernameVoteDao = mockk(relaxed = true),
        usernameRequestDao: UsernameRequestDao = mockk(relaxed = true),
        sdkIdentityVerifyQueries: SdkIdentityVerifyQueries = mockk(relaxed = true)
    ) = PlatformSynchronizationService(
        platform = mockk(relaxed = true),
        platformRepo = platformRepo,
        analytics = mockk(relaxed = true),
        config = mockk(relaxed = true),
        walletApplication = mockk(relaxed = true),
        transactionMetadataProvider = mockk(relaxed = true),
        transactionMetadataChangeCacheDao = mockk(relaxed = true),
        transactionMetadataDocumentDao = mockk(relaxed = true),
        blockchainIdentityDataDao = mockk(relaxed = true),
        dashPayProfileDao = dashPayProfileDao,
        dashPayContactRequestDao = mockk(relaxed = true),
        dashPayConfig = mockk(relaxed = true),
        giftCardDao = mockk(relaxed = true),
        invitationsDao = mockk(relaxed = true),
        usernameRequestDao = usernameRequestDao,
        usernameVoteDao = usernameVoteDao,
        identityConfig = identityConfig,
        topUpRepository = mockk(relaxed = true),
        identityRepository = identityRepository,
        walletDataProvider = mockk(relaxed = true),
        walletSeam = mockk(relaxed = true),
        sdkProfileQueries = mockk(relaxed = true),
        sdkUsernameQueries = mockk(relaxed = true),
        sdkIdentityVerifyQueries = sdkIdentityVerifyQueries,
        sdkWalletBinder = mockk(relaxed = true),
        nonInteractiveWalletUnlock = mockk(relaxed = true),
        l1ShadowSyncService = mockk(relaxed = true),
        shieldedBalanceService = mockk(relaxed = true),
        platformAddressSyncService = mockk(relaxed = true),
        cutoverUiDataService = mockk(relaxed = true),
        sdkBlockchainStateService = mockk(relaxed = true),
        cutoverTxSeamService = mockk(relaxed = true),
        shieldedTransferExecutor = mockk(relaxed = true),
        externalSendExecutor = { mockk(relaxed = true) },
        contactRequestNotificationService = mockk(relaxed = true),
        dashPaySyncStatus = de.schildbach.wallet.service.DashPaySyncStatus(),
        shieldedHistoryRowSync = dagger.Lazy { mockk<de.schildbach.wallet.service.platform.sdk.ShieldedHistoryRowSync>(relaxed = true) },
        transparentUsernameCreation = javax.inject.Provider { transparentUsernameCreation }
    )

    @Test
    fun reconcile_confirmsARegisteredUsernameFromPlatformTruth() = runBlocking {
        // The live case: creation stuck at USERNAME_REGISTERING with the
        // status never confirmed, while the name IS on platform under our
        // identity.
        val data = identityData()
        data.usernameStatus = UsernameStatus.NOT_PRESENT
        givenStored(data)
        every { platformRepo.getUsername("test12345") } returns
            Resource.success(nameOwnedBy("test12345", myUserId))
        coEvery { identityRepository.getLocalUserProfile() } returns
            DashPayProfile(myUserId, "")

        service().checkUsernameVotingStatus()

        assertEquals(UsernameStatus.CONFIRMED, data.usernameStatus)
        // The stuck state machine is completed — the name is on chain; a
        // "retry" from USERNAME_REGISTERING would double-register.
        assertEquals(IdentityCreationState.DONE_AND_DISMISS, data.creationState)
        coVerify(exactly = 1) { identityRepository.updateBlockchainIdentityDataIfUnchanged(data, any()) }
        // The local profile row picks up the confirmed name.
        coVerify(exactly = 1) {
            dashPayProfileDao.insert(match<DashPayProfile> { it.username == "test12345" })
        }
    }

    @Test
    fun reconcile_confirmsTheSecondaryUsernameOfADualRegistration() = runBlocking {
        val data = identityData(username = "alice", usernameSecondary = "alice2")
        data.usernameStatus = UsernameStatus.CONFIRMED
        data.usernameSecondaryStatus = UsernameStatus.NOT_PRESENT
        givenStored(data)
        every { platformRepo.getUsername("alice2") } returns
            Resource.success(nameOwnedBy("alice2", myUserId))

        service().checkUsernameVotingStatus()

        assertEquals(UsernameStatus.CONFIRMED, data.usernameSecondaryStatus)
        coVerify(exactly = 1) { identityRepository.updateBlockchainIdentityDataIfUnchanged(data, any()) }
    }

    @Test
    fun reconcile_neverActsOnANameOwnedByAnotherIdentity() = runBlocking {
        val data = identityData()
        data.usernameStatus = UsernameStatus.NOT_PRESENT
        coEvery { identityConfig.load() } returns data
        every { platformRepo.getUsername("test12345") } returns
            Resource.success(nameOwnedBy("test12345", otherUserId))

        service().checkUsernameVotingStatus()

        assertEquals(UsernameStatus.NOT_PRESENT, data.usernameStatus)
        assertNotEquals(IdentityCreationState.DONE_AND_DISMISS, data.creationState)
        coVerify(exactly = 0) { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) }
    }

    @Test
    fun reconcile_lookupFailuresAreNeverEvidence() = runBlocking {
        // Network/platform errors must neither mutate local state nor
        // escape the sync loop.
        val data = identityData()
        data.usernameStatus = UsernameStatus.NOT_PRESENT
        coEvery { identityConfig.load() } returns data
        every { platformRepo.getUsername(any()) } throws RuntimeException("platform down")

        service().checkUsernameVotingStatus()

        assertEquals(UsernameStatus.NOT_PRESENT, data.usernameStatus)
        coVerify(exactly = 0) { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) }
    }

    @Test
    fun reconcile_leavesTheVotingStateToTheVotingChecker() = runBlocking {
        // A contested name mid-vote is NOT confirmable from a domain
        // document — checkVotingStatus owns that state.
        val data = identityData(creationState = IdentityCreationState.VOTING)
        data.usernameStatus = UsernameStatus.NOT_PRESENT
        coEvery { identityConfig.load() } returns data
        every { platformRepo.getUsername("test12345") } returns
            Resource.success(nameOwnedBy("test12345", myUserId))
        every { platformRepo.getVoteContenders("test12345") } returns
            VoteContenders(outcome = null, mapOf(), 0, 0)

        service().checkUsernameVotingStatus()

        assertEquals(UsernameStatus.NOT_PRESENT, data.usernameStatus)
        assertEquals(IdentityCreationState.VOTING, data.creationState)
        coVerify(exactly = 0) { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) }
    }

    @Test
    fun theSyncTicker_reconcilesAnInterruptedNameOnlyRetry_onEveryPass() = runBlocking {
        // discovery runs once per service lifetime once an identity exists, so a reconcile it
        // deferred (ownership unreadable) must be retried by the recurring pass
        val service = service()
        try {
            service.initSync(runFirstUpdateBlocking = false)

            coVerify(timeout = 5_000, atLeast = 1) { transparentUsernameCreation.reconcileInterruptedNameRetry() }
        } finally {
            service.stopSync()
        }
    }

    // ── a lookup that started before a name-only retry replaced the name ──

    /** The durable record: every load reads a copy of it, every whole-record write replaces it. */
    private inner class Store(initial: BlockchainIdentityData) {
        @Volatile var record: BlockchainIdentityData = initial
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val writes = java.util.concurrent.atomic.AtomicInteger()

        init {
            coEvery { identityConfig.load() } answers { copyOf(record) }
            coEvery { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) } answers {
                attempts.incrementAndGet()
                // the compare and the write are one store edit (see IdentityConditionalWriteTest)
                synchronized(this@Store) {
                    if (IdentityRecordKey.of(record) != secondArg<IdentityRecordKey>()) return@answers false
                    record = copyOf(firstArg())
                    writes.incrementAndGet()
                    true
                }
            }
        }

        /** Waits until the lookup's conditional write has run. */
        fun awaitWriteAttempt() {
            val deadline = System.currentTimeMillis() + 5_000
            while (attempts.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
        }
    }

    /** What beginNameOnlyRetry leaves on the record for a replacement [name]. */
    private fun replacementAccepted(name: String, error: String? = null) =
        identityData(creationState = IdentityCreationState.USERNAME_REGISTERING, username = name).also {
            it.creationStateErrorMessage = error
        }

    private fun votingFor(name: String) = identityData(creationState = IdentityCreationState.VOTING, username = name)

    /** Runs [checkUsernameVotingStatus] with the vote lookup paused; [whilePaused] runs during it. */
    private fun staleVoteLookup(outcome: VoteOutcome, whilePaused: () -> Unit) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        every { platformRepo.getUsername(any()) } returns Resource.success(null)
        every { platformRepo.getVoteContenders("alice") } answers {
            started.complete(Unit)
            release.await()
            VoteContenders(outcome, mapOf(), 0, 0)
        }
        val check = launch(Dispatchers.IO) { service().checkUsernameVotingStatus() }
        started.await()
        whilePaused()
        release.countDown()
        check.join()
    }

    /** The poll went to another identity: this wallet's request lost the vote. */
    private val wonByAnother = VoteOutcome.WonBy(Identifier.from(otherUserId))

    @Test
    fun aStaleLockedVoteResult_neverPutsTheOldNameBackOverAnAcceptedReplacement() {
        val store = Store(votingFor("alice"))

        staleVoteLookup(VoteOutcome.Locked) { store.record = replacementAccepted("alice3") }
        store.awaitWriteAttempt()

        assertEquals("alice3", store.record.username)
        assertEquals(IdentityCreationState.USERNAME_REGISTERING, store.record.creationState)
        assertNull(store.record.usernameRequested)
        assertEquals("the stale write is skipped", 0, store.writes.get())
    }

    @Test
    fun aStaleLostVoteResult_neverErasesTheReplacementsRecordedError() {
        val error = "name-only retry: DuplicateUniqueIndexError"
        val store = Store(votingFor("alice"))

        staleVoteLookup(wonByAnother) { store.record = replacementAccepted("alice3", error) }
        store.awaitWriteAttempt()

        assertEquals("alice3", store.record.username)
        assertEquals(error, store.record.creationStateErrorMessage)
        assertEquals(IdentityCreationState.USERNAME_REGISTERING, store.record.creationState)
        assertEquals(0, store.writes.get())
    }

    @Test
    fun aVoteResultForTheUnchangedRecord_isStillWritten() {
        val store = Store(votingFor("alice"))

        staleVoteLookup(VoteOutcome.Locked) { }
        store.awaitWriteAttempt()

        assertEquals(UsernameRequestStatus.LOCKED, store.record.usernameRequested)
        assertEquals(1, store.writes.get())
    }

    @Test
    fun aPollWonByAnotherIdentity_isALostVote_notAnApproval() {
        val store = Store(votingFor("alice"))

        staleVoteLookup(wonByAnother) { }
        store.awaitWriteAttempt()

        // Only the identity the poll went to has won it.
        assertEquals(UsernameRequestStatus.LOST_VOTE, store.record.usernameRequested)
        assertEquals(1, store.writes.get())
    }

    @Test
    fun aPollThatEndedWithoutAWinner_isALostVote_notStillVoting() {
        val store = Store(votingFor("alice"))

        staleVoteLookup(VoteOutcome.NoWinner) { }
        store.awaitWriteAttempt()

        // The poll is over and this request did not get the name. Left as VOTING, the request
        // would wait on a finished poll for good; restore records the same outcome as lost.
        assertEquals(UsernameRequestStatus.LOST_VOTE, store.record.usernameRequested)
        assertEquals(1, store.writes.get())
    }

    @Test
    fun aWonVoteWithItsDomainDocument_writesApprovedAndDoneOnce_thenUpdatesTheProfile() = runBlocking {
        // the result and the completion are one conditional write: as two writes against the
        // same loaded key, whichever landed second was refused, and the profile update with it
        val store = Store(votingFor("alice"))
        val identity = mockk<org.dashj.platform.dpp.identity.Identity> {
            every { id } returns org.dashj.platform.dpp.identifier.Identifier.from(myUserId)
        }
        coEvery { identityConfig.load() } answers { copyOf(store.record).also { it.identity = identity } }
        // The first write is slow to land: a second write racing it (the old split result and
        // completion writes) lands first, and the first is then refused.
        val secondAttempt = java.util.concurrent.CountDownLatch(1)
        val attemptNo = java.util.concurrent.atomic.AtomicInteger()
        coEvery { identityRepository.updateBlockchainIdentityDataIfUnchanged(any(), any()) } answers {
            store.attempts.incrementAndGet()
            if (attemptNo.incrementAndGet() == 1) {
                secondAttempt.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } else {
                secondAttempt.countDown()
            }
            synchronized(store) {
                if (IdentityRecordKey.of(store.record) != secondArg<IdentityRecordKey>()) return@answers false
                store.record = copyOf(firstArg())
                store.writes.incrementAndGet()
                true
            }
        }
        every { platformRepo.getUsername("alice") } returns Resource.success(nameOwnedBy("alice", myUserId))
        every { platformRepo.getVoteContenders("alice") } returns
            VoteContenders(VoteOutcome.WonBy(Identifier.from(myUserId)), mapOf(), 0, 0)
        coEvery { identityRepository.getLocalUserProfile() } returns DashPayProfile(myUserId, "alice2instant")

        service().checkUsernameVotingStatus()
        store.awaitWriteAttempt()
        coVerify(timeout = 5_000) { dashPayProfileDao.insert(match { it.username == "alice" }) }

        assertEquals(UsernameRequestStatus.APPROVED, store.record.usernameRequested)
        assertEquals(IdentityCreationState.DONE, store.record.creationState)
        // (the registration reconcile that follows may write the DONE record once more)
        assertEquals("no write refused", store.attempts.get(), store.writes.get())
    }

    @Test
    fun aStaleReconcile_neverPutsTheOldNameBackOverAnAcceptedReplacement() = runBlocking {
        val stale = identityData(username = "alice").also { it.usernameStatus = UsernameStatus.NOT_PRESENT }
        val store = Store(stale)
        val started = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        every { platformRepo.getUsername("alice") } answers {
            started.complete(Unit)
            release.await()
            Resource.success(nameOwnedBy("alice", myUserId))
        }
        val check = launch(Dispatchers.IO) { service().checkUsernameVotingStatus() }
        started.await()
        store.record = replacementAccepted("alice3")
        release.countDown()
        check.join()

        assertEquals("alice3", store.record.username)
        assertEquals(IdentityCreationState.USERNAME_REGISTERING, store.record.creationState)
        assertEquals(0, store.writes.get())
    }

    private fun recordedVotes(vararg names: String) = mockk<UsernameVoteDao>(relaxed = true) {
        coEvery { getAllVotes() } returns names.map { UsernameVote(it, myUserId, UsernameVote.APPROVE) }
    }

    @Test
    fun anUnreadableVoteState_doesNotPruneTheVotesRecordedForThatPoll() = runBlocking {
        // "alice" is still an open poll, but its vote state cannot be read this pass. "bob" is no
        // longer among the open polls at all.
        coEvery { platformRepo.openVotePollsOrThrow() } returns OpenVotePolls(listOf("alice"), complete = true)
        every { platformRepo.getVoteContendersOrNull("alice") } returns null
        val votes = recordedVotes("alice", "bob")

        service(usernameVoteDao = votes).updateUsernameRequestsWithVotes()

        // Unknown is not "the poll is over": the votes cast for alice stay.
        coVerify(exactly = 0) { votes.remove("alice") }
        // A poll that has really gone from the list is still pruned.
        coVerify(exactly = 1) { votes.remove("bob") }
    }

    @Test
    fun storedRequests_areCheckedOncePerName_andNotAtAllForAPollThatCouldNotBeRead() = runBlocking {
        // "alice" is a current poll whose vote state cannot be read; "carol" is no longer a
        // current poll. Each has several stored requests.
        coEvery { platformRepo.openVotePollsOrThrow() } returns OpenVotePolls(listOf("alice"), complete = true)
        fun request(name: String, contender: Int) = UsernameRequest(
            requestId = "$name-$contender",
            username = name,
            normalizedLabel = name,
            createdAt = 1L,
            identity = "identity-$contender",
            link = null,
            votes = 0,
            lockVotes = 0,
            isApproved = false
        )
        val requests = mockk<UsernameRequestDao>(relaxed = true) {
            coEvery { getAll() } returns listOf(
                request("alice", 1),
                request("alice", 2),
                request("alice", 3),
                request("carol", 1),
                request("carol", 2)
            )
        }
        every { platformRepo.getVoteContendersOrNull("alice") } returns null
        every { platformRepo.getVoteContenders("carol") } returns
            VoteContenders(wonByAnother, emptyMap(), 0, 0)

        service(usernameRequestDao = requests).updateUsernameRequestsWithVotes()

        // The unreadable poll was asked once, in the pass over the current polls, and not again
        // for each of its stored requests.
        verify(exactly = 1) { platformRepo.getVoteContendersOrNull("alice") }
        verify(exactly = 0) { platformRepo.getVoteContenders("alice") }
        coVerify(exactly = 0) { requests.remove(match { it.startsWith("alice-") }) }
        // A name with several stored requests is read once, and all of them go when it finished.
        verify(exactly = 1) { platformRepo.getVoteContenders("carol") }
        coVerify(exactly = 1) { requests.remove("carol-1") }
        coVerify(exactly = 1) { requests.remove("carol-2") }
    }

    /** One open poll, "alice", and a vote this wallet recorded for it. */
    private fun openPollForAlice(): UsernameVoteDao {
        coEvery { platformRepo.openVotePollsOrThrow() } returns OpenVotePolls(listOf("alice"), complete = true)
        return recordedVotes("alice")
    }

    private fun contenderFor(label: String?): Map<Identifier, VoteContender> {
        val id = Identifier.from(ByteArray(32) { 9 })
        return mapOf(id to VoteContender(id, votes = 1, label = label, createdAt = label?.let { 1_000L }))
    }

    @Test
    fun aVerificationLinkThatCannotBeRead_doesNotPruneTheVotesRecordedForThatPoll() = runBlocking {
        val votes = openPollForAlice()
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenderFor("alice"), 0, 0)
        val verifyQueries = mockk<SdkIdentityVerifyQueries> {
            coEvery { getVerificationUrl(any(), any()) } throws IllegalStateException("link lookup failed")
        }

        service(votes, sdkIdentityVerifyQueries = verifyQueries).updateUsernameRequestsWithVotes()

        // The poll is listed as open, so a failed read further down does not make it over.
        coVerify(exactly = 0) { votes.remove("alice") }
    }

    @Test
    fun anOpenPollWithAContenderThatHasNoRequest_keepsItsStoredRequestAndVotes() = runBlocking {
        val votes = openPollForAlice()
        val requests = mockk<UsernameRequestDao>(relaxed = true)
        // No winner, and a contender without a request document: not a finished poll.
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenderFor(null), 0, 0)

        service(votes, requests).updateUsernameRequestsWithVotes()

        coVerify(exactly = 0) { requests.remove(any()) }
        coVerify(exactly = 0) { votes.remove("alice") }
    }

    @Test
    fun anUnreadableListOfOpenPolls_prunesNothing() = runBlocking {
        // The list itself could not be read. Taking that for "no poll is open" would prune every
        // recorded vote.
        coEvery { platformRepo.openVotePollsOrThrow() } throws
            IllegalStateException("Open vote polls unavailable")
        val votes = recordedVotes("alice", "bob")

        service(usernameVoteDao = votes).updateUsernameRequestsWithVotes()

        coVerify(exactly = 0) { votes.remove(any()) }
    }

    @Test
    fun anIncompleteListOfOpenPolls_refreshesTheNamesItHas_andPrunesNoVotes() = runBlocking {
        // Platform could list "alice" but not every open poll. "bob" is missing from the list,
        // which does not make his poll over.
        coEvery { platformRepo.openVotePollsOrThrow() } returns OpenVotePolls(listOf("alice"), complete = false)
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenderFor("alice"), 0, 0)
        val votes = recordedVotes("alice", "bob")
        val requests = mockk<UsernameRequestDao>(relaxed = true)
        val verifyQueries = mockk<SdkIdentityVerifyQueries> {
            coEvery { getVerificationUrl(any(), any()) } returns Optional.empty()
        }

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()

        // The poll that was listed is refreshed as usual.
        coVerify(exactly = 1) {
            requests.storePoll(linkKnown = match { it.single().normalizedLabel == "alice" }, linkUnknown = emptyList())
        }
        // Nothing is pruned on a list that may be missing polls.
        coVerify(exactly = 0) { votes.remove(any()) }
    }

    /** "alice" is open with one contender, and that contender's verification link cannot be read. */
    private fun aliceWithAnUnreadableLink(): Pair<String, SdkIdentityVerifyQueries> {
        val contenders = contenderFor("alice")
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenders, 0, 0)
        every { platformRepo.getVoteContenders("alice") } returns
            VoteContenders(outcome = null, contenders, 0, 0)
        // Unknown: the read could not be answered. It is not "this contender has no link".
        val verifyQueries = mockk<SdkIdentityVerifyQueries> {
            coEvery { getVerificationUrl(any(), any()) } returns null
        }
        return UsernameRequest.getRequestId(contenders.keys.single().toString(), "alice") to verifyQueries
    }

    @Test
    fun aVerificationLinkThatIsUnknown_refreshesTheStoredRequestWithoutWritingALink() = runBlocking {
        val votes = openPollForAlice()
        val (requestId, verifyQueries) = aliceWithAnUnreadableLink()
        val requests = mockk<UsernameRequestDao>(relaxed = true)

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()

        // The request is handed over as one whose link is unknown, which the DAO refreshes with
        // the statement that leaves the link column alone. A whole-row write would carry a link
        // read earlier, or none, over whatever is stored by then.
        coVerify(exactly = 1) {
            requests.storePoll(linkKnown = emptyList(), linkUnknown = match { it.single().isAliceRefresh(requestId) })
        }
        coVerify(exactly = 0) { requests.insert(any()) }
    }

    /** The refreshed values of the one contender [contenderFor] makes, whatever link the row carries. */
    private fun UsernameRequest.isAliceRefresh(id: String) =
        requestId == id && username == "alice" && createdAt == 1_000L && votes == 1 && lockVotes == 0 && !isApproved

    @Test
    fun aVerificationLinkThatIsUnknown_forAContenderNotStoredYet_storesNothing() = runBlocking {
        val votes = openPollForAlice()
        val (_, verifyQueries) = aliceWithAnUnreadableLink()
        // No row yet: the DAO refuses the poll.
        val requests = mockk<UsernameRequestDao>(relaxed = true) {
            coEvery { storePoll(any(), any()) } returns false
        }

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()

        // A row written now would say "no link" for a contender whose link is only unknown: it is
        // never handed over as a request to store whole, and nothing is written around the DAO.
        coVerify(exactly = 1) { requests.storePoll(linkKnown = emptyList(), linkUnknown = match { it.size == 1 }) }
        coVerify(exactly = 0) { requests.insert(any()) }
        // The poll is still open, so nothing recorded for it is dropped either.
        coVerify(exactly = 0) { votes.remove("alice") }
    }

    @Test
    fun theSingleNameRefresh_treatsAnUnknownVerificationLinkTheSameWay() = runBlocking {
        val (requestId, verifyQueries) = aliceWithAnUnreadableLink()
        val requests = mockk<UsernameRequestDao>(relaxed = true) {
            coEvery { storePoll(any(), any()) } returns false
        }

        service(usernameRequestDao = requests, sdkIdentityVerifyQueries = verifyQueries)
            .updateUsernameRequestWithVotes("alice")

        coVerify(exactly = 1) {
            requests.storePoll(linkKnown = emptyList(), linkUnknown = match { it.single().isAliceRefresh(requestId) })
        }
        coVerify(exactly = 0) { requests.insert(any()) }
    }

    /**
     * "alice" is open with two contenders. The first one's verification link cannot be read; the
     * second one has none. Returns the two request ids, in that order.
     */
    private fun aliceWithTwoContenders_theFirstLinkUnreadable(): Triple<String, String, SdkIdentityVerifyQueries> {
        val first = Identifier.from(ByteArray(32) { 9 })
        val second = Identifier.from(ByteArray(32) { 8 })
        val contenders = linkedMapOf(
            first to VoteContender(first, votes = 1, label = "alice", createdAt = 1_000L),
            second to VoteContender(second, votes = 2, label = "alice", createdAt = 2_000L)
        )
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenders, 0, 0)
        every { platformRepo.getVoteContenders("alice") } returns
            VoteContenders(outcome = null, contenders, 0, 0)
        val verifyQueries = mockk<SdkIdentityVerifyQueries> {
            coEvery { getVerificationUrl(first, any()) } returns null
            coEvery { getVerificationUrl(second, any()) } returns Optional.empty()
        }
        return Triple(
            UsernameRequest.getRequestId(first.toString(), "alice"),
            UsernameRequest.getRequestId(second.toString(), "alice"),
            verifyQueries
        )
    }

    @Test
    fun aPollWithAnUnknownLinkForAContenderNotStoredYet_isNotStoredInPart() = runBlocking {
        val votes = openPollForAlice()
        val (firstId, secondId, verifyQueries) = aliceWithTwoContenders_theFirstLinkUnreadable()
        val requests = mockk<UsernameRequestDao>(relaxed = true) {
            coEvery { storePoll(any(), any()) } returns false
        }

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()
        service(usernameRequestDao = requests, sdkIdentityVerifyQueries = verifyQueries)
            .updateUsernameRequestWithVotes("alice")

        // Storing only the second contender would make it the first request of the poll, the one
        // Quick Vote picks, and a name with one stored request is not listed as contested. So
        // both refreshes hand the poll over in one piece, for the DAO to store whole or refuse
        // (UsernameRequestDaoTest), and write nothing around it.
        coVerify(exactly = 2) {
            requests.storePoll(
                linkKnown = match { it.single().requestId == secondId },
                linkUnknown = match { it.single().requestId == firstId }
            )
        }
        coVerify(exactly = 0) { requests.insert(any()) }
        coVerify(exactly = 0) { requests.updateKeepingLink(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { requests.remove(any()) }
        coVerify(exactly = 0) { votes.remove("alice") }
    }

    @Test
    fun aPollWithAnUnknownLinkForAStoredContender_isStoredWhole() = runBlocking {
        val votes = openPollForAlice()
        val (firstId, secondId, verifyQueries) = aliceWithTwoContenders_theFirstLinkUnreadable()
        val requests = mockk<UsernameRequestDao>(relaxed = true) {
            coEvery { storePoll(any(), any()) } returns true
        }

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()

        // The first contender keeps whatever link is stored; the second is replaced with its answer.
        coVerify(exactly = 1) {
            requests.storePoll(
                linkKnown = match { it.single().run { requestId == secondId && link == null } },
                linkUnknown = match { it.single().isAliceRefresh(firstId) }
            )
        }
    }

    @Test
    fun aVerificationLinkTheSdkReportsAbsent_clearsTheStoredLink() = runBlocking {
        val votes = openPollForAlice()
        val contenders = contenderFor("alice")
        val requestId = UsernameRequest.getRequestId(contenders.keys.single().toString(), "alice")
        every { platformRepo.getVoteContendersOrNull("alice") } returns
            VoteContenders(outcome = null, contenders, 0, 0)
        val requests = mockk<UsernameRequestDao>(relaxed = true)
        val verifyQueries = mockk<SdkIdentityVerifyQueries> {
            coEvery { getVerificationUrl(any(), any()) } returns Optional.empty()
        }

        service(votes, requests, verifyQueries).updateUsernameRequestsWithVotes()

        // A definite "no link" is taken as such: the row is replaced whole.
        coVerify(exactly = 1) {
            requests.storePoll(
                linkKnown = match { it.single().run { this.requestId == requestId && link == null } },
                linkUnknown = emptyList()
            )
        }
    }
}
