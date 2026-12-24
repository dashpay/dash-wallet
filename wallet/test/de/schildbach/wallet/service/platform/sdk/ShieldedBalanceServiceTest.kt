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

import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.coVerifyOrder
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.persistence.entities.ShieldedActivityEntity
import org.dashfoundation.dashsdk.persistence.entities.ShieldedNoteEntity
import org.dashfoundation.dashsdk.persistence.entities.ShieldedOutgoingNoteEntity
import org.dashfoundation.dashsdk.wallet.ShieldedBalanceSource
import org.dashfoundation.dashsdk.wallet.ShieldedLocalAccountBalance
import org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.dashfoundation.dashsdk.wallet.ShieldedTipSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Host-JVM tests for the Phase 4 shielded-balances service layer: the
 * flag/lifecycle decision table (inert-when-off, single-flight bring-up,
 * latch/retry), the write orchestration under the [SdkWriteResult]
 * no-double-broadcast contract, and the pure credits/activity/address
 * mapping with fixture data. No native calls; the SDK shielded surface is
 * faked via [ShieldedSource].
 */
/** The shielded account of the wallet's first identity (Rust's `SHIELDED_IDENTITY_ACCOUNT_BASE` + 0). */
private const val IDENTITY_ACCOUNT = 0x4000_0000

private val SdkSweepAll = org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount.SweepAll

class ShieldedBalanceServiceTest {
    @Before
    fun installSdkWithdrawalCoreFeeRate() {
        useSdkWithdrawalCoreFeeRate()
    }


    private val walletIdHex = "ab".repeat(32)
    private val walletIdBytes = ByteArray(32) { 0xab.toByte() }
    private val hrp = "tdash"
    private val dbPath = "/data/files/shielded_tree_testnet.sqlite"

    /** A valid Orchard recipient for transfer tests. */
    private val recipientRaw43 = ByteArray(43) { (it + 1).toByte() }
    private val recipientAddress: String = encodeOrchardAddress(recipientRaw43, hrp)!!

    private open class FakeSource(
        var hasSupport: Boolean = true,
        var boundWalletId: () -> String? = { null },
        var syncRunning: Boolean = false
    ) : ShieldedSource {
        /** Recorded from the service's Dispatchers.Default jobs as well as the test thread. */
        val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        var supportCalls = 0
        var configureCalls = 0
        var bindCalls = 0
        var startCalls = 0
        var stopCalls = 0
        var warmUpCalls = 0
        var broadcastCalls = 0
        var lastDbPath: String? = null
        var lastBoundWallet: ByteArray? = null
        var lastBoundAccounts: List<Int>? = null
        var lastAmountCredits: Long? = null
        var lastRecipientRaw43: ByteArray? = null
        var lastWalletId: ByteArray? = null
        var lastMemo: String? = null
        var lastPlatformTarget: String? = null
        var lastCoreAddress: String? = null
        var lastCoreFeePerByte: Int? = null

        var onConfigure: (String) -> Unit = {}
        /** Suspending configure hook: a bring-up parked inside the native configure. */
        var onConfigureSuspend: suspend () -> Unit = {}
        var onBind: () -> Unit = {}
        /** Suspending bind hook: a bring-up parked inside the native bind (plan §37). */
        var onBindSuspend: suspend () -> Unit = {}
        var onStart: () -> Unit = {}
        var onShield: () -> Unit = {}
        var onTransfer: () -> Unit = {}
        var onUnshield: () -> Unit = {}
        var onWithdraw: () -> Unit = {}

        var defaultAddress: ByteArray? = ByteArray(43) { 7 }
        var platformAddress: () -> String? = { "tdash1ownplatformaddress" }
        /** The reservation hash the fake's [platformAddress] row carries (not P2PKH when null). */
        var platformAddressHashHex: () -> String? = { "11".repeat(20) }

        /** One own Platform address row; [used] flips when a sync marks it used. */
        class Row(val address: String, val index: Int, val hashHex: String, @Volatile var used: Boolean = false)

        /**
         * When set, both Platform address lookups pick from these rows with the production rules
         * ([unadvertisedOwnRowOrNull] / [advertisedRowOrNull]) instead of [platformAddress] /
         * [unusedPlatformAddress].
         */
        @Volatile
        var platformRows: List<Row>? = null

        /** Suspending hook inside [unshield] — the ~30-second proof and broadcast. */
        var onUnshieldSuspend: suspend () -> Unit = {}
        var unusedPlatformAddress: () -> String? = { "tdash1unusedplatformaddress" }
        /** The reserved hashes the last Platform address lookup was given. */
        var lastReservedHashes: Set<String>? = null

        val notesFlow = MutableStateFlow<List<ShieldedNoteEntity>>(emptyList())
        val activityFlow = MutableStateFlow<List<ShieldedActivityEntity>>(emptyList())

        fun interactions() = supportCalls + configureCalls + bindCalls + startCalls +
            stopCalls + warmUpCalls + broadcastCalls

        /** Suspending hook inside the support probe — the SDK bootstrap interval (review 2026-09-23). */
        var onSupportSuspend: suspend () -> Unit = {}

        override suspend fun hasShieldedSupport(): Boolean {
            supportCalls++
            events += "support"
            onSupportSuspend()
            return hasSupport
        }

        override suspend fun boundWalletIdOrNull(): String? {
            events += "bound"
            return boundWalletId()
        }

        override suspend fun configureShielded(dbPath: String) {
            configureCalls++
            lastDbPath = dbPath
            events += "configure"
            onConfigure(dbPath)
            onConfigureSuspend()
        }

        override suspend fun bindShielded(walletId: ByteArray, accounts: List<Int>) {
            bindCalls++
            lastBoundWallet = walletId
            lastBoundAccounts = accounts
            events += "bind"
            onBind()
            onBindSuspend()
        }

        override suspend fun isShieldedSyncRunning(): Boolean {
            events += "isRunning"
            return syncRunning
        }

        /** Pass-in-flight signal for the sync-status poller (loop-independent). */
        @Volatile
        var syncing = false

        /** When set, reading the pass-in-flight signal throws it. */
        @Volatile
        var syncingFailure: Throwable? = null

        override suspend fun isShieldedSyncing(): Boolean {
            syncingFailure?.let { throw it }
            return syncing
        }

        /** Suspending hook inside the native sync-loop start (review 2026-09-23). */
        var onStartSuspend: suspend () -> Unit = {}

        /** Whether the simulated native loop is running: set when a start begins, cleared when a stop COMPLETES. */
        var nativeLoopRunning = false

        override suspend fun startShieldedSync() {
            startCalls++
            events += "start"
            if (quiesceLatched) startsWhileLatched++
            nativeLoopRunning = true
            onStart()
            onStartSuspend()
        }

        /** Suspending hook inside the native loop stop — an owed-stop drain that takes a while (review 2026-09-28). */
        var onStopSuspend: suspend () -> Unit = {}

        /**
         * How many of the next native stops fail the way the SDK's quiesce does
         * when a pass outlasts its drain budget (QA 12.0.1-qa01): the stop
         * throws, the cancel took the loop's registry token so [syncRunning]
         * reads false, and the quiescing gate stays latched ([quiesceLatched])
         * until a later stop SUCCEEDS — while latched, no pass ever runs.
         */
        var stopTimeoutsRemaining = 0

        /** The SDK's latched quiescing gate: a loop started while it is set never syncs. */
        var quiesceLatched = false

        /** Starts issued while [quiesceLatched] — a "ready" loop that can never run a pass. */
        var startsWhileLatched = 0

        override suspend fun stopShieldedSync() {
            stopCalls++
            events += "stop"
            onStopSuspend()
            if (stopTimeoutsRemaining > 0) {
                stopTimeoutsRemaining--
                quiesceLatched = true
                syncRunning = false
                events += "stopFailed"
                throw IllegalStateException("shielded sync pass did not drain within the quiesce budget")
            }
            quiesceLatched = false
            nativeLoopRunning = false
            syncRunning = false
        }

        /** Incremented from the service's Dispatchers.Default jobs: atomic, not a volatile `++`. */
        val syncNowCalls = java.util.concurrent.atomic.AtomicInteger()

        /** Suspending hook inside syncShieldedNow — the real one blocks for a whole network pass. */
        var onSyncNowSuspend: suspend () -> Unit = {}

        override suspend fun syncShieldedNow() {
            syncNowCalls.incrementAndGet()
            events += "syncNow"
            onSyncNowSuspend()
        }

        /**
         * Completed-pass results the test emits (the SDK's WalletSyncEvent.ShieldedResult) — the
         * current manager's. Like the real source, a subscription binds to the manager current
         * when it starts: replace this to model a replaced SDK manager.
         */
        @Volatile
        var passResults = MutableSharedFlow<ShieldedPassResult>(extraBufferCapacity = 64)

        override fun shieldedSyncResults(): Flow<ShieldedPassResult> = flow { emitAll(passResults) }

        /** Identity accounts proved so far (`prepareShieldedIdentityAddress`). */
        val prepareCalls = java.util.concurrent.atomic.AtomicInteger()

        /** When set, proving the identity account throws it. */
        @Volatile
        var prepareFailure: Throwable? = null

        /** The SDK's identity balance read; [prepared] says whether the account was proved. */
        @Volatile
        var identityBalance: (prepared: Boolean) -> ShieldedIdentityBalance = { prepared ->
            if (prepared) ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 0L) else ShieldedIdentityBalance.Unverified
        }

        /** Every proof attempt, failed ones included. */
        val prepareAttempts = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun prepareIdentityAccount(walletId: ByteArray, identityId: ByteArray): ByteArray {
            prepareAttempts.incrementAndGet()
            prepareFailure?.let { throw it }
            prepareCalls.incrementAndGet()
            return ByteArray(ORCHARD_RAW_ADDRESS_SIZE) { 7 }
        }

        override suspend fun identityShieldedBalance(walletId: ByteArray, identityId: ByteArray): ShieldedIdentityBalance =
            identityBalance(prepareCalls.get() > 0)

        /** Whether the SDK is running for [runningIdentityShieldedBalance] (it never starts it). */
        @Volatile
        var sdkRunning = true

        /** Every non-starting identity balance read. */
        val runningIdentityReads = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun runningIdentityShieldedBalance(
            walletId: ByteArray,
            identityId: ByteArray
        ): ShieldedIdentityBalance? {
            runningIdentityReads.incrementAndGet()
            return if (sdkRunning) identityBalance(prepareCalls.get() > 0) else null
        }

        /** Every tip review the service asked for. */
        val tipReviews = java.util.Collections.synchronizedList(mutableListOf<TipReviewCall>())

        /** The SDK's tip review answer; throws to refuse. */
        @Volatile
        var tipReview: () -> ShieldedTipReview = {
            ShieldedTipReview(
                recipient = ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(ORCHARD_RAW_ADDRESS_SIZE) { 2 }),
                change = ShieldedTipRecipientChange.New,
                unresolved = false
            )
        }

        override suspend fun reviewShieldedTip(
            walletId: ByteArray,
            tipSource: ShieldedTipSource,
            username: String,
            contactIdentityId: ByteArray?
        ): ShieldedTipReview {
            tipReviews += TipReviewCall(walletId, tipSource, username, contactIdentityId)
            return tipReview()
        }

        /** One plan-bound tip the service sent. */
        inner class SentTip(
            val walletId: ByteArray,
            val tipSource: ShieldedTipSource,
            val username: String,
            val expectedRecipient: ShieldedTipRecipient,
            val amount: Long,
            val contactIdentityId: ByteArray?,
            val plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        )

        /** The running SDK's binding ([runningBoundWalletIdOrNull]); never starts anything. */
        @Volatile
        var runningBinding: () -> String? = { if (sdkRunning) boundWalletId() else null }

        val runningBindingReads = java.util.concurrent.atomic.AtomicInteger(0)

        override suspend fun runningBoundWalletIdOrNull(): String? {
            runningBindingReads.incrementAndGet()
            return runningBinding()
        }

        /** Every plan-bound tip the service sent. */
        val sentTips = java.util.Collections.synchronizedList(mutableListOf<SentTip>())

        /** What the SDK's tip send does; throws to refuse. */
        @Volatile
        var tipSend: () -> Unit = {}

        override suspend fun sendShieldedTip(
            walletId: ByteArray,
            tipSource: ShieldedTipSource,
            username: String,
            expectedRecipient: ShieldedTipRecipient,
            amount: Long,
            contactIdentityId: ByteArray?,
            plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        ) {
            sentTips += SentTip(walletId, tipSource, username, expectedRecipient, amount, contactIdentityId, plan)
            tipSend()
        }

        /** The kind and Core fee rate of every plan in [transferPlans]. */
        val planKinds = java.util.Collections.synchronizedList(mutableListOf<Pair<ShieldedSpendKind, Int?>>())

        /** Every plan the service asked for: wallet id, account, amount. */
        val transferPlans = java.util.Collections.synchronizedList(
            mutableListOf<Triple<ByteArray, Int, org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount>>()
        )

        override suspend fun planShieldedSpend(
            walletId: ByteArray,
            account: Int,
            amount: org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount,
            kind: ShieldedSpendKind,
            coreFeePerByte: Int?
        ): org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan {
            transferPlans += Triple(walletId, account, amount)
            planKinds += kind to coreFeePerByte
            return sdkTransferPlan(feeCredits = 1_000, recipientCredits = 5_000)
        }

        /** Suspending hook inside the prover warm-up — the last suspend before ready (review 2026-09-27). */
        var onWarmUpSuspend: suspend () -> Unit = {}

        override suspend fun warmUpProver() {
            warmUpCalls++
            events += "warmUp"
            onWarmUpSuspend()
        }

        override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> = notesFlow

        /** Anchored unspent notes returned by the funding-note anchor gate read. */
        var anchoredNotes: List<ShieldedNoteEntity> = emptyList()
        override suspend fun unspentAnchoredNotes(walletId: ByteArray): List<ShieldedNoteEntity> = anchoredNotes

        override suspend fun minUnspentAnchoredBlockHeight(walletId: ByteArray): Long? =
            anchoredNotes.filter { it.blockHeight > 0 }.minOfOrNull { it.blockHeight }

        /** When set, reading the activity store throws it (an unreadable Room store). */
        @Volatile
        var activityFailure: Throwable? = null

        /** Spent notes still in Room (`isSpent = true`); with [notesFlow] they make up every note. */
        val spentNotesFlow = MutableStateFlow<List<ShieldedNoteEntity>>(emptyList())
        val outgoingFlow = MutableStateFlow<List<ShieldedOutgoingNoteEntity>>(emptyList())

        /** When set, reading the outgoing-note store throws it. */
        @Volatile
        var outgoingFailure: Throwable? = null

        /** The scan position of each account ([lastSyncedNoteIndex]); may throw. */
        var lastSyncedIndex: (Int) -> Long? = { null }

        override suspend fun lastSyncedNoteIndex(walletId: ByteArray, account: Int): Long? = lastSyncedIndex(account)

        /** Whether an account's last completed scan found the tree empty ([completedEmptyScan]); may throw. */
        var emptyScan: (Int) -> Boolean = { false }

        override suspend fun completedEmptyScan(walletId: ByteArray, account: Int): Boolean = emptyScan(account)

        override fun observeAllNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
            combine(notesFlow, spentNotesFlow) { unspent, spent -> unspent + spent }

        override fun observeOutgoingNotes(walletId: ByteArray): Flow<List<ShieldedOutgoingNoteEntity>> =
            outgoingFlow.onStart { outgoingFailure?.let { throw it } }

        override fun observeActivity(walletId: ByteArray): Flow<List<ShieldedActivityEntity>> =
            activityFlow.onStart { activityFailure?.let { throw it } }

        /** Own Core addresses / Platform address hashes (hex) / identity ids (hex), per wallet id hex. */
        val ownCoreAddresses = mutableSetOf<Pair<String, String>>()
        val ownPlatformHashes = mutableSetOf<Pair<String, String>>()
        val ownIdentities = mutableSetOf<Pair<String, String>>()

        @Volatile
        var ownershipFailure: Throwable? = null

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

        override suspend fun isOwnCoreAddress(walletId: ByteArray, address: String): Boolean {
            ownershipFailure?.let { throw it }
            return (walletId.hex() to address) in ownCoreAddresses
        }

        /** The wallet's receipts on a Core address, per (wallet id hex, address). */
        val coreReceipts = mutableMapOf<Pair<String, String>, List<CoreReceiptCandidate>>()

        /** Every [coreReceiptsTo] call's address, in order. */
        val coreReceiptReads = mutableListOf<String>()

        override suspend fun coreReceiptsTo(walletId: ByteArray, address: String): List<CoreReceiptCandidate> {
            ownershipFailure?.let { throw it }
            coreReceiptReads += address
            return coreReceipts[walletId.hex() to address].orEmpty()
        }

        override suspend fun isOwnPlatformAddress(walletId: ByteArray, addressHash: ByteArray): Boolean {
            ownershipFailure?.let { throw it }
            return (walletId.hex() to addressHash.hex()) in ownPlatformHashes
        }

        override suspend fun isOwnIdentity(walletId: ByteArray, identityId: ByteArray): Boolean {
            ownershipFailure?.let { throw it }
            return (walletId.hex() to identityId.hex()) in ownIdentities
        }

        /** When set, reading the default Orchard address throws it. */
        @Volatile
        var defaultAddressFailure: Throwable? = null

        override suspend fun shieldedDefaultAddress(walletId: ByteArray): ByteArray? {
            defaultAddressFailure?.let { throw it }
            return defaultAddress
        }

        /** The default address of each bound non-zero account, as the running SDK answers it. */
        val accountAddresses = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()

        /** The identity accounts whose viewing key the SDK has stored; throws for a failed read. */
        @Volatile
        var storedIdentityAccounts: () -> List<Int> = { emptyList() }

        override suspend fun storedIdentityShieldedAccounts(walletId: ByteArray): List<Int> = storedIdentityAccounts()

        /** When set, reading an account's default address throws it. */
        @Volatile
        var accountAddressFailure: Throwable? = null

        override suspend fun runningShieldedDefaultAddress(walletId: ByteArray, account: Int): ByteArray? {
            accountAddressFailure?.let { throw it }
            return if (sdkRunning) accountAddresses[account] else null
        }

        override suspend fun ownPlatformAddressOrNull(
            walletId: ByteArray,
            reservedHashes: Set<String>
        ): OwnPlatformAddress? {
            lastReservedHashes = reservedHashes
            platformRows?.let { rows ->
                return unadvertisedOwnRowOrNull(rows, { it.used }, { it.hashHex in reservedHashes }, { it.index })
                    ?.let { OwnPlatformAddress(it.address, it.hashHex) }
            }
            return platformAddress()?.let { OwnPlatformAddress(it, platformAddressHashHex()) }
        }

        override suspend fun unusedPlatformAddressOrNull(walletId: ByteArray, reservedHashes: Set<String>): String? {
            lastReservedHashes = reservedHashes
            platformRows?.let { rows ->
                return advertisedRowOrNull(rows, { it.used }, { it.hashHex in reservedHashes }, { it.index })?.address
            }
            return unusedPlatformAddress()
        }

        override suspend fun shield(walletId: ByteArray, amountCredits: Long) {
            broadcastCalls++
            lastAmountCredits = amountCredits
            onShield()
        }

        var lastIdentityId: ByteArray? = null
        val shieldToCalls = mutableListOf<String>()

        override suspend fun shieldToRecipient(walletId: ByteArray, recipientRaw43: ByteArray, amountCredits: Long) {
            broadcastCalls++
            shieldToCalls += "platform"
            lastRecipientRaw43 = recipientRaw43
            lastAmountCredits = amountCredits
            onShield()
        }

        override suspend fun shieldFromIdentityToRecipient(
            walletId: ByteArray,
            identityId: ByteArray,
            recipientRaw43: ByteArray,
            amountCredits: Long
        ) {
            broadcastCalls++
            shieldToCalls += "identity"
            lastIdentityId = identityId
            lastRecipientRaw43 = recipientRaw43
            lastAmountCredits = amountCredits
            onShield()
        }

        override suspend fun shieldFromIdentity(walletId: ByteArray, identityId: ByteArray, amountCredits: Long) {
            broadcastCalls++
            shieldToCalls += "identity-self"
            lastWalletId = walletId
            lastIdentityId = identityId
            lastAmountCredits = amountCredits
            onShield()
        }

        override suspend fun transfer(
            walletId: ByteArray,
            recipientRaw43: ByteArray,
            amountCredits: Long,
            memo: String?
        ) {
            broadcastCalls++
            lastRecipientRaw43 = recipientRaw43
            lastAmountCredits = amountCredits
            lastMemo = memo
            onTransfer()
        }

        override suspend fun unshield(walletId: ByteArray, toPlatformAddress: String, amountCredits: Long) {
            broadcastCalls++
            lastPlatformTarget = toPlatformAddress
            lastAmountCredits = amountCredits
            onUnshield()
            onUnshieldSuspend()
        }

        override suspend fun withdraw(
            walletId: ByteArray,
            toCoreAddress: String,
            amountCredits: Long,
            coreFeePerByte: Int
        ) {
            broadcastCalls++
            lastCoreAddress = toCoreAddress
            lastAmountCredits = amountCredits
            lastCoreFeePerByte = coreFeePerByte
            onWithdraw()
        }

        // ── account-explicit writes (MO-1269) ──

        /** The plan of every account-explicit spend, as the SDK gets it. */
        val spentPlans = java.util.Collections.synchronizedList(
            mutableListOf<org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan>()
        )

        /** Every account-explicit write: "<call>@<account>". */
        val accountCalls = java.util.Collections.synchronizedList(mutableListOf<String>())

        override suspend fun transferFromAccount(
            walletId: ByteArray,
            account: Int,
            recipientRaw43: ByteArray,
            plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        ) {
            broadcastCalls++
            accountCalls += "transfer@$account"
            lastRecipientRaw43 = recipientRaw43
            spentPlans += plan
            onTransfer()
        }

        override suspend fun unshieldFromAccount(
            walletId: ByteArray,
            account: Int,
            toPlatformAddress: String,
            plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        ) {
            broadcastCalls++
            accountCalls += "unshield@$account"
            lastPlatformTarget = toPlatformAddress
            spentPlans += plan
            onUnshield()
        }

        override suspend fun withdrawFromAccount(
            walletId: ByteArray,
            account: Int,
            toCoreAddress: String,
            plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        ) {
            broadcastCalls++
            accountCalls += "withdraw@$account"
            lastCoreAddress = toCoreAddress
            spentPlans += plan
            onWithdraw()
        }

        override suspend fun identityTopUpFromAccount(
            walletId: ByteArray,
            account: Int,
            identityId: ByteArray,
            plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan
        ) {
            broadcastCalls++
            accountCalls += "topUp@$account"
            lastIdentityId = identityId
            spentPlans += plan
            onIdentityTopUpFromAccount()
        }

        var onIdentityTopUpFromAccount: () -> Unit = {}

        override suspend fun shieldIntoAccount(walletId: ByteArray, account: Int, amountCredits: Long) {
            broadcastCalls++
            accountCalls += "shield@$account"
            lastAmountCredits = amountCredits
            onShield()
        }

        override suspend fun shieldFromIdentityIntoAccount(
            walletId: ByteArray,
            account: Int,
            identityId: ByteArray,
            amountCredits: Long
        ) {
            broadcastCalls++
            accountCalls += "shieldFromIdentity@$account"
            lastIdentityId = identityId
            lastAmountCredits = amountCredits
            onShield()
        }

        // ── shieldFromWallet / staged-retry surface ────────────────────

        var fundCalls = 0
        var resumeCalls = 0
        var lockQueries = 0
        var lastFundRecipient: ByteArray? = null
        var lastFundAmountDuffs: Long? = null
        val resumedOutPoints = mutableListOf<Pair<ByteArray, Int>>()
        var lastResumeRecipient: ByteArray? = null
        var onFund: () -> Unit = {}
        var onResume: (ByteArray, Int) -> Unit = { _, _ -> }
        var shieldLocks: () -> List<PendingWalletShieldLock> = { emptyList() }

        /** 10k duffs of flat shielded fee by default. */
        var feeCredits: () -> Long = { 10_000_000L }

        override suspend fun fundFromAssetLock(
            walletId: ByteArray,
            recipientRaw43: ByteArray,
            amountDuffs: Long
        ) {
            fundCalls++
            broadcastCalls++
            lastFundRecipient = recipientRaw43
            lastFundAmountDuffs = amountDuffs
            onFund()
        }

        var accountFundCalls = 0

        override suspend fun fundFromAssetLockFromAccount(
            walletId: ByteArray,
            recipientRaw43: ByteArray,
            amountDuffs: Long,
            fundingPath: String
        ) {
            accountFundCalls++
            broadcastCalls++
            lastFundRecipient = recipientRaw43
            lastFundAmountDuffs = amountDuffs
            onFund()
        }

        override suspend fun resumeFundFromAssetLock(
            walletId: ByteArray,
            outPointTxid: ByteArray,
            outPointVout: Int,
            recipientRaw43: ByteArray
        ) {
            resumeCalls++
            broadcastCalls++
            resumedOutPoints += outPointTxid to outPointVout
            lastResumeRecipient = recipientRaw43
            onResume(outPointTxid, outPointVout)
        }

        /** Suspending hook inside the sweep's lock query — a sweep in flight (review 2026-09-28). */
        var onShieldLocksSuspend: suspend () -> Unit = {}

        override suspend fun walletShieldLocks(walletId: ByteArray): List<PendingWalletShieldLock> {
            lockQueries++
            events += "locks"
            onShieldLocksSuspend()
            return shieldLocks()
        }

        override suspend fun estimateShieldFeeCredits(): Long = feeCredits()
    }

    private fun config(
        enabled: Boolean?,
        l1ShadowEnabled: Boolean = true,
        lastBalanceDuffs: Long? = null,
        consumed: ConsumedStore = ConsumedStore()
    ): DashPayConfig = mockk {
        if (enabled == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) } returns enabled
        }
        coEvery { get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) } returns l1ShadowEnabled
        coEvery { getLastShieldedBalanceDuffs() } returns lastBalanceDuffs
        coEvery { markShieldedSpendReconcilePending(any()) } just Runs
        coEvery { shieldedSpendReconcilePendingSinceMs() } returns null
        coEvery { clearShieldedSpendReconcilePending() } just Runs
        coEvery { setLastShieldedBalanceDuffsUnlessReconciling(any()) } returns true
        coEvery { getPreservingErrors(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED) } answers {
            consumed.readFailure?.let { throw it }
            consumed.value
        }
        coEvery { set(DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED, any()) } answers { consumed.value = secondArg() }
    }

    /** Durable stand-in for [DashPayConfig.SHIELD_LOCKS_PLATFORM_CONSUMED]; share one to model a restart. */
    private class ConsumedStore {
        var value: Set<String>? = null
        var readFailure: Throwable? = null
    }

    /** A source in the fully-ready state: shielded build, wallet bound. */
    private fun readySource() = FakeSource(
        hasSupport = true,
        boundWalletId = { walletIdHex }
    )

    /**
     * The open L1 funding gate: the SDK filter scan has caught up to the
     * chain tip. Phase is deliberately NOT SYNCED — this is the device's
     * stuck-but-fundable state (a live shadow perpetually chasing the tip
     * never latches SYNCED, see the never-SYNCED root cause), proving the
     * gate opens on caught-up alone, without phase==SYNCED and without any
     * dashj parity.
     */
    private fun caughtUpProgress() = ShadowSyncProgress(
        phase = ShadowSyncPhase.FILTERS,
        // The SDK's three-phase mean; 1.0 is honest for a fixture at the tip.
        // Since 2026-09-21 the gate READS it (the iOS aggregate rule), so a
        // fixture that is behind on heights must lower this too.
        overallPercent = 1.0,
        headerHeight = 1_500_000,
        headerTarget = 1_500_000,
        filterHeight = 1_500_000,
        filterTarget = 1_500_000,
        // A known wallet cursor at the tip: an unknown one closes the gate.
        walletSyncedHeight = 1_500_000
    )

    private fun service(
        source: FakeSource,
        enabled: Boolean? = true,
        l1ShadowEnabled: Boolean = true,
        lastBalanceDuffs: Long? = null,
        consumed: ConsumedStore = ConsumedStore(),
        progress: () -> ShadowSyncProgress = { ShadowSyncProgress.IDLE },
        progressFlow: Flow<ShadowSyncProgress> = flowOf(progress()),
        ensureL1SpvRunning: suspend () -> Boolean = { true },
        noteSelfSpendBroadcast: () -> Unit = {},
        hasAppLockedCoinJoinOutputs: () -> Boolean = { false },
        seamRegistry: SeamOutputLockRegistry = SeamOutputLockRegistry(),
        stopLockTimeoutMs: Long = ShieldedBalanceServiceImpl.STOP_LOCK_TIMEOUT_MS,
        afterReadyCommitted: suspend () -> Unit = {},
        afterStopFallbackBump: suspend () -> Unit = {},
        freshFundingBlocked: suspend () -> Boolean = { false },
        fundingStore: PlatformFundingStore = FundingStore(),
        coreScriptToAddress: (ByteArray) -> String? = {
            decodeCoreScriptAddress(it, org.bitcoinj.params.TestNet3Params.get())
        },
        ownIdentityId: () -> Flow<String?> = { flowOf(null) },
        sweepScope: CoroutineScope? = null,
        fundingSelection: de.schildbach.wallet.payments.FundingSelectionLock =
            de.schildbach.wallet.payments.FundingSelectionLock(),
        tipRecipients: ShieldedTipRecipientRecorder = ShieldedTipRecipientRecorder.NONE
    ) = ShieldedBalanceServiceImpl(
        source = source,
        dashPayConfig = config(enabled, l1ShadowEnabled, lastBalanceDuffs, consumed),
        shieldedDbPath = { dbPath },
        displayHrp = { hrp },
        l1Progress = progress,
        l1ProgressFlow = { progressFlow },
        ensureL1SpvRunning = ensureL1SpvRunning,
        noteSelfSpendBroadcast = noteSelfSpendBroadcast,
        hasAppLockedCoinJoinOutputs = hasAppLockedCoinJoinOutputs,
        seamOutputLockRegistry = seamRegistry,
        stopLockTimeoutMs = stopLockTimeoutMs,
        afterReadyCommitted = afterReadyCommitted,
        afterStopFallbackBump = afterStopFallbackBump,
        freshFundingBlocked = freshFundingBlocked,
        fundingSelection = fundingSelection,
        platformFundingStore = fundingStore,
        coreScriptToAddress = coreScriptToAddress,
        ownIdentityId = ownIdentityId,
        sweepScope = sweepScope,
        identityBalanceBusyRetryMs = 10L,
        identityBalanceRetryDelayMs = { 10L },
        tipRecipients = tipRecipients
    )

    /** In-memory [PlatformFundingStore]: a pending record, a completion-unconfirmed set, or a read failure. */
    private class FundingStore(
        var record: PendingPlatformFunding? = null,
        var unconfirmed: List<PendingPlatformFunding> = emptyList(),
        var readFailure: Throwable? = null,
        var unconfirmedFailure: Throwable? = null
    ) : PlatformFundingStore {
        override suspend fun read(): PendingPlatformFunding? {
            readFailure?.let { throw it }
            return record
        }
        override suspend fun write(record: PendingPlatformFunding) = error("not used")
        override fun writeBlocking(record: PendingPlatformFunding) = error("not used")
        override suspend fun clear(id: String) = error("not used")
        override suspend fun markCompletionUnconfirmed(id: String) = error("not used")
        override suspend fun readCompletionUnconfirmed(): List<PendingPlatformFunding> {
            unconfirmedFailure?.let { throw it }
            return unconfirmed
        }
    }

    private fun fundingRecord(destination: Byte, remainder: Byte, outPointHex: String? = null) = PendingPlatformFunding(
        id = "f$destination",
        walletIdHex = walletIdHex,
        lockDuffs = 162_000L,
        destination = PlatformAddressBytes(0, ByteArray(20) { destination }),
        explicitCredits = 100_000_000L,
        remainder = PlatformAddressBytes(0, ByteArray(20) { remainder }),
        outPointHex = outPointHex
    )

    private fun hex20(b: Byte) = org.bitcoinj.core.Utils.HEX.encode(ByteArray(20) { b })

    // ── Plan §37: stop() must not wait forever on a bring-up parked in the native bind ──

    /**
     * Andrei, 2026-09-22 (SM-A536B, `12000017`): after a blockchain reset the
     * next bring-up entered `bindShielded` and the SDK parked it behind a
     * resumed wallet shield waiting indefinitely for a ChainLock. `stop()` then
     * waited on the bring-up lock forever, the blockchain service's onDestroy
     * never finished, and every later start refused itself for four hours.
     *
     * Pins the bound: with the bind parked, stop() returns within its timeout,
     * tears the Kotlin side down, and does NOT try to stop a sync loop that was
     * never started. When the SDK finally returns the bind, the abandoned
     * bring-up reports NOT ready and starts nothing; a fresh bring-up then
     * binds again and succeeds.
     */
    @Test
    fun stop_returnsWithinItsBound_whenTheBringUpIsParkedInTheNativeBind() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val source = readySource().apply { onBindSuspend = { gate.await() } }
        val service = service(source, stopLockTimeoutMs = 200)

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.bindCalls == 0) delay(10) }
        assertTrue("the bring-up is parked inside the bind", bringUp.isActive)

        val startedNs = System.nanoTime()
        withTimeout(5_000) { service.stop() }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
        assertTrue("stop() returned in ${elapsedMs}ms, well inside the 5 s the service gives a cleanup", elapsedMs < 4_000)
        assertEquals("nothing to stop natively: the loop is only started after the bind", 0, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        // The SDK returns the bind after the stop: the bring-up must be inert.
        gate.complete(Unit)
        assertFalse("an abandoned bring-up does not report ready", bringUp.await())
        assertEquals("…and does not start the sync loop", 0, source.startCalls)

        // The lock is free again; a fresh bring-up succeeds end to end.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.bindCalls)
        assertEquals(1, source.startCalls)
    }

    /**
     * Review, 2026-09-23: the generation guard covered configure/bind only. A
     * bring-up past that check could be parked in the native sync-loop start
     * when stop() timed out and tore the Kotlin side down; on return it
     * published ready and started the collectors over the teardown. The
     * fence now re-checks after the loop start and, when superseded, stops
     * the loop it started and declines.
     */
    @Test
    fun stop_supersedesABringUpParkedInTheNativeLoopStart_whichThenStopsTheLoopItStarted() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val source = readySource().apply { onStartSuspend = { gate.await() } }
        val service = service(source, stopLockTimeoutMs = 200)

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.startCalls == 0) delay(10) }
        assertEquals(1, source.bindCalls)

        withTimeout(5_000) { service.stop() } // times out on the lock, tears the Kotlin side down
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        gate.complete(Unit) // the native start returns into a superseded bring-up
        assertFalse("superseded: not ready", bringUp.await())
        assertEquals("…and the loop it started is stopped", 1, source.stopCalls)

        // Fresh bring-up afterwards is whole again.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.bindCalls)
        assertEquals(2, source.startCalls)
    }

    /**
     * Review, 2026-09-23: hasShieldedSupport()/boundWalletIdOrNull() call
     * ensureStarted(), which can bootstrap the SDK. A stop() in that interval
     * used to be absorbed by a generation snapshot taken later; the snapshot
     * is now taken first, so the bring-up aborts before it ever binds.
     */
    @Test
    fun stop_duringTheSdkBootstrapInterval_abortsTheBringUpBeforeItBinds() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val source = readySource().apply { onSupportSuspend = { gate.await() } }
        val service = service(source, stopLockTimeoutMs = 200)

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.supportCalls == 0) delay(10) }

        withTimeout(5_000) { service.stop() } // times out; the bring-up holds the lock inside the probe
        gate.complete(Unit)

        assertFalse(bringUp.await())
        assertEquals("never reached the bind", 0, source.bindCalls)
        assertEquals(0, source.startCalls)
        assertEquals(0, source.stopCalls)
    }

    /**
     * Review, 2026-09-24: the two-bring-up handoff. Bring-up #1 holds the lock
     * inside the native bind; #2 is queued on the lock; stop() bumps the
     * generation and starts polling. #1 returns superseded and releases; the
     * queued #2 wins the handoff over stop's tryLock and snapshots the
     * generation stop already produced; #2 then parks in ITS native bind and
     * stop times out. Without a second bump in the fallback, #2's snapshot
     * still matched and it went on to start the loop and publish ready over
     * the teardown.
     */
    @Test
    fun stop_fallbackAlsoSupersedesASecondBringUpThatTookTheLockDuringItsPoll() = runBlocking {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        var binds = 0
        val source = readySource().apply { onBindSuspend = { if (++binds == 1) gate1.await() else gate2.await() } }
        // stop() must still be POLLING when gate1 opens (~150 ms in). If it
        // timed out first, #2 would sample the generation after both bumps and
        // legitimately start — a scheduler-timing failure, not a bug. 2 s gives
        // a slow CI runner an order of magnitude of margin (review, 2026-09-28).
        val service = service(source, stopLockTimeoutMs = 2_000)

        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.bindCalls == 0) delay(10) } // #1 inside its bind
        val second = async(Dispatchers.Default) { service.ensureShieldedReady() } // #2 queued on the lock
        delay(50)
        val stop = async(Dispatchers.Default) { service.stop() } // polling for the lock
        delay(100)

        gate1.complete(Unit) // #1 returns superseded; the queued #2 takes the lock…
        withTimeout(5_000) { while (source.bindCalls < 2) delay(10) } // …and parks in its own bind
        assertFalse(first.await())
        withTimeout(5_000) { stop.await() } // times out on #2; fallback tears down
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        gate2.complete(Unit) // #2's native bind returns
        assertFalse("#2 snapshotted a generation the fallback has since moved past", second.await())
        assertEquals("no loop was ever started", 0, source.startCalls)

        // A genuinely new bring-up after the stop is whole.
        assertTrue(service.ensureShieldedReady())
        assertEquals(3, source.bindCalls)
        assertEquals(1, source.startCalls)
    }

    /**
     * Review, 2026-09-27: warmUpProver() is a suspend call AFTER the last
     * generation check. A stop() that timed out on the lock while it was
     * outstanding tore the Kotlin side down, and when warm-up returned the
     * bring-up published ready anyway, leaving the native loop running and
     * letting ensureShieldedReady() restart the collectors and the sweep over
     * the teardown. The fence now re-checks after warm-up: not ready, and the
     * loop it started is stopped.
     */
    @Test
    fun stop_supersedesABringUpParkedInTheProverWarmUp_whichThenStopsTheLoopAndDeclines() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var warmUps = 0
        val source = readySource().apply { onWarmUpSuspend = { if (++warmUps == 1) gate.await() } }
        val service = service(source, stopLockTimeoutMs = 200)

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.warmUpCalls == 0) delay(10) }
        assertEquals("the loop was started before the warm-up", 1, source.startCalls)
        assertTrue("the bring-up is parked inside the warm-up", bringUp.isActive)

        // Times out on the lock and runs its fallback to completion BEFORE warm-up returns.
        withTimeout(5_000) { service.stop() }
        assertEquals("the fallback cannot reach the loop", 0, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        gate.complete(Unit) // warm-up returns into a superseded bring-up
        assertFalse("superseded during warm-up: not ready", bringUp.await())
        assertEquals("…and the loop it started is stopped", 1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        // A later stop has nothing ready and touches the SDK no further.
        service.stop()
        assertEquals(1, source.stopCalls)

        // A fresh bring-up afterwards is whole again.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.bindCalls)
        assertEquals(2, source.startCalls)
        assertEquals(2, source.warmUpCalls)
    }

    /**
     * Review, 2026-09-27 (second pass): no generation check can close the
     * window AFTER the last one. A bring-up that published ready and passed
     * its final verify can still stall holding the lock (a slow log write);
     * a stop() that times out then clears the latch but cannot reach the
     * native loop, and before the fix nothing owed that loop a stop — later
     * stops skipped native cleanup because the latch was already null. The
     * fallback now records the stop as owed and the holder pays it on release.
     */
    @Test
    fun stop_fallbackAfterTheFinalCheck_leavesTheNativeStopOwed_andTheReleasingBringUpPaysIt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var parked = false
        var commits = 0
        val source = readySource()
        val service = service(source, stopLockTimeoutMs = 200, afterReadyCommitted = {
            if (++commits == 1) {
                parked = true
                gate.await()
            }
        })

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (!parked) delay(10) }
        assertEquals("the loop is running before the stall", 1, source.startCalls)

        // Times out on the lock and completes BEFORE the bring-up resumes.
        withTimeout(5_000) { service.stop() }
        assertEquals("the fallback cannot reach the loop itself", 0, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        gate.complete(Unit) // the stalled bring-up resumes past every check
        assertFalse("a bring-up whose stop was paid on release does not report ready", bringUp.await())
        assertEquals("…and the native loop it started is stopped", 1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        // The debt is paid once: a later stop has nothing to do.
        service.stop()
        assertEquals(1, source.stopCalls)

        // A fresh bring-up afterwards is whole and stays up.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.startCalls)
        assertEquals(1, source.stopCalls)
        service.stop()
        assertEquals("an uncontended stop still stops the loop", 2, source.stopCalls)
    }

    /**
     * Review, 2026-09-28: a queued bring-up sampled its generation only AFTER
     * paying an owed stop, and that payment suspends in the native stop. A
     * second stop that timed out during the drain was absorbed: the bring-up
     * sampled its bumped generation, bound, started a replacement loop,
     * published ready, paid the second debt on release — stopping that loop —
     * and still returned true over the teardown. The sample now precedes the
     * drain, so the pass sees it was superseded and never binds.
     */
    @Test
    fun stop_timingOutDuringAQueuedBringUpsOwedStopDrain_supersedesThatBringUp() = runBlocking {
        val commitGate = CompletableDeferred<Unit>()
        val stopGate = CompletableDeferred<Unit>()
        var parked = false
        var commits = 0
        var stops = 0
        val source = readySource().apply { onStopSuspend = { if (++stops == 1) stopGate.await() } }
        val service = service(source, stopLockTimeoutMs = 200, afterReadyCommitted = {
            if (++commits == 1) {
                parked = true
                commitGate.await()
            }
        })

        // #1 holds the lock past its last check; stop A times out and leaves #1's loop stop owed.
        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (!parked) delay(10) }
        withTimeout(5_000) { service.stop() }
        assertEquals(0, source.stopCalls)

        // #2 queues on the lock. UNDISPATCHED runs it synchronously up to its
        // first suspension, which is lock.lock() — so it is provably queued
        // before #1 releases, and Mutex.unlock() hands the lock straight to it.
        val second = async(start = CoroutineStart.UNDISPATCHED) { service.ensureShieldedReady() }
        assertTrue(second.isActive)

        commitGate.complete(Unit) // #1 resumes; its release hands the lock to #2, which pays A's debt…
        withTimeout(5_000) { while (source.stopCalls == 0) delay(10) } // …and suspends in that native stop
        assertFalse("#1 was superseded by stop A", first.await())

        withTimeout(5_000) { service.stop() } // stop B times out against #2's drain
        stopGate.complete(Unit)

        assertFalse("#2 sampled before the drain, so stop B supersedes it", second.await())
        assertEquals("#2 never bound", 1, source.bindCalls)
        assertEquals("…never started a replacement loop", 1, source.startCalls)
        assertEquals("only #1's loop was stopped", 1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        // A fresh bring-up afterwards is whole.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.startCalls)
    }

    /**
     * Review, 2026-09-28 (second pass): the fallback's Kotlin teardown used no
     * ownership check. If it paused after its final bump, a bring-up that
     * sampled after that bump could bind, start and publish; the teardown
     * then cleared that NEWER runtime's latch while the generation-scoped
     * debt rightly spared its loop — a loop running with no readiness. The
     * teardown is now scoped to runtimes older than the stop, atomically with
     * publication.
     */
    @Test
    fun stop_fallbackPausedAfterItsBump_leavesANewerBringUpsReadinessAndLoopIntact() = runBlocking {
        val bindGate = CompletableDeferred<Unit>()
        val fallbackGate = CompletableDeferred<Unit>()
        var binds = 0
        var fallbackParked = false
        val source = readySource().apply { onBindSuspend = { if (++binds == 1) bindGate.await() } }
        val service = service(source, stopLockTimeoutMs = 200, afterStopFallbackBump = {
            fallbackParked = true
            fallbackGate.await()
        })

        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.bindCalls == 0) delay(10) } // #1 parked in its bind
        val stop = async(Dispatchers.Default) { service.stop() }
        withTimeout(5_000) { while (!fallbackParked) delay(10) } // timed out, bumped, paused before teardown

        bindGate.complete(Unit)
        assertFalse("#1 is older than the stop", first.await())

        // A bring-up that sampled after the stop's final bump completes in the pause.
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.bindCalls)
        assertEquals(1, source.startCalls)

        fallbackGate.complete(Unit) // the paused fallback resumes its teardown
        withTimeout(5_000) { stop.await() }

        // The newer runtime is untouched: still ready (no re-bind), loop not stopped.
        assertTrue(service.ensureShieldedReady())
        assertEquals("still ready: no re-bind", 2, source.bindCalls)
        assertEquals("its loop was not stopped", 0, source.stopCalls)

        // An ordinary stop still takes it down.
        service.stop()
        assertEquals(1, source.stopCalls)
    }

    /**
     * Review, 2026-09-28 (third pass): a queued bring-up pays an owed stop in
     * its CALLER's context. Cancelled there before the native stop ran — the
     * SDK dispatches it through withContext(Dispatchers.IO), which a
     * cancelled caller skips — the debt and the loop ownership were both
     * already cleared, so every later stop() returned early with the native
     * loop still running. The payment is now non-cancellable and the markers
     * are cleared only after it.
     */
    @Test
    fun cancellingAQueuedBringUpDuringItsOwedStopDrain_stillStopsTheNativeLoop() = runBlocking {
        val commitGate = CompletableDeferred<Unit>()
        val stopGate = CompletableDeferred<Unit>()
        var parked = false
        var commits = 0
        var stops = 0
        val source = readySource().apply {
            onStopSuspend = { if (++stops == 1) stopGate.await() }
            // The real SDK calls suspend on IO and observe cancellation; the fake's must too.
            onSupportSuspend = { yield() }
        }
        val service = service(source, stopLockTimeoutMs = 200, afterReadyCommitted = {
            if (++commits == 1) {
                parked = true
                commitGate.await()
            }
        })

        // #1 is past its last check with the loop running; stop A times out and records the debt.
        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (!parked) delay(10) }
        withTimeout(5_000) { service.stop() }
        assertTrue(source.nativeLoopRunning)

        // #2 is queued on the lock (UNDISPATCHED: provably before #1 releases) and so pays the debt.
        val second = async(start = CoroutineStart.UNDISPATCHED) { service.ensureShieldedReady() }
        commitGate.complete(Unit)
        withTimeout(5_000) { while (source.stopCalls == 0) delay(10) } // #2 is inside the native stop
        first.await()

        second.cancel() // the caller's scope goes away mid-drain
        stopGate.complete(Unit)
        second.join()

        assertFalse("the native loop was stopped despite the cancellation", source.nativeLoopRunning)
        assertEquals(1, source.stopCalls)

        // Nothing left owed or owned: a later stop has nothing to do, and a fresh bring-up is whole.
        service.stop()
        assertEquals(1, source.stopCalls)
        assertTrue(service.ensureShieldedReady())
        assertTrue(source.nativeLoopRunning)
    }

    /**
     * Review, 2026-09-28 (adversarial pass): a queued bring-up cancelled AFTER
     * the lock was handed to it. Mutex's prompt-cancellation path releases the
     * lock itself, skipping releaseLock(), and the previous holder's handoff
     * had already lost its tryLock to that handoff — so a debt recorded by a
     * timed-out stop sat unpaid with the lock free and the old loop running.
     */
    @Test
    fun aQueuedBringUpCancelledAfterTheLockHandoff_stillPaysTheOwedStop() = runBlocking {
        val commitGate = CompletableDeferred<Unit>()
        var parked = false
        var commits = 0
        val source = readySource()
        val service = service(source, stopLockTimeoutMs = 200, afterReadyCommitted = {
            if (++commits == 1) {
                parked = true
                commitGate.await()
            }
        })

        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (!parked) delay(10) }
        withTimeout(5_000) { service.stop() } // times out: the debt against #1's loop
        assertTrue(source.nativeLoopRunning)

        // #2 queues on the lock; it resumes on THIS thread's event loop, which
        // stays blocked below, so the handoff lands but #2 cannot run yet.
        val second = async(start = CoroutineStart.UNDISPATCHED) { service.ensureShieldedReady() }
        commitGate.complete(Unit)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!first.isCompleted && System.nanoTime() < deadline) Thread.sleep(5) // blocking on purpose
        assertTrue("#1 released: the lock is now #2's", first.isCompleted)

        second.cancel()
        second.join()

        assertFalse("the owed stop was paid on the cancelled acquisition", source.nativeLoopRunning)
        assertEquals(1, source.stopCalls)
    }

    /**
     * Review, 2026-09-28 (adversarial pass): the sweep was launched after the
     * lock was released and never tracked, so a sweep in flight when a stop
     * ran went on to resume wallet shields after that stop. Teardown now
     * cancels it.
     */
    @Test
    fun stop_cancelsAPendingWalletShieldSweepInFlight() = runBlocking {
        val sweepGate = CompletableDeferred<Unit>()
        val sweepFinished = CompletableDeferred<Unit>()
        var sweepEntered = false
        var sweepContinuedAfterStop = false
        val source = readySource().apply {
            onShieldLocksSuspend = {
                sweepEntered = true
                try {
                    sweepGate.await()
                    sweepContinuedAfterStop = true
                } finally {
                    // Signalled on BOTH outcomes, so the assertion below waits
                    // for the sweep to end instead of for a fixed delay.
                    sweepFinished.complete(Unit)
                }
            }
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = config(true),
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (!sweepEntered) delay(10) }

            service.stop()
            sweepGate.complete(Unit)
            withTimeout(5_000) { sweepFinished.await() }

            assertFalse("the sweep did not outlive the stop", sweepContinuedAfterStop)
        } finally {
            sweepScope.cancel()
        }
    }

    /** A failed native stop keeps the loop's ownership, so the next stop() retries instead of returning early. */
    @Test
    fun aFailedNativeStop_isRetriedByTheNextStop() = runBlocking {
        var failNext = true
        val source = readySource().apply {
            onStopSuspend = { if (failNext) { failNext = false; throw IllegalStateException("sdk stop failed") } }
        }
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        service.stop()
        assertTrue("the failed stop left the loop running", source.nativeLoopRunning)

        service.stop()
        assertEquals("retried", 2, source.stopCalls)
        assertFalse(source.nativeLoopRunning)
    }

    /**
     * QA 12.0.1-qa01 (Andrei, 2026-10-27): a stop() during a long pass timed
     * out in the SDK's quiesce, which latches the quiescing gate until a later
     * stop succeeds and makes `isShieldedSyncRunning()` read false. The next
     * bring-up used to start the loop over the latch and report ready with no
     * pass ever running again. It must retry the native stop FIRST.
     */
    @Test
    fun bringUp_retriesAFailedNativeStop_beforeStartingTheLoop() = runBlocking {
        val source = readySource().apply { stopTimeoutsRemaining = 1 }
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        service.stop()
        assertTrue("the timed-out quiesce latched the gate", source.quiesceLatched)
        assertFalse("…and the SDK reports no loop", source.syncRunning)
        source.events.clear()

        assertTrue(service.ensureShieldedReady())
        assertEquals("the failed stop was retried", 2, source.stopCalls)
        assertEquals(2, source.startCalls)
        val stopAt = source.events.indexOf("stop")
        val startAt = source.events.indexOf("start")
        assertTrue("the retry ran before the start: ${source.events}", stopAt in 0 until startAt)
        assertFalse("the retry cleared the latch", source.quiesceLatched)
        assertEquals("no loop was started over the latch", 0, source.startsWhileLatched)
    }

    /**
     * When the bring-up's retry of a failed native stop fails too, the latch
     * is still closed: the bring-up must neither start the loop nor report
     * ready, and must keep the ownership so the next trigger retries — which
     * recovers once a stop succeeds.
     */
    @Test
    fun bringUp_whoseStopRetryFailsToo_doesNotReportReady_andTheNextTriggerRecovers() = runBlocking {
        val source = readySource().apply { stopTimeoutsRemaining = 2 }
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        service.stop()
        assertTrue(source.quiesceLatched)

        assertFalse("not ready over a loop that cannot sync", service.ensureShieldedReady())
        assertEquals("the retry was attempted", 2, source.stopCalls)
        assertEquals("…and no loop was started", 1, source.startCalls)
        assertEquals(0, source.startsWhileLatched)
        assertTrue(source.quiesceLatched)

        assertTrue("the next trigger recovers", service.ensureShieldedReady())
        assertEquals("…by retrying the stop once more", 3, source.stopCalls)
        assertEquals(2, source.startCalls)
        assertFalse(source.quiesceLatched)
        assertEquals(0, source.startsWhileLatched)
    }

    /**
     * Review (PR 1651): the owed-stop drain clears its debt whether or not the
     * native stop succeeded, but a failed stop keeps the stale loop ownership.
     * A queued bring-up that pays a timed-out stop's debt and fails — the
     * quiesce latched — must then retry that retained ownership before it
     * binds a loop; when the retry fails as well, it neither starts the loop
     * nor reports ready, and a later trigger retries and recovers.
     */
    @Test
    fun bringUp_whoseOwedStopDrainFails_doesNotStartOrReportReady_andTheNextTriggerRecovers() = runBlocking {
        val commitGate = CompletableDeferred<Unit>()
        var parked = false
        var commits = 0
        // One timeout for the owed-stop drain, one for the bring-up's own retry.
        val source = readySource().apply { stopTimeoutsRemaining = 2 }
        val service = service(source, stopLockTimeoutMs = 200, afterReadyCommitted = {
            if (++commits == 1) {
                parked = true
                commitGate.await()
            }
        })

        // #1 is past its last check with the loop running; stop A times out and records the debt.
        val first = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (!parked) delay(10) }
        withTimeout(5_000) { service.stop() }
        assertEquals("the fallback cannot reach the loop", 0, source.stopCalls)
        source.events.clear()

        // #2 is queued on the lock (UNDISPATCHED: provably before #1 releases), so it pays the debt.
        val second = async(start = CoroutineStart.UNDISPATCHED) { service.ensureShieldedReady() }
        assertTrue(second.isActive)
        commitGate.complete(Unit)
        assertFalse("#1 was superseded by stop A", first.await())

        assertFalse("not ready over a loop that cannot sync", second.await())
        assertEquals(
            "the drain's stop failed, then the bring-up retried the retained ownership and failed again",
            listOf("stop", "stopFailed", "support", "bound", "stop", "stopFailed"),
            source.events
        )
        assertEquals("…and no loop was started", 1, source.startCalls)
        assertEquals("…nor bound", 1, source.bindCalls)
        assertEquals(0, source.startsWhileLatched)
        assertTrue(source.quiesceLatched)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        assertTrue("the next trigger recovers", service.ensureShieldedReady())
        assertEquals("…by retrying the stop once more", 3, source.stopCalls)
        assertEquals("…and starting exactly one loop", 2, source.startCalls)
        assertFalse(source.quiesceLatched)
        assertEquals(0, source.startsWhileLatched)
    }

    /**
     * Pre-review, 2026-10-27: the bring-up's retry of a failed native stop
     * suspends (up to the SDK's quiesce budget). A stop() that times out on the
     * lock meanwhile tears the Kotlin side down; when the retry then SUCCEEDS,
     * the abandoned bring-up used to go on into configure and the native bind —
     * which can park indefinitely (plan §37.2) — after that teardown. It must
     * re-check for a stop right after the retry and decline without touching
     * the SDK again; the next trigger then brings up normally.
     */
    @Test
    fun bringUp_supersededDuringTheStopRetry_declinesBeforeTheBind_andTheNextTriggerRecovers() = runBlocking {
        val retryGate = CompletableDeferred<Unit>()
        var stops = 0
        val source = readySource().apply {
            stopTimeoutsRemaining = 1
            onStopSuspend = { if (++stops == 2) retryGate.await() }
        }
        val service = service(source, stopLockTimeoutMs = 200)
        assertTrue(service.ensureShieldedReady())
        service.stop() // fails in the quiesce: the stale ownership stays
        assertTrue(source.quiesceLatched)

        // The next bring-up retries that stop and is parked inside it.
        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.stopCalls < 2) delay(10) }
        assertTrue("the bring-up is parked inside the stop retry", bringUp.isActive)

        val startedNs = System.nanoTime()
        withTimeout(5_000) { service.stop() }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
        assertTrue("stop() returned in ${elapsedMs}ms, within its bound", elapsedMs < 4_000)
        assertEquals("the fallback cannot reach the loop", 2, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        source.events.clear()

        retryGate.complete(Unit) // the retry succeeds into a superseded bring-up
        assertFalse("superseded: not ready", bringUp.await())
        assertEquals("no configure, bind, start or extra stop after the retry", emptyList<String>(), source.events)
        assertFalse("the retry cleared the latch", source.quiesceLatched)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        assertTrue("the next trigger brings up normally", service.ensureShieldedReady())
        assertEquals("…without stopping anything again", 2, source.stopCalls)
        assertEquals(2, source.bindCalls)
        assertEquals(2, source.startCalls)
        assertEquals(0, source.startsWhileLatched)
    }

    /**
     * configureShielded() suspends in a native call too. A stop() that times out
     * on the lock while the bring-up is parked there tears the Kotlin side down;
     * the bring-up must re-check for a stop after the configure and decline
     * before the native bind (which can park indefinitely, plan §37.2) — no
     * bind, no loop start. The next trigger then brings up normally.
     */
    @Test
    fun bringUp_supersededDuringConfigure_skipsTheBind_andTheNextTriggerRecovers() = runBlocking {
        val configureGate = CompletableDeferred<Unit>()
        var configures = 0
        val source = readySource().apply {
            onConfigureSuspend = { if (++configures == 1) configureGate.await() }
        }
        val service = service(source, stopLockTimeoutMs = 200)

        val bringUp = async(Dispatchers.Default) { service.ensureShieldedReady() }
        withTimeout(5_000) { while (source.configureCalls == 0) delay(10) }
        assertTrue("the bring-up is parked inside the configure", bringUp.isActive)

        withTimeout(5_000) { service.stop() } // times out on the lock, tears the Kotlin side down
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        source.events.clear()

        configureGate.complete(Unit) // the native configure returns into a superseded bring-up
        assertFalse("superseded: not ready", bringUp.await())
        assertEquals("no bind or start after the configure", emptyList<String>(), source.events)
        assertEquals(0, source.bindCalls)
        assertEquals(0, source.startCalls)
        assertEquals("nothing was started, so nothing to stop", 0, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        assertTrue("the next trigger brings up normally", service.ensureShieldedReady())
        assertEquals(2, source.configureCalls)
        assertEquals(1, source.bindCalls)
        assertEquals(1, source.startCalls)
        assertEquals(0, source.stopCalls)
    }

    /**
     * MO-975 (Andrei, 12.0.1-qa03): a wallet created from a stale onboarding
     * screen replaced the previous one without a reset. SdkWalletBinder
     * removed the old SDK wallet and bound the new one, but nothing stopped
     * the shielded runtime, which stayed latched on the removed wallet: the
     * invite claim's ensureShieldedReady() said ready, and the claim then
     * found "no bound shielded sub-wallet for the claimer". Ready must mean
     * ready on the wallet bound now.
     */
    @Test
    fun bringUp_afterTheBoundWalletChanged_restartsOnTheNewWallet() = runBlocking {
        val newWalletIdHex = "cd".repeat(32)
        var bound = walletIdHex
        val source = FakeSource(hasSupport = true, boundWalletId = { bound })
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        assertEquals(1, source.bindCalls)

        bound = newWalletIdHex // the replacement wallet is bound; nobody called stop()
        source.syncRunning = true // the old wallet's loop is still running

        // One call does the whole switch: a screen that asks once (the
        // shielded transfer/send view models) must get the new runtime.
        assertTrue(service.ensureShieldedReady())
        assertEquals("the old loop was stopped", 1, source.stopCalls)
        assertEquals("re-bound on the new wallet", 2, source.bindCalls)
        assertArrayEquals(ByteArray(32) { 0xcd.toByte() }, source.lastBoundWallet)
        assertEquals("a replacement loop was started, not the stopped one adopted", 2, source.startCalls)

        assertTrue("now ready on the new wallet: no further rebind", service.ensureShieldedReady())
        assertEquals(2, source.bindCalls)
        assertEquals(1, source.stopCalls)
    }

    /**
     * Pre-review: the old wallet's stop times out during the wallet change.
     * The ownership it kept was at the CURRENT generation, so the failed-stop
     * retry skipped it and the next bring-up started a loop over the SDK's
     * latched quiescing gate — "ready" but never syncing. The failed stop must
     * be retried, and no loop started while the gate is latched.
     */
    @Test
    fun bringUp_afterTheBoundWalletChanged_retriesAFailedStopBeforeStarting() = runBlocking {
        var bound = walletIdHex
        val source = FakeSource(hasSupport = true, boundWalletId = { bound })
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        bound = "cd".repeat(32)
        source.syncRunning = true
        source.stopTimeoutsRemaining = 1

        // The same pass retries the failed stop before it starts a loop.
        assertTrue(service.ensureShieldedReady())
        assertEquals("the failed stop was retried", 2, source.stopCalls)
        assertEquals("no loop started over the latched gate", 0, source.startsWhileLatched)
        assertArrayEquals(ByteArray(32) { 0xcd.toByte() }, source.lastBoundWallet)
    }

    /** The old wallet's loop cannot be stopped at all: no loop starts over the latched gate, and nothing reports ready. */
    @Test
    fun bringUp_afterTheBoundWalletChanged_whileTheStopKeepsFailing_startsNothing() = runBlocking {
        var bound = walletIdHex
        val source = FakeSource(hasSupport = true, boundWalletId = { bound })
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        bound = "cd".repeat(32)
        source.syncRunning = true
        source.stopTimeoutsRemaining = 2

        assertFalse(service.ensureShieldedReady())
        assertEquals("the switch's stop and the in-pass retry", 2, source.stopCalls)
        assertEquals(0, source.startsWhileLatched)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
    }

    /**
     * Pre-review: mid-replacement both SDK wallets exist, so the bound wallet
     * reads as unknown (and stays so if pruning the orphan fails). The old
     * wallet's runtime must not stay published to existing subscribers — its
     * READY status and balance would be shown for the replacement wallet — so
     * it ends like a stop(), and comes back up once a wallet is bound.
     */
    @Test
    fun ensureReady_whileTheBoundWalletIsUnknown_withdrawsTheOldRuntime() = runBlocking {
        var bound: String? = walletIdHex
        val source = FakeSource(hasSupport = true, boundWalletId = { bound })
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        bound = null
        assertFalse(service.ensureShieldedReady())
        assertEquals(1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        bound = walletIdHex
        assertTrue(service.ensureShieldedReady())
        assertEquals("brought up afresh", 2, source.bindCalls)
    }

    /**
     * PR #1700 review: when reading the binding throws (SDK startup or the
     * wallet-manager lookup failing), the old runtime is withdrawn as for an
     * unknown binding, not left publishing READY.
     */
    @Test
    fun ensureReady_whenTheBindingReadThrows_withdrawsTheOldRuntime() = runBlocking {
        var failRead = false
        val source = FakeSource(
            hasSupport = true,
            boundWalletId = { if (failRead) throw IllegalStateException("wallet manager unavailable") else walletIdHex }
        )
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        failRead = true
        assertFalse(service.ensureShieldedReady())
        assertEquals(1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)

        failRead = false
        assertTrue(service.ensureShieldedReady())
        assertEquals("brought up afresh", 2, source.bindCalls)
    }

    /** Regression: after a stop that succeeded, the next bring-up issues no extra native stop. */
    @Test
    fun bringUp_afterASuccessfulStop_issuesNoExtraNativeStop() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        service.stop()
        assertEquals(1, source.stopCalls)

        assertTrue(service.ensureShieldedReady())
        assertEquals("no stop beyond the one stop() issued", 1, source.stopCalls)
        assertEquals(2, source.startCalls)
    }

    /**
     * A bring-up that threw after starting its loop leaves the ownership at its
     * OWN generation with no stop since; the next bring-up must not stop that
     * loop needlessly — it adopts or starts as before.
     */
    @Test
    fun bringUp_doesNotStopALoopOwnedByTheCurrentGeneration() = runBlocking {
        var failStart = true
        val source = readySource().apply {
            onStart = { if (failStart) { failStart = false; throw IllegalStateException("start failed after the loop began") } }
        }
        val service = service(source)
        assertFalse(service.ensureShieldedReady())

        assertTrue(service.ensureShieldedReady())
        assertEquals("no stop: nothing meant this loop to end", 0, source.stopCalls)
    }

    /**
     * A loop the service started must be stopped by the next stop() even when
     * the ready latch was never published. Here the native start throws after
     * the loop is already up; before the ownership flag, stop() saw a null
     * latch and returned without touching the SDK, leaving the loop orphaned.
     */
    @Test
    fun stop_stopsALoopFromAFailedBringUp_evenWithTheLatchNeverPublished() = runBlocking {
        val source = readySource().apply { onStart = { throw IllegalStateException("start failed after the loop began") } }
        val service = service(source)

        assertFalse(service.ensureShieldedReady())
        assertEquals(1, source.startCalls)
        assertEquals(0, source.stopCalls)

        service.stop()
        assertEquals("the orphaned loop is stopped", 1, source.stopCalls)
        service.stop()
        assertEquals("…once", 1, source.stopCalls)
    }

    /** The uncontended path is unchanged: stop under the lock, and the native loop IS stopped. */
    @Test
    fun stop_uncontended_stillStopsTheNativeLoopUnderTheLock() = runBlocking {
        val source = readySource()
        val service = service(source, stopLockTimeoutMs = 200)
        assertTrue(service.ensureShieldedReady())
        assertEquals(1, source.startCalls)

        service.stop()

        assertEquals(1, source.stopCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        // Idempotent: a second stop with nothing ready touches the SDK no further.
        service.stop()
        assertEquals(1, source.stopCalls)
    }

    // ── Inertness: flag off means NOTHING touches the SDK ─────────────────

    @Test
    fun flagOff_everyEntryPoint_isInert() = runBlocking {
        val source = readySource()
        val service = service(source, enabled = false)

        assertFalse(service.ensureShieldedReady())
        assertEquals(Dash.ZERO, service.observeShieldedBalance().first())
        assertTrue(service.observeShieldedActivity().first().isEmpty())
        assertNull(service.shieldedReceiveAddress())
        assertTrue(service.shieldFromCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertTrue(
            service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.NotBroadcast
        )
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertTrue(service.withdrawToCore("XyZ", Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertFalse(service.isWalletShieldingAvailable())
        assertEquals(0, service.resumePendingWalletShields())
        service.stop()

        assertEquals(0, source.interactions())
        assertTrue(source.events.isEmpty())
    }

    @Test
    fun flagReadFailure_isTreatedAsOff() = runBlocking {
        val source = readySource()
        val service = service(source, enabled = null)

        assertFalse(service.ensureShieldedReady())
        assertTrue(service.shieldFromCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.interactions())
    }

    // ── Lifecycle decision table ──────────────────────────────────────────

    @Test
    fun ensureReady_noShieldedSupport_isFalse_withoutConfigureOrBind() = runBlocking {
        val source = FakeSource(hasSupport = false, boundWalletId = { walletIdHex })
        assertFalse(service(source).ensureShieldedReady())
        assertEquals(0, source.configureCalls + source.bindCalls + source.startCalls)
    }

    @Test
    fun ensureReady_walletNotBound_isFalse_withoutConfigureOrBind() = runBlocking {
        val source = FakeSource(hasSupport = true, boundWalletId = { null })
        assertFalse(service(source).ensureShieldedReady())
        assertEquals(0, source.configureCalls + source.bindCalls + source.startCalls)
    }

    @Test
    fun ensureReady_happyPath_configuresBindsStartsWarms_inOrder() = runBlocking {
        val source = readySource()
        assertTrue(service(source).ensureShieldedReady())

        assertEquals(
            listOf("support", "bound", "configure", "bind", "isRunning", "start", "warmUp"),
            source.events
        )
        assertEquals(dbPath, source.lastDbPath)
        assertArrayEquals(walletIdBytes, source.lastBoundWallet)
        assertEquals(listOf(0), source.lastBoundAccounts)
    }

    @Test
    fun ensureReady_syncAlreadyRunning_doesNotStartAgain() = runBlocking {
        val source = readySource().apply { syncRunning = true }
        assertTrue(service(source).ensureShieldedReady())
        assertEquals(0, source.startCalls)
    }

    @Test
    fun ensureReady_secondCall_latches_withoutRepeatingBringUp() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertTrue(service.ensureShieldedReady())
        assertTrue(service.ensureShieldedReady())

        assertEquals(1, source.configureCalls)
        assertEquals(1, source.bindCalls)
        assertEquals(1, source.startCalls)
    }

    @Test
    fun ensureReady_configureFailure_isFalse_andRetrySucceeds() = runBlocking {
        val source = readySource()
        var failNext = true
        source.onConfigure = { if (failNext) throw DashSdkError.InvalidState("db path locked") }
        val service = service(source)

        assertFalse(service.ensureShieldedReady())
        assertEquals(0, source.bindCalls)

        failNext = false
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.configureCalls)
        assertEquals(1, source.bindCalls)
        assertEquals(1, source.startCalls)
    }

    @Test
    fun ensureReady_warmUpFailure_doesNotBlockReadiness() = runBlocking {
        val source = readySource()
        var warmUpFailed = false
        val service = ShieldedBalanceServiceImpl(
            source = object : ShieldedSource by source {
                override suspend fun warmUpProver() {
                    warmUpFailed = true
                    throw DashSdkError.InternalError("prover init failed")
                }
            },
            dashPayConfig = config(true),
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        assertTrue(service.ensureShieldedReady())
        assertTrue(warmUpFailed)
    }

    @Test
    fun stop_stopsSyncAndDropsLatch_thenRebindWorks() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertTrue(service.ensureShieldedReady())
        service.stop()
        assertEquals(1, source.stopCalls)
        assertEquals(Dash.ZERO, service.observeShieldedBalance().first())

        assertTrue(service.ensureShieldedReady())
        assertEquals(2, source.configureCalls)
        assertEquals(2, source.bindCalls)
    }

    @Test
    fun stop_whenNeverReady_isNoOp() = runBlocking {
        val source = readySource()
        service(source).stop()
        assertEquals(0, source.stopCalls)
    }

    // ── Reads: balance + activity flows ───────────────────────────────────

    @Test
    fun balanceFlow_zeroBeforeReady_thenSumsUnspentNotesFloored() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertEquals(Dash.ZERO, service.observeShieldedBalance().first())

        source.notesFlow.value = listOf(
            note(value = 150_000_000_000L), // 1.5 DASH in credits
            note(value = 1_999L) // sub-duff dust: floors to 1 duff
        )
        assertTrue(service.ensureShieldedReady())

        // 150_000_001_999 credits / 1000 = 150_000_001 duffs.
        assertEquals(Dash(150_000_001L), service.observeShieldedBalance().first())
    }

    /**
     * A bind also binds and scans the account of every identity the wallet holds; its notes are
     * the Identity Shielded balance, not the wallet's (an ordinary send cannot spend them).
     */
    @Test
    fun balanceFlow_leavesOutIdentityAccountNotes() = runBlocking {
        val source = readySource()
        val service = service(source)
        source.notesFlow.value = listOf(
            note(value = 150_000_000_000L),
            note(value = 70_000_000_000L, nullifierSeed = 9, accountIndex = IDENTITY_ACCOUNT)
        )
        assertTrue(service.ensureShieldedReady())

        assertEquals(Dash(150_000_000L), service.observeShieldedBalance().first())
    }

    /** The funding-note gate counts the wallet's own notes only, as a spend from it can. */
    @Test
    fun fundingNoteGate_leavesOutIdentityAccountNotes() = runBlocking {
        val source = readySource()
        val service = service(source)
        source.anchoredNotes = listOf(
            note(value = 10_000_000_000L, accountIndex = IDENTITY_ACCOUNT),
            note(value = 5_000_000_000L, nullifierSeed = 9)
        )
        assertTrue(service.ensureShieldedReady())

        assertFalse(service.isFundingNoteAnchoredForDenomination(Dash.parse("0.1")))
        assertTrue(service.isFundingNoteAnchoredForDenomination(Dash.parse("0.05")))
    }

    // ── Identity Shielded balance (MO-1242) ───────────────────────────────

    private val ownIdentityBase58: String = org.bitcoinj.core.Base58.encode(ByteArray(32) { 3 })

    /**
     * The sweep scope for Identity Shielded tests that need sync passes: the reader re-reads on
     * the passes each session's settlement collector re-publishes, which runs only with a scope.
     */
    private val identityScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @org.junit.After
    fun cancelIdentityScope() {
        identityScope.cancel()
    }

    /** Collect [flow] until [predicate] holds for the last value; returns every value seen. */
    private suspend fun <T> collectUntil(flow: Flow<T>, predicate: (List<T>) -> Boolean): List<T> {
        val values = java.util.Collections.synchronizedList(mutableListOf<T>())
        coroutineScope {
            val job = launch(Dispatchers.Default) { flow.collect { values += it } }
            withTimeout(5_000) { while (!predicate(values.toList())) delay(5) }
            job.cancel()
        }
        return values.toList()
    }

    @Test
    fun reviewShieldedTip_runtimeNotReady_isUnknown_andAsksTheSdkNothing() = runBlocking {
        val source = readySource()
        val service = service(source, enabled = false)

        assertNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", ownIdentityBase58))
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun reviewShieldedTip_aRuntimeNotYetReady_isUnknown_andIsNeverBroughtUp() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", ownIdentityBase58))
        assertEquals("no bind from a review", 0, source.bindCalls)
        assertEquals("no sync loop from a review", 0, source.startCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun reviewShieldedTip_afterAStop_isUnknown_andDoesNotRestartTheRuntime() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        service.stop()

        assertNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", ownIdentityBase58))
        assertEquals(1, source.bindCalls)
        assertEquals(1, source.startCalls)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun reviewShieldedTip_passesTheReadyWalletAndTheContactId_andReturnsTheReview() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        val bindsBefore = source.bindCalls

        val result = service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", ownIdentityBase58)

        assertNotNull(result)
        assertEquals(walletIdHex, result?.walletIdHex)
        assertFalse(result?.review?.unresolved ?: true)
        val call = source.tipReviews.single()
        assertArrayEquals(ByteArray(32) { 0xab.toByte() }, call.walletId)
        assertEquals("bob", call.username)
        assertArrayEquals(org.bitcoinj.core.Base58.decode(ownIdentityBase58), call.contactIdentityId)
        assertEquals("Shielded is reviewed from account 0", ShieldedTipSource.Account(0), call.tipSource)
        assertEquals("the review binds nothing", bindsBefore, source.bindCalls)
    }

    // ── sendShieldedTip (MO-1247) ────────────────────────────────────────────

    private suspend fun tipRequest(
        service: ShieldedBalanceServiceImpl,
        source: ShieldedPaySource = ShieldedPaySource.SHIELDED,
        contactId: String? = null,
        planWalletIdHex: String = walletIdHex,
        reviewSource: ShieldedPaySource = source
    ): ShieldedTipSendRequest {
        val review = checkNotNull(service.reviewShieldedTip(reviewSource, "bob", contactId))
        val plan = ShieldedSpendPlan.Planned(sdkTransferPlan(feeCredits = 1_000, recipientCredits = 5_000_000), planWalletIdHex)
        return ShieldedTipSendRequest(source, "bob", contactId, review, plan)
    }

    @Test
    fun sendShieldedTip_shielded_sendsThePlanBoundTipFromAccountZero_toTheReviewedRecipient() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service, contactId = ownIdentityBase58)

        assertEquals(ShieldedTipSendResult.Sent, service.sendShieldedTip(request))

        val sent = source.sentTips.single()
        assertArrayEquals(ByteArray(32) { 0xab.toByte() }, sent.walletId)
        assertEquals(ShieldedTipSource.Account(0), sent.tipSource)
        assertEquals("bob", sent.username)
        assertEquals(request.review.review.recipient, sent.expectedRecipient)
        assertSame("exactly the confirmed plan", request.plan.sdkPlan, sent.plan)
        assertEquals(request.plan.sdkPlan.amount, sent.amount)
        assertArrayEquals(org.bitcoinj.core.Base58.decode(ownIdentityBase58), sent.contactIdentityId)
        // The pending reconciliation is recorded before the SDK call, as for every shielded spend.
        assertTrue(service.shieldedSpendReconciling.value)
    }

    @Test
    fun sendShieldedTip_identityShielded_paysFromTheIdentity_notItsAccountNumber() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        val result = service.sendShieldedTip(tipRequest(service, ShieldedPaySource.IDENTITY_SHIELDED))

        assertEquals(ShieldedTipSendResult.Sent, result)
        assertEquals(
            ShieldedTipSource.Identity(org.bitcoinj.core.Base58.decode(ownIdentityBase58)),
            source.sentTips.single().tipSource
        )
        assertNull(source.sentTips.single().contactIdentityId)
    }

    @Test
    fun sendShieldedTip_identityShielded_withoutAnIdentity_sendsNothing() = runBlocking {
        val source = readySource()
        // Reviewed while the identity was registered; gone (or malformed) by the send.
        val identity = MutableStateFlow<String?>(ownIdentityBase58)
        val service = service(source, ownIdentityId = { identity })
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service, ShieldedPaySource.IDENTITY_SHIELDED)

        for (gone in listOf(null, "not-an-identity-id")) {
            identity.value = gone
            val result = service.sendShieldedTip(request)

            assertEquals(ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC), result)
        }
        assertTrue(source.sentTips.isEmpty())
    }

    @Test
    fun sendShieldedTip_aReviewFromAnotherSource_sendsNothing() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        for ((paid, reviewed) in listOf(
            ShieldedPaySource.SHIELDED to ShieldedPaySource.IDENTITY_SHIELDED,
            ShieldedPaySource.IDENTITY_SHIELDED to ShieldedPaySource.SHIELDED
        )) {
            val result = service.sendShieldedTip(tipRequest(service, paid, reviewSource = reviewed))

            assertEquals(ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC), result)
        }
        assertTrue(source.sentTips.isEmpty())
    }

    @Test
    fun sendShieldedTip_aPlanOfAnotherWallet_sendsNothing() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        val result = service.sendShieldedTip(tipRequest(service, planWalletIdHex = "cd".repeat(32)))

        assertEquals(ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.WALLET_CHANGED), result)
        assertTrue(source.sentTips.isEmpty())
    }

    @Test
    fun sendShieldedTip_afterAStop_sendsNothing_andDoesNotRestartTheRuntime() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service)
        service.stop()

        assertEquals(ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.NOT_READY), service.sendShieldedTip(request))
        assertTrue(source.sentTips.isEmpty())
        assertEquals(1, source.bindCalls)
    }

    @Test
    fun sendShieldedTip_mapsEachSdkOutcome_andNeverSendsTwice() = runBlocking {
        val cases = listOf(
            DashSdkError.PlatformWallet.ShieldedPlanChanged("x") to
                ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PLAN_CHANGED),
            DashSdkError.PlatformWallet.ShieldedTipPending("x") to
                ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PENDING),
            DashSdkError.PlatformWallet.ShieldedTipRecipientChanged("x") to
                ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.RECIPIENT_CHANGED),
            DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("x") to ShieldedTipSendResult.MayHaveGoneThrough
        )
        for ((error, expected) in cases) {
            val source = readySource()
            source.tipSend = { throw error }
            val service = service(source)
            assertTrue(service.ensureShieldedReady())
            assertEquals(error.javaClass.simpleName, expected, service.sendShieldedTip(tipRequest(service)))
            assertEquals("one attempt", 1, source.sentTips.size)
        }
    }

    @Test
    fun sendShieldedTip_aRunningBindingThatChanged_isUnknown_orAmbiguous_sendsNothing_andStartsNothing() = runBlocking {
        for (binding in listOf<() -> String?>({ "cd".repeat(32) }, { null }, { throw IllegalStateException("?") })) {
            val source = readySource()
            val service = service(source)
            assertTrue(service.ensureShieldedReady())
            val request = tipRequest(service)
            val binds = source.bindCalls
            val starts = source.startCalls
            // The ready latch still names the plan's wallet; the running SDK does not.
            source.runningBinding = binding

            assertEquals(
                ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.WALLET_CHANGED),
                service.sendShieldedTip(request)
            )
            assertTrue(source.sentTips.isEmpty())
            assertEquals(1, source.runningBindingReads.get())
            assertEquals("no bind for a send", binds, source.bindCalls)
            assertEquals("no start for a send", starts, source.startCalls)
            assertFalse("no reconcile marker for a refused send", service.shieldedSpendReconciling.value)
        }
    }

    @Test
    fun sendShieldedTip_whileAWipeIsUnderWay_isNotSent_andNeverReachesTheSdk() = runBlocking {
        val lock = de.schildbach.wallet.payments.FundingSelectionLock()
        val source = readySource()
        val service = service(source, fundingSelection = lock)
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service)
        lock.raiseWipeBarrier()

        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC),
            service.sendShieldedTip(request)
        )
        assertTrue(source.sentTips.isEmpty())
        assertEquals("not even the binding was read", 0, source.runningBindingReads.get())
        assertFalse(service.shieldedSpendReconciling.value)
    }

    @Test
    fun aWipeDuringTheIdentityRead_stopsTheTip_thoughTheSameSeedIsRestored() = runBlocking {
        val lock = de.schildbach.wallet.payments.FundingSelectionLock()
        val source = readySource()
        val reading = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var slow = false
        val service = service(
            source,
            ownIdentityId = {
                flow {
                    if (slow) {
                        reading.complete(Unit)
                        answer.await()
                    }
                    emit(ownIdentityBase58)
                }
            },
            fundingSelection = lock
        )
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service, ShieldedPaySource.IDENTITY_SHIELDED)
        slow = true
        val send = async(Dispatchers.Default) { service.sendShieldedTip(request) }
        withTimeout(5_000) { reading.await() }

        // A whole Reset Wallet; the fake then stands for the same seed restored: the same wallet
        // id is ready and bound, and only the wipe itself tells this payment is the old wallet's.
        lock.raiseWipeBarrier()
        withTimeout(5_000) { lock.awaitWipeDrained() }
        lock.lowerWipeBarrier()
        answer.complete(Unit)

        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC),
            withTimeout(5_000) { send.await() }
        )
        assertTrue(source.sentTips.isEmpty())
        assertFalse(service.shieldedSpendReconciling.value)
    }

    @Test
    fun aWipe_waitsForATipInTheSdk_andItsOutcomeStaysUnknown() = runBlocking {
        val lock = de.schildbach.wallet.payments.FundingSelectionLock()
        val source = readySource()
        val inSdk = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        // A native call cancellation cannot interrupt: it blocks until released.
        source.tipSend = {
            inSdk.complete(Unit)
            release.await()
        }
        val service = service(source, fundingSelection = lock)
        assertTrue(service.ensureShieldedReady())
        val request = tipRequest(service)
        try {
            val send = async(Dispatchers.Default) { service.sendShieldedTip(request) }
            inSdk.await()
            lock.raiseWipeBarrier()
            val drained = async(Dispatchers.Default) { lock.awaitWipeDrained() }
            delay(100)
            assertFalse("the wipe waits for the tip in the SDK", drained.isCompleted)
            release.countDown()
            withTimeout(5_000) { drained.await() }
            assertEquals(
                "dispatched, then cancelled by the wipe: may have gone through",
                ShieldedTipSendResult.MayHaveGoneThrough,
                withTimeout(5_000) { send.await() }
            )
            assertEquals(1, source.sentTips.size)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun sendShieldedTip_whoseRecordFails_neverReachesTheSdk() = runBlocking {
        val cfg = config(true)
        coEvery { cfg.markShieldedSpendReconcilePending(any()) } throws IllegalStateException("datastore down")
        val source = readySource()
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        assertTrue(service.ensureShieldedReady())

        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC),
            service.sendShieldedTip(tipRequest(service))
        )
        assertTrue(source.sentTips.isEmpty())
    }

    // ── The recipient record (MO-1248) ───────────────────────────────────────

    /** In-memory [ShieldedTipRecipientRecorder] keyed by (address, identity), as the app database. */
    private class Recipients(private val sentTips: () -> Int) : ShieldedTipRecipientRecorder {
        val rows = java.util.Collections.synchronizedMap(
            LinkedHashMap<Pair<String, String>, de.schildbach.wallet.database.entity.ShieldedTipRecipient>()
        )
        var sentWhenRecorded: Int? = null
        var failRecord: Exception? = null
        var failRefresh: Exception? = null

        override suspend fun record(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient): Boolean {
            failRecord?.let { throw it }
            sentWhenRecorded = sentTips()
            return rows.putIfAbsent(recipient.addressHex to recipient.identityId, recipient) == null
        }

        override suspend fun refresh(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) {
            failRefresh?.let { throw it }
            rows.computeIfPresent(recipient.addressHex to recipient.identityId) { _, _ -> recipient }
        }

        override suspend fun forget(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) {
            rows.remove(recipient.addressHex to recipient.identityId)
        }
    }

    @Test
    fun sendShieldedTip_recordsWhomItPays_beforeTheSdkIsCalled() = runBlocking {
        val source = readySource()
        val recipients = Recipients { source.sentTips.size }
        val service = service(source, tipRecipients = recipients)
        assertTrue(service.ensureShieldedReady())
        val review = checkNotNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", null))
        val plan = ShieldedSpendPlan.Planned(sdkTransferPlan(feeCredits = 1_000, recipientCredits = 5_000_000), walletIdHex)
        val request = ShieldedTipSendRequest(ShieldedPaySource.SHIELDED, "bob", null, review, plan, displayName = "Bob B")

        assertEquals(ShieldedTipSendResult.Sent, service.sendShieldedTip(request))

        assertEquals("recorded before the SDK call", 0, recipients.sentWhenRecorded)
        val record = recipients.rows.values.single()
        assertEquals(tipAddressHexOf(review.review.recipient.address), record.addressHex)
        assertEquals(org.bitcoinj.core.Base58.encode(review.review.recipient.identityId), record.identityId)
        assertEquals("bob", record.username)
        assertEquals("Bob B", record.displayName)
        assertEquals(1, source.sentTips.size)
    }

    @Test
    fun sendShieldedTip_whoseRecipientCannotBeRecorded_isNotSent_andNeverReachesTheSdk() = runBlocking {
        val source = readySource()
        val recipients = Recipients { source.sentTips.size }.apply { failRecord = java.io.IOException("disk full") }
        val service = service(source, tipRecipients = recipients)
        assertTrue(service.ensureShieldedReady())

        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC),
            service.sendShieldedTip(tipRequest(service))
        )
        assertTrue(source.sentTips.isEmpty())
        // Nothing was submitted: no pending reconciliation was left behind either.
        assertFalse(service.shieldedSpendReconciling.value)
    }

    @Test
    fun reviewShieldedTip_fromIdentityShielded_reviewsFromTheIdentityItself() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        assertNotNull(service.reviewShieldedTip(ShieldedPaySource.IDENTITY_SHIELDED, "bob", null))

        val call = source.tipReviews.single()
        // The identity, never an account number: Rust resolves the identity's account and
        // refuses the account number of a slot that holds an identity.
        assertEquals(
            ShieldedTipSource.Identity(org.bitcoinj.core.Base58.decode(ownIdentityBase58)),
            call.tipSource
        )
        assertNull(call.contactIdentityId)
        assertEquals("the source needs no account read", 0, source.runningIdentityReads.get())
    }

    @Test
    fun reviewShieldedTip_fromIdentityShieldedWithoutAnIdentity_isUnknown_andAsksTheSdkNothing() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(null) })
        assertTrue(service.ensureShieldedReady())

        assertNull(service.reviewShieldedTip(ShieldedPaySource.IDENTITY_SHIELDED, "bob", null))
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun reviewShieldedTip_fromShielded_neverReadsTheIdentity_soAnUnreadableRecordDoesNotStopIt() = runBlocking {
        val source = readySource()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val service = service(
            source,
            ownIdentityId = {
                flow {
                    reads.incrementAndGet()
                    throw java.io.IOException("datastore unreadable")
                }
            }
        )
        assertTrue(service.ensureShieldedReady())
        val readsBefore = reads.get()

        assertNotNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", null))

        assertEquals("account 0 needs no payer identity", ShieldedTipSource.Account(0), source.tipReviews.single().tipSource)
        assertEquals("the review never reads the identity", readsBefore, reads.get())
    }

    @Test
    fun reviewShieldedTip_fromIdentityShieldedWithAnUnreadableRecord_isUnknown_andAsksTheSdkNothing() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flow { throw java.io.IOException("datastore unreadable") } })
        assertTrue(service.ensureShieldedReady())

        assertNull(service.reviewShieldedTip(ShieldedPaySource.IDENTITY_SHIELDED, "bob", null))
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun reviewShieldedTip_fromIdentityShieldedWithAMalformedIdentity_isUnknown_andAsksTheSdkNothing() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf("not-an-identity-id") })
        assertTrue(service.ensureShieldedReady())

        assertNull(service.reviewShieldedTip(ShieldedPaySource.IDENTITY_SHIELDED, "bob", null))
        assertTrue(source.tipReviews.isEmpty())
    }

    @Test
    fun aRefusedTip_dropsTheRecordItCreated_butNeverOneAnEarlierPaymentWrote() = runBlocking {
        // One store across attempts (the app database); each attempt on a fresh runtime.
        var sent = 0
        val recipients = Recipients { sent }
        suspend fun attempt(sdk: () -> Unit): ShieldedTipSendResult {
            val source = readySource()
            source.tipSend = sdk
            val service = service(source, tipRecipients = recipients)
            assertTrue(service.ensureShieldedReady())
            return service.sendShieldedTip(tipRequest(service)).also { sent += source.sentTips.size }
        }

        // Refused by the SDK with nothing sent: the record this attempt created goes again.
        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.RECIPIENT_CHANGED),
            attempt { throw DashSdkError.PlatformWallet.ShieldedTipRecipientChanged("changed") }
        )
        assertTrue(recipients.rows.isEmpty())

        // A payment that went through keeps its record…
        assertEquals(ShieldedTipSendResult.Sent, attempt {})
        assertEquals(1, recipients.rows.size)

        // …and a later refused payment to the same recipient does not drop it.
        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PLAN_CHANGED),
            attempt { throw DashSdkError.PlatformWallet.ShieldedPlanChanged("moved") }
        )
        assertEquals(1, recipients.rows.size)

        // An unconfirmed outcome may have paid: the record it created stays.
        recipients.rows.clear()
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            attempt { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unknown") }
        )
        assertEquals(1, recipients.rows.size)
    }

    @Test
    fun aRepeatTip_renamesTheRecipient_onlyOnceItMayHavePaid() = runBlocking {
        val recipients = Recipients { 0 }
        suspend fun attempt(displayName: String, sdk: () -> Unit): ShieldedTipSendResult {
            val source = readySource()
            source.tipSend = sdk
            val service = service(source, tipRecipients = recipients)
            assertTrue(service.ensureShieldedReady())
            val review = checkNotNull(service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", null))
            val sdkPlan = sdkTransferPlan(feeCredits = 1_000, recipientCredits = 5_000_000)
            val plan = ShieldedSpendPlan.Planned(sdkPlan, walletIdHex)
            return service.sendShieldedTip(
                ShieldedTipSendRequest(ShieldedPaySource.SHIELDED, "bob", null, review, plan, displayName = displayName)
            )
        }
        fun recordedName() = recipients.rows.values.single().displayName

        assertEquals(ShieldedTipSendResult.Sent, attempt("Bob B") {})
        assertEquals("Bob B", recordedName())

        // Refused, nothing sent: the earlier payment keeps the name it was made under.
        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PLAN_CHANGED),
            attempt("Renamed") { throw DashSdkError.PlatformWallet.ShieldedPlanChanged("moved") }
        )
        assertEquals("Bob B", recordedName())

        // It may have paid, or it did: the latest snapshot wins.
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            attempt("Robert") { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unknown") }
        )
        assertEquals("Robert", recordedName())
        assertEquals(ShieldedTipSendResult.Sent, attempt("Bobby") {})
        assertEquals("Bobby", recordedName())

        // A refresh that fails never changes what happened to the payment.
        recipients.failRefresh = java.io.IOException("disk full")
        assertEquals(ShieldedTipSendResult.Sent, attempt("Rob") {})
        assertEquals("Bobby", recordedName())
    }

    @Test
    fun planShieldedSpend_runtimeNotReady_isNothingToPlan_andNeverBringsItUp() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertNull(service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkSweepAll))
        assertEquals("no bind from a plan", 0, source.bindCalls)
        assertEquals("no sync loop from a plan", 0, source.startCalls)
        assertTrue(source.transferPlans.isEmpty())
    }

    @Test
    fun planShieldedSpend_shielded_plansAccountZeroOfTheReadyWallet() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        val planned = service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkSweepAll)

        assertEquals(walletIdHex, planned?.walletIdHex)
        assertEquals(0, planned?.account)
        val (walletId, account, amount) = source.transferPlans.single()
        assertArrayEquals(ByteArray(32) { 0xab.toByte() }, walletId)
        assertEquals(0, account)
        assertEquals(SdkSweepAll, amount)
    }

    @Test
    fun planShieldedSpend_identity_plansTheAccountTheSdkReportsForTheIdentity() = runBlocking {
        val source = readySource()
        source.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT + 2, 9_000L) }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        val exact = org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount.Exact(5_000)
        val planned = service.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, exact)

        assertEquals(IDENTITY_ACCOUNT + 2, planned?.account)
        assertEquals(IDENTITY_ACCOUNT + 2 to exact, source.transferPlans.single().let { it.second to it.third })
    }

    @Test
    fun planShieldedSpend_identity_withoutAnEstablishedAccount_isNothingToPlan() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        // Not proved in this session: never a guessed account, and a plan proves nothing.
        source.identityBalance = { ShieldedIdentityBalance.Unverified }
        assertNull(service.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, SdkSweepAll))
        assertEquals(0, source.prepareAttempts.get())
        // Proved, but its ledger is not established: its notes may be incomplete.
        source.identityBalance = { ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT) }
        assertNull(service.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, SdkSweepAll))
        assertTrue(source.transferPlans.isEmpty())

        val noIdentity = service(readySource())
        assertTrue(noIdentity.ensureShieldedReady())
        assertNull(noIdentity.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, SdkSweepAll))
    }

    @Test
    fun planShieldedSpend_identity_readsTheAccountFromTheRunningSdkOnly() = runBlocking {
        val source = readySource()
        source.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000L) }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        // The SDK stopped after the ready snapshot: nothing to plan from, and nothing started.
        source.sdkRunning = false
        assertNull(service.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, SdkSweepAll))
        assertEquals(1, source.runningIdentityReads.get())
        assertTrue(source.transferPlans.isEmpty())
    }

    @Test
    fun reviewShieldedTip_propagatesTheSdkRefusal() = runBlocking {
        val source = readySource()
        source.tipReview = { throw DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("moved") }
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        val thrown = try {
            service.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", ownIdentityBase58)
            null
        } catch (e: DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch) {
            e
        }
        assertNotNull(thrown)
    }

    @Test
    fun identityBalance_noRegisteredIdentity_isNone() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            it.lastOrNull() == IdentityShieldedBalance.None
        }
        assertEquals(listOf(IdentityShieldedBalance.Unknown, IdentityShieldedBalance.None), values)
        assertEquals(0, source.prepareCalls.get())
    }

    /** Home's shielded amount over [service], as MainViewModel wires it, for a READY runtime. */
    private fun homeShielded(service: ShieldedBalanceServiceImpl): Flow<Dash?> =
        de.schildbach.wallet.ui.main.homeShieldedBalanceFlow(
            enabledFlag = flowOf(true),
            live = { service.observeShieldedBalance() },
            status = { flowOf(ShieldedSyncStatus.READY) },
            reconciling = { flowOf(false) },
            identity = { service.observeIdentityShieldedBalance() },
            onError = { _, _ -> },
            retryDelayMs = { 5L }
        )

    /**
     * thepastaclaw: a blockchain rescan clears the stored identity id but keeps the SDK wallet
     * and its notes. Home must not show the ordinary balance alone as the whole until the id is
     * recovered.
     */
    @Test
    fun identityBalance_idClearedByARescan_isUnknownWhileItsNotesAreHeld_andKnownOnceRecovered() = runBlocking {
        val source = readySource()
        source.prepareCalls.set(1)
        source.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 70_000_000_000L) }
        source.notesFlow.value = listOf(
            note(value = 150_000_000_000L),
            note(value = 70_000_000_000L, nullifierSeed = 9, accountIndex = IDENTITY_ACCOUNT)
        )
        val id = MutableStateFlow<String?>(ownIdentityBase58)
        val service = service(source, ownIdentityId = { id })
        assertTrue(service.ensureShieldedReady())
        val whole = Dash(220_000_000L)

        val identity = java.util.Collections.synchronizedList(mutableListOf<IdentityShieldedBalance>())
        val home = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
        coroutineScope {
            val jobs = listOf(
                launch(Dispatchers.Default) { service.observeIdentityShieldedBalance().collect { identity += it } },
                launch(Dispatchers.Default) { homeShielded(service).collect { home += it } }
            )
            suspend fun await(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(5) }

            val known = IdentityShieldedBalance.Known(Dash(70_000_000L))
            await { identity.lastOrNull() == known && home.lastOrNull() == whole }
            id.value = null
            await { identity.last() == IdentityShieldedBalance.Unknown && home.last() == null }
            // A later reading of the same notes changes nothing.
            source.notesFlow.value = source.notesFlow.value + note(value = 1_000_000L, nullifierSeed = 11)
            delay(100)
            assertEquals(IdentityShieldedBalance.Unknown, identity.last())
            assertNull(home.last())
            id.value = ownIdentityBase58
            await { identity.last() == known && home.last() == whole.add(Dash(1_000L)) }
            jobs.forEach { it.cancel() }
        }
        assertFalse("no reading says there is no identity", IdentityShieldedBalance.None in identity)
        assertEquals("never the ordinary balance alone", listOf(whole, whole.add(Dash(1_000L))), home.filterNotNull())
    }

    @Test
    fun identityBalance_noStoredId_isNoneOnceTheIdentityNotesAreGone() = runBlocking {
        val source = readySource()
        val own = note(value = 150_000_000_000L)
        source.notesFlow.value = listOf(
            own,
            note(value = 70_000_000_000L, nullifierSeed = 9, accountIndex = IDENTITY_ACCOUNT)
        )
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        var polls = 0
        val values = collectUntil(homeShielded(service)) {
            if (it.isNotEmpty() && polls++ == 20) {
                assertTrue("pending while the notes are held", it.all { shown -> shown == null })
                source.notesFlow.value = listOf(own) // spent: out of the unspent set
            }
            it.lastOrNull() != null
        }
        assertEquals(listOf(null, Dash(150_000_000L)), values)
    }

    /** No sync pass and no network read is needed: the notes on the device decide. */
    @Test
    fun identityBalance_noIdentityAndOnlyWalletNotes_isNone_andHomeIsComplete() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(note(value = 150_000_000_000L))
        val service = service(source)
        assertTrue(service.ensureShieldedReady())

        val identity = collectUntil(service.observeIdentityShieldedBalance()) {
            it.lastOrNull() == IdentityShieldedBalance.None
        }
        assertEquals(IdentityShieldedBalance.None, identity.last())
        val home = collectUntil(homeShielded(service)) { it.lastOrNull() != null }
        assertEquals(Dash(150_000_000L), home.last())
    }

    @Test
    fun identityBalance_noStoredId_isUnknown_beforeTheRuntimeIsReady_andUntilTheNotesAreRead() = runBlocking {
        val gate = MutableSharedFlow<List<ShieldedNoteEntity>>(replay = 1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val source = object : FakeSource(hasSupport = true, boundWalletId = { walletIdHex }) {
            override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> = flow {
                if (reads.incrementAndGet() == 1) throw java.io.IOException("room closed")
                emitAll(gate)
            }
        }
        val service = service(source, ownIdentityId = { flowOf(null) })
        assertEquals(IdentityShieldedBalance.Unknown, service.observeIdentityShieldedBalance().first())
        assertTrue(service.ensureShieldedReady())

        var polls = 0
        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            // The first read failed; the retry's is still waiting for the notes.
            if (reads.get() >= 2 && polls++ == 20) {
                assertEquals(listOf(IdentityShieldedBalance.Unknown), it)
                gate.tryEmit(emptyList())
            }
            it.lastOrNull() == IdentityShieldedBalance.None
        }
        assertEquals(listOf(IdentityShieldedBalance.Unknown, IdentityShieldedBalance.None), values)
    }

    @Test
    fun identityBalance_runtimeNotReady_isUnknown_andProvesNothing() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })

        assertEquals(IdentityShieldedBalance.Unknown, service.observeIdentityShieldedBalance().first())
        assertEquals(0, source.prepareCalls.get())
    }

    @Test
    fun identityBalance_unverified_provesTheAccountOnce_thenShowsTheAmount() = runBlocking {
        val source = readySource()
        source.identityBalance = { prepared ->
            if (prepared) {
                ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 250_000_001_999L)
            } else {
                ShieldedIdentityBalance.Unverified
            }
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        val values = collectUntil(service.observeIdentityShieldedBalance()) { it.lastOrNull() is IdentityShieldedBalance.Known }

        assertEquals(IdentityShieldedBalance.Unknown, values.first())
        assertEquals(IdentityShieldedBalance.Known(Dash(250_000_001L)), values.last())
        assertEquals(1, source.prepareCalls.get())
    }

    @Test
    fun identityBalance_unavailableLedger_isUnknown_notZero() = runBlocking {
        val source = readySource()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        source.identityBalance = {
            reads.incrementAndGet()
            ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT)
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())

        // A pass re-reads; the value never leaves Unknown.
        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            source.passResults.tryEmit(passOk(walletId = walletIdBytes))
            reads.get() >= 2
        }
        assertTrue(values.all { it == IdentityShieldedBalance.Unknown })
    }

    @Test
    fun identityBalance_stillUnverifiedAfterProving_staysUnknown_andIsProvedAtMostOncePerPass() = runBlocking {
        val source = readySource()
        source.identityBalance = { ShieldedIdentityBalance.Unverified }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())

        // The first read's own proof, then no more without a pass.
        var idlePolls = 0
        var passes = 0
        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            if (source.prepareCalls.get() == 0) return@collectUntil false
            if (idlePolls++ < 20) {
                assertEquals("no proof without a pass", 1, source.prepareCalls.get())
                return@collectUntil false
            }
            if (source.prepareCalls.get() >= 3) return@collectUntil true
            if (source.passResults.tryEmit(passOk(walletId = walletIdBytes))) passes++
            false
        }
        assertTrue(values.all { it == IdentityShieldedBalance.Unknown })
        assertTrue("one proof at most for each pass", source.prepareCalls.get() <= passes + 1)
    }

    @Test
    fun identityBalance_busyRead_keepsTheLastValue_andRereads() = runBlocking {
        val source = readySource()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        source.prepareCalls.set(1)
        source.identityBalance = {
            when (reads.incrementAndGet()) {
                1 -> ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1_000_000L)
                2 -> throw DashSdkError.PlatformWallet.ShieldedBalanceBusy("busy")
                else -> ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 2_000_000L)
            }
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())

        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            // A pass re-reads: the next read is busy, and the one after it lands.
            if (it.lastOrNull() == IdentityShieldedBalance.Known(Dash(1_000L))) {
                source.passResults.tryEmit(passOk(walletId = walletIdBytes))
            }
            it.lastOrNull() == IdentityShieldedBalance.Known(Dash(2_000L))
        }
        assertEquals(
            listOf(
                IdentityShieldedBalance.Unknown,
                IdentityShieldedBalance.Known(Dash(1_000L)),
                IdentityShieldedBalance.Known(Dash(2_000L))
            ),
            values
        )
    }

    @Test
    fun identityBalance_aFailedRead_isUnknown_andRecovers() = runBlocking {
        val source = readySource()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        source.prepareCalls.set(1)
        source.identityBalance = {
            if (reads.incrementAndGet() == 1) throw DashSdkError.PlatformWallet.WalletOperation("store gone")
            ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 3_000L)
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        val values = collectUntil(service.observeIdentityShieldedBalance()) { it.lastOrNull() is IdentityShieldedBalance.Known }
        assertEquals(IdentityShieldedBalance.Known(Dash(3L)), values.last())
        assertTrue(values.dropLast(1).all { it == IdentityShieldedBalance.Unknown })
    }

    @Test
    fun identityBalance_aFailedProof_isUnknown_notZero() = runBlocking {
        val source = readySource()
        source.prepareFailure = DashSdkError.PlatformWallet.WalletOperation("seed does not derive the key")
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        assertTrue(service.ensureShieldedReady())

        // The failure is retried, and the value stays Unknown meanwhile.
        val values = collectUntil(service.observeIdentityShieldedBalance()) { source.prepareAttempts.get() >= 2 }
        assertTrue(values.all { it == IdentityShieldedBalance.Unknown })
        assertEquals(0, source.prepareCalls.get())
    }

    @Test
    fun identityBalance_anUnreadableIdentityRecord_isUnknown_notNone() = runBlocking {
        val source = readySource()
        val service = service(
            source,
            ownIdentityId = { flow { throw java.io.IOException("datastore unreadable") } }
        )
        assertTrue(service.ensureShieldedReady())

        assertEquals(IdentityShieldedBalance.Unknown, service.observeIdentityShieldedBalance().first())
    }

    @Test
    fun identityBalance_aMalformedStoredIdentityId_isUnknown() = runBlocking {
        val source = readySource()
        val service = service(source, ownIdentityId = { flowOf("not-an-identity-id") })
        assertTrue(service.ensureShieldedReady())

        assertEquals(IdentityShieldedBalance.Unknown, service.observeIdentityShieldedBalance().first())
        assertEquals(0, source.prepareCalls.get())
    }

    @Test
    fun identityShieldedBalanceOf_onlyAvailableIsAnAmount() {
        assertEquals(IdentityShieldedBalance.Unknown, identityShieldedBalanceOf(ShieldedIdentityBalance.Unverified))
        assertEquals(
            IdentityShieldedBalance.Unknown,
            identityShieldedBalanceOf(ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT))
        )
        assertEquals(
            IdentityShieldedBalance.Known(Dash.ZERO),
            identityShieldedBalanceOf(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 999L))
        )
        // A u64 above Long.MAX_VALUE reads negative: unknown, never an amount.
        assertEquals(
            IdentityShieldedBalance.Unknown,
            identityShieldedBalanceOf(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, -1L))
        )
    }

    @Test
    fun ownIdentityShieldedAddresses_areEveryStoredAccounts_oneNotReadableYetIsNoAnswer() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        // No identity account: an answer, nothing to wait for.
        assertTrue(service.ownIdentityShieldedAddresses(walletIdHex).isEmpty())

        val first = ByteArray(43) { 7 }
        val second = ByteArray(43) { 8 }
        source.storedIdentityAccounts = { listOf(IDENTITY_ACCOUNT, IDENTITY_ACCOUNT + 3) }
        source.accountAddresses[IDENTITY_ACCOUNT] = first
        suspend fun failure() = runCatching { service.ownIdentityShieldedAddresses(walletIdHex) }.exceptionOrNull()
        // One stored account is not bound yet: no answer, never "only the first is own".
        assertTrue("${failure()}", failure() is ShieldedStoreReadException)

        source.accountAddresses[IDENTITY_ACCOUNT + 3] = second
        // Neither identity was proved in this session.
        assertEquals(0, source.prepareAttempts.get())
        val read = service.ownIdentityShieldedAddresses(walletIdHex)
        assertEquals(setOf(IDENTITY_ACCOUNT, IDENTITY_ACCOUNT + 3), read.keys)
        assertArrayEquals(first, read[IDENTITY_ACCOUNT])
        assertArrayEquals(second, read[IDENTITY_ACCOUNT + 3])

        source.accountAddressFailure = DashSdkError.PlatformWallet.ShieldedBalanceBusy("busy")
        assertTrue("${failure()}", failure() is ShieldedStoreReadException)
        source.accountAddressFailure = null
        source.sdkRunning = false
        assertTrue("${failure()}", failure() is ShieldedStoreReadException)
        source.sdkRunning = true
        source.storedIdentityAccounts = { throw java.io.IOException("disk") }
        assertTrue("${failure()}", failure() is ShieldedStoreReadException)
    }

    /**
     * A new session over what an earlier one stored: the identity's viewing key and a move into
     * Identity Shielded, the identity not proved yet ([ShieldedIdentityBalance.Unverified]).
     */
    @Test
    fun aMoveIntoIdentityShielded_staysAnInternalTransfer_inANewSession_beforeTheIdentityIsProved() = runBlocking {
        val address = ByteArray(43) { 0x55 }
        val source = readySource()
        source.storedIdentityAccounts = { listOf(IDENTITY_ACCOUNT) }
        source.accountAddresses[IDENTITY_ACCOUNT] = address
        fun send(id: Int, status: Int, to: ByteArray) =
            activity(
                id, direction = 1, status = status, createdAtMs = 1_000L, spentNullifiers = ByteArray(32) { 8 },
                counterparty = to
            )
        source.activityFlow.value = listOf(
            send(1, 0, address),
            send(2, 2, address),
            send(3, 0, ByteArray(43) { 6 })
        )
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) })
        // Before the bind there is no snapshot: History writes nothing, so its rows stay.
        assertNull(service.observeShieldedActivityOrNotReady().first())
        assertTrue(service.ensureShieldedReady())
        assertEquals(0, source.prepareAttempts.get())

        // The sheet, over the real service.
        suspend fun sheet(id: Int): PlatformActivityDetail {
            val rowId = shieldedHistoryRowId(0, "%02x".format(id) + "00".repeat(31))
            return (platformActivityDetailFeed(service, rowId).first() as PlatformActivityDetailState.Shown).detail
        }
        val internal = de.schildbach.wallet_test.R.string.transaction_row_internal_transfer
        assertEquals(internal, sheet(1).titleRes)
        assertEquals(de.schildbach.wallet_test.R.string.transaction_row_status_pending, sheet(1).statusRes)
        assertEquals(internal, sheet(2).titleRes)
        assertEquals(de.schildbach.wallet_test.R.string.transaction_row_status_failed, sheet(2).statusRes)
        assertEquals(de.schildbach.wallet_test.R.string.transaction_details_amount_sent, sheet(3).titleRes)

        // The History row sync, over the same service.
        val written = io.mockk.slot<List<de.schildbach.wallet.database.entity.TxDisplayCacheEntry>>()
        val dao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao>()
        coEvery { dao.replaceShieldedRows(capture(written), any(), any()) } returns true
        val sync = ShieldedHistoryRowSync(
            service, dao, de.schildbach.wallet.service.DisplayCacheRefreshBus(), { "res:$it" }, this,
            kotlinx.coroutines.Dispatchers.IO, retryDelayMs = 10L
        )
        assertTrue(sync.applySnapshot(service.observeShieldedActivityOrNotReady().first()))
        val sent = de.schildbach.wallet_test.R.string.transaction_row_status_sent
        val titles = written.captured.sortedBy { it.rowId }.map { it.title }
        assertEquals(listOf(internal, internal, sent).map { "res:$it" }, titles)
    }

    /**
     * The identity record as RestoreIdentityWorker leaves it before (or without) recovering the
     * username: IDENTITY_ID only. A strict mock, so a read of USERNAME, CREATION_STATE (or any
     * other key) fails the test.
     */
    private fun identityRecord(
        id: Flow<String?> = flowOf(ownIdentityBase58)
    ): de.schildbach.wallet.database.entity.BlockchainIdentityConfig =
        mockk<de.schildbach.wallet.database.entity.BlockchainIdentityConfig>().apply {
            every {
                observePreservingErrors(de.schildbach.wallet.database.entity.BlockchainIdentityConfig.IDENTITY_ID)
            } returns id
        }

    @Test
    fun observeOwnRegisteredIdentityId_aRegisteredIdentityWithoutAUsername_isTheIdentity() = runBlocking {
        assertEquals(ownIdentityBase58, identityRecord().observeOwnRegisteredIdentityId().first())
    }

    @Test
    fun observeOwnRegisteredIdentityId_noStoredId_isNull() = runBlocking {
        assertNull(identityRecord(id = flowOf(null)).observeOwnRegisteredIdentityId().first())
        assertNull(identityRecord(id = flowOf(" ")).observeOwnRegisteredIdentityId().first())
    }

    @Test
    fun observeOwnRegisteredIdentityId_isErrorPreserving() = runBlocking {
        val unreadable = identityRecord(id = flow { throw java.io.IOException("datastore unreadable") })
        assertTrue(
            runCatching { unreadable.observeOwnRegisteredIdentityId().first() }.exceptionOrNull()
                is java.io.IOException
        )
    }

    /**
     * Pre-review blocker 1: RestoreIdentityWorker registers the identity before it recovers the
     * username, and the identity's notes already leave the ordinary balance. The reader must
     * read the identity balance then (not None), and Home must count it.
     */
    @Test
    fun identityBalance_registeredIdentityWithoutAUsername_isRead_andHomeCountsIt() = runBlocking {
        val source = readySource()
        source.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 500_000_000L) }
        val record = identityRecord()
        val service = service(source, ownIdentityId = { record.observeOwnRegisteredIdentityId() })
        assertTrue(service.ensureShieldedReady())

        val values = collectUntil(service.observeIdentityShieldedBalance()) {
            it.lastOrNull() is IdentityShieldedBalance.Known
        }

        val identity = values.last()
        assertEquals(IdentityShieldedBalance.Known(Dash(500_000L)), identity)
        val wallet = Dash.parse("2.5")
        assertEquals(
            wallet.add(Dash(500_000L)),
            de.schildbach.wallet.ui.main.homeShieldedBalance(ShieldedSyncStatus.READY, wallet, false, identity)
        )
    }

    /**
     * Pre-review blocker 2: the SDK manager is replaced and the same wallet comes back
     * (ready A -> null -> A, which the ready StateFlow conflates for a reader that is not
     * scheduled in between). The reader is not restarted, so it must not be bound to the closed
     * manager's results: a SUCCEEDED pass of the new session refreshes it. Before the fix the
     * reader stayed subscribed to the old manager and kept the old amount.
     */
    @Test
    fun identityBalance_afterTheManagerIsReplacedForTheSameWallet_aNewPassRefreshesIt() = runBlocking {
        val source = readySource()
        val credits = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        source.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, credits.get()) }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())
        val firstManager = source.passResults
        withTimeout(5_000) { while (firstManager.subscriptionCount.value == 0) delay(10) }

        // The reader runs on one thread the test can hold, so it misses the A -> null -> A.
        val readerThread = java.util.concurrent.Executors.newSingleThreadExecutor()
        val readerDispatcher = readerThread.asCoroutineDispatcher()
        val values = java.util.Collections.synchronizedList(mutableListOf<IdentityShieldedBalance>())
        val reader = launch(readerDispatcher) {
            service.observeIdentityShieldedBalance().collect { values += it }
        }
        try {
            withTimeout(5_000) {
                while (values.lastOrNull() != IdentityShieldedBalance.Known(Dash(1_000L))) delay(5)
            }

            val hold = java.util.concurrent.CountDownLatch(1)
            readerThread.execute { hold.await() }
            try {
                service.stop()
                // A replaced manager: the next session subscribes to a new results stream.
                val secondManager = MutableSharedFlow<ShieldedPassResult>(extraBufferCapacity = 64)
                source.passResults = secondManager
                assertTrue(service.ensureShieldedReady())
                withTimeout(5_000) { while (secondManager.subscriptionCount.value == 0) delay(10) }
            } finally {
                hold.countDown()
            }

            credits.set(2_000_000L)
            withTimeout(5_000) {
                while (values.lastOrNull() != IdentityShieldedBalance.Known(Dash(2_000L))) {
                    source.passResults.tryEmit(passOk(walletId = walletIdBytes))
                    delay(20)
                }
            }
        } finally {
            // Joined before the thread goes: shutdownNow would drop the reader's queued resumption.
            reader.cancelAndJoin()
            readerDispatcher.close()
        }
    }

    /**
     * Round-2 pre-review blocker: the reader outlives a manager replacement, so its "already
     * proved" flag must not either. After an Available read, a replaced manager that reports the
     * account Unverified again is proved once more, and the amount comes back. Before the fix
     * the reader had proved it once for its lifetime and stayed Unknown.
     */
    @Test
    fun identityBalance_unverifiedAgainAfterTheManagerIsReplaced_isProvedAgain() = runBlocking {
        val source = readySource()
        val credits = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        // The current manager has proved the account once a proof was made since it came up.
        val provesBeforeThisManager = java.util.concurrent.atomic.AtomicInteger(0)
        source.identityBalance = {
            if (source.prepareCalls.get() > provesBeforeThisManager.get()) {
                ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, credits.get())
            } else {
                ShieldedIdentityBalance.Unverified
            }
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())
        val firstManager = source.passResults
        withTimeout(5_000) { while (firstManager.subscriptionCount.value == 0) delay(10) }

        // The reader runs on one thread the test can hold, so it misses the A -> null -> A.
        val readerThread = java.util.concurrent.Executors.newSingleThreadExecutor()
        val readerDispatcher = readerThread.asCoroutineDispatcher()
        val values = java.util.Collections.synchronizedList(mutableListOf<IdentityShieldedBalance>())
        val reader = launch(readerDispatcher) {
            service.observeIdentityShieldedBalance().collect { values += it }
        }
        try {
            withTimeout(5_000) {
                while (values.lastOrNull() != IdentityShieldedBalance.Known(Dash(1_000L))) delay(5)
            }
            assertEquals(1, source.prepareCalls.get())

            val hold = java.util.concurrent.CountDownLatch(1)
            readerThread.execute { hold.await() }
            try {
                service.stop()
                // A replaced manager that has not proved the account: reads are Unverified again.
                provesBeforeThisManager.set(source.prepareCalls.get())
                val secondManager = MutableSharedFlow<ShieldedPassResult>(extraBufferCapacity = 64)
                source.passResults = secondManager
                assertTrue(service.ensureShieldedReady())
                withTimeout(5_000) { while (secondManager.subscriptionCount.value == 0) delay(10) }
            } finally {
                hold.countDown()
            }

            credits.set(2_000_000L)
            withTimeout(5_000) {
                while (values.lastOrNull() != IdentityShieldedBalance.Known(Dash(2_000L))) {
                    source.passResults.tryEmit(passOk(walletId = walletIdBytes))
                    delay(20)
                }
            }
            assertEquals(2, source.prepareCalls.get())
        } finally {
            // Joined before the thread goes: shutdownNow would drop the reader's queued resumption.
            reader.cancelAndJoin()
            readerDispatcher.close()
        }
    }

    /**
     * Review of c9487b205: the first manager's proof is followed by [afterProof] (never
     * Available), then the manager is replaced under the same wallet id and reports the account
     * Unverified. The replacement must be proved too, and the balance reached. Before the fix
     * only an Available read allowed another proof, so the balance stayed Unknown.
     */
    private fun assertAReplacedManagerIsProved(afterProof: () -> ShieldedIdentityBalance) = runBlocking {
        val source = readySource()
        val replaced = java.util.concurrent.atomic.AtomicBoolean(false)
        val readsAfterProof = java.util.concurrent.atomic.AtomicInteger()
        source.identityBalance = {
            val proofs = source.prepareCalls.get()
            when {
                replaced.get() && proofs >= 2 -> ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 2_000_000L)
                replaced.get() || proofs == 0 -> ShieldedIdentityBalance.Unverified
                else -> {
                    readsAfterProof.incrementAndGet()
                    afterProof()
                }
            }
        }
        val service = service(source, ownIdentityId = { flowOf(ownIdentityBase58) }, sweepScope = identityScope)
        assertTrue(service.ensureShieldedReady())

        // The reader runs on one thread the test can hold, so it misses the A -> null -> A.
        val readerThread = java.util.concurrent.Executors.newSingleThreadExecutor()
        val readerDispatcher = readerThread.asCoroutineDispatcher()
        val values = java.util.Collections.synchronizedList(mutableListOf<IdentityShieldedBalance>())
        val reader = launch(readerDispatcher) {
            service.observeIdentityShieldedBalance().collect { values += it }
        }
        try {
            withTimeout(5_000) { while (readsAfterProof.get() == 0) delay(5) }
            assertEquals(1, source.prepareCalls.get())

            val hold = java.util.concurrent.CountDownLatch(1)
            readerThread.execute { hold.await() }
            try {
                service.stop()
                replaced.set(true)
                val secondManager = MutableSharedFlow<ShieldedPassResult>(extraBufferCapacity = 64)
                source.passResults = secondManager
                assertTrue(service.ensureShieldedReady())
                withTimeout(5_000) { while (secondManager.subscriptionCount.value == 0) delay(10) }
            } finally {
                hold.countDown()
            }

            withTimeout(5_000) {
                while (values.lastOrNull() != IdentityShieldedBalance.Known(Dash(2_000L))) {
                    source.passResults.tryEmit(passOk(walletId = walletIdBytes))
                    delay(20)
                }
            }
            assertEquals(2, source.prepareCalls.get())
        } finally {
            // Joined before the thread goes: shutdownNow would drop the reader's queued resumption.
            reader.cancelAndJoin()
            readerDispatcher.close()
        }
    }

    @Test
    fun identityBalance_unavailableAfterItsProof_thenAReplacedManager_isProvedAgain() =
        assertAReplacedManagerIsProved { ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT) }

    @Test
    fun identityBalance_busyAfterItsProof_thenAReplacedManager_isProvedAgain() =
        assertAReplacedManagerIsProved { throw DashSdkError.PlatformWallet.ShieldedBalanceBusy("busy") }

    private fun ownershipEntry(kindTag: Int, counterparty: ByteArray = ByteArray(0), identityId: ByteArray = ByteArray(0)) =
        toShieldedActivityEntry(
            activity(entryId = 1, direction = 1, status = 1, kindTag = kindTag, fee = 1L, hasFee = true)
        )!!.copy(counterparty = counterparty, identityId = identityId)

    @Test
    fun counterpartyOwnership_resolvesEachKindAgainstTheGivenWallet() = runBlocking {
        val source = readySource()
        val service = service(source)
        val hash = ByteArray(20) { 0x11 }
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val address = org.bitcoinj.core.Base58.encodeChecked(140, hash)
        val identity = ByteArray(32) { 0x22 }
        val hashHex = "11".repeat(20)
        val withdrawal = ownershipEntry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = p2pkh)
        val unshield = ownershipEntry(ShieldedActivityKindTag.UNSHIELD, counterparty = byteArrayOf(0) + hash)
        val topUp = ownershipEntry(ShieldedActivityKindTag.IDENTITY_TOP_UP, identityId = identity)

        // Nothing stored for this wallet: external.
        assertEquals(CounterpartyOwnership.EXTERNAL, service.counterpartyOwnership(walletIdHex, withdrawal))
        assertEquals(CounterpartyOwnership.EXTERNAL, service.counterpartyOwnership(walletIdHex, unshield))
        assertEquals(CounterpartyOwnership.EXTERNAL, service.counterpartyOwnership(walletIdHex, topUp))

        source.ownCoreAddresses += walletIdHex to address
        source.ownPlatformHashes += walletIdHex to hashHex
        source.ownIdentities += walletIdHex to "22".repeat(32)
        // Own address, payout not yet on Core (withdrawal queue): an own move.
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, withdrawal))
        source.coreReceipts[walletIdHex to address] = listOf(CoreReceiptCandidate(1L, 1_000L))
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, withdrawal))
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, unshield))
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, topUp))
        // Scoped to the wallet asked about: another wallet's rows do not count.
        val other = "cd".repeat(32)
        assertEquals(CounterpartyOwnership.EXTERNAL, service.counterpartyOwnership(other, withdrawal))

        // Undecodable counterparty or a malformed wallet id: unknown.
        assertEquals(
            CounterpartyOwnership.UNKNOWN,
            service.counterpartyOwnership(walletIdHex, ownershipEntry(ShieldedActivityKindTag.WITHDRAWAL, ByteArray(5)))
        )
        assertEquals(CounterpartyOwnership.UNKNOWN, service.counterpartyOwnership("zz", withdrawal))
        // A failed READ is not an answer: it throws, for the caller to retry.
        source.ownershipFailure = IllegalStateException("db closed")
        for (e in listOf(withdrawal, unshield, topUp)) {
            try {
                service.counterpartyOwnership(walletIdHex, e)
                fail("expected ShieldedStoreReadException")
            } catch (expected: ShieldedStoreReadException) {
            }
        }
    }

    @Test
    fun counterpartyOwnership_onePayoutSettlesOneOfTwoWithdrawalsToTheSameAddress() = runBlocking {
        // Field case (pre-review finding 2): two withdrawals queued to the same unreserved
        // change address; the first payout hid BOTH rows, the still-queued one included.
        val source = readySource()
        val service = service(source)
        val hash = ByteArray(20) { 0x11 }
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val address = org.bitcoinj.core.Base58.encodeChecked(140, hash)
        source.ownCoreAddresses += walletIdHex to address
        val t0 = 1_700_000_000_000L
        fun withdrawalRow(id: Int, credits: Long, atMs: Long, status: Int = 0) = activity(
            entryId = id, direction = 1, status = status, amount = credits, createdAtMs = atMs,
            kindTag = ShieldedActivityKindTag.WITHDRAWAL
        ).copy(counterparty = p2pkh)
        val first = withdrawalRow(1, 50_000_000L, t0)
        val second = withdrawalRow(2, 70_000_000L, t0 + 60_000L)
        source.activityFlow.value = listOf(first, second)
        val firstEntry = toShieldedActivityEntry(first)!!
        val secondEntry = toShieldedActivityEntry(second)!!

        // Only the SECOND withdrawal's payout (its principal less the Core fee) has landed.
        source.coreReceipts[walletIdHex to address] =
            listOf(CoreReceiptCandidate(70_000L - withdrawalCoreFeeDuffs(), t0 + 120_000L))
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, firstEntry))
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, secondEntry))

        // A receipt of neither amount still settles exactly one of them (the earlier).
        source.coreReceipts[walletIdHex to address] = listOf(CoreReceiptCandidate(1L, t0 + 120_000L))
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, firstEntry))
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, secondEntry))

        // Both payouts landed: both settled.
        source.coreReceipts[walletIdHex to address] = listOf(
            CoreReceiptCandidate(50_000L - withdrawalCoreFeeDuffs(), t0 + 90_000L),
            CoreReceiptCandidate(70_000L - withdrawalCoreFeeDuffs(), t0 + 120_000L)
        )
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, firstEntry))
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, secondEntry))

        // A failed withdrawal is never paid and consumes no receipt.
        val failed = withdrawalRow(1, 50_000_000L, t0, status = 2)
        source.activityFlow.value = listOf(failed, second)
        source.coreReceipts[walletIdHex to address] = listOf(CoreReceiptCandidate(1L, t0 + 120_000L))
        assertEquals(CounterpartyOwnership.OWN, service.counterpartyOwnership(walletIdHex, toShieldedActivityEntry(failed)!!))
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, secondEntry))
    }

    @Test
    fun counterpartyOwnerships_resolveOneSnapshot_readingEachAddressOnce_andNeverTheActivityTable() = runBlocking {
        val source = readySource()
        val service = service(source)
        val hash = ByteArray(20) { 0x11 }
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val address = org.bitcoinj.core.Base58.encodeChecked(140, hash)
        val foreignHash = ByteArray(20) { 0x33 }
        val foreign = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + foreignHash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        source.ownCoreAddresses += walletIdHex to address
        source.ownIdentities += walletIdHex to "22".repeat(32)
        val t0 = 1_700_000_000_000L
        fun withdrawal(id: Int, credits: Long, atMs: Long, to: ByteArray = p2pkh, status: Int = 0) = toShieldedActivityEntry(
            activity(
                entryId = id, direction = 1, status = status, amount = credits, createdAtMs = atMs,
                kindTag = ShieldedActivityKindTag.WITHDRAWAL
            ).copy(counterparty = to)
        )!!
        val first = withdrawal(1, 50_000_000L, t0)
        val second = withdrawal(2, 70_000_000L, t0 + 60_000L)
        val failed = withdrawal(3, 70_000_000L, t0 + 30_000L, status = 2)
        val external = withdrawal(4, 10_000_000L, t0, to = foreign)
        val topUp = ownershipEntry(ShieldedActivityKindTag.IDENTITY_TOP_UP, identityId = ByteArray(32) { 0x22 })
            .copy(id = "aa".repeat(32))
        val sent = ownershipEntry(ShieldedActivityKindTag.SENT).copy(id = "bb".repeat(32))
        val snapshot = listOf(first, second, failed, external, topUp, sent)
        // The store's table must not be re-read: a failing read proves it.
        source.activityFailure = IllegalStateException("must not be read")
        source.coreReceipts[walletIdHex to address] =
            listOf(CoreReceiptCandidate(70_000L - withdrawalCoreFeeDuffs(), t0 + 120_000L))

        val result = service.counterpartyOwnerships(walletIdHex, snapshot)

        fun key(e: ShieldedActivityEntry) = shieldedHistoryRowId(e.accountIndex, e.id)
        assertEquals(CounterpartyOwnership.OWN, result[key(first)])
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, result[key(second)])
        assertEquals(CounterpartyOwnership.OWN, result[key(failed)])
        assertEquals(CounterpartyOwnership.EXTERNAL, result[key(external)])
        assertEquals(CounterpartyOwnership.OWN, result[key(topUp)])
        assertEquals(CounterpartyOwnership.UNKNOWN, result[key(sent)])
        assertEquals(listOf(address), source.coreReceiptReads)

        // The single-entry path agrees (it reads the table).
        source.activityFailure = null
        source.activityFlow.value = emptyList()
        assertEquals(CounterpartyOwnership.OWN_PAID_ON_CORE, service.counterpartyOwnership(walletIdHex, second))

        // A failed read is not an answer.
        source.ownershipFailure = IllegalStateException("db closed")
        try {
            service.counterpartyOwnerships(walletIdHex, snapshot)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
    }

    @Test
    fun counterpartyOwnership_withoutNetworkVersions_isUnknownForWithdrawals() = runBlocking {
        val source = readySource()
        val service = service(source, coreScriptToAddress = { null })
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + ByteArray(20) + byteArrayOf(0x88.toByte(), 0xac.toByte())
        assertEquals(
            CounterpartyOwnership.UNKNOWN,
            service.counterpartyOwnership(walletIdHex, ownershipEntry(ShieldedActivityKindTag.WITHDRAWAL, p2pkh))
        )
    }

    @Test
    fun ownShieldLockNoteCredits_lockValueMinusTheCurrentPoolFee_failedReadThrows() = runBlocking {
        val source = readySource()
        val service = service(source)
        // No lock: empty, and the fee is not even read.
        source.feeCredits = { throw IllegalStateException("must not be read") }
        assertEquals(emptyList<Long>(), service.ownShieldLockNoteCredits(walletIdHex))

        source.feeCredits = { 20_000L }
        source.shieldLocks = {
            listOf(
                PendingWalletShieldLock("aa:0", 5, 100_000L),
                // At or below the pool fee: it can have credited no note.
                PendingWalletShieldLock("bb:0", 4, 50_000L)
            )
        }
        // 100_000 duffs = 100_000_000 credits − (20_000 + 50_000 duffs × 1000).
        assertEquals(listOf(49_980_000L), service.ownShieldLockNoteCredits(walletIdHex))
        assertEquals(emptyList<Long>(), service.ownShieldLockNoteCredits("zz"))

        // Unreadable is not "no locks".
        source.shieldLocks = { throw IllegalStateException("db closed") }
        try {
            service.ownShieldLockNoteCredits(walletIdHex)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        source.shieldLocks = { listOf(PendingWalletShieldLock("aa:0", 5, 100_000L)) }
        source.feeCredits = { throw IllegalStateException("manager gone") }
        try {
            service.ownShieldLockNoteCredits(walletIdHex)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
    }

    @Test
    fun notePositionsByCmx_keysEveryNoteByCmxHex_failedReadThrows() = runBlocking {
        val source = readySource()
        val service = service(source)
        source.notesFlow.value = listOf(note(value = 1L, nullifierSeed = 1).copy(position = 7L))
        source.spentNotesFlow.value = listOf(note(value = 2L, isSpent = true, nullifierSeed = 2).copy(position = 3L))
        assertEquals(
            mapOf("65".repeat(32) to 7L, "66".repeat(32) to 3L),
            service.notePositionsByCmx(walletIdHex)
        )
        assertEquals(emptyMap<String, Long>(), service.notePositionsByCmx("zz"))
    }

    @Test
    fun lastScannedNotePosition_isOneBelowTheNextIndexOfTheWalletsOwnAccount_failedReadThrows() = runBlocking {
        val source = readySource()
        val service = service(source)
        source.lastSyncedIndex = { account -> if (account == 0) 101L else 7L }
        assertEquals(100L, service.lastScannedNotePosition(walletIdHex))
        assertNull(service.lastScannedNotePosition("zz"))
        // Rewound by a rescan: no position, never -1.
        source.lastSyncedIndex = { 0L }
        assertNull(service.lastScannedNotePosition(walletIdHex))
        // A completed scan of an empty tree: nothing precedes the first note.
        source.emptyScan = { account -> account == 0 }
        assertEquals(-1L, service.lastScannedNotePosition(walletIdHex))
        // Nothing stored: unknown, whatever was announced.
        source.lastSyncedIndex = { null }
        assertNull(service.lastScannedNotePosition(walletIdHex))

        source.lastSyncedIndex = { 0L }
        source.emptyScan = { throw IllegalStateException("manager gone") }
        try {
            service.lastScannedNotePosition(walletIdHex)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }

        source.lastSyncedIndex = { throw IllegalStateException("db closed") }
        try {
            service.lastScannedNotePosition(walletIdHex)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
    }

    @Test
    fun aCompletedEmptyScan_isOnlyOneThatEndedAtZeroInThisSession() {
        fun account(lastScannedIndex: Long?, source: ShieldedBalanceSource) =
            ShieldedLocalAccountBalance(0L, established = true, lastScannedIndex = lastScannedIndex, source = source)

        assertTrue(isCompletedEmptyScan(account(0L, ShieldedBalanceSource.SCANNED_THIS_SESSION)))
        // A rescan keeps the index the last completed scan reached.
        assertFalse(isCompletedEmptyScan(account(9L, ShieldedBalanceSource.SCANNED_THIS_SESSION)))
        // A rewound index restored after a restart, or no scan at all.
        assertFalse(isCompletedEmptyScan(account(0L, ShieldedBalanceSource.RESTORED)))
        assertFalse(isCompletedEmptyScan(account(null, ShieldedBalanceSource.NO_HISTORY)))
        assertFalse(isCompletedEmptyScan(null))
    }

    @Test
    fun noteValuesByCmx_ownAndOutgoingNotes_failedReadThrows() = runBlocking {
        val source = readySource()
        val service = service(source)
        source.notesFlow.value = listOf(note(value = 11L, nullifierSeed = 1))
        source.spentNotesFlow.value = listOf(note(value = 22L, isSpent = true, nullifierSeed = 2))
        source.outgoingFlow.value = listOf(
            ShieldedOutgoingNoteEntity(
                walletId = walletIdBytes,
                accountIndex = 0,
                cmx = ByteArray(32) { 9 },
                recipient = ByteArray(43),
                value = 33L,
                memo = ByteArray(0),
                blockHeight = 1L,
                createdAt = java.util.Date(0),
                lastUpdated = java.util.Date(0)
            )
        )
        val values = service.noteValuesByCmx(walletIdHex)
        assertEquals(mapOf("65".repeat(32) to 11L, "66".repeat(32) to 22L), values.own)
        assertEquals(mapOf("09".repeat(32) to 33L), values.outgoing)
        // Value-free toString.
        assertFalse(values.toString().contains("33"))
        // A malformed wallet id reads nothing; a failed read is never "no notes".
        assertTrue(service.noteValuesByCmx("zz").own.isEmpty())
        source.outgoingFailure = IllegalStateException("db closed")
        try {
            service.noteValuesByCmx(walletIdHex)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
    }

    @Test
    fun activityEntity_carriesNoteCmxs() {
        val cmxs = ByteArray(64) { it.toByte() }
        val entry = toShieldedActivityEntry(
            activity(entryId = 1, direction = 0, status = 1, kindTag = 2).copy(noteCmxs = cmxs)
        )!!
        assertArrayEquals(cmxs, entry.noteCmxs)
    }

    @Test
    fun activityEntity_carriesSpentNullifiers() {
        val nullifiers = ByteArray(64) { (it + 1).toByte() }
        val entry = toShieldedActivityEntry(
            activity(entryId = 1, direction = 1, status = 1, kindTag = 3).copy(spentNullifiers = nullifiers)
        )!!
        assertArrayEquals(nullifiers, entry.spentNullifiers)
        assertEquals(0, toShieldedActivityEntry(activity(entryId = 2, direction = 1, status = 1, kindTag = 3))!!.spentNullifiers.size)
    }

    @Test
    fun activityEntity_carriesCounterpartyAndIdentity_toStringRedacts() {
        val entity = activity(entryId = 1, direction = 1, status = 1, kindTag = 5, amount = 123_456_000L)
            .copy(counterparty = byteArrayOf(9, 8, 7), identityId = ByteArray(32) { 3 })
        val entry = toShieldedActivityEntry(entity)!!
        assertArrayEquals(byteArrayOf(9, 8, 7), entry.counterparty)
        assertArrayEquals(ByteArray(32) { 3 }, entry.identityId)
        assertFalse(entry.toString().contains("123456"))
        assertFalse(entry.toString().contains(entry.id))
    }

    @Test
    fun activityOrNotReady_nullBeforeReady_thenTheReadyWalletsRealList() = runBlocking {
        val source = readySource()
        val service = service(source)

        // Unknown is not empty: not-ready is null, not an empty list.
        assertNull(service.observeShieldedActivityOrNotReady().first())
        assertTrue(service.ensureShieldedReady())

        val empty = service.observeShieldedActivityOrNotReady().first()
        assertNotNull(empty)
        assertTrue(empty!!.entries.isEmpty())

        source.activityFlow.value = listOf(activity(entryId = 1, direction = 1, status = 1))
        assertEquals(1, service.observeShieldedActivityOrNotReady().first()!!.entries.size)
    }

    @Test
    fun activityFlow_emptyBeforeReady_thenMapsSortsAndFilters() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertTrue(service.observeShieldedActivity().first().isEmpty())

        source.activityFlow.value = listOf(
            activity(entryId = 1, direction = 1, status = 1, amount = 2_000L, createdAtMs = 100L),
            activity(
                entryId = 2, direction = 0, status = 0, amount = 5_000L, createdAtMs = 300L,
                memo = textMemo("thanks!")
            ),
            activity(entryId = 3, direction = 2, status = 1, amount = 1_000L, createdAtMs = 200L),
            // Kept, as failed.
            activity(entryId = 4, direction = 0, status = 2, amount = 9_000L, createdAtMs = 400L),
            // Filtered: unknown direction tag.
            activity(entryId = 5, direction = 9, status = 1, amount = 9_000L, createdAtMs = 500L)
        )
        assertTrue(service.ensureShieldedReady())

        val all = service.observeShieldedActivity().first()
        assertEquals(4, all.size)
        // Newest first.
        assertEquals(listOf(400L, 300L, 200L, 100L), all.map { it.timestampMs })
        assertEquals(ShieldedActivityStatus.FAILED, all[0].status)
        val entries = all.drop(1)

        val received = entries[0]
        assertEquals(ShieldedActivityDirection.IN, received.direction)
        assertEquals(Dash(5L), received.amount)
        assertEquals("thanks!", received.memo)
        assertTrue(received.pending)
        assertEquals("02" + "00".repeat(31), received.id)

        val internal = entries[1]
        assertEquals(ShieldedActivityDirection.INTERNAL, internal.direction)
        assertFalse(internal.pending)
        assertNull(internal.memo)

        assertEquals(ShieldedActivityDirection.OUT, entries[2].direction)
    }

    // ── Receive address ───────────────────────────────────────────────────

    @Test
    fun receiveAddress_encodesDefaultOrchardAddress_roundTrip() = runBlocking {
        val source = readySource().apply { defaultAddress = recipientRaw43 }
        val address = service(source).shieldedReceiveAddress()

        assertNotNull(address)
        assertTrue(address!!.startsWith("tdash1"))
        assertArrayEquals(recipientRaw43, decodeOrchardAddress(address, hrp))
    }

    @Test
    fun receiveAddress_nullWhenNoBoundShieldedSubWallet() = runBlocking {
        val source = readySource().apply { defaultAddress = null }
        assertNull(service(source).shieldedReceiveAddress())
    }

    @Test
    fun receiveAddress_nullWhenNotReady() = runBlocking {
        val source = FakeSource(hasSupport = true, boundWalletId = { null })
        assertNull(service(source).shieldedReceiveAddress())
    }

    @Test
    fun platformReceiveAddress_isTheSourcesUnusedPlatformAddress() = runBlocking {
        val source = readySource().apply {
            platformAddress = { "tdash1qownused" }
            unusedPlatformAddress = { "tdash1qunused" }
        }
        assertEquals("tdash1qunused", service(source).platformReceiveAddress())
    }

    @Test
    fun platformReceiveAddress_nullWhenNoUnusedAddress_neverTheUsedFallback() = runBlocking {
        // The self-payment lookup still has an address; Receive must not show it.
        val source = readySource().apply {
            platformAddress = { "tdash1qownused" }
            unusedPlatformAddress = { null }
        }
        assertNull(service(source).platformReceiveAddress())
    }

    @Test
    fun lowestUnusedOrNull_allUsed_isNull_oneUnused_isThatRow() {
        data class Row(val index: Int, val used: Boolean)
        fun pick(rows: List<Row>) = lowestUnusedOrNull(rows, isUsed = { it.used }, index = { it.index })

        assertNull(pick(emptyList()))
        assertNull(pick(listOf(Row(0, true), Row(1, true), Row(2, true))))
        assertEquals(Row(1, false), pick(listOf(Row(0, true), Row(1, false), Row(2, true))))
        assertEquals(Row(2, false), pick(listOf(Row(5, false), Row(0, true), Row(2, false))))
    }

    @Test
    fun unadvertisedOwnRowOrNull_neverPicksTheRowReceiveAdvertises() {
        data class Row(val index: Int, val used: Boolean, val account: Int = 0)
        fun advertised(rows: List<Row>) = lowestUnusedOrNull(rows, isUsed = { it.used }, index = { it.index })
        fun pick(rows: List<Row>, eligible: (Row) -> Boolean = { true }) =
            unadvertisedOwnRowOrNull(rows, isUsed = { it.used }, isReserved = { false }, index = { it.index }, eligible = eligible)

        // The next unused row above the advertised one.
        val rows = listOf(Row(0, true), Row(1, false), Row(2, false), Row(3, false))
        assertEquals(Row(1, false), advertised(rows))
        assertEquals(Row(2, false), pick(rows))
        // Nothing but the advertised row: none.
        assertNull(pick(listOf(Row(4, false))))
        assertNull(pick(emptyList()))
        // The advertised row is computed over ALL rows, before the caller's filter: a filter
        // that drops a lower unused row must not promote the advertised one.
        val filtered = pick(rows) { it.index != 2 }
        assertEquals(Row(3, false), filtered)
        // The filter drops every other unused row: none, never the advertised or a used row.
        assertNull(pick(rows) { it.index != 2 && it.index != 3 })
        assertTrue(pick(rows) !== advertised(rows))
    }

    @Test
    fun unadvertisedOwnRowOrNull_neverFallsBackToAUsedRow() {
        // A used row was advertised and paid before: a payer who had it could link the
        // self-payment to the wallet, so with no other unused row there is no address at all.
        data class Row(val index: Int, val used: Boolean)
        fun pick(rows: List<Row>) =
            unadvertisedOwnRowOrNull(rows, isUsed = { it.used }, isReserved = { false }, index = { it.index })

        // Only the advertised row is unused, the rest are used.
        assertNull(pick(listOf(Row(0, true), Row(1, false), Row(2, true))))
        assertNull(pick(listOf(Row(3, true), Row(1, true), Row(0, false))))
        // Every row used (nothing advertised).
        assertNull(pick(listOf(Row(2, true), Row(0, true))))
    }

    @Test
    fun advertisedRowOrNull_skipsReservedRows_noReservation_isLowestUnused() {
        data class Row(val index: Int, val used: Boolean)
        fun shown(rows: List<Row>, reserved: Set<Int>) =
            advertisedRowOrNull(rows, isUsed = { it.used }, isReserved = { it.index in reserved }, index = { it.index })

        val rows = listOf(Row(0, true), Row(1, false), Row(2, false), Row(3, false), Row(4, false))
        // No pending funding: unchanged, the lowest unused row.
        assertEquals(Row(1, false), shown(rows, emptySet()))
        assertEquals(lowestUnusedOrNull(rows, isUsed = { it.used }, index = { it.index }), shown(rows, emptySet()))
        // The advertised row was paid while a Core -> Platform funding holds the next two (its
        // destination and remainder): Receive moves past both, never onto either.
        val paid = listOf(Row(0, true), Row(1, true), Row(2, false), Row(3, false), Row(4, false))
        assertEquals(Row(4, false), shown(paid, setOf(2, 3)))
        // Every unused row reserved: nothing shown, never a used or reserved row.
        assertNull(shown(paid.take(4), setOf(2, 3)))
    }

    @Test
    fun unadvertisedOwnRowOrNull_neverPicksAReservedRow_norTheRowReceiveNowShows() {
        data class Row(val index: Int, val used: Boolean)
        val rows = listOf(Row(0, true), Row(1, false), Row(2, false), Row(3, false), Row(4, false))
        for (reserved in listOf(emptySet(), setOf(1), setOf(2), setOf(1, 2), setOf(2, 3), setOf(1, 2, 3))) {
            val isReserved = { r: Row -> r.index in reserved }
            val shown = advertisedRowOrNull(rows, isUsed = { it.used }, isReserved = isReserved, index = { it.index })
            val picked = unadvertisedOwnRowOrNull(rows, isUsed = { it.used }, isReserved = isReserved, index = { it.index })
            assertTrue("reserved $reserved: picked $picked", picked == null || (picked.index !in reserved && picked != shown))
            assertTrue(picked == null || !picked.used)
        }
        // Receive skips reserved row 1 and shows 2, so the self-payment takes 3, not 2.
        assertEquals(
            Row(3, false),
            unadvertisedOwnRowOrNull(rows, isUsed = { it.used }, isReserved = { it.index == 1 }, index = { it.index })
        )
        // Only reserved rows and the shown one left: none.
        assertNull(
            unadvertisedOwnRowOrNull(rows.take(4), isUsed = { it.used }, isReserved = { it.index in setOf(1, 2) }, index = { it.index })
        )
    }

    @Test
    fun reservedPlatformAddressHashes_areThePendingAndUnconfirmedDestinationsAndRemainders() {
        assertEquals(emptySet<String>(), reservedPlatformAddressHashes(null, emptyList()))
        assertEquals(
            setOf(hex20(1), hex20(2), hex20(3), hex20(4)),
            reservedPlatformAddressHashes(
                fundingRecord(1, 2),
                listOf(fundingRecord(3, 4, outPointHex = "${"cd".repeat(32)}:0").asCompletionUnconfirmed())
            )
        )
        val reserved = setOf(hex20(1))
        assertTrue(isReservedPlatformRow(reserved, 0, ByteArray(20) { 1 }))
        assertFalse(isReservedPlatformRow(reserved, 0, ByteArray(20) { 2 }))
        assertFalse(isReservedPlatformRow(reserved, 1, ByteArray(20) { 1 }))
    }

    @Test
    fun platformReceiveAddress_skipsThePendingFundingsAddresses() = runBlocking {
        val source = readySource()
        val store = FundingStore(
            record = fundingRecord(1, 2),
            unconfirmed = listOf(fundingRecord(3, 4, outPointHex = "${"cd".repeat(32)}:0").asCompletionUnconfirmed())
        )
        assertEquals("tdash1unusedplatformaddress", service(source, fundingStore = store).platformReceiveAddress())
        assertEquals(setOf(hex20(1), hex20(2), hex20(3), hex20(4)), source.lastReservedHashes)

        // No pending funding: nothing reserved, unchanged.
        val plain = readySource()
        assertEquals("tdash1unusedplatformaddress", service(plain).platformReceiveAddress())
        assertEquals(emptySet<String>(), plain.lastReservedHashes)
    }

    @Test
    fun platformReceiveAddress_fundingStoreUnreadable_isNull_withoutALookup() = runBlocking {
        for (store in listOf(
            FundingStore(readFailure = java.io.IOException("datastore")),
            FundingStore(unconfirmedFailure = IllegalStateException("malformed pending platform funding"))
        )) {
            val source = readySource()
            assertNull(service(source, fundingStore = store).platformReceiveAddress())
            assertNull(source.lastReservedHashes)
        }
    }

    @Test
    fun selfPaymentAddress_skipsThePendingFundingsAddresses_unreadable_refuses() = runBlocking {
        val source = readySource()
        val store = FundingStore(record = fundingRecord(1, 2))
        assertEquals("tdash1ownplatformaddress", service(source, fundingStore = store).pick())
        assertEquals(setOf(hex20(1), hex20(2)), source.lastReservedHashes)

        val failing = FundingStore(readFailure = java.io.IOException("datastore"))
        val refused = readySource()
        assertNull(service(refused, fundingStore = failing).pick())
        assertTrue(service(refused, fundingStore = failing).unshieldToCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertNull(refused.lastReservedHashes)
        assertEquals(0, refused.broadcastCalls)
    }

    @Test
    fun platformReceiveAddress_nullWhenFlagOffOrNotReady() = runBlocking {
        assertNull(service(readySource(), enabled = false).platformReceiveAddress())
        val notBound = FakeSource(hasSupport = true, boundWalletId = { null })
        assertNull(service(notBound).platformReceiveAddress())
    }

    @Test
    fun platformReceiveAddress_lookupFailure_isNullNotThrown() = runBlocking {
        val source = readySource().apply {
            unusedPlatformAddress = { throw DashSdkError.InternalError("room read failed") }
        }
        assertNull(service(source).platformReceiveAddress())
    }

    // ── Writes: preflights are NotBroadcast without a broadcast attempt ───

    @Test
    fun writes_nonPositiveAmount_isNotBroadcast_withoutSourceCalls() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertTrue(service.shieldFromCredits(Dash.ZERO) is SdkWriteResult.NotBroadcast)
        assertTrue(service.unshieldToCredits(Dash(-1)) is SdkWriteResult.NotBroadcast)
        assertTrue(
            service.transferShielded(recipientAddress, Dash.ZERO, null) is SdkWriteResult.NotBroadcast
        )
        assertEquals(0, source.interactions())
    }

    @Test
    fun writes_runtimeNotReady_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = FakeSource(hasSupport = true, boundWalletId = { null })
        val result = service(source).shieldFromCredits(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun write_autoRunsBringUp_whenNotReadyYet() = runBlocking {
        val source = readySource()
        val result = service(source).shieldFromCredits(Dash.COIN)

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.configureCalls)
        assertEquals(1, source.bindCalls)
        // 1 DASH = 1e8 duffs = 1e11 credits.
        assertEquals(100_000_000_000L, source.lastAmountCredits)
    }

    @Test
    fun transfer_malformedOrWrongNetworkAddress_isNotBroadcast_withoutSourceCalls() = runBlocking {
        val source = readySource()
        val service = service(source)

        // Garbage, a wrong-HRP (mainnet) encoding, and a platform-style
        // payload under the right HRP must all be rejected app-side.
        val mainnetAddress = encodeOrchardAddress(recipientRaw43, "dash")!!
        val platformPayload = Bech32m.encode(hrp, ByteArray(21) { 0xb0.toByte() })!!

        for (bad in listOf("not-an-address", mainnetAddress, platformPayload)) {
            assertTrue(
                service.transferShielded(bad, Dash.COIN, null) is SdkWriteResult.NotBroadcast
            )
        }
        assertEquals(0, source.interactions())
    }

    @Test
    fun transfer_memoOverLimit_isNotBroadcast_withoutSourceCalls() = runBlocking {
        val source = readySource()
        val result = service(source)
            .transferShielded(recipientAddress, Dash.COIN, "x".repeat(MAX_SHIELDED_MEMO_BYTES + 1))

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.interactions())
    }

    @Test
    fun transfer_success_mapsAddressAmountAndMemo() = runBlocking {
        val source = readySource()
        val memo = "m".repeat(MAX_SHIELDED_MEMO_BYTES) // exactly at the limit
        val result = service(source).transferShielded(recipientAddress, Dash(250), " $memo ")

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
        assertArrayEquals(recipientRaw43, source.lastRecipientRaw43)
        assertEquals(250_000L, source.lastAmountCredits)
        assertEquals(memo, source.lastMemo)
    }

    /**
     * 12.1.0 mainnet feedback: a Shielded → Shielded send reported Sent only when the
     * post-broadcast sync pass finished (14.5 s after the broadcast). The send returns
     * without waiting for a pass; the only pass after it is the settlement driver's, which
     * [endLocalSpend] starts for the runtime that sent (no unbound extra pass that could take
     * a restarted runtime's scan slot from its settlement passes).
     */
    @Test
    fun transfer_broadcast_returnsWithoutWaitingForThePostSendSyncPass() = runBlocking {
        val source = readySource()
        val passGate = CompletableDeferred<Unit>()
        source.onSyncNowSuspend = { passGate.await() }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = scopedService(source, config(true), sweepScope)
            assertTrue(service.ensureShieldedReady())

            val result = withTimeout(5_000) {
                service.transferShieldedExternal(recipientAddress, Dash.COIN, walletIdHex)
            }

            assertTrue(result is SdkWriteResult.Broadcast)
            assertEquals(1, source.broadcastCalls)
            // The balance still refreshes: the settlement driver's first pass is running
            // (blocked on the gate), and no other pass was requested beside it.
            withTimeout(5_000) { while (source.syncNowCalls.get() < 1) delay(10) }
            delay(200)
            assertEquals("only the settlement driver's pass", 1, source.syncNowCalls.get())
            assertFalse("the pass is still blocked", passGate.isCompleted)
        } finally {
            passGate.complete(Unit)
            sweepScope.cancel()
        }
    }

    /** As [transfer_broadcast_returnsWithoutWaitingForThePostSendSyncPass], for Core → Shielded. */
    @Test
    fun shieldFromWalletToAddress_completed_returnsWithoutWaitingForThePostSendSyncPass() = runBlocking {
        val source = readySource()
        val passGate = CompletableDeferred<Unit>()
        source.onSyncNowSuspend = { passGate.await() }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = scopedService(source, config(true), sweepScope, progress = { caughtUpProgress() })
            assertTrue(service.ensureShieldedReady())

            val result = withTimeout(5_000) {
                service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, walletIdHex)
            }

            assertEquals(
                SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.COMPLETED, null)),
                result
            )
            // Only the settlement driver's pass, as above.
            withTimeout(5_000) { while (source.syncNowCalls.get() < 1) delay(10) }
            delay(200)
            assertEquals("only the settlement driver's pass", 1, source.syncNowCalls.get())
            assertFalse("the pass is still blocked", passGate.isCompleted)
        } finally {
            passGate.complete(Unit)
            sweepScope.cancel()
        }
    }

    @Test
    fun transfer_toTheWalletsOwnShieldedAddress_isRefused_anUnreadableOwnAddressRefusesToo() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        source.defaultAddress = recipientRaw43.copyOf()
        val own = service.transferShieldedExternal(recipientAddress, Dash.COIN, walletIdHex)
        assertTrue(own is SdkWriteResult.NotBroadcast)
        own as SdkWriteResult.NotBroadcast
        assertEquals(REASON_OWN_SHIELDED_RECIPIENT, own.reason)
        assertEquals(NotSentReason.OWN_SHIELDED_ADDRESS, notSentReasonFor(own))
        assertEquals(0, source.broadcastCalls)

        // Fails closed: an unbound or unreadable own address never lets the transfer through.
        source.defaultAddress = null
        assertTrue(service.transferShieldedExternal(recipientAddress, Dash.COIN, walletIdHex) is SdkWriteResult.NotBroadcast)
        source.defaultAddress = ByteArray(43) { 7 }
        source.defaultAddressFailure = IllegalStateException("store closed")
        val unreadable = service.transferShieldedExternal(recipientAddress, Dash.COIN, walletIdHex)
        assertTrue(unreadable is SdkWriteResult.NotBroadcast)
        assertEquals(NotSentReason.GENERIC, notSentReasonFor(unreadable as SdkWriteResult.NotBroadcast))
        assertEquals(0, source.broadcastCalls)

        // Someone else's address still goes out.
        source.defaultAddressFailure = null
        assertTrue(service.transferShieldedExternal(recipientAddress, Dash.COIN, walletIdHex) is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun transfer_blankMemo_isSentAsNull() = runBlocking {
        val source = readySource()
        assertTrue(
            service(source).transferShielded(recipientAddress, Dash.COIN, "  ")
                is SdkWriteResult.Broadcast
        )
        assertNull(source.lastMemo)
    }

    @Test
    fun unshield_targetsOwnPlatformAddress() = runBlocking {
        val source = readySource().apply { platformAddress = { "tdash1qown" } }
        val result = service(source).unshieldToCredits(Dash(7))

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals("tdash1qown", source.lastPlatformTarget)
        assertEquals(7_000L, source.lastAmountCredits)
    }

    @Test
    fun unshield_noPlatformAddress_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = readySource().apply { platformAddress = { null } }
        val result = service(source).unshieldToCredits(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun unshield_platformAddressLookupFailure_isNotBroadcast() = runBlocking {
        val source = readySource().apply {
            platformAddress = { throw DashSdkError.InternalError("room read failed") }
        }
        val result = service(source).unshieldToCredits(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    // ── Self-unshield destination reservation (PR #1683 review) ──────────

    /** Rows A (index 0, advertised), B (1) and C (2), all unused. */
    private fun threeRows() = listOf(
        FakeSource.Row("tdash1rowa", 0, hex20(0xA)),
        FakeSource.Row("tdash1rowb", 1, hex20(0xB)),
        FakeSource.Row("tdash1rowc", 2, hex20(0xC))
    )

    /** Starts an unshield parked inside the proof; returns it with its gates. */
    private fun CoroutineScope.parkedUnshield(
        service: ShieldedBalanceServiceImpl,
        source: FakeSource,
        outcome: suspend () -> Unit = {}
    ): Triple<kotlinx.coroutines.Deferred<SdkWriteResult<Unit>>, CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        source.onUnshieldSuspend = {
            entered.complete(Unit)
            release.await()
            outcome()
        }
        val write = async(Dispatchers.Default) { service.unshieldToCredits(Dash.COIN) }
        return Triple(write, entered, release)
    }

    @Test
    fun unshieldInFlight_advertisedRowMarkedUsed_receiveSkipsTheUnshieldDestination() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        assertEquals("tdash1rowa", service.platformReceiveAddress())

        val (write, entered, release) = parkedUnshield(service, source)
        withTimeout(5_000) { entered.await() }
        assertEquals("tdash1rowb", source.lastPlatformTarget)
        // An incoming payment to A lands during the proof: sync marks A used.
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())

        release.complete(Unit)
        assertTrue(withTimeout(5_000) { write.await() } is SdkWriteResult.Broadcast)
        // Broadcast: held for the process until the sync marks B used.
        assertEquals("tdash1rowc", service.platformReceiveAddress())
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
    }

    @Test
    fun unshieldInFlight_concurrentSelfPaymentPick_neverReturnsTheHeldRow() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)

        val (write, entered, release) = parkedUnshield(service, source)
        withTimeout(5_000) { entered.await() }
        assertEquals("tdash1rowb", source.lastPlatformTarget)
        // Another self-payment (internal transfer) while the proof runs: not B, not advertised A.
        assertEquals("tdash1rowc", service.pick())
        rows[0].used = true
        // A used: Receive shows C, so a self-payment has no row left either.
        assertNull(service.pick())
        assertTrue(hex20(0xB) in (source.lastReservedHashes ?: emptySet()))

        release.complete(Unit)
        assertTrue(withTimeout(5_000) { write.await() } is SdkWriteResult.Broadcast)
    }

    @Test
    fun twoConcurrentUnshields_pickDifferentRows() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val targets = java.util.Collections.synchronizedList(mutableListOf<String>())
        val bothIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        source.onUnshieldSuspend = {
            synchronized(targets) {
                targets += source.lastPlatformTarget.orEmpty()
                if (targets.size == 2) bothIn.complete(Unit)
            }
            release.await()
        }
        val first = async(Dispatchers.Default) { service.unshieldToCredits(Dash.COIN) }
        val second = async(Dispatchers.Default) { service.unshieldToCredits(Dash.COIN) }
        withTimeout(5_000) { bothIn.await() }
        release.complete(Unit)
        withTimeout(5_000) { first.await() }
        withTimeout(5_000) { second.await() }
        assertEquals(2, service.heldSelfPaymentAddressHashes().size)
        assertFalse("tdash1rowa" in service.heldSelfPaymentAddressHashes())
        assertEquals(setOf(hex20(0xB), hex20(0xC)), service.heldSelfPaymentAddressHashes())
        Unit
    }

    @Test
    fun unshieldRefusedBeforeBroadcast_keepsTheReservation() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply {
            platformRows = rows
            onUnshieldSuspend = { throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("rejected") }
        }
        val service = service(source)
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        // Still held after the refusal, so Receive and the next pick skip it.
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())
    }

    /**
     * The PR #1683 review scenario: a self-unshield holds B; during its proof the advertised A is
     * paid, so Receive advances to C and shows it to a payer; the unshield is then refused with
     * nothing submitted. Receive must not go back to B, and the next self-payment pick must not
     * take C, the row a payer has seen.
     */
    @Test
    fun unshieldRefusedAfterReceiveAdvanced_nextPickNeverTakesTheRowReceiveShowed() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        assertEquals("tdash1rowa", service.platformReceiveAddress())

        val (write, entered, release) = parkedUnshield(service, source) {
            throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("rejected")
        }
        withTimeout(5_000) { entered.await() }
        assertEquals("tdash1rowb", source.lastPlatformTarget)
        rows[0].used = true
        val shownToPayer = service.platformReceiveAddress()
        assertEquals("tdash1rowc", shownToPayer)

        release.complete(Unit)
        assertTrue(withTimeout(5_000) { write.await() } is SdkWriteResult.NotBroadcast)
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        assertEquals(shownToPayer, service.platformReceiveAddress())

        // A retry of the unshield picks neither B nor the row Receive showed.
        source.onUnshieldSuspend = {}
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Broadcast)
        assertEquals("tdash1rowd", source.lastPlatformTarget)
        assertEquals(shownToPayer, service.platformReceiveAddress())
    }

    @Test
    fun unshieldAmbiguous_keepsTheReservation() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply {
            platformRows = rows
            onUnshieldSuspend = { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("timeout") }
        }
        val service = service(source)
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Ambiguous)
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())
    }

    @Test
    fun unshieldCancelledDuringTheProof_keepsTheReservation() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val (write, entered, _) = parkedUnshield(service, source)
        withTimeout(5_000) { entered.await() }
        write.cancel()
        try {
            write.await()
            fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
        // The SDK call had started: it may have broadcast, so B stays held.
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())
    }

    @Test
    fun unshieldNoDestination_orNotP2pkh_holdsNothing_andSubmitsNothing() = runBlocking {
        val none = readySource().apply { platformRows = listOf(FakeSource.Row("tdash1rowa", 0, hex20(0xA))) }
        val noneService = service(none)
        assertTrue(noneService.unshieldToCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertTrue(noneService.heldSelfPaymentAddressHashes().isEmpty())

        val p2sh = readySource().apply { platformAddressHashHex = { null } }
        val p2shService = service(p2sh)
        assertTrue(p2shService.unshieldToCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertEquals(0, p2sh.broadcastCalls)
        assertTrue(p2shService.heldSelfPaymentAddressHashes().isEmpty())
    }

    @Test
    fun noUnshieldInFlight_receiveAndSelfPaymentUnchanged() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        assertEquals("tdash1rowa", service.platformReceiveAddress())
        assertEquals(emptySet<String>(), source.lastReservedHashes)
        assertTrue(service.heldSelfPaymentAddressHashes().isEmpty())
        assertEquals("tdash1rowb", service.pick())
        assertEquals(emptySet<String>(), source.lastReservedHashes)
    }

    /** A self-payment pick that submits nothing: the address picked, and held for the process. */
    private suspend fun ShieldedBalanceServiceImpl.pick(): String? =
        withHeldOwnPlatformAddress<String?>(walletIdHex) { it }

    // ── Internal transfer's own Platform destination hold ────────────────

    /** Starts a self-payment parked inside [ShieldedBalanceServiceImpl.withHeldOwnPlatformAddress]. */
    private fun CoroutineScope.parkedSelfPayment(
        service: ShieldedBalanceServiceImpl,
        outcome: suspend () -> Unit = {}
    ): Triple<kotlinx.coroutines.Deferred<String?>, CompletableDeferred<String?>, CompletableDeferred<Unit>> {
        val entered = CompletableDeferred<String?>()
        val release = CompletableDeferred<Unit>()
        val write = async(Dispatchers.Default) {
            service.withHeldOwnPlatformAddress<String?>(walletIdHex) {
                entered.complete(it)
                release.await()
                outcome()
                it
            }
        }
        return Triple(write, entered, release)
    }

    @Test
    fun selfPaymentInFlight_advertisedRowMarkedUsed_receiveSkipsItsDestination_keptAfterSubmission() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        assertEquals("tdash1rowa", service.platformReceiveAddress())

        val (write, entered, release) = parkedSelfPayment(service)
        assertEquals("tdash1rowb", withTimeout(5_000) { entered.await() })
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        // A payment to A lands while the transfer runs: Receive moves to C, never B.
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())

        release.complete(Unit)
        assertEquals("tdash1rowb", withTimeout(5_000) { write.await() })
        // Submitted (or ambiguous): held for the process.
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        assertEquals("tdash1rowc", service.platformReceiveAddress())
    }

    @Test
    fun selfPaymentRefusedAfterReceiveAdvanced_keepsItsDestination_nextPickSkipsTheShownRow() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val (write, entered, release) = parkedSelfPayment(service)
        assertEquals("tdash1rowb", withTimeout(5_000) { entered.await() })
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        rows[0].used = true
        val shownToPayer = service.platformReceiveAddress()
        assertEquals("tdash1rowc", shownToPayer)
        // The transfer is refused with nothing submitted (Not sent).
        release.complete(Unit)
        withTimeout(5_000) { write.await() }
        // Still held, so Receive and the next pick skip it.
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        assertEquals(shownToPayer, service.platformReceiveAddress())
        assertEquals("tdash1rowd", service.pick())
    }

    @Test
    fun selfPaymentThrowing_orCancelled_keepsItsDestination() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)

        // A supervisor scope: the block's exception must not cancel the test's own scope.
        kotlinx.coroutines.supervisorScope {
            val (failing, enteredFailing, releaseFailing) =
                parkedSelfPayment(service) { throw IllegalStateException("unclassified") }
            assertEquals("tdash1rowb", withTimeout(5_000) { enteredFailing.await() })
            releaseFailing.complete(Unit)
            try {
                withTimeout(5_000) { failing.await() }
                fail("expected the block's exception")
            } catch (e: IllegalStateException) {
                // expected: propagated, and the predicate never consulted
            }
        }
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())

        val (cancelled, enteredCancelled, _) = parkedSelfPayment(service)
        assertEquals("tdash1rowc", withTimeout(5_000) { enteredCancelled.await() })
        cancelled.cancel()
        try {
            cancelled.await()
            fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
        assertEquals(setOf(hex20(0xB), hex20(0xC)), service.heldSelfPaymentAddressHashes())
    }

    @Test
    fun selfPaymentNoRow_notP2pkh_orLookupFailure_getsNull_andHoldsNothing() = runBlocking {
        val none = readySource().apply { platformRows = listOf(FakeSource.Row("tdash1rowa", 0, hex20(0xA))) }
        val noneService = service(none)
        assertNull(noneService.withHeldOwnPlatformAddress<String?>(walletIdHex) { it })
        assertTrue(noneService.heldSelfPaymentAddressHashes().isEmpty())

        val p2sh = readySource().apply { platformAddressHashHex = { null } }
        val p2shService = service(p2sh)
        assertNull(p2shService.withHeldOwnPlatformAddress<String?>(walletIdHex) { it })
        assertTrue(p2shService.heldSelfPaymentAddressHashes().isEmpty())

        val failing = readySource().apply { platformAddress = { throw DashSdkError.InternalError("room read failed") } }
        val failingService = service(failing)
        assertNull(failingService.withHeldOwnPlatformAddress<String?>(walletIdHex) { it })
        assertTrue(failingService.heldSelfPaymentAddressHashes().isEmpty())

        assertNull(failingService.withHeldOwnPlatformAddress<String?>("not-hex") { it })
    }

    @Test
    fun selfPaymentHeld_unshieldPicksAnotherRow_andViceVersa() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val (write, entered, release) = parkedSelfPayment(service)
        assertEquals("tdash1rowb", withTimeout(5_000) { entered.await() })
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Broadcast)
        assertEquals("tdash1rowc", source.lastPlatformTarget)
        release.complete(Unit)
        withTimeout(5_000) { write.await() }
        assertEquals(setOf(hex20(0xB), hex20(0xC)), service.heldSelfPaymentAddressHashes())
    }

    @Test
    fun selfPaymentHeld_andInTheDurableFundingRecord_bothSkipped() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val store = FundingStore()
        val source = readySource().apply { platformRows = rows }
        val service = service(source, fundingStore = store)
        val (write, entered, release) = parkedSelfPayment(service)
        assertEquals("tdash1rowb", withTimeout(5_000) { entered.await() })
        // The Core → Platform route writes its durable record for the same destination.
        store.record = fundingRecord(0xB, 0xD)
        release.complete(Unit)
        withTimeout(5_000) { write.await() }
        rows[0].used = true
        assertEquals("tdash1rowc", service.platformReceiveAddress())
        assertEquals(setOf(hex20(0xB), hex20(0xD)), source.lastReservedHashes)
    }

    // ── Core → Platform remainder hold (PR #1683 review) ─────────────────

    /**
     * The External Send source's remainder pick ([DashSdkExternalSendSource.ownPlatformRemainderAddress]'s
     * selection over the fake's rows): picked and held through [ShieldedBalanceServiceImpl.pickAndHoldOwnPlatformRow].
     * [beforeReturn] runs inside the selection lock, after the row is chosen.
     */
    private suspend fun ShieldedBalanceServiceImpl.remainderPick(
        rows: List<FakeSource.Row>,
        excludeHashHex: String,
        reservedHashes: Set<String> = emptySet(),
        beforeReturn: suspend () -> Unit = {}
    ): String? = pickAndHoldOwnPlatformRow(reservedHashes, holdHashHex = { it.hashHex }) { held ->
        unadvertisedOwnRowOrNull(rows, { it.used }, { it.hashHex in held }, { it.index }) {
            it.hashHex != excludeHashHex
        }.also { beforeReturn() }
    }?.address

    /**
     * The PR #1683 review scenario: A is advertised; an Internal Core → Platform transfer holds B
     * and records C as the remainder; the funding fails ambiguously before an outpoint exists,
     * so the record stays; A is paid and Receive shows D. Once a sweep clears the record, Receive
     * must not go back to C, and the next Internal pick must not take D, the row a payer has seen.
     */
    @Test
    fun remainderHeld_afterTheFundingRecordClears_receiveNeverReturnsToIt_nextPickSkipsTheShownRow() = runBlocking {
        val rows = threeRows() + listOf(
            FakeSource.Row("tdash1rowd", 3, hex20(0xD)),
            FakeSource.Row("tdash1rowe", 4, hex20(0xE))
        )
        val store = FundingStore()
        val source = readySource().apply { platformRows = rows }
        val service = service(source, fundingStore = store)
        assertEquals("tdash1rowa", service.platformReceiveAddress())

        assertEquals("tdash1rowb", service.pick())
        assertEquals("tdash1rowc", service.remainderPick(rows, excludeHashHex = hex20(0xB)))
        store.record = fundingRecord(0xB, 0xC)
        rows[0].used = true
        val shownToPayer = service.platformReceiveAddress()
        assertEquals("tdash1rowd", shownToPayer)

        // A sweep clears the record: C stays held for the process, so nothing moves.
        store.record = null
        assertEquals(setOf(hex20(0xB), hex20(0xC)), service.heldSelfPaymentAddressHashes())
        assertEquals(shownToPayer, service.platformReceiveAddress())
        assertEquals("tdash1rowe", service.pick())
    }

    @Test
    fun remainderPick_skipsHeldAndDurablyReservedRows_andFailsClosedOnAnUnreadableStore() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val store = FundingStore(unconfirmed = listOf(fundingRecord(0xC, 0x9)))
        val source = readySource().apply { platformRows = rows }
        val service = service(source, fundingStore = store)
        assertEquals("tdash1rowb", service.pick())
        // B held, C durably reserved: the remainder takes D (the destination is excluded anyway).
        assertEquals("tdash1rowd", service.remainderPick(rows, excludeHashHex = hex20(0xE)))
        assertNull(service.remainderPick(rows, excludeHashHex = hex20(0xE)))

        val failing = service(
            readySource().apply { platformRows = threeRows() },
            fundingStore = FundingStore(readFailure = java.io.IOException("unreadable"))
        )
        try {
            failing.remainderPick(threeRows(), excludeHashHex = hex20(0xE))
            fail("expected the unreadable store to propagate")
        } catch (e: java.io.IOException) {
            // expected: the caller fails closed
        }
        assertTrue(failing.heldSelfPaymentAddressHashes().isEmpty())
    }

    @Test
    fun remainderPickInFlight_concurrentPrimaryPick_neverReturnsTheSameRow() = runBlocking {
        val rows = threeRows() + FakeSource.Row("tdash1rowd", 3, hex20(0xD))
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val remainder = async(Dispatchers.Default) {
            service.remainderPick(rows, excludeHashHex = hex20(0xE)) {
                entered.complete(Unit)
                release.await()
            }
        }
        withTimeout(5_000) { entered.await() }
        // Undispatched: the primary pick runs up to the selection lock before the release, then
        // waits for the remainder's pick-and-hold and takes another row.
        val primary = async(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            service.pick()
        }
        try {
            release.complete(Unit)
            assertEquals("tdash1rowb", withTimeout(5_000) { remainder.await() })
            assertEquals("tdash1rowc", withTimeout(5_000) { primary.await() })
        } finally {
            release.complete(Unit)
        }
        assertEquals(setOf(hex20(0xB), hex20(0xC)), service.heldSelfPaymentAddressHashes())
    }

    // ── Shielded → Platform Max fee retry reuses the held destination (PR #1683 review) ──

    @Test
    fun selfUnshieldScope_feeRetryWithOneEligibleRow_reusesTheHeldDestination_andReachesTheSdk() = runBlocking {
        // A is advertised; B is the only row a self-payment may take.
        val rows = listOf(FakeSource.Row("tdash1rowa", 0, hex20(0xA)), FakeSource.Row("tdash1rowb", 1, hex20(0xB)))
        val source = readySource().apply { platformRows = rows }
        val targets = mutableListOf<String?>()
        source.onUnshieldSuspend = {
            targets += source.lastPlatformTarget
            if (targets.size == 1) throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("pool fee short")
        }
        val service = service(source)
        val (first, retry) = service.withSelfUnshieldDestination(walletIdHex) { unshield ->
            unshield(Dash.COIN) to unshield(Dash(Dash.COIN.duffs - 1))
        }
        assertTrue(first is SdkWriteResult.NotBroadcast)
        assertTrue(retry is SdkWriteResult.Broadcast)
        assertEquals(listOf<String?>("tdash1rowb", "tdash1rowb"), targets)
        assertEquals(2, source.broadcastCalls)
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
        assertEquals("tdash1rowa", service.platformReceiveAddress())
    }

    @Test
    fun selfUnshieldScope_unpinned_feeRetryReusesTheHeldDestination() = runBlocking {
        // The invite overage's unpinned scope (null: whichever wallet is bound).
        val rows = listOf(FakeSource.Row("tdash1rowa", 0, hex20(0xA)), FakeSource.Row("tdash1rowb", 1, hex20(0xB)))
        val source = readySource().apply { platformRows = rows }
        val targets = mutableListOf<String?>()
        source.onUnshieldSuspend = {
            targets += source.lastPlatformTarget
            if (targets.size == 1) throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("pool fee short")
        }
        val service = service(source)
        val retry = service.withSelfUnshieldDestination(null) { unshield ->
            assertTrue(unshield(Dash.COIN) is SdkWriteResult.NotBroadcast)
            unshield(Dash(Dash.COIN.duffs - 1))
        }
        assertTrue(retry is SdkWriteResult.Broadcast)
        assertEquals(listOf<String?>("tdash1rowb", "tdash1rowb"), targets)
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
    }

    @Test
    fun selfUnshieldScope_afterABroadcast_refusesAnotherCall_andItsPinnedWalletIsEnforced() = runBlocking {
        val rows = threeRows()
        val source = readySource().apply { platformRows = rows }
        val service = service(source)
        val (first, second) = service.withSelfUnshieldDestination(walletIdHex) { unshield ->
            unshield(Dash.COIN) to unshield(Dash.COIN)
        }
        assertTrue(first is SdkWriteResult.Broadcast)
        assertTrue(second is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.broadcastCalls)

        // Another wallet bound: refused before anything is picked or submitted.
        val other = service.withSelfUnshieldDestination("cd".repeat(32)) { unshield -> unshield(Dash.COIN) }
        assertTrue(other is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.broadcastCalls)
        assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
    }

    @Test
    fun withdraw_emptyAddress_isNotBroadcast_withoutSourceCalls() = runBlocking {
        val source = readySource()
        val result = service(source).withdrawToCore("   ", Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.interactions())
    }

    @Test
    fun withdraw_success_paysTheSdkDefaultCoreFeeRate() = runBlocking {
        val source = readySource()
        val result = service(source).withdrawToCore(" yWithdrawTarget ", Dash(3))

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals("yWithdrawTarget", source.lastCoreAddress)
        assertEquals(3_000L, source.lastAmountCredits)
        // WithdrawalFees.defaultCoreFeePerByte (platform#6571), the rate the Core-fee figures use.
        assertEquals(SDK_WITHDRAWAL_CORE_FEE_PER_BYTE, source.lastCoreFeePerByte)
        assertEquals(WithdrawalCoreFeeRate.duffsPerByte(), source.lastCoreFeePerByte)
    }

    @Test
    fun withdraw_whenTheSdkRateIsUnreadable_isNotBroadcast_withoutSourceCalls() = runBlocking {
        val source = readySource()
        // A JVM test cannot load the native library: the SDK read fails, as on a broken install.
        WithdrawalCoreFeeRate.clearForTests()
        val result = try {
            service(source).withdrawToCore("yWithdrawTarget", Dash(3))
        } finally {
            useSdkWithdrawalCoreFeeRate()
        }

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertNull(source.lastCoreFeePerByte)
        assertEquals(0, source.interactions())
    }

    // ── Writes: broadcast-failure classification ──────────────────────────

    @Test
    fun spendUnconfirmed_isAmbiguous_neverRetried() = runBlocking {
        val source = readySource().apply {
            onTransfer = { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unconfirmed") }
        }
        val cfg = config(true)
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        val result = service.transferShielded(recipientAddress, Dash.COIN, null)

        assertTrue(result is SdkWriteResult.Ambiguous)
        assertEquals(1, source.broadcastCalls)
        // The spend MAY have landed while its reserved notes still count as
        // unspent: reconcile like a broadcast spend, durably.
        assertTrue(service.shieldedSpendReconciling.value)
        coVerify(exactly = 1) { cfg.markShieldedSpendReconcilePending(any()) }
    }

    /**
     * Cancelled once the SDK spend call started (thepastaclaw, c99eefff0): it
     * may have broadcast, so the reconciliation is recorded durably before the
     * cancellation propagates — a restart must not trust the pre-spend cache.
     */
    @Test
    fun aSpendCancelledMidCall_isReconciledDurably() = runBlocking {
        val source = readySource().apply {
            onTransfer = { throw CancellationException("cancelled mid-proof") }
        }
        val cfg = config(true)
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        try {
            service.transferShielded(recipientAddress, Dash.COIN, null)
            fail("the cancellation must propagate")
        } catch (expected: CancellationException) {
            // propagated
        }

        assertTrue(service.shieldedSpendReconciling.value)
        coVerify(exactly = 1) { cfg.markShieldedSpendReconcilePending(any()) }
    }

    @Test
    fun definitiveNotBroadcast_staysReconcilingUntilSettled() = runBlocking {
        val source = readySource().apply {
            onShield = { throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("relay rejected") }
        }
        val cfg = config(true)
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        assertTrue(service.shieldFromCredits(Dash.COIN) is SdkWriteResult.NotBroadcast)
        // The reconciliation was recorded before the call (thepastaclaw,
        // 7ae06b9e7); a rejected spend just settles on the next stable passes.
        assertTrue(service.shieldedSpendReconciling.value)
        coVerify(exactly = 1) { cfg.markShieldedSpendReconcilePending(any()) }
    }

    @Test
    fun definitiveNonExecutionCodes_areNotBroadcast() = runBlocking {
        val outcomes = listOf<() -> Unit>(
            { throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("relay rejected") },
            { throw DashSdkError.PlatformWallet.ShieldedNoRecordedAnchor("tree mid-block") },
            { throw DashSdkError.InvalidParameter("bad amount") }
        )
        for (outcome in outcomes) {
            val source = readySource().apply { onShield = outcome }
            val result = service(source).shieldFromCredits(Dash.COIN)
            assertTrue(result is SdkWriteResult.NotBroadcast)
            assertEquals(1, source.broadcastCalls)
        }
    }

    @Test
    fun unprovableFailures_areAmbiguous() = runBlocking {
        val outcomes = listOf<() -> Unit>(
            { throw DashSdkError.NetworkError("conn dropped mid-submit") },
            { throw DashSdkError.Timeout("dapi timeout") },
            { throw RuntimeException("JNI blew up") }
        )
        for (outcome in outcomes) {
            val source = readySource().apply { onWithdraw = outcome }
            val result = service(source).withdrawToCore("yTarget", Dash.COIN)
            assertTrue(result is SdkWriteResult.Ambiguous)
            assertEquals(1, source.broadcastCalls)
        }
    }

    @Test
    fun everyOutcome_makesAtMostOneBroadcastAttempt() = runBlocking {
        val outcomes = listOf<() -> Unit>(
            { },
            { throw DashSdkError.InvalidParameter("x") },
            { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("x") },
            { throw RuntimeException("x") }
        )
        for (outcome in outcomes) {
            val source = readySource().apply { onShield = outcome }
            service(source).shieldFromCredits(Dash.COIN)
            assertEquals(1, source.broadcastCalls)
        }
    }

    // ── Third-party shields: Platform (Type 15) / identity (Type 21) → recipient ──

    private val identity32 = ByteArray(32) { 4 }

    private suspend fun ShieldedBalanceServiceImpl.shieldTo(
        fromIdentity: Boolean,
        address: String = recipientAddress,
        amount: Dash = Dash(250),
        expectedWallet: String = walletIdHex,
        identityId: ByteArray = identity32
    ): SdkWriteResult<Unit> = if (fromIdentity) {
        shieldFromIdentityToAddress(identityId, address, amount, expectedWallet)
    } else {
        shieldFromCreditsToAddress(address, amount, expectedWallet)
    }

    @Test
    fun shieldToRecipient_mapsRecipientAmountAndIdentity() = runBlocking {
        for (fromIdentity in listOf(false, true)) {
            val source = readySource()
            val result = service(source).shieldTo(fromIdentity)

            assertTrue(result is SdkWriteResult.Broadcast)
            assertEquals(listOf(if (fromIdentity) "identity" else "platform"), source.shieldToCalls)
            assertArrayEquals(recipientRaw43, source.lastRecipientRaw43)
            assertEquals(250_000L, source.lastAmountCredits)
            if (fromIdentity) assertArrayEquals(identity32, source.lastIdentityId)
        }
    }

    @Test
    fun shieldToRecipient_preflightRefusals_areNotBroadcast_withNoBroadcastAttempt() = runBlocking {
        val mainnetAddress = encodeOrchardAddress(recipientRaw43, "dash")!!
        for (fromIdentity in listOf(false, true)) {
            val source = readySource()
            val service = service(source)
            for (bad in listOf("not-an-address", mainnetAddress)) {
                assertTrue(service.shieldTo(fromIdentity, address = bad) is SdkWriteResult.NotBroadcast)
            }
            assertTrue(service.shieldTo(fromIdentity, amount = Dash.ZERO) is SdkWriteResult.NotBroadcast)
            // The runtime is bound to another wallet than the one the user confirmed with.
            assertTrue(service.shieldTo(fromIdentity, expectedWallet = "cd".repeat(32)) is SdkWriteResult.NotBroadcast)
            assertEquals(0, source.broadcastCalls)
        }
        val source = readySource()
        assertTrue(service(source).shieldTo(true, identityId = ByteArray(31)) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun shieldToRecipient_sdkOutcomes_ownRecipientAndDebitPendingAreNotBroadcast_unconfirmedIsAmbiguous() = runBlocking {
        val cases = listOf<Pair<() -> Unit, Boolean>>(
            // rs-platform-wallet resolve_shield_recipient, before anything is built.
            {
                throw DashSdkError.PlatformWallet.WalletOperation(
                    "shielded shield failed: Shielded build error: recipient belongs to this shielded " +
                        "account; use the self-shield entry point (no recipient) instead"
                )
            } to true,
            { throw DashSdkError.PlatformWallet.ShieldedIdentityDebitPending("earlier debit unresolved") } to true,
            { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("broadcast accepted") } to false,
            { throw DashSdkError.NetworkError("conn dropped mid-submit") } to false
        )
        for (fromIdentity in listOf(false, true)) {
            for ((outcome, notBroadcast) in cases) {
                val source = readySource().apply { onShield = outcome }
                val result = service(source).shieldTo(fromIdentity)
                if (notBroadcast) {
                    assertTrue(result is SdkWriteResult.NotBroadcast)
                } else {
                    assertTrue(result is SdkWriteResult.Ambiguous)
                }
                // One attempt, never retried.
                assertEquals(1, source.broadcastCalls)
            }
        }
    }

    // ── Identity (Type 21) self-shield: no recipient ──

    @Test
    fun shieldFromIdentity_selfShieldsFromTheIdentity_pinned_noRecipient() = runBlocking {
        val source = readySource()
        val result = service(source).shieldFromIdentity(identity32, Dash(250), walletIdHex.uppercase())

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(listOf("identity-self"), source.shieldToCalls)
        assertArrayEquals(identity32, source.lastIdentityId)
        assertArrayEquals(walletIdFromHex(walletIdHex), source.lastWalletId)
        assertEquals(250_000L, source.lastAmountCredits)
        // Never the to-recipient entry point: no recipient was passed anywhere.
        assertNull(source.lastRecipientRaw43)
    }

    @Test
    fun shieldFromIdentity_preflightRefusals_areNotBroadcast_withNoBroadcastAttempt() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.shieldFromIdentity(identity32, Dash.ZERO, walletIdHex) is SdkWriteResult.NotBroadcast)
        assertTrue(service.shieldFromIdentity(ByteArray(31), Dash(250), walletIdHex) is SdkWriteResult.NotBroadcast)
        // The runtime is bound to another wallet than the one the user confirmed with.
        assertTrue(service.shieldFromIdentity(identity32, Dash(250), "cd".repeat(32)) is SdkWriteResult.NotBroadcast)
        assertTrue(
            service(FakeSource(hasSupport = true, boundWalletId = { null }))
                .shieldFromIdentity(identity32, Dash(250), walletIdHex) is SdkWriteResult.NotBroadcast
        )
        assertTrue(
            service(source, enabled = false).shieldFromIdentity(identity32, Dash(250), walletIdHex)
                is SdkWriteResult.NotBroadcast
        )
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun shieldFromIdentity_sdkOutcomes_debitPendingIsNotBroadcast_unconfirmedIsAmbiguous() = runBlocking {
        val cases = listOf<Pair<() -> Unit, Boolean>>(
            { throw DashSdkError.PlatformWallet.ShieldedIdentityDebitPending("earlier debit unresolved") } to true,
            { throw DashSdkError.PlatformWallet.ShieldedBroadcastFailed("relay rejected") } to true,
            { throw DashSdkError.InvalidParameter("bad amount") } to true,
            { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("broadcast accepted") } to false,
            { throw DashSdkError.NetworkError("conn dropped mid-submit") } to false,
            { throw RuntimeException("JNI blew up") } to false
        )
        for ((outcome, notBroadcast) in cases) {
            val source = readySource().apply { onShield = outcome }
            val result = service(source).shieldFromIdentity(identity32, Dash(250), walletIdHex)
            if (notBroadcast) {
                assertTrue(result is SdkWriteResult.NotBroadcast)
            } else {
                assertTrue(result is SdkWriteResult.Ambiguous)
            }
            // One attempt, never retried.
            assertEquals(1, source.broadcastCalls)
        }
        // The debit-pending refusal keeps the reason the send screens map to "still confirming".
        val pending = readySource().apply {
            onShield = { throw DashSdkError.PlatformWallet.ShieldedIdentityDebitPending("earlier debit unresolved") }
        }
        val result = service(pending).shieldFromIdentity(identity32, Dash(250), walletIdHex)
        assertEquals(REASON_SHIELDED_IDENTITY_DEBIT_PENDING, (result as SdkWriteResult.NotBroadcast).reason)
    }

    // ── Pure mapping: sync status ─────────────────────────────────────────

    @Test
    fun syncStatus_mapping_decisionTable() {
        // Not ready dominates regardless of the other inputs.
        assertEquals(
            ShieldedSyncStatus.NOT_READY,
            mapShieldedSyncStatus(ready = false, firstPassCompleted = false, passInFlight = false)
        )
        assertEquals(
            ShieldedSyncStatus.NOT_READY,
            mapShieldedSyncStatus(ready = false, firstPassCompleted = true, passInFlight = true)
        )
        // Ready but the first pass has not finished → SYNCING, so the
        // placeholder zero is never shown as a real balance.
        assertEquals(
            ShieldedSyncStatus.SYNCING,
            mapShieldedSyncStatus(ready = true, firstPassCompleted = false, passInFlight = false)
        )
        assertEquals(
            ShieldedSyncStatus.SYNCING,
            mapShieldedSyncStatus(ready = true, firstPassCompleted = false, passInFlight = true)
        )
        // A ROUTINE pass in flight after the first completed does NOT demote
        // READY: the persisted note store stays trustworthy through it, and
        // the old SYNCING arm made every 60s background pass flicker every
        // READY-gated surface (the username button, live on the S21).
        assertEquals(
            ShieldedSyncStatus.READY,
            mapShieldedSyncStatus(ready = true, firstPassCompleted = true, passInFlight = true)
        )
        // Ready, first pass done, nothing in flight → the balance is trustworthy.
        assertEquals(
            ShieldedSyncStatus.READY,
            mapShieldedSyncStatus(ready = true, firstPassCompleted = true, passInFlight = false)
        )
    }

    // ── Last-known balance cache + staleness signal ───────────────────────

    @Test
    fun lastKnownShieldedBalance_readsPersistedDuffs_orNullWhenUnset() = runBlocking {
        assertNull(service(readySource(), lastBalanceDuffs = null).lastKnownShieldedBalance())
        assertEquals(
            Dash(150_000_000L),
            service(readySource(), lastBalanceDuffs = 150_000_000L).lastKnownShieldedBalance()
        )
    }

    @Test
    fun lastKnownShieldedBalance_configReadFailure_isNull() = runBlocking {
        val cfg: DashPayConfig = mockk {
            coEvery { getLastShieldedBalanceDuffs() } throws IllegalStateException("datastore down")
        }
        val service = ShieldedBalanceServiceImpl(
            source = readySource(),
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        assertNull(service.lastKnownShieldedBalance())
    }

    @Test
    fun spendReconciling_startsFalse_andIsSetByASuccessfulSpend() = runBlocking {
        val source = readySource()
        val service = service(source)

        assertFalse(service.shieldedSpendReconciling.value)
        assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
        // A successful local spend marks the last-known balance stale so the
        // card shows "Syncing…" rather than the now-stale amount until the
        // next completed pass (the poller, which runs only with a sweep scope).
        assertTrue(service.shieldedSpendReconciling.value)
    }

    @Test
    fun successfulSpend_durablyInvalidatesTheLastKnownBalance() = runBlocking {
        // spend → runtime stop / process restart: the in-memory stale flag is
        // gone, so the persisted pre-spend balance must already be cleared —
        // a new process then reads no cache (unknown) until a settled READY
        // balance is persisted again.
        val cfg = config(true, lastBalanceDuffs = 1_000_000_000L)
        val source = readySource()
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        val before = System.currentTimeMillis()
        var calledAt = 0L
        source.onTransfer = { calledAt = System.currentTimeMillis() }
        assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
        // the since was taken before the SDK spend call (less the skew allowance)
        val skew = ShieldedBalanceServiceImpl.SPEND_WINDOW_SKEW_MS
        coVerify(exactly = 1) { cfg.markShieldedSpendReconcilePending(match { it in (before - skew)..(calledAt - skew) }) }
    }

    /**
     * spend → restart → first READY: the persisted reconcile marker restores
     * the settlement guard before READY is published, so the first READY pass
     * is neither trusted (stale stays set) nor persisted as the last-known
     * balance — the settlement still needs two stable completed passes.
     */
    @Test
    fun afterRestart_aPendingReconcile_keepsTheFirstReadyStale_andUnpersisted() = runBlocking {
        val cfg = config(true)
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } returns 0L
        coEvery { cfg.setLastShieldedBalanceDuffsUnlessReconciling(any()) } returns true
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            // a fresh service = a new process: the in-memory flag starts false
            val source = readySource()
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertFalse(service.shieldedSpendReconciling.value)
            assertTrue(service.ensureShieldedReady())
            // READY needs a successful pass after bring-up
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            source.passResults.emit(passOk())

            withTimeout(10_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(50)
            }
            assertTrue("first READY after restart is still reconciling", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.setLastShieldedBalanceDuffsUnlessReconciling(any()) }
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * thepastaclaw (182b454a0): READY means the note store covers the ledger,
     * so only a SUCCESSFUL pass after bring-up latches it — not a failed pass,
     * and not the in-flight flag simply staying idle (a failed pass or an
     * unreadable flag look the same). Until then the status stays SYNCING and
     * the placeholder zero is never presented as a balance.
     */
    @Test
    fun ready_requiresASuccessfulPass_notJustIdlePolls() = runBlocking {
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = scopedService(source, config(true), sweepScope)
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            source.passResults.emit(passFailed())
            // well past the old idle-poll fallback
            delay(ShieldedBalanceServiceImpl.SYNC_STATUS_POLL_INTERVAL_MS * 10)
            assertEquals(ShieldedSyncStatus.SYNCING, service.shieldedSyncStatus.value)

            source.passResults.emit(passOk())
            withTimeout(5_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(20)
            }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * thepastaclaw (a6eb7c793): a stopped session's collector that already read
     * the store — and finishes after the runtime was stopped and brought up
     * again — must not mark the NEW session's ledger as covered. The new
     * session stays SYNCING until a pass of its own is reflected.
     */
    @Test
    fun anOldSessionsPass_cannotMakeANewSessionReady() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var pauseNext = false
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = config(true),
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                afterCoverageRead = {
                    if (pauseNext) {
                        pauseNext = false
                        paused.complete(Unit)
                        // the synchronous tail after the read: cancellation can't stop it
                        withContext(NonCancellable) { release.await() }
                    }
                },
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            pauseNext = true
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) { paused.await() }

            withTimeout(5_000) { service.stop() }
            assertTrue(service.ensureShieldedReady())
            release.complete(Unit)
            delay(ShieldedBalanceServiceImpl.SYNC_STATUS_POLL_INTERVAL_MS * 5)
            assertEquals(
                "the old session's pass is not the new session's coverage",
                ShieldedSyncStatus.SYNCING,
                service.shieldedSyncStatus.value
            )

            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(20)
            }
        } finally {
            release.complete(Unit)
            sweepScope.cancel()
        }
    }

    /**
     * thepastaclaw (dc96a3c6d): a successful pass alone is not coverage — the
     * SDK's note persistence can fail or lag, leaving the displayed store at
     * the placeholder zero. READY waits until the store matches a successful
     * pass's balance.
     */
    @Test
    fun ready_requiresTheStoreToReflectASuccessfulPass() = runBlocking {
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = scopedService(source, config(true), sweepScope)
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            // a funded wallet's pass succeeded, but its notes never reached the store
            source.passResults.emit(passOk(preSpendCredits))
            delay(ShieldedBalanceServiceImpl.SYNC_STATUS_POLL_INTERVAL_MS * 5)
            assertEquals(ShieldedSyncStatus.SYNCING, service.shieldedSyncStatus.value)

            source.notesFlow.value = listOf(inputNote, keptNote)
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(20)
            }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * A pass reports the wallet's own balance (account 0), while the store also holds the notes
     * of the identity's account. The two must still match: the runtime reaches READY and a
     * stable pass settles a pending spend reconciliation.
     */
    @Test
    fun aPassWithoutTheIdentityAccountsNotes_reachesReady_andSettlesTheReconciliation() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(
            inputNote,
            keptNote,
            note(value = 70_000_000_000L, nullifierSeed = 9, accountIndex = IDENTITY_ACCOUNT)
        )
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            assertEquals(ShieldedSyncStatus.SYNCING, service.shieldedSyncStatus.value)

            settleWith(service, source, preSpendCredits)
            coVerify(exactly = 1) { cfg.clearShieldedSpendReconcilePending() }
            withTimeout(5_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(20)
            }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Settlement of an earlier reconciliation pauses while clearing its durable
     * marker; a new spend arrives in that window. The older settlement must not
     * clear the newer spend's flag or marker: after both finish the newer
     * reconciliation is still pending, and its marker was written AFTER the
     * older clear.
     */
    @Test
    fun anOlderSettlement_doesNotClearANewerSpendsReconciliation() = runBlocking {
        val cfg = config(true)
        // the earlier reconciliation (restored at bring-up, as after a restart)
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } returns 0L
        coEvery { cfg.setLastShieldedBalanceDuffsUnlessReconciling(any()) } returns true
        val clearEntered = CompletableDeferred<Unit>()
        val clearGate = CompletableDeferred<Unit>()
        coEvery { cfg.clearShieldedSpendReconcilePending() } coAnswers {
            clearEntered.complete(Unit)
            clearGate.await()
        }
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (!service.shieldedSpendReconciling.value) delay(20) }

            // Two successful completed passes with an unchanged balance: the
            // older settlement reaches its marker clear and pauses there.
            val pollMs = ShieldedBalanceServiceImpl.SYNC_STATUS_POLL_INTERVAL_MS
            withTimeout(10_000) {
                while (!clearEntered.isCompleted) {
                    source.passResults.emit(passOk())
                    delay(50)
                }
            }

            // A newer spend lands while the older settlement is paused.
            val spend = async(Dispatchers.Default) {
                service.transferShielded(recipientAddress, Dash.COIN, null)
            }
            delay(pollMs)
            clearGate.complete(Unit)
            assertTrue(withTimeout(5_000) { spend.await() } is SdkWriteResult.Broadcast)

            assertTrue("the newer spend is still reconciling", service.shieldedSpendReconciling.value)
            coVerifyOrder {
                cfg.clearShieldedSpendReconcilePending()
                cfg.markShieldedSpendReconcilePending(any())
            }
        } finally {
            source.syncing = false
            sweepScope.cancel()
        }
    }

    private fun boundWalletId(): ByteArray = checkNotNull(walletIdFromHex(walletIdHex))

    /**
     * Pre-review round 4: an internal readiness caller (here the pending-shield
     * resume) that detects the wallet switch first brings up the new runtime;
     * it must get the status poller too, or the status stays NOT_READY after
     * successful passes until a screen asks for readiness.
     */
    @Test
    fun internalReadiness_afterAWalletSwitch_startsTheStatusPoller() = runBlocking {
        var bound = walletIdHex
        val source = FakeSource(hasSupport = true, boundWalletId = { bound })
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = scopedService(source, config(true), sweepScope)
            assertTrue(service.ensureShieldedReady())

            bound = "cd".repeat(32)
            service.resumePendingWalletShields()
            assertEquals("re-bound on the new wallet", 2, source.bindCalls)

            // passResults does not replay, and subscriptionCount may still
            // count the old session's cancelled collector: re-emit the pass
            // until the replacement collector has seen it.
            val pass = passOk(walletId = ByteArray(32) { 0xcd.toByte() })
            withTimeout(10_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) {
                    source.passResults.emit(pass)
                    delay(20)
                }
            }
        } finally {
            sweepScope.cancel()
        }
    }

    private fun passOk(credits: Long = 0L, walletId: ByteArray = boundWalletId(), newlySpent: Int = 0) =
        ShieldedPassResult(walletId, ShieldedPassResult.Outcome.SUCCEEDED, credits, newlySpent)

    private fun passFailed() =
        ShieldedPassResult(boundWalletId(), ShieldedPassResult.Outcome.FAILED, 0L, 0)

    private fun passSkipped(credits: Long = 0L) =
        ShieldedPassResult(boundWalletId(), ShieldedPassResult.Outcome.SKIPPED, credits, 0)

    /**
     * A scoped service with a restored pending reconciliation (stale = true),
     * returned once its settlement collector is subscribed to the pass results.
     * [sinceMs] is the restored since (0 = every activity row counts).
     */
    private suspend fun reconcilingService(
        source: FakeSource,
        cfg: DashPayConfig,
        sweepScope: CoroutineScope,
        sinceMs: Long = 0L,
        clock: () -> Long = System::currentTimeMillis
    ): ShieldedBalanceServiceImpl {
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } returns sinceMs
        val service = scopedService(source, cfg, sweepScope, clock)
        assertTrue(service.ensureShieldedReady())
        withTimeout(5_000) {
            while (!service.shieldedSpendReconciling.value || source.passResults.subscriptionCount.value == 0) {
                delay(10)
            }
        }
        return service
    }

    private fun scopedService(
        source: FakeSource,
        cfg: DashPayConfig,
        sweepScope: CoroutineScope,
        clock: () -> Long = System::currentTimeMillis,
        progress: () -> ShadowSyncProgress = { ShadowSyncProgress.IDLE }
    ) = ShieldedBalanceServiceImpl(
        source = source,
        dashPayConfig = cfg,
        shieldedDbPath = { dbPath },
        displayHrp = { hrp },
        l1Progress = progress,
        l1ProgressFlow = { flowOf(progress()) },
        sweepScope = sweepScope,
        clock = clock,
        fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
    )

    /** A ready, scoped service whose settlement collector is subscribed; not reconciling yet. */
    private suspend fun subscribedService(
        source: FakeSource,
        cfg: DashPayConfig,
        sweepScope: CoroutineScope
    ): ShieldedBalanceServiceImpl {
        val service = scopedService(source, cfg, sweepScope)
        assertTrue(service.ensureShieldedReady())
        withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
        assertFalse(service.shieldedSpendReconciling.value)
        return service
    }

    /** A whole external spend: recorded before the (here absent) SDK call, then ended. */
    private suspend fun ShieldedBalanceServiceImpl.externalSpend() {
        val start = beginExternalShieldedSpend() ?: error("the spend could not be recorded")
        endExternalShieldedSpend(start)
    }

    /** Emit [results] one by one, letting the collector process each, then give it time to settle. */
    private suspend fun emitPasses(source: FakeSource, vararg results: ShieldedPassResult) {
        for (result in results) {
            source.passResults.emit(result)
            delay(30)
        }
        delay(200)
    }

    /** Emit two equal successful results and wait for the reconciliation to settle. */
    private suspend fun settleWith(service: ShieldedBalanceServiceImpl, source: FakeSource, credits: Long) {
        source.passResults.emit(passOk(credits))
        delay(30)
        source.passResults.emit(passOk(credits))
        withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
    }

    // Pool fixture: two notes before the spend; the spend consumes [inputNote]
    // and returns [changeNote]; [recipientCmx] is its send to another wallet.
    private val inputNote = note(value = 600_000_000_000L, nullifierSeed = 1)
    private val keptNote = note(value = 400_000_000_000L, nullifierSeed = 2)
    private val changeNote = note(value = 150_000_000_000L, nullifierSeed = 3)
    private val recipientCmx = ByteArray(32) { 0x55 }
    private val preSpendCredits = inputNote.value + keptNote.value

    /** The spend's row as the SDK records it before broadcast: inputs + visible outputs. */
    private fun spendRow(status: Int, createdAtMs: Long = System.currentTimeMillis(), withChange: Boolean = true) =
        activity(
            entryId = 1, direction = 1, status = status,
            createdAtMs = createdAtMs,
            spentNullifiers = inputNote.nullifier,
            noteCmxs = if (withChange) recipientCmx + changeNote.cmx else recipientCmx
        )

    /** What a scan pass stores once it has processed the spend's block. */
    private fun FakeSource.scanTheSpendsOutputs(withChange: Boolean = true) {
        if (withChange) notesFlow.value = notesFlow.value + changeNote
        outgoingFlow.value = outgoingFlow.value + outgoing(recipientCmx)
    }

    /** The spend's inputs marked spent in Room (the SDK's finalize, or a later scan). */
    private fun FakeSource.markInputSpent() {
        notesFlow.value = notesFlow.value.filterNot { it.nullifier.contentEquals(inputNote.nullifier) }
        spentNotesFlow.value = spentNotesFlow.value + inputNote.copy(isSpent = true)
    }

    /**
     * Regression (thepastaclaw review 2026-10-18): results from passes that ran
     * BEFORE a spend can still be buffered when it is marked (no pass id; the
     * SDK buffers 256 events). While the store still shows the spend's input
     * note unspent, two such results equal the store — and used to settle. The
     * spend's activity row (written by the SDK during the spend call) keeps the
     * gate closed until its nullifier is spent in the store; from then on the
     * store excludes the input, so the same stale results can never match it.
     */
    private suspend fun assertBufferedPreSpendResultsCannotSettle(rowStatus: Int) {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        // The SDK writes the row during the spend call; the best-effort isSpent
        // write has not landed yet.
        source.onTransfer = { source.activityFlow.value = listOf(spendRow(rowStatus)) }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
            assertTrue(service.shieldedSpendReconciling.value)

            // Two identical pre-spend results, equal to the store, consumed only now.
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits))
            assertTrue("pre-spend results must not settle", service.shieldedSpendReconciling.value)

            // The input is spent in the store: the same stale results still
            // count it, so they can never equal the store again.
            source.markInputSpent()
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits))
            assertTrue("stale results must not match the post-spend store", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            // A scan stores the outputs; post-spend passes match the store.
            source.scanTheSpendsOutputs()
            settleWith(service, source, keptNote.value + changeNote.value)
            coVerify(exactly = 1) { cfg.clearShieldedSpendReconcilePending() }
        } finally {
            sweepScope.cancel()
        }
    }

    @Test
    fun bufferedPreSpendResults_cannotSettle_whileTheConfirmedSpendsInputIsUnspent() = runBlocking {
        assertBufferedPreSpendResultsCannotSettle(rowStatus = 1)
    }

    @Test
    fun bufferedPreSpendResults_cannotSettle_whileThePendingSpendsInputIsUnspent() = runBlocking {
        assertBufferedPreSpendResultsCannotSettle(rowStatus = 0)
    }

    /**
     * Regression (review 2026-10-19): a pass that finishes DURING the ~30 s
     * proof reports a balance that excludes the reserved inputs (B0 − inputs).
     * After the spend marks its inputs spent, the store reads that same value
     * until a scan finds the change — so two such buffered results would match
     * the store and settle without the change. The gate waits for the spend's
     * output cmxs to be stored.
     */
    @Test
    fun midProofResults_excludingTheReservedInputs_cannotSettleBeforeTheChangeIsStored() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        // SDK success path: row Confirmed and the input marked spent before the call returns.
        source.onTransfer = {
            source.activityFlow.value = listOf(spendRow(status = 1))
            source.markInputSpent()
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)

            val reservationExcluded = preSpendCredits - inputNote.value
            assertEquals("the fixture's store reads B0 − inputs", reservationExcluded, keptNote.value)
            emitPasses(source, passOk(reservationExcluded), passOk(reservationExcluded), passOk(reservationExcluded))
            assertTrue("must not settle without the change note", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            source.scanTheSpendsOutputs()
            // The same buffered value no longer equals the store.
            emitPasses(source, passOk(reservationExcluded), passOk(reservationExcluded))
            assertTrue(service.shieldedSpendReconciling.value)
            settleWith(service, source, keptNote.value + changeNote.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * An exact-amount transfer has NO change output (the SDK's single-transfer
     * builder omits a zero change), so its only visible cmx is the recipient's,
     * which the scan stores as an outgoing note. B0 − inputs is then the final
     * balance; the gate opens once the scan has processed the spend.
     */
    @Test
    fun anExactAmountTransfer_settlesOnceItsSendIsScanned() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        source.onTransfer = {
            source.activityFlow.value = listOf(spendRow(status = 1, withChange = false))
            source.markInputSpent()
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
            emitPasses(source, passOk(keptNote.value), passOk(keptNote.value))
            assertTrue("the send is not scanned yet", service.shieldedSpendReconciling.value)

            source.scanTheSpendsOutputs(withChange = false)
            settleWith(service, source, keptNote.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * A spend that consumes no notes (Type-15 shield from a platform address):
     * no nullifiers, but its row names the new note's cmx, so pre-shield
     * results can't settle at the pre-shield amount before the note is stored.
     */
    @Test
    fun aNoteLessShield_cannotSettleAtThePreShieldAmount() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(keptNote)
        val newNote = note(value = 200_000_000_000L, nullifierSeed = 7)
        source.onShield = {
            source.activityFlow.value = listOf(
                activity(
                    entryId = 2, direction = 0, status = 1,
                    createdAtMs = System.currentTimeMillis(),
                    noteCmxs = newNote.cmx
                )
            )
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.shieldFromCredits(Dash.COIN) is SdkWriteResult.Broadcast)
            emitPasses(source, passOk(keptNote.value), passOk(keptNote.value), passOk(keptNote.value))
            assertTrue("the new note is not stored yet", service.shieldedSpendReconciling.value)

            source.notesFlow.value = listOf(keptNote, newNote)
            settleWith(service, source, keptNote.value + newNote.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * An ambiguous spend (row Pending, input still unspent) keeps the balance
     * stale however many stable passes arrive; once the SDK resolves the row as
     * Failed, the unspent input is legitimately back and settlement proceeds.
     */
    @Test
    fun anAmbiguousSpend_staysStaleUntilItsRowResolves() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val row = spendRow(status = 0)
        source.onTransfer = {
            source.activityFlow.value = listOf(row)
            throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unconfirmed")
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Ambiguous)
            assertTrue(service.shieldedSpendReconciling.value)

            emitPasses(source, *Array(6) { passOk(preSpendCredits) })
            assertTrue("an unresolved spend must keep the balance stale", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            source.activityFlow.value = listOf(row.copy(status = 2))
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Fail closed (thepastaclaw, c99eefff0): a row's age never releases it. A
     * Pending row whose inputs are still unspent blocks however old it is, and
     * stops blocking only once the SDK resolves it from protocol evidence —
     * here, Failed after its recorded anchor was pruned.
     */
    @Test
    fun anUnresolvedPendingRow_blocksWhateverItsAge_untilTheSdkFailsIt() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val start = 1_800_000_000_000L
        val now = java.util.concurrent.atomic.AtomicLong(start)
        source.notesFlow.value = listOf(inputNote, keptNote)
        source.activityFlow.value = listOf(spendRow(status = 0, createdAtMs = start))
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope, sinceMs = start - 1_000L, clock = { now.get() })
            now.set(start + 365L * 24 * 60 * 60 * 1000)
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits), passOk(preSpendCredits))
            assertTrue("an unresolved row blocks at any age", service.shieldedSpendReconciling.value)

            // Unknown (an abandoned identity debit that may still execute) blocks too
            source.activityFlow.value = listOf(spendRow(status = 3, createdAtMs = start))
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits))
            assertTrue("an Unknown row blocks", service.shieldedSpendReconciling.value)

            source.activityFlow.value = listOf(spendRow(status = 2, createdAtMs = start))
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /** A row older than the spend (a long-stuck Pending op) does not block its settlement. */
    @Test
    fun activityRowsOlderThanTheSpend_areIgnored() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val stuck = activity(
            entryId = 9, direction = 1, status = 0,
            createdAtMs = System.currentTimeMillis() - 3_600_000L,
            spentNullifiers = keptNote.nullifier,
            noteCmxs = ByteArray(32) { 0x66 }
        )
        source.activityFlow.value = listOf(stuck)
        source.onTransfer = {
            // SDK success path: the row is Confirmed and the input marked spent.
            source.activityFlow.value = listOf(stuck, spendRow(status = 1))
            source.markInputSpent()
        }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
            source.scanTheSpendsOutputs()
            settleWith(service, source, keptNote.value + changeNote.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * spend → restart: the restored since still selects the spend's row (and
     * only rows from then on), so an unresolved spend from before the restart
     * keeps the balance stale.
     */
    @Test
    fun afterRestart_theRestoredSince_stillGatesSettlement() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val now = System.currentTimeMillis()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val pendingSpend = spendRow(status = 0, createdAtMs = now - 300_000L)
        val olderStuck = activity(
            entryId = 9, direction = 1, status = 0,
            createdAtMs = now - 3_600_000L,
            spentNullifiers = keptNote.nullifier
        )
        source.activityFlow.value = listOf(olderStuck, pendingSpend)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope, sinceMs = now - 600_000L)
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits), passOk(preSpendCredits))
            assertTrue("the restored spend is unresolved", service.shieldedSpendReconciling.value)

            source.activityFlow.value = listOf(olderStuck, pendingSpend.copy(status = 2))
            source.passResults.emit(passOk(preSpendCredits))
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /** An unreadable activity or outgoing-note store keeps the gate closed (fail closed). */
    @Test
    fun anUnreadableActivityOrOutgoingStore_keepsTheReconciliationPending() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            source.activityFailure = IllegalStateException("room closed")
            val service = reconcilingService(source, cfg, sweepScope)
            emitPasses(source, passOk(), passOk(), passOk())
            assertTrue(service.shieldedSpendReconciling.value)

            source.activityFailure = null
            source.outgoingFailure = IllegalStateException("room closed")
            emitPasses(source, passOk(), passOk(), passOk())
            assertTrue(service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            source.outgoingFailure = null
            source.passResults.emit(passOk())
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Regression (codex review 2026-10-18): if the durable marker can't be
     * cleared, the reconciliation stays pending — clearing only the flag would
     * show a balance the persister refuses to cache. The next stable pass
     * retries the clear.
     */
    @Test
    fun settlement_keepsTheFlag_whenClearingTheMarkerFails() = runBlocking {
        val cfg = config(true)
        var clearFails = true
        coEvery { cfg.clearShieldedSpendReconcilePending() } coAnswers {
            if (clearFails) throw IllegalStateException("datastore write failed")
        }
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            source.passResults.emit(passOk())
            delay(30)
            source.passResults.emit(passOk())
            withTimeout(5_000) {
                while (true) {
                    try {
                        coVerify(atLeast = 1) { cfg.clearShieldedSpendReconcilePending() }
                        break
                    } catch (e: AssertionError) {
                        delay(10)
                    }
                }
            }
            delay(100)
            assertTrue("marker still set: must stay stale", service.shieldedSpendReconciling.value)

            clearFails = false
            source.passResults.emit(passOk())
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Regression (codex review 2026-10-18): stopping the runtime cancels the
     * settlement driver — it must not keep forcing passes against a stopped
     * loop (or a wiped wallet). The durable marker restarts it on bring-up.
     */
    @Test
    fun stop_cancelsTheSettlementDriver() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }

            // Every forced pass fails, so the driver would retry indefinitely.
            source.onSyncNowSuspend = { throw IllegalStateException("not ready") }
            withTimeout(2_000) { service.externalSpend() }
            withTimeout(5_000) { while (source.syncNowCalls.get() == 0) delay(10) }

            withTimeout(5_000) { service.stop() }
            val callsAtStop = source.syncNowCalls.get()
            delay(ShieldedBalanceServiceImpl.SETTLEMENT_RETRY_BASE_MS * 4 + 200)
            assertEquals("no forced pass after stop", callsAtStop, source.syncNowCalls.get())
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Regression (thepastaclaw review 2026-10-18): an unreadable reconcile
     * marker on restart counts as PENDING — fail closed — not as "no spend".
     */
    @Test
    fun afterRestart_anUnreadableMarker_isTreatedAsPending() = runBlocking {
        val cfg = config(true)
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } throws java.io.IOException("unreadable")
        val source = readySource()
        // An hour-old unresolved spend: with the since unknown (0), it counts.
        source.notesFlow.value = listOf(inputNote)
        source.activityFlow.value = listOf(
            activity(
                entryId = 1, direction = 1, status = 0,
                createdAtMs = System.currentTimeMillis() - 3_600_000L,
                spentNullifiers = inputNote.nullifier
            )
        )
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            source.passResults.emit(passOk(inputNote.value))
            withTimeout(10_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(50)
            }
            assertTrue("an unknown marker must keep the balance stale", service.shieldedSpendReconciling.value)
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            emitPasses(source, passOk(inputNote.value), passOk(inputNote.value))
            assertTrue("since = 0: every unresolved row gates", service.shieldedSpendReconciling.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Smoke test (thepastaclaw review 2026-10-18): two overlapping spends still
     * end in a settled reconciliation. Each driver starts under the reconcile
     * mutex, so an older start can't cancel a newer driver; that has no window
     * left to force deterministically, so this guards the outcome. The
     * reconciliation keeps the EARLIER of the two spends' since.
     */
    @Test
    fun overlappingSpends_stillSettle_andKeepTheEarliestSince() = runBlocking {
        val cfg = config(true)
        val markGate = CompletableDeferred<Unit>()
        var marks = 0
        coEvery { cfg.markShieldedSpendReconcilePending(any()) } coAnswers {
            if (++marks == 1) markGate.await() // the first spend pauses inside its mark
        }
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                clock = { clockMs.get() },
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }

            val now = System.currentTimeMillis()
            val skew = ShieldedBalanceServiceImpl.SPEND_WINDOW_SKEW_MS
            // An old (but still in-window) row for the FIRST spend, unresolved.
            val firstSpendRow = activity(
                entryId = 1, direction = 1, status = 0,
                createdAtMs = now - 60_000L,
                spentNullifiers = ByteArray(32) { 1 }
            )
            source.notesFlow.value = listOf(note(value = 0L, nullifierSeed = 1))
            source.activityFlow.value = listOf(firstSpendRow)

            clockMs.set(now - 60_000L)
            val first = async(Dispatchers.Default) { service.externalSpend() }
            withTimeout(5_000) { while (marks == 0) delay(10) }
            clockMs.set(now)
            val second = async(Dispatchers.Default) { service.externalSpend() }
            delay(50)
            markGate.complete(Unit)
            withTimeout(5_000) { first.await(); second.await() }
            assertEquals(2, marks)
            coVerify { cfg.markShieldedSpendReconcilePending(now - 60_000L - skew) }
            coVerify { cfg.markShieldedSpendReconcilePending(now - skew) }

            // The second spend's since alone would ignore the first spend's row.
            emitPasses(source, passOk(), passOk(), passOk())
            assertTrue("the first spend's row is still gated", service.shieldedSpendReconciling.value)

            source.activityFlow.value = listOf(firstSpendRow.copy(status = 2))
            withTimeout(5_000) {
                while (service.shieldedSpendReconciling.value) {
                    source.passResults.emit(passOk())
                    delay(30)
                }
            }
        } finally {
            markGate.complete(Unit)
            sweepScope.cancel()
        }
    }

    /** Failed / skipped passes are no settlement evidence, however many of them complete. */
    @Test
    fun failedOrSkippedPasses_neverSettleAReconciliation() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            repeat(3) {
                source.passResults.emit(passFailed())
                delay(30)
                source.passResults.emit(passSkipped())
                delay(30)
            }
            delay(200)
            assertTrue(service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Regression: two successful results with DIFFERENT pass balances queued
     * back-to-back while the store already reads the later one. Re-reading the
     * store for each made them look stable; comparing the balances the passes
     * themselves observed keeps the reconciliation pending.
     */
    @Test
    fun bufferedPassesWithDifferentBalances_doNotSettle() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            source.notesFlow.value = listOf(note(value = 600_000_000_000L)) // store already at B
            source.passResults.emit(passOk(credits = 1_000_000_000_000L)) // pass A
            source.passResults.emit(passOk(credits = 600_000_000_000L)) // pass B, queued right behind
            delay(300)
            assertTrue("A != B: not two stable passes", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            source.passResults.emit(passOk(credits = 600_000_000_000L)) // B again: now stable
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /** A cooldown-skipped pass between two successes neither counts nor breaks the streak. */
    @Test
    fun aSkippedPassBetweenSuccesses_doesNotBreakTheStreak() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            source.passResults.emit(passOk())
            delay(30)
            source.passResults.emit(passSkipped())
            delay(30)
            source.passResults.emit(passOk())
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Stable pass balances, but the note store the surfaces display has not
     * caught up yet: stay pending (the header would show the old figure), and
     * settle on the next successful pass once it has.
     */
    @Test
    fun stablePasses_waitForTheDisplayedStoreToCatchUp() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            source.notesFlow.value = listOf(note(value = 900_000_000_007L)) // store still pre-settlement (distinct low byte: the fixture's nullifier is value.toByte())
            source.passResults.emit(passOk(credits = 500_000_000_003L))
            delay(30)
            source.passResults.emit(passOk(credits = 500_000_000_003L))
            delay(300)
            assertTrue("store not caught up", service.shieldedSpendReconciling.value)

            source.notesFlow.value = listOf(note(value = 500_000_000_003L))
            source.passResults.emit(passOk(credits = 500_000_000_003L))
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Two consecutive SUCCESSFUL passes with a stable balance settle it — with
     * no in-flight flag ever observed by the poller (a pass shorter than the
     * poll interval), which the old busy→idle sampling could never see.
     */
    @Test
    fun twoSuccessfulPasses_settle_evenIfNeverObservedInFlight() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            assertFalse(source.syncing)
            source.passResults.emit(passOk())
            delay(30)
            source.passResults.emit(passOk())
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
            coVerify(exactly = 1) { cfg.clearShieldedSpendReconcilePending() }
        } finally {
            sweepScope.cancel()
        }
    }

    /** success → FAILED → success is not two consecutive successes: still reconciling. */
    @Test
    fun aFailedPassBetweenSuccesses_resetsTheStreak() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            source.passResults.emit(passOk())
            delay(30)
            source.passResults.emit(passFailed())
            delay(30)
            source.passResults.emit(passOk())
            delay(200)
            assertTrue(service.shieldedSpendReconciling.value)

            source.passResults.emit(passOk())
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    /** Another wallet's successful passes are not evidence for the bound wallet. */
    @Test
    fun anotherWalletsPasses_areIgnored() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = reconcilingService(source, cfg, sweepScope)
            val other = checkNotNull(walletIdFromHex("cd".repeat(32)))
            repeat(4) {
                source.passResults.emit(passOk(walletId = other))
                delay(30)
            }
            delay(200)
            assertTrue(service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * External spend (invite / username): the durable invalidation happens
     * before the call returns, but the network refresh does not hold the caller
     * — the invite flow still has to persist its one-time key afterwards.
     */
    @Test
    fun externalSpend_marksDurably_withoutWaitingForTheSyncPass() = runBlocking {
        val cfg = config(true)
        val syncGate = CompletableDeferred<Unit>()
        val source = readySource().apply { onSyncNowSuspend = { syncGate.await() } }
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = ShieldedBalanceServiceImpl(
                source = source,
                dashPayConfig = cfg,
                shieldedDbPath = { dbPath },
                displayHrp = { hrp },
                sweepScope = sweepScope,
                clock = { 1_700_000_000_000L },
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
            assertTrue(service.ensureShieldedReady())
            // returns although syncShieldedNow is blocked
            withTimeout(2_000) { service.externalSpend() }
            assertTrue(service.shieldedSpendReconciling.value)
            // the since is the caller's start time less the skew allowance
            coVerify(exactly = 1) {
                cfg.markShieldedSpendReconcilePending(
                    1_700_000_000_000L - ShieldedBalanceServiceImpl.SPEND_WINDOW_SKEW_MS
                )
            }
        } finally {
            syncGate.complete(Unit)
            sweepScope.cancel()
        }
    }

    /**
     * thepastaclaw (7ae06b9e7): a spend whose invalidation can't be made
     * durable is never submitted — after a process death the pre-spend cache
     * would otherwise be trusted again.
     */
    @Test
    fun aSpendWhoseRecordFails_isNotBroadcast_andNeverReachesTheSdk() = runBlocking {
        val cfg = config(true, lastBalanceDuffs = 1_000_000_000L)
        coEvery { cfg.markShieldedSpendReconcilePending(any()) } throws IllegalStateException("datastore down")
        val source = readySource()
        val service = ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = cfg,
            shieldedDbPath = { dbPath },
            displayHrp = { hrp },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
        assertFalse(service.shieldedSpendReconciling.value)
        assertNull(service.beginExternalShieldedSpend())
    }

    /**
     * Settlement waits while a spend's SDK call is in flight: its activity row
     * is written only after the proof, so stable passes during the call — the
     * gate sees no row yet — must not settle it.
     */
    @Test
    fun stablePassesDuringTheSpendCall_cannotSettleIt() = runBlocking {
        val cfg = config(true)
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = subscribedService(source, cfg, sweepScope)
            val start = service.beginExternalShieldedSpend()!!
            emitPasses(source, *Array(4) { passOk(preSpendCredits) })
            assertTrue("in flight: no row yet, still stale", service.shieldedSpendReconciling.value)
            coVerify(exactly = 0) { cfg.clearShieldedSpendReconcilePending() }

            service.endExternalShieldedSpend(start)
            emitPasses(source, passOk(preSpendCredits), passOk(preSpendCredits))
            withTimeout(5_000) { while (service.shieldedSpendReconciling.value) delay(10) }
        } finally {
            sweepScope.cancel()
        }
    }

    @Test
    fun spendReconciling_notSetByAPreflightRejectedSpend() = runBlocking {
        val source = readySource()
        val service = service(source)
        // Non-positive amount is rejected before any broadcast — nothing was
        // spent, so the cache is not stale.
        assertTrue(service.shieldFromCredits(Dash.ZERO) is SdkWriteResult.NotBroadcast)
        assertFalse(service.shieldedSpendReconciling.value)
    }

    @Test
    fun syncStatus_startsNotReady_andIsInertWhileFlagOff() = runBlocking {
        // No poller runs without a sweep scope (the test service), so the
        // status stays at its constructed NOT_READY and the pass-in-flight
        // signal is never touched.
        val source = readySource()
        val service = service(source, enabled = false)
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
        service.ensureShieldedReady()
        assertEquals(ShieldedSyncStatus.NOT_READY, service.shieldedSyncStatus.value)
    }

    // ── Pure mapping: credits ↔ Dash ──────────────────────────────────────

    @Test
    fun creditsToDash_floors() {
        assertEquals(Dash.ZERO, creditsToDash(0))
        assertEquals(Dash.ZERO, creditsToDash(999))
        assertEquals(Dash(1), creditsToDash(1_000))
        assertEquals(Dash(1), creditsToDash(1_999))
        assertEquals(Dash.COIN, creditsToDash(100_000_000_000L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun creditsToDash_rejectsNegative() {
        creditsToDash(-1)
    }

    @Test
    fun dashToCredits_isExact() {
        assertEquals(1_000L, dashToCredits(Dash(1)))
        assertEquals(100_000_000_000L, dashToCredits(Dash.COIN))
    }

    @Test(expected = ArithmeticException::class)
    fun dashToCredits_throwsOnOverflow() {
        dashToCredits(Dash(Long.MAX_VALUE / 10))
    }

    // ── Pure mapping: memo decoding ───────────────────────────────────────

    @Test
    fun memo_textKind_decodesAndTrimsPadding() {
        assertEquals("hello", decodeShieldedMemo(textMemo("hello")))
        val full = "y".repeat(32)
        assertEquals(full, decodeShieldedMemo(textMemo(full)))
    }

    @Test
    fun memo_nonTextOrMalformed_decodesToNull() {
        assertNull(decodeShieldedMemo(ByteArray(0))) // absent
        assertNull(decodeShieldedMemo(ByteArray(36))) // kind 0 = empty
        assertNull(decodeShieldedMemo(ByteArray(35))) // wrong length
        assertNull(decodeShieldedMemo(textMemo("").also { it[0] = 1 })) // text kind, empty payload
        // Unknown kind round-trips as "no readable memo".
        val unknownKind = textMemo("hidden").also { it[0] = 2 }
        assertNull(decodeShieldedMemo(unknownKind))
        // Text kind with invalid UTF-8.
        val invalid = textMemo("").also { it[0] = 1; it[4] = 0xff.toByte() }
        assertNull(decodeShieldedMemo(invalid))
    }

    // ── Pure mapping: activity entity ─────────────────────────────────────

    @Test
    fun activityEntity_unknownStatusOrDirection_isNotSurfaced_failedIs() {
        // A failed entry is surfaced as such: the history shows it "Failed".
        assertEquals(
            ShieldedActivityStatus.FAILED,
            toShieldedActivityEntry(activity(entryId = 1, direction = 0, status = 2))!!.status
        )
        assertNull(toShieldedActivityEntry(activity(entryId = 1, direction = 0, status = 4)))
        assertNull(toShieldedActivityEntry(activity(entryId = 1, direction = 3, status = 1)))
        assertNull(toShieldedActivityEntry(activity(entryId = 1, direction = -1, status = 1)))
    }

    @Test
    fun activityEntity_carriesTheBlockHeightOnlyWhenRecorded() {
        val base = activity(entryId = 1, direction = 1, status = 1)
        assertNull(toShieldedActivityEntry(base)!!.blockHeight)
        assertEquals(
            77L,
            toShieldedActivityEntry(base.copy(blockHeight = 77L, hasBlockHeight = true))!!.blockHeight
        )
        assertNull(toShieldedActivityEntry(base.copy(blockHeight = 77L, hasBlockHeight = false))!!.blockHeight)
    }

    @Test
    fun activityEntity_mapsAllFields() {
        val entry = toShieldedActivityEntry(
            activity(
                entryId = 0x1f, direction = 1, status = 1,
                amount = 42_000L, createdAtMs = 1_234L, memo = textMemo("note")
            )
        )
        assertNotNull(entry)
        assertEquals("1f" + "00".repeat(31), entry!!.id)
        assertEquals(ShieldedActivityDirection.OUT, entry.direction)
        assertEquals(Dash(42), entry.amount)
        assertEquals(1_234L, entry.timestampMs)
        assertEquals("note", entry.memo)
        assertFalse(entry.pending)
    }

    @Test
    fun activityEntity_carriesKindAccountCreditsFeeAndStatus() {
        val entry = toShieldedActivityEntry(
            activity(
                entryId = 2, direction = 1, status = 3, amount = 2_796_148_800L,
                kindTag = 6, fee = 203_851_200L, hasFee = true, accountIndex = 4
            )
        )!!
        assertEquals(6, entry.kindTag)
        assertEquals(4, entry.accountIndex)
        assertEquals(2_796_148_800L, entry.amountCredits)
        assertEquals(203_851_200L, entry.feeCredits)
        assertEquals(ShieldedActivityStatus.UNKNOWN, entry.status)
        assertFalse(entry.pending)
        assertEquals(
            ShieldedActivityStatus.PENDING,
            toShieldedActivityEntry(activity(entryId = 1, direction = 0, status = 0))!!.status
        )
        assertEquals(
            ShieldedActivityStatus.CONFIRMED,
            toShieldedActivityEntry(activity(entryId = 1, direction = 0, status = 1))!!.status
        )
        // An unknown future status tag is not surfaced (it might be a failure).
        assertNull(toShieldedActivityEntry(activity(entryId = 1, direction = 0, status = 4)))
    }

    @Test
    fun activityEntity_feeIsNullWhenNotRecordedOrInvalid_neverZero() {
        assertNull(toShieldedActivityEntry(activity(entryId = 1, direction = 1, status = 1, fee = 5L))!!.feeCredits)
        assertNull(
            toShieldedActivityEntry(activity(entryId = 1, direction = 1, status = 1, fee = -1L, hasFee = true))!!
                .feeCredits
        )
        assertEquals(
            0L,
            toShieldedActivityEntry(activity(entryId = 1, direction = 1, status = 1, fee = 0L, hasFee = true))!!
                .feeCredits
        )
    }

    // ── Pure mapping: Orchard address codec ───────────────────────────────

    @Test
    fun orchardAddress_roundTripsThroughBech32m() {
        val encoded = encodeOrchardAddress(recipientRaw43, "dash")
        assertNotNull(encoded)
        assertArrayEquals(recipientRaw43, decodeOrchardAddress(encoded!!, "dash"))
        // Wrong network HRP does not decode.
        assertNull(decodeOrchardAddress(encoded, "tdash"))
    }

    @Test
    fun orchardAddress_rejectsWrongShapes() {
        assertNull(encodeOrchardAddress(ByteArray(42), hrp))
        assertNull(decodeOrchardAddress("garbage", hrp))
        // Right HRP but a 21-byte platform payload.
        assertNull(decodeOrchardAddress(Bech32m.encode(hrp, ByteArray(21) { 0xb0.toByte() })!!, hrp))
        // Right HRP and length but a non-Orchard type byte.
        val wrongType = Bech32m.encode(hrp, ByteArray(44) { if (it == 0) 0x11 else 1 })!!
        assertNull(decodeOrchardAddress(wrongType, hrp))
    }

    // ── shieldFromWallet: the L1 funding gate ─────────────────────────────

    /**
     * Once the wallet's first scan is over ([ShadowSyncProgress.firstSyncDone]) an ordinary
     * catch-up does not close the gate; an engine that is not running, has no peers or reports
     * an error still does.
     */
    @Test
    fun fundingGate_afterTheFirstScan_aCatchUpDoesNotClose() {
        val behind = caughtUpProgress().let {
            it.copy(filterHeight = it.filterHeight - 208, walletSyncedHeight = it.walletSyncedHeight - 208)
        }
        assertFalse("strict during the first scan", evaluateWalletFundingGate(behind).allowed)

        val later = behind.copy(firstSyncDone = true)
        assertTrue("open during a catch-up after it", evaluateWalletFundingGate(later).allowed)

        assertFalse(evaluateWalletFundingGate(later.copy(phase = ShadowSyncPhase.IDLE)).allowed)
        assertFalse(evaluateWalletFundingGate(later.copy(phase = ShadowSyncPhase.CONNECTING)).allowed)
        assertFalse(evaluateWalletFundingGate(later.copy(phase = ShadowSyncPhase.ERROR)).allowed)
    }

    @Test
    fun fundingGate_pure_decisionTable() {
        // The fix: the gate OPENS on caught-up alone — phase is FILTERS,
        // NOT SYNCED (the never-SYNCED root cause: a live shadow chasing
        // the tip never latches SYNCED), and NO dashj parity is consulted.
        val caughtUp = caughtUpProgress()
        assertFalse(caughtUp.synced) // proves we are not relying on SYNCED
        assertTrue(evaluateWalletFundingGate(caughtUp).allowed)

        // Backward-compatible: a genuine SYNCED-with-complete-scan also opens.
        assertTrue(
            evaluateWalletFundingGate(caughtUp.copy(phase = ShadowSyncPhase.SYNCED)).allowed
        )

        // Engine not running (the progress feed resets to IDLE on stop).
        assertFalse(evaluateWalletFundingGate(ShadowSyncProgress.IDLE).allowed)
        // Engine errored — closed even with a complete scan snapshot.
        assertFalse(evaluateWalletFundingGate(caughtUp.copy(phase = ShadowSyncPhase.ERROR)).allowed)
        // Waiting for peers (PastaClaw on #1632): the previous session's heights
        // still read caught up, but the engine cannot see a new block.
        val connecting = evaluateWalletFundingGate(caughtUp.copy(phase = ShadowSyncPhase.CONNECTING))
        assertFalse(connecting.allowed)
        assertEquals("SDK L1 engine is waiting for peers", connecting.reason)

        // Genuinely mid-scan: headers at the tip but the filter scan far
        // behind (the real "still scanning" state) stays closed. The aggregate
        // must be honest too — (100 + 100 + 93.3) / 3 — or the iOS rule would
        // call this caught up.
        assertFalse(
            evaluateWalletFundingGate(caughtUp.copy(filterHeight = 1_400_000, overallPercent = 0.978)).allowed
        )
        // All-zero snapshot (no real sub-progress — the post-reset watermark
        // signature) cannot prove caught-up: closed even if phase were SYNCED.
        assertFalse(
            evaluateWalletFundingGate(
                caughtUp.copy(
                    phase = ShadowSyncPhase.SYNCED,
                    headerHeight = 0, headerTarget = 0, filterHeight = 0, filterTarget = 0
                )
            ).allowed
        )
        // Headers not yet at the tip → closed even if filters look full.
        assertFalse(evaluateWalletFundingGate(caughtUp.copy(headerHeight = 1_499_000)).allowed)

        // Tolerance boundary, HEIGHT rule (aggregate unknown = 0.0): within
        // SCAN_TIP_TOLERANCE_BLOCKS of the tip is caught up; one block further
        // is not.
        val noAggregate = caughtUp.copy(overallPercent = 0.0)
        assertTrue(
            evaluateWalletFundingGate(
                noAggregate.copy(filterHeight = 1_500_000 - ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS)
            ).allowed
        )
        assertFalse(
            evaluateWalletFundingGate(
                noAggregate.copy(filterHeight = 1_500_000 - ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS - 1)
            ).allowed
        )
        // The same one-block-past-tolerance gap WITH an honest aggregate stays
        // CLOSED: 3 short of 1.5M is 99.9998%, which the DISPLAY's iOS rule
        // (>= 0.999) calls caught up, but a spend needs the scan itself within
        // tolerance. Same for the §34 stall (2,167 short, 99.954%) with the
        // wallet cursor unknown — the one case the pipeline veto cannot see.
        val pastTolerance = caughtUp.copy(filterHeight = 1_500_000 - ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS - 1)
        assertTrue("the display calls it caught up", pastTolerance.scanCaughtUpToTip)
        val pastToleranceGate = evaluateWalletFundingGate(pastTolerance)
        assertFalse(pastToleranceGate.allowed)
        assertTrue(pastToleranceGate.reason, pastToleranceGate.reason.contains("short of the chain tip"))
        val section34Stall = caughtUp.copy(
            headerHeight = 1_558_166, headerTarget = 1_558_166,
            filterHeight = 1_555_999, filterTarget = 1_558_166, overallPercent = 0.99954,
            walletSyncedHeight = 0
        )
        assertTrue("the display calls it caught up", section34Stall.scanCaughtUpToTip)
        assertFalse("an unknown cursor is not lag", section34Stall.blockPipelineLagging)
        assertFalse(evaluateWalletFundingGate(section34Stall).allowed)
        // A stale header target restored at engine start (below the stored
        // header tip the filter target already names): the gap is measured
        // against the highest known tip, so 400 unscanned blocks stay closed.
        val staleTarget = caughtUp.copy(
            headerHeight = 1_500_500, headerTarget = 1_500_000,
            filterHeight = 1_500_100, filterTarget = 1_500_500
        )
        assertTrue("the display calls it caught up", staleTarget.scanCaughtUpToTip)
        val staleGate = evaluateWalletFundingGate(staleTarget)
        assertFalse(staleGate.allowed)
        assertTrue(staleGate.reason, staleGate.reason.contains("short of the chain tip"))
        // …and the pipeline veto measures against the same tip: filters at the
        // stored tip, the wallet cursor level with the stale target (500 back).
        val stalePipeline = staleTarget.copy(filterHeight = 1_500_499, walletSyncedHeight = 1_500_000)
        assertFalse("headerTarget alone reads no lag", stalePipeline.blockPipelineLagging)
        val stalePipelineGate = evaluateWalletFundingGate(stalePipeline)
        assertFalse(stalePipelineGate.allowed)
        assertTrue(stalePipelineGate.reason, stalePipelineGate.reason.contains("processing matched blocks"))
        assertTrue(
            "a cursor within tolerance of the highest-known tip opens, stale target or not",
            evaluateWalletFundingGate(
                stalePipeline.copy(walletSyncedHeight = 1_500_500 - ShadowSyncProgress.SCAN_TIP_TOLERANCE_BLOCKS)
            ).allowed
        )

        // THE VETO THE GATE KEEPS. A caught-up scan with the block pipeline
        // provably lagging — this wallet's own spends not yet applied to the
        // ledger — is closed, with a reason that names the pipeline. The
        // display predicate dropped this veto; a spend must not.
        val lagging = evaluateWalletFundingGate(caughtUp.copy(walletSyncedHeight = 1_200_000))
        assertFalse(lagging.allowed)
        assertTrue(lagging.reason, lagging.reason.contains("processing matched blocks"))
        // An unknown cursor (0) is no evidence the matched blocks are through
        // (PastaClaw on #1632): closed, with filters at the tip and no lag the
        // display could see.
        val unknownCursor = caughtUp.copy(walletSyncedHeight = 0)
        assertFalse("no lag the display could see", unknownCursor.blockPipelineLagging)
        val unknownGate = evaluateWalletFundingGate(unknownCursor)
        assertFalse(unknownGate.allowed)
        assertEquals("SDK L1 wallet scan cursor is not known yet", unknownGate.reason)
    }

    @Test
    fun shieldFromWallet_gateClosed_isNotBroadcast_beforeAnySpend() = runBlocking {
        val source = readySource()
        // Engine not running (IDLE progress) — the funds-safe default.
        val service = service(source, progress = { ShadowSyncProgress.IDLE })

        val result = service.shieldFromWallet(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
        assertFalse(service.isWalletShieldingAvailable())
    }

    /**
     * Pre-review, 2026-11-19. After the wallet's first scan a catch-up lets a shield of a fixed
     * amount through, but not the mixed-funds shield: it drains its whole account, and would
     * take coins the catch-up finds after the user confirmed.
     */
    @Test
    fun afterTheFirstScan_aCatchUp_opensTheWalletShield_butNotTheMixedFundsDrain() = runBlocking {
        val source = readySource()
        val catchingUp = caughtUpProgress().let {
            it.copy(
                filterHeight = it.filterHeight - 208,
                walletSyncedHeight = it.walletSyncedHeight - 208,
                firstSyncDone = true
            )
        }
        val service = service(source, progress = { catchingUp })

        assertTrue(service.isWalletShieldingAvailable())
        assertFalse(service.isMixedFundsShieldingAvailable())
        val mixed = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", "ab".repeat(32))
        assertTrue("the drain is refused: $mixed", mixed is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
    }

    @Test
    fun shieldFromWallet_scanNotCaughtUp_isNotBroadcast() = runBlocking {
        val source = readySource()
        // Headers at the tip but the filter scan far behind (mid-scan), with
        // an honest aggregate — or the iOS rule would open the gate.
        val service = service(
            source,
            progress = { caughtUpProgress().copy(filterHeight = 1_400_000, overallPercent = 0.978) }
        )

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
        assertFalse(service.isWalletShieldingAvailable())
    }

    @Test
    fun shieldFromWallet_l1FlagOff_isNotBroadcast() = runBlocking {
        val source = readySource()
        val service = service(source, l1ShadowEnabled = false, progress = { caughtUpProgress() })

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
        assertFalse(service.isWalletShieldingAvailable())
    }

    @Test
    fun shieldFromWallet_belowPoolFee_isNotBroadcast() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        // Fee floor: 10k duffs shielded fee + 50k duffs asset-lock base cost.
        assertTrue(service.shieldFromWallet(Dash(60_000)) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)

        // Just above the floor goes through.
        assertTrue(service.shieldFromWallet(Dash(60_001)) is SdkWriteResult.Broadcast)
        assertEquals(1, source.fundCalls)
    }

    @Test
    fun shieldFromWallet_happyPath_fundsWithDuffsAndOwnAddress() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        val result = service.shieldFromWallet(Dash.COIN)

        assertEquals(
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED),
            result
        )
        assertEquals(1, source.fundCalls)
        // L1 duffs, NOT credits — the SDK converts internally.
        assertEquals(Dash.COIN.duffs, source.lastFundAmountDuffs)
        // Shield-to-self: the wallet's own default Orchard address.
        assertArrayEquals(source.defaultAddress, source.lastFundRecipient)
    }

    @Test
    fun mixedFundsShield_existingLockReturnsRecoveryWithoutNewFunding() = runBlocking {
        val source = readySource().apply {
            shieldLocks = { listOf(PendingWalletShieldLock("${"ab".repeat(32)}:0", 1, 206751800L)) }
        }
        val service = service(source, progress = { caughtUpProgress() })
        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
        assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY), result)
        assertEquals(0, source.fundCalls)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun mixedFundsShield_coinJoinFundedLockBlocksANewDrain() = runBlocking {
        val source = readySource().apply {
            shieldLocks = {
                listOf(PendingWalletShieldLock("${"ab".repeat(32)}:0", 2, 206751800L, coinJoinFunded = true))
            }
        }
        val service = service(source, progress = { caughtUpProgress() })
        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
        assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY), result)
        assertEquals(0, source.accountFundCalls)
        assertEquals(1, service.pendingCoinJoinShieldLockCount())
    }

    @Test
    fun mixedFundsShield_submissionCheckpointRunsOnlyRightBeforeTheFundingCall() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        var fundCallsAtCheckpoint = -1
        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
            fundCallsAtCheckpoint = source.accountFundCalls
        }
        assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED), result)
        assertEquals(0, fundCallsAtCheckpoint)
        assertEquals(1, source.accountFundCalls)

        // An existing CoinJoin lock answers without reaching the native call.
        source.shieldLocks = {
            listOf(PendingWalletShieldLock("${"ab".repeat(32)}:0", 2, 206751800L, coinJoinFunded = true))
        }
        var checkpointed = false
        service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) { checkpointed = true }
        assertFalse(checkpointed)
        assertEquals(1, source.accountFundCalls)
    }

    @Test
    fun mixedFundsShield_failedSubmissionCheckpointSubmitsNothing() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
            throw java.io.IOException("disk full")
        }
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.accountFundCalls)
    }

    @Test
    fun mixedFundsShield_unrelatedBip44LockDoesNotBlockTheDrain() = runBlocking {
        val source = readySource().apply {
            shieldLocks = {
                listOf(
                    PendingWalletShieldLock("${"ab".repeat(32)}:0", 1, 5_000_000L, coinJoinFunded = false),
                    // A consumed CoinJoin lock is history, not pending work.
                    PendingWalletShieldLock("${"cd".repeat(32)}:0", 4, 5_000_000L, coinJoinFunded = true)
                )
            }
        }
        val service = service(source, progress = { caughtUpProgress() })

        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)

        assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED), result)
        assertEquals(0, service.pendingCoinJoinShieldLockCount())
        assertEquals(1, service.pendingWalletShieldLockCount())
        assertEquals(1, source.accountFundCalls)
        assertEquals(0, source.fundCalls)
    }

    /**
     * The native CoinJoin drain spends the whole account and cannot exclude
     * an input: an app-locked (e.g. CrowdNode) CoinJoin output — or a check
     * that cannot answer — refuses it before the submission checkpoint.
     */
    @Test
    fun mixedFundsShield_appLockedCoinJoinOutputRefusesTheDrain() = runBlocking {
        for (guard in listOf<() -> Boolean>({ true }, { throw IllegalStateException("wallet unavailable") })) {
            val source = readySource()
            val service = service(source, progress = { caughtUpProgress() }, hasAppLockedCoinJoinOutputs = guard)
            var checkpointed = false
            val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
                checkpointed = true
            }
            assertTrue(result is SdkWriteResult.NotBroadcast)
            assertFalse(checkpointed)
            assertEquals(0, source.accountFundCalls)
            // The BIP44 shield never touches the CoinJoin account: unaffected.
            assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.Broadcast)
            assertEquals(1, source.fundCalls)
        }

        // A lock taken after the first check is caught right before the native call.
        val source = readySource()
        var checks = 0
        val service = service(source, progress = { caughtUpProgress() }, hasAppLockedCoinJoinOutputs = { ++checks > 1 })
        var checkpointed = false
        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) { checkpointed = true }
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(2, checks)
        assertFalse(checkpointed)
        assertEquals(0, source.accountFundCalls)

        // A pending CoinJoin lock still answers as recovery (never a NotBroadcast that drops the record).
        val pending = readySource().apply {
            shieldLocks = { listOf(PendingWalletShieldLock("ab".repeat(32) + ":0", 3, 1L, coinJoinFunded = true)) }
        }
        assertEquals(
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY),
            service(pending, progress = { caughtUpProgress() }, hasAppLockedCoinJoinOutputs = { true })
                .shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
        )
    }

    /** Cancelled once the submission checkpoint is being written: the CoinJoin drain still runs. */
    @Test
    fun mixedFundsShield_cancelledAtTheCheckpoint_stillSubmits() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        var checkpointed = false
        lateinit var call: kotlinx.coroutines.Job
        call = launch {
            service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
                call.cancel()
                delay(10) // the checkpoint write, suspended when cancelled
                checkpointed = true
            }
        }
        call.join()
        assertTrue(checkpointed)
        assertEquals(1, source.accountFundCalls)
    }

    /**
     * The shield drain uses the send-all union: an SDK-only output locked in the
     * seam registry (which the dashj check cannot see) refuses it, as does a
     * registry that cannot be read — the BIP44 shield is unaffected.
     */
    @Test
    fun mixedFundsShield_seamLockedOutputRefusesTheDrain() = runBlocking {
        val unreadable = mockk<SeamOutputLockRegistry> {
            every { hasAnyLocks() } throws IllegalStateException("registry unavailable")
        }
        val locked = SeamOutputLockRegistry().apply { lockOutput("ee".repeat(32), 0) }
        for (registry in listOf(locked, unreadable)) {
            val source = readySource()
            val service = service(
                source, progress = { caughtUpProgress() }, hasAppLockedCoinJoinOutputs = { false },
                seamRegistry = registry
            )
            var checkpointed = false
            val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
                checkpointed = true
            }
            assertTrue(result is SdkWriteResult.NotBroadcast)
            assertFalse(checkpointed)
            assertEquals(0, source.accountFundCalls)
        }
        // No lock on either side: the same drain runs.
        val source = readySource()
        val result = service(source, progress = { caughtUpProgress() }).shieldMixedFundsFromWallet(
            Dash.COIN, "m/9'/1'/4'/0'", walletIdHex
        )
        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.accountFundCalls)
    }

    /**
     * Regression guard for the bricked-shields bug: the gate must NOT
     * consult ANY dashj comparison. A caught-up engine shields regardless
     * of how far the frozen held dashj wallet has diverged post-migration
     * (parity would otherwise close the gate forever after the first
     * external receive). The fixture is not even SYNCED — caught-up alone
     * funds the shield.
     */
    @Test
    fun shieldFromWallet_noDashjParityRequired() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        assertTrue(service.isWalletShieldingAvailable())
        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.Broadcast)
        assertEquals(1, source.fundCalls)
    }

    // ── shieldFromWallet: the SDK-SPV ensure-running preflight ────────────

    @Test
    fun shieldFromWallet_l1SpvNotRunning_isNotBroadcast_beforeAnySpend() = runBlocking {
        val source = readySource()
        // The gate passes (fresh MATCH) but the SDK's SPV — the L1 asset-lock
        // broadcaster — cannot be brought up: refuse to spend, cleanly and
        // retryably, before fundFromAssetLock is ever reached.
        val service = service(source, progress = { caughtUpProgress() }, ensureL1SpvRunning = { false })

        val result = service.shieldFromWallet(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals("L1 sync not running", (result as SdkWriteResult.NotBroadcast).reason)
        assertEquals(0, source.fundCalls)
    }

    @Test
    fun shieldFromWallet_ensuresSpvRunning_afterTheGate_beforeBroadcast() = runBlocking {
        val source = readySource()
        val order = mutableListOf<String>()
        source.onFund = { order += "fund" }
        val service = service(
            source,
            progress = { caughtUpProgress() },
            ensureL1SpvRunning = { order += "ensureSpv"; true }
        )

        val result = service.shieldFromWallet(Dash.COIN)

        assertTrue(result is SdkWriteResult.Broadcast)
        // The SPV ensure runs (after the funding gate passed) and strictly
        // BEFORE the asset-lock build/broadcast.
        assertEquals(listOf("ensureSpv", "fund"), order)
        assertEquals(1, source.fundCalls)
    }

    @Test
    fun shieldFromWallet_armsSelfSpendGrace_beforeBroadcast() = runBlocking {
        val source = readySource()
        val order = mutableListOf<String>()
        source.onFund = { order += "fund" }
        val service = service(
            source,
            progress = { caughtUpProgress() },
            noteSelfSpendBroadcast = { order += "grace" }
        )

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.Broadcast)
        // The asset lock is a self-spend whose inputs the SDK doesn't debit
        // until it confirms; the parity grace must be armed strictly BEFORE
        // the broadcast or the inflated-balance decider can hard-reset the
        // shadow state right after a clean shield.
        assertEquals(listOf("grace", "fund"), order)
    }

    @Test
    fun shieldFromWallet_gateClosed_doesNotArmTheGrace() = runBlocking {
        val source = readySource()
        var armed = false
        val service = service(source, progress = { ShadowSyncProgress.IDLE }, noteSelfSpendBroadcast = { armed = true })

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertFalse(armed)
    }

    // ── observeWalletShieldingAvailable: the LIVE funding gate ────────────

    @Test
    fun observeWalletShieldingAvailable_reDerivesGate_perProgressEmission() = runBlocking {
        val source = readySource()
        // A progress feed that starts closed (IDLE → engine not running),
        // then emits a caught-up scan — the SDK filter scan reaching the
        // tip while a screen is already open.
        val progressFeed = MutableStateFlow(ShadowSyncProgress.IDLE)
        val service = service(source, progress = { progressFeed.value }, progressFlow = progressFeed)

        // Subscribe first (UNDISPATCHED runs the collector to its first
        // suspension, so it has already emitted the initial closed state
        // before we move the feed) — no re-subscription happens after.
        val seen = mutableListOf<Boolean>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            service.observeWalletShieldingAvailable().take(2).collect { seen.add(it) }
        }

        // The SDK filter scan catches up to the tip while collection is live.
        progressFeed.value = caughtUpProgress()
        job.join()

        // Closed first (funds-safe default), open once caught-up lands —
        // proving the gate is observed per emission, not snapshotted once.
        assertEquals(listOf(false, true), seen)
    }

    @Test
    fun observeWalletShieldingAvailable_flagOff_staysClosed() = runBlocking {
        val source = readySource()
        val service = service(
            source, enabled = false, progressFlow = flowOf(caughtUpProgress())
        )
        // Even with a caught-up scan, the shielded flag being off keeps
        // the observed gate closed (inert).
        assertFalse(service.observeWalletShieldingAvailable().first())
    }

    // ── shieldFromWallet: staged-failure classification ───────────────────

    @Test
    fun shieldFromWallet_failureWithNewTrackedLock_isLockPendingRetry() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        // Before the attempt: no locks. After: the lock the failed attempt
        // broadcast (the Rust side tracks it before broadcasting).
        var funded = false
        source.shieldLocks = {
            if (funded) listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000)) else emptyList()
        }
        source.onFund = { funded = true; throw RuntimeException("transition timed out") }

        val result = service.shieldFromWallet(Dash.COIN)

        assertEquals(
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY),
            result
        )
    }

    // ── shieldFromWalletToAddress (External Send, Core → Shielded) ─────────

    // ── Identity Shielded moves (MO-1269) ────────────────────────────────────

    private val identityShieldedAddress = ByteArray(ORCHARD_RAW_ADDRESS_SIZE) { 7 }

    /** A ready source whose account-0 address is not the identity's (the fake prepares 7s). */
    private fun identityReadySource(balance: ShieldedIdentityBalance) = readySource().apply {
        defaultAddress = ByteArray(ORCHARD_RAW_ADDRESS_SIZE) { 3 }
        identityBalance = { balance }
    }

    private fun identityService(source: FakeSource, progress: () -> ShadowSyncProgress = { ShadowSyncProgress.IDLE }) =
        service(source, progress = progress, ownIdentityId = { flowOf(ownIdentityBase58) })

    /** A confirmed plan of 250 duffs into the own [to] balance, made on the bound wallet. */
    private fun move(to: SendBalance, walletIdHex: String = this.walletIdHex): ShieldedSpendPlan.Planned {
        useSdkWithdrawalCoreFeeRate()
        return plannedMoveForTest(to, 250_000L, walletIdHex = walletIdHex)
    }

    /** Every move out of [from], each with its own plan. */
    private suspend fun everySpend(
        service: ShieldedBalanceService,
        from: ShieldedPaySource,
        walletIdHex: String = this.walletIdHex
    ): List<SdkWriteResult<Unit>> = listOf(
        service.transferBetweenOwnShieldedAccounts(from, move(SendBalance.SHIELDED, walletIdHex)),
        service.withdrawOwnShieldedToCore(from, "yWithdrawTarget", move(SendBalance.CORE, walletIdHex)),
        service.unshieldOwnShieldedToPlatform(from, move(SendBalance.PLATFORM, walletIdHex)),
        service.topUpIdentityFromOwnShielded(from, identity32, move(SendBalance.IDENTITY, walletIdHex))
    )

    @Test
    fun ownShieldedMoves_spendExactlyTheConfirmedPlan_fromTheSourcesOwnAccount() = runBlocking {
        val identityAccount = IDENTITY_ACCOUNT + 2
        val sources = listOf(ShieldedPaySource.SHIELDED to 0, ShieldedPaySource.IDENTITY_SHIELDED to identityAccount)
        for ((from, account) in sources) {
            val source = identityReadySource(ShieldedIdentityBalance.Available(identityAccount, 9_000_000L))
            val service = identityService(source)

            for (result in everySpend(service, from)) assertTrue("$from $result", result is SdkWriteResult.Broadcast)

            assertEquals(
                listOf("transfer@$account", "withdraw@$account", "unshield@$account", "topUp@$account"),
                source.accountCalls
            )
            // The SDK gets the very plans confirmed: a withdrawal's gross, fee rate and digest included.
            assertEquals(
                listOf(SendBalance.SHIELDED, SendBalance.CORE, SendBalance.PLATFORM, SendBalance.IDENTITY)
                    .map { move(it).sdkPlan },
                source.spentPlans
            )
            assertEquals("yWithdrawTarget", source.lastCoreAddress)
            // To the other own account: account 0's default address, or the identity's prepared one.
            val expected = if (from == ShieldedPaySource.SHIELDED) {
                identityShieldedAddress
            } else {
                ByteArray(ORCHARD_RAW_ADDRESS_SIZE) { 3 }
            }
            assertArrayEquals(expected, source.lastRecipientRaw43)
        }
    }

    @Test
    fun ownShieldedMoves_aPlanThatNoLongerHolds_isNotBroadcast_onceAndNamed() = runBlocking {
        for (from in ShieldedPaySource.entries) {
            val source = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000_000L))
            val changed = { throw DashSdkError.PlatformWallet.ShieldedPlanChanged("moved") }
            source.onTransfer = changed
            source.onUnshield = changed
            source.onWithdraw = changed
            source.onIdentityTopUpFromAccount = changed
            for (result in everySpend(identityService(source), from)) {
                assertTrue("$from $result", result is SdkWriteResult.NotBroadcast)
                assertEquals(REASON_SHIELDED_PLAN_CHANGED, (result as SdkWriteResult.NotBroadcast).reason)
                assertEquals(NotSentReason.BALANCE_CHANGED, notSentReasonFor(result))
            }
            assertEquals("$from: one attempt each", 4, source.broadcastCalls)
        }
    }

    @Test
    fun ownShieldedMoves_anUnconfirmedSpend_isAmbiguous() = runBlocking {
        val source = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000_000L))
        source.onUnshield = { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("maybe") }
        val result = identityService(source)
            .unshieldOwnShieldedToPlatform(ShieldedPaySource.SHIELDED, move(SendBalance.PLATFORM))
        assertTrue("$result", result is SdkWriteResult.Ambiguous)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun ownShieldedMoves_aPlanOfAnotherKind_orOfAnotherWallet_reachesNoSdkCall() = runBlocking {
        val source = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000_000L))
        val service = identityService(source)
        for (from in ShieldedPaySource.entries) {
            for (result in everySpend(service, from, walletIdHex = "cd".repeat(32))) {
                assertTrue("$from $result", result is SdkWriteResult.NotBroadcast)
            }
            val unshield = move(SendBalance.PLATFORM)
            val transfer = move(SendBalance.SHIELDED)
            for (result in listOf(
                service.transferBetweenOwnShieldedAccounts(from, unshield),
                service.withdrawOwnShieldedToCore(from, "yWithdrawTarget", unshield),
                service.unshieldOwnShieldedToPlatform(from, transfer),
                service.topUpIdentityFromOwnShielded(from, identity32, transfer)
            )) {
                assertTrue("$from $result", result is SdkWriteResult.NotBroadcast)
            }
        }
        assertEquals(0, source.broadcastCalls)
        assertTrue("no destination held for a refused plan", service.heldSelfPaymentAddressHashes().isEmpty())
    }

    @Test
    fun ownShieldedUnshield_holdsItsOwnPlatformDestination_whateverTheOutcome() = runBlocking {
        for (from in ShieldedPaySource.entries) {
            for (refused in listOf(false, true)) {
                val balance = ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000_000L)
                val source = identityReadySource(balance).apply {
                    platformRows = listOf(
                        FakeSource.Row("tdash1rowa", 0, hex20(0xA)),
                        FakeSource.Row("tdash1rowb", 1, hex20(0xB))
                    )
                }
                if (refused) source.onUnshield = { throw DashSdkError.PlatformWallet.ShieldedPlanChanged("moved") }
                val service = identityService(source)
                service.unshieldOwnShieldedToPlatform(from, move(SendBalance.PLATFORM))
                // Never the advertised row, and never released.
                assertEquals("tdash1rowb", source.lastPlatformTarget)
                assertEquals(setOf(hex20(0xB)), service.heldSelfPaymentAddressHashes())
                assertEquals("tdash1rowa", service.platformReceiveAddress())
            }
        }
    }

    @Test
    fun planShieldedSpend_passesTheKindAndTheWithdrawalsCoreFeeRate() = runBlocking {
        val source = readySource()
        val service = service(source)
        assertTrue(service.ensureShieldedReady())
        service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkSweepAll)
        service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkSweepAll, ShieldedSpendKind.Unshield)
        service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkSweepAll, ShieldedSpendKind.Withdrawal, 144)
        assertEquals(
            listOf(
                ShieldedSpendKind.Transfer to null,
                ShieldedSpendKind.Unshield to null,
                ShieldedSpendKind.Withdrawal to 144
            ),
            source.planKinds
        )
    }

    @Test
    fun identityShieldedMoves_intoIt_useTheAccountTheSdkReportsForTheIdentity() = runBlocking {
        val account = IDENTITY_ACCOUNT + 2
        val source = identityReadySource(ShieldedIdentityBalance.Available(account, 9_000_000L))
        val service = identityService(source)
        val amount = Dash(250)
        assertTrue(service.shieldFromCreditsToIdentityShielded(amount, walletIdHex) is SdkWriteResult.Broadcast)
        val fromIdentity = service.shieldFromIdentityToIdentityShielded(identity32, amount, walletIdHex)
        assertTrue(fromIdentity is SdkWriteResult.Broadcast)
        assertEquals(listOf("shield@$account", "shieldFromIdentity@$account"), source.accountCalls)
        assertEquals(250_000L, source.lastAmountCredits)
    }

    @Test
    fun identityShieldedMoves_withAnAccountNotProved_orNoIdentity_areNotBroadcast() = runBlocking {
        suspend fun everyMove(service: ShieldedBalanceService): List<SdkWriteResult<*>> =
            everySpend(service, ShieldedPaySource.IDENTITY_SHIELDED) + listOf(
                service.transferBetweenOwnShieldedAccounts(
                    ShieldedPaySource.SHIELDED, move(SendBalance.IDENTITY_SHIELDED)
                ),
                service.shieldFromCreditsToIdentityShielded(Dash(250), walletIdHex),
                service.shieldFromIdentityToIdentityShielded(identity32, Dash(250), walletIdHex),
                service.shieldFromWalletToIdentityShielded(Dash.COIN, walletIdHex)
            )
        // Not proved in this session: never a guessed account, for a spend or a move into it.
        val unverified = identityReadySource(ShieldedIdentityBalance.Unverified)
        val unverifiedService = identityService(unverified)
        for (result in everyMove(unverifiedService)) assertTrue("$result", result is SdkWriteResult.NotBroadcast)
        // The paying account is proved before a destination is held.
        assertTrue(unverifiedService.heldSelfPaymentAddressHashes().isEmpty())
        // The SDK not running: nothing to read the account from.
        val stopped = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L)).apply { sdkRunning = false }
        for (result in everyMove(identityService(stopped))) assertTrue("$result", result is SdkWriteResult.NotBroadcast)
        // No registered identity.
        val noIdentity = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L))
        for (result in everyMove(service(noIdentity))) assertTrue("$result", result is SdkWriteResult.NotBroadcast)
        // An account outside the identity range is never spent or credited.
        val ordinary = identityReadySource(ShieldedIdentityBalance.Available(0, 1L))
        for (result in everyMove(identityService(ordinary))) assertTrue("$result", result is SdkWriteResult.NotBroadcast)
        for (source in listOf(unverified, stopped, noIdentity, ordinary)) {
            assertEquals(0, source.broadcastCalls)
            assertEquals(0, source.fundCalls)
        }
    }

    @Test
    fun identityShieldedMoves_aSpendNeedsTheLedger_aMoveIntoItOnlyTheProvedAccount() = runBlocking {
        val source = identityReadySource(ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT))
        val service = identityService(source)
        // Spends select the account's notes: refused while its ledger is not established.
        for (result in everySpend(service, ShieldedPaySource.IDENTITY_SHIELDED)) {
            assertTrue("$result", result is SdkWriteResult.NotBroadcast)
        }
        assertTrue(source.accountCalls.isEmpty())
        // A move into it only needs the proved account.
        assertTrue(
            service.transferBetweenOwnShieldedAccounts(
                ShieldedPaySource.SHIELDED, move(SendBalance.IDENTITY_SHIELDED)
            ) is SdkWriteResult.Broadcast
        )
        assertTrue(service.shieldFromCreditsToIdentityShielded(Dash(250), walletIdHex) is SdkWriteResult.Broadcast)
        assertEquals(listOf("transfer@0", "shield@$IDENTITY_ACCOUNT"), source.accountCalls)
    }

    @Test
    fun identityShieldedMoves_otherWallet_orAnIdentityAddressThatIsAccountZerosOwn_areNotBroadcast() = runBlocking {
        val source = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 9_000_000L))
        val service = identityService(source)
        val otherWallet = service.shieldFromWalletToIdentityShielded(Dash.COIN, "cd".repeat(32))
        assertTrue(otherWallet is SdkWriteResult.NotBroadcast)
        // Account 0's address is never the identity's: a transfer into it would stay in account 0.
        source.defaultAddress = identityShieldedAddress
        assertTrue(
            service.transferBetweenOwnShieldedAccounts(
                ShieldedPaySource.SHIELDED, move(SendBalance.IDENTITY_SHIELDED)
            ) is SdkWriteResult.NotBroadcast
        )
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun shieldFromWalletToIdentityShielded_paysTheIdentitysPreparedAddress() = runBlocking {
        val source = identityReadySource(ShieldedIdentityBalance.Unavailable(IDENTITY_ACCOUNT))
        val service = identityService(source, progress = { caughtUpProgress() })

        val result = service.shieldFromWalletToIdentityShielded(Dash.COIN, walletIdHex)

        assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED), result)
        assertArrayEquals(identityShieldedAddress, source.lastFundRecipient)
        assertEquals(Dash.COIN.duffs, source.lastFundAmountDuffs)
    }

    @Test
    fun shieldFromWalletToIdentityShielded_lockOut_completesAutomatically_onlyWithTrackedLockEvidence() = runBlocking {
        for (tracked in listOf(true, false)) {
            val source = identityReadySource(ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L))
            val service = identityService(source, progress = { caughtUpProgress() })
            var funded = false
            source.shieldLocks = {
                listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000)).filter { funded && tracked }
            }
            source.onFund = { funded = true; throw RuntimeException("transition timed out") }

            val result = service.shieldFromWalletToIdentityShielded(Dash.COIN, walletIdHex)

            if (tracked) {
                // The own account, as account 0: the sweep completes the tracked lock into it.
                assertEquals(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY), result)
            } else {
                assertTrue("$result", result is SdkWriteResult.Ambiguous)
            }
        }
    }

    @Test
    fun shieldFromWalletToAddress_paysTheExternalRecipient_notTheOwnAddress() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        val result = service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, walletIdHex)

        // No tracked lock to identify: still COMPLETED, without a txid.
        assertEquals(SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.COMPLETED, null)), result)
        assertArrayEquals(recipientRaw43, source.lastFundRecipient)
        assertEquals(Dash.COIN.duffs, source.lastFundAmountDuffs)
    }

    @Test
    fun shieldFromWalletToAddress_completed_reportsTheNewLocksDisplayTxId_notAnEarlierLock() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        val earlier = PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000)
        val built = PendingWalletShieldLock("bb".repeat(32) + ":1", 1, 100_000)
        var funded = false
        source.shieldLocks = { if (funded) listOf(earlier, built) else listOf(earlier) }
        source.onFund = { funded = true }

        val result = service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, walletIdHex)

        assertEquals(
            SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.COMPLETED, "bb".repeat(32))),
            result
        )
    }

    @Test
    fun shieldFromWalletToAddress_otherWallet_isNotBroadcast_beforeFunding() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        val result = service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, "cd".repeat(32))

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
    }

    @Test
    fun shieldFromWalletToAddress_lockOut_stageBMayHaveSubmitted_isAmbiguous() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        var funded = false
        source.shieldLocks = {
            if (funded) listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000)) else emptyList()
        }
        source.onFund = { funded = true; throw RuntimeException("transition timed out") }

        // The self-shield calls this SHIELD_PENDING_RETRY; to an external recipient the
        // timed-out Type 18 may have paid them, so "it comes back to you" is not known.
        val result = service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, walletIdHex)

        assertTrue(result is SdkWriteResult.Ambiguous)
    }

    @Test
    fun shieldFromWalletToAddress_lockOut_stageBDefinitivelyRejected_isPendingRetry_resumedToOwnAddress() =
        runBlocking {
            val source = readySource()
            val service = service(source, progress = { caughtUpProgress() })
            var funded = false
            source.shieldLocks = {
                if (funded) listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000)) else emptyList()
            }
            source.onFund = { funded = true; throw DashSdkError.InvalidParameter("shield transition rejected") }

            val result = service.shieldFromWalletToAddress(recipientAddress, Dash.COIN, walletIdHex)
            // A lock that did not pay the recipient carries no txid.
            assertEquals(
                SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY, null)),
                result
            )

            // The sweep finishes the externally-addressed lock to the SENDER's own address.
            assertEquals(1, service.resumePendingWalletShields())
            assertArrayEquals(source.defaultAddress, source.lastResumeRecipient)
            assertFalse(recipientRaw43.contentEquals(source.lastResumeRecipient))
        }

    @Test
    fun shieldFromWalletToAddress_malformedAddress_isNotBroadcast() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        val result = service.shieldFromWalletToAddress("tdash1notanaddress", Dash.COIN, walletIdHex)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
    }

    @Test
    fun shieldFromWallet_definitiveRejection_noNewLock_isNotBroadcast() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.onFund = { throw DashSdkError.InvalidParameter("insufficient funds") }

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
    }

    @Test
    fun shieldFromWallet_unknownFailure_noNewLock_isAmbiguous() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.onFund = { throw RuntimeException("connection reset") }

        // The persistence bridge is async: no row is NOT proof of no
        // broadcast — must stay Ambiguous, never NotBroadcast.
        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.Ambiguous)
    }

    @Test
    fun shieldFromWallet_preexistingLock_doesNotMaskDefinitiveRejection() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        // A lock from an EARLIER interrupted attempt exists before this
        // call — it must not be misread as this call's evidence.
        source.shieldLocks = { listOf(PendingWalletShieldLock("bb".repeat(32) + ":1", 2, 5_000)) }
        source.onFund = { throw DashSdkError.InvalidParameter("bad params") }

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
    }

    @Test
    fun shieldFromWallet_unreadableLockStateBefore_refusesToSpend() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = { throw RuntimeException("db closed") }

        assertTrue(service.shieldFromWallet(Dash.COIN) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.fundCalls)
    }

    // ── The staged-retry sweep ────────────────────────────────────────────

    @Test
    fun resumeSweep_resumesOnlyUnconsumedLocks_withReversedTxid() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        val txidDisplayHex = (1..32).joinToString("") { "%02x".format(it) }
        source.shieldLocks = {
            listOf(
                PendingWalletShieldLock("$txidDisplayHex:2", 1, 100_000), // Broadcast → resumable
                PendingWalletShieldLock("cc".repeat(32) + ":0", 4, 100_000) // Consumed → skipped
            )
        }

        assertEquals(1, service.resumePendingWalletShields())
        assertEquals(1, source.resumeCalls)

        val (txid, vout) = source.resumedOutPoints.single()
        assertEquals(2, vout)
        // Display hex is byte-reversed from the raw wire-order txid.
        assertArrayEquals(ByteArray(32) { (32 - it).toByte() }, txid)
        assertArrayEquals(source.defaultAddress, source.lastResumeRecipient)
    }

    /**
     * An interrupted External Send to someone else's Shielded address: the SDK recorded that
     * payee on the lock and refuses any other recipient on resume, so both the automatic
     * sweep and the user retry resume to the recorded payee — never the sender's default
     * address, which is not needed (here it cannot even be read). Nothing is announced as a
     * completed transfer into the user's own shielded balance.
     */
    @Test
    fun resumeSweep_resumesToTheRecordedThirdPartyRecipient() = runBlocking {
        val payee = ByteArray(43) { 0x55 }
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = {
            listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000, shieldedRecipientRaw43 = payee))
        }
        val default = requireNotNull(source.defaultAddress)
        source.defaultAddress = null // a lookup would now fail the old sweep outright
        val announced = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined) { service.walletShieldResumed.collect { announced += it } }

        assertEquals(1, service.resumePendingWalletShields())
        assertArrayEquals(payee, source.lastResumeRecipient)

        source.onResume = { _, _ -> }
        assertEquals(1, service.resumePendingWalletShieldsOnUserRequest())
        assertEquals(2, source.resumeCalls)
        assertArrayEquals(payee, source.lastResumeRecipient)
        assertFalse(payee.contentEquals(default))
        assertTrue("a payment to a payee is not an own-pool completion", announced.isEmpty())
        collector.cancel()
    }

    /** A lock tracked before the SDK recorded recipients carries none: it resumes to the default address. */
    @Test
    fun resumeSweep_legacyLockWithoutRecordedRecipient_resumesToTheDefaultAddress() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = {
            listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000, shieldedRecipientRaw43 = null))
        }
        val announced = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined) { service.walletShieldResumed.collect { announced += it } }

        assertEquals(1, service.resumePendingWalletShields())
        assertArrayEquals(source.defaultAddress, source.lastResumeRecipient)
        assertEquals(listOf(1), announced)
        collector.cancel()
    }

    /** A recorded recipient equal to the wallet's own default address is an own-pool completion. */
    @Test
    fun resumeSweep_recordedOwnRecipient_isAnnounced() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        val own = requireNotNull(source.defaultAddress).copyOf()
        source.shieldLocks = {
            listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000, shieldedRecipientRaw43 = own))
        }
        val announced = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined) { service.walletShieldResumed.collect { announced += it } }

        assertEquals(1, service.resumePendingWalletShields())
        assertArrayEquals(own, source.lastResumeRecipient)
        assertEquals(listOf(1), announced)
        collector.cancel()
    }

    /**
     * MO-1269: an interrupted Core → Identity Shielded transfer resumes to the identity account's
     * address the SDK recorded on the lock, and its completion is announced as an own-pool one
     * once the running SDK reports that address as the identity's. Unknown (the account not
     * proved, a failed read, no identity): not announced, as before — never guessed.
     */
    @Test
    fun resumeSweep_recordedIdentityShieldedRecipient_isAnnounced_onlyWhenTheSdkSaysSo() = runBlocking {
        val identityAddress = ByteArray(43) { 0x66 }
        for ((case, setUp) in listOf<Pair<String, (FakeSource) -> Unit>>(
            "proved" to { it.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L) } },
            "unverified" to { it.identityBalance = { ShieldedIdentityBalance.Unverified } },
            "read fails" to {
                it.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L) }
                it.accountAddressFailure = IllegalStateException("busy")
            },
            "other account" to { it.identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT + 1, 1L) } }
        )) {
            val source = readySource()
            setUp(source)
            source.accountAddresses[IDENTITY_ACCOUNT] = identityAddress
            source.accountAddresses[IDENTITY_ACCOUNT + 1] = ByteArray(43) { 0x77 }
            val service = service(source, progress = { caughtUpProgress() }, ownIdentityId = { flowOf(ownIdentityBase58) })
            source.shieldLocks = {
                listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000, shieldedRecipientRaw43 = identityAddress.copyOf()))
            }
            val announced = mutableListOf<Int>()
            val collector = launch(Dispatchers.Unconfined) { service.walletShieldResumed.collect { announced += it } }

            assertEquals(case, 1, service.resumePendingWalletShields())
            assertArrayEquals(case, identityAddress, source.lastResumeRecipient)
            assertEquals(case, if (case == "proved") listOf(1) else emptyList<Int>(), announced)
            collector.cancel()
        }
        // No registered identity: not announced.
        val noIdentity = readySource().apply {
            accountAddresses[IDENTITY_ACCOUNT] = identityAddress
            identityBalance = { ShieldedIdentityBalance.Available(IDENTITY_ACCOUNT, 1L) }
            shieldLocks = { listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 100_000, shieldedRecipientRaw43 = identityAddress)) }
        }
        val service = service(noIdentity, progress = { caughtUpProgress() })
        val announced = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined) { service.walletShieldResumed.collect { announced += it } }
        assertEquals(1, service.resumePendingWalletShields())
        assertTrue(announced.isEmpty())
        collector.cancel()
    }

    @Test
    fun resumeSweep_isolatesPerLockFailures() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = {
            listOf(
                PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 1),
                PendingWalletShieldLock("bb".repeat(32) + ":0", 2, 1)
            )
        }
        source.onResume = { txid, _ ->
            if (txid[0] == 0xaa.toByte()) throw RuntimeException("still no chainlock")
        }

        // The first lock fails, the second still resumes.
        assertEquals(1, service.resumePendingWalletShields())
        assertEquals(2, source.resumeCalls)
    }

    @Test
    fun resumeSweep_capsAttemptsPerOutpointPerProcess() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = { listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 1)) }
        source.onResume = { _, _ -> throw RuntimeException("permanently stuck") }

        repeat(5) { assertEquals(0, service.resumePendingWalletShields()) }

        // 3 attempts max per process, later sweeps skip the outpoint.
        assertEquals(3, source.resumeCalls)
    }

    @Test
    fun resumeSweep_userRequestGetsOneAttemptPastTheBudget() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        source.shieldLocks = { listOf(PendingWalletShieldLock("aa".repeat(32) + ":0", 1, 1)) }
        source.onResume = { _, _ -> throw RuntimeException("no chainlock yet") }
        repeat(4) { assertEquals(0, service.resumePendingWalletShields()) }
        assertEquals(3, source.resumeCalls)

        // Connectivity is back and the user taps Try again: one real attempt.
        source.onResume = { _, _ -> }
        assertEquals(1, service.resumePendingWalletShieldsOnUserRequest())
        assertEquals(4, source.resumeCalls)
        // Unattended sweeps stay capped.
        service.resumePendingWalletShields()
        assertEquals(4, source.resumeCalls)
    }

    /**
     * SDK `AssetLockStatus` discriminants (AssetLockEntity.statusRaw): every
     * status but Consumed (4) is still recoverable. RecoveredFromChain (5)
     * is what the chainlock promotion writes for a ChainLocked lock nothing
     * live is completing — it must stay pending, not drop out of `0..3`.
     */
    @Test
    fun pendingWalletShieldLock_everyStatusButConsumedIsResumable() {
        for (status in listOf(0, 1, 2, 3, 5)) {
            val lock = PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, coinJoinFunded = true)
            assertTrue("status $status", lock.resumable)
            assertTrue("status $status", lock.pendingCoinJoinDrain)
        }
        val consumed = PendingWalletShieldLock("aa".repeat(32) + ":0", 4, 1, coinJoinFunded = true)
        assertFalse(consumed.resumable)
        assertFalse(consumed.pendingCoinJoinDrain)
        // Platform reported a FINAL lock consumed (unauthenticated): still pending, its retries
        // stop, and — its inputs final on L1 — it no longer blocks a FRESH drain.
        for (status in listOf(2, 3, 5)) {
            val reported = PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, true, platformConsumed = true)
            assertTrue("status $status", reported.resumable)
            assertTrue("status $status", reported.pendingCoinJoinDrain)
            assertTrue("status $status", reported.retrySuppressed)
            assertFalse("status $status", reported.blocksFreshDrain)
            assertFalse("status $status: no wedged cutover", reported.blocksCutover)
            val unreported = PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, true)
            assertTrue("status $status", unreported.blocksFreshDrain)
        }
        // A not-yet-final lock stays pending and retried whatever was reported.
        for (status in listOf(0, 1)) {
            val reported = PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, true, platformConsumed = true)
            assertTrue("status $status", reported.resumable)
            assertFalse("status $status", reported.retrySuppressed)
            assertTrue("status $status", reported.blocksFreshDrain)
            assertTrue("status $status", reported.blocksCutover)
        }
        assertFalse(PendingWalletShieldLock("aa".repeat(32) + ":0", 2, 1, true).retrySuppressed)
        // Cutover evidence keeps the 0..3 semantics: 5 never blocks it.
        assertEquals(
            listOf(true, true, true, true, false, false),
            (0..5).map { PendingWalletShieldLock("aa".repeat(32) + ":0", it, 1).blocksCutover }
        )
    }

    /**
     * A status this build does not know (a newer SDK's row after a downgrade, or a
     * corrupted one) is PENDING, never terminal: only Consumed (4) is. It stays
     * pending even after a Platform already-consumed record, blocks a CoinJoin drain
     * (funding known or unknown) and the cutover, and is never counted as recovered.
     */
    @Test
    fun pendingWalletShieldLock_unknownStatusIsPendingNotTerminal() {
        for (status in unknownLockStatuses) {
            for (funded in listOf(true, null)) {
                for (reported in listOf(false, true)) {
                    val label = "status $status, funded $funded, platformConsumed $reported"
                    val lock = PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, funded, reported)
                    assertTrue(label, lock.resumable)
                    assertTrue(label, lock.pendingCoinJoinDrain)
                    assertTrue(label, lock.blocksCutover)
                    assertFalse(label, lock.retrySuppressed)
                    assertTrue(label, lock.blocksFreshDrain)
                }
            }
            // A BIP44-funded unknown lock still never blocks the CoinJoin drain.
            assertFalse(PendingWalletShieldLock("aa".repeat(32) + ":0", status, 1, false).pendingCoinJoinDrain)
        }
        val consumed = PendingWalletShieldLock("aa".repeat(32) + ":0", ASSET_LOCK_STATUS_CONSUMED, 1, true)
        assertFalse(consumed.resumable)
        assertFalse(consumed.blocksCutover)
    }

    /** Statuses outside the SDK's 0..5 `AssetLockStatus`. */
    private val unknownLockStatuses = listOf(-1, 6, 7, 42, Int.MAX_VALUE)

    /** The service counts an unknown-status CoinJoin lock as pending everywhere, never as recovered (5). */
    @Test
    fun mixedFundsShield_unknownStatusCoinJoinLockBlocksADrainAndTheCutover() = runBlocking {
        for (status in unknownLockStatuses) {
            val source = readySource()
            val service = service(source, progress = { caughtUpProgress() })
            val lockA = "02".repeat(32) + ":0"
            source.shieldLocks = { listOf(PendingWalletShieldLock(lockA, status, 84_997_634L, coinJoinFunded = true)) }
            source.onResume = { _, _ -> throw RuntimeException("SDK error: unknown lock status") }
            assertTrue("status $status", service.ensureShieldedReady())
            assertEquals("status $status", 1, service.pendingCoinJoinShieldLockCount())
            assertEquals("status $status", 0, service.recoveredCoinJoinShieldLockCount())
            assertEquals("status $status", 1, service.pendingWalletShieldLockCount())
            assertEquals(
                "status $status",
                SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY),
                service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
            )
            assertEquals("status $status: no second drain", 0, source.accountFundCalls)
        }
    }

    /**
     * The CoinJoin drain is pinned to the migration's wallet: a runtime bound to another
     * wallet, or one that rebinds between the preflight and the drain (here: stopped under the
     * shield mutex), is a NotBroadcast before the submission checkpoint — nothing drained.
     */
    @Test
    fun mixedFundsShield_spendsOnlyFromTheExpectedWallet() = runBlocking {
        val other = readySource()
        var checkpointed = false
        val wrongWallet = service(other, progress = { caughtUpProgress() })
            .shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", "cd".repeat(32)) { checkpointed = true }
        assertTrue(wrongWallet is SdkWriteResult.NotBroadcast)
        assertFalse(checkpointed)
        assertEquals(0, other.accountFundCalls)

        val source = readySource()
        lateinit var rebinding: ShieldedBalanceServiceImpl
        rebinding = service(source, progress = { caughtUpProgress() }, ensureL1SpvRunning = {
            rebinding.stop()
            true
        })
        val rebound = rebinding.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) {
            checkpointed = true
        }
        assertTrue(rebound is SdkWriteResult.NotBroadcast)
        assertFalse(checkpointed)
        assertEquals(0, source.accountFundCalls)
    }

    /**
     * Reset Wallet forgets the per-process resume budget: the next wallet (here the
     * same seed restored, so the same outpoint) gets its full budget, not the wiped
     * wallet's exhausted one.
     */
    @Test
    fun resetForWalletWipe_nextWalletGetsAFullResumeBudget() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        val lockA = "02".repeat(32) + ":0"
        source.shieldLocks = { listOf(PendingWalletShieldLock(lockA, 2, 84_997_634L, coinJoinFunded = true)) }
        source.onResume = { _, _ -> throw RuntimeException("SDK error: cannot decode consensus error") }
        repeat(4) { service.resumePendingWalletShields() }
        assertEquals("capped at 3 attempts", 3, source.resumeCalls)

        service.resetForWalletWipe()
        repeat(4) { service.resumePendingWalletShields() }
        assertEquals("a fresh budget of 3", 6, source.resumeCalls)
    }

    /**
     * Field failure (build 41): CoinJoin lock A is IS/Chain-locked (later
     * RecoveredFromChain) but its Platform transition keeps failing, the
     * per-process resume budget is spent, and new CoinJoin coins arrive. A
     * second shield must not drain them: A stays a pending CoinJoin lock,
     * blocks the drain, and only the user's Try again resumes A once more.
     */
    @Test
    fun mixedFundsShield_unresolvedCoinJoinLockPastTheResumeBudgetBlocksASecondDrain() = runBlocking {
        for (status in listOf(2, 3, 5)) {
            val source = readySource()
            val service = service(source, progress = { caughtUpProgress() })
            val lockA = "02".repeat(32) + ":0"
            source.shieldLocks = { listOf(PendingWalletShieldLock(lockA, status, 84_997_634L, coinJoinFunded = true)) }
            source.onResume = { _, _ -> throw RuntimeException("SDK error: cannot decode consensus error") }
            repeat(4) { assertEquals("status $status", 0, service.resumePendingWalletShields()) }
            assertEquals("status $status: capped at 3 attempts", 3, source.resumeCalls)

            assertEquals("status $status", 1, service.pendingCoinJoinShieldLockCount())
            // Cutover evidence: 0..3 only (a historical 5 must never block a cutover).
            assertEquals("status $status", if (status == 5) 0 else 1, service.pendingWalletShieldLockCount())
            assertEquals(
                "status $status",
                SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY),
                service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
            )
            assertEquals("status $status: no second drain", 0, source.accountFundCalls)
            assertEquals("status $status", 0, source.fundCalls)

            // Try again: lock A only, one attempt past the budget.
            assertEquals("status $status", 0, service.resumePendingWalletShieldsOnUserRequest())
            assertEquals("status $status", 4, source.resumeCalls)
            assertTrue("status $status", source.resumedOutPoints.all { it.first.all { b -> b == 0x02.toByte() } })
            assertEquals("status $status", 0, source.accountFundCalls)
        }
    }

    /**
     * Platform answers a status-5 CoinJoin lock's resume with the typed
     * already-consumed signal (the SDK keeps it at 5, non-terminal): that one
     * round trip records it durably and stops the AUTOMATIC sweeps' retries — in
     * this process and after a restart. The answer is unauthenticated, so the lock
     * STAYS pending in the strict count, and an explicit user retry still re-asks
     * (the same lock, nothing new built; the same answer keeps it suppressed); as
     * a stranger (inputs final on L1) it no longer blocks a fresh drain.
     */
    @Test
    fun resumeSweep_alreadyConsumedStatus5LockStopsAutomaticRetriesAndUnblocksTheDrain() = runBlocking {
        val failures = listOf<(String) -> Throwable>(
            { DashSdkError.PlatformWallet.AssetLockAlreadyConsumed(it) },
            // Wrapped by the JNI: matched down the cause chain.
            { RuntimeException("resume failed", DashSdkError.PlatformWallet.AssetLockAlreadyConsumed(it)) }
        )
        for ((i, failure) in failures.withIndex()) {
            for (userRequested in listOf(false, true)) {
                val label = "failure $i, userRequested $userRequested"
                val consumed = ConsumedStore()
                val source = readySource()
                val lockA = "02".repeat(32) + ":0"
                source.shieldLocks = { listOf(PendingWalletShieldLock(lockA, 5, 84_997_634L, coinJoinFunded = true)) }
                source.onResume = { _, _ -> throw failure("asset lock $lockA already consumed") }
                val service = service(source, consumed = consumed, progress = { caughtUpProgress() })
                assertTrue(label, service.ensureShieldedReady())
                assertEquals(label, 1, service.pendingCoinJoinShieldLockCount())

                val resumed = if (userRequested) {
                    service.resumePendingWalletShieldsOnUserRequest()
                } else {
                    service.resumePendingWalletShields()
                }
                assertEquals(label, 0, resumed)
                assertEquals(label, setOf(lockA), consumed.value)
                assertEquals(label, 1, service.pendingCoinJoinShieldLockCount())
                // Not retried on later automatic sweeps.
                assertEquals(label, 0, service.resumePendingWalletShields())
                assertEquals(label, 1, source.resumeCalls)
                // An explicit retry re-asks; the same answer keeps it suppressed, nothing new built.
                assertEquals(label, 0, service.resumePendingWalletShieldsOnUserRequest())
                assertEquals(label, 2, source.resumeCalls)
                assertEquals(label, setOf(lockA), consumed.value)
                assertEquals(label, 0, service.unsuppressedCoinJoinShieldLockCount())
                assertEquals(label, 0, source.fundCalls)
                assertEquals(label, 0, source.accountFundCalls)

                // A new process (fresh service, same store) reads the record.
                val restarted = service(source, consumed = consumed, progress = { caughtUpProgress() })
                assertTrue(label, restarted.ensureShieldedReady())
                assertEquals(label, 1, restarted.pendingCoinJoinShieldLockCount())
                assertEquals(label, 0, restarted.unsuppressedCoinJoinShieldLockCount())
                // Its own migration still counts it, by txid.
                assertEquals(label, 1, restarted.unsuppressedCoinJoinShieldLockCount("02".repeat(32)))
                assertEquals(label, 0, restarted.unsuppressedCoinJoinShieldLockCount("03".repeat(32)))
                assertEquals(label, 0, restarted.recoveredCoinJoinShieldLockCount())
                assertEquals(label, 0, restarted.resumePendingWalletShields())
                assertEquals(label, 2, source.resumeCalls)
                // After the restart an explicit retry still re-asks.
                assertEquals(label, 0, restarted.resumePendingWalletShieldsOnUserRequest())
                assertEquals(label, 3, source.resumeCalls)
                assertEquals(label, 0, source.accountFundCalls)
                // The user's next shield drains the new coins instead of waiting on A.
                assertEquals(
                    label,
                    SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED),
                    restarted.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
                )
                assertEquals(label, 1, source.accountFundCalls)
            }
        }
    }

    /**
     * An explicit retry of a Platform-consumed lock that then LANDS (its row reaches Consumed):
     * resumed through the recovery call only, the record cleared, the lock no longer pending. A row
     * already Consumed has its stale record cleared by any sweep.
     */
    @Test
    fun resumeSweep_explicitRetryOfAPlatformConsumedLockThatLandsClearsTheRecord() = runBlocking {
        val lockA = "02".repeat(32) + ":0"
        val consumed = ConsumedStore().apply { value = setOf(lockA) }
        val source = readySource()
        var status = ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN
        source.shieldLocks = { listOf(PendingWalletShieldLock(lockA, status, 84_997_634L, coinJoinFunded = true)) }
        source.onResume = { _, _ -> status = ASSET_LOCK_STATUS_CONSUMED }
        val service = service(source, consumed = consumed, progress = { caughtUpProgress() })
        assertTrue(service.ensureShieldedReady())
        // Automatic: skipped.
        assertEquals(0, service.resumePendingWalletShields())
        assertEquals(0, source.resumeCalls)
        assertEquals(1, service.retrySuppressedShieldLockCount())
        // Explicit: resumed; it lands.
        assertEquals(1, service.resumePendingWalletShieldsOnUserRequest())
        assertEquals(0, service.retrySuppressedShieldLockCount())
        assertEquals(1, source.resumeCalls)
        assertEquals(emptySet<String>(), consumed.value)
        assertEquals(0, service.pendingCoinJoinShieldLockCount())
        assertEquals(0, source.fundCalls)
        assertEquals(0, source.accountFundCalls)

        // A stale record over a row that reached Consumed by itself: cleared, nothing resumed.
        val stale = ConsumedStore().apply { value = setOf(lockA, "05".repeat(32) + ":1") }
        val other = readySource()
        other.shieldLocks = {
            listOf(PendingWalletShieldLock(lockA, ASSET_LOCK_STATUS_CONSUMED, 84_997_634L, coinJoinFunded = true))
        }
        val swept = service(other, consumed = stale, progress = { caughtUpProgress() })
        assertTrue(swept.ensureShieldedReady())
        assertEquals(0, swept.resumePendingWalletShields())
        assertEquals(setOf("05".repeat(32) + ":1"), stale.value)
        assertEquals(0, other.resumeCalls)
    }

    /** Locks waiting on an explicit retry: any funding (BIP44 too), suppressed and pending only. */
    @Test
    fun retrySuppressedShieldLockCount_countsEveryFundingButOnlySuppressedPendingLocks() = runBlocking {
        val bip44 = "0b".repeat(32) + ":0"
        val coinJoin = "02".repeat(32) + ":0"
        val unanswered = "03".repeat(32) + ":0"
        val landed = "04".repeat(32) + ":0"
        val consumed = ConsumedStore().apply { value = setOf(bip44, coinJoin, landed) }
        val source = readySource()
        source.shieldLocks = {
            listOf(
                PendingWalletShieldLock(bip44, 3, 1L, coinJoinFunded = false),
                PendingWalletShieldLock(coinJoin, ASSET_LOCK_STATUS_RECOVERED_FROM_CHAIN, 1L, coinJoinFunded = true),
                PendingWalletShieldLock(unanswered, 2, 1L, coinJoinFunded = true),
                PendingWalletShieldLock(landed, ASSET_LOCK_STATUS_CONSUMED, 1L, coinJoinFunded = true)
            )
        }
        val service = service(source, consumed = consumed, progress = { caughtUpProgress() })
        assertTrue(service.ensureShieldedReady())
        assertEquals(2, service.retrySuppressedShieldLockCount())
    }

    /**
     * Any other resume failure — including the untyped "already completely
     * used" wording — proves nothing: the status-5 CoinJoin lock (e.g. live
     * lock A, whose transition never reached Platform) keeps blocking.
     */
    @Test
    fun resumeSweep_otherFailureKeepsAStatus5CoinJoinLockBlocking() = runBlocking {
        val failures = listOf(
            RuntimeException("SDK error: cannot decode consensus error"),
            RuntimeException("asset lock output 0 already completely used"),
            DashSdkError.PlatformWallet.AssetLockNotTracked("not tracked")
        )
        for (failure in failures) {
            val consumed = ConsumedStore()
            val source = readySource()
            source.shieldLocks = {
                listOf(PendingWalletShieldLock("02".repeat(32) + ":0", 5, 84_997_634L, coinJoinFunded = true))
            }
            source.onResume = { _, _ -> throw failure }
            val service = service(source, consumed = consumed, progress = { caughtUpProgress() })
            assertTrue(service.ensureShieldedReady())
            assertEquals(failure.message, 0, service.resumePendingWalletShieldsOnUserRequest())
            assertNull(failure.message, consumed.value)
            assertEquals(failure.message, 1, service.pendingCoinJoinShieldLockCount())
            assertEquals(failure.message, 1, service.unsuppressedCoinJoinShieldLockCount())
            assertEquals(
                failure.message,
                SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY),
                service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex)
            )
            assertEquals(failure.message, 0, source.accountFundCalls)
        }
        // An unreadable record never unblocks a lock it may list.
        val consumed = ConsumedStore().apply {
            value = setOf("02".repeat(32) + ":0")
            readFailure = java.io.IOException("unreadable preferences")
        }
        val source = readySource().apply {
            shieldLocks = { listOf(PendingWalletShieldLock("02".repeat(32) + ":0", 5, 1L, coinJoinFunded = true)) }
        }
        val unreadable = service(source, consumed = consumed)
        assertTrue(unreadable.ensureShieldedReady())
        assertEquals(1, unreadable.pendingCoinJoinShieldLockCount())
        assertEquals(1, unreadable.unsuppressedCoinJoinShieldLockCount())
    }

    /**
     * Restore/scan rebuilds every historical chain-locked shield top-up as
     * RecoveredFromChain (5). Those must never hold up the cutover — not even
     * before any resume could record them consumed — while live 0..3 locks
     * still do.
     */
    @Test
    fun cutoverEvidence_historicalStatus5LocksNeverBlock() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })
        assertTrue(service.ensureShieldedReady())
        source.shieldLocks = {
            listOf(
                PendingWalletShieldLock("aa".repeat(32) + ":0", 5, 1L, coinJoinFunded = false),
                PendingWalletShieldLock("bb".repeat(32) + ":1", 5, 1L),
                PendingWalletShieldLock("cc".repeat(32) + ":0", 4, 1L)
            )
        }
        assertEquals(0, service.pendingWalletShieldLockCount())
        val historical = source.shieldLocks()
        source.shieldLocks = { historical + PendingWalletShieldLock("dd".repeat(32) + ":0", 3, 1L) }
        assertEquals(1, service.pendingWalletShieldLockCount())
    }

    @Test
    fun resumeSweep_nothingPending_isCheap() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() })

        assertEquals(0, service.resumePendingWalletShields())
        assertEquals(1, source.lockQueries)
        assertEquals(0, source.resumeCalls)
    }

    // ── Pure helpers ──────────────────────────────────────────────────────

    @Test
    fun parseOutPointHex_parsesAndReversesToWireOrder() {
        val displayHex = (1..32).joinToString("") { "%02x".format(it) }
        val parsed = parseOutPointHex("$displayHex:7")
        assertNotNull(parsed)
        assertEquals(7, parsed!!.second)
        assertArrayEquals(ByteArray(32) { (32 - it).toByte() }, parsed.first)
    }

    @Test
    fun parseOutPointHex_rejectsMalformedInput() {
        assertNull(parseOutPointHex(""))
        assertNull(parseOutPointHex("aa:0"))
        assertNull(parseOutPointHex("zz".repeat(32) + ":0")) // not hex
        assertNull(parseOutPointHex("aa".repeat(32))) // no vout
        assertNull(parseOutPointHex("aa".repeat(32) + ":x"))
        assertNull(parseOutPointHex("aa".repeat(32) + ":-1"))
    }

    @Test
    fun ceilCreditsToDuffs_roundsUp() {
        assertEquals(0L, ceilCreditsToDuffs(0))
        assertEquals(1L, ceilCreditsToDuffs(1))
        assertEquals(1L, ceilCreditsToDuffs(1_000))
        assertEquals(2L, ceilCreditsToDuffs(1_001))
    }

    // ── Pure settlement gate ──────────────────────────────────────────────

    @Test
    fun spendsReflected_decisionTable() {
        val a = note(value = 1L, nullifierSeed = 1)
        val b = note(value = 2L, nullifierSeed = 2)
        val change = note(value = 3L, nullifierSeed = 3)
        val sent = ByteArray(32) { 0x55 }
        val now = 1_800_000_000_000L
        fun row(status: Int, createdAtMs: Long = now, nullifiers: ByteArray = ByteArray(0), cmxs: ByteArray = ByteArray(0)) =
            activity(
                entryId = 1, direction = 1, status = status, createdAtMs = createdAtMs,
                spentNullifiers = nullifiers, noteCmxs = cmxs
            )
        fun reflected(rows: List<ShieldedActivityEntity>, notes: List<ShieldedNoteEntity>, outgoing: List<ByteArray> = emptyList(), since: Long = 0L) =
            shieldedSpendsReflected(rows, notes, outgoing, since)
        val aSpent = a.copy(isSpent = true)

        assertTrue(reflected(emptyList(), listOf(a, b)))
        // input still unspent: Pending and Confirmed both close the gate; Failed doesn't
        assertFalse(reflected(listOf(row(0, nullifiers = a.nullifier)), listOf(a, b)))
        assertFalse(reflected(listOf(row(1, nullifiers = a.nullifier)), listOf(a, b)))
        assertTrue(reflected(listOf(row(2, nullifiers = a.nullifier, cmxs = change.cmx)), listOf(a, b)))
        // input spent, but the change output not stored yet: closed; stored: open
        assertFalse(reflected(listOf(row(1, nullifiers = a.nullifier, cmxs = change.cmx)), listOf(aSpent, b)))
        assertTrue(reflected(listOf(row(1, nullifiers = a.nullifier, cmxs = change.cmx)), listOf(aSpent, b, change)))
        // ... even when the change was spent again by a later spend
        assertTrue(reflected(listOf(row(1, nullifiers = a.nullifier, cmxs = change.cmx)), listOf(aSpent, b, change.copy(isSpent = true))))
        // every visible cmx must be known: a send counts once the scan recovers it as outgoing
        val transfer = row(1, nullifiers = a.nullifier, cmxs = sent + change.cmx)
        assertFalse(reflected(listOf(transfer), listOf(aSpent, change)))
        assertTrue(reflected(listOf(transfer), listOf(aSpent, change), outgoing = listOf(sent)))
        // a note-less shield: gated on its new note
        assertFalse(reflected(listOf(row(1, cmxs = change.cmx)), listOf(b)))
        assertTrue(reflected(listOf(row(1, cmxs = change.cmx)), listOf(b, change)))
        // concatenated nullifiers: any one still unspent closes it
        assertFalse(reflected(listOf(row(1, nullifiers = a.nullifier + b.nullifier)), listOf(b)))
        // rows before the since are ignored; at the since they count
        assertTrue(reflected(listOf(row(0, createdAtMs = now - 10, nullifiers = a.nullifier)), listOf(a), since = now - 9))
        assertFalse(reflected(listOf(row(0, createdAtMs = now - 9, nullifiers = a.nullifier)), listOf(a), since = now - 9))
        // Unknown (may still execute) closes it like Pending
        assertFalse(reflected(listOf(row(3, nullifiers = a.nullifier)), listOf(a)))
        // malformed lists are unreadable: closed
        assertFalse(reflected(listOf(row(1, nullifiers = ByteArray(33))), emptyList()))
        assertFalse(reflected(listOf(row(1, cmxs = ByteArray(31))), emptyList()))
    }

    // ── Fixtures ──────────────────────────────────────────────────────────

    private fun note(
        value: Long,
        isSpent: Boolean = false,
        nullifierSeed: Int = value.toInt(),
        accountIndex: Int = 0
    ) = ShieldedNoteEntity(
        nullifier = ByteArray(32) { nullifierSeed.toByte() },
        walletId = walletIdBytes,
        accountIndex = accountIndex,
        position = 0L,
        cmx = ByteArray(32) { (nullifierSeed + 100).toByte() },
        blockHeight = 1L,
        isSpent = isSpent,
        value = value,
        noteData = ByteArray(0)
    )

    private fun activity(
        entryId: Int,
        direction: Int,
        status: Int,
        amount: Long = 1_000L,
        createdAtMs: Long = 0L,
        memo: ByteArray = ByteArray(0),
        spentNullifiers: ByteArray = ByteArray(0),
        noteCmxs: ByteArray = ByteArray(0),
        kindTag: Int = 3,
        fee: Long = 0L,
        hasFee: Boolean = false,
        accountIndex: Int = 0,
        counterparty: ByteArray = ByteArray(0)
    ) = ShieldedActivityEntity(
        walletId = walletIdBytes,
        accountIndex = accountIndex,
        entryId = ByteArray(32).also { it[0] = entryId.toByte() },
        kindTag = kindTag,
        direction = direction,
        status = status,
        amount = amount,
        fee = fee,
        hasFee = hasFee,
        blockHeight = 0L,
        hasBlockHeight = false,
        createdAtMs = createdAtMs,
        memo = memo,
        noteCmxs = noteCmxs,
        spentNullifiers = spentNullifiers,
        counterparty = counterparty
    )

    private fun outgoing(cmx: ByteArray) = ShieldedOutgoingNoteEntity(
        walletId = walletIdBytes,
        accountIndex = 0,
        cmx = cmx,
        recipient = ByteArray(43),
        value = 1L,
        memo = ByteArray(0),
        blockHeight = 1L
    )

    /** Build a 36-byte on-chain text memo: LE u32 kind 1 + zero-padded UTF-8. */
    private fun textMemo(text: String): ByteArray {
        val out = ByteArray(36)
        out[0] = 1
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 32)
        bytes.copyInto(out, destinationOffset = 4)
        return out
    }

    // ── unprotected pending payment (review 1b15e950af15) ─────────────────

    @Test
    fun shieldFromWallet_refusedWhileAPendingPaymentIsUnprotected() = runBlocking {
        val source = readySource()
        val service = service(source, progress = { caughtUpProgress() }, freshFundingBlocked = { true })

        val result = service.shieldFromWallet(Dash.COIN)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertTrue(isPaymentStillConfirmingReason((result as SdkWriteResult.NotBroadcast).reason))
        assertEquals(0, source.fundCalls)
    }

    /**
     * The CoinJoin shield asks the gate again under the shared selection lock, before its
     * submission checkpoint: a payment exposed after the preflight refuses it with nothing
     * recorded as submitted and nothing built.
     */
    @Test
    fun mixedFundsShield_refusedUnderTheHoldBeforeTheCheckpoint() = runBlocking {
        val source = readySource()
        var asks = 0
        val service = service(source, progress = { caughtUpProgress() }, freshFundingBlocked = { ++asks > 1 })
        var checkpointed = false

        val result = service.shieldMixedFundsFromWallet(Dash.COIN, "m/9'/1'/4'/0'", walletIdHex) { checkpointed = true }

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertTrue(isPaymentStillConfirmingReason((result as SdkWriteResult.NotBroadcast).reason))
        assertFalse(checkpointed)
        assertEquals(0, source.accountFundCalls)
    }

    // ── Display hold (iOS hold rule) and freshness watchdog ─────────────

    /** A scoped service with the display-hold window and the watchdog wired for tests. */
    private fun holdingService(
        source: FakeSource,
        cfg: DashPayConfig,
        sweepScope: CoroutineScope,
        windowMs: Long = 60_000L,
        passResultGraceMs: Long = 200L,
        foreground: MutableStateFlow<Boolean> = MutableStateFlow(false),
        elapsedRealtime: () -> Long = { 0L },
        watchdogIntervalMs: Long = 60_000L,
        stopLockTimeoutMs: Long = ShieldedBalanceServiceImpl.STOP_LOCK_TIMEOUT_MS,
        forcedSyncDrainSliceMs: Long = ShieldedBalanceServiceImpl.FORCED_SYNC_DRAIN_SLICE_MS
    ) = ShieldedBalanceServiceImpl(
        source = source,
        dashPayConfig = cfg,
        shieldedDbPath = { dbPath },
        displayHrp = { hrp },
        sweepScope = sweepScope,
        fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock(),
        elapsedRealtime = elapsedRealtime,
        foreground = { foreground },
        watchdogIntervalMs = watchdogIntervalMs,
        displayHoldWindowMs = windowMs,
        passResultGraceMs = passResultGraceMs,
        displayReadRetryDelayMs = { 10L },
        stopLockTimeoutMs = stopLockTimeoutMs,
        forcedSyncDrainSliceMs = forcedSyncDrainSliceMs
    )

    private suspend fun ShieldedBalanceServiceImpl.awaitDisplayed(expected: Dash) {
        withTimeout(5_000) { observeDisplayedShieldedBalance().first { it == expected } }
    }

    private suspend fun ShieldedBalanceServiceImpl.readyAndShowing(source: FakeSource, credits: Long) {
        assertTrue(ensureShieldedReady())
        withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
        awaitDisplayed(creditsToDash(credits))
    }

    /**
     * The old contract blanked every display surface ("---"/"Syncing…") for the
     * whole reconciliation. Now the store's transient post-spend zero is held:
     * the display keeps the last balance (held = true) while the money path's
     * raw store reads zero, and the change note releases it at once.
     */
    @Test
    fun displayHold_keepsTheLastBalanceThroughATransientZero_andReleasesWhenTheStoreReadsAboveZero() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList() // the input is spent, the change not scanned yet
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            service.endExternalShieldedSpend(start)
            assertEquals(creditsToDash(inputNote.value), service.observeDisplayedShieldedBalance().first())
            assertEquals("the raw store is never held", Dash.ZERO, service.observeShieldedBalance().first())
            assertTrue(service.shieldedSpendReconciling.value)

            source.notesFlow.value = listOf(changeNote)
            service.awaitDisplayed(creditsToDash(changeNote.value))
            assertFalse(service.shieldedBalanceHeld.value)
            assertTrue("still reconciling: release did not wait for settlement", service.shieldedSpendReconciling.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** Nonzero intermediate readings are published at once, as on iOS: no hold. */
    @Test
    fun displayHold_aNonzeroIntermediateReading_publishesImmediately() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote, keptNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, preSpendCredits)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = listOf(keptNote)
            service.awaitDisplayed(creditsToDash(keptNote.value))
            assertFalse(service.shieldedBalanceHeld.value)
            service.endExternalShieldedSpend(start)
        } finally {
            sweepScope.cancel()
        }
    }

    /** A zero with no local reconciliation (another device spent, or an empty pool) shows at once. */
    @Test
    fun displayHold_aZeroWithoutALocalSpend_isNotHeld() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)

            source.notesFlow.value = emptyList()
            service.awaitDisplayed(Dash.ZERO)
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** No published balance yet (a fresh runtime that only ever read zero): nothing to hold. */
    @Test
    fun displayHold_withNoPreviousBalance_isNotHeld() = runBlocking {
        val source = readySource()
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, 0L)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            delay(200)
            assertFalse(service.shieldedBalanceHeld.value)
            assertEquals(Dash.ZERO, service.observeDisplayedShieldedBalance().first())
            service.endExternalShieldedSpend(start)
        } finally {
            sweepScope.cancel()
        }
    }

    /** A spend of everything settles at zero: settlement releases the hold to the zero. */
    @Test
    fun displayHold_releasesWhenTheReconciliationSettles() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            service.endExternalShieldedSpend(start)

            settleWith(service, source, 0L)
            service.awaitDisplayed(Dash.ZERO)
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * The bounded window: a fixed deadline (not started before the spend call
     * returned), then whatever the store reads is published, zero included,
     * even though the reconciliation has not settled.
     *
     * thepastaclaw (B4): the hold forces NO passes. Before, a zero reading (and
     * only a zero reading) added forced passes at +4/+16/+40 s, so the wallet's
     * network traffic depended on its balance. Every pass here is the
     * balance-independent post-spend driver's: two settlement kicks plus the
     * immediate sync, exactly as for a spend that never reads zero.
     */
    @Test
    fun displayHold_windowEnd_publishesTheStoreReading_andForcesNoPassOfItsOwn() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, windowMs = 300L)
            service.readyAndShowing(source, inputNote.value)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            // The window waits for the spend call to return.
            delay(500)
            assertEquals("no forced pass while the spend is in flight", 0, source.syncNowCalls.get())
            assertTrue(service.shieldedBalanceHeld.value)

            service.endExternalShieldedSpend(start)
            service.awaitDisplayed(Dash.ZERO)
            assertFalse(service.shieldedBalanceHeld.value)
            assertTrue("the reconciliation itself is still pending", service.shieldedSpendReconciling.value)
            delay(300)
            assertEquals(
                "only the balance-independent passes: 2 settlement kicks + the immediate sync",
                ShieldedBalanceServiceImpl.SETTLEMENT_EVIDENCE_PASSES + 1,
                source.syncNowCalls.get()
            )
        } finally {
            sweepScope.cancel()
        }
    }

    /** stop() (and a wipe through it) ends the hold: nothing held survives the runtime, no window kick follows. */
    @Test
    fun displayHold_stop_clearsTheHold_andCancelsTheWindow() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, windowMs = 300L)
            service.readyAndShowing(source, inputNote.value)
            source.onSyncNowSuspend = { throw IllegalStateException("not now") }

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            service.endExternalShieldedSpend(start)

            withTimeout(5_000) { service.stop() }
            assertFalse(service.shieldedBalanceHeld.value)
            val callsAtStop = source.syncNowCalls.get()
            delay(600)
            assertEquals("no window kick after stop", callsAtStop, source.syncNowCalls.get())
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    // ── Display hold on pass-result evidence (no local spend) ───────────

    /**
     * thepastaclaw: a same-seed spend from elsewhere, scanned in parts (its nullifier
     * before its change note), read zero with no local reconciliation and the zero was
     * published. A successful pass reporting newly spent notes now holds the last
     * balance — Room first, then the result (the usual arrival order) — until the
     * change note arrives. Display only: the raw store and the reconciliation flag
     * (the send / Max paths and the Home header) are untouched.
     */
    @Test
    fun displayHold_aRemoteSpend_zeroBeforeItsPassResult_holdsUntilTheChangeNote() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)

            source.notesFlow.value = emptyList() // the nullifier landed, the change note did not
            source.passResults.emit(passOk(0L, newlySpent = 1))
            delay(600) // well past the pass-result grace
            assertEquals(creditsToDash(inputNote.value), service.observeDisplayedShieldedBalance().first())
            assertTrue(service.shieldedBalanceHeld.value)
            assertEquals("the raw store is never held", Dash.ZERO, service.observeShieldedBalance().first())
            assertFalse("no reconciliation is started", service.shieldedSpendReconciling.value)

            source.notesFlow.value = listOf(changeNote)
            service.awaitDisplayed(creditsToDash(changeNote.value))
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** The other arrival order: the result first, then Room's zero; never a published zero. */
    @Test
    fun displayHold_aRemoteSpend_passResultBeforeTheZero_holdsWithoutPublishingTheZero() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, passResultGraceMs = 1_000L)
            service.readyAndShowing(source, inputNote.value)
            val shown = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
            val recorder = sweepScope.launch { service.observeDisplayedShieldedBalance().collect { shown += it } }

            source.passResults.emit(passOk(0L, newlySpent = 1))
            delay(100) // offered, judged with the still-funded reading
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            delay(1_500) // past the grace: the hold is the window's, not the grace's
            assertEquals(creditsToDash(inputNote.value), service.observeDisplayedShieldedBalance().first())
            assertTrue(service.shieldedBalanceHeld.value)
            recorder.cancel()
            assertFalse("the zero was never published", shown.contains(Dash.ZERO))
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Pre-review: an earlier pass's result (it read a balance above zero) is still offered
     * when the next pass's zero lands before that pass's own result. It must not judge the
     * zero: the zero waits (nothing published) and the matching result decides — a spend
     * holds; a pass that spent nothing publishes the zero.
     */
    @Test
    fun displayHold_aPrecedingFundedPassResult_doesNotDecideTheNextPassesZero() = runBlocking {
        for (spent in listOf(true, false)) {
            val source = readySource()
            source.notesFlow.value = listOf(inputNote)
            val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                val service = holdingService(source, config(true), sweepScope, passResultGraceMs = 1_500L)
                service.readyAndShowing(source, inputNote.value)
                val shown = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
                val recorder = sweepScope.launch { service.observeDisplayedShieldedBalance().collect { shown += it } }

                source.passResults.emit(passOk(inputNote.value)) // pass A, funded, stays offered
                delay(100)
                source.notesFlow.value = emptyList() // pass B's zero, before B's result
                withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
                delay(200)
                assertFalse("A's result did not publish B's zero", shown.contains(Dash.ZERO))

                if (spent) {
                    source.passResults.emit(passOk(0L, newlySpent = 1))
                    delay(2_000) // past the grace: the window's hold
                    assertTrue(service.shieldedBalanceHeld.value)
                    assertEquals(creditsToDash(inputNote.value), service.observeDisplayedShieldedBalance().first())
                    assertFalse(shown.contains(Dash.ZERO))
                } else {
                    source.passResults.emit(passOk(0L, newlySpent = 0))
                    // Decided by B's result, well before the grace would have ended.
                    withTimeout(800) { service.awaitDisplayed(Dash.ZERO) }
                    assertFalse(service.shieldedBalanceHeld.value)
                }
                recorder.cancel()
            } finally {
                sweepScope.cancel()
            }
        }
    }

    /**
     * Pre-review: two results queued back to back (the pass that spent, then one that spent
     * nothing more, both reading zero) conflate in the display's StateFlow. The spend
     * evidence is carried forward, so the zero is still held rather than published.
     */
    @Test
    fun displayHold_aSpendResultConflatedWithALaterZeroResult_stillHolds() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)
            val shown = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
            val recorder = sweepScope.launch { service.observeDisplayedShieldedBalance().collect { shown += it } }

            source.passResults.emit(passOk(0L, newlySpent = 1))
            source.passResults.emit(passOk(0L, newlySpent = 0))
            delay(100) // both results reach the display before Room's zero: only the later is kept
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            delay(600) // past the grace: the window's hold
            assertTrue(service.shieldedBalanceHeld.value)
            assertEquals(creditsToDash(inputNote.value), service.observeDisplayedShieldedBalance().first())
            recorder.cancel()
            assertFalse("the zero was never published", shown.contains(Dash.ZERO))
        } finally {
            sweepScope.cancel()
        }
    }

    /** A genuine spend of everything from elsewhere still ends at zero when the window ends. */
    @Test
    fun displayHold_aRemoteSpendOfEverything_endsAtZeroWhenTheWindowEnds() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, windowMs = 400L)
            service.readyAndShowing(source, inputNote.value)

            source.notesFlow.value = emptyList()
            source.passResults.emit(passOk(0L, newlySpent = 1))
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            delay(250) // past the grace, inside the window
            assertTrue(service.shieldedBalanceHeld.value)
            service.awaitDisplayed(Dash.ZERO)
            assertFalse(service.shieldedBalanceHeld.value)
            assertEquals("the hold forces no pass", 0, source.syncNowCalls.get())
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Evidence is offered only for the grace and explains one zero: an expired result,
     * or one already matched to an earlier zero, can't hold a later genuine zero (the
     * 60 s window would otherwise keep the old balance on screen).
     */
    @Test
    fun displayHold_staleOrMatchedEvidence_doesNotHoldALaterZero() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, passResultGraceMs = 1_500L)
            service.readyAndShowing(source, inputNote.value)

            // Expired: judged only with a funded reading, then the grace ran out.
            source.passResults.emit(passOk(0L, newlySpent = 1))
            delay(1_800)
            source.notesFlow.value = emptyList()
            withTimeout(3_000) { service.awaitDisplayed(Dash.ZERO) }
            assertFalse(service.shieldedBalanceHeld.value)

            // Matched (well inside its 1.5 s grace): one zero consumes it; the next zero within its grace is not held.
            source.notesFlow.value = listOf(inputNote)
            service.awaitDisplayed(creditsToDash(inputNote.value))
            source.notesFlow.value = emptyList()
            source.passResults.emit(passOk(0L, newlySpent = 1))
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            source.notesFlow.value = listOf(changeNote)
            service.awaitDisplayed(creditsToDash(changeNote.value))
            source.notesFlow.value = emptyList()
            withTimeout(3_000) { service.awaitDisplayed(Dash.ZERO) }
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** A pass that spent nothing explains the zero as real: it is published at once. */
    @Test
    fun displayHold_aZeroWithAPassThatSpentNothing_publishesAtOnce() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, passResultGraceMs = 10_000L)
            service.readyAndShowing(source, inputNote.value)

            source.notesFlow.value = emptyList()
            source.passResults.emit(passOk(0L, newlySpent = 0))
            withTimeout(3_000) { service.awaitDisplayed(Dash.ZERO) }
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** Another wallet's result is not evidence (nor a skipped pass): the zero shows after the grace. */
    @Test
    fun displayHold_anotherWalletsOrASkippedResult_isNotEvidence() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope)
            service.readyAndShowing(source, inputNote.value)

            source.notesFlow.value = emptyList()
            source.passResults.emit(passOk(0L, walletId = ByteArray(32) { 7 }, newlySpent = 1))
            source.passResults.emit(passSkipped(0L))
            withTimeout(3_000) { service.awaitDisplayed(Dash.ZERO) }
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /** An unreadable store fails the display flow (consumers then fail closed), never a held value. */
    @Test
    fun display_anUnreadableStore_failsTheFlow() = runBlocking {
        val source = object : FakeSource(hasSupport = true, boundWalletId = { walletIdHex }) {
            @Volatile
            var failNotes = false
            override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
                notesFlow.onStart { if (failNotes) throw java.io.IOException("room closed") }
        }
        source.notesFlow.value = listOf(inputNote)
        // The last-known-balance persister has no retry of its own: its failure must not
        // leak into later tests as an uncaught exception.
        val sweepScope = CoroutineScope(
            Dispatchers.Default + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        )
        try {
            val service = holdingService(source, config(true), sweepScope)
            // fails from the first subscription of the display collector
            source.failNotes = true
            assertTrue(service.ensureShieldedReady())
            val failure = withTimeout(5_000) {
                var caught: Throwable? = null
                while (caught == null) {
                    caught = try {
                        service.observeDisplayedShieldedBalance().first()
                        null
                    } catch (e: java.io.IOException) {
                        e
                    }
                    if (caught == null) delay(10)
                }
                caught
            }
            assertNotNull(failure)
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * The watchdog: in the foreground it forces a pass only once the last full
     * scan (or, before one, the monitoring start) is 90 s old — at exactly the
     * threshold, not before — and a SUCCEEDED pass moves the baseline.
     */
    @Test
    fun watchdog_forcesAPass_onlyOnceTheLastFullScanIsNinetySecondsOld() = runBlocking {
        val source = readySource()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L
            )
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) { while (source.passResults.subscriptionCount.value == 0) delay(10) }
            delay(100)
            assertEquals("fresh: monitoring just started", 0, source.syncNowCalls.get())

            now.addAndGet(ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS - 1)
            delay(100)
            assertEquals("one millisecond short of the threshold", 0, source.syncNowCalls.get())

            now.addAndGet(1)
            withTimeout(5_000) { while (source.syncNowCalls.get() == 0) delay(5) }

            // A successful pass of the bound wallet is the new baseline.
            source.passResults.emit(passOk())
            delay(100)
            val afterScan = source.syncNowCalls.get()
            delay(100)
            assertEquals("a fresh scan stops the forcing", afterScan, source.syncNowCalls.get())
        } finally {
            sweepScope.cancel()
        }
    }

    /** A running pass, or an unreadable pass-in-flight flag, forces nothing. */
    @Test
    fun watchdog_isSuppressedWhileSyncing_andWhenTheSyncingFlagIsUnreadable() = runBlocking {
        val source = readySource()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L
            )
            assertTrue(service.ensureShieldedReady())
            // Mark the pass in flight before ageing the scan, for the same reason as below.
            source.syncing = true
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            delay(150)
            assertEquals(0, source.syncNowCalls.get())

            // Make the flag unreadable before clearing it: the watchdog ticks every
            // 10 ms on another thread, so the reverse order can expose a "readable,
            // not syncing" window that forces a pass.
            source.syncingFailure = IllegalStateException("manager closed")
            source.syncing = false
            delay(150)
            assertEquals(0, source.syncNowCalls.get())

            source.syncingFailure = null
            withTimeout(5_000) { while (source.syncNowCalls.get() == 0) delay(5) }
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Background: nothing runs. Back to the foreground with a scan over 30 s
     * old: one immediate forced pass. stop(): the watchdog is gone.
     */
    @Test
    fun watchdog_runsOnlyInTheForeground_forcesOnReturn_andStopsWithTheRuntime() = runBlocking {
        val source = readySource()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val foreground = MutableStateFlow(false)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = foreground, elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L
            )
            assertTrue(service.ensureShieldedReady())
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            delay(150)
            assertEquals("background: no forced pass, however old the scan", 0, source.syncNowCalls.get())

            // Foreground at exactly the 30 s grace (below the 90 s watchdog age): the entry check forces.
            now.set(1_000_000L + ShieldedSyncFreshnessPolicy.FOREGROUND_FRESHNESS_GRACE_MS)
            foreground.value = true
            withTimeout(5_000) { while (source.syncNowCalls.get() == 0) delay(5) }
            delay(100)
            assertEquals("only the entry check fires below 90 s", 1, source.syncNowCalls.get())

            withTimeout(5_000) { service.stop() }
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            foreground.value = false
            foreground.value = true
            delay(150)
            assertEquals("no forced pass after stop", 1, source.syncNowCalls.get())
        } finally {
            sweepScope.cancel()
        }
    }

    // ── Platform-address resync after a shielded write with a Platform side ──

    private fun resyncCountingService(source: FakeSource, onResync: () -> Unit) = ShieldedBalanceServiceImpl(
        source = source,
        dashPayConfig = config(true),
        shieldedDbPath = { dbPath },
        displayHrp = { hrp },
        fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock(),
        platformFundingStore = FundingStore(),
        onPlatformBalanceChanged = onResync
    )

    /**
     * Shield from / unshield to the OWN Platform address (the invite overage top-up's writes,
     * which bypass External Send) schedules the Platform-address resync on Broadcast and
     * Ambiguous, never on NotBroadcast. The address-taking writes do not: they are reached only
     * through External Send, whose `send` schedules it, so a route schedules exactly once. A
     * shielded-only write never does.
     */
    @Test
    fun platformLegWrites_scheduleThePlatformResync_unlessNotBroadcast() = runBlocking {
        var resyncs = 0
        val source = readySource()
        val service = resyncCountingService(source) { resyncs++ }

        assertTrue(service.shieldFromCredits(Dash.COIN) is SdkWriteResult.Broadcast)
        assertEquals("Platform → Shielded (own)", 1, resyncs)
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Broadcast)
        assertEquals("Shielded → Platform (own)", 2, resyncs)
        assertTrue(service.shieldFromCreditsToAddress(recipientAddress, Dash(250), walletIdHex) is SdkWriteResult.Broadcast)
        assertTrue(service.unshieldToPlatformAddress("tdash1someplatformaddress", Dash.COIN, walletIdHex) is SdkWriteResult.Broadcast)
        assertEquals("address-taking writes: External Send schedules, not this service", 2, resyncs)

        source.onUnshield = { throw DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unconfirmed") }
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Ambiguous)
        assertEquals("ambiguous may have moved credits", 3, resyncs)

        assertTrue(service.shieldFromCredits(Dash.ZERO) is SdkWriteResult.NotBroadcast)
        assertEquals("not broadcast: no resync", 3, resyncs)

        assertTrue(service.transferShielded(recipientAddress, Dash.COIN, null) is SdkWriteResult.Broadcast)
        assertEquals("shielded → shielded has no Platform side", 3, resyncs)
    }

    @Test
    fun platformLegWrites_aFailingResyncScheduler_neverChangesTheResult() = runBlocking {
        val service = resyncCountingService(readySource()) { throw IllegalStateException("scope gone") }
        assertTrue(service.unshieldToCredits(Dash.COIN) is SdkWriteResult.Broadcast)
    }

    /**
     * pre-review (10e5841de): the window awaited each blocking forced pass, so a stalled
     * `syncShieldedNow()` never ended the hold. The end is a fixed deadline and the hold
     * forces nothing: with every forced pass stalled, the window still ends on time and
     * publishes the store reading.
     */
    @Test
    fun displayHold_aStalledForcedPass_doesNotStretchTheWindow() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, config(true), sweepScope, windowMs = 80L)
            service.readyAndShowing(source, inputNote.value)
            source.onSyncNowSuspend = { kotlinx.coroutines.awaitCancellation() }

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            service.endExternalShieldedSpend(start)

            withTimeout(2_000) { service.observeDisplayedShieldedBalance().first { it == Dash.ZERO } }
            assertFalse(service.shieldedBalanceHeld.value)
            delay(100)
            // Every forced pass parks: the settlement driver's first and the post-spend sync.
            // The hold adds none.
            assertEquals(2, source.syncNowCalls.get())
        } finally {
            sweepScope.cancel()
        }
    }

    // ── thepastaclaw round: restored reconciliation, read-error recovery, stop fence ──

    /**
     * B2: after a restart mid-reconcile there is no in-process baseline. Whatever the store
     * reads while the restored reconciliation runs — the reserved input still counted, a
     * zero, the change — is not shown: the display is pending (null, the card's
     * "Syncing…"). Once the reconciliation settles the reading is published. Every emission
     * from the restore until the settlement is recorded: none may be a raw reading.
     */
    @Test
    fun display_aRestoredReconciliation_isPendingUntilItSettles_thenShowsTheBalance() = runBlocking {
        val source = readySource()
        source.notesFlow.value = listOf(inputNote) // the store still counts the spend's input
        val cfg = config(true)
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } returns 0L
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, cfg, sweepScope)
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) {
                while (!service.shieldedSpendReconciling.value || source.passResults.subscriptionCount.value == 0) {
                    delay(10)
                }
            }
            val emissions = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
            val recorder = sweepScope.launch {
                service.observeDisplayedShieldedBalance().collect { emissions += it }
            }
            withTimeout(5_000) { while (emissions.isEmpty()) delay(10) }

            source.notesFlow.value = emptyList()
            delay(150)
            source.notesFlow.value = listOf(changeNote)
            delay(150)
            assertFalse(service.shieldedBalanceHeld.value)
            assertTrue("still reconciling", service.shieldedSpendReconciling.value)
            val unsettled = synchronized(emissions) { emissions.toList() }
            assertTrue("no raw pre-spend, zero or unsettled reading: $unsettled", unsettled.all { it == null })

            settleWith(service, source, changeNote.value)
            service.awaitDisplayed(creditsToDash(changeNote.value))
            recorder.cancel()
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * thepastaclaw: the display collector is launched separately from the settlement
     * collector and the status poller, so its first reading can lag a successful pass that
     * makes the status READY while the restored reconciliation is still pending. With
     * nothing published yet the displayed flow must stay pending — never pass the raw
     * pre-spend reading through, which the More card would show because READY outranks
     * the reconciling flag.
     */
    @Test
    fun display_aRestoredReconciliation_readyBeforeTheHoldsFirstReading_neverShowsTheRawBalance() = runBlocking {
        // The service's own note-store subscriptions (the display hold, the persister) park
        // until released; the test's subscription below does not.
        val gateServiceReads = java.util.concurrent.atomic.AtomicBoolean(true)
        val release = CompletableDeferred<Unit>()
        val source = object : FakeSource(hasSupport = true, boundWalletId = { walletIdHex }) {
            override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
                if (gateServiceReads.get()) {
                    flow {
                        release.await()
                        emitAll(notesFlow)
                    }
                } else {
                    notesFlow
                }
        }
        source.notesFlow.value = listOf(inputNote) // the store still counts the spend's input
        val cfg = config(true)
        coEvery { cfg.shieldedSpendReconcilePendingSinceMs() } returns 0L
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(source, cfg, sweepScope)
            assertTrue(service.ensureShieldedReady())
            withTimeout(5_000) {
                while (!service.shieldedSpendReconciling.value || source.passResults.subscriptionCount.value == 0) {
                    delay(10)
                }
            }
            // One covering pass: READY, but the reconciliation needs two stable passes.
            source.passResults.emit(passOk(inputNote.value))
            withTimeout(5_000) {
                while (service.shieldedSyncStatus.value != ShieldedSyncStatus.READY) delay(10)
            }
            assertTrue("still reconciling", service.shieldedSpendReconciling.value)

            gateServiceReads.set(false)
            val emissions = java.util.Collections.synchronizedList(mutableListOf<Dash?>())
            val recorder = sweepScope.launch {
                service.observeDisplayedShieldedBalance().collect { emissions += it }
            }
            withTimeout(5_000) { while (emissions.isEmpty()) delay(10) }
            delay(100)
            release.complete(Unit) // the hold's first reading arrives: Pending
            delay(150)
            assertTrue("still reconciling", service.shieldedSpendReconciling.value)
            val unsettled = synchronized(emissions) { emissions.toList() }
            assertTrue("the raw reading never passes through: $unsettled", unsettled.all { it == null })

            settleWith(service, source, inputNote.value)
            service.awaitDisplayed(creditsToDash(inputNote.value))
            recorder.cancel()
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * B3: a read error during a hold shows nothing (fail closed) but no longer ends the
     * hold: on recovery before the ORIGINAL deadline a zero shows the held value again;
     * the deadline still ends the hold at the store reading.
     */
    @Test
    fun displayHold_aReadErrorDuringTheHold_recoversToTheHeldValue_andKeepsTheDeadline() = runBlocking {
        val failing = MutableStateFlow(false)
        val source = object : FakeSource(hasSupport = true, boundWalletId = { walletIdHex }) {
            override fun observeUnspentNotes(walletId: ByteArray): Flow<List<ShieldedNoteEntity>> =
                combine(notesFlow, failing) { notes, fail ->
                    if (fail) throw java.io.IOException("room closed")
                    notes
                }
        }
        source.notesFlow.value = listOf(inputNote)
        // The last-known-balance persister has no retry of its own.
        val sweepScope = CoroutineScope(
            Dispatchers.Default + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        )
        try {
            val windowMs = 1_500L
            val service = holdingService(source, config(true), sweepScope, windowMs = windowMs)
            service.readyAndShowing(source, inputNote.value)
            val held = creditsToDash(inputNote.value)

            val start = checkNotNull(service.beginExternalShieldedSpend())
            source.notesFlow.value = emptyList()
            withTimeout(5_000) { while (!service.shieldedBalanceHeld.value) delay(10) }
            service.endExternalShieldedSpend(start)
            val windowStartedAt = System.currentTimeMillis()

            failing.value = true
            withTimeout(5_000) {
                while (true) {
                    val unreadable = try {
                        service.observeDisplayedShieldedBalance().first()
                        false
                    } catch (e: java.io.IOException) {
                        true
                    }
                    if (unreadable) break
                    delay(10)
                }
            }
            assertFalse("nothing is held while unreadable", service.shieldedBalanceHeld.value)

            failing.value = false // recovers, still reading zero
            withTimeout(5_000) {
                while (true) {
                    val shown = try {
                        service.observeDisplayedShieldedBalance().first()
                    } catch (e: java.io.IOException) {
                        null // still unreadable: the retry has not run yet
                    }
                    if (shown == held) break
                    delay(10)
                }
            }
            assertTrue(service.shieldedBalanceHeld.value)
            assertTrue(
                "recovered before the original deadline",
                System.currentTimeMillis() - windowStartedAt < windowMs
            )

            // The original deadline (not one restarted by the error) ends the hold.
            withTimeout(windowMs + 2_000) { service.observeDisplayedShieldedBalance().first { it == Dash.ZERO } }
            assertFalse(service.shieldedBalanceHeld.value)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * A model of the SDK's shielded pass slot, as `ShieldedSyncManager::sync_now` and
     * `quiesce` behave in 5.2.0-int01: a forced call enters JNI ("dispatched"), is admitted
     * only when the test opens [admit] (the worker picking it up), and then runs a pass under
     * a token that only a LATER native stop cancels. A stop cancels the running pass and
     * returns with admission open again, so a request admitted after it runs a fresh pass.
     * JNI ignores coroutine cancellation, hence NonCancellable.
     */
    private class SdkPassModel(source: FakeSource, private val admitFirstAtOnce: Boolean = false) {
        val dispatched = CompletableDeferred<Unit>()
        val admit = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()

        @Volatile
        private var running: CompletableDeferred<Unit>? = null
        private val calls = java.util.concurrent.atomic.AtomicInteger()

        init {
            source.onSyncNowSuspend = {
                if (calls.incrementAndGet() == 1) {
                    withContext(NonCancellable) {
                        dispatched.complete(Unit)
                        if (!admitFirstAtOnce) admit.await()
                        val cancel = CompletableDeferred<Unit>()
                        running = cancel
                        source.events += "scanStart"
                        cancel.await()
                        source.events += "scanEnd"
                        running = null
                    }
                    returned.complete(Unit)
                }
            }
            source.onStopSuspend = { running?.complete(Unit) }
        }

        val scanning: Boolean get() = running != null
    }

    /**
     * thepastaclaw (#1724, blocking): the SDK's quiesce fences only a pass that holds its slot.
     * A forced `syncShieldedNow()` dispatched to a runtime worker but not yet admitted when the
     * stop runs finds admission reopened afterwards and scans the still-open manager after the
     * stop. The stop must not return while that request is in flight, and must cancel the pass
     * it starts: after stop() returns no forced pass is left to be admitted.
     */
    @Test
    fun stop_aForcedPassDispatchedButNotAdmitted_cannotScanAfterTheStopReturns() = runBlocking {
        val source = readySource()
        val sdk = SdkPassModel(source)
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L,
                forcedSyncDrainSliceMs = 300L
            )
            assertTrue(service.ensureShieldedReady())
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            withTimeout(5_000) { sdk.dispatched.await() }

            val stopping = async(Dispatchers.Default) { service.stop() }
            // The first native stop runs with the request still unadmitted: it sees no pass.
            withTimeout(5_000) { while (!source.events.contains("stop")) delay(5) }
            assertFalse(source.events.contains("scanStart"))

            // The worker admits it after that stop: a fresh pass starts on the open manager.
            sdk.admit.complete(Unit)
            withTimeout(5_000) { while (!source.events.contains("scanStart")) delay(5) }
            assertFalse("the stop does not report completion with the pass running", stopping.isCompleted)

            withTimeout(5_000) { stopping.await() }
            assertTrue("the request returned before stop() did", sdk.returned.isCompleted)
            assertFalse(sdk.scanning)
            val events = source.events.toList()
            val stops = events.withIndex().filter { it.value == "stop" }.map { it.index }
            assertTrue("a second native stop cancelled the late pass", stops.size >= 2)
            assertTrue("the late pass started after the first stop", events.indexOf("scanStart") > stops[0])
            assertTrue("and ended only after the second", events.indexOf("scanEnd") > stops[1])
            assertEquals("no forced pass is admitted after the teardown", 1, source.syncNowCalls.get())
            delay(100)
            assertEquals(1, source.syncNowCalls.get())
        } finally {
            sdk.admit.complete(Unit)
            sweepScope.cancel()
        }
    }

    /**
     * Stop first, then wait: a forced pass that already holds the slot is cancelled by the
     * first native stop and returns at once — the stop does not wait out a whole pass first.
     */
    @Test
    fun stop_aForcedPassHoldingTheSlot_isCancelledByTheFirstNativeStop() = runBlocking {
        val source = readySource()
        val sdk = SdkPassModel(source, admitFirstAtOnce = true)
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L,
                forcedSyncDrainSliceMs = 10_000L
            )
            assertTrue(service.ensureShieldedReady())
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            withTimeout(5_000) { while (!sdk.scanning) delay(5) }

            val started = System.currentTimeMillis()
            withTimeout(5_000) { service.stop() }
            assertTrue("no slice was waited out", System.currentTimeMillis() - started < 5_000)
            assertTrue(sdk.returned.isCompleted)
            assertEquals("one native stop", 1, source.stopCalls)
        } finally {
            sweepScope.cancel()
        }
    }

    /**
     * Bounded: a forced call that never returns (parked before the SDK) cannot hold the teardown
     * forever. The stop re-stops [ShieldedBalanceServiceImpl.FORCED_SYNC_DRAIN_ROUNDS] times,
     * one slice apart, then returns with the loop stopped.
     */
    @Test
    fun stop_aForcedCallThatNeverReturns_isBoundedByTheDrainRounds() = runBlocking {
        val source = readySource()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        source.onSyncNowSuspend = {
            entered.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L,
                forcedSyncDrainSliceMs = 100L
            )
            assertTrue(service.ensureShieldedReady())
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            withTimeout(5_000) { entered.await() }

            withTimeout(5_000) { service.stop() }
            assertEquals(1 + ShieldedBalanceServiceImpl.FORCED_SYNC_DRAIN_ROUNDS, source.stopCalls)
            assertFalse(source.nativeLoopRunning)
            // The loop counts as stopped: a later stop() has nothing left to stop.
            service.stop()
            assertEquals(1 + ShieldedBalanceServiceImpl.FORCED_SYNC_DRAIN_ROUNDS, source.stopCalls)
        } finally {
            gate.complete(Unit)
            sweepScope.cancel()
        }
    }

    /** A native stop that fails ends the rounds at once and keeps the ownership for a retry. */
    @Test
    fun stop_aFailedNativeStopWithAForcedCallInFlight_doesNotWaitAndIsRetried() = runBlocking {
        val source = readySource()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        source.onSyncNowSuspend = {
            entered.complete(Unit)
            withContext(NonCancellable) { gate.await() }
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val sweepScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val service = holdingService(
                source, config(true), sweepScope,
                foreground = MutableStateFlow(true), elapsedRealtime = { now.get() }, watchdogIntervalMs = 10L,
                forcedSyncDrainSliceMs = 10_000L
            )
            assertTrue(service.ensureShieldedReady())
            now.addAndGet(10 * ShieldedSyncFreshnessPolicy.MAXIMUM_FULL_SCAN_AGE_MS)
            withTimeout(5_000) { entered.await() }

            source.stopTimeoutsRemaining = 1
            withTimeout(5_000) { service.stop() }
            assertEquals(1, source.stopCalls)
            gate.complete(Unit)
            withTimeout(5_000) { service.stop() }
            assertEquals("the failed stop is retried", 2, source.stopCalls)
        } finally {
            gate.complete(Unit)
            sweepScope.cancel()
        }
    }
}

/** One `reviewShieldedTip` the service asked the SDK for. */
private class TipReviewCall(
    val walletId: ByteArray,
    val tipSource: ShieldedTipSource,
    val username: String,
    val contactIdentityId: ByteArray?
)
