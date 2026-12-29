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

package de.schildbach.wallet.service.platform.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the top-up recovery drain (#1520 item 3 / MO-998):
 * the pass resumes exactly the resumable top-up locks, contains per-lock
 * failures, treats already-consumed as terminal, and the checkTopUps
 * trigger predicate never boots the SDK. No native calls; the recovery
 * surface is faked via [SdkTopUpRecoverySource].
 */
class SdkTopUpRecoveryServiceTest {

    private val walletId = "cd".repeat(32)
    private val identityId = ByteArray(32) { 7 }
    private val newBalance = 42_000_000_000L

    private class FakeSource(
        var boundWalletId: () -> String? = { null },
        var recoveryLocks: () -> List<TrackedAssetLock> = { emptyList() },
        var onResume: (TrackedAssetLock) -> Long = { 0L }
    ) : SdkTopUpRecoverySource {
        var boundCalls = 0
        var resumeCalls = 0
        var lastIdentityId: ByteArray? = null
        val resumedLocks = mutableListOf<TrackedAssetLock>()

        override suspend fun boundWalletIdOrNull(): String? {
            boundCalls++
            return boundWalletId()
        }

        override suspend fun trackedRecoveryLocks(walletIdHex: String): List<TrackedAssetLock> =
            recoveryLocks()

        override suspend fun resumeTopUp(
            walletIdHex: String,
            identityId: ByteArray,
            lock: TrackedAssetLock
        ): Long {
            resumeCalls++
            lastIdentityId = identityId
            resumedLocks += lock
            return onResume(lock)
        }

        var recordedResumeCalls = 0
        val recordedLocks = mutableListOf<TrackedAssetLock>()

        override suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock): Long {
            recordedResumeCalls++
            recordedLocks += lock
            return onResume(lock)
        }
    }

    private fun lock(
        fundingType: TrackedAssetLock.FundingType,
        firstByte: Byte = 1,
        status: TrackedAssetLock.Status = TrackedAssetLock.Status.BROADCAST,
        recipient: ByteArray? = null,
        unassigned: Boolean = false
    ) = TrackedAssetLock(
        outpointTxid = ByteArray(32) { if (it == 0) firstByte else 0 },
        outpointVout = 0,
        fundingType = fundingType,
        status = status,
        registrationIndex = 0,
        instantLockPresent = false,
        chainLockHeight = 0,
        identityRecipient = recipient,
        identityRecipientUnassigned = unassigned
    )

    private val externalId = ByteArray(32) { 9 }

    private fun service(
        source: FakeSource,
        identity: suspend () -> ByteArray? = { identityId },
        sdkStarted: Boolean = true
    ) = SdkTopUpRecoveryService(
        source = source,
        identityIdBytes = identity,
        sdkIsStarted = { sdkStarted }
    )

    // ── drainPendingTopUps ────────────────────────────────────────────────

    @Test
    fun drain_waitsForAnExcludingSection_andRunsAfterIt() = runBlocking {
        // #1710 review: an External Send's resume-or-build runs with no drain pass under way.
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, recipient = externalId)) }
        )
        val service = service(source)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val section = async {
            service.excludingDrain {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val drain = async { service.drainPendingTopUps() }
        repeat(5) { yield() }
        // It resumes nothing while the section runs.
        assertEquals(0, source.recordedResumeCalls)
        release.complete(Unit)
        section.await()
        assertEquals(1, drain.await().resumed)
        assertEquals(1, source.recordedResumeCalls)
    }

    @Test
    fun drain_startedBeforeTheTopUpsLockExists_seesAndResumesThatLock() = runBlocking {
        // #1710 fifth review: an External Send schedules the drain before its lock is built. The
        // drain read its (empty) list without waiting, finished, and nothing was scheduled again.
        val locks = mutableListOf<TrackedAssetLock>()
        val source = FakeSource(boundWalletId = { walletId }, recoveryLocks = { locks.toList() })
        val service = service(source)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val section = async {
            service.excludingDrain {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val drain = async { service.drainPendingTopUps() }
        repeat(5) { yield() }
        assertEquals("the drain reached the section", 1, source.boundCalls)
        val built = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, recipient = externalId)
        locks += built
        release.complete(Unit)
        section.await()
        val report = drain.await()
        assertEquals(1, report.pending)
        assertEquals(1, report.resumed)
        assertEquals(listOf(built), source.recordedLocks)
    }

    @Test
    fun drain_releasesTheLockBetweenResumes_soATopUpWaitsBehindOneResumeAtMost() = runBlocking {
        // #1710 fourth review: the drain held the lock for its whole pass, so a top-up waited
        // behind every pending resume. It now takes it per resume.
        val order = mutableListOf<String>()
        val firstResumeEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 1, recipient = externalId)
        val second = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 2, recipient = externalId)
        val source = object : SdkTopUpRecoverySource {
            override suspend fun boundWalletIdOrNull(): String? = walletId
            override suspend fun trackedRecoveryLocks(walletIdHex: String) = listOf(first, second)
            override suspend fun resumeTopUp(walletIdHex: String, identityId: ByteArray, lock: TrackedAssetLock) = 0L
            override suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock): Long {
                if (lock === first) {
                    firstResumeEntered.complete(Unit)
                    releaseFirst.await()
                }
                order += "resume ${lock.outpointTxid[0]}"
                return 0L
            }
        }
        val service = SdkTopUpRecoveryService(source = source, identityIdBytes = { null }, sdkIsStarted = { true })
        val drain = async { service.drainPendingTopUps() }
        firstResumeEntered.await()
        val topUp = async { service.excludingDrain { order += "top-up" } }
        repeat(5) { yield() }
        releaseFirst.complete(Unit)
        topUp.await()
        assertEquals(2, drain.await().resumed)
        assertEquals(listOf("resume 1", "top-up", "resume 2"), order)
    }

    @Test
    fun drain_unboundWallet_isNothingToDo() {
        val source = FakeSource(boundWalletId = { null })
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport.NOTHING_TO_DO, report)
        assertFalse(report.retryNeeded)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun drain_bindLookupFailure_isSurfaceUnavailable_retryNeeded() {
        val source = FakeSource(boundWalletId = { throw IllegalStateException("bootstrap failed") })
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertTrue(report.surfaceUnavailable)
        assertTrue(report.retryNeeded)
    }

    @Test
    fun drain_emptySurface_isNothingToDo() {
        val source = FakeSource(boundWalletId = { walletId }, recoveryLocks = { emptyList() })
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport.NOTHING_TO_DO, report)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun drain_listFailure_isSurfaceUnavailable_noResumeCalls() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { throw IllegalStateException("FFI unavailable") }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertTrue(report.surfaceUnavailable)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun drain_skipsRegistrationLocks_resumesBothTopUpTypes() {
        val registration = lock(TrackedAssetLock.FundingType.IDENTITY_REGISTRATION, firstByte = 1)
        val bound = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 2)
        val unbound = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 3, recipient = externalId)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(registration, bound, unbound) },
            onResume = { newBalance }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 2, resumed = 2, alreadyConsumed = 0, failed = 0), report)
        assertFalse(report.retryNeeded)
        assertEquals(listOf(bound), source.resumedLocks)
        assertEquals(listOf(unbound), source.recordedLocks)
        assertTrue(identityId.contentEquals(checkNotNull(source.lastIdentityId)))
    }

    @Test
    fun drain_alreadyConsumed_isTerminal_notRetryable() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) },
            onResume = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("already consumed") }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 1, failed = 0), report)
        assertFalse(report.retryNeeded)
    }

    @Test
    fun drain_platformAlreadyUsedMessage_isTerminal_notRetryable() {
        // Platform's own rejection is NOT the SDK's typed error: it arrives as
        // a Generic protocol error reading "output N already completely used"
        // (observed live). Treating it as retryable made WorkManager back off
        // forever on a lock whose credits had already landed.
        val wrapped = RuntimeException(
            "SDK error",
            DashSdkError.PlatformWallet.Generic(
                99,
                "SDK error: Protocol error: Asset lock transaction " +
                    "8012039dc8500f0899171365986cdfd5982dc2967843236c0e8467ca566945ef " +
                    "output 0 already completely used"
            )
        )
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) },
            onResume = { throw wrapped }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 1, failed = 0), report)
        assertFalse(report.retryNeeded)
    }

    @Test
    fun drain_unconfirmedOutcome_quotingAlreadyUsed_isRetried_notTerminal() {
        // dashpay/platform#5556: an unconfirmed submission embeds its unproven diagnostic.
        val unconfirmed = DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed(
            "state transition outcome is unconfirmed: output 0 already completely used"
        )
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) },
            onResume = { throw unconfirmed }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 0, failed = 1), report)
        assertTrue(report.retryNeeded)
    }

    @Test
    fun drain_oneFailure_doesNotStopTheRest_andRequestsRetry() {
        val failing = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 2)
        val fine = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 3)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(failing, fine) },
            onResume = { l ->
                if (l === failing) throw DashSdkError.NetworkError("proof fetch timed out")
                newBalance
            }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 2, resumed = 1, alreadyConsumed = 0, failed = 1), report)
        assertTrue(report.retryNeeded)
        assertEquals(2, source.resumeCalls)
    }

    @Test
    fun drain_locksButNoIdentity_countsAllFailed_noResumeCalls() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) }
        )
        val report = runBlocking { service(source, identity = { null }).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 0, failed = 1), report)
        assertTrue(report.retryNeeded)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun drain_identityLookupThrow_countsAllFailed_noResumeCalls() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) }
        )
        val report = runBlocking {
            service(source, identity = { throw IllegalStateException("db closed") }).drainPendingTopUps()
        }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 0, failed = 1), report)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun drain_aLockRecordingItsRecipient_isResumedToThatRecipient_neverToTheOwnIdentity() {
        // An External Send Core top-up of someone else's identity (platform#5931).
        val external = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 2, recipient = externalId)
        val own = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 3)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(external, own) },
            onResume = { newBalance }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 2, resumed = 2, alreadyConsumed = 0, failed = 0), report)
        assertEquals(listOf(external), source.recordedLocks)
        assertEquals(listOf(own), source.resumedLocks)
    }

    @Test
    fun drain_recordedRecipientLocks_needNoOwnIdentity() {
        val external = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 2, recipient = externalId)
        val own = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 3)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(external, own) },
            onResume = { newBalance }
        )
        var identityReads = 0
        val report = runBlocking {
            service(source, identity = { identityReads++; null }).drainPendingTopUps()
        }
        // The external lock is resumed; only the one that needs the own identity fails (retried).
        assertEquals(TopUpDrainReport(pending = 2, resumed = 1, alreadyConsumed = 0, failed = 1), report)
        assertTrue(report.retryNeeded)
        assertEquals(listOf(external), source.recordedLocks)
        assertEquals(0, source.resumeCalls)

        // Only recorded-recipient locks: the own identity is not even read.
        source.recoveryLocks = { listOf(external) }
        identityReads = 0
        val onlyExternal = runBlocking { service(source, identity = { identityReads++; null }).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 1, alreadyConsumed = 0, failed = 0), onlyExternal)
        assertEquals(0, identityReads)
    }

    @Test
    fun drain_recordedRecipientLock_alreadyConsumed_isTerminal() {
        val external = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, recipient = externalId)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(external) },
            onResume = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("already consumed") }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 1, failed = 0), report)
        assertEquals(1, source.recordedResumeCalls)
    }

    @Test
    fun drain_unboundLockRecordingNoRecipient_isSkipped_neverResumedToTheOwnIdentity_notRetried() {
        // Rebuilt by a restore's scan: it may be an External Send top-up of someone else's identity.
        val unassigned = lock(
            TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND,
            firstByte = 2,
            status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN,
            unassigned = true
        )
        val noFlag = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 3)
        val bound = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, firstByte = 4)
        val external = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 5, recipient = externalId)
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(unassigned, noFlag, bound, external) },
            onResume = { newBalance }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(
            TopUpDrainReport(pending = 4, resumed = 2, alreadyConsumed = 0, failed = 0, awaitingRecipient = 2),
            report
        )
        assertFalse(report.retryNeeded)
        // The bound lock still resumes into the own identity, the recorded one to its recipient.
        assertEquals(listOf(bound), source.resumedLocks)
        assertEquals(listOf(external), source.recordedLocks)
    }

    @Test
    fun drain_onlyLocksAwaitingARecipient_readNoIdentity_andNeedNoRetry() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, unassigned = true)) }
        )
        var identityReads = 0
        val report = runBlocking { service(source, identity = { identityReads++; null }).drainPendingTopUps() }
        assertEquals(
            TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 0, failed = 0, awaitingRecipient = 1),
            report
        )
        assertFalse(report.retryNeeded)
        assertEquals(0, identityReads)
        assertEquals(0, source.resumeCalls + source.recordedResumeCalls)
    }

    @Test
    fun drain_recipientUnknownFromTheSdk_waitsForARecipient_notRetried() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) },
            onResume = { throw DashSdkError.PlatformWallet.AssetLockRecipientUnknown("records no identity") }
        )
        val report = runBlocking { service(source).drainPendingTopUps() }
        assertEquals(
            TopUpDrainReport(pending = 1, resumed = 0, alreadyConsumed = 0, failed = 0, awaitingRecipient = 1),
            report
        )
        assertFalse(report.retryNeeded)
    }

    @Test
    fun lockPredicates_matchOnlyAnUnboundLockRecordingTheIdentity() {
        val external = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, recipient = externalId)
        assertTrue(external.recordsExternalTopUpTo(externalId))
        assertFalse(external.recordsExternalTopUpTo(identityId))
        assertTrue(external.hasRecordedTopUpRecipient())
        val unrecorded = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND)
        assertFalse(unrecorded.recordsExternalTopUpTo(externalId))
        assertFalse(unrecorded.hasRecordedTopUpRecipient())
        val bound = lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)
        assertFalse(bound.hasRecordedTopUpRecipient())
        assertTrue(unrecorded.awaitsTopUpRecipient())
        assertTrue(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, unassigned = true).awaitsTopUpRecipient())
        assertFalse(external.awaitsTopUpRecipient())
        assertFalse(bound.awaitsTopUpRecipient())
    }

    // ── hasPendingTopUpLocks ─────────────────────────────────────────────

    @Test
    fun hasPending_trueOnlyForTopUpTypes() {
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_REGISTRATION)) }
        )
        assertFalse(runBlocking { service(source).hasPendingTopUpLocks() })
        source.recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, recipient = externalId)) }
        assertTrue(runBlocking { service(source).hasPendingTopUpLocks() })
        source.recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) }
        assertTrue(runBlocking { service(source).hasPendingTopUpLocks() })
    }

    @Test
    fun hasPending_falseWhenOnlyLocksAwaitingARecipient() {
        // Otherwise every sync sweep would enqueue a drain that cannot advance them.
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = {
                listOf(
                    lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 2, unassigned = true),
                    lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND, firstByte = 3)
                )
            }
        )
        assertFalse(runBlocking { service(source).hasPendingTopUpLocks() })
    }

    @Test
    fun hasPending_containedOnFailure_andFalseWhenUnbound() {
        val throwing = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { throw IllegalStateException("FFI unavailable") }
        )
        assertFalse(runBlocking { service(throwing).hasPendingTopUpLocks() })
        val unbound = FakeSource(boundWalletId = { null })
        assertFalse(runBlocking { service(unbound).hasPendingTopUpLocks() })
    }

    @Test
    fun hasPending_neverBootsTheSdk_whenNotStarted() {
        // The periodic-sync trigger must be a no-boot probe: SDK down ->
        // false WITHOUT touching the source (which would ensureStarted()).
        val source = FakeSource(
            boundWalletId = { walletId },
            recoveryLocks = { listOf(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP)) }
        )
        assertFalse(runBlocking { service(source, sdkStarted = false).hasPendingTopUpLocks() })
        assertEquals(0, source.boundCalls)
    }
}
