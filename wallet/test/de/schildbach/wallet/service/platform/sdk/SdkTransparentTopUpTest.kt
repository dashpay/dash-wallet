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

import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

/**
 * Host-JVM tests for the transparent top-up pipeline's already-consumed
 * resume handling — the double-purchase regression (#1536 follow-up):
 *
 * - a WORKER RERUN (newUserIntent = false) whose resume is rejected
 *   "already completely used" found this purchase's OWN consumed lock —
 *   the credits landed on the earlier attempt, so the rerun must terminate
 *   as SUCCESS and never fresh-build a second full-amount asset lock;
 * - a NEW user intent (newUserIntent = true) hitting the same rejection
 *   found a STALE lock from an EARLIER purchase — the fresh build must
 *   still proceed (once), or every future purchase would fail forever.
 *
 * No native calls; the SDK surface is faked via [TransparentTopUpSource].
 */
class SdkTransparentTopUpTest {

    private val walletId = "ab".repeat(32)
    private val identityBase58 = "testIdentityBase58"
    private val identityId = ByteArray(32) { 7 }
    private val registrationIndex = 3
    private val amountDuffs = 100_000L

    private class FakeSource(
        var unresolvedLock: () -> TrackedAssetLock? = { null },
        var onResume: (TrackedAssetLock) -> Long? = { null },
        var onTopUpFromCore: () -> Long? = { null },
        var builtLockTxid: () -> String? = { null },
        private val identityId: ByteArray,
        private val registrationIndex: Int,
        private val walletId: String
    ) : TransparentTopUpSource {
        var resumeCalls = 0
        var topUpFromCoreCalls = 0
        var lockQueryCalls = 0

        var boundWallet: () -> String? = { walletId }
        var managedRef: () -> ManagedIdentityRef? = { ManagedIdentityRef(identityId, registrationIndex) }
        var lastLockQueryIndex: Int? = null

        override suspend fun boundWalletIdOrNull(): String? = boundWallet()

        override suspend fun resolveManagedIdentity(
            walletIdHex: String,
            identityIdBase58: String
        ): ManagedIdentityRef? = managedRef()

        override suspend fun unresolvedTopUpAssetLock(
            walletIdHex: String,
            registrationIndex: Int,
            identityId: ByteArray
        ): TrackedAssetLock? {
            lockQueryCalls++
            lastLockQueryIndex = registrationIndex
            return unresolvedLock()
        }

        var lastTxidQueryIdentity: ByteArray? = null

        override suspend fun topUpAssetLockTxidDisplayHex(
            walletIdHex: String,
            registrationIndex: Int,
            identityId: ByteArray
        ): String? {
            lastTxidQueryIdentity = identityId
            return builtLockTxid()
        }

        override suspend fun topUpFromCore(
            walletIdHex: String,
            identityId: ByteArray,
            amountDuffs: Long,
            accountIndex: Int
        ): Long? {
            topUpFromCoreCalls++
            return onTopUpFromCore()
        }

        override suspend fun resumeTopUpFromAssetLock(
            walletIdHex: String,
            identityId: ByteArray,
            lock: TrackedAssetLock
        ): Long? {
            resumeCalls++
            return onResume(lock)
        }
    }

    private fun trackedLock(firstByte: Byte = 1) = TrackedAssetLock(
        outpointTxid = ByteArray(32) { if (it == 0) firstByte else 0 },
        outpointVout = 0,
        fundingType = TrackedAssetLock.FundingType.IDENTITY_TOP_UP,
        status = TrackedAssetLock.Status.BROADCAST,
        registrationIndex = registrationIndex,
        instantLockPresent = false,
        chainLockHeight = 0
    )

    private fun fakeSource() = FakeSource(
        identityId = identityId,
        registrationIndex = registrationIndex,
        walletId = walletId
    )

    /** The wording Platform's consumed-lock rejection arrives with (observed live 2026-08-04). */
    private fun alreadyConsumedFailure() =
        RuntimeException("Generic protocol error: output 0 already completely used")

    // ── worker rerun: no second build ─────────────────────────────────────

    @Test
    fun rerun_resumeRejectedAsConsumed_terminatesSuccess_neverFreshBuilds() {
        val source = fakeSource()
        val lock = trackedLock()
        source.unresolvedLock = { lock }
        source.onResume = { throw alreadyConsumedFailure() }

        val recorded = mutableListOf<Pair<String, String>>()
        val topUp = SdkTransparentTopUp(
            source = source,
            cutoverCommitted = { true },
            recordTopUp = { txHex, toUserId -> recorded += txHex to toUserId },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )

        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, amountDuffs, newUserIntent = false)
        }

        // Terminal SUCCESS — the credits provably landed on the earlier attempt.
        assertTrue("expected Broadcast, got $result", result is SdkWriteResult.Broadcast)
        assertEquals(
            SdkTransparentTopUp.BALANCE_ALREADY_CREDITED,
            (result as SdkWriteResult.Broadcast).value
        )
        // The one funds-safety property this test exists for: the rerun must
        // NEVER build (and broadcast) a second full-amount asset lock.
        assertEquals(0, source.topUpFromCoreCalls)
        assertEquals(1, source.resumeCalls)
        // The completed purchase is labelled a Topup (the attempt that
        // actually credited died before recording it).
        assertEquals(1, recorded.size)
        assertEquals(displayHexOf(lock.outpointTxid), recorded[0].first)
        assertEquals(identityBase58, recorded[0].second)
    }

    @Test
    fun rerun_resumeSucceeds_isPlainBroadcast() {
        val source = fakeSource()
        source.unresolvedLock = { trackedLock() }
        source.onResume = { 42_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, amountDuffs, newUserIntent = false)
        }

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(42_000L, (result as SdkWriteResult.Broadcast).value)
        assertEquals(0, source.topUpFromCoreCalls)
    }

    @Test
    fun rerun_viaTopUpEntryPoint_alsoTerminatesSuccess() {
        val source = fakeSource()
        source.unresolvedLock = { trackedLock() }
        source.onResume = { throw alreadyConsumedFailure() }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking { topUp.topUp(identityBase58, amountDuffs, newUserIntent = false) }

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(
            SdkTransparentTopUp.BALANCE_ALREADY_CREDITED,
            (result as SdkWriteResult.Broadcast).value
        )
        assertEquals(0, source.topUpFromCoreCalls)
    }

    // ── new user intent: stale consumed lock must not block the purchase ──

    @Test
    fun newIntent_staleConsumedLock_freshBuildProceeds() {
        val source = fakeSource()
        val staleLock = trackedLock()
        // The recovery surface keeps offering the stale lock (the SDK never
        // marks it consumed locally — MO-998); the retry pass must skip it
        // by outpoint and take the fresh-build branch.
        source.unresolvedLock = { staleLock }
        source.onResume = { throw alreadyConsumedFailure() }
        source.onTopUpFromCore = { 77_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, amountDuffs, newUserIntent = true)
        }

        assertTrue("expected Broadcast, got $result", result is SdkWriteResult.Broadcast)
        assertEquals(77_000L, (result as SdkWriteResult.Broadcast).value)
        // Exactly one rejected resume, then exactly one fresh build.
        assertEquals(1, source.resumeCalls)
        assertEquals(1, source.topUpFromCoreCalls)
        assertEquals(2, source.lockQueryCalls)
    }

    @Test
    fun newIntent_noTrackedLock_buildsFresh() {
        val source = fakeSource()
        source.unresolvedLock = { null }
        source.onTopUpFromCore = { 55_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, amountDuffs, newUserIntent = true)
        }

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(55_000L, (result as SdkWriteResult.Broadcast).value)
        assertEquals(0, source.resumeCalls)
        assertEquals(1, source.topUpFromCoreCalls)
    }

    // ── Platform's identity top-up minimum (MO-1121) ──────────────────────

    @Test
    fun belowTopUpMinimum_noTrackedLock_refusedBeforeAnyBuild() {
        val source = fakeSource()
        source.unresolvedLock = { null }
        source.onTopUpFromCore = { 55_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpReportingLockTxId(identityBase58, CORE_MIN_IDENTITY_TOP_UP_DUFFS - 1, newUserIntent = true)
        }

        assertTrue("expected NotBroadcast, got $result", result is SdkWriteResult.NotBroadcast)
        assertEquals(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON, (result as SdkWriteResult.NotBroadcast).reason)
        assertEquals(0, source.topUpFromCoreCalls)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun atTopUpMinimum_buildsFresh() {
        val source = fakeSource()
        source.unresolvedLock = { null }
        source.onTopUpFromCore = { 55_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, CORE_MIN_IDENTITY_TOP_UP_DUFFS, newUserIntent = true)
        }

        assertTrue("expected Broadcast, got $result", result is SdkWriteResult.Broadcast)
        assertEquals(1, source.topUpFromCoreCalls)
    }

    @Test
    fun belowTopUpMinimum_trackedLock_stillResumed() {
        val source = fakeSource()
        source.unresolvedLock = { trackedLock() }
        source.onResume = { 42_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpReportingLockTxId(identityBase58, 1_000L, newUserIntent = true)
        }

        assertTrue("expected Broadcast, got $result", result is SdkWriteResult.Broadcast)
        assertTrue((result as SdkWriteResult.Broadcast).value.resumedEarlier)
        assertEquals(1, source.resumeCalls)
        assertEquals(0, source.topUpFromCoreCalls)
    }

    @Test
    fun belowTopUpMinimum_staleConsumedLock_refusedOnTheFreshBuildRetry() {
        val source = fakeSource()
        source.unresolvedLock = { trackedLock() }
        source.onResume = { throw alreadyConsumedFailure() }
        source.onTopUpFromCore = { 77_000L }

        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())
        val result = runBlocking {
            topUp.topUpTransparent(identityBase58, 1_000L, newUserIntent = true)
        }

        assertTrue("expected NotBroadcast, got $result", result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.resumeCalls)
        assertEquals(0, source.topUpFromCoreCalls)
    }

    // ── unprotected pending payment (review 1b15e950af15) ─────────────────

    @Test
    fun freshTopUp_refusedWhileAPendingPaymentIsUnprotected() {
        val source = fakeSource()
        source.onTopUpFromCore = { 42_000L }
        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, freshFundingBlocked = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())

        val result = runBlocking { topUp.topUp(identityBase58, amountDuffs, newUserIntent = true) }

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertTrue(isPaymentStillConfirmingReason((result as SdkWriteResult.NotBroadcast).reason))
        assertEquals("no fresh coin selection while the inputs are exposed", 0, source.topUpFromCoreCalls)
    }

    @Test
    fun resumingAnExistingLock_isNotBlockedByAnUnprotectedPendingPayment() {
        val source = fakeSource()
        source.unresolvedLock = { trackedLock() }
        source.onResume = { 42_000L }
        val topUp = SdkTransparentTopUp(source = source, cutoverCommitted = { true }, freshFundingBlocked = { true }, fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock())

        val result = runBlocking { topUp.topUp(identityBase58, amountDuffs, newUserIntent = false) }

        // re-consumes the lock's own UTXOs, selects nothing fresh
        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.resumeCalls)
    }

    // ── the lock txid reported to External Send ───────────────────────────

    private fun topUpOf(source: FakeSource, freshFundingBlocked: Boolean = false) = SdkTransparentTopUp(
        source = source,
        cutoverCommitted = { true },
        freshFundingBlocked = { freshFundingBlocked },
        fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
    )

    @Test
    fun reportingLockTxId_freshBuild_carriesTheBuiltLocksDisplayTxid() {
        val source = fakeSource()
        source.onTopUpFromCore = { 55_000L }
        source.builtLockTxid = { "cd".repeat(32) }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = true)
        }

        assertEquals(SdkWriteResult.Broadcast(TopUpOutcome(55_000L, "cd".repeat(32))), result)
        // The txid is looked up for the identity this top-up paid (D-71S4-01).
        assertTrue(identityId.contentEquals(source.lastTxidQueryIdentity))
    }

    @Test
    fun reportingLockTxId_resume_carriesTheResumedLocksDisplayTxid() {
        val source = fakeSource()
        val lock = trackedLock(firstByte = 9)
        source.unresolvedLock = { lock }
        source.onResume = { 42_000L }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = false)
        }

        assertEquals(SdkWriteResult.Broadcast(TopUpOutcome(42_000L, displayHexOf(lock.outpointTxid))), result)
    }

    @Test
    fun reportingLockTxId_newIntentResumingAnEarlierLock_isFlaggedResumedEarlier_plainTopUpUnchanged() {
        val lock = trackedLock(firstByte = 9)
        val source = fakeSource().apply {
            unresolvedLock = { lock }
            onResume = { 42_000L }
        }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = true)
        }

        // The earlier request's lock was completed; nothing of this request's amount was built.
        assertEquals(
            SdkWriteResult.Broadcast(TopUpOutcome(42_000L, displayHexOf(lock.outpointTxid), resumedEarlier = true)),
            result
        )
        assertEquals(0, source.topUpFromCoreCalls)

        // topUp's own result (Buy Credits, PerformTopUpWorker) is unchanged.
        val plain = fakeSource().apply {
            unresolvedLock = { lock }
            onResume = { 42_000L }
        }
        assertEquals(
            SdkWriteResult.Broadcast(42_000L),
            runBlocking { topUpOf(plain).topUp(identityBase58, amountDuffs, newUserIntent = true) }
        )
    }

    @Test
    fun reportingLockTxId_newIntentSkippingAStaleConsumedLock_buildsFresh_notResumedEarlier() {
        val source = fakeSource().apply {
            unresolvedLock = { trackedLock() }
            onResume = { throw alreadyConsumedFailure() }
            onTopUpFromCore = { 77_000L }
            builtLockTxid = { "cd".repeat(32) }
        }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = true)
        }

        assertEquals(SdkWriteResult.Broadcast(TopUpOutcome(77_000L, "cd".repeat(32))), result)
        assertEquals(1, source.topUpFromCoreCalls)
    }

    @Test
    fun reportingLockTxId_rerunOnItsOwnConsumedLock_carriesThatLocksTxid() {
        val source = fakeSource()
        val lock = trackedLock(firstByte = 5)
        source.unresolvedLock = { lock }
        source.onResume = { throw alreadyConsumedFailure() }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = false)
        }

        assertEquals(
            SdkWriteResult.Broadcast(
                TopUpOutcome(SdkTransparentTopUp.BALANCE_ALREADY_CREDITED, displayHexOf(lock.outpointTxid))
            ),
            result
        )
        assertEquals(0, source.topUpFromCoreCalls)
    }

    @Test
    fun reportingLockTxId_unrecoverableTxid_isStillBroadcast_withoutIt() {
        val source = fakeSource()
        source.onTopUpFromCore = { 55_000L }
        source.builtLockTxid = { throw IllegalStateException("asset_locks unreadable") }

        val result = runBlocking {
            topUpOf(source).topUpReportingLockTxId(identityBase58, amountDuffs, newUserIntent = true)
        }

        assertEquals(SdkWriteResult.Broadcast(TopUpOutcome(55_000L, null)), result)
    }

    @Test
    fun reportingLockTxId_failuresKeepTheirClass_andPlainTopUpIsUnchanged() {
        val blocked = fakeSource().apply { onTopUpFromCore = { 55_000L } }
        val refused = runBlocking {
            topUpOf(blocked, freshFundingBlocked = true).topUpReportingLockTxId(identityBase58, amountDuffs, true)
        }
        assertTrue(refused is SdkWriteResult.NotBroadcast)

        val unknown = fakeSource().apply { onTopUpFromCore = { null } }
        val ambiguous = runBlocking { topUpOf(unknown).topUpReportingLockTxId(identityBase58, amountDuffs, true) }
        assertTrue(ambiguous is SdkWriteResult.Ambiguous)

        val plain = fakeSource().apply {
            onTopUpFromCore = { 55_000L }
            builtLockTxid = { "cd".repeat(32) }
        }
        assertEquals(
            SdkWriteResult.Broadcast(55_000L),
            runBlocking { topUpOf(plain).topUp(identityBase58, amountDuffs, newUserIntent = true) }
        )
    }

    // ── coreTopUpRoute: the amount pages' preflight ──────────────────────

    private fun preflightTopUp(source: FakeSource) = SdkTransparentTopUp(
        source = source,
        cutoverCommitted = { true },
        fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
    ).also { it.ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined }

    @Test
    fun coreTopUpRoute_noUnresolvedLock_isANewLock_andAnUnresolvedOneIsResumed() {
        val source = fakeSource()
        val topUp = preflightTopUp(source)
        assertEquals(CoreTopUpRoute.NEW_LOCK, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        // The resume gate's own lookup, for the identity's registration index.
        assertEquals(registrationIndex, source.lastLockQueryIndex)

        source.unresolvedLock = { trackedLock() }
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        // A read only: nothing built or resumed.
        assertEquals(0, source.topUpFromCoreCalls)
        assertEquals(0, source.resumeCalls)
    }

    @Test
    fun coreTopUpRoute_aFailedOrImpossibleLookup_isUnknown_neverANewLock() {
        val source = fakeSource()
        val topUp = preflightTopUp(source)
        source.unresolvedLock = { throw java.io.IOException("recovery query") }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute(identityBase58) })

        source.unresolvedLock = { null }
        source.managedRef = { null }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        source.managedRef = { throw java.io.IOException("managed list") }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute(identityBase58) })

        source.managedRef = { ManagedIdentityRef(identityId, registrationIndex) }
        source.boundWallet = { null }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        source.boundWallet = { throw java.io.IOException("bind") }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute(identityBase58) })

        source.boundWallet = { walletId }
        assertEquals(CoreTopUpRoute.UNKNOWN, runBlocking { topUp.coreTopUpRoute("  ") })
    }

    @Test
    fun coreTopUpRoute_agreesWithTheSendTimeFloor() {
        // NEW_LOCK ⇔ the send refuses a below-minimum amount; RESUMES_LOCK ⇔ it does not.
        val source = fakeSource()
        source.onTopUpFromCore = { 1L }
        source.onResume = { 1L }
        val topUp = preflightTopUp(source)
        val below = CORE_MIN_IDENTITY_TOP_UP_DUFFS - 1

        assertEquals(CoreTopUpRoute.NEW_LOCK, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        val fresh = runBlocking { topUp.topUpTransparent(identityBase58, below, newUserIntent = true) }
        assertEquals(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON, (fresh as SdkWriteResult.NotBroadcast).reason)

        source.unresolvedLock = { trackedLock() }
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, runBlocking { topUp.coreTopUpRoute(identityBase58) })
        val resumed = runBlocking { topUp.topUpTransparent(identityBase58, below, newUserIntent = true) }
        assertTrue("expected Broadcast, got $resumed", resumed is SdkWriteResult.Broadcast)
    }

    @Test
    fun ownResumeGate_neverMatchesALockRecordingAnotherIdentity() {
        val other = ByteArray(32) { 9 }
        fun lock(type: TrackedAssetLock.FundingType, recipient: ByteArray?, index: Int = registrationIndex) =
            TrackedAssetLock(
                outpointTxid = ByteArray(32) { 1 },
                outpointVout = 0,
                fundingType = type,
                status = TrackedAssetLock.Status.BROADCAST,
                registrationIndex = index,
                instantLockPresent = false,
                chainLockHeight = 0,
                identityRecipient = recipient
            )
        val unbound = TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND
        // An External Send top-up of someone else's identity at the same index (platform#5931).
        assertFalse(lock(unbound, other).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        assertTrue(lock(unbound, identityId).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        assertTrue(lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, null).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        // #1710 third review: an External Send top-up of this identity, made before the wallet
        // managed it, sits at index 0 while the identity's own index is another. It is this
        // identity's lock: the gate resumes it whatever its index, never building a second one.
        assertTrue(lock(unbound, identityId, index = 0).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        assertTrue(lock(unbound, identityId, index = registrationIndex + 1).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        assertFalse(lock(unbound, other, index = 0).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        // A bound lock keeps the index rule.
        assertFalse(
            lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, null, index = 0).isOwnTopUpResumeCandidate(registrationIndex, identityId)
        )
        assertFalse(
            lock(TrackedAssetLock.FundingType.IDENTITY_REGISTRATION, null).isOwnTopUpResumeCandidate(registrationIndex, identityId)
        )
    }

    @Test
    fun ownResumeGate_neverMatchesAnUnboundLockRecordingNoRecipient() {
        // A restore rebuilds an unbound lock with no recipient: it may be someone else's top-up.
        fun lock(type: TrackedAssetLock.FundingType, unassigned: Boolean) =
            TrackedAssetLock(
                outpointTxid = ByteArray(32) { 1 },
                outpointVout = 0,
                fundingType = type,
                status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN,
                registrationIndex = registrationIndex,
                instantLockPresent = false,
                chainLockHeight = 0,
                identityRecipient = null,
                identityRecipientUnassigned = unassigned
            )
        val unbound = TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND
        assertFalse(lock(unbound, unassigned = true).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        // Fail closed when the SDK flag is missing: no recipient is enough.
        assertFalse(lock(unbound, unassigned = false).isOwnTopUpResumeCandidate(registrationIndex, identityId))
        // A bound own lock rebuilt by the restore still resumes into the own identity.
        assertTrue(
            lock(TrackedAssetLock.FundingType.IDENTITY_TOP_UP, unassigned = false)
                .isOwnTopUpResumeCandidate(registrationIndex, identityId)
        )
    }

    // ── D-71S4-01: the own top-up's lock, never an External Send top-up at the same index ──

    private fun lockRow(
        txidByte: Int,
        type: TrackedAssetLock.FundingType,
        recipient: ByteArray?,
        createdAtMs: Long
    ) = AssetLockEntity(
        outPointHex = "%02x".format(txidByte).repeat(32) + ":0",
        walletId = ByteArray(32),
        transactionBytes = ByteArray(0),
        fundingTypeRaw = type.raw,
        identityIndexRaw = 0,
        accountIndexRaw = 0,
        amountDuffs = 1_000_000L,
        statusRaw = 4,
        createdAt = Date(createdAtMs),
        updatedAt = Date(createdAtMs),
        identityRecipientId = recipient
    )

    @Test
    fun ownTopUpLockRow_skipsAnExternalTopUpOfAnotherIdentity_andTakesTheNewestOwn() {
        val other = ByteArray(32) { 9 }
        val bound = TrackedAssetLock.FundingType.IDENTITY_TOP_UP
        val unbound = TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND
        // QA run 71: the external top-up (another wallet's identity) came first, at index 0 too.
        val external = lockRow(0x69, unbound, other, createdAtMs = 1_000L)
        val ownOlder = lockRow(0x11, bound, null, createdAtMs = 500L)
        val ownNew = lockRow(0x89, bound, null, createdAtMs = 2_000L)
        assertEquals(ownNew, ownTopUpLockRow(listOf(external, ownOlder, ownNew), identityId))
        assertEquals(ownOlder, ownTopUpLockRow(listOf(external, ownOlder), identityId))
        // Only the external lock: no own lock, never the other identity's.
        assertNull(ownTopUpLockRow(listOf(external), identityId))
        // A bound lock recording another identity is not the own one either.
        assertNull(ownTopUpLockRow(listOf(lockRow(0x22, bound, other, 3_000L)), identityId))
        // An unbound lock counts only when it records the own identity.
        val ownUnbound = lockRow(0x33, unbound, identityId.copyOf(), createdAtMs = 4_000L)
        assertEquals(ownUnbound, ownTopUpLockRow(listOf(ownNew, ownUnbound, external), identityId))
        assertNull(ownTopUpLockRow(listOf(lockRow(0x44, unbound, null, 5_000L)), identityId))
        // Never another funding type.
        assertNull(
            ownTopUpLockRow(listOf(lockRow(0x55, TrackedAssetLock.FundingType.IDENTITY_REGISTRATION, null, 6_000L)), identityId)
        )
    }
}
