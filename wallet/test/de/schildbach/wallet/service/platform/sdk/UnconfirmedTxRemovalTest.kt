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

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dagger.Lazy
import de.schildbach.wallet.data.OwedUnconfirmedTxRemoval
import de.schildbach.wallet.data.UnconfirmedTxRemovalConfig
import de.schildbach.wallet.database.dao.InstantSendLockDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.payments.PendingDirectPaymentVerifier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.WalletDataProvider
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * "Remove if Not on Network" against an in-memory instance of the AAR's own Room schema and the
 * real owed-removals DataStore: which transactions qualify, what the excision leaves in the
 * store, what each step does when it is repeated or cut short, and that nothing is recorded
 * unless a block explorer says the network does not have the transaction.
 *
 * Robolectric runner: needs a real SQLite and a Context, the same `sdk = 29` host setup
 * [AddressPoolBackfillDbTest] uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class UnconfirmedTxRemovalTest {

    private lateinit var db: DashDatabase
    private lateinit var config: UnconfirmedTxRemovalConfig

    private val walletIdHex = "11".repeat(32)
    private val walletId = requireNotNull(walletIdFromHex(walletIdHex))
    private val otherWalletId = requireNotNull(walletIdFromHex("22".repeat(32)))

    private val fundingTxIdHex = "a1".repeat(32)
    private val stuckTxIdHex = "b2".repeat(32)
    private val fundingTxid = requireNotNull(wireTxidBytesOrNull(fundingTxIdHex))
    private val stuckTxid = requireNotNull(wireTxidBytesOrNull(stuckTxIdHex))

    private val spentOutpoint = fundingTxid + byteArrayOf(0, 0, 0, 0)
    private val changeOutpoint = stuckTxid + byteArrayOf(1, 0, 0, 0)

    private val owed = OwedUnconfirmedTxRemoval(walletIdHex, stuckTxIdHex, firstSeenSecs = 1_700_000_000L)

    private val store get() = db.openHelper.writableDatabase

    /** Transactions the app's InstantSend lock table holds. */
    private var lockedInApp = emptySet<String>()

    private suspend fun applyOwed() =
        applyOwedUnconfirmedTxRemovals(config, store) { ids -> ids.filter { it in lockedInApp } }

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), DashDatabase::class.java)
            .allowMainThreadQueries().build()
        // One config per test: DataStore refuses a second instance on the same file.
        config = UnconfirmedTxRemovalConfig(
            ApplicationProvider.getApplicationContext<Application>(),
            mockk<WalletDataProvider>(relaxed = true)
        )
        runBlocking { config.clearAll() }
        for (id in listOf(walletId, otherWalletId)) {
            exec(
                "INSERT INTO wallets (walletId, walletGroupId, birthHeight, syncedHeight, lastSynced, " +
                    "isImported, createdAt, lastUpdated) VALUES (?, ?, 0, 0, 0, 0, 0, 0)",
                id, id
            )
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun exec(sql: String, vararg args: Any?) = store.execSQL(sql, args)

    private fun insertTx(
        txid: ByteArray,
        context: Int = TX_CONTEXT_MEMPOOL,
        blockHeight: Int = 0,
        direction: Int = TX_DIRECTION_OUTGOING,
        kind: Int = TX_TYPE_KIND_STANDARD
    ) = exec(
        "INSERT INTO transactions (txid, transactionData, context, blockHeight, blockTimestamp, blockPosition, " +
            "hasBlockPosition, direction, transactionType, transactionTypeKind, netAmount, label, firstSeen, " +
            "createdAt, lastUpdated) VALUES (?, x'', ?, ?, 0, 0, 0, ?, 'Standard', ?, -1000, '', ?, 0, 0)",
        txid, context, blockHeight, direction, kind, owed.firstSeenSecs
    )

    private fun insertTxo(outpoint: ByteArray, txid: ByteArray, owner: ByteArray, spentBy: ByteArray? = null) = exec(
        "INSERT INTO txos (outpoint, vout, amount, address, scriptPubKey, height, isCoinbase, isConfirmed, " +
            "isInstantLocked, isLocked, isSpent, createdAt, lastUpdated, walletId, txid, spendingTxid, " +
            "spendingInputIndex) VALUES (?, 0, 5000, 'addr', x'', 0, 0, 0, 0, 0, ?, 0, 0, ?, ?, ?, ?)",
        outpoint, if (spentBy != null) 1 else 0, owner, txid, spentBy, spentBy?.let { 0 }
    )

    /** A confirmed funding transaction whose output the stuck payment spends, with change back. */
    private fun seedStuckPayment(owner: ByteArray = walletId, context: Int = TX_CONTEXT_MEMPOOL, blockHeight: Int = 0) {
        insertTx(fundingTxid, context = TX_CONTEXT_CHAIN_LOCKED, blockHeight = 100, direction = 0)
        insertTx(stuckTxid, context = context, blockHeight = blockHeight)
        insertTxo(spentOutpoint, fundingTxid, owner, spentBy = stuckTxid)
        insertTxo(changeOutpoint, stuckTxid, owner)
    }

    private fun txCount(txid: ByteArray) =
        store.query("SELECT COUNT(*) FROM transactions WHERE txid = x'${txid.hex()}'").use { it.moveToFirst(); it.getInt(0) }

    private fun txoState(outpoint: ByteArray): Pair<Int, Boolean>? =
        store.query("SELECT isSpent, spendingTxid IS NULL FROM txos WHERE outpoint = x'${outpoint.hex()}'").use {
            if (it.moveToFirst()) it.getInt(0) to (it.getInt(1) == 1) else null
        }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun row(
        context: Int = TX_CONTEXT_MEMPOOL,
        blockHeight: Int = 0,
        direction: Int = TX_DIRECTION_OUTGOING,
        kind: Int = TX_TYPE_KIND_STANDARD
    ) = UnconfirmedTxRemovalRow(context, blockHeight, direction, kind, firstSeenSecs = 0)

    // --- which transactions qualify ---------------------------------------------------------

    @Test
    fun onlyAnUnconfirmedPaymentOrReceiveOfThisWalletQualifies() {
        fun eligibility(row: UnconfirmedTxRemovalRow?, locked: Boolean = false, touches: Boolean = true) =
            unconfirmedTxRemovalEligibility(row, instantSendLocked = locked, touchesWallet = touches)

        val eligible = UnconfirmedTxRemovalEligibility.ELIGIBLE
        assertEquals(eligible, eligibility(row()))
        assertEquals("a receive", eligible, eligibility(row(direction = TX_DIRECTION_INCOMING)))
        // a withdrawal's Core transaction: a receive of a special kind, which Platform can replace
        assertEquals(eligible, eligibility(row(direction = TX_DIRECTION_INCOMING, kind = 9)))

        assertEquals(UnconfirmedTxRemovalEligibility.NOT_FOUND, eligibility(null))
        val confirmed = UnconfirmedTxRemovalEligibility.CONFIRMED
        assertEquals(confirmed, eligibility(row(context = TX_CONTEXT_INSTANT_SEND)))
        assertEquals(confirmed, eligibility(row(context = TX_CONTEXT_CHAIN_LOCKED)))
        assertEquals(confirmed, eligibility(row(blockHeight = 7)))
        // the app's own InstantSend lock table counts: the SDK never writes that context on Android
        assertEquals(confirmed, eligibility(row(), locked = true))

        val notRemovable = UnconfirmedTxRemovalEligibility.NOT_A_REMOVABLE_KIND
        assertEquals("an asset lock", notRemovable, eligibility(row(kind = TX_TYPE_KIND_ASSET_LOCK)))
        assertEquals("an outgoing kind not yet known", notRemovable, eligibility(row(kind = TX_TYPE_KIND_UNKNOWN)))
        assertEquals("a move inside the wallet", notRemovable, eligibility(row(direction = 2)))
        assertEquals("a CoinJoin step", notRemovable, eligibility(row(direction = 3)))
        // not yet classified: it could be an asset lock
        for (kind in listOf(TX_TYPE_KIND_COINBASE, TX_TYPE_KIND_COINJOIN, TX_TYPE_KIND_ASSET_LOCK, TX_TYPE_KIND_UNKNOWN)) {
            assertEquals(notRemovable, eligibility(row(direction = TX_DIRECTION_INCOMING, kind = kind)))
        }
        assertEquals(UnconfirmedTxRemovalEligibility.NOT_THIS_WALLET, eligibility(row(), touches = false))
    }

    @Test
    fun onlyAnExplorerThatAnsweredNotFoundSaysTheNetworkDoesNotHaveIt() {
        assertEquals(ExplorerTxStatus.KNOWN, insightTxStatus(200))
        assertEquals(ExplorerTxStatus.UNKNOWN, insightTxStatus(404))
        for (code in listOf(204, 301, 400, 403, 429, 500, 502, 503)) {
            assertEquals(ExplorerTxStatus.UNAVAILABLE, insightTxStatus(code))
        }
    }

    // --- the excision -----------------------------------------------------------------------

    @Test
    fun excisionFreesTheSpentCoinsAndTakesTheRowAndItsOutputs() {
        seedStuckPayment()

        assertEquals(UnconfirmedTxExcision.EXCISED, exciseUnconfirmedTransaction(store, walletId, stuckTxid))

        assertEquals(0, txCount(stuckTxid))
        assertEquals("the spent coin is unspent again", 0 to true, txoState(spentOutpoint))
        assertEquals("its own change output is gone with it", null, txoState(changeOutpoint))
        assertEquals("the funding transaction is untouched", 1, txCount(fundingTxid))
    }

    @Test
    fun excisionIsSafeToRepeat() {
        seedStuckPayment()
        exciseUnconfirmedTransaction(store, walletId, stuckTxid)

        assertEquals(UnconfirmedTxExcision.ALREADY_GONE, exciseUnconfirmedTransaction(store, walletId, stuckTxid))
        assertEquals(0 to true, txoState(spentOutpoint))
    }

    @Test
    fun aTransactionThatGainedABlockIsKept() {
        seedStuckPayment(context = TX_CONTEXT_MEMPOOL, blockHeight = 120)

        assertEquals(UnconfirmedTxExcision.KEPT_CONFIRMED, exciseUnconfirmedTransaction(store, walletId, stuckTxid))

        assertEquals(1, txCount(stuckTxid))
        assertEquals("still spent", 1 to false, txoState(spentOutpoint))
    }

    @Test
    fun aLockedTransactionIsKept() {
        seedStuckPayment(context = TX_CONTEXT_INSTANT_SEND)

        assertEquals(UnconfirmedTxExcision.KEPT_CONFIRMED, exciseUnconfirmedTransaction(store, walletId, stuckTxid))
        assertEquals(1, txCount(stuckTxid))
    }

    @Test
    fun anotherWalletsTransactionIsKept() {
        seedStuckPayment(owner = otherWalletId)

        assertEquals(
            UnconfirmedTxExcision.KEPT_NOT_THIS_WALLET,
            exciseUnconfirmedTransaction(store, walletId, stuckTxid)
        )
        assertEquals(1, txCount(stuckTxid))
        assertEquals(1 to false, txoState(spentOutpoint))
    }

    // --- a dead parent and the payment that spent it ----------------------------------------------

    private val deadParentTxIdHex = "c7".repeat(32)
    private val deadParentTxid = requireNotNull(wireTxidBytesOrNull(deadParentTxIdHex))
    private val deadCoin = deadParentTxid + byteArrayOf(0, 0, 0, 0)
    private val owedParent = owed.copy(txIdHex = deadParentTxIdHex)

    /**
     * The field case: an unconfirmed withdrawal (never mined, later replaced by Platform) whose
     * only output the stuck payment spends. [change] false is a payment that spent all of it.
     */
    private fun seedPaymentOfADeadWithdrawal(change: Boolean = true) {
        insertTx(deadParentTxid, direction = TX_DIRECTION_INCOMING, kind = 9)
        insertTx(stuckTxid)
        insertTxo(deadCoin, deadParentTxid, walletId, spentBy = stuckTxid)
        if (change) insertTxo(changeOutpoint, stuckTxid, walletId)
    }

    @Test
    fun aParentIsKeptWhileSomethingStillInTheStoreSpendsItsOutput() {
        seedPaymentOfADeadWithdrawal()

        assertEquals(
            UnconfirmedTxExcision.KEPT_SPENT_BY_ANOTHER,
            exciseUnconfirmedTransaction(store, walletId, deadParentTxid)
        )
        assertEquals(1, txCount(deadParentTxid))
        assertEquals(1 to false, txoState(deadCoin))
    }

    @Test
    fun aDeadParentAndItsChildAreBothRemovedLeavingNoPhantomCoin() = runBlocking {
        for (change in listOf(true, false)) {
            seedPaymentOfADeadWithdrawal(change)
            // parent first in the store: the order they are applied in must not follow it
            config.addAll(listOf(owedParent, owed))

            applyOwed()

            assertEquals("change=$change", 0, txCount(stuckTxid))
            assertEquals("change=$change", 0, txCount(deadParentTxid))
            assertEquals("the coin that never existed is gone, not unspent", null, txoState(deadCoin))
            assertEquals(null, txoState(changeOutpoint))
            assertEquals(
                setOf(owedParent.copy(excised = true), owed.copy(excised = true)),
                config.getAllOrThrow().toSet()
            )
            config.clearAll()
        }
    }

    @Test
    fun aParentWhoseChildIsNotOwedIsKeptAndItsRemovalDropped() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        config.add(owedParent)

        applyOwed()

        assertEquals(1, txCount(deadParentTxid))
        assertEquals(1, txCount(stuckTxid))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aRequestForThePaymentTakesItsDeadParentToo() = runBlocking {
        seedPaymentOfADeadWithdrawal()

        assertEquals(UnconfirmedTxRemovalRequest.RECORDED, service().request(stuckTxIdHex))

        assertEquals(setOf(owed, owedParent), config.getAllOrThrow().toSet())
    }

    @Test
    fun aRequestForTheDeadParentTakesThePaymentThatSpentIt() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        val service = service()
        assertTrue("an unconfirmed receive is offered", service.isOffered(deadParentTxIdHex))

        assertEquals(UnconfirmedTxRemovalRequest.RECORDED, service.request(deadParentTxIdHex))

        assertEquals(setOf(owed, owedParent), config.getAllOrThrow().toSet())
    }

    @Test
    fun aParentTheNetworkHasStaysWhenItsChildIsRemoved() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        explorerByTx = mapOf(deadParentTxIdHex to ExplorerTxStatus.KNOWN)

        assertEquals(UnconfirmedTxRemovalRequest.RECORDED, service().request(stuckTxIdHex))
        assertEquals(listOf(owed), config.getAllOrThrow())

        applyOwed()
        assertEquals(1, txCount(deadParentTxid))
        assertEquals("its coin is real and unspent again", 0 to true, txoState(deadCoin))
    }

    @Test
    fun aChainIsRemovedAsAWholeOrNotAtAll() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        val service = service()

        explorerByTx = mapOf(deadParentTxIdHex to ExplorerTxStatus.UNAVAILABLE)
        assertEquals(UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE, service.request(stuckTxIdHex))

        // the network has the child of a parent it does not have: a contradiction, so nothing goes
        explorerByTx = mapOf(stuckTxIdHex to ExplorerTxStatus.KNOWN)
        assertEquals(UnconfirmedTxRemovalRequest.ON_NETWORK, service.request(deadParentTxIdHex))

        // a child that does not qualify by itself (InstantSend locked) refuses the parent's removal
        explorerByTx = emptyMap()
        coEvery { locks.getLockedTxIds(listOf(stuckTxIdHex)) } returns listOf(stuckTxIdHex)
        assertEquals(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE, service.request(deadParentTxIdHex))

        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    // --- applying what is owed, before the wallets load -----------------------------------------

    @Test
    fun anOwedRemovalIsAppliedAndMarkedExcised() = runBlocking {
        seedStuckPayment()
        config.add(owed)

        applyOwed()

        assertEquals(0, txCount(stuckTxid))
        assertEquals(listOf(owed.copy(excised = true)), config.getAllOrThrow())
    }

    @Test
    fun aProcessDeathBetweenTheDeleteAndTheMarkIsFinishedOnTheNextStart() = runBlocking {
        seedStuckPayment()
        config.add(owed)
        // the rows went, the mark did not land
        exciseUnconfirmedTransaction(store, walletId, stuckTxid)

        applyOwed()

        assertEquals(listOf(owed.copy(excised = true)), config.getAllOrThrow())
    }

    @Test
    fun aRemovalOfATransactionThatConfirmedMeanwhileIsDropped() = runBlocking {
        seedStuckPayment(blockHeight = 120)
        config.add(owed)

        applyOwed()

        assertEquals(1, txCount(stuckTxid))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun anUnreadableOwedStoreRemovesNothing() = runBlocking {
        seedStuckPayment()
        config.set(UnconfirmedTxRemovalConfig.OWED_REMOVALS, "[{\"walletId\":\"zz\"}]")

        applyOwed()

        assertEquals(1, txCount(stuckTxid))
        assertEquals(1 to false, txoState(spentOutpoint))
    }

    @Test
    fun anAlreadyExcisedRemovalIsNotAppliedAgain() = runBlocking {
        config.add(owed.copy(excised = true))
        // the transaction came back from the network after its removal
        seedStuckPayment()

        applyOwed()

        assertEquals(1, txCount(stuckTxid))
    }

// --- the request ------------------------------------------------------------------------------

    private val verifier = mockk<PendingDirectPaymentVerifier>()
    private val displayCache = mockk<TxDisplayCacheDao>(relaxed = true)
    private val locks = mockk<InstantSendLockDao>()
    private val sdk = mockk<DashSdkService>(relaxed = true)
    private val binder = mockk<SdkWalletBinder>(relaxed = true)
    private var fullRescanOwed: Boolean? = null
    private val dashPayConfig = mockk<de.schildbach.wallet.ui.dashpay.utils.DashPayConfig> {
        coEvery {
            getPreservingErrors(de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.SDK_RECOVERY_RESCAN_OWED)
        } answers { fullRescanOwed }
    }
    private var explorerAnswer = ExplorerTxStatus.UNKNOWN

    /** Per-transaction answers; anything not listed gets [explorerAnswer]. */
    private var explorerByTx = emptyMap<String, ExplorerTxStatus>()
    private var afterExplorer: () -> Unit = {}

    private fun service(sdkOwnsL1: Boolean = true): UnconfirmedTxRemovalService {
        every { sdk.databaseOrNull() } returns db
        every { sdk.loadedWalletIds() } returns setOf(walletIdHex)
        coEvery { locks.getLockedTxIds(any()) } returns emptyList()
        coEvery { verifier.forgetEngineReservations() } returns Unit
        val coordinator = mockk<CutoverCoordinator>()
        every { coordinator.sdkOwnsL1Flow() } returns flowOf(sdkOwnsL1)
        return UnconfirmedTxRemovalService(
            sdk, config, locks, displayCache, Lazy { verifier }, coordinator,
            { txId -> (explorerByTx[txId] ?: explorerAnswer).also { afterExplorer() } },
            Lazy { binder },
            dashPayConfig
        )
    }

    @Test
    fun aRequestIsRecordedOnlyWhenTheExplorerDoesNotHaveTheTransaction() = runBlocking {
        seedStuckPayment()
        val service = service()

        explorerAnswer = ExplorerTxStatus.KNOWN
        assertEquals(UnconfirmedTxRemovalRequest.ON_NETWORK, service.request(stuckTxIdHex))
        explorerAnswer = ExplorerTxStatus.UNAVAILABLE
        assertEquals(UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE, service.request(stuckTxIdHex))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
        assertTrue(service.isOffered(stuckTxIdHex))

        explorerAnswer = ExplorerTxStatus.UNKNOWN
        assertEquals(UnconfirmedTxRemovalRequest.RECORDED, service.request(stuckTxIdHex))

        assertEquals(listOf(owed), config.getAllOrThrow())
        assertEquals("nothing is deleted by the request", 1, txCount(stuckTxid))
        assertFalse("an owed removal is not offered again", service.isOffered(stuckTxIdHex))
    }

    @Test
    fun aTransactionThatConfirmedWhileTheExplorerWasAskedIsNotRecorded() = runBlocking {
        seedStuckPayment()
        val service = service()
        afterExplorer = { exec("UPDATE transactions SET blockHeight = 120 WHERE txid = ?", stuckTxid) }

        assertEquals(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE, service.request(stuckTxIdHex))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aLockedOrForeignOrDashjOwnedTransactionIsNotOffered() = runBlocking {
        seedStuckPayment()
        assertFalse("the SDK does not own L1", service(sdkOwnsL1 = false).isOffered(stuckTxIdHex))

        val service = service()
        coEvery { locks.getLockedTxIds(listOf(stuckTxIdHex)) } returns listOf(stuckTxIdHex)
        assertFalse("InstantSend locked", service.isOffered(stuckTxIdHex))
        assertEquals(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE, service.request(stuckTxIdHex))

        coEvery { locks.getLockedTxIds(any()) } throws IllegalStateException("unreadable")
        assertFalse("an unreadable lock table is not 'no lock'", service.isOffered(stuckTxIdHex))
        assertEquals(UnconfirmedTxRemovalRequest.FAILED, service.request(stuckTxIdHex))
        assertFalse("a confirmed transaction", service.isOffered(fundingTxIdHex))
    }

// --- Rescan Blockchain drops every unconfirmed transaction -----------------------------------

    @Test
    fun aRescanRecordsEveryUnconfirmedTransactionWithoutAskingAnExplorer() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        // a confirmed receive stays
        insertTx(fundingTxid, context = TX_CONTEXT_CHAIN_LOCKED, blockHeight = 100, direction = TX_DIRECTION_INCOMING)
        insertTxo(spentOutpoint, fundingTxid, walletId)
        explorerAnswer = ExplorerTxStatus.KNOWN
        coEvery { sdk.reloadWalletManager() } returns true

        service().applyDuringRescan()

        assertEquals(setOf(owed, owedParent), config.getAllOrThrow().toSet())
        coVerify(exactly = 1) { sdk.reloadWalletManager() }
        coVerify(exactly = 1) { binder.resetForRuntimeReload() }
    }

    @Test
    fun aRescanKeepsLockedTransactionsAndKindsThatCannotBeRemoved() = runBlocking {
        // InstantSend-locked in the app's own table
        seedStuckPayment()
        // an unconfirmed asset lock funded by a wallet coin
        val assetLock = requireNotNull(wireTxidBytesOrNull("a5".repeat(32)))
        insertTx(assetLock, kind = TX_TYPE_KIND_ASSET_LOCK)
        insertTxo(assetLock + byteArrayOf(0, 0, 0, 0), assetLock, walletId)
        val service = service()
        coEvery { locks.getLockedTxIds(listOf(stuckTxIdHex)) } returns listOf(stuckTxIdHex)

        service.applyDuringRescan()

        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aRescanReloadsTheWalletsEvenWithNothingToDrop() = runBlocking {
        insertTx(fundingTxid, context = TX_CONTEXT_CHAIN_LOCKED, blockHeight = 100, direction = TX_DIRECTION_INCOMING)
        insertTxo(spentOutpoint, fundingTxid, walletId)
        val service = service()

        coEvery { sdk.reloadWalletManager() } returns true

        service.applyDuringRescan()

        assertEquals("nothing is recorded for a wallet with nothing unconfirmed",
            emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
        coVerify(exactly = 1) { sdk.reloadWalletManager() }
        coVerify(exactly = 1) { binder.resetForRuntimeReload() }
    }

    @Test
    fun aRescanStillAppliesWhatTheUserAskedForWhenTheStoreCannotBeRead() = runBlocking {
        config.add(owed)
        val service = service()
        coEvery { locks.getLockedTxIds(any()) } throws IllegalStateException("unreadable")
        seedStuckPayment()
        coEvery { sdk.reloadWalletManager() } returns true

        service.applyDuringRescan()

        assertEquals("nothing more was recorded", listOf(owed), config.getAllOrThrow())
        coVerify(exactly = 1) { sdk.reloadWalletManager() }
    }

    @Test
    fun aRemovalStaysOwedWhenNoManagerWasRunning() = runBlocking {
        config.add(owed)
        coEvery { sdk.reloadWalletManager() } returns false

        service().applyDuringRescan()

        assertEquals("still owed, for the next start", listOf(owed), config.getAllOrThrow())
    }

    @Test
    fun aFailedReloadDoesNotEscapeTheRescan() = runBlocking {
        config.add(owed)
        coEvery { sdk.reloadWalletManager() } throws IllegalStateException("native")

        service().applyDuringRescan()

        assertEquals(listOf(owed), config.getAllOrThrow())
    }

// --- review fixes ----------------------------------------------------------------------------

    @Test
    fun anOwedRemovalOfATransactionThatLockedSinceIsDroppedNotApplied() = runBlocking {
        seedStuckPayment()
        config.add(owed)
        lockedInApp = setOf(stuckTxIdHex)

        applyOwed()

        assertEquals("the locked payment stays", 1, txCount(stuckTxid))
        assertEquals(1 to false, txoState(spentOutpoint))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun anUnreadableLockTableDeletesNothingAndKeepsTheRemovalOwed() = runBlocking {
        seedStuckPayment()
        config.add(owed)

        applyOwedUnconfirmedTxRemovals(config, store) { throw IllegalStateException("unreadable") }

        assertEquals(1, txCount(stuckTxid))
        assertEquals(listOf(owed), config.getAllOrThrow())
    }

    /** The stuck payment spends a coin of an unconfirmed move inside the wallet, which cannot be removed. */
    private fun seedPaymentOfAnUnconfirmedInternalMove() {
        insertTx(deadParentTxid, direction = 2)
        insertTx(stuckTxid)
        insertTxo(deadCoin, deadParentTxid, walletId, spentBy = stuckTxid)
        insertTxo(changeOutpoint, stuckTxid, walletId)
    }

    @Test
    fun aRequestIsRefusedWhenAnUnconfirmedParentCannotGoWithIt() = runBlocking {
        seedPaymentOfAnUnconfirmedInternalMove()

        assertEquals(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE, service().request(stuckTxIdHex))
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aRescanLeavesOutAChildWhoseUnconfirmedParentCannotBeRemoved() = runBlocking {
        seedPaymentOfAnUnconfirmedInternalMove()

        service().applyDuringRescan()

        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aRescanLeavesOutADeadParentAndAllItsChildrenWhenOneChildCannotBeRemoved() = runBlocking {
        // the dead withdrawal pays two coins: the stuck payment spends one, an unconfirmed move
        // inside the wallet (not removable) the other
        seedPaymentOfADeadWithdrawal()
        val moveTxid = requireNotNull(wireTxidBytesOrNull("d4".repeat(32)))
        val secondDeadCoin = deadParentTxid + byteArrayOf(1, 0, 0, 0)
        insertTx(moveTxid, direction = 2)
        insertTxo(secondDeadCoin, deadParentTxid, walletId, spentBy = moveTxid)

        service().applyDuringRescan()

        // removing the payment alone would leave the parent, kept by the move, with its first
        // coin unspent again: a phantom coin
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aFailurePartWayThroughAChainDeletesNothingAndKeepsItAllOwed() = runBlocking {
        seedPaymentOfADeadWithdrawal()
        config.addAll(listOf(owedParent, owed))
        // the child goes first and succeeds; the parent's delete then fails
        exec(
            "CREATE TRIGGER fail_parent BEFORE DELETE ON transactions " +
                "WHEN OLD.txid = x'${deadParentTxid.hex()}' BEGIN SELECT RAISE(ABORT, 'disk'); END"
        )

        applyOwed()

        assertEquals("the child is back with the parent", 1, txCount(stuckTxid))
        assertEquals(1, txCount(deadParentTxid))
        assertEquals("the dead coin is still spent by the child", 1 to false, txoState(deadCoin))
        assertEquals(setOf(owedParent, owed), config.getAllOrThrow().toSet())
    }

    @Test
    fun theBinderAndTheReservationsAreResetEvenWhenTheReloadIsCancelled() = runBlocking {
        coEvery { sdk.reloadWalletManager() } throws kotlinx.coroutines.CancellationException("stopped")

        try {
            service().applyDuringRescan()
            org.junit.Assert.fail("the cancellation must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // expected
        }

        coVerify(exactly = 1) { binder.resetForRuntimeReload() }
        coVerify(exactly = 1) { verifier.forgetEngineReservations() }
    }

    @Test
    fun aRemovalStartUpAppliesIsFinishedInTheSameCall() = runBlocking {
        config.add(owed)
        val service = service()
        // the SDK's start-up applies what is owed before the wallets load
        coEvery { sdk.ensureStarted() } coAnswers { config.markExcised(owed) }
        coEvery { verifier.discardRemovedByUser(any()) } returns true
        coEvery { binder.oweSpvRescanForReset() } returns true

        service.finishOwed()

        coVerify(exactly = 1) { verifier.discardRemovedByUser(Sha256Hash.wrap(stuckTxIdHex)) }
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

        // --- finishing -------------------------------------------------------------------------------

    @Test
    fun finishingSettlesThePaymentDropsTheRowArmsTheRescanAndForgetsTheRemoval() = runBlocking {
        config.add(owed.copy(excised = true))
        coEvery { verifier.discardRemovedByUser(Sha256Hash.wrap(stuckTxIdHex)) } returns true
        coEvery { binder.oweSpvRescanForReset() } returns true

        service().finishOwed()

        coVerify { displayCache.deleteByIds(listOf(stuckTxIdHex)) }
        coVerify { binder.oweSpvRescanForReset() }
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun finishingDuringARescanArmsNoExtraRescan() = runBlocking {
        config.add(owed.copy(excised = true))
        coEvery { verifier.discardRemovedByUser(any()) } returns true
        fullRescanOwed = true

        service().finishOwed()

        coVerify(exactly = 0) { binder.oweSpvRescanForReset() }
        coVerify { displayCache.deleteByIds(listOf(stuckTxIdHex)) }
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun finishingArmsItsOwnRescanWhenTheOwedFlagCannotBeRead() = runBlocking {
        config.add(owed.copy(excised = true))
        coEvery { verifier.discardRemovedByUser(any()) } returns true
        coEvery { binder.oweSpvRescanForReset() } returns true
        coEvery {
            dashPayConfig.getPreservingErrors(de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.SDK_RECOVERY_RESCAN_OWED)
        } throws java.io.IOException("unreadable")

        service().finishOwed()

        coVerify(exactly = 1) { binder.oweSpvRescanForReset() }
    }

    @Test
    fun aRemovalStaysOwedUntilEveryStepIsDone() = runBlocking {
        config.add(owed.copy(excised = true))
        val service = service()

        coEvery { verifier.discardRemovedByUser(any()) } returns false
        service.finishOwed()
        coVerify(exactly = 0) { displayCache.deleteByIds(any()) }
        assertEquals(1, config.getAllOrThrow().size)

        coEvery { verifier.discardRemovedByUser(any()) } returns true
        coEvery { binder.oweSpvRescanForReset() } returns false
        service.finishOwed()
        assertEquals("the rescan is not armed yet", 1, config.getAllOrThrow().size)

        coEvery { binder.oweSpvRescanForReset() } returns true
        service.finishOwed()
        assertEquals(emptyList<OwedUnconfirmedTxRemoval>(), config.getAllOrThrow())
    }

    @Test
    fun aRemovalWhoseRowsAreStillInTheStoreIsNotFinished() = runBlocking {
        config.add(owed)

        service().finishOwed()

        coVerify(exactly = 0) { verifier.discardRemovedByUser(any()) }
        assertEquals(listOf(owed), config.getAllOrThrow())
    }

    @Test
    fun anotherWalletsRemovalWaitsForItsWallet() = runBlocking {
        val foreign = owed.copy(walletIdHex = "22".repeat(32), excised = true)
        config.add(foreign)

        service().finishOwed()

        coVerify(exactly = 0) { verifier.discardRemovedByUser(any()) }
        assertEquals(listOf(foreign), config.getAllOrThrow())
    }
}
