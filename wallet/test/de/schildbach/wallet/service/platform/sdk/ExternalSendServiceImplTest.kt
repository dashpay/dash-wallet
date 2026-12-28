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

import de.schildbach.wallet.payments.FundingSelectionLock
import org.dash.wallet.common.services.SendEngineNotSyncedException
import de.schildbach.wallet.ui.shielded.assetLockMaxFeeReserve
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.Base58
import org.dash.wallet.common.services.InsufficientFundsException
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.WalletSession
import org.dash.wallet.common.util.retryReadErrors
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.credits.FundingInput
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ExternalSendServiceImplTest {
    @Before
    fun setUp() {
        useSdkWithdrawalCoreFeeRate()
    }


    private val walletA = "ab".repeat(32)
    private val walletB = "cd".repeat(32)
    private val hash20 = ByteArray(20) { (it + 1).toByte() }
    private val ownId = ByteArray(32) { 3 }
    private val otherId = ByteArray(32) { 9 }
    private val ownIdBase58 = Base58.encode(ownId)
    private val otherIdBase58 = Base58.encode(otherId)

    private val core = SendDestination.Core(Base58.encodeChecked(AddressNetwork.DASH_TESTNET.addressHeader, hash20))
    private val shielded = SendDestination.Shielded(
        requireNotNull(Bech32m.encode("tdash", byteArrayOf(0x10) + ByteArray(43) { 5 }))
    )
    private val platform = SendDestination.Platform(
        requireNotNull(Bech32m.encode("tdash", byteArrayOf(0xb0.toByte()) + hash20))
    )
    private val platformP2sh = SendDestination.Platform(
        requireNotNull(Bech32m.encode("tdash", byteArrayOf(0x80.toByte()) + hash20))
    )
    private val ownIdentity = SendDestination.Identity(ownIdBase58)
    private val otherIdentity = SendDestination.Identity(otherIdBase58)

    /** 0.001 DASH = 100_000 duffs = 100_000_000 credits. */
    private val amount = Dash(100_000L)
    private val amountCredits = 100_000_000L

    private class FakeSource(
        var bound: MutableList<String?>,
        var ownIdentity: String?,
        var managed: List<ByteArray>
    ) : ExternalSendSource {
        val calls = mutableListOf<String>()
        var cutover: () -> Boolean = { true }
        var shieldedOn: () -> Boolean = { true }
        var coreMax: Long? = 5_000_000L
        var coreEligible: Long? = 5_000_000L
        /** Every unspent output, CoinJoin included (the asset-lock reserves' count). */
        var utxoCount: Int? = 2

        /** The coins a payment can spend (SdkL1SendService's pooled count); null = unreadable. */
        var pooledUtxoCount: Int? = 2
        var shieldedBalance: Dash? = Dash(1_000_000L)
        var platformBalances: () -> List<FundingInput> = { emptyList() }
        var shieldedResult: (Dash) -> SdkWriteResult<Unit> = { SdkWriteResult.Broadcast(Unit) }
        var shieldFromCoreResult: (Dash) -> SdkWriteResult<ShieldToAddressOutcome> =
            { SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.COMPLETED, SHIELD_LOCK_TXID)) }
        var coreTopUpResult: () -> SdkWriteResult<TopUpOutcome> =
            { SdkWriteResult.Broadcast(TopUpOutcome(1L, TOP_UP_LOCK_TXID)) }
        var coreSend: () -> String = { "txid" }
        var nativeWrite: suspend () -> Unit = {}
        val shieldedAmounts = mutableListOf<Dash>()
        var lastCoreAmount: Dash? = null
        var protectedOutputs: () -> Boolean = { false }
        var lastSession: WalletSession? = null
        var lastCredits: Long? = null
        var lastPlatformTo: PlatformAddressBytes? = null
        var lastInputs: List<FundingInput>? = null
        var lastToId: ByteArray? = null
        var lastFromId: ByteArray? = null
        var lastDuffs: Long? = null
        val session = WalletSession(Any())

        private fun nextBound(): String? = if (bound.size > 1) bound.removeAt(0) else bound.firstOrNull()

        override fun currentCoreSession(): WalletSession? = session
        override suspend fun boundWalletIdOrNull(): String? = nextBound()
        override fun currentBoundWalletIdOrNull(): String? = bound.firstOrNull()
        override suspend fun cutoverCommittedOrThrow(): Boolean = cutover()
        override suspend fun shieldedEnabledOrThrow(): Boolean = shieldedOn()
        override suspend fun ownIdentityIdOrThrow(): String? = ownIdentity
        var identityFlow: Flow<Result<String?>>? = null
        override fun observeOwnIdentityId(): Flow<Result<String?>> = identityFlow ?: flowOf(Result.success(ownIdentity))
        var managedRead: () -> List<ByteArray> = { managed }
        override suspend fun managedIdentityIds(walletIdHex: String): List<ByteArray> = managedRead()
        override fun observeCoreMaxSendableDuffs(): Flow<Long?> = flowOf(coreMax)
        override suspend fun coreAssetLockEligibleDuffs(): Long? = coreEligible
        var shieldedFlow: Flow<Dash?>? = null
        override fun observeShieldedBalance(): Flow<Dash?> = shieldedFlow ?: flowOf(shieldedBalance)
        override suspend fun platformAddressBalances(walletIdHex: String): List<FundingInput> = platformBalances()
        var identityBalanceReads = 0
        override suspend fun identityBalanceCredits(identityIdBase58: String): Long? {
            identityBalanceReads++
            return 2_000_000_000L
        }
        override suspend fun identityExists(identityIdBase58: String): Boolean = identityIdBase58 == ownIdentity
        override suspend fun usernameOf(identityIdBase58: String): String? = "alice"
        override suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long? = 2_000_500L
        override suspend fun spendableUtxoCount(): Int? = utxoCount

        // SdkL1SendService.maxPaymentFeeReserveDuffs: uncapped, null when the count is unknown.
        override suspend fun coreMaxFeeReserveDuffs(): Long? = pooledUtxoCount?.let { sendAllFeeReserveDuffs(it) }

        override fun coreMaxWouldSpendProtectedOutputs(): Boolean = protectedOutputs()

        override suspend fun sendCore(address: String, amount: Dash, session: WalletSession?): String {
            calls += "sendCore"
            lastCoreAmount = amount
            lastSession = session
            return coreSend()
        }

        private fun shielded(name: String, amount: Dash): SdkWriteResult<Unit> {
            calls += name
            shieldedAmounts += amount
            return shieldedResult(amount)
        }

        override suspend fun shieldedWithdrawToCore(walletIdHex: String, address: String, amount: Dash) =
            shielded("shieldedWithdrawToCore", amount)
        override suspend fun shieldedTransfer(walletIdHex: String, address: String, amount: Dash) =
            shielded("shieldedTransfer", amount)
        override suspend fun shieldedUnshield(walletIdHex: String, address: String, amount: Dash) =
            shielded("shieldedUnshield", amount)
        override suspend fun shieldedTopUpIdentity(walletIdHex: String, identityId: ByteArray, amount: Dash): SdkWriteResult<Unit> {
            lastToId = identityId
            return shielded("shieldedTopUpIdentity", amount)
        }

        override suspend fun shieldFromCore(
            walletIdHex: String,
            address: String,
            amount: Dash
        ): SdkWriteResult<ShieldToAddressOutcome> {
            calls += "shieldFromCore"
            shieldedAmounts += amount
            return shieldFromCoreResult(amount)
        }

        var topUpRoute: () -> CoreTopUpRoute = { CoreTopUpRoute.NEW_LOCK }
        override suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute {
            calls += "coreTopUpRoute"
            return topUpRoute()
        }

        override suspend fun coreTopUpIdentity(
            identityIdBase58: String,
            amountDuffs: Long
        ): SdkWriteResult<TopUpOutcome> {
            calls += "coreTopUpIdentity"
            lastDuffs = amountDuffs
            return coreTopUpResult()
        }

        // Core → external identity
        var externalLocks: () -> List<TrackedAssetLock> = { emptyList() }
        var externalTopUp: () -> Long = { 1L }

        /** Whether the fake SDK reports the lock built (`onAssetLockBuilt`) before [externalTopUp]. */
        var externalReportsBuilt = false
        var resumeRecorded: (TrackedAssetLock) -> Unit = {}
        val resumedLocks = mutableListOf<TrackedAssetLock>()
        var lastLockQueryId: ByteArray? = null

        override suspend fun unresolvedExternalTopUpLocks(walletIdHex: String, identityId: ByteArray): List<TrackedAssetLock> {
            lastLockQueryId = identityId
            if (excludingRecovery) callsExcludingRecovery += "unresolvedExternalTopUpLocks"
            return externalLocks()
        }

        override suspend fun coreTopUpExternalIdentity(
            walletIdHex: String,
            identityId: ByteArray,
            amountDuffs: Long,
            onAssetLockBuilt: () -> Unit
        ): Long {
            calls += "coreTopUpExternalIdentity"
            if (excludingRecovery) callsExcludingRecovery += "coreTopUpExternalIdentity"
            lastToId = identityId
            lastDuffs = amountDuffs
            if (externalReportsBuilt) onAssetLockBuilt()
            return externalTopUp()
        }

        override suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock) {
            calls += "resumeTopUpToRecordedRecipient"
            if (excludingRecovery) callsExcludingRecovery += "resumeTopUpToRecordedRecipient"
            resumedLocks += lock
            resumeRecorded(lock)
        }

        override suspend fun platformTransfer(walletIdHex: String, to: PlatformAddressBytes, amountCredits: Long) {
            calls += "platformTransfer"
            lastPlatformTo = to
            lastCredits = amountCredits
            nativeWrite()
        }

        override suspend fun platformTopUpIdentity(walletIdHex: String, identityId: ByteArray, inputs: List<FundingInput>) {
            calls += "platformTopUpIdentity"
            lastToId = identityId
            lastInputs = inputs
            nativeWrite()
        }

        override suspend fun platformTopUpExternalIdentity(
            walletIdHex: String,
            identityId: ByteArray,
            inputs: List<FundingInput>
        ) {
            calls += "platformTopUpExternalIdentity"
            lastToId = identityId
            lastInputs = inputs
            nativeWrite()
        }

        override suspend fun identityWithdraw(walletIdHex: String, fromId: ByteArray, amountCredits: Long, coreAddress: String) {
            calls += "identityWithdraw"
            lastFromId = fromId
            lastCredits = amountCredits
            nativeWrite()
        }

        override suspend fun identityTransferToAddress(
            walletIdHex: String,
            fromId: ByteArray,
            to: PlatformAddressBytes,
            amountCredits: Long
        ) {
            calls += "identityTransferToAddress"
            lastFromId = fromId
            lastPlatformTo = to
            lastCredits = amountCredits
            nativeWrite()
        }

        override suspend fun identityTransfer(walletIdHex: String, fromId: ByteArray, toId: ByteArray, amountCredits: Long) {
            calls += "identityTransfer"
            lastFromId = fromId
            lastToId = toId
            lastCredits = amountCredits
            nativeWrite()
        }

        // Platform → Core, → Shielded (third party)
        var withdrawalPreflight: () -> PlatformWithdrawalPreflight = { PlatformWithdrawalPreflight(true, 400_500_000L) }
        var minInput: () -> Long = { 100_000L }
        var lastCoreAddress: String? = null
        var lastShieldAddress: String? = null

        override suspend fun platformWithdrawalPreflight(walletIdHex: String) = withdrawalPreflight()
        override suspend fun platformMinInputCredits(walletIdHex: String): Long = minInput()

        override suspend fun platformWithdraw(walletIdHex: String, coreAddress: String, inputs: List<FundingInput>) {
            calls += "platformWithdraw"
            lastCoreAddress = coreAddress
            lastInputs = inputs
            nativeWrite()
        }

        override suspend fun platformShieldTo(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit> {
            lastShieldAddress = address
            return shielded("platformShieldTo", amount)
        }

        override suspend fun identityShieldTo(
            walletIdHex: String,
            fromId: ByteArray,
            address: String,
            amount: Dash
        ): SdkWriteResult<Unit> {
            lastFromId = fromId
            lastShieldAddress = address
            return shielded("identityShieldTo", amount)
        }

        // Core → Platform
        var gateOpen: () -> Boolean = { true }
        var freshFundingAllowed = true
        var remainder: PlatformAddressBytes? = PlatformAddressBytes(0, remainderHash)
        var lastRemainderExclude: ByteArray? = null
        var lastRemainderReserved: Set<String>? = null
        var fund: (PendingPlatformFunding, (String) -> Unit) -> Unit = { _, built -> built(OUT_POINT) }
        var resume: (PendingPlatformFunding) -> Unit = {}
        var lockStatus: () -> Int? = { 2 }
        var unconsumedLocks: () -> Boolean = { false }
        var lastExcludedOutPoints: Set<String>? = null
        val funded = mutableListOf<PendingPlatformFunding>()
        val resumed = mutableListOf<PendingPlatformFunding>()

        override fun coreFundingGateOpen(): Boolean = gateOpen()
        override suspend fun <T> withFreshCoreFunding(build: suspend () -> T): T? =
            if (freshFundingAllowed) build() else null

        /** Whether a call runs inside [excludingTopUpRecovery]; the calls made there, in order. */
        var excludingRecovery = false
        val callsExcludingRecovery = mutableListOf<String>()
        var excludingRecoveryEntries = 0

        /** Runs while the send waits for the drain lock: a drain pass finishing meanwhile. */
        var whileWaitingForRecovery: () -> Unit = {}

        override suspend fun <T> excludingTopUpRecovery(block: suspend () -> T): T {
            whileWaitingForRecovery()
            excludingRecoveryEntries++
            excludingRecovery = true
            try {
                return block()
            } finally {
                excludingRecovery = false
            }
        }

        var heldSelfPayment: () -> Set<String> = { emptySet() }
        override fun heldSelfPaymentAddressHashes(): Set<String> = heldSelfPayment()

        override suspend fun ownPlatformRemainderAddress(
            walletIdHex: String,
            excludeHash: ByteArray,
            reservedHashes: Set<String>
        ): PlatformAddressBytes? {
            lastRemainderExclude = excludeHash
            lastRemainderReserved = reservedHashes
            return remainder
        }

        override suspend fun fundPlatformExternal(record: PendingPlatformFunding, onAssetLockBuilt: (String) -> Unit) {
            calls += "fundPlatformExternal"
            funded += record
            fund(record, onAssetLockBuilt)
        }

        override suspend fun resumePlatformFundingExternal(record: PendingPlatformFunding) {
            calls += "resumePlatformFundingExternal"
            resumed += record
            resume(record)
        }

        override suspend fun trackedAssetLockStatus(walletIdHex: String, outPointHex: String): Int? = lockStatus()
        override suspend fun hasUnconsumedAddressFundingLocks(walletIdHex: String, excludingOutPoints: Set<String>): Boolean {
            lastExcludedOutPoints = excludingOutPoints
            return unconsumedLocks()
        }
    }

    private class FakeStore : PlatformFundingStore {
        var record: PendingPlatformFunding? = null
        var failRead = false
        var failWrite = false
        var failBlocking = false
        val writes = mutableListOf<PendingPlatformFunding>()

        override suspend fun read(): PendingPlatformFunding? {
            if (failRead) throw java.io.IOException("datastore")
            return record
        }

        override suspend fun write(record: PendingPlatformFunding) {
            if (failWrite) throw java.io.IOException("datastore")
            this.record = record
            writes += record
        }

        override fun writeBlocking(record: PendingPlatformFunding) {
            if (failBlocking) throw java.io.IOException("datastore")
            this.record = record
            writes += record
        }

        override suspend fun clear(id: String) {
            if (record?.id == id) record = null
        }

        // Stored encoded, like DashPayConfig, so a "restart" reads them back through decode.
        val unconfirmed = mutableSetOf<String>()
        var failMark = false
        var failReadUnconfirmed = false

        override suspend fun markCompletionUnconfirmed(id: String) {
            if (failMark) throw java.io.IOException("datastore")
            val current = record
            if (current != null && current.id == id && current.outPointHex != null) {
                unconfirmed += current.asCompletionUnconfirmed().encode()
                record = null
            }
        }

        override suspend fun readCompletionUnconfirmed(): List<PendingPlatformFunding> {
            if (failReadUnconfirmed) throw java.io.IOException("datastore")
            return unconfirmed.map(PendingPlatformFunding::decode)
        }
    }

    private fun source(
        bound: List<String?> = listOf(walletA),
        ownIdentity: String? = ownIdBase58,
        managed: List<ByteArray> = listOf(ownId)
    ) = FakeSource(bound.toMutableList(), ownIdentity, managed)

    private fun service(
        source: FakeSource,
        store: PlatformFundingStore = FakeStore(),
        fundingSelection: FundingSelectionLock = FundingSelectionLock(),
        onPlatformBalanceChanged: () -> Unit = {}
    ) = ExternalSendServiceImpl(
        source,
        AddressNetwork.DASH_TESTNET,
        store,
        ioDispatcher = Dispatchers.Unconfined,
        fundingSelection = fundingSelection,
        onPlatformBalanceChanged = onPlatformBalanceChanged
    )

    /** A send confirmed while [walletA] was bound (the ViewModel's capture). */
    private suspend fun ExternalSendServiceImpl.send(
        source: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean,
        coreMaxFee: Dash? = null
    ): ExternalSendResult = send(source, destination, amount, isMax, walletA, coreMaxFee)

    // ── Each supported pair: right seam, right units ──────────────────

    @Test
    fun coreToCore_sendsThroughTheCoreFunnel_withTheCapturedSession_andMaxAsTheConfirmedRecipientAmount() =
        runBlocking {
            val source = source()
            // A Max confirms the whole max-sendable balance; the sheet showed the recipient
            // receiving it minus the fee. Exactly that is paid, as an ordinary payment.
            val fee = Dash(561L)
            val result = service(source).send(SendBalance.CORE, core, Dash(5_000_000L), isMax = true, coreMaxFee = fee)
            assertEquals(ExternalSendResult.Sent("txid"), result)
            assertEquals(listOf("sendCore"), source.calls)
            assertEquals(Dash(5_000_000L - 561L), source.lastCoreAmount)
            assertTrue(source.lastSession === source.session)

            // A non-Max send pays exactly the amount; a stray fee is ignored.
            source.calls.clear()
            assertEquals(ExternalSendResult.Sent("txid"), service(source).send(SendBalance.CORE, core, amount, false, fee))
            assertEquals(amount, source.lastCoreAmount)
        }

    @Test
    fun coreMax_withoutAUsableConfirmedFee_isNotSent_withNoCall() = runBlocking {
        val source = source()
        // A fee that leaves the recipient less than the dust limit is refused like a missing one.
        val dustyFee = Dash(5_000_000L - CORE_PAYMENT_DUST_LIMIT_DUFFS + 1)
        for (fee in listOf(null, Dash.ZERO, Dash(-1L), dustyFee, Dash(5_000_000L), Dash(6_000_000L))) {
            assertEquals(
                "$fee",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(source).send(SendBalance.CORE, core, Dash(5_000_000L), isMax = true, coreMaxFee = fee)
            )
        }
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreMax_isRefused_whileTheWalletHoldsAppLockedOutputs_orTheCheckFails() = runBlocking {
        val source = source().apply { protectedOutputs = { true } }
        val fee = Dash(561L)
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.CORE, core, Dash(5_000_000L), isMax = true, coreMaxFee = fee)
        )
        source.protectedOutputs = { throw IllegalStateException("unreadable") }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.CORE, core, Dash(5_000_000L), isMax = true, coreMaxFee = fee)
        )
        assertTrue(source.calls.isEmpty())
        // A non-Max send is an ordinary payment of a smaller amount: not gated on it.
        assertEquals(ExternalSendResult.Sent("txid"), service(source).send(SendBalance.CORE, core, amount, isMax = false))
    }

    @Test
    fun coreMax_aShortfallFromTheFunnel_isNotSent() = runBlocking {
        // The fee came out a few duffs above the reserve, or funds left after the checks: the
        // SDK build is short and the funnel refuses it before broadcast.
        val shortfalls = listOf<() -> Exception>(
            // What sdkSendNotAttemptedException raises for the SDK's typed CoreInsufficientFunds.
            { IllegalStateException("the SDK send was not attempted (core send failed pre-broadcast)") },
            { InsufficientFundsException("insufficient funds") },
            { org.bitcoinj.core.InsufficientMoneyException(org.bitcoinj.core.Coin.valueOf(1L)) }
        )
        for (shortfall in shortfalls) {
            val source = source().apply { coreSend = { throw shortfall() } }
            val result = service(source).send(SendBalance.CORE, core, Dash(5_000_000L), isMax = true, coreMaxFee = Dash(561L))
            assertTrue("$result", result is ExternalSendResult.NotSent)
            assertEquals(listOf("sendCore"), source.calls)
        }
    }

    @Test
    fun coreToShielded_completed_isSent_pendingRetry_isInterrupted() = runBlocking {
        val source = source()
        assertEquals(
            ExternalSendResult.Sent(SHIELD_LOCK_TXID),
            service(source).send(SendBalance.CORE, shielded, amount, false)
        )
        // The lock is the amount plus the pool fee (ceil(2_000_500 credits) + 50_000 duffs).
        assertEquals(listOf(amount + Dash(52_001L)), source.shieldedAmounts)

        source.shieldFromCoreResult = {
            SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY))
        }
        assertEquals(
            ExternalSendResult.InterruptedCompletesAutomatically,
            service(source).send(SendBalance.CORE, shielded, amount, false)
        )
    }

    @Test
    fun coreToShielded_lockTxIdMissingOrMalformed_isStillSent_withoutATxId() = runBlocking {
        for (txId in listOf(null, "", "not-a-txid", SHIELD_LOCK_TXID.dropLast(1), "zz" + SHIELD_LOCK_TXID.drop(2))) {
            val source = source().apply {
                shieldFromCoreResult = {
                    SdkWriteResult.Broadcast(ShieldToAddressOutcome(ShieldFromWalletOutcome.COMPLETED, txId))
                }
            }
            assertEquals(
                "txid $txId",
                ExternalSendResult.Sent(null),
                service(source).send(SendBalance.CORE, shielded, amount, false)
            )
        }
    }

    @Test
    fun coreToOwnIdentity_topsUpInDuffs_reportingTheTopUpLockTxId() = runBlocking {
        val source = source()
        assertEquals(
            ExternalSendResult.Sent(TOP_UP_LOCK_TXID),
            service(source).send(SendBalance.CORE, ownIdentity, amount, false)
        )
        assertEquals(listOf("coreTopUpIdentity"), source.calls)
        assertEquals(100_000L, source.lastDuffs)
    }

    @Test
    fun coreToOwnIdentity_lockTxIdUnknown_isStillSent_andFailuresKeepTheirClass() = runBlocking {
        val source = source().apply { coreTopUpResult = { SdkWriteResult.Broadcast(TopUpOutcome(1L, null)) } }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.CORE, ownIdentity, amount, false))

        source.coreTopUpResult = { SdkWriteResult.Ambiguous(IllegalStateException("unknown")) }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source).send(SendBalance.CORE, ownIdentity, amount, false)
        )
        source.coreTopUpResult = { SdkWriteResult.NotBroadcast("a top-up is already in progress") }
        assertTrue(service(source).send(SendBalance.CORE, ownIdentity, amount, false) is ExternalSendResult.NotSent)
    }

    @Test
    fun coreToOwnIdentity_theTopUpMinimumRefusal_isNotSentBelowTopUpMinimum() = runBlocking {
        val source = source().apply {
            coreTopUpResult = { SdkWriteResult.NotBroadcast(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON) }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM),
            service(source).send(SendBalance.CORE, ownIdentity, amount, false)
        )
    }

    @Test
    fun coreToOwnIdentity_anEarlierTopUpCompletedInstead_isNotSent_neverReportedAsThisSend() = runBlocking {
        val source = source().apply {
            coreTopUpResult = {
                SdkWriteResult.Broadcast(TopUpOutcome(1L, TOP_UP_LOCK_TXID, resumedEarlier = true))
            }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, ownIdentity, amount, false)
        )
        assertEquals(listOf("coreTopUpIdentity"), source.calls)
    }

    // ── Core → someone else's identity ───────────────────────────────

    private fun externalLock(
        firstByte: Byte,
        recipient: ByteArray = otherId,
        status: TrackedAssetLock.Status = TrackedAssetLock.Status.BROADCAST
    ) = TrackedAssetLock(
        outpointTxid = ByteArray(32) { if (it == 0) firstByte else 0 },
        outpointVout = 0,
        fundingType = TrackedAssetLock.FundingType.IDENTITY_TOP_UP_NOT_BOUND,
        status = status,
        registrationIndex = 0,
        instantLockPresent = false,
        chainLockHeight = 0,
        identityRecipient = recipient
    )

    @Test
    fun coreToSomeoneElsesIdentity_usesTheExternalTopUp_inDuffs_neverTheManagedOne() = runBlocking {
        val source = source()
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.CORE, otherIdentity, amount, false))
        assertEquals(listOf("coreTopUpExternalIdentity"), source.calls)
        assertArrayEquals(otherId, source.lastToId)
        assertArrayEquals(otherId, source.lastLockQueryId)
        assertEquals(100_000L, source.lastDuffs)
    }

    @Test
    fun coreToIdentity_theSdkWalletDoesNotManage_usesTheExternalTopUp() = runBlocking {
        // No identity at all, or the user's identity record without the SDK wallet managing it.
        for ((src, to) in listOf(
            source(ownIdentity = null, managed = emptyList()) to otherIdentity,
            source(managed = emptyList()) to ownIdentity
        )) {
            assertEquals("$to", ExternalSendResult.Sent(null), service(src).send(SendBalance.CORE, to, amount, false))
            assertEquals("$to", listOf("coreTopUpExternalIdentity"), src.calls)
        }
    }

    @Test
    fun coreToIdentity_managedSetUnreadable_isNotSent_withNoCall() = runBlocking {
        val source = source().apply { managedRead = { throw IllegalStateException("wallet not loaded") } }
        for (to in listOf(ownIdentity, otherIdentity)) {
            assertEquals(
                "$to",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(source).send(SendBalance.CORE, to, amount, false)
            )
        }
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToSomeoneElsesIdentity_platformHasNoSuchIdentity_isNotSent() = runBlocking {
        val source = source().apply {
            externalTopUp = { throw DashSdkError.NotFound("Identity not found: $otherIdBase58", null) }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf("coreTopUpExternalIdentity"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_aPreBroadcastFailureAfterTheLockWasBuilt_mayHaveGoneThrough() = runBlocking {
        // The refusal reads as pre-broadcast, but a lock recording this identity now exists.
        var built = false
        val source = source().apply {
            externalLocks = { if (built) listOf(externalLock(4)) else emptyList() }
            externalTopUp = {
                built = true
                throw DashSdkError.InvalidState("proof", null)
            }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
    }

    @Test
    fun coreToSomeoneElsesIdentity_aPreBroadcastFailureAfterTheSdkReportedTheLockBuilt_mayHaveGoneThrough() =
        runBlocking {
            // platform#5933: the build callback ran, so a lock may be tracked even though the
            // lock list, read again, shows none.
            val source = source().apply {
                externalReportsBuilt = true
                externalTopUp = { throw DashSdkError.InvalidState("proof", null) }
            }
            assertEquals(
                ExternalSendResult.MayHaveGoneThrough,
                service(source).send(SendBalance.CORE, otherIdentity, amount, false)
            )
        }

    @Test
    fun coreToSomeoneElsesIdentity_aLockAbandonedOrRejectedBeforeSend_isNotSent_evenAfterItWasBuilt() = runBlocking {
        // platform#5933: code 93 (the row could not be stored) and a definitive Core rejection
        // both remove the lock and release its inputs: nothing was sent.
        for (failure in listOf<Exception>(
            DashSdkError.PlatformWallet.AssetLockAbandonedBeforeSend("row not stored"),
            DashSdkError.PlatformWallet.TransactionBroadcastRejected("rejected by core")
        )) {
            val source = source().apply {
                externalReportsBuilt = true
                externalTopUp = { throw failure }
            }
            val result = service(source).send(SendBalance.CORE, otherIdentity, amount, false)
            assertTrue("$failure: $result", result is ExternalSendResult.NotSent)
        }
    }

    @Test
    fun coreToSomeoneElsesIdentity_lockListUnreadableAfterAFailure_mayHaveGoneThrough() = runBlocking {
        var reads = 0
        val source = source().apply {
            // The reads before and after waiting for a drain pass succeed; the re-read after the failure does not.
            externalLocks = { if (reads++ < 2) emptyList() else throw IllegalStateException("closed") }
            externalTopUp = { throw DashSdkError.NotFound("Identity not found", null) }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
    }

    @Test
    fun coreToSomeoneElsesIdentity_unconfirmedOutcome_mayHaveGoneThrough() = runBlocking {
        val source = source().apply {
            externalTopUp = { throw DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("unconfirmed") }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
    }

    @Test
    fun coreToSomeoneElsesIdentity_anInterruptedEarlierLock_isResumed_neverRebuilt() = runBlocking {
        val earlier = externalLock(5)
        val source = source().apply { externalLocks = { listOf(earlier) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
        assertEquals(listOf(earlier), source.resumedLocks)
    }

    @Test
    fun coreToSomeoneElsesIdentity_resumeOfTheEarlierLockFails_neverBuildsANewOne() = runBlocking {
        val source = source().apply {
            externalLocks = { listOf(externalLock(5)) }
            resumeRecorded = { throw DashSdkError.NetworkError("timeout") }
        }
        // The earlier lock's top-up may have executed: never Not sent, and never a fresh lock.
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_aKnownStaleConsumedLock_isSkipped_andThisTopUpBuilt() = runBlocking {
        // "Recovered from chain" (5) before the resume and when the send began: Platform already
        // rejected it as consumed once (or a restore rebuilt it). Skipped, or no later send
        // could ever top up this identity.
        val stale = externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)
        val source = source().apply {
            externalLocks = { listOf(stale) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
        }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.CORE, otherIdentity, amount, false))
        assertEquals(listOf("resumeTopUpToRecordedRecipient", "coreTopUpExternalIdentity"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_aListedLockFirstFoundConsumed_answersTheRequest_andBuildsNothing() = runBlocking {
        // #1710 third review (blocker): still listed after the wait, not yet "recovered from
        // chain", and rejected as consumed: a submission whose result was lost completed it.
        // This is the first anyone learns it; the earlier top-up answers this request.
        val source = source().apply {
            externalLocks = { listOf(externalLock(5)) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_aDrainLearningTheLockConsumedWhileTheSendWaits_answersTheRequest() = runBlocking {
        // A drain got the consumed rejection (and the SDK recorded the lock "recovered from
        // chain") while this send waited: open, not 5, when the send began. Not known stale.
        var lock = externalLock(5)
        val source = source().apply {
            externalLocks = { listOf(lock) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
            whileWaitingForRecovery = { lock = externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN) }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_skipsOnlyKnownStaleLocks_thenAnswersWithTheFirstOneFoundConsumed() = runBlocking {
        val stale = externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)
        val fresh = externalLock(6)
        val source = source().apply {
            externalLocks = { listOf(stale, fresh) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertEquals(listOf(stale, fresh), source.resumedLocks)
        assertFalse("coreTopUpExternalIdentity" in source.calls)
    }

    @Test
    fun coreToOwnIdentity_anUnconfirmedTopUp_schedulesRecovery_aConfirmedOneDoesNot() = runBlocking {
        // #1710 fourth review (sweep): the managed route's "may have gone through" left its lock
        // to the periodic check; it schedules the recovery drain as the external route does.
        var scheduled = 0
        fun serviceScheduling(src: FakeSource) = ExternalSendServiceImpl(
            src,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            fundingSelection = FundingSelectionLock(),
            scheduleTopUpRecovery = { scheduled++ }
        )
        val unconfirmed = source().apply {
            coreTopUpResult = { SdkWriteResult.Ambiguous(IllegalStateException("unconfirmed")) }
        }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, serviceScheduling(unconfirmed).send(SendBalance.CORE, ownIdentity, amount, false))
        assertEquals(1, scheduled)
        serviceScheduling(source()).send(SendBalance.CORE, ownIdentity, amount, false)
        assertEquals(1, scheduled)
    }

    @Test
    fun coreToSomeoneElsesIdentity_schedulesRecovery_onceBeforeTheResumeOrBuild_andNeverWhenNothingIsAttempted() =
        runBlocking {
            // coderabbit 5076551653: a send that may have gone through (or a process death
            // mid-call) is completed by the drain worker, scheduled before the call. The worker
            // waits for this send's exclusion before draining.
            var scheduled = 0
            fun serviceScheduling(src: FakeSource) = ExternalSendServiceImpl(
                src,
                AddressNetwork.DASH_TESTNET,
                FakeStore(),
                ioDispatcher = Dispatchers.Unconfined,
                fundingSelection = FundingSelectionLock(),
                scheduleTopUpRecovery = {
                    assertTrue("scheduled inside the exclusion", src.excludingRecovery)
                    scheduled++
                }
            )
            val unconfirmed = source().apply {
                externalTopUp = { throw DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("unconfirmed") }
            }
            assertEquals(
                ExternalSendResult.MayHaveGoneThrough,
                serviceScheduling(unconfirmed).send(SendBalance.CORE, otherIdentity, amount, false)
            )
            assertEquals(1, scheduled)
            // Resume and build in one send: still once.
            val both = source().apply {
                externalLocks = { listOf(externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)) }
                resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
            }
            assertEquals(ExternalSendResult.Sent(null), serviceScheduling(both).send(SendBalance.CORE, otherIdentity, amount, false))
            assertEquals(2, scheduled)
            // Nothing attempted (below the minimum): nothing scheduled.
            serviceScheduling(source()).send(SendBalance.CORE, otherIdentity, Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS - 1), false)
            assertEquals(2, scheduled)
            // A failing enqueue changes nothing.
            val failing = source()
            val result = ExternalSendServiceImpl(
                failing,
                AddressNetwork.DASH_TESTNET,
                FakeStore(),
                ioDispatcher = Dispatchers.Unconfined,
                fundingSelection = FundingSelectionLock(),
                scheduleTopUpRecovery = { throw IllegalStateException("WorkManager not initialized") }
            ).send(SendBalance.CORE, otherIdentity, amount, false)
            assertEquals(ExternalSendResult.Sent(null), result)
        }

    @Test
    fun coreToSomeoneElsesIdentity_theLookupAndTheResumeOrBuild_runWithNoRecoveryDrain() = runBlocking {
        // #1710 review: a drain consuming the lock the lookup found, before this send resumed
        // it, left the send building a second lock. Lookup, resume and build share one exclusion.
        val resumes = source().apply {
            externalLocks = { listOf(externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
        }
        assertEquals(ExternalSendResult.Sent(null), service(resumes).send(SendBalance.CORE, otherIdentity, amount, false))
        assertEquals(1, resumes.excludingRecoveryEntries)
        assertEquals(
            listOf("unresolvedExternalTopUpLocks", "resumeTopUpToRecordedRecipient", "coreTopUpExternalIdentity"),
            resumes.callsExcludingRecovery
        )
    }

    @Test
    fun coreToSomeoneElsesIdentity_aDrainCompletingTheEarlierLockWhileTheSendWaits_buildsNothing() = runBlocking {
        // #1710 re-review: the send waited on the drain lock while that drain consumed the
        // earlier lock; the lookup inside then found nothing. That lock answers this request.
        var open = listOf(externalLock(5))
        val source = source().apply {
            externalLocks = { open }
            lockStatus = { 4 }
            whileWaitingForRecovery = { open = emptyList() }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToSomeoneElsesIdentity_anEarlierLockLeavingUnconsumedWhileTheSendWaits_isNeverCompleted() =
        runBlocking {
            // Gone from the open list but not consumed: never reported as a completed payment, and
            // nothing is built. Refunded, or still open but no longer offered: Not sent. No row,
            // another status, unreadable: may have gone through (#1710 third review), so the next
            // send never reads "nothing sent" and builds a second lock.
            val cases = listOf<Pair<() -> Int?, ExternalSendResult>>(
                { 7 } to ExternalSendResult.NotSent(NotSentReason.GENERIC),
                { 5 } to ExternalSendResult.NotSent(NotSentReason.GENERIC),
                { null } to ExternalSendResult.MayHaveGoneThrough,
                { 9 } to ExternalSendResult.MayHaveGoneThrough,
                { throw IllegalStateException("closed") } to ExternalSendResult.MayHaveGoneThrough
            )
            for ((status, expected) in cases) {
                var open = listOf(externalLock(5))
                val source = source().apply {
                    externalLocks = { open }
                    lockStatus = status
                    whileWaitingForRecovery = { open = emptyList() }
                }
                assertEquals(expected, service(source).send(SendBalance.CORE, otherIdentity, amount, false))
                assertTrue(source.calls.isEmpty())
            }
        }

    @Test
    fun coreToSomeoneElsesIdentity_nothingOpenBeforeOrAfterTheWait_buildsNormally() = runBlocking {
        val source = source().apply { whileWaitingForRecovery = {} }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.CORE, otherIdentity, amount, false))
        assertEquals(listOf("coreTopUpExternalIdentity"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_aFailedReadBeforeTheWait_isNotSent_withoutWaiting() = runBlocking {
        val source = source().apply { externalLocks = { throw IllegalStateException("closed") } }
        assertTrue(service(source).send(SendBalance.CORE, otherIdentity, amount, false) is ExternalSendResult.NotSent)
        assertEquals(0, source.excludingRecoveryEntries)
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToSomeoneElsesIdentity_aLinkageErrorAfterTheLockWasBuilt_mayHaveGoneThrough() = runBlocking {
        // #1710 review: classified like any other failure, by the build callback and the re-read.
        var built = false
        val reread = source().apply {
            externalLocks = { if (built) listOf(externalLock(4)) else emptyList() }
            externalTopUp = {
                built = true
                throw UnsatisfiedLinkError("native method missing")
            }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(reread).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        val callback = source().apply {
            externalReportsBuilt = true
            externalTopUp = { throw UnsatisfiedLinkError("native method missing") }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(callback).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        // Neither signal: nothing was built.
        val none = source().apply { externalTopUp = { throw UnsatisfiedLinkError("native method missing") } }
        assertTrue(service(none).send(SendBalance.CORE, otherIdentity, amount, false) is ExternalSendResult.NotSent)
    }

    @Test
    fun coreToSomeoneElsesIdentity_lockListUnreadable_isNotSent_withNoCall() = runBlocking {
        val source = source().apply { externalLocks = { throw IllegalStateException("closed") } }
        assertTrue(service(source).send(SendBalance.CORE, otherIdentity, amount, false) is ExternalSendResult.NotSent)
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToSomeoneElsesIdentity_fundingGateClosed_orPendingPaymentExposed_isNotSent() = runBlocking {
        val closed = source().apply { gateOpen = { false } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED),
            service(closed).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertTrue(closed.calls.isEmpty())
        val blocked = source().apply { freshFundingAllowed = false }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
            service(blocked).send(SendBalance.CORE, otherIdentity, amount, false)
        )
        assertTrue(blocked.calls.isEmpty())
    }

    // ── Core → Identity below Platform's top-up minimum (MO-1121) ─────

    @Test
    fun coreToSomeoneElsesIdentity_belowTheTopUpMinimum_isNotSent_withNoBuild() = runBlocking {
        val source = source()
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM),
            service(source).send(SendBalance.CORE, otherIdentity, Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS - 1), false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToSomeoneElsesIdentity_atTheTopUpMinimum_isBuilt() = runBlocking {
        val source = source()
        assertEquals(
            ExternalSendResult.Sent(null),
            service(source).send(SendBalance.CORE, otherIdentity, Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS), false)
        )
        assertEquals(listOf("coreTopUpExternalIdentity"), source.calls)
        assertEquals(CORE_MIN_IDENTITY_TOP_UP_DUFFS, source.lastDuffs)
    }

    @Test
    fun coreToSomeoneElsesIdentity_belowTheTopUpMinimum_stillResumesAnEarlierLock() = runBlocking {
        val earlier = externalLock(5)
        val source = source().apply { externalLocks = { listOf(earlier) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED),
            service(source).send(SendBalance.CORE, otherIdentity, Dash(1_000L), false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
    }

    @Test
    fun coreToSomeoneElsesIdentity_belowTheMinimum_afterAConsumedEarlierLock_isNotSent_withNoBuild() = runBlocking {
        val source = source().apply {
            externalLocks = { listOf(externalLock(5, status = TrackedAssetLock.Status.RECOVERED_FROM_CHAIN)) }
            resumeRecorded = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("consumed") }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM),
            service(source).send(SendBalance.CORE, otherIdentity, Dash(1_000L), false)
        )
        assertEquals(listOf("resumeTopUpToRecordedRecipient"), source.calls)
    }

    @Test
    fun coreToOwnIdentity_theTopUpRefusesBelowTheMinimum_isNotSent() = runBlocking {
        val source = source().apply { coreTopUpResult = { SdkWriteResult.NotBroadcast(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM),
            service(source).send(SendBalance.CORE, ownIdentity, Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS - 1), false)
        )
        assertEquals(listOf("coreTopUpIdentity"), source.calls)
    }

    @Test
    fun shieldedToEachDestination_callsItsShieldedWrite() = runBlocking {
        val expected = mapOf(
            core to "shieldedWithdrawToCore",
            shielded to "shieldedTransfer",
            platform to "shieldedUnshield",
            otherIdentity to "shieldedTopUpIdentity"
        )
        for ((dest, call) in expected) {
            val source = source()
            assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.SHIELDED, dest, amount, false))
            assertEquals(listOf(call), source.calls)
            // To Core the asset unlock's Core fee is withdrawn on top: the recipient gets `amount`.
            val expectedValue = if (dest == core) Dash(amount.duffs + withdrawalCoreFeeDuffs()) else amount
            assertEquals(listOf(expectedValue), source.shieldedAmounts)
        }
    }

    @Test
    fun shieldedToCoreMax_isWhatTheRecipientReceives_withdrawsItPlusTheCoreFee_andNeedsTheMinimum() = runBlocking {
        // D-60S4-01: a Max withdraws the Core fee on top, as a typed amount does.
        val source = source()
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.SHIELDED, core, amount, isMax = true))
        assertEquals(listOf(Dash(amount.duffs + withdrawalCoreFeeDuffs())), source.shieldedAmounts)

        // Pool fee 2 001 duffs: 30 361 − 2 001 = 28 360 duffs gross, exactly DPP's minimum
        // (1 000 duffs + the 27 360-duff Core fee at 144 duffs/byte): the Max is the 1 000 the
        // recipient receives.
        assertEquals(28_360L, platformMinWithdrawalCredits() / 1_000L)
        source.shieldedBalance = Dash(30_361L)
        val max = requireNotNull(service(source).maxSendable(SendBalance.SHIELDED, balanceKindOf(core)))
        assertEquals(Dash(1_000L), max)
        // Max + the Core fee + the pool fee is the whole balance.
        assertEquals(Dash(30_361L), max + Dash(withdrawalCoreFeeDuffs()) + Dash(2_001L))
        val atMin = source()
        assertEquals(ExternalSendResult.Sent(null), service(atMin).send(SendBalance.SHIELDED, core, max, isMax = true))
        assertEquals(listOf(Dash(28_360L)), atMin.shieldedAmounts)
        // One duff less: no Max.
        source.shieldedBalance = Dash(30_360L)
        assertNull(service(source).maxSendable(SendBalance.SHIELDED, balanceKindOf(core)))
        // Other destinations keep the plain positive bound.
        assertEquals(Dash(28_359L), service(source).maxSendable(SendBalance.SHIELDED, balanceKindOf(shielded)))
    }

    /**
     * The pairs whose protocol minimum had no send-time check of their own (DPP rejected them only
     * while validating the signed transition) are refused before any call, by [minimumSendAmount].
     */
    @Test
    fun belowThePairMinimum_isNotSent_withNoCall_andTheMinimumItselfIsSent() = runBlocking {
        val cases = listOf(
            // source, destination, isMax, minimum duffs, the write the minimum makes
            Triple(SendBalance.PLATFORM to platform, false, 500L) to "platformTransfer",
            Triple(SendBalance.IDENTITY to platform, false, 500L) to "identityTransferToAddress",
            // Typed Shielded → Core had no wallet-side minimum before #1807; a Max is the
            // recipient amount too (D-60S4-01), so both need 1 000 duffs.
            Triple(SendBalance.SHIELDED to core, false, 1_000L) to "shieldedWithdrawToCore",
            Triple(SendBalance.SHIELDED to core, true, 1_000L) to "shieldedWithdrawToCore",
            // (Platform → Core: platformToCore_belowTheWithdrawalMinimum_isNotSent_withNoRead.)
            Triple(SendBalance.IDENTITY to core, false, 1_000L) to "identityWithdraw"
        )
        for ((case, call) in cases) {
            val (pair, isMax, minimum) = case
            val (from, to) = pair
            val below = source()
            assertEquals(
                "$from → $to Max=$isMax",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(below).send(from, to, Dash(minimum - 1), isMax)
            )
            assertTrue(below.calls.isEmpty())
            val at = source()
            assertEquals(ExternalSendResult.Sent(null), service(at).send(from, to, Dash(minimum), isMax))
            assertEquals(listOf(call), at.calls)
        }
        // The unshield has no output minimum.
        val unshield = source()
        assertEquals(ExternalSendResult.Sent(null), service(unshield).send(SendBalance.SHIELDED, platform, Dash(1L), false))
    }

    @Test
    fun shieldedToIdentity_passesThe32ByteId() = runBlocking {
        val source = source()
        service(source).send(SendBalance.SHIELDED, otherIdentity, amount, false)
        assertArrayEquals(otherId, source.lastToId)
    }

    @Test
    fun platformToPlatform_transfersCredits_toTheDecodedAddress() = runBlocking {
        val source = source()
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, platform, amount, false))
        assertEquals(amountCredits, source.lastCredits)
        assertEquals(0, source.lastPlatformTo?.addressType)
        assertArrayEquals(hash20, source.lastPlatformTo?.hash)
    }

    @Test
    fun platformToIdentity_spendsExactlyTheAmount_fromTheAddresses() = runBlocking {
        val source = source().apply {
            platformBalances = {
                listOf(FundingInput(0, ByteArray(20) { 1 }, 460_000_000L), FundingInput(0, ByteArray(20) { 2 }, 70_000_000L))
            }
        }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, ownIdentity, amount, false))
        assertEquals(amountCredits, source.lastInputs?.sumOf { it.credits })
        assertArrayEquals(ownId, source.lastToId)
    }

    // ── Platform → Identity fee reserve and Max ───────────────────────

    @Test
    fun platformToIdentity_feePayerKeepsTheReserve_forBothTopUpCalls() = runBlocking {
        for ((to, call) in listOf(ownIdentity to "platformTopUpIdentity", otherIdentity to "platformTopUpExternalIdentity")) {
            // 0x01 sorts first: it pays the fee from what it keeps, so it keeps the reserve.
            val source = source().apply { platformBalances = { listOf(address(1, 450_000_000L), address(2, 80_000_000L)) } }
            assertEquals("$to", ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, to, amount, false))
            assertEquals("$to", listOf(call), source.calls)
            val inputs = requireNotNull(source.lastInputs)
            assertEquals(amountCredits, inputs.sumOf { it.credits })
            val payer = inputs.first { it.hash[0] == 1.toByte() }
            assertTrue("$to", 450_000_000L - payer.credits >= PLATFORM_TOP_UP_FEE_RESERVE_CREDITS)
        }
    }

    @Test
    fun platformToIdentity_anAmountThatWouldEmptyTheFeePayer_isRefusedBeforeTheCall() = runBlocking {
        // One address: everything it holds would leave nothing for the fee.
        for (to in listOf(ownIdentity, otherIdentity)) {
            val source = source().apply { platformBalances = { listOf(address(1, 500_000_000L)) } }
            assertEquals(
                "$to",
                ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
                service(source).send(SendBalance.PLATFORM, to, Dash(500_000L), false)
            )
            assertTrue("$to", source.calls.isEmpty())
        }
    }

    @Test
    fun platformToIdentityMax_isWhatTheSendAccepts_forBothTopUpCalls() = runBlocking {
        val balances = listOf(address(1, 2_039_398_000L), address(2, 300_000_000L))
        val expected = (2_039_398_000L - PLATFORM_TOP_UP_FEE_RESERVE_CREDITS + 300_000_000L) / 1_000L
        for ((to, call) in listOf(ownIdentity to "platformTopUpIdentity", otherIdentity to "platformTopUpExternalIdentity")) {
            val source = source().apply { platformBalances = { balances } }
            val max = requireNotNull(service(source).maxSendable(SendBalance.PLATFORM, balanceKindOf(to)))
            assertEquals("$to", expected, max.duffs)
            assertEquals("$to", ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, to, max, true))
            assertEquals("$to", listOf(call), source.calls)
            assertEquals("$to", max.duffs * 1_000L, source.lastInputs?.sumOf { it.credits })

            val over = source().apply { platformBalances = { balances } }
            assertEquals(
                "$to",
                ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
                service(over).send(SendBalance.PLATFORM, to, Dash(max.duffs + 1), false)
            )
            assertTrue("$to", over.calls.isEmpty())
        }
    }

    @Test
    fun platformToIdentityMax_unknownOrTooSmall_isNull() = runBlocking {
        val cases = listOf<(FakeSource) -> Unit>(
            { s -> s.platformBalances = { throw IllegalStateException("SDK wallet not loaded") } },
            { s ->
                s.platformBalances = { listOf(address(1, 900_000_000L)) }
                s.minInput = { throw IllegalStateException("SDK wallet not loaded") }
            },
            { s ->
                s.platformBalances = { listOf(address(1, 900_000_000L)) }
                s.minInput = { 0L }
            },
            // No address can keep the reserve, or what is left is below the funding minimum.
            { s -> s.platformBalances = { listOf(address(1, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS + 50_000L)) } },
            { s -> s.platformBalances = { listOf(address(1, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS + 199_999L)) } },
            { s -> s.platformBalances = { emptyList() } }
        )
        for ((index, setUp) in cases.withIndex()) {
            val source = source().apply(setUp)
            assertNull("case $index", service(source).maxSendable(SendBalance.PLATFORM, balanceKindOf(otherIdentity)))
            assertTrue(source.calls.isEmpty())
        }
        assertNull(service(source(bound = listOf(null))).maxSendable(SendBalance.PLATFORM, balanceKindOf(ownIdentity)))
        // The smallest top-up DPP accepts: exactly the funding minimum.
        val atMin = source().apply { platformBalances = { listOf(address(1, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS + 200_000L)) } }
        assertEquals(Dash(200L), service(atMin).maxSendable(SendBalance.PLATFORM, balanceKindOf(otherIdentity)))
    }

    @Test
    fun platformToIdentity_unreadableMinimumInput_orBelowTheFundingMinimum_isNotSent() = runBlocking {
        val unreadable = source().apply {
            platformBalances = { listOf(address(1, 900_000_000L)) }
            minInput = { throw IllegalStateException("SDK wallet not loaded") }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(unreadable).send(SendBalance.PLATFORM, otherIdentity, amount, false)
        )
        assertTrue(unreadable.calls.isEmpty())
        val tiny = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(tiny).send(SendBalance.PLATFORM, otherIdentity, Dash(199L), false)
        )
        assertTrue(tiny.calls.isEmpty())
    }

    @Test
    fun platformToManagedIdentity_usesTopUpFromAddresses() = runBlocking {
        val source = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, ownIdentity, amount, false))
        assertEquals(listOf("platformTopUpIdentity"), source.calls)
        assertArrayEquals(ownId, source.lastToId)
        assertEquals(amountCredits, source.lastInputs?.sumOf { it.credits })
    }

    @Test
    fun platformToSomeoneElsesIdentity_usesTheExternalTopUp() = runBlocking {
        val source = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, otherIdentity, amount, false))
        assertEquals(listOf("platformTopUpExternalIdentity"), source.calls)
        assertArrayEquals(otherId, source.lastToId)
        assertEquals(amountCredits, source.lastInputs?.sumOf { it.credits })
    }

    @Test
    fun platformToIdentity_theSdkWalletDoesNotManage_usesTheExternalTopUp() = runBlocking {
        // No identity at all, or the user's identity record without the SDK wallet managing
        // it: either way the managed top-up would not find it; the external one fetches it.
        for ((src, to) in listOf(
            source(ownIdentity = null, managed = emptyList()) to otherIdentity,
            source(ownIdentity = null, managed = emptyList()) to ownIdentity,
            source(managed = emptyList()) to ownIdentity
        )) {
            src.platformBalances = { listOf(address(1, 900_000_000L)) }
            assertEquals("$to", ExternalSendResult.Sent(null), service(src).send(SendBalance.PLATFORM, to, amount, false))
            assertEquals("$to", listOf("platformTopUpExternalIdentity"), src.calls)
        }
    }

    @Test
    fun platformToIdentity_managedSetUnreadable_isNotSent_withNoCall() = runBlocking {
        val source = source().apply {
            platformBalances = { listOf(address(1, 900_000_000L)) }
            managedRead = { throw IllegalStateException("wallet not loaded") }
        }
        for (to in listOf(ownIdentity, otherIdentity)) {
            assertEquals(
                "$to",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(source).send(SendBalance.PLATFORM, to, amount, false)
            )
        }
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun platformToSomeoneElsesIdentity_platformHasNoSuchIdentity_isNotSent() = runBlocking {
        val source = source().apply {
            platformBalances = { listOf(address(1, 900_000_000L)) }
            nativeWrite = { throw DashSdkError.NotFound("Identity not found: $otherIdBase58", null) }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, otherIdentity, amount, false)
        )
        assertEquals(listOf("platformTopUpExternalIdentity"), source.calls)
    }

    @Test
    fun platformToIdentity_cannotCover_isInsufficient_noCall() = runBlocking {
        val source = source().apply { platformBalances = { listOf(FundingInput(0, ByteArray(20) { 1 }, 1_000L)) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            service(source).send(SendBalance.PLATFORM, ownIdentity, amount, false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun identitySource_callsEachCreditsWrite_fromTheOwnIdentity() = runBlocking {
        val expected = mapOf(core to "identityWithdraw", platform to "identityTransferToAddress", otherIdentity to "identityTransfer")
        for ((dest, call) in expected) {
            val source = source()
            assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.IDENTITY, dest, amount, false))
            assertEquals(listOf(call), source.calls)
            assertArrayEquals(ownId, source.lastFromId)
            // A withdrawal to Core withdraws the Core fee on top: the recipient gets `amount`.
            val expectedCredits = if (dest == core) amountCredits + withdrawalCoreFeeCredits() else amountCredits
            assertEquals(expectedCredits, source.lastCredits)
        }
    }

    @Test
    fun identityToCore_outsideTheWithdrawalBounds_isNotSent_withNoCall() = runBlocking {
        // 999 duffs + the 27 360-duff Core fee is below 1 000 000 + 27 360 000 credits.
        for (outside in listOf(Dash(999L), Dash(PLATFORM_MAX_WITHDRAWAL_CREDITS / 1_000L))) {
            val source = source()
            assertEquals(
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(source).send(SendBalance.IDENTITY, core, outside, false)
            )
            assertTrue(source.calls.isEmpty())
        }
        val source = source()
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.IDENTITY, core, Dash(1_000L), false))
        assertEquals(platformMinWithdrawalCredits(), source.lastCredits)
    }

    @Test
    fun coreWithdrawalCredits_addsTheCoreFee_andBoundsTheGrossAmount() {
        // 190 bytes × the SDK's 144 duffs/byte.
        assertEquals(27_360L, withdrawalCoreFeeDuffs())
        assertEquals(27_360_000L, withdrawalCoreFeeCredits())
        assertEquals(28_360_000L, platformMinWithdrawalCredits())
        assertEquals(amountCredits + 27_360_000L, coreWithdrawalCreditsOrNull(amountCredits))
        assertEquals(platformMinWithdrawalCredits(), coreWithdrawalCreditsOrNull(1_000_000L))
        assertNull(coreWithdrawalCreditsOrNull(999_999L))
        assertEquals(
            PLATFORM_MAX_WITHDRAWAL_CREDITS,
            coreWithdrawalCreditsOrNull(PLATFORM_MAX_WITHDRAWAL_CREDITS - withdrawalCoreFeeCredits())
        )
        assertNull(coreWithdrawalCreditsOrNull(PLATFORM_MAX_WITHDRAWAL_CREDITS - withdrawalCoreFeeCredits() + 1))
        assertNull(coreWithdrawalCreditsOrNull(Long.MAX_VALUE))
    }

    @Test
    fun withdrawalsToCore_whenTheSdkRateIsUnreadable_areNotSent_withNoCall_andHaveNoFeeOrMax() = runBlocking {
        // A JVM test cannot load the native library: the SDK read fails, as on a broken install.
        WithdrawalCoreFeeRate.clearForTests()
        try {
            assertNull(WithdrawalCoreFeeRate.duffsPerByteOrNull())
            for (from in listOf(SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY)) {
                val source = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
                assertEquals(
                    "$from",
                    ExternalSendResult.NotSent(NotSentReason.GENERIC),
                    service(source).send(from, core, amount, false)
                )
                assertTrue("$from", source.calls.isEmpty())
                // Unknown, never a guessed rate.
                assertNull("$from", service(source).estimateFee(from, balanceKindOf(core)))
            }
            val source = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
            assertNull(service(source).maxSendable(SendBalance.SHIELDED, balanceKindOf(core)))
            assertNull(service(source).maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
            // Other destinations do not need the rate.
            assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, platform, amount, false))
        } finally {
            useSdkWithdrawalCoreFeeRate()
        }
    }

    // ── int37 pairs: Platform → Core, Platform / Identity → Shielded ──

    /** A P2PKH Platform-address balance whose 20-byte hash is all [b]. */
    private fun address(b: Int, credits: Long) = FundingInput(0, ByteArray(20) { b.toByte() }, credits)

    @Test
    fun platformToCore_withdrawsExactlyTheAmount_feePayerKeepsTheReserve() = runBlocking {
        val reserve = 400_500_000L
        val source = source().apply {
            // Hash 0x01 sorts first: it pays the fee, so it must keep the reserve.
            platformBalances = { listOf(address(1, 450_000_000L), address(2, 80_000_000L)) }
        }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, core, amount, false))
        assertEquals(listOf("platformWithdraw"), source.calls)
        assertEquals(core.address, source.lastCoreAddress)
        val inputs = requireNotNull(source.lastInputs)
        // The amount plus the Core fee DPP takes out of the withdrawal: the recipient gets `amount`.
        assertEquals(amountCredits + withdrawalCoreFeeCredits(), inputs.sumOf { it.credits })
        val payer = inputs.first { it.hash[0] == 1.toByte() }
        assertTrue(450_000_000L - payer.credits >= reserve)
        assertTrue(inputs.all { input -> input.credits <= (if (input.hash[0] == 1.toByte()) 450_000_000L else 80_000_000L) })
    }

    @Test
    fun platformToCore_refusals_beforeAnythingIsSigned_areNotSent_withNoCall() = runBlocking {
        val funded = listOf(address(1, 900_000_000L))
        val cases = listOf<Pair<(FakeSource) -> Unit, ExternalSendResult>>(
            // Cannot cover amount + the fee payer's reserve.
            { s: FakeSource -> s.platformBalances = { listOf(address(1, 450_000_000L)) } } to
                ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            { s: FakeSource ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { PlatformWithdrawalPreflight(false, 0L) }
            } to ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            // A zero fee estimate is unknown, never free.
            { s: FakeSource ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { PlatformWithdrawalPreflight(true, 0L) }
            } to ExternalSendResult.NotSent(NotSentReason.GENERIC),
            { s: FakeSource ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { throw java.io.IOException("dapi") }
            } to ExternalSendResult.NotSent(NotSentReason.GENERIC),
            { s: FakeSource ->
                s.platformBalances = { funded }
                s.minInput = { throw IllegalStateException("SDK wallet not loaded") }
            } to ExternalSendResult.NotSent(NotSentReason.GENERIC),
            { s: FakeSource -> s.platformBalances = { throw IllegalStateException("SDK wallet not loaded") } } to
                ExternalSendResult.NotSent(NotSentReason.GENERIC)
        )
        for ((setUp, expected) in cases) {
            val source = source().apply(setUp)
            assertEquals(expected, service(source).send(SendBalance.PLATFORM, core, amount, false))
            assertTrue(source.calls.isEmpty())
        }
    }

    @Test
    fun platformToCore_belowTheWithdrawalMinimum_isNotSent_withNoRead() = runBlocking {
        var read = false
        val source = source().apply {
            platformBalances = {
                read = true
                listOf(address(1, 900_000_000L))
            }
        }
        // 999 duffs + the 27 360-duff Core fee withdrawn on top = 28 359 000 credits < 1 000 000 + 190 × 144 × 1 000.
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, core, Dash(999L), false)
        )
        // Above 500 DASH gross (500 DASH + the Core fee).
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, core, Dash(PLATFORM_MAX_WITHDRAWAL_CREDITS / 1_000L), false)
        )
        assertTrue(source.calls.isEmpty())
        assertTrue(!read)
        // Exactly at the minimum (gross) is sent.
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, core, Dash(1_000L), false))
        assertEquals(platformMinWithdrawalCredits(), source.lastInputs?.sumOf { it.credits })
    }

    @Test
    fun platformToCore_outcomes_mapLikeTheOtherCreditsWrites() = runBlocking {
        val source = source().apply {
            platformBalances = { listOf(address(1, 900_000_000L)) }
            nativeWrite = { throw RuntimeException("connection reset") }
        }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source).send(SendBalance.PLATFORM, core, amount, false))

        source.nativeWrite = { throw DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("unconfirmed") }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source).send(SendBalance.PLATFORM, core, amount, false))

        source.nativeWrite = { throw DashSdkError.InvalidParameter("bad address") }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, core, amount, false)
        )
    }

    @Test
    fun platformAndIdentityToShielded_callTheirShieldWrite_withTheRecipient() = runBlocking {
        val platformSource = source()
        assertEquals(ExternalSendResult.Sent(null), service(platformSource).send(SendBalance.PLATFORM, shielded, amount, false))
        assertEquals(listOf("platformShieldTo"), platformSource.calls)
        assertEquals(shielded.address, platformSource.lastShieldAddress)
        assertEquals(listOf(amount), platformSource.shieldedAmounts)

        val identitySource = source()
        assertEquals(ExternalSendResult.Sent(null), service(identitySource).send(SendBalance.IDENTITY, shielded, amount, false))
        assertEquals(listOf("identityShieldTo"), identitySource.calls)
        assertEquals(shielded.address, identitySource.lastShieldAddress)
        assertArrayEquals(ownId, identitySource.lastFromId)
        assertEquals(listOf(amount), identitySource.shieldedAmounts)
    }

    @Test
    fun toShielded_outcomes_ambiguousIsMayHaveGoneThrough_notBroadcastIsNotSent_neverRetried() = runBlocking {
        for (from in listOf(SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            val ambiguous = source().apply {
                shieldedResult = {
                    SdkWriteResult.Ambiguous(DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unconfirmed"))
                }
            }
            // Even a Max is never retried for these sources.
            assertEquals(ExternalSendResult.MayHaveGoneThrough, service(ambiguous).send(from, shielded, amount, true))
            assertEquals(1, ambiguous.shieldedAmounts.size)

            val notBroadcast = source().apply {
                shieldedResult = {
                    SdkWriteResult.NotBroadcast(
                        "pre-broadcast",
                        RuntimeException("Insufficient shielded balance: available 1, required 2")
                    )
                }
            }
            assertEquals(
                ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
                service(notBroadcast).send(from, shielded, amount, true)
            )
            assertEquals(1, notBroadcast.shieldedAmounts.size)
        }
        val debitPending = source().apply {
            shieldedResult = { classifyBroadcastFailure(DashSdkError.PlatformWallet.ShieldedIdentityDebitPending("pending")) }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
            service(debitPending).send(SendBalance.IDENTITY, shielded, amount, false)
        )
    }

    @Test
    fun toShielded_gates_shieldedFlagOff_orWalletChanged_callNothing() = runBlocking {
        for (from in listOf(SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            val flagOff = source().apply { shieldedOn = { false } }
            assertEquals(ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED), service(flagOff).send(from, shielded, amount, false))
            assertTrue(flagOff.calls.isEmpty())

            val changed = source(bound = listOf(walletA, walletB))
            assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), service(changed).send(from, shielded, amount, false))
            assertTrue(changed.calls.isEmpty())
        }
        val changed = source(bound = listOf(walletA, walletB)).apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), service(changed).send(SendBalance.PLATFORM, core, amount, false))
        assertTrue(changed.calls.isEmpty())
    }

    @Test
    fun int37Pairs_haveNoMax_butPlatformToCore() = runBlocking {
        val service = service(source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } })
        for ((from, to) in listOf(SendBalance.PLATFORM to shielded, SendBalance.IDENTITY to shielded)) {
            assertNull("$from → $to", service.maxSendable(from, balanceKindOf(to)))
        }
        assertNull(service.estimateFee(SendBalance.IDENTITY, balanceKindOf(shielded)))
        assertNotNull(service.maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
    }

    // ── Platform / Identity fee estimates (the iOS wallet's figures) ──

    @Test
    fun platformAndIdentityFees_areTheIosApproximations() = runBlocking {
        val service = service(source())
        fun approx(duffs: Long) = FeeEstimate(Dash(duffs), exact = false)
        // Platform → Core: the preflight's 400_500_000 credits (400_500 duffs) + the 27_360-duff Core fee.
        assertEquals(approx(400_500L + withdrawalCoreFeeDuffs()), service.estimateFee(SendBalance.PLATFORM, balanceKindOf(core)))
        // Platform → Platform: 0.001 DASH.
        assertEquals(approx(100_000L), service.estimateFee(SendBalance.PLATFORM, balanceKindOf(platform)))
        // Platform → Shielded: the 2-action shielded fee, 2_000_500 credits rounded up.
        assertEquals(approx(2_001L), service.estimateFee(SendBalance.PLATFORM, balanceKindOf(shielded)))
        // Platform → Identity: the observed top-up fee, 41_500_000 credits.
        assertEquals(approx(41_500L), service.estimateFee(SendBalance.PLATFORM, balanceKindOf(ownIdentity)))
        // Identity → Core: DPP's credit_withdrawal minimum, 400_000_000 credits, + the 27_360-duff
        // Core fee withdrawn on top of the amount (as Platform → Core): 427_360_000 credits.
        assertEquals(427_360_000L, IDENTITY_TO_CORE_FEE_ESTIMATE_CREDITS + withdrawalCoreFeeCredits())
        assertEquals(approx(400_000L + withdrawalCoreFeeDuffs()), service.estimateFee(SendBalance.IDENTITY, balanceKindOf(core)))
        assertEquals(approx(427_360L), service.estimateFee(SendBalance.IDENTITY, balanceKindOf(core)))
        // Identity → Platform: credit_transfer_to_addresses 500_000 + one output 6_000_000 credits.
        assertEquals(approx(6_500L), service.estimateFee(SendBalance.IDENTITY, balanceKindOf(platform)))
        // No iOS figure: unchanged.
        assertNull(service.estimateFee(SendBalance.IDENTITY, balanceKindOf(shielded)))
        assertNull(service.estimateFee(SendBalance.IDENTITY, balanceKindOf(ownIdentity)))
    }

    @Test
    fun platformToCoreFee_roundsThePreflightUp_andIsNullWhenTheAccountCannotWithdraw() = runBlocking {
        val rounded = source().apply { withdrawalPreflight = { PlatformWithdrawalPreflight(true, 1_000_001L) } }
        assertEquals(
            FeeEstimate(Dash(1_001L + withdrawalCoreFeeDuffs()), exact = false),
            service(rounded).estimateFee(SendBalance.PLATFORM, balanceKindOf(core))
        )
        val cannot = source().apply { withdrawalPreflight = { PlatformWithdrawalPreflight(false, 0L) } }
        assertNull(service(cannot).estimateFee(SendBalance.PLATFORM, balanceKindOf(core)))
        val noFee = source().apply { withdrawalPreflight = { PlatformWithdrawalPreflight(true, 0L) } }
        assertNull(service(noFee).estimateFee(SendBalance.PLATFORM, balanceKindOf(core)))
        val unreadable = source().apply { withdrawalPreflight = { error("preflight unreadable") } }
        assertNull(service(unreadable).estimateFee(SendBalance.PLATFORM, balanceKindOf(core)))
        val unbound = source(bound = listOf(null))
        assertNull(service(unbound).estimateFee(SendBalance.PLATFORM, balanceKindOf(core)))
        // Platform → Shielded: unknown shielded fee stays unknown.
        val noShieldedFee = object : ExternalSendSource by source() {
            override suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long? = null
        }
        assertNull(
            ExternalSendServiceImpl(
                noShieldedFee,
                AddressNetwork.DASH_TESTNET,
                FakeStore(),
                ioDispatcher = Dispatchers.Unconfined,
                fundingSelection = FundingSelectionLock()
            ).estimateFee(SendBalance.PLATFORM, balanceKindOf(shielded))
        )
    }

    // ── Platform → Core Max ───────────────────────────────────────────

    @Test
    fun platformToCoreMax_isWhatTheSendAccepts_qaCase() = runBlocking {
        // MO-1121 QA: one address with 0.02039398 DASH. The fee payer keeps the preflight's
        // 400 500 000-credit reserve and DPP takes the 27 360-duff Core fee out of the withdrawal:
        // (2 039 398 000 − 400 500 000 − 27 360 000) / 1000 = 1 611 538 duffs.
        val source = source().apply { platformBalances = { listOf(address(1, 2_039_398_000L)) } }
        val max = service(source).maxSendable(SendBalance.PLATFORM, balanceKindOf(core))
        assertEquals(Dash(1_611_538L), max)

        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.PLATFORM, core, Dash(1_611_538L), true))
        assertEquals(2_039_398_000L - 400_500_000L, source.lastInputs?.sumOf { it.credits })

        // One duff over, and QA's 0.01739398, are refused before anything is signed.
        for (over in listOf(Dash(1_611_539L), Dash(1_739_398L))) {
            val refused = source().apply { platformBalances = { listOf(address(1, 2_039_398_000L)) } }
            assertEquals(
                "$over",
                ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
                service(refused).send(SendBalance.PLATFORM, core, over, false)
            )
            assertTrue(refused.calls.isEmpty())
        }
    }

    @Test
    fun platformToCoreMax_followsTheFeePayerRule() = runBlocking {
        // 0x01 sorts first and can pay the reserve: it and every later address join.
        val both = source().apply { platformBalances = { listOf(address(1, 450_000_000L), address(2, 80_000_000L)) } }
        val bothMax = requireNotNull(service(both).maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
        assertEquals((450_000_000L - 400_500_000L + 80_000_000L - withdrawalCoreFeeCredits()) / 1_000L, bothMax.duffs)
        assertEquals(ExternalSendResult.Sent(null), service(both).send(SendBalance.PLATFORM, core, bothMax, true))

        // 0x01 sorts first but cannot pay the reserve: only 0x02 alone can withdraw.
        val payerLast = source().apply { platformBalances = { listOf(address(1, 100_000_000L), address(2, 900_000_000L)) } }
        val lastMax = requireNotNull(service(payerLast).maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
        assertEquals((900_000_000L - 400_500_000L - withdrawalCoreFeeCredits()) / 1_000L, lastMax.duffs)
        assertEquals(ExternalSendResult.Sent(null), service(payerLast).send(SendBalance.PLATFORM, core, lastMax, true))
        val overLast = source().apply { platformBalances = { listOf(address(1, 100_000_000L), address(2, 900_000_000L)) } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            service(overLast).send(SendBalance.PLATFORM, core, Dash(lastMax.duffs + 1), false)
        )
    }

    @Test
    fun platformToCoreMax_unknownOrTooSmall_isNull() = runBlocking {
        val funded = listOf(address(1, 900_000_000L))
        val cases = listOf<(FakeSource) -> Unit>(
            { s -> s.platformBalances = { throw IllegalStateException("SDK wallet not loaded") } },
            { s ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { throw java.io.IOException("dapi") }
            },
            { s ->
                s.platformBalances = { funded }
                s.minInput = { throw IllegalStateException("SDK wallet not loaded") }
            },
            { s ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { PlatformWithdrawalPreflight(false, 0L) }
            },
            // A zero fee estimate is unknown, never free.
            { s ->
                s.platformBalances = { funded }
                s.withdrawalPreflight = { PlatformWithdrawalPreflight(true, 0L) }
            },
            // Below DPP's minimum withdrawal once the reserve and the Core fee are off: one
            // duff short of the gross minimum.
            { s -> s.platformBalances = { listOf(address(1, 400_500_000L + platformMinWithdrawalCredits() - 1_000L)) } },
            { s -> s.platformBalances = { emptyList() } }
        )
        for ((index, setUp) in cases.withIndex()) {
            val source = source().apply(setUp)
            assertNull("case $index", service(source).maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
            assertTrue(source.calls.isEmpty())
        }
        // No bound wallet: unknown.
        assertNull(service(source(bound = listOf(null))).maxSendable(SendBalance.PLATFORM, balanceKindOf(core)))
    }

    @Test
    fun maxPlatformWithdrawalCredits_matchesTheSelectorsLimits() {
        val reserve = 1_000L
        // At most 16 inputs: the payer and the 15 largest after it.
        val many = (1..20).map { address(it, 10_000L + it) }
        val max = requireNotNull(maxPlatformWithdrawalCredits(many, reserve, minInputCredits = 100L))
        // The best payer is 0x05: a later payer has fewer than 15 addresses after it.
        assertEquals(10_005L - reserve + (6..20).sumOf { 10_000L + it }, max)
        assertNotNull(selectPlatformWithdrawalInputs(many, max, reserve, 100L))
        assertNull(selectPlatformWithdrawalInputs(many, max + 1, reserve, 100L))
        // Inputs below the minimum and P2SH addresses never count.
        val mixed = listOf(address(1, 5_000L), address(2, 50L), FundingInput(1, ByteArray(20) { 3 }, 9_000L))
        assertEquals(4_000L, maxPlatformWithdrawalCredits(mixed, reserve, minInputCredits = 100L))
        // No address can pay the reserve.
        assertNull(maxPlatformWithdrawalCredits(listOf(address(1, 1_050L)), reserve, minInputCredits = 100L))
    }

    // ── selectPlatformWithdrawalInputs ────────────────────────────────

    @Test
    fun withdrawalSelection_singleInput_whenThePayerCoversAmountAndReserve() {
        val inputs = requireNotNull(
            selectPlatformWithdrawalInputs(listOf(address(5, 1_000L), address(9, 300L)), 600L, 400L, 10L)
        )
        assertEquals(1, inputs.size)
        assertEquals(600L, inputs.single().credits)
        assertEquals(5.toByte(), inputs.single().hash[0])
    }

    @Test
    fun withdrawalSelection_theFirstSortingInputPays_andKeepsTheReserve_othersMayBeDrained() {
        // Neither address covers 1 000 + reserve alone. Hash 0x01 sorts first, so it pays;
        // 0x02 is drained in full.
        val inputs = requireNotNull(
            selectPlatformWithdrawalInputs(listOf(address(2, 600L), address(1, 900L)), 1_000L, 400L, 10L)
        )
        assertEquals(1_000L, inputs.sumOf { it.credits })
        val payer = inputs.first()
        assertEquals(1.toByte(), payer.hash[0])
        assertTrue(900L - payer.credits >= 400L)
        assertEquals(600L, inputs.first { it.hash[0] == 2.toByte() }.credits)
    }

    @Test
    fun withdrawalSelection_unsignedHashOrder_decidesThePayer() {
        // 0x80 sorts AFTER 0x01 unsigned (signed it would sort before). Only 0x01 can keep the
        // reserve, so it must be the first-sorting input of the set.
        val inputs = requireNotNull(
            selectPlatformWithdrawalInputs(listOf(address(0x80, 500L), address(1, 700L)), 700L, 400L, 10L)
        )
        assertEquals(1.toByte(), inputs.first().hash[0])
        assertTrue(700L - inputs.first().credits >= 400L)
        assertEquals(700L, inputs.sumOf { it.credits })
    }

    @Test
    fun withdrawalSelection_refuses_whatItCannotCoverExactly() {
        // Not enough once the payer keeps its reserve.
        assertNull(selectPlatformWithdrawalInputs(listOf(address(1, 1_000L)), 700L, 400L, 10L))
        // Below the minimum input, below the minimum per input, P2SH only, non-positive target.
        assertNull(selectPlatformWithdrawalInputs(listOf(address(1, 1_000L)), 5L, 400L, 10L))
        assertNull(selectPlatformWithdrawalInputs(listOf(address(1, 1_000L), address(2, 9L)), 605L, 400L, 10L))
        assertNull(selectPlatformWithdrawalInputs(listOf(FundingInput(1, ByteArray(20) { 1 }, 1_000L)), 100L, 0L, 10L))
        assertNull(selectPlatformWithdrawalInputs(listOf(address(1, 1_000L)), 0L, 0L, 10L))
        // At most maxInputs inputs.
        val many = (1..5).map { address(it, 100L) }
        assertNull(selectPlatformWithdrawalInputs(many, 450L, 0L, 10L, maxInputs = 4))
        assertEquals(450L, selectPlatformWithdrawalInputs(many, 450L, 0L, 10L, maxInputs = 5)?.sumOf { it.credits })
    }

    @Test
    fun withdrawalSelection_neverTakesMoreThanABalance_andEveryInputClearsTheMinimum() {
        val candidates = listOf(address(3, 250L), address(1, 520L), address(2, 120L), address(4, 75L))
        val balances = candidates.associate { it.hash[0] to it.credits }
        for (target in 10L..560L step 7L) {
            val inputs = selectPlatformWithdrawalInputs(candidates, target, 100L, 20L) ?: continue
            assertEquals(target, inputs.sumOf { it.credits })
            assertTrue(inputs.all { it.credits >= 20L && it.credits <= requireNotNull(balances[it.hash[0]]) })
            val payer = inputs.minWith { a, b -> (a.hash[0].toInt() and 0xff) - (b.hash[0].toInt() and 0xff) }
            assertTrue(requireNotNull(balances[payer.hash[0]]) - payer.credits >= 100L)
            assertTrue(inputs.first() === payer)
        }
    }

    // ── Outcome classification ────────────────────────────────────────

    @Test
    fun notBroadcast_isNotSent_withAMappedReason() = runBlocking {
        val source = source().apply {
            shieldedResult = { SdkWriteResult.NotBroadcast("shielded runtime not ready") }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED),
            service(source).send(SendBalance.SHIELDED, core, amount, false)
        )
    }

    @Test
    fun ambiguous_isMayHaveGoneThrough() = runBlocking {
        val source = source().apply { shieldedResult = { SdkWriteResult.Ambiguous(RuntimeException("timeout")) } }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source).send(SendBalance.SHIELDED, core, amount, false))
    }

    @Test
    fun nativeWrite_unknownThrow_isMayHaveGoneThrough_preBroadcastThrow_isNotSent() = runBlocking {
        val source = source().apply { nativeWrite = { throw RuntimeException("connection reset") } }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source).send(SendBalance.PLATFORM, platform, amount, false))

        source.nativeWrite = { throw org.dashfoundation.dashsdk.errors.DashSdkError.InvalidParameter("bad") }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, platform, amount, false)
        )
    }

    @Test
    fun coreSend_pendingSubmission_isMayHaveGoneThrough_notSynced_isNotSent() = runBlocking {
        val source = source().apply { coreSend = { throw PaymentSubmissionPendingException("unknown", null) } }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source).send(SendBalance.CORE, core, amount, false))

        source.coreSend = { throw SendEngineNotSyncedException("gate closed") }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED),
            service(source).send(SendBalance.CORE, core, amount, false)
        )
    }

    @Test
    fun shieldedMax_shortByTheFee_retriesOnceWithTheDeficit() = runBlocking {
        val source = source().apply {
            shieldedResult = { value ->
                if (value == amount) {
                    SdkWriteResult.NotBroadcast(
                        "pre-broadcast",
                        RuntimeException("Insufficient shielded balance: available 100000000, required 100500000")
                    )
                } else {
                    SdkWriteResult.Broadcast(Unit)
                }
            }
        }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.SHIELDED, shielded, amount, isMax = true))
        assertEquals(listOf(amount, Dash(99_500L)), source.shieldedAmounts)
    }

    @Test
    fun shieldedToCoreMax_shortByTheFee_retriesWithTheWithdrawalLessTheDeficit() = runBlocking {
        // The first attempt withdraws Max + the Core fee (127 360 duffs); the retry shrinks
        // that withdrawal by the 500-duff deficit, the Core fee still inside it.
        val withdrawn = amount.duffs + withdrawalCoreFeeDuffs()
        assertEquals(127_360L, withdrawn)
        val source = source().apply {
            shieldedResult = { value ->
                if (value == Dash(withdrawn)) {
                    SdkWriteResult.NotBroadcast(
                        "pre-broadcast",
                        RuntimeException("Insufficient shielded balance: available 127360000, required 127860000")
                    )
                } else {
                    SdkWriteResult.Broadcast(Unit)
                }
            }
        }
        assertEquals(ExternalSendResult.Sent(null), service(source).send(SendBalance.SHIELDED, core, amount, isMax = true))
        assertEquals(listOf(Dash(withdrawn), Dash(126_860L)), source.shieldedAmounts)
    }

    @Test
    fun shieldedToCoreMax_retryBelowTheWithdrawalMinimum_isRefused_notSent() = runBlocking {
        // The Max at the threshold (1 000 duffs) withdraws exactly DPP's 28 360-duff minimum;
        // a 500-duff deficit would take the retry below it, so it is not attempted.
        val source = source().apply {
            shieldedResult = {
                SdkWriteResult.NotBroadcast(
                    "pre-broadcast",
                    RuntimeException("Insufficient shielded balance: available 28360000, required 28860000")
                )
            }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            service(source).send(SendBalance.SHIELDED, core, Dash(1_000L), isMax = true)
        )
        assertEquals(listOf(Dash(28_360L)), source.shieldedAmounts)
    }

    @Test
    fun shieldedNotMax_shortByTheFee_doesNotRetry() = runBlocking {
        val source = source().apply {
            shieldedResult = {
                SdkWriteResult.NotBroadcast(
                    "pre-broadcast",
                    RuntimeException("Insufficient shielded balance: available 100000000, required 100500000")
                )
            }
        }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            service(source).send(SendBalance.SHIELDED, core, amount, isMax = false)
        )
        assertEquals(1, source.shieldedAmounts.size)
    }

    // ── safeErrorSummary ──────────────────────────────────────────────

    @Test
    fun safeErrorSummary_namesTheClassesAndNativeCode_neverAMessage() {
        val secret = "Identity not found: $otherIdBase58"
        val summary = safeErrorSummary(
            IllegalStateException(secret, DashSdkError.PlatformWallet.Generic(7, secret, DashSdkError.NotFound(secret, null)))
        )
        assertEquals("IllegalStateException <- Generic(code 7) <- NotFound", summary)
        assertFalse(summary.contains(otherIdBase58))
        assertEquals("none", safeErrorSummary(null))
    }

    // ── Gates: nothing is called ──────────────────────────────────────

    @Test
    fun unsupportedPairs_areNotSupported_withNoSeamCall() = runBlocking {
        val pairs = listOf(
            // The SDK funds P2PKH Platform addresses only.
            SendBalance.CORE to platformP2sh,
            SendBalance.IDENTITY to ownIdentity
        )
        for ((from, to) in pairs) {
            val source = source()
            assertEquals(
                "$from → $to",
                ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED),
                service(source).send(from, to, amount, false)
            )
            assertTrue("$from → $to", source.calls.isEmpty())
        }
    }

    @Test
    fun identitySource_withoutAnIdentity_isNotSupported() = runBlocking {
        val source = source(ownIdentity = null)
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED),
            service(source).send(SendBalance.IDENTITY, core, amount, false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun walletChangedBetweenCaptureAndSubmit_isNotSent_withNoNativeCall() = runBlocking {
        for ((from, to) in listOf(
            SendBalance.CORE to core,
            SendBalance.CORE to shielded,
            SendBalance.CORE to platform,
            SendBalance.SHIELDED to core,
            SendBalance.PLATFORM to platform,
            SendBalance.IDENTITY to core
        )) {
            // Captured A; the re-check right before the write reads B.
            val source = source(bound = listOf(walletA, walletB))
            assertEquals("$from → $to", ExternalSendResult.NotSent(NotSentReason.GENERIC), service(source).send(from, to, amount, false))
            assertTrue("$from → $to", source.calls.isEmpty())
        }
    }

    @Test
    fun cutoverUnreadable_orNotCommitted_isNotSent_withNoCall() = runBlocking {
        val unreadable = source().apply { cutover = { throw java.io.IOException("datastore") } }
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), service(unreadable).send(SendBalance.CORE, core, amount, false))
        assertTrue(unreadable.calls.isEmpty())

        val notCommitted = source().apply { cutover = { false } }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED),
            service(notCommitted).send(SendBalance.CORE, core, amount, false)
        )
        assertTrue(notCommitted.calls.isEmpty())
    }

    @Test
    fun shieldedFlagOff_blocksEveryShieldedLeg() = runBlocking {
        for ((from, to) in listOf(SendBalance.SHIELDED to core, SendBalance.CORE to shielded)) {
            val source = source().apply { shieldedOn = { false } }
            assertEquals(ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED), service(source).send(from, to, amount, false))
            assertTrue(source.calls.isEmpty())
        }
    }

    @Test
    fun wrongNetworkDestination_isRefused_withNoCall() = runBlocking {
        val source = source()
        val mainnetPlatform = SendDestination.Platform(
            requireNotNull(Bech32m.encode("dash", byteArrayOf(0xb0.toByte()) + hash20))
        )
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source).send(SendBalance.PLATFORM, mainnetPlatform, amount, false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun concurrentSend_isInProgress() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val source = source()
        source.shieldedResult = { SdkWriteResult.Broadcast(Unit) }
        val service = service(source)
        val slow = object : ExternalSendSource by source {
            override suspend fun shieldedTransfer(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit> {
                entered.complete(Unit)
                release.await()
                return SdkWriteResult.Broadcast(Unit)
            }
        }
        val gated = ExternalSendServiceImpl(
            slow,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            fundingSelection = FundingSelectionLock()
        )
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                gated.send(SendBalance.SHIELDED, shielded, amount, false)
            }
            entered.await()
            assertEquals(
                ExternalSendResult.NotSent(NotSentReason.IN_PROGRESS),
                gated.send(SendBalance.SHIELDED, core, amount, false)
            )
            release.complete(Unit)
            assertEquals(ExternalSendResult.Sent(null), first.await())
        } finally {
            release.complete(Unit)
        }
        // The other instance is unaffected.
        assertEquals(ExternalSendResult.Sent(null), service.send(SendBalance.SHIELDED, core, amount, false))
    }

    // ── Reads ─────────────────────────────────────────────────────────

    @Test
    fun unknownBalances_areNull_neverZero() = runBlocking {
        val source = source().apply {
            coreMax = null
            shieldedBalance = null
            platformBalances = { throw IllegalStateException("SDK wallet not loaded") }
        }
        val service = service(source)
        assertNull(service.observeBalance(SendBalance.CORE).first())
        assertNull(service.observeBalance(SendBalance.SHIELDED).first())
        assertNull(service.observeBalance(SendBalance.PLATFORM).first())
        assertNull(service(source(ownIdentity = null)).observeBalance(SendBalance.IDENTITY).first())
        assertNull(service.maxSendable(SendBalance.SHIELDED, balanceKindOf(core)))
    }

    @Test
    fun knownBalances_areConvertedWithTheRightUnits() = runBlocking {
        val source = source().apply { platformBalances = { listOf(FundingInput(0, hash20, 1_500_999L)) } }
        val service = service(source)
        assertEquals(Dash(5_000_000L), service.observeBalance(SendBalance.CORE).first())
        // Credits floor to duffs.
        assertEquals(Dash(1_500L), service.observeBalance(SendBalance.PLATFORM).first())
        assertEquals(Dash(2_000_000L), service.observeBalance(SendBalance.IDENTITY).first())
        // Shielded max: balance − ceil(2_000_500 credits) = 1_000_000 − 2_001 duffs; to Core
        // what the recipient receives, also less the 27 360-duff Core fee.
        assertEquals(Dash(997_999L), service.maxSendable(SendBalance.SHIELDED, balanceKindOf(shielded)))
        assertEquals(Dash(970_639L), service.maxSendable(SendBalance.SHIELDED, balanceKindOf(core)))
        assertNull(service.maxSendable(SendBalance.PLATFORM, balanceKindOf(platform)))
    }

    @Test
    fun coreAndShieldedFees_areTheirReserves() = runBlocking {
        val service = service(source())
        // The size-based reserve over the pooled UTXO count (2).
        assertEquals(FeeEstimate(Dash(sendAllFeeReserveDuffs(2)), exact = false), service.estimateFee(SendBalance.CORE, balanceKindOf(core)))
        // Shielded → Core: the pool fee plus the asset unlock's Core fee withdrawn on top.
        // 2 001 + 27 360 duffs (190 bytes × the SDK's 144 duffs/byte).
        assertEquals(FeeEstimate(Dash(29_361L), exact = false), service.estimateFee(SendBalance.SHIELDED, balanceKindOf(core)))
        assertEquals(29_361L, 2_001L + withdrawalCoreFeeDuffs())
        assertEquals(FeeEstimate(Dash(2_001L), exact = false), service.estimateFee(SendBalance.SHIELDED, balanceKindOf(platform)))
    }

    @Test
    fun coreToIdentity_fee_isOnlyTheL1AssetLockReserve_nullWhenTheUtxoCountIsUnknown() = runBlocking {
        val source = source()
        val service = service(source)
        // The top-up locks exactly the amount: the L1 reserve is on top, with no Platform margin
        // (Platform's top-up fee comes out of the locked amount).
        assertEquals(
            FeeEstimate(assetLockMaxFeeReserve(2), exact = false),
            service.estimateFee(SendBalance.CORE, balanceKindOf(ownIdentity))
        )
        source.utxoCount = 10
        assertEquals(
            FeeEstimate(assetLockMaxFeeReserve(10), exact = false),
            service.estimateFee(SendBalance.CORE, balanceKindOf(ownIdentity))
        )
        // Fail closed: an unknown UTXO count is no fee figure, never zero.
        source.utxoCount = null
        assertNull(service.estimateFee(SendBalance.CORE, balanceKindOf(ownIdentity)))
        // Max stays unavailable for Core → Identity.
        source.utxoCount = 2
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(ownIdentity)))
    }

    @Test
    fun coreTopUpRoute_isTheTopUpsOwn_andAFailedLookupIsUnknown() = runBlocking {
        val source = source()
        val service = service(source)
        for (route in CoreTopUpRoute.entries) {
            source.topUpRoute = { route }
            assertEquals(route, service.coreTopUpRoute(ownIdBase58))
        }
        source.topUpRoute = { throw java.io.IOException("sdk") }
        assertEquals(CoreTopUpRoute.UNKNOWN, service.coreTopUpRoute(ownIdBase58))
        // A read only: nothing is sent.
        assertEquals(List(CoreTopUpRoute.entries.size + 1) { "coreTopUpRoute" }, source.calls)
    }

    /**
     * D-71S4-04: Core → an identity the wallet does not manage reads its route from the external
     * top-up's resume gate, so the amount page holds a new lock to the minimum before confirm and
     * PIN, as it does for the own identity.
     */
    @Test
    fun coreTopUpRoute_ofAnIdentityTheWalletDoesNotManage_isTheExternalTopUpsOwn() = runBlocking {
        val source = source()
        val service = service(source)
        // The managed top-up cannot tell an identity it does not manage.
        source.topUpRoute = { CoreTopUpRoute.UNKNOWN }

        assertEquals(CoreTopUpRoute.NEW_LOCK, service.coreTopUpRoute(otherIdBase58))
        assertTrue(otherId.contentEquals(source.lastLockQueryId))
        assertEquals(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS), coreTopUpMinimumAmount(SendBalance.CORE, SendBalance.IDENTITY, CoreTopUpRoute.NEW_LOCK))

        // An unresolved lock recording the identity is resumed at any amount.
        source.externalLocks = { listOf(externalLock(1)) }
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, service.coreTopUpRoute(otherIdBase58))

        // The own identity whose route is unknown stays unknown: never the external gate.
        source.lastLockQueryId = null
        assertEquals(CoreTopUpRoute.UNKNOWN, service.coreTopUpRoute(ownIdBase58))
        assertNull(source.lastLockQueryId)

        // #1710 review: an identity the SDK only watches is not in the managed set the send uses,
        // so it reads the external gate even when the managed top-up's lookup would answer.
        source.topUpRoute = { CoreTopUpRoute.NEW_LOCK }
        source.externalLocks = { listOf(externalLock(1)) }
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, service.coreTopUpRoute(otherIdBase58))
        source.topUpRoute = { CoreTopUpRoute.UNKNOWN }

        // Unreadable lock list or managed set: unknown, never a minimum.
        source.externalLocks = { throw java.io.IOException("sdk") }
        assertEquals(CoreTopUpRoute.UNKNOWN, service.coreTopUpRoute(otherIdBase58))
        source.externalLocks = { emptyList() }
        source.managedRead = { throw java.io.IOException("sdk") }
        assertEquals(CoreTopUpRoute.UNKNOWN, service.coreTopUpRoute(otherIdBase58))
        // A read only: nothing is sent.
        assertTrue(source.calls.all { it == "coreTopUpRoute" })
    }

    @Test
    fun identityLookups() = runBlocking {
        val service = service(source())
        assertEquals(IdentityResolution.Found("alice"), service.resolveIdentity(ownIdBase58))
        assertEquals(IdentityResolution.NotFound, service.resolveIdentity(otherIdBase58))
        assertEquals(true, service.isOwnIdentity(ownIdBase58))
        assertEquals(false, service.isOwnIdentity(otherIdBase58))
        assertEquals(true, service.observeHasIdentity().first())
        assertEquals(false, service(source(ownIdentity = null)).observeHasIdentity().first())
    }

    // ── Review round 1 regressions ────────────────────────────────────

    @Test
    fun coreToShielded_theRecipientReceivesTheConfirmedAmount_feeAndMaxAreConsistent() = runBlocking {
        val source = source()
        val service = service(source)
        val poolFee = Dash(52_001L)
        // The fee shown is exactly what the lock adds on top of the amount.
        assertEquals(FeeEstimate(poolFee, exact = false), service.estimateFee(SendBalance.CORE, balanceKindOf(shielded)))
        // Max: the eligible balance less the L1 reserve is locked; the recipient receives it
        // minus the pool fee.
        val max = requireNotNull(service.maxSendable(SendBalance.CORE, balanceKindOf(shielded)))
        assertEquals(Dash(5_000_000L) - assetLockMaxFeeReserve(2) - poolFee, max)
        assertEquals(
            ExternalSendResult.Sent(SHIELD_LOCK_TXID),
            service.send(SendBalance.CORE, shielded, max, isMax = true)
        )
        assertEquals(listOf(Dash(5_000_000L) - assetLockMaxFeeReserve(2)), source.shieldedAmounts)
    }

    @Test
    fun coreToShieldedMax_comesFromTheAssetLockEligibleBalance_notThePooledCoreFigure() = runBlocking {
        val poolFee = Dash(52_001L)
        // Unconfirmed / receival-account funds inflate the pooled figure; Max ignores them.
        val source = source().apply {
            coreMax = 9_000_000L
            coreEligible = 3_000_000L
        }
        val service = service(source)
        assertEquals(
            Dash(3_000_000L) - assetLockMaxFeeReserve(2) - poolFee,
            service.maxSendable(SendBalance.CORE, balanceKindOf(shielded))
        )
        // Fail closed: an unknown eligible balance or UTXO count is no Max.
        source.coreEligible = null
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(shielded)))
        source.coreEligible = 3_000_000L
        source.utxoCount = null
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(shielded)))
        // Too small to cover the reserve and the pool fee: no Max, never negative.
        source.utxoCount = 2
        source.coreEligible = assetLockMaxFeeReserve(2).duffs + poolFee.duffs
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(shielded)))
    }

    @Test
    fun coreToShieldedMax_selectionShort_isNotSent_withoutARetry() = runBlocking {
        val source = source().apply {
            shieldFromCoreResult = { SdkWriteResult.NotBroadcast("asset lock coin selection is short") }
        }
        val service = service(source)
        val max = requireNotNull(service.maxSendable(SendBalance.CORE, balanceKindOf(shielded)))
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            service.send(SendBalance.CORE, shielded, max, isMax = true)
        )
        assertEquals(1, source.shieldedAmounts.size)
    }

    @Test
    fun coreToCoreMax_tinyBalance_isUnavailable_soTheRecipientAmountIsNeverBelowTheDustLimit() = runBlocking {
        val source = source()
        val service = service(source)
        val reserve = sendAllFeeReserveDuffs(2)
        source.coreMax = reserve
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        source.coreMax = 1L
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        // Above the reserve but leaving the recipient less than the dust limit: still no Max
        // (peers do not relay the output).
        source.coreMax = reserve + 1
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        source.coreMax = reserve + CORE_PAYMENT_DUST_LIMIT_DUFFS - 1
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        // Exactly the dust limit above the reserve: Max is the gross figure, and the recipient
        // receives the dust limit, which the send accepts.
        source.coreMax = reserve + CORE_PAYMENT_DUST_LIMIT_DUFFS
        val max = requireNotNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        val fee = requireNotNull(service.estimateFee(SendBalance.CORE, balanceKindOf(core), isMax = true)).fee
        assertEquals(Dash(reserve + CORE_PAYMENT_DUST_LIMIT_DUFFS), max)
        assertEquals(Dash(CORE_PAYMENT_DUST_LIMIT_DUFFS), max - fee)
        assertEquals(
            ExternalSendResult.Sent("txid"),
            service.send(SendBalance.CORE, core, max, isMax = true, coreMaxFee = fee)
        )
        assertEquals(Dash(CORE_PAYMENT_DUST_LIMIT_DUFFS), source.lastCoreAmount)
        // Unknown pooled UTXO count: no Max and no Max fee (no safe bound); a typed amount's
        // fee is unknown too (a flat figure could understate it).
        source.pooledUtxoCount = null
        source.coreMax = 1_000_000_000L
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        assertNull(service.estimateFee(SendBalance.CORE, balanceKindOf(core), isMax = true))
        assertNull(service.estimateFee(SendBalance.CORE, balanceKindOf(core)))
    }

    @Test
    fun coreTypedPaymentFee_isTheAllCoinsFee_whileItIsAtMostTheCap_elseUnknown() {
        assertEquals(sendAllFeeReserveDuffs(1), coreTypedPaymentFeeDuffs(sendAllFeeReserveDuffs(1)))
        assertEquals(SEND_ALL_FEE_RESERVE_DUFFS, coreTypedPaymentFeeDuffs(SEND_ALL_FEE_RESERVE_DUFFS))
        assertNull(coreTypedPaymentFeeDuffs(SEND_ALL_FEE_RESERVE_DUFFS + 1))
        assertNull(coreTypedPaymentFeeDuffs(sendAllFeeReserveDuffs(500)))
        assertNull(coreTypedPaymentFeeDuffs(null))
    }

    @Test
    fun coreToCore_manyCoinJoinCoins_feeIsSizedForThePooledCoins_andMaxStaysAvailable() = runBlocking {
        // 5 000 unspent outputs, nearly all CoinJoin; a payment can spend only one of them.
        val source = source().apply {
            utxoCount = 5_000
            pooledUtxoCount = 1
            coreMax = 1_000_000L
        }
        val service = service(source)
        val oneCoinReserve = sendAllFeeReserveDuffs(1)
        assertEquals(
            FeeEstimate(Dash(oneCoinReserve), exact = false),
            service.estimateFee(SendBalance.CORE, balanceKindOf(core))
        )
        // The old sizing (every output) would have refused this Max outright.
        assertTrue(sendAllFeeReserveDuffs(5_000) > 1_000_000L)
        assertEquals(Dash(1_000_000L), service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        assertEquals(
            FeeEstimate(Dash(oneCoinReserve), exact = false),
            service.estimateFee(SendBalance.CORE, balanceKindOf(core), isMax = true)
        )
    }

    @Test
    fun coreToCoreMax_manySmallPayableCoins_reservesTheirWholeFee_notTheCappedOne() = runBlocking {
        // 100 payable coins of 0.01 DASH: a Max must spend all of them, whose fee passes the cap.
        val source = source().apply {
            pooledUtxoCount = 100
            coreMax = 100L * 1_000_000L
        }
        val service = service(source)
        val allCoins = sendAllFeeReserveDuffs(100)
        assertTrue(allCoins > SEND_ALL_FEE_RESERVE_DUFFS)
        // A typed amount's fee is unknown: a large payment from these coins can cost more than
        // the cap (4 DASH from 0.01 DASH coins needs over 400 inputs), and the whole figure
        // would overstate a small one.
        assertNull(service.estimateFee(SendBalance.CORE, balanceKindOf(core)))
        // The Max reserves the fee of every coin, so amount − fee funds.
        assertEquals(FeeEstimate(Dash(allCoins), exact = false), service.estimateFee(SendBalance.CORE, balanceKindOf(core), isMax = true))
        val max = requireNotNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
        assertEquals(Dash(100L * 1_000_000L), max)
        assertEquals(
            ExternalSendResult.Sent("txid"),
            service.send(SendBalance.CORE, core, max, isMax = true, coreMaxFee = Dash(allCoins))
        )
        assertEquals(Dash(100L * 1_000_000L - allCoins), source.lastCoreAmount)
        // A balance that does not cover their fee offers no Max.
        source.coreMax = allCoins
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(core)))
    }

    @Test
    fun coreMaxSendable_isThePooledFigureOnly_neverAWalletWideFallback() {
        assertEquals(5_000_000L, coreMaxSendableDuffsOrNull(committed = true, pooledDuffs = 5_000_000L))
        // The pooled read failed: unknown (Max unavailable), not the wallet-wide total.
        assertNull(coreMaxSendableDuffsOrNull(committed = true, pooledDuffs = null))
        assertNull(coreMaxSendableDuffsOrNull(committed = false, pooledDuffs = 5_000_000L))
        assertNull(coreMaxSendableDuffsOrNull(committed = null, pooledDuffs = 5_000_000L))
    }

    @Test
    fun coreToCoreAmountCeiling_leavesTheLeastFeeOfAPayment() {
        // One coin in, the payee out, no change: 1 000 000 duffs can pay 980 800 from one coin.
        assertEquals(19_200L, CORE_PAYMENT_LEAST_FEE_DUFFS)
        assertEquals(980_800L, coreToCoreAmountCeilingDuffs(1_000_000L))
        assertEquals(1_000_000L - CORE_PAYMENT_LEAST_FEE_DUFFS, coreToCoreAmountCeilingDuffs(1_000_000L))
        assertEquals(0L, coreToCoreAmountCeilingDuffs(CORE_PAYMENT_LEAST_FEE_DUFFS - 1))
        assertNull(coreToCoreAmountCeilingDuffs(null))
    }

    @Test
    fun coreToShielded_poolFeeUnknown_isNotSent_withNoCall() = runBlocking {
        val source = object : ExternalSendSource by source() {
            override suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long? = null
        }
        val result = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            fundingSelection = FundingSelectionLock()
        )
            .send(SendBalance.CORE, shielded, amount, false, walletA)
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), result)
    }

    @Test
    fun coreMax_sendsOnlyWhileTheBalanceIsWhatTheUserConfirmed() = runBlocking {
        // Confirmed 1 DASH as Max; 5 DASH more arrived meanwhile: nothing is sent.
        val source = source().apply { coreMax = 600_000_000L }
        val fee = Dash(561L)
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BALANCE_CHANGED),
            service(source).send(SendBalance.CORE, core, Dash(100_000_000L), isMax = true, coreMaxFee = fee)
        )
        assertTrue(source.calls.isEmpty())

        source.coreMax = null
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.BALANCE_CHANGED),
            service(source).send(SendBalance.CORE, core, Dash(100_000_000L), isMax = true, coreMaxFee = fee)
        )
        assertTrue(source.calls.isEmpty())

        // A non-Max send of the same amount is not gated on it.
        source.coreMax = 600_000_000L
        assertEquals(ExternalSendResult.Sent("txid"), service(source).send(SendBalance.CORE, core, amount, isMax = false))
        assertEquals(amount, source.lastCoreAmount)
    }

    @Test
    fun theWalletCapturedAtConfirmation_mustBeTheBoundOne_beforeAnything() = runBlocking {
        val pairs = listOf(
            SendBalance.CORE to core,
            SendBalance.CORE to shielded,
            SendBalance.CORE to ownIdentity,
            SendBalance.CORE to platform,
            SendBalance.SHIELDED to core,
            SendBalance.PLATFORM to platform,
            SendBalance.PLATFORM to ownIdentity,
            SendBalance.IDENTITY to core
        )
        for ((from, to) in pairs) {
            // Confirmed with wallet A; B is bound by the time the send runs (and stays bound).
            val replaced = source(bound = listOf(walletB))
            assertEquals(
                "$from → $to",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(replaced).send(from, to, amount, false, walletA)
            )
            assertTrue("$from → $to", replaced.calls.isEmpty())

            val none = source()
            assertEquals(
                "$from → $to",
                ExternalSendResult.NotSent(NotSentReason.GENERIC),
                service(none).send(from, to, amount, false, null)
            )
            assertTrue("$from → $to", none.calls.isEmpty())
        }
        assertEquals(walletA, service(source()).currentWalletIdOrNull())
    }

    @Test
    fun observations_recoverAfterATransientReadError() = runBlocking {
        var identityReads = 0
        var shieldedReads = 0
        val source = source().apply {
            identityFlow = flow {
                if (identityReads++ == 0) throw java.io.IOException("datastore")
                emit(Result.success(ownIdBase58))
            }
            shieldedFlow = flow {
                if (shieldedReads++ == 0) throw java.io.IOException("datastore")
                emit(Dash(7L))
            }
        }
        val service = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = { 0L },
            fundingSelection = FundingSelectionLock()
        )
        assertEquals(listOf(null, true), service.observeHasIdentity().take(2).toList())
        assertEquals(listOf(null, Dash(7L)), service.observeBalance(SendBalance.SHIELDED).take(2).toList())
    }

    @Test
    fun identityBalance_aReEmittedSameIdentity_doesNotRestartThePoll() = runBlocking {
        val reEmitted = CompletableDeferred<Unit>()
        val source = source().apply {
            identityFlow = flow {
                // An unrelated config write re-emits the unchanged identity record.
                repeat(3) {
                    emit(Result.success(ownIdBase58))
                    delay(50)
                }
                reEmitted.complete(Unit)
                awaitCancellation()
            }
        }
        val service = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            balancePollMs = 60_000L,
            fundingSelection = FundingSelectionLock()
        )
        val values = mutableListOf<Dash?>()
        val job = launch { service.observeBalance(SendBalance.IDENTITY).collect { values += it } }
        reEmitted.await()
        job.cancelAndJoin()
        assertEquals(listOf<Dash?>(Dash(2_000_000L)), values)
        assertEquals(1, source.identityBalanceReads)
    }

    @Test
    fun retryReadErrors_emitsUnknown_thenResubscribes_andNeverCompletesOnAnError() = runBlocking {
        var reads = 0
        val values = flow {
            reads++
            if (reads <= 2) throw IllegalStateException("unknown creation state")
            emit(Result.success<String?>("id"))
        }.retryReadErrors(
            Result.failure(IllegalStateException("unknown")),
            retryDelayMs = { 0L },
            onError = logReadRetry("identity record") { 0L }
        )
            .take(3)
            .toList()
        assertTrue(values[0].isFailure)
        assertTrue(values[1].isFailure)
        assertEquals("id", values[2].getOrNull())
    }
    // ── Core → Platform (fundFromAssetLockExternal) ───────────────────

    private fun pendingRecord(outPointHex: String? = OUT_POINT, wallet: String = walletA) = PendingPlatformFunding(
        id = "earlier",
        walletIdHex = wallet,
        lockDuffs = 162_000L,
        destination = PlatformAddressBytes(0, hash20),
        explicitCredits = amountCredits,
        remainder = PlatformAddressBytes(0, remainderHash),
        outPointHex = outPointHex
    )

    @Test
    fun coreToPlatform_paysTheExactAmount_remainderToAnOwnAddress_lockCarriesTheMargin() = runBlocking {
        val source = source()
        val store = FakeStore()
        var persistedBeforeTheCall: PendingPlatformFunding? = null
        var outPointDurableInTheCallback: String? = null
        source.fund = { record, built ->
            persistedBeforeTheCall = store.record
            assertTrue(requireNotNull(persistedBeforeTheCall).sameAs(record))
            built(OUT_POINT)
            outPointDurableInTheCallback = store.record?.outPointHex
        }
        val result = service(source, store).send(SendBalance.CORE, platform, amount, false)

        // The lock's display txid: the outpoint without its vout.
        assertEquals(ExternalSendResult.Sent(OUT_POINT.substringBefore(':')), result)
        assertEquals(listOf("fundPlatformExternal"), source.calls)
        val record = source.funded.single()
        // Persisted before the call, without an outpoint; the outpoint was durable before the callback returned.
        assertNull(requireNotNull(persistedBeforeTheCall).outPointHex)
        assertEquals(OUT_POINT, outPointDurableInTheCallback)
        // The payee gets exactly the amount; the lock adds the Platform-fee margin.
        assertEquals(100_000L + PLATFORM_FUNDING_FEE_MARGIN_DUFFS, record.lockDuffs)
        assertEquals(walletA, record.walletIdHex)
        assertEquals(
            listOf(
                org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.FundRecipient(0, hash20, amountCredits),
                org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.FundRecipient(0, remainderHash, null)
            ),
            record.recipients
        )
        // The remainder is never the payee's address.
        assertArrayEquals(hash20, source.lastRemainderExclude)
        // Success clears the record.
        assertNull(store.record)
    }

    @Test
    fun coreToPlatform_remainderPick_skipsTheCompletionUnconfirmedAddresses_unreadable_isNotSent() = runBlocking {
        // A completion-unconfirmed lock can still credit its addresses on a retry: the new
        // remainder must not be one of them (Receive skips the same set).
        val store = FakeStore()
        store.record = pendingRecord()
        store.markCompletionUnconfirmed("earlier")
        assertNull(store.record)
        val source = source()
        val result = service(source, store).send(SendBalance.CORE, platform, amount, false)
        assertEquals(ExternalSendResult.Sent(OUT_POINT.substringBefore(':')), result)
        assertEquals(
            setOf(org.bitcoinj.core.Utils.HEX.encode(hash20), org.bitcoinj.core.Utils.HEX.encode(remainderHash)),
            source.lastRemainderReserved
        )

        // The set unreadable: no remainder is picked, nothing built.
        val failing = FakeStore().apply { failReadUnconfirmed = true }
        val refused = source()
        assertTrue(service(refused, failing).send(SendBalance.CORE, platform, amount, false) is ExternalSendResult.NotSent)
        assertNull(refused.lastRemainderReserved)
        assertTrue(refused.funded.isEmpty())
    }

    @Test
    fun coreToPlatform_seedsThePlatformKindForTheBuiltLock_inTheCallback() = runBlocking {
        val seeds = mutableListOf<Pair<String, AssetLockKind>>()
        var seededInTheCallback = false
        val source = source().apply {
            fund = { _, built ->
                built(OUT_POINT)
                seededInTheCallback = seeds.isNotEmpty()
            }
        }
        val service = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            seedAssetLockKind = { hex, kind -> seeds += hex to kind },
            fundingSelection = FundingSelectionLock()
        )
        assertEquals(ExternalSendResult.Sent(LOCK_TXID), service.send(SendBalance.CORE, platform, amount, false))
        // Keyed by the lock's display txid (the outpoint without its vout), before broadcast.
        assertEquals(listOf(OUT_POINT.substringBefore(':') to AssetLockKind.PLATFORM), seeds)
        assertTrue(seededInTheCallback)
    }

    @Test
    fun coreToPlatform_aFailingKindSeed_neverFailsTheSend() = runBlocking {
        val source = source().apply { fund = { _, built -> built(OUT_POINT) } }
        val store = FakeStore()
        val service = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            store,
            ioDispatcher = Dispatchers.Unconfined,
            seedAssetLockKind = { _, _ -> throw IllegalStateException("seed") },
            fundingSelection = FundingSelectionLock()
        )
        assertEquals(ExternalSendResult.Sent(LOCK_TXID), service.send(SendBalance.CORE, platform, amount, false))
        assertNull(store.record)
    }

    @Test
    fun coreToPlatform_malformedOutPoint_isStillSent_withoutATxId() = runBlocking {
        for (outPoint in listOf("garbage", ":1", "0123:1", "zz" + OUT_POINT.drop(2))) {
            val source = source().apply { fund = { _, built -> built(outPoint) } }
            val store = FakeStore()
            assertEquals(
                "outpoint $outPoint",
                ExternalSendResult.Sent(null),
                service(source, store).send(SendBalance.CORE, platform, amount, false)
            )
            assertNull(store.record)
        }
    }

    @Test
    fun coreToPlatform_p2shDestination_isNotSent_beforeAnythingIsBuiltOrPersisted() = runBlocking {
        val source = source()
        val store = FakeStore()
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED),
            service(source, store).send(SendBalance.CORE, platformP2sh, amount, false)
        )
        assertTrue(source.calls.isEmpty())
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun coreToPlatform_failureAfterTheLockWasBuilt_isNeverNotSent_andKeepsTheRecord() = runBlocking {
        // A pre-broadcast-looking error AFTER onAssetLockBuilt: the lock exists all the same.
        for (error in listOf(RuntimeException("no private key stored"), RuntimeException("platform timeout"))) {
            val source = source().apply {
                fund = { _, built ->
                    built(OUT_POINT)
                    throw error
                }
            }
            val store = FakeStore()
            assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source, store).send(SendBalance.CORE, platform, amount, false))
            val kept = requireNotNull(store.record)
            assertEquals(OUT_POINT, kept.outPointHex)
            assertTrue(kept.sameAs(source.funded.single().withOutPoint(OUT_POINT)))
        }
    }

    @Test
    fun coreToPlatform_outPointWriteFailedInTheCallback_isRecordedAfterTheCall() = runBlocking {
        val source = source().apply {
            fund = { _, built ->
                built(OUT_POINT)
                throw RuntimeException("platform timeout")
            }
        }
        val store = FakeStore().apply { failBlocking = true }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source, store).send(SendBalance.CORE, platform, amount, false))
        assertEquals(OUT_POINT, store.record?.outPointHex)
    }

    @Test
    fun coreToPlatform_failureBeforeTheLockWasBuilt_isNotSent_andClearsTheRecord() = runBlocking {
        val source = source().apply { fund = { _, _ -> throw RuntimeException("no private key stored") } }
        val store = FakeStore()
        val result = service(source, store).send(SendBalance.CORE, platform, amount, false)
        assertTrue(result is ExternalSendResult.NotSent)
        assertEquals(1, store.writes.size)
        assertNull(store.record)
    }

    @Test
    fun coreToPlatform_ambiguousBeforeTheLockWasBuilt_isMayHaveGoneThrough_andKeepsTheRecordForTheSweep() = runBlocking {
        val source = source().apply { fund = { _, _ -> throw RuntimeException("platform timeout") } }
        val store = FakeStore()
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service(source, store).send(SendBalance.CORE, platform, amount, false))
        assertNull(requireNotNull(store.record).outPointHex)
    }

    @Test
    fun coreToPlatform_aPendingRecord_blocksTheNextSend_withNothingBuilt() = runBlocking {
        val source = source()
        val store = FakeStore().apply { record = pendingRecord() }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
            service(source, store).send(SendBalance.CORE, platform, amount, false)
        )
        assertTrue(source.calls.isEmpty())
        assertEquals("earlier", store.record?.id)

        // Unreadable (or malformed) is not "none": fail closed.
        val unreadable = FakeStore().apply { failRead = true }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source, unreadable).send(SendBalance.CORE, platform, amount, false)
        )
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun coreToPlatform_refusals_beforeTheCall_persistNothingOrClearIt() = runBlocking {
        // The recipients cannot be persisted: nothing is built.
        var source = source()
        var store = FakeStore().apply { failWrite = true }
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), service(source, store).send(SendBalance.CORE, platform, amount, false))
        assertTrue(source.calls.isEmpty())

        // L1 funding gate closed.
        source = source().apply { gateOpen = { false } }
        store = FakeStore()
        assertEquals(ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED), service(source, store).send(SendBalance.CORE, platform, amount, false))
        assertTrue(source.calls.isEmpty())
        assertTrue(store.writes.isEmpty())

        // No own Platform address for the remainder.
        source = source().apply { remainder = null }
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), service(source, store).send(SendBalance.CORE, platform, amount, false))
        assertTrue(source.calls.isEmpty())
        assertTrue(store.writes.isEmpty())

        // Below Platform's minimum output (500 000 credits = 500 duffs).
        source = source()
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service(source, store).send(SendBalance.CORE, platform, Dash(499L), false)
        )
        assertTrue(source.calls.isEmpty())
        assertTrue(store.writes.isEmpty())

        // An unprotected earlier payment blocks the fresh build: the record is cleared again.
        source = source().apply { freshFundingAllowed = false }
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
            service(source, store).send(SendBalance.CORE, platform, amount, false)
        )
        assertTrue(source.calls.isEmpty())
        assertEquals(1, store.writes.size)
        assertNull(store.record)
    }

    @Test
    fun coreToPlatform_feeAndMax_carryTheL1ReserveAndThePlatformMargin() = runBlocking {
        val source = source()
        val service = service(source)
        val fee = Dash(assetLockMaxFeeReserve(2).duffs + PLATFORM_FUNDING_FEE_MARGIN_DUFFS)
        assertEquals(FeeEstimate(fee, exact = false), service.estimateFee(SendBalance.CORE, balanceKindOf(platform)))
        assertEquals(Dash(5_000_000L) - fee, service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))

        // Unknown figures are no Max / no fee, never zero.
        source.coreEligible = null
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))
        source.coreEligible = 5_000_000L
        source.utxoCount = null
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))
        assertNull(service.estimateFee(SendBalance.CORE, balanceKindOf(platform)))
        // Too small to cover the reserve and the margin (or Platform's minimum output): no Max.
        source.utxoCount = 2
        source.coreEligible = fee.duffs
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))
        source.coreEligible = fee.duffs + 499L
        assertNull(service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))
        source.coreEligible = fee.duffs + 500L
        assertEquals(Dash(500L), service.maxSendable(SendBalance.CORE, balanceKindOf(platform)))
    }

    @Test
    fun resume_usesExactlyThePersistedRecipients_andClearsOnSuccess() = runBlocking {
        val source = source()
        val pending = pendingRecord()
        val store = FakeStore().apply { record = pending }
        val service = service(source, store)
        assertEquals(1, service.resumePendingPlatformFunding())
        assertEquals(listOf("resumePlatformFundingExternal"), source.calls)
        assertTrue(source.resumed.single().sameAs(pending))
        assertEquals(pending.recipients, source.resumed.single().recipients)
        assertNull(store.record)
        // Nothing left: the next sweep does nothing.
        assertEquals(0, service.resumePendingPlatformFunding())
        assertEquals(1, source.resumed.size)
    }

    @Test
    fun resume_consumedLock_clearsTheRecord() = runBlocking {
        val source = source().apply { lockStatus = { ASSET_LOCK_STATUS_CONSUMED } }
        val store = FakeStore().apply { record = pendingRecord() }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertTrue(source.calls.isEmpty())
        assertNull(store.record)
    }

    @Test
    fun resume_alreadyConsumedAnswer_keepsTheRecordAsCompletionUnconfirmed_neverResumedAgain_andStopsBlocking() = runBlocking {
        val source = source().apply {
            resume = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("already consumed") }
        }
        val store = FakeStore().apply { record = pendingRecord() }
        val service = service(source, store)
        assertEquals(0, service.resumePendingPlatformFunding())
        assertEquals(0, service.resumePendingPlatformFunding())
        assertEquals(1, source.resumed.size)
        // Kept, marked, out of the pending slot: never deleted for an unauthenticated answer.
        assertNull(store.record)
        val kept = store.readCompletionUnconfirmed().single()
        assertTrue(kept.completionUnconfirmed)
        assertTrue(kept.sameAs(pendingRecord().asCompletionUnconfirmed()))

        // A later process (new service instance, same store) does not resume it either.
        val restarted = service(source, store)
        assertEquals(0, restarted.resumePendingPlatformFunding())
        assertEquals(1, source.resumed.size)

        // The next Core → Platform send is not refused; its own record is the pending one.
        assertEquals(ExternalSendResult.Sent(LOCK_TXID), restarted.send(SendBalance.CORE, platform, amount, false))
        assertEquals(1, source.funded.size)
        assertEquals(1, store.readCompletionUnconfirmed().size)
    }

    @Test
    fun resume_alreadyConsumedAnswer_thatCannotBeMarked_staysPendingAndBlocking() = runBlocking {
        val source = source().apply {
            resume = { throw DashSdkError.PlatformWallet.AssetLockAlreadyConsumed("already consumed") }
        }
        val store = FakeStore().apply {
            record = pendingRecord()
            failMark = true
        }
        val service = service(source, store)
        assertEquals(0, service.resumePendingPlatformFunding())
        assertEquals(0, service.resumePendingPlatformFunding())
        assertEquals(1, source.resumed.size)
        assertEquals("earlier", store.record?.id)
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
            service.send(SendBalance.CORE, platform, amount, false)
        )
        assertTrue(source.funded.isEmpty())
    }

    @Test
    fun resume_withoutAnOutPoint_ignoresOnlyTheCompletionUnconfirmedLocks_ofThisWallet() = runBlocking {
        val otherOutPoint = "fe".repeat(32) + ":0"
        val store = FakeStore().apply {
            record = pendingRecord(outPointHex = null)
            unconfirmed += pendingRecord().asCompletionUnconfirmed().encode()
            unconfirmed += PendingPlatformFunding(
                "other-wallet", walletB, 162_000L, PlatformAddressBytes(0, hash20), amountCredits,
                PlatformAddressBytes(0, remainderHash), otherOutPoint, completionUnconfirmed = true
            ).encode()
        }
        // Another (genuinely open) funding lock still keeps the record.
        var source = source().apply { unconsumedLocks = { true } }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertEquals(setOf(OUT_POINT), source.lastExcludedOutPoints)
        assertEquals("earlier", store.record?.id)

        source = source().apply { unconsumedLocks = { false } }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertNull(store.record)

        // Their set unreadable: fail closed, the record is kept and the SDK is not asked.
        store.record = pendingRecord(outPointHex = null)
        store.failReadUnconfirmed = true
        source = source().apply { unconsumedLocks = { false } }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertNull(source.lastExcludedOutPoints)
        assertEquals("earlier", store.record?.id)
    }

    @Test
    fun resume_unconfirmedOutcome_keepsTheRecord_untilALaterResumeProvesIt() = runBlocking {
        // dashpay/platform#5556: Tenderdash's "tx already exists in cache" for the identical
        // transition no longer surfaces as "Object already exists"; the SDK waits for the
        // proved result and, when that fails, reports the outcome as unconfirmed.
        val unconfirmed = listOf<Throwable>(
            DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed(
                "state transition outcome is unconfirmed; reconcile the original operation " +
                    "before submitting a replacement: Object already exists: tx already exists in cache"
            ),
            DashSdkError.StateTransitionResultUnconfirmed("wait timeout"),
            RuntimeException("wrapped", DashSdkError.StateTransitionResultUnconfirmed("wait timeout"))
        )
        for (error in unconfirmed) {
            var fail = true
            val source = source().apply {
                resume = { if (fail) throw error }
            }
            val store = FakeStore().apply { record = pendingRecord() }
            val service = service(source, store)
            assertEquals(0, service.resumePendingPlatformFunding())
            assertEquals("earlier", store.record?.id)
            // Kept, so a new Core → Platform send is still refused, with nothing built.
            assertEquals(
                ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING),
                service.send(SendBalance.CORE, platform, amount, false)
            )
            assertTrue(source.funded.isEmpty())

            // The next sweep resubmits the same transition; its proved success clears it.
            fail = false
            assertEquals(1, service.resumePendingPlatformFunding())
            assertEquals(2, source.resumed.size)
            assertTrue(source.resumed.all { it.sameAs(pendingRecord()) })
            assertNull(store.record)
            assertEquals(ExternalSendResult.Sent(LOCK_TXID), service.send(SendBalance.CORE, platform, amount, false))
        }
    }

    @Test
    fun coreToPlatform_unconfirmedOutcome_isMayHaveGoneThrough_neverNotSent_andKeepsTheRecord() = runBlocking {
        // The typed error carries an arbitrary SDK diagnostic; a pre-broadcast-looking one must
        // not turn it into NotSent, whether or not the lock callback has fired.
        val diagnostics = listOf("no private key stored", "Insufficient funds", "Invalid identity data")
        for (built in listOf(false, true)) {
            for (diagnostic in diagnostics) {
                val source = source().apply {
                    fund = { _, onBuilt ->
                        if (built) onBuilt(OUT_POINT)
                        throw DashSdkError.StateTransitionResultUnconfirmed(diagnostic)
                    }
                }
                val store = FakeStore()
                assertEquals(
                    ExternalSendResult.MayHaveGoneThrough,
                    service(source, store).send(SendBalance.CORE, platform, amount, false)
                )
                val kept = requireNotNull(store.record)
                assertEquals(if (built) OUT_POINT else null, kept.outPointHex)
            }
        }
    }

    @Test
    fun resume_failure_keepsTheRecord_andAttemptsAreCappedPerProcess() = runBlocking {
        val source = source().apply { resume = { throw RuntimeException("platform timeout") } }
        val store = FakeStore().apply { record = pendingRecord() }
        val service = service(source, store)
        repeat(ExternalSendServiceImpl.MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS + 2) {
            assertEquals(0, service.resumePendingPlatformFunding())
        }
        assertEquals(ExternalSendServiceImpl.MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS, source.resumed.size)
        assertEquals("earlier", store.record?.id)
    }

    @Test
    fun resume_withoutAnOutPoint_clearsOnlyWhenNoFundingLockIsOpen() = runBlocking {
        var source = source().apply { unconsumedLocks = { true } }
        val store = FakeStore().apply { record = pendingRecord(outPointHex = null) }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertTrue(source.calls.isEmpty())
        assertEquals("earlier", store.record?.id)

        source = source().apply { unconsumedLocks = { false } }
        assertEquals(0, service(source, store).resumePendingPlatformFunding())
        assertTrue(source.calls.isEmpty())
        assertNull(store.record)
    }

    @Test
    fun resume_keepsTheRecord_forAnotherWallet_anUntrackedLock_orAnUnreadableStatus() = runBlocking {
        for (setup in listOf<(FakeSource) -> Unit>(
            { it.bound = mutableListOf(walletB) },
            { it.lockStatus = { null } },
            { it.lockStatus = { throw java.io.IOException("room") } },
            { it.cutover = { false } }
        )) {
            val source = source().also(setup)
            val store = FakeStore().apply { record = pendingRecord() }
            assertEquals(0, service(source, store).resumePendingPlatformFunding())
            assertTrue(source.calls.isEmpty())
            assertEquals("earlier", store.record?.id)
        }
    }

    @Test
    fun resume_doesNotRunAlongsideASend() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val source = source().apply {
            fund = { _, built ->
                built(OUT_POINT)
                runBlocking {
                    entered.complete(Unit)
                    release.await()
                }
            }
        }
        val store = FakeStore()
        val service = service(source, store)
        try {
            val send = async(Dispatchers.Default) { service.send(SendBalance.CORE, platform, amount, false) }
            entered.await()
            // The send owns its record (outpoint recorded, lock not done): the sweep keeps off it.
            assertEquals(0, service.resumePendingPlatformFunding())
            assertTrue(source.resumed.isEmpty())
            release.complete(Unit)
            assertEquals(ExternalSendResult.Sent(LOCK_TXID), send.await())
        } finally {
            release.complete(Unit)
        }
        assertNull(store.record)
    }

    // ── Reset Wallet: the wipe barrier ───────────────────────────────

    /** Every SDK write route except Core → Core (its funnel holds the barrier itself). */
    private val barrierRoutes: List<Pair<SendBalance, SendDestination>>
        get() = listOf(
            SendBalance.CORE to shielded,
            SendBalance.CORE to ownIdentity,
            SendBalance.CORE to platform,
            SendBalance.SHIELDED to core,
            SendBalance.SHIELDED to shielded,
            SendBalance.SHIELDED to platform,
            SendBalance.SHIELDED to otherIdentity,
            SendBalance.PLATFORM to platform,
            SendBalance.PLATFORM to ownIdentity,
            SendBalance.PLATFORM to core,
            SendBalance.PLATFORM to shielded,
            SendBalance.IDENTITY to core,
            SendBalance.IDENTITY to platform,
            SendBalance.IDENTITY to otherIdentity,
            SendBalance.IDENTITY to shielded
        )

    private fun barrierSource() = source().apply {
        platformBalances = { listOf(address(1, 900_000_000L), address(2, 900_000_000L)) }
    }

    @Test
    fun aWipeUnderWay_refusesEveryWrite_withNothingCalled_andNothingRecorded() = runBlocking {
        for ((from, to) in barrierRoutes) {
            val lock = FundingSelectionLock().apply { raiseWipeBarrier() }
            val source = barrierSource()
            val store = FakeStore()
            val result = service(source, store, lock).send(from, to, amount, false)
            assertEquals("$from → $to", ExternalSendResult.NotSent(NotSentReason.GENERIC), result)
            assertTrue("$from → $to: ${source.calls}", source.calls.isEmpty())
            assertNull("$from → $to", store.record)

            // The next wallet's sends go through once the wipe is done.
            lock.lowerWipeBarrier()
            val next = service(barrierSource(), FakeStore(), lock).send(from, to, amount, false)
            assertTrue("$from → $to", next is ExternalSendResult.Sent)
        }
    }

    @Test
    fun theFinalWalletCheck_runsInsideTheHold_soARefusalComesBeforeIt() = runBlocking {
        // One bound read before the hold (sendInner) and none inside it: the wipe refuses first.
        val lock = FundingSelectionLock().apply { raiseWipeBarrier() }
        var reads = 0
        val source = object : ExternalSendSource by barrierSource() {
            override suspend fun boundWalletIdOrNull(): String? {
                reads++
                return walletA
            }
        }
        val service = ExternalSendServiceImpl(
            source,
            AddressNetwork.DASH_TESTNET,
            FakeStore(),
            ioDispatcher = Dispatchers.Unconfined,
            fundingSelection = lock
        )
        assertEquals(
            ExternalSendResult.NotSent(NotSentReason.GENERIC),
            service.send(SendBalance.PLATFORM, platform, amount, false)
        )
        assertEquals(1, reads)
        lock.lowerWipeBarrier()
        assertEquals(ExternalSendResult.Sent(null), service.send(SendBalance.PLATFORM, platform, amount, false))
        assertEquals(3, reads)
    }

    @Test
    fun aWipeThatCancelsACreditsWrite_afterItsSubmission_isMayHaveGoneThrough_neverACancellation() = runBlocking {
        val lock = FundingSelectionLock()
        val source = source().apply {
            nativeWrite = {
                // Reset Wallet starts while the SDK call runs; the call then notices the cancel.
                lock.raiseWipeBarrier()
                yield()
            }
        }
        assertEquals(
            ExternalSendResult.MayHaveGoneThrough,
            service(source, fundingSelection = lock).send(SendBalance.PLATFORM, platform, amount, false)
        )
        assertEquals(listOf("platformTransfer"), source.calls)
    }

    @Test
    fun aWipeThatCancelsACoreToPlatformFunding_keepsItsBuiltLock_andIsMayHaveGoneThrough() = runBlocking {
        val lock = FundingSelectionLock()
        val store = FakeStore()
        val source = source().apply {
            fund = { _, built -> built(OUT_POINT) }
        }
        val gated = object : ExternalSendSource by source {
            override suspend fun fundPlatformExternal(
                record: PendingPlatformFunding,
                onAssetLockBuilt: (String) -> Unit
            ) {
                source.fundPlatformExternal(record, onAssetLockBuilt)
                lock.raiseWipeBarrier()
                yield()
            }
        }
        val service = ExternalSendServiceImpl(
            gated,
            AddressNetwork.DASH_TESTNET,
            store,
            ioDispatcher = Dispatchers.Unconfined,
            fundingSelection = lock
        )
        assertEquals(ExternalSendResult.MayHaveGoneThrough, service.send(SendBalance.CORE, platform, amount, false))
        // The lock was built: its record (with the outpoint) stays for the wipe to clear.
        assertEquals(OUT_POINT, store.record?.outPointHex)
    }

    @Test
    fun resume_refusedByAWipeUnderWay_callsNothing_andKeepsTheRecord() = runBlocking {
        val lock = FundingSelectionLock().apply { raiseWipeBarrier() }
        val source = source()
        val pending = pendingRecord()
        val store = FakeStore().apply { record = pending }
        assertEquals(0, service(source, store, lock).resumePendingPlatformFunding())
        assertTrue(source.resumed.isEmpty())
        assertTrue(requireNotNull(store.record).sameAs(pending))

        lock.lowerWipeBarrier()
        assertEquals(1, service(source, store, lock).resumePendingPlatformFunding())
        assertNull(store.record)
    }

    @Test
    fun theAddressFundingLockType_isNotOneTheShieldedOrIdentitySweepsRead() {
        assertTrue(ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP != ASSET_LOCK_FUNDING_TYPE_SHIELDED_TOPUP)
        assertTrue(
            org.dashfoundation.dashsdk.wallet.TrackedAssetLock.FundingType.values()
                .none { it.raw == ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP }
        )
    }

    private companion object {
        const val OUT_POINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef:1"
        const val LOCK_TXID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val SHIELD_LOCK_TXID = "aa23456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TOP_UP_LOCK_TXID = "bb23456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val remainderHash = ByteArray(20) { 7 }
    }

    // ── Platform-address resync after a Platform-balance change (iOS schedulePlatformResync) ──

    @Test
    fun changesPlatformBalance_ownPlatformLegs_onlyWhenSubmittedOrMaybe() {
        val sent = ExternalSendResult.Sent(null)
        val maybe = ExternalSendResult.MayHaveGoneThrough
        val notSent = ExternalSendResult.NotSent(NotSentReason.GENERIC)
        val own = { true }
        val thirdParty = { false }
        // Our debit, or a credit to a known own address (Core → Platform: its remainder).
        val ownLegs = listOf(
            Triple(SendBalance.PLATFORM, core, thirdParty), // Platform → Core
            Triple(SendBalance.PLATFORM, ownIdentity, thirdParty), // Platform → Identity
            Triple(SendBalance.PLATFORM, platform, thirdParty), // Platform → (a third party's) Platform
            Triple(SendBalance.PLATFORM, shielded, thirdParty), // Platform → Shielded
            Triple(SendBalance.CORE, platform, thirdParty), // Core → Platform: the remainder is ours
            Triple(SendBalance.SHIELDED, platform, own), // Shielded → own Platform
            Triple(SendBalance.IDENTITY, platform, own) // Identity → own Platform
        )
        for ((from, to, isOwn) in ownLegs) {
            assertTrue("$from → $to", changesPlatformBalance(from, to, sent, isOwn))
            assertTrue("$from → $to", changesPlatformBalance(from, to, maybe, isOwn))
            assertFalse("$from → $to", changesPlatformBalance(from, to, notSent, isOwn))
        }
        // A third party's Platform address credited from a non-Platform source: ordinary cadence.
        for (from in listOf(SendBalance.SHIELDED, SendBalance.IDENTITY)) {
            assertFalse("$from → third-party Platform", changesPlatformBalance(from, platform, sent, thirdParty))
            assertFalse("$from → third-party Platform", changesPlatformBalance(from, platform, maybe, thirdParty))
        }
        for ((from, to) in listOf(SendBalance.CORE to core, SendBalance.SHIELDED to core, SendBalance.IDENTITY to otherIdentity)) {
            assertFalse("$from → $to", changesPlatformBalance(from, to, sent, own))
        }
        assertFalse(
            changesPlatformBalance(SendBalance.CORE, shielded, ExternalSendResult.InterruptedCompletesAutomatically, own)
        )
    }

    @Test
    fun changesPlatformBalance_readsOwnership_onlyForASubmittedNonCoreCreditToAPlatformAddress() {
        var reads = 0
        val isOwn = { reads++; true }
        val sent = ExternalSendResult.Sent(null)
        changesPlatformBalance(SendBalance.PLATFORM, platform, sent, isOwn)
        changesPlatformBalance(SendBalance.CORE, platform, sent, isOwn)
        changesPlatformBalance(SendBalance.SHIELDED, core, sent, isOwn)
        changesPlatformBalance(SendBalance.SHIELDED, platform, ExternalSendResult.NotSent(NotSentReason.GENERIC), isOwn)
        assertEquals(0, reads)
        changesPlatformBalance(SendBalance.SHIELDED, platform, sent, isOwn)
        assertEquals(1, reads)
    }

    @Test
    fun send_schedulesThePlatformResync_afterASubmittedPlatformLeg_only() = runBlocking {
        var resyncs = 0
        fun svc(source: FakeSource) = service(source, onPlatformBalanceChanged = { resyncs++ })

        assertEquals(ExternalSendResult.Sent(null), svc(source()).send(SendBalance.PLATFORM, platform, amount, false))
        assertEquals("Platform → Platform", 1, resyncs)

        val withdraw = source().apply { platformBalances = { listOf(address(1, 900_000_000L)) } }
        assertEquals(ExternalSendResult.Sent(null), svc(withdraw).send(SendBalance.PLATFORM, core, amount, false))
        assertEquals("Platform → Core", 2, resyncs)

        withdraw.nativeWrite = { throw RuntimeException("connection reset") }
        assertEquals(ExternalSendResult.MayHaveGoneThrough, svc(withdraw).send(SendBalance.PLATFORM, core, amount, false))
        assertEquals("may have gone through", 3, resyncs)

        withdraw.nativeWrite = { throw DashSdkError.InvalidParameter("bad address") }
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), svc(withdraw).send(SendBalance.PLATFORM, core, amount, false))
        assertEquals("not sent: no resync", 3, resyncs)

        assertEquals(ExternalSendResult.Sent("txid"), svc(source()).send(SendBalance.CORE, core, amount, false))
        assertEquals("Core → Core: no Platform leg", 3, resyncs)
    }

    /**
     * Shielded → Platform: External Send is the one hook (ShieldedBalanceServiceImpl does not
     * schedule for its address-taking writes). An unshield to a third party's Platform address
     * leaves the payer's addresses on the ordinary cadence; one to a held own address, and
     * Platform → Shielded (our debit), schedule exactly once.
     */
    @Test
    fun send_shieldedPlatformLegs_scheduleOnlyForTheWalletsOwnPlatformSide() = runBlocking {
        var resyncs = 0
        val toThirdParty = service(source(), onPlatformBalanceChanged = { resyncs++ })
            .send(SendBalance.SHIELDED, platform, amount, false)
        assertTrue(toThirdParty is ExternalSendResult.Sent)
        assertEquals("Shielded → third-party Platform: no resync", 0, resyncs)

        val maybeToThirdParty = source().apply { shieldedResult = { SdkWriteResult.Ambiguous(RuntimeException("timeout")) } }
        val maybe = service(maybeToThirdParty, onPlatformBalanceChanged = { resyncs++ })
            .send(SendBalance.SHIELDED, platform, amount, false)
        assertEquals(ExternalSendResult.MayHaveGoneThrough, maybe)
        assertEquals("may have gone through to a third party: no resync", 0, resyncs)

        val heldOwn = source().apply { heldSelfPayment = { setOf(org.bitcoinj.core.Utils.HEX.encode(hash20)) } }
        val toOwn = service(heldOwn, onPlatformBalanceChanged = { resyncs++ })
            .send(SendBalance.SHIELDED, platform, amount, false)
        assertTrue(toOwn is ExternalSendResult.Sent)
        assertEquals("Shielded → held own Platform", 1, resyncs)

        val unreadable = source().apply { heldSelfPayment = { throw IllegalStateException("unreadable") } }
        val failClosed = service(unreadable, onPlatformBalanceChanged = { resyncs++ })
            .send(SendBalance.SHIELDED, platform, amount, false)
        assertTrue(failClosed is ExternalSendResult.Sent)
        assertEquals("ownership unreadable: no resync", 1, resyncs)

        val platformToShielded = service(source(), onPlatformBalanceChanged = { resyncs++ })
            .send(SendBalance.PLATFORM, shielded, amount, false)
        assertTrue(platformToShielded is ExternalSendResult.Sent)
        assertEquals("Platform → Shielded", 2, resyncs)
    }

    @Test
    fun send_aFailingResyncScheduler_neverChangesTheResult() = runBlocking {
        val result = service(source(), onPlatformBalanceChanged = { throw IllegalStateException("scope gone") })
            .send(SendBalance.PLATFORM, platform, amount, false)
        assertEquals(ExternalSendResult.Sent(null), result)
    }

    // ── Send / Max shielded balance: unknown while a shielded spend reconciles ──

    @Test
    fun sendableShieldedBalance_isNull_whileReconciling_evenWithANonzeroStore() {
        val store = Dash(150_000_000L)
        assertEquals(store, sendableShieldedBalance(store, ShieldedSyncStatus.READY, reconciling = false))
        assertNull(sendableShieldedBalance(store, ShieldedSyncStatus.READY, reconciling = true))
        assertNull(sendableShieldedBalance(store, ShieldedSyncStatus.SYNCING, reconciling = false))
        assertNull(sendableShieldedBalance(store, ShieldedSyncStatus.NOT_READY, reconciling = false))
    }

    /**
     * Through the production source: a nonzero store with no display hold (an ambiguous
     * spend's reserved inputs, or an intermediate balance) is still unknown while the spend
     * reconciles, and becomes the store once it settles.
     */
    @Test
    fun productionSource_shieldedBalance_isNullWhileReconciling_withoutAHold() = runBlocking {
        val store = Dash(150_000_000L)
        val reconciling = kotlinx.coroutines.flow.MutableStateFlow(true)
        val shielded = io.mockk.mockk<ShieldedBalanceService> {
            io.mockk.every { observeShieldedBalance() } returns flowOf(store)
            io.mockk.every { shieldedSyncStatus } returns kotlinx.coroutines.flow.MutableStateFlow(ShieldedSyncStatus.READY)
            io.mockk.every { shieldedSpendReconciling } returns reconciling
            io.mockk.every { shieldedBalanceHeld } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        }
        val config = io.mockk.mockk<de.schildbach.wallet.ui.dashpay.utils.DashPayConfig> {
            io.mockk.every {
                observePreservingErrors(de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.USE_KOTLIN_SDK_SHIELDED)
            } returns flowOf(true)
        }
        val source = DashSdkExternalSendSource(
            io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true),
            io.mockk.mockk(relaxed = true), shielded, io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true),
            config, io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true),
            io.mockk.mockk(relaxed = true)
        )

        assertNull(source.observeShieldedBalance().first())
        reconciling.value = false
        assertEquals(store, source.observeShieldedBalance().first())
    }
}
