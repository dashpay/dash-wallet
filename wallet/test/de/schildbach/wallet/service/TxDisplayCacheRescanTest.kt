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

package de.schildbach.wallet.service

import androidx.paging.PagingSource
import androidx.paging.PagingState
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.dao.TxGroupCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.CutoverState
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.transactions.coinjoin.CoinJoinTxWrapperFactory
import de.schildbach.wallet.transactions.toTxInfo
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionBag
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.WalletEx
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.transactions.TransactionWrapper
import org.dash.wallet.common.transactions.TxInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * MO-1054 end to end through [TxDisplayCacheService]: a user rescan clears the
 * caches twice — the service teardown ([TxDisplayCacheService.clearDatabaseForRescan])
 * and, on the next service start, the dashj `wallet.reset()` the missing-blockstore
 * branch performs on the held, empty dashj wallet (dashj fires the reset event
 * even then). Post-cutover both must keep the SDK-fed rows; pre-cutover both
 * still clear; a wallet wipe always clears.
 */
class TxDisplayCacheRescanTest {

    private val walletReset = MutableSharedFlow<Unit>(replay = 1)
    private val displayDao = mockk<TxDisplayCacheDao>(relaxed = true)
    private val groupDao = mockk<TxGroupCacheDao>(relaxed = true)
    private val cutoverUi = mockk<CutoverUiDataService>(relaxed = true)
    private val dashPayConfig = mockk<DashPayConfig>(relaxed = true)

    /** Set by a test that stubs its own cutover state before [serviceWithWallet]. */
    private var cutoverStateStubbed = false
    private var service: TxDisplayCacheService? = null
    private val noRefunds = mockk<GiftCardRefundReconciler> {
        every { observeRefunds() } returns emptyFlow()
        coEvery { titleRows(any(), any()) } returns false
        coEvery { titleRowsLocked(any(), any()) } returns false
    }

    /**
     * A real [TxDisplayCacheService] at [cutover] with every feed but the
     * dashj reset event ([walletReset]) empty, so only the rescan paths act.
     */
    private fun service(cutover: CutoverState): TxDisplayCacheService {
        coEvery { dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE) } returns cutover.name
        coEvery { displayDao.getAll() } returns emptyList()
        coEvery { displayDao.getCount() } returns 3_272
        val walletData = mockk<WalletData>(relaxed = true) {
            every { observeWallet() } returns flowOf(null)
            every { observeWalletReset() } returns walletReset
            every { wallet } returns null
        }
        val metadata = mockk<TransactionMetadataProvider>(relaxed = true) {
            every { observePresentableMetadata() } returns emptyFlow()
        }
        val identityRepo = mockk<IdentityRepository>(relaxed = true) {
            every { observeContacts(any(), any(), any()) } returns emptyFlow()
        }
        val blockchainState = mockk<BlockchainStateProvider>(relaxed = true) {
            every { observeState() } returns emptyFlow()
        }
        return TxDisplayCacheService(
            walletData = walletData,
            walletApplication = mockk<WalletApplication>(relaxed = true),
            txDisplayCacheDao = displayDao,
            txGroupCacheDao = groupDao,
            metadataProvider = metadata,
            platformRepo = mockk<PlatformRepo>(relaxed = true),
            identityRepo = identityRepo,
            blockchainStateProvider = blockchainState,
            displayCacheRefreshBus = DisplayCacheRefreshBus(),
            dashPayConfig = dashPayConfig,
            cutoverUiDataService = { cutoverUi },
            l1SyncStatusService = { mockk<L1SyncStatusService>(relaxed = true) },
            giftCardRefunds = noRefunds
        ).also { service = it }
    }

    private val createdPagingSources = CopyOnWriteArrayList<FakePagingSource>()
    private val wrapAllCoinJoinFactories = CopyOnWriteArrayList<CoinJoinTxWrapperFactory>()
    private var collectJob: Job? = null

    /**
     * A real [TxDisplayCacheService] with a nonempty display cache (no CoinJoin/CrowdNode
     * groups) and a live [walletFlow], for the direction-change/wallet-replacement
     * discriminator in the combine/flatMapLatest chain — [service] above always emits a
     * null wallet, so it never reaches those branches.
     */
    private fun serviceWithWallet(
        walletFlow: StateFlow<Wallet?>,
        rebuildWraps: Collection<TransactionWrapper> = emptyList(),
        firstCountReadThrows: Boolean = false,
        // Stubbed BEFORE the service exists for the same construction-race reason
        // as firstCountReadThrows above.
        groupReads: (suspend () -> List<TxGroupCacheEntry>)? = null,
        // Same pre-construction stubbing rule; getCount() is the only suspension
        // point the combine pipeline hits while _txDataSource is still Empty
        // (RoomLive is set before initializeFactoriesFromCache), so holding it
        // is how a test keeps the source Empty.
        countReads: (suspend () -> Int)? = null,
        // The dashj stream the incremental collector subscribes; null keeps the
        // relaxed-mock default (an immediately completing flow).
        txStream: Flow<Transaction>? = null
    ): TxDisplayCacheService {
        coEvery { displayDao.getAll() } returns emptyList()
        // Before the cutover unless the test says otherwise (stubbed after this call
        // would race construction): these tests exercise the dashj rebuild and
        // collector, which write display rows only then.
        if (!cutoverStateStubbed) {
            coEvery {
                dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE)
            } returns CutoverState.DUAL_RUNNING.name
        }
        if (firstCountReadThrows) {
            // Stubbed BEFORE the service exists: its combine pipeline starts at
            // construction, so restubbing afterwards would race the in-flight first
            // getCount() call (see the getActiveGroups comment further down).
            val firstReads = AtomicInteger(0)
            coEvery { displayDao.getCount() } coAnswers {
                if (firstReads.incrementAndGet() == 1) throw RuntimeException("injected Room failure") else 3_272
            }
        } else if (countReads != null) {
            coEvery { displayDao.getCount() } coAnswers { countReads() }
        } else {
            coEvery { displayDao.getCount() } returns 3_272
        }
        if (groupReads == null) {
            coEvery { groupDao.getActiveGroups(any()) } returns emptyList()
        } else {
            coEvery { groupDao.getActiveGroups(any()) } coAnswers { groupReads() }
        }
        every { displayDao.pagingSource(any()) } answers { FakePagingSource(firstArg()).also { createdPagingSources += it } }
        val walletData = mockk<WalletData>(relaxed = true) {
            every { observeWallet() } returns walletFlow
            every { observeWalletReset() } returns emptyFlow()
            every { wallet } answers { walletFlow.value }
            if (txStream != null) {
                every { observeTransactions(any(), *anyVararg()) } returns txStream
            }
            every { wrapAllTransactions(any()) } answers {
                // Record the CoinJoin factory each rebuild wraps with (the vararg may
                // surface expanded or as one array, so scan rather than index). The
                // CopyOnWriteArrayList is appended on the service's worker thread and
                // read on the test thread.
                wrapAllCoinJoinFactories += invocation.args
                    .flatMap { arg -> if (arg is Array<*>) arg.toList() else listOf(arg) }
                    .filterIsInstance<CoinJoinTxWrapperFactory>()
                rebuildWraps
            }
        }
        val metadata = mockk<TransactionMetadataProvider>(relaxed = true) {
            every { observePresentableMetadata() } returns emptyFlow()
        }
        val identityRepo = mockk<IdentityRepository>(relaxed = true) {
            every { observeContacts(any(), any(), any()) } returns emptyFlow()
        }
        val blockchainState = mockk<BlockchainStateProvider>(relaxed = true) {
            every { observeState() } returns emptyFlow()
        }
        return TxDisplayCacheService(
            walletData = walletData,
            walletApplication = mockk<WalletApplication>(relaxed = true),
            txDisplayCacheDao = displayDao,
            txGroupCacheDao = groupDao,
            metadataProvider = metadata,
            platformRepo = mockk<PlatformRepo>(relaxed = true),
            identityRepo = identityRepo,
            blockchainStateProvider = blockchainState,
            displayCacheRefreshBus = DisplayCacheRefreshBus(),
            dashPayConfig = dashPayConfig,
            cutoverUiDataService = { cutoverUi },
            l1SyncStatusService = { mockk<L1SyncStatusService>(relaxed = true) },
            giftCardRefunds = noRefunds
        ).also { service = it }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(10)
        }
    }

    /** A minimal single-tx wrapper over a real dashj [tx], shaped like the service's own. */
    private fun singleTxWrapper(tx: Transaction, params: NetworkParameters): TransactionWrapper {
        Context.getOrCreate(params) // toTxInfo reads tx confidence through dashj's ambient Context
        val txInfo = tx.toTxInfo(mockk<TransactionBag>(relaxed = true), params)
        return object : TransactionWrapper {
            override val id = tx.txId.toString()
            override val transactions = hashMapOf(txInfo.txId to txInfo)
            override val groupDate = txInfo.groupDate
            override fun tryInclude(tx: TxInfo) = tx.txId == txInfo.txId
            override fun getValue() = Dash(txInfo.netValueDuffs)
        }
    }

    private fun TxDisplayCacheService.coinJoinWrapperFactory(): CoinJoinTxWrapperFactory? {
        val field = TxDisplayCacheService::class.java.getDeclaredField("coinJoinWrapperFactory")
        field.isAccessible = true
        return field.get(this) as CoinJoinTxWrapperFactory?
    }

    /** The wallet and hydration flag carried by _txDataSource, or null while it is Empty. */
    private fun TxDisplayCacheService.roomLive(): Pair<Wallet, Boolean>? {
        val field = TxDisplayCacheService::class.java.getDeclaredField("_txDataSource")
        field.isAccessible = true
        val source = (field.get(this) as StateFlow<*>).value ?: return null
        if (!source.javaClass.simpleName.startsWith("RoomLive")) return null
        val wallet = source.javaClass.getDeclaredMethod("getWallet").invoke(source) as Wallet
        val hydrated = source.javaClass.getDeclaredMethod("getHydrated").invoke(source) as Boolean
        return wallet to hydrated
    }

    /**
     * A real (non-mock) PagingSource so Paging3's own invalidate()/refresh machinery runs.
     * Remembers the [filterFlag] it was queried with, so tests can assert a recreated
     * source actually carries the newly picked direction instead of only counting sources.
     */
    private class FakePagingSource(val filterFlag: Int) : PagingSource<Int, TxDisplayCacheEntry>() {
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TxDisplayCacheEntry> =
            LoadResult.Page(emptyList(), null, null)
        override fun getRefreshKey(state: PagingState<Int, TxDisplayCacheEntry>): Int? = null
    }

    @After
    fun tearDown() {
        collectJob?.cancel()
        service?.serviceScope?.cancel()
    }

    @Test
    fun postCutoverRescanKeepsTheRowsThroughTeardownAndTheRestartReset() = runBlocking {
        val cache = service(CutoverState.CUT_OVER)

        cache.clearDatabaseForRescan()   // service teardown
        walletReset.emit(Unit)           // next start: missing blockstore → wallet.reset()

        // Both clears asked for a reconcile walk in place of the wipe; the
        // second one runs on the service's own worker, so wait for it.
        verify(timeout = 5_000, exactly = 2) { cutoverUi.requestFullReconcile() }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(emptyList(), emptyList()) }
        coVerify(exactly = 0) { displayDao.deleteAll() }
        coVerify(exactly = 0) { displayDao.deleteAllL1() }
        coVerify(exactly = 0) { displayDao.clearAllWithMemberships() }
        coVerify(exactly = 0) { groupDao.deleteAll() }
    }

    @Test
    fun preCutoverRescanStillClearsOnBothPaths() = runBlocking {
        val cache = service(CutoverState.DUAL_RUNNING)

        cache.clearDatabaseForRescan()
        coVerify(exactly = 1) { displayDao.replaceAllWithMemberships(emptyList(), emptyList()) }

        walletReset.emit(Unit)
        // Both tables in one transaction on both paths.
        coVerify(timeout = 5_000, exactly = 2) { displayDao.replaceAllWithMemberships(emptyList(), emptyList()) }
        // A rescan clears the L1 rows only: the shielded-activity rows are not
        // dashj-derived and nothing dashj-side would write them back.
        coVerify(exactly = 0) { displayDao.clearAllWithMemberships() }
        verify(exactly = 0) { cutoverUi.requestFullReconcile() }
    }

    @Test
    fun postCutoverWalletWipeStillClears() = runBlocking {
        val cache = service(CutoverState.CUT_OVER)

        cache.clearDatabase()

        // The wipe clears every row, shielded ones included, with the memberships.
        coVerify(exactly = 1) { displayDao.clearAllWithMemberships() }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
    }

    /**
     * MO-1109 regression (a): a nonempty display cache with no active CoinJoin/CrowdNode
     * groups, then repeated direction changes. Each change must invalidate the live Pager
     * (so the new filter actually re-queries) without re-running initializeFactoriesFromCache
     * — that only happens once, on the initial RoomLive transition.
     */
    @Test
    fun directionChangesInvalidateTheActivePagerWithoutReinitializingFactories() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val cache = serviceWithWallet(MutableStateFlow(wallet))

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        assertEquals(0, createdPagingSources[0].filterFlag) // initial query is unfiltered (ALL)

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, createdPagingSources[1].filterFlag)

        cache.setFilter(TxDisplayCacheEntry.FLAG_RECEIVED)
        awaitTrue { createdPagingSources[1].invalid }
        awaitTrue { createdPagingSources.size >= 3 }
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, createdPagingSources[2].filterFlag)

        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
    }

    /**
     * MO-1109 regression (e): a wallet reset (observeWalletReset) rebinds coinJoinWrapperFactory
     * to the same wallet and leaves _txDataSource at RoomLive, but it also clears the display
     * cache. A direction change afterwards, with the cache still empty, must rebuild the wrapped
     * list from the wallet rather than only flip the filter flag on an empty cache — the fast
     * path in the service's combine collector requires both the same-wallet identity AND a
     * nonzero row count.
     * serviceWithWallet() has no reset flow to drive, so the emptied cache is simulated by
     * restubbing getCount() to 0 for the emission the direction change triggers.
     */
    @Test
    fun directionChangeWithEmptyCacheAfterResetRebuildsInsteadOfFlippingFlag() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        // One real transaction for the rebuild to find, so the test proves what the
        // rebuild WRITES (the wallet's tx rendered into a display row), not merely
        // that replaceAll ran.
        val params = TestNet3Params.get()
        val tx = Transaction(params).apply {
            addOutput(Coin.parseCoin("0.5"), Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"))
        }
        // CopyOnWriteArrayList: the capture appends on the service's worker thread and the
        // assertions read on the test thread.
        val replacedRows = CopyOnWriteArrayList<List<TxDisplayCacheEntry>>()
        coEvery { displayDao.replaceAllWithMemberships(capture(replacedRows), any()) } just Runs
        val cache = serviceWithWallet(MutableStateFlow(wallet), rebuildWraps = listOf(singleTxWrapper(tx, params)))

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        assertSame(wallet, cache.coinJoinWrapperFactory()?.wallet)

        coEvery { displayDao.getCount() } returns 0
        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)

        coVerify(timeout = 5_000) { displayDao.replaceAllWithMemberships(any(), any()) }
        // coVerify returns once the call is RECORDED, which does not order with the
        // capture-append on the worker thread — await the captured rows before reading them.
        awaitTrue { replacedRows.isNotEmpty() }
        assertEquals(1, replacedRows.last().size)
        assertEquals(tx.txId.toString(), replacedRows.last().first().rowId)
        // The rebuild is bound to the current wallet: both the factory it wrapped
        // with and the one it republished hold it (the wrapAllTransactions stub itself
        // ignores its wallet argument, so this is what pins it).
        assertSame(wallet, wrapAllCoinJoinFactories.last().wallet)
        assertSame(wallet, cache.coinJoinWrapperFactory()?.wallet)
        // Still 1: the reset re-hydrates by walking the wallet (rebuildWrappedList), not by
        // re-reading the (now-cleared) CoinJoin/CrowdNode group cache.
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
    }

    /**
     * MO-1109 regression (f): the row-count read runs on every filter emission, so a one-off
     * Room failure there must not complete the combine subscription through its catch{} — the
     * same-wallet pick treats the unreadable count as UNKNOWN and still takes the flag-only
     * fast path (no rebuild on a cache that may well have rows), and the NEXT pick working
     * proves the collector survived the throw.
     */
    @Test
    fun countReadFailureOnDirectionChangeStillInvalidatesAndKeepsTheCollectorAlive() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val cache = serviceWithWallet(MutableStateFlow(wallet))

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        assertSame(wallet, cache.coinJoinWrapperFactory()?.wallet)

        // Restubbed only after the initial emission has provably finished (same quiescence
        // point the empty-cache test uses), so it cannot race an in-flight getCount() call.
        val countReads = AtomicInteger(0)
        coEvery { displayDao.getCount() } coAnswers {
            if (countReads.incrementAndGet() == 1) throw RuntimeException("injected Room failure") else 3_272
        }

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT) // the count read throws → UNKNOWN → fast path
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, createdPagingSources[1].filterFlag)

        cache.setFilter(TxDisplayCacheEntry.FLAG_RECEIVED) // only a live collector can see this pick
        awaitTrue { createdPagingSources[1].invalid }
        awaitTrue { createdPagingSources.size >= 3 }
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, createdPagingSources[2].filterFlag)

        // Neither pick re-hydrated or rebuilt: the unreadable count stayed on the fast path.
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
    }

    /**
     * MO-1109 regression (g): the count read fails on the FIRST emission, before any
     * pipeline is RoomLive — e.g. a transient Room failure at startup. The held dashj
     * wallet can be empty post-cutover while the SDK-owned cache holds the real history,
     * so an unknown count must take the non-destructive warm-cache path (read-only
     * initializeFactoriesFromCache, then RoomLive), NEVER the rebuildWrappedList fallback
     * whose replaceAll would wipe the cache from dashj — the exact destructive rebuild
     * forceRebuildTransactionCache refuses. Only a KNOWN zero count may rebuild.
     */
    @Test
    fun countReadFailureOnFirstEmissionTakesTheWarmPathAndNeverRebuilds() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val cache = serviceWithWallet(MutableStateFlow(wallet), firstCountReadThrows = true)

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }

        // The warm-cache branch finished: factories hydrated from the cache tables,
        // the factory published for THIS wallet, and RoomLive set (only a RoomLive
        // pipeline builds a Room PagingSource).
        awaitTrue { createdPagingSources.isNotEmpty() }
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === wallet }
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        // Asserted only after awaiting the warm-branch effects above, so a rebuild
        // in flight could not slip in after the check.
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }

        // A later direction change still works: the second count read succeeds and the
        // now-RoomLive fast path invalidates the Pager.
        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, createdPagingSources[1].filterFlag)
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
    }

    /**
     * MO-1109 regression (i): the warm-cache branch must publish the live pipeline
     * (RoomLive, Pager invalidation, transactionsLoaded) BEFORE hydrating the group
     * factories, and a getActiveGroups failure must neither take the live list down nor
     * end the filter subscription — the hydration only enriches CoinJoin/CrowdNode rows
     * over a perfectly good cache. The retry lives in the wallet-identity term of the
     * same-wallet fast-path check: the factory is published only after hydration
     * finishes, so a direction change cancelling an in-flight hydration — or following
     * a THROWN read, which likewise leaves the factory unpublished — re-enters the warm
     * path (getActiveGroups runs again) instead of taking the flag-only fast path. The
     * warm re-entry is staged here via a cancelled first hydration, the throw lands on
     * the retry's read, and a third pick proves the subscription survived the throw.
     */
    @Test
    fun groupReadFailureOnTheWarmPathStillStartsTheLiveList() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val groupReadCalls = AtomicInteger(0)
        val firstHydrationCancelled = CompletableDeferred<Unit>()
        val cache = serviceWithWallet(
            MutableStateFlow(wallet),
            groupReads = {
                when (groupReadCalls.incrementAndGet()) {
                    1 -> try {
                        awaitCancellation()
                    } finally {
                        firstHydrationCancelled.complete(Unit)
                    }
                    2 -> throw RuntimeException("injected Room failure")
                    else -> emptyList()
                }
            }
        )

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }

        // The live pipeline is already up while the first hydration is still suspended
        // on its getActiveGroups call: loaded flipped, a Room paging source built, and
        // the factory NOT yet published for this wallet.
        awaitTrue { groupReadCalls.get() == 1 }
        awaitTrue { cache.transactionsLoaded.value }
        awaitTrue { createdPagingSources.isNotEmpty() }
        assertNull(cache.coinJoinWrapperFactory())

        // The pick cancels the suspended hydration; the unpublished factory fails the
        // same-wallet fast-path check, so it re-enters the warm path (a second
        // getActiveGroups read) instead of flipping the flag only — and that read throws.
        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        withTimeout(5_000) { firstHydrationCancelled.await() }
        coVerify(timeout = 5_000, exactly = 2) { groupDao.getActiveGroups(any()) }

        // The live list survived the failed read: still loaded, the Pager re-queried
        // with the picked flag, and nothing rebuilt.
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
        assertEquals(TxDisplayCacheEntry.FLAG_SENT, createdPagingSources[1].filterFlag)
        assertTrue(cache.transactionsLoaded.value)
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }

        // So did the filter subscription: a later pick (RECEIVED — _currentFilter is a
        // StateFlow, so re-picking SENT would not re-emit) still reaches the Pager, and
        // the factory the throw left unpublished routes it through the warm path again
        // (a third getActiveGroups read, which succeeds and publishes the factory).
        cache.setFilter(TxDisplayCacheEntry.FLAG_RECEIVED)
        awaitTrue { createdPagingSources[1].invalid }
        awaitTrue { createdPagingSources.size >= 3 }
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, createdPagingSources[2].filterFlag)
        coVerify(timeout = 5_000, exactly = 3) { groupDao.getActiveGroups(any()) }
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === wallet }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
    }

    /**
     * After the cutover an empty cache is never filled from the held dashj wallet,
     * which holds every bridged SDK send: the rebuild still publishes the live list,
     * writes no rows and asks the SDK to reconcile.
     */
    @Test
    fun emptyCacheAfterTheCutoverIsLeftToTheSdkReconcile() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        cutoverStateStubbed = true
        coEvery { dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE) } returns CutoverState.CUT_OVER.name
        // The SDK's first full sync has finished: seeding from dashj is over.
        coEvery {
            dashPayConfig.getPreservingErrors(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED)
        } returns true
        val cache = serviceWithWallet(MutableStateFlow(wallet), countReads = { 0 })
        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }

        awaitTrue { cache.transactionsLoaded.value }
        verify(timeout = 5_000) { cutoverUi.requestFullReconcile() }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
        coVerify(exactly = 0) { displayDao.seedMissing(any(), any()) }
        // No membership without its row: the group cache is not written either.
        coVerify(exactly = 0) { groupDao.replaceAll(any()) }
        coVerify(exactly = 0) { groupDao.insertAll(any()) }
    }

    /**
     * The pre-cutover legacy category re-flag walks the same transactions the cache was
     * built from, dead (double-spent / conflicted) ones included: Home keeps those as error
     * rows, and a dead coinbase row still takes Rewards only.
     */
    @Test
    fun legacyReflagIncludesDeadTransactions() = runBlocking {
        val deadId = "cd".repeat(32)
        val deadCoinbase = mockk<Transaction>(relaxed = true) {
            every { txId } returns org.bitcoinj.core.Sha256Hash.wrap(deadId)
            every { isCoinBase } returns true
        }
        val wallet = mockk<WalletEx>(relaxed = true) {
            every { getTransactions(true) } returns setOf(deadCoinbase)
            every { getTransactions(false) } returns emptySet()
        }
        val errorRow = TxDisplayCacheEntry(
            rowId = deadId, title = "Mining Reward", valueSatoshis = 1L,
            iconType = TxDisplayCacheEntry.ICON_ERROR, iconBgType = TxDisplayCacheEntry.BG_ERROR,
            statusText = "", comment = "", transactionAmount = 1, time = 1L, hasErrors = true,
            service = null, exchangeRateFiatCode = null, exchangeRateFiatValue = null,
            contactUsername = null, contactDisplayName = null, contactAvatarUrl = null, contactUserId = null,
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED
        )
        coEvery { displayDao.getEntriesByIds(listOf(deadId)) } returns listOf(errorRow)
        coEvery { displayDao.updateFilterFlagsIfUnchanged(any(), any(), any()) } returns 1
        serviceWithWallet(MutableStateFlow(wallet)) // pre-cutover (DUAL_RUNNING)

        coVerify(timeout = 5_000) {
            displayDao.updateFilterFlagsIfUnchanged(
                deadId, TxDisplayCacheEntry.FLAG_RECEIVED, TxDisplayCacheEntry.FLAG_REWARDS
            )
        }
    }

    /**
     * A wallet whose display cache holds no L1 row (a shielded-only history after the
     * cutover; [TxDisplayCacheDao.getCount] counts L1 rows only, by design) takes the
     * KNOWN-zero rebuild on every filter change, and that rebuild writes nothing in mode
     * NONE, so Room never invalidates the Pager. Each filter change must still reach the
     * live Pager: its source is invalidated and re-created with the new mask. Device
     * repro: one shielded row (Shielded received) kept showing under "Sent" only.
     */
    @Test
    fun filterChangeWithNoL1RowsReachesTheLivePager() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        cutoverStateStubbed = true
        coEvery { dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE) } returns CutoverState.CUT_OVER.name
        coEvery {
            dashPayConfig.getPreservingErrors(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED)
        } returns true
        val cache = serviceWithWallet(MutableStateFlow(wallet), countReads = { 0 })
        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        val first = createdPagingSources.last()
        assertEquals(0, first.filterFlag)

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        awaitTrue { first.invalid }
        awaitTrue { createdPagingSources.last().filterFlag == TxDisplayCacheEntry.FLAG_SENT }
        val sent = createdPagingSources.last()

        cache.setFilter(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED)
        awaitTrue { sent.invalid }
        awaitTrue { createdPagingSources.last().filterFlag == TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED }
        // Still never filled from dashj after the cutover.
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
        coVerify(exactly = 0) { displayDao.seedMissing(any(), any()) }
    }

    /**
     * The upgrade launch: the cutover is committed, the history table is new and
     * empty and the SDK has not finished its first sync. dashj fills the history
     * once, adding rows and memberships without replacing any.
     */
    @Test
    fun emptyCacheOnTheUpgradeLaunchIsSeededFromDashjWithoutReplacing() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        cutoverStateStubbed = true
        coEvery { dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE) } returns CutoverState.CUT_OVER.name
        coEvery {
            dashPayConfig.getPreservingErrors(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED)
        } returns null
        val cache = serviceWithWallet(MutableStateFlow(wallet), countReads = { 0 })
        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }

        awaitTrue { cache.transactionsLoaded.value }
        // Rows and memberships in one transaction, through one DAO call.
        coVerify(timeout = 5_000) { displayDao.seedMissing(any(), any()) }
        coVerify(timeout = 5_000) { noRefunds.titleRowsLocked(any(), any()) }
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
        coVerify(exactly = 0) { groupDao.replaceAll(any()) }
        coVerify(exactly = 0) { groupDao.insertAll(any()) }
    }

    /**
     * After the cutover a transaction dashj reports (an SDK send bridged into the held
     * wallet) still updates the in-memory wrapper list, for the row click-through,
     * but writes no display row and no group membership: the SDK store owns those, and dashj's
     * valuation of a payment whose input it never saw is its change, received
     * (dashpay/dash-wallet#1745).
     */
    @Test
    fun dashjCollectorWritesNoDisplayRowAfterTheCutover() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val params = TestNet3Params.get()
        Context.getOrCreate(params)
        val txStream = MutableSharedFlow<Transaction>()
        cutoverStateStubbed = true
        coEvery {
            dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE)
        } returns CutoverState.CUT_OVER.name
        val cache = serviceWithWallet(
            MutableStateFlow(wallet),
            groupReads = { emptyList() },
            txStream = txStream
        )
        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        // The shared flow drops an emission with no registered subscriber.
        withTimeout(5_000) { txStream.subscriptionCount.first { it > 0 } }

        fun payment(amount: String) = Transaction(params).apply {
            addOutput(Coin.parseCoin(amount), Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"))
        }
        val first = payment("0.5")
        txStream.emit(first)
        // The wrapper list still follows dashj, for the row click-through.
        awaitTrue { cache.getTransactionWrapper(first.txId.toString()) != null }

        // A second transaction, emitted once the first batch is under way, is a later
        // batch. The collector handles batches one after another, so when the second
        // one's wrapper is visible the first batch has finished, writes included.
        val second = payment("0.25")
        txStream.emit(second)
        awaitTrue { cache.getTransactionWrapper(second.txId.toString()) != null }

        // Neither the display row nor its group membership was written: a membership
        // without its row would hide the transaction from the SDK pass.
        coVerify(exactly = 0) { displayDao.insertAll(any()) }
        coVerify(exactly = 0) { groupDao.insertAll(any()) }
    }

    /**
     * MO-1109 regression (j): a CAUGHT warm-path hydration failure must skip that
     * emission's incremental dashj collector (observeTransactions), not only keep the
     * subscription alive — the hydrated factories are the only thing that keeps
     * CoinJoin/CrowdNode rows grouped, and a row the collector persists ungrouped is
     * never regrouped by the retry. So the failed emission must not subscribe the
     * transaction stream at all, and the next pick, whose hydration succeeds, must
     * subscribe it and run its rows through the hydrated factories into the cache.
     */
    @Test
    fun hydrationFailureSkipsTheIncrementalCollectorUntilARetryHydrates() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val params = TestNet3Params.get()
        // The collector's toTxInfo runs on the service's worker thread, which fixes
        // itself up from the last-constructed dashj Context — create it here.
        Context.getOrCreate(params)
        val streamStarts = AtomicInteger(0)
        val txStream = MutableSharedFlow<Transaction>()
        // CopyOnWriteArrayList: appended on the service's worker thread, read here.
        val insertedRows = CopyOnWriteArrayList<List<TxDisplayCacheEntry>>()
        // Stubbed BEFORE the service exists for the same construction-race reason as
        // the group/count reads above.
        coEvery { displayDao.insertAll(capture(insertedRows)) } just Runs
        val groupReadCalls = AtomicInteger(0)
        val cache = serviceWithWallet(
            MutableStateFlow(wallet),
            groupReads = {
                if (groupReadCalls.incrementAndGet() == 1) {
                    throw RuntimeException("injected Room failure")
                } else {
                    emptyList()
                }
            },
            txStream = txStream.onStart { streamStarts.incrementAndGet() }
        )

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }

        // The first emission's hydration throws (and is caught): the live list is up,
        // but the factories stay unpublished and the dashj stream unsubscribed.
        coVerify(timeout = 5_000, exactly = 1) { groupDao.getActiveGroups(any()) }
        awaitTrue { cache.transactionsLoaded.value }
        awaitTrue { createdPagingSources.isNotEmpty() }
        assertNull(cache.coinJoinWrapperFactory())
        assertEquals(0, streamStarts.get())
        // A tx arriving in this window must have no effect: with no hydrated factories
        // it could only be persisted as an ungrouped standalone row. With no subscriber
        // the shared flow drops it; on a subscribed stream it would reach insertAll.
        txStream.emit(
            Transaction(params).apply {
                addOutput(Coin.parseCoin("0.33"), Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"))
            }
        )

        // The next pick re-enters the warm path (the factory the failure left
        // unpublished fails the same-wallet check); its hydration succeeds, publishes
        // the factories, and only then is the stream subscribed — exactly once.
        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        coVerify(timeout = 5_000, exactly = 2) { groupDao.getActiveGroups(any()) }
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === wallet }
        awaitTrue { streamStarts.get() >= 1 }
        assertEquals(1, streamStarts.get())

        // A tx on the now-subscribed stream goes through the hydrated factories and
        // reaches the display cache...
        val tx = Transaction(params).apply {
            addOutput(Coin.parseCoin("0.5"), Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"))
        }
        txStream.emit(tx)
        awaitTrue { insertedRows.isNotEmpty() }
        assertEquals(tx.txId.toString(), insertedRows.last().first().rowId)
        // ...where dashj rendered it without its refund title, which is put back
        coVerify(timeout = 5_000) { noRefunds.titleRowsLocked(any(), any()) }
        // ...and nothing was ever persisted from the failed emission's window.
        assertTrue(insertedRows.flatten().all { it.rowId == tx.txId.toString() })
        coVerify(exactly = 0) { displayDao.replaceAllWithMemberships(any(), any()) }
    }

    /**
     * MO-1109 regression (c): a wallet replacement whose hydration
     * (initializeFactoriesFromCache's getActiveGroups) is still suspended when a direction
     * change cancels it via flatMapLatest. coinJoinWrapperFactory must stay bound to the old
     * wallet until hydration actually finishes, so the next emission's identity check
     * correctly treats the new wallet as not-yet-hydrated and retries, instead of taking the
     * fast path on a factory that was published before its hydration completed.
     */
    @Test
    fun walletChangeCancelledMidHydrationRetriesInsteadOfSkippingIt() = runBlocking {
        val walletA = mockk<WalletEx>(relaxed = true)
        val walletB = mockk<WalletEx>(relaxed = true)
        val walletFlow = MutableStateFlow<Wallet?>(walletA)
        val hydrationBlocked = CompletableDeferred<Unit>()
        var firstBHydrationStarted = false
        val bHydrationAttempts = AtomicInteger(0)
        val cache = serviceWithWallet(walletFlow)

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { cache.coinJoinWrapperFactory() != null }
        assertSame(walletA, cache.coinJoinWrapperFactory()?.wallet)

        // Registered only AFTER wallet A's hydration has provably finished (the factory is
        // published): the service's combine pipeline starts at construction, so re-stubbing
        // this mock earlier raced wallet A's in-flight getActiveGroups call — MockK is not
        // safe against stubbing concurrent with an invocation on the same mock, and the
        // loser's exception killed the pipeline through its catch{}, leaving the factory
        // unpublished (flaked on the build host). The stub itself is keyed on wallet
        // identity, so it is a no-op for wallet A either way — only wallet B's *first*
        // hydration attempt ever suspends.
        coEvery { groupDao.getActiveGroups(any()) } coAnswers {
            if (walletFlow.value === walletB) {
                bHydrationAttempts.incrementAndGet()
                if (!firstBHydrationStarted) {
                    firstBHydrationStarted = true
                    hydrationBlocked.await()
                }
            }
            emptyList()
        }

        walletFlow.value = walletB
        awaitTrue { bHydrationAttempts.get() == 1 } // hydration for B is now suspended on hydrationBlocked

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT) // cancels the suspended hydration via flatMapLatest
        awaitTrue { bHydrationAttempts.get() == 2 } // must retry, not skip, hydration

        hydrationBlocked.complete(Unit)
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === walletB }
        assertSame(walletB, cache.coinJoinWrapperFactory()?.wallet)
    }

    /**
     * DW-1667: RoomLive carries the wallet its pipeline runs for. A replacement wallet is
     * published immediately but un-hydrated; it is marked hydrated only once its hydration
     * finishes, and a direction change cancelling a suspended hydration keeps it un-hydrated
     * so the retry runs.
     */
    @Test
    fun roomLiveCarriesTheWalletAndIsHydratedOnlyAfterItsHydration() = runBlocking {
        val walletA = mockk<WalletEx>(relaxed = true)
        val walletB = mockk<WalletEx>(relaxed = true)
        val walletFlow = MutableStateFlow<Wallet?>(walletA)
        val hydrationBlocked = CompletableDeferred<Unit>()
        val bHydrationAttempts = AtomicInteger(0)
        val cache = serviceWithWallet(walletFlow)

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { cache.roomLive() == walletA to true }

        coEvery { groupDao.getActiveGroups(any()) } coAnswers {
            if (walletFlow.value === walletB && bHydrationAttempts.incrementAndGet() == 1) {
                hydrationBlocked.await()
            }
            emptyList()
        }

        walletFlow.value = walletB
        awaitTrue { bHydrationAttempts.get() == 1 }
        assertEquals(walletB to false, cache.roomLive())

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT)
        awaitTrue { bHydrationAttempts.get() == 2 }
        awaitTrue { cache.roomLive() == walletB to true }

        // Same wallet, hydrated: a further direction change takes the flag-only fast path.
        cache.setFilter(TxDisplayCacheEntry.FLAG_RECEIVED)
        delay(200)
        assertEquals(2, bHydrationAttempts.get())
        assertEquals(walletB to true, cache.roomLive())
        hydrationBlocked.complete(Unit)
        Unit
    }

    /**
     * DW-1667: the final hydrated flip is conditional. If a rebuild set Empty while the warm
     * hydration was suspended, finishing the hydration must not resurrect a RoomLive.
     */
    @Test
    fun hydrationFinishingDoesNotOverwriteAnEmptySetMeanwhile() = runBlocking {
        val walletA = mockk<WalletEx>(relaxed = true)
        val walletB = mockk<WalletEx>(relaxed = true)
        val walletFlow = MutableStateFlow<Wallet?>(walletA)
        val hydrationBlocked = CompletableDeferred<Unit>()
        val cache = serviceWithWallet(walletFlow)

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { cache.roomLive() == walletA to true }

        coEvery { groupDao.getActiveGroups(any()) } coAnswers {
            if (walletFlow.value === walletB) hydrationBlocked.await()
            emptyList()
        }
        walletFlow.value = walletB
        awaitTrue { cache.roomLive() == walletB to false }

        val field = TxDisplayCacheService::class.java.getDeclaredField("_txDataSource")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(cache) as MutableStateFlow<Any>
        val empty = Class.forName("${TxDisplayCacheService::class.java.name}\$TxDataSource\$Empty")
            .getDeclaredField("INSTANCE").get(null)
        flow.value = empty

        hydrationBlocked.complete(Unit)
        delay(300)
        assertEquals(null, cache.roomLive())
        Unit
    }

    /**
     * MO-1109 regression (i): a cold start over a warm cache whose hydration
     * (initializeFactoriesFromCache's getActiveGroups) is still suspended when an on-demand
     * group load (a row tap, or the metadata observer) runs. loadWrapperOnDemand builds lazy
     * factories for its own call, and they must stay local: a published lazy factory is
     * bound to the current wallet without having hydrated it, so once a direction change
     * cancels the suspended hydration, the next emission would take the same-wallet fast
     * path and never hydrate — today's active CoinJoin/CrowdNode groups would stay unloaded
     * for the whole session.
     */
    @Test
    fun onDemandLoadDuringCancelledColdStartHydrationNeverSatisfiesTheFastPath() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val hydrationGate = CompletableDeferred<Unit>()
        val hydrationAttempts = AtomicInteger(0)
        // Registered BEFORE the service exists, like the other pre-construction stubs. The
        // entry's txId is not valid hex, so the on-demand load exercises the lazy-factory
        // branch and returns null without needing a real dashj transaction.
        coEvery { groupDao.getGroupEntries("coinjoin_2026-11-02") } returns listOf(
            TxGroupCacheEntry("coinjoin_2026-11-02", "not-a-txid", TxGroupCacheEntry.TYPE_COINJOIN, "2026-11-02", 0)
        )
        val cache = serviceWithWallet(
            MutableStateFlow(wallet),
            groupReads = {
                // The cold-start hydration suspends until it is cancelled; the retry returns.
                if (hydrationAttempts.incrementAndGet() == 1) hydrationGate.await()
                emptyList()
            }
        )

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { hydrationAttempts.get() == 1 } // the cold-start hydration is now suspended

        // An on-demand group load inside the hydration window builds lazy factories…
        cache.loadGroupWrapper("coinjoin_2026-11-02")
        // …but must not publish them: a published factory is the fast-path check's proof
        // that this wallet's hydration finished.
        assertNull(cache.coinJoinWrapperFactory())

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT) // cancels the suspended hydration via flatMapLatest
        awaitTrue { hydrationAttempts.get() == 2 } // warm re-entry (retried hydration), not the fast path

        // The retry's read returned, so the factory that gets published is the hydrated one.
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === wallet }
    }

    /**
     * MO-1109 regression (h): a same-wallet rebuild (KNOWN zero count, as after a wallet
     * reset) whose replaceAll has already committed when a second direction change cancels
     * it via flatMapLatest. The factories that wrapped the rebuilt history must already be
     * published at that point — wrapAllTransactions does not suspend, so rebuildWrappedList
     * publishes them before its first suspension — because the next emission sees the
     * committed rows and takes the same-wallet fast path, which never re-hydrates. With a
     * post-commit publish the service kept whatever factories were installed before the
     * rebuild (e.g. the empty same-wallet ones a wallet reset installs) over the rebuilt rows.
     */
    @Test
    fun rebuildCancelledAfterReplaceAllCommitsStillPublishesItsFactories() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val cache = serviceWithWallet(MutableStateFlow(wallet))

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === wallet }
        val factoryBeforeRebuild = cache.coinJoinWrapperFactory()

        // Both restubbed only after the initial emission has provably finished (factory
        // published, source created), so neither races an in-flight call on its mock.
        val countReads = AtomicInteger(0)
        coEvery { displayDao.getCount() } coAnswers {
            // One KNOWN zero (the reset-emptied cache) routes the next pick into
            // rebuildWrappedList; after its replaceAll commits, the rows are back.
            if (countReads.incrementAndGet() == 1) 0 else 3_272
        }
        val replaceAllEntered = CompletableDeferred<Unit>()
        val replaceAllCancelled = CompletableDeferred<Unit>()
        val letReplaceAllReturn = CompletableDeferred<Unit>()
        coEvery { displayDao.replaceAllWithMemberships(any(), any()) } coAnswers {
            replaceAllEntered.complete(Unit)
            // A suspend @Transaction DAO method is rolled back when a cancellation
            // lands inside its body (the count then stays a KNOWN zero, so the next
            // emission simply rebuilds again). This test models the other interleaving:
            // the transaction has already committed when the flatMapLatest cancellation
            // surfaces, as replaceAll resumes its (by then cancelled) caller. Suspend
            // until that cancellation arrives, then hold the "commit" open until the
            // test releases it; the CancellationException propagates as the stub
            // returns, like Room's own prompt cancellation after a commit.
            try {
                awaitCancellation()
            } finally {
                replaceAllCancelled.complete(Unit)
                withContext(NonCancellable) { letReplaceAllReturn.await() }
            }
        }

        cache.setFilter(TxDisplayCacheEntry.FLAG_SENT) // KNOWN zero → rebuildWrappedList
        withTimeout(5_000) { replaceAllEntered.await() }
        cache.setFilter(TxDisplayCacheEntry.FLAG_RECEIVED) // cancels the in-flight rebuild
        withTimeout(5_000) { replaceAllCancelled.await() } // cancel delivered mid-commit
        letReplaceAllReturn.complete(Unit)

        // The cancelled rebuild still published the exact factory that wrapped its rows.
        awaitTrue { cache.coinJoinWrapperFactory() !== factoryBeforeRebuild }
        assertEquals(1, wrapAllCoinJoinFactories.size)
        assertSame(wrapAllCoinJoinFactories[0], cache.coinJoinWrapperFactory())

        // The queued RECEIVED pick sees the committed rows and takes the same-wallet fast
        // path over them: Pager re-queried with the new flag, no re-hydration, no rebuild.
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
        assertEquals(TxDisplayCacheEntry.FLAG_RECEIVED, createdPagingSources[1].filterFlag)
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        coVerify(exactly = 1) { displayDao.replaceAllWithMemberships(any(), any()) }
        assertEquals(1, wrapAllCoinJoinFactories.size)
    }

    /**
     * MO-1109 regression (b): a warm display cache, then the observed wallet is replaced
     * (e.g. a restore over an existing one) while still warm. Initialization must re-run for
     * the new wallet, and the Pager built for the old one must be invalidated — reassigning
     * the RoomLive singleton emits nothing on its own, which was the bug this fixes.
     */
    @Test
    fun warmCacheWalletReplacementReinitializesAndInvalidatesThePager() = runBlocking {
        val walletA = mockk<WalletEx>(relaxed = true)
        val walletB = mockk<WalletEx>(relaxed = true)
        val walletFlow = MutableStateFlow<Wallet?>(walletA)
        val cache = serviceWithWallet(walletFlow)

        collectJob = CoroutineScope(Dispatchers.IO).launch { cache.transactions.collect {} }
        awaitTrue { createdPagingSources.isNotEmpty() }
        coVerify(exactly = 1) { groupDao.getActiveGroups(any()) }
        assertSame(walletA, cache.coinJoinWrapperFactory()?.wallet)

        walletFlow.value = walletB

        coVerify(timeout = 5_000, exactly = 2) { groupDao.getActiveGroups(any()) }
        awaitTrue { cache.coinJoinWrapperFactory()?.wallet === walletB }
        assertSame(walletB, cache.coinJoinWrapperFactory()?.wallet)
        awaitTrue { createdPagingSources[0].invalid }
        awaitTrue { createdPagingSources.size >= 2 }
    }

    /**
     * While the data source is still Empty the service must emit NOTHING. A synthetic
     * PagingData.empty() placeholder presents an empty list whose NotLoading refresh the
     * Fragment's cache→live swap gate cannot tell from a settled Room answer: with the
     * placeholder's load states dispatched after the worker had already flipped RoomLive
     * and transactionsLoaded, the gate detached the still-populated cache adapter over an
     * empty live list — and a failing first Room refresh left nothing to re-attach. The
     * first emission must therefore be the first Room generation. The source is held at
     * Empty by suspending the combine pipeline's getCount() read, its only suspension
     * point before RoomLive is set (factory hydration runs after that flip).
     */
    @Test
    fun nothingIsEmittedWhileTheSourceIsEmptyAndTheFirstEmissionIsARoomGeneration() = runBlocking {
        val wallet = mockk<WalletEx>(relaxed = true)
        val countReadEntered = CompletableDeferred<Unit>()
        val countReadGate = CompletableDeferred<Unit>()
        val cache = serviceWithWallet(
            MutableStateFlow(wallet),
            countReads = {
                countReadEntered.complete(Unit)
                countReadGate.await()
                3_272
            }
        )

        // The pipeline is provably suspended before it could leave Empty…
        withTimeout(5_000) { countReadEntered.await() }
        // …and while Empty, nothing is emitted and no paging source is built.
        assertNull(withTimeoutOrNull(1_000) { cache.transactions.first() })
        assertTrue(createdPagingSources.isEmpty())

        // Released, the warm path runs: the first emission is the first Room
        // generation, from exactly one paging source carrying the initial (ALL) flag.
        countReadGate.complete(Unit)
        assertNotNull(withTimeoutOrNull(5_000) { cache.transactions.first() })
        awaitTrue { createdPagingSources.size == 1 }
        assertEquals(0, createdPagingSources[0].filterFlag)
    }
}
