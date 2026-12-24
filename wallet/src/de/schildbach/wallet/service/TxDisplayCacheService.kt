/*
 * Copyright 2024 Dash Core Group.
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

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.dao.TxGroupCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.CutoverState
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.dashjEngineMayStart
import de.schildbach.wallet.transactions.TxDirectionFilter
import de.schildbach.wallet.transactions.TxDirection
import de.schildbach.wallet.transactions.TxFilterGates
import de.schildbach.wallet.transactions.coinjoin.CoinJoinMixingTxSet
import de.schildbach.wallet.transactions.coinjoin.CoinJoinTxWrapperFactory
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.main.HistoryRowView
import de.schildbach.wallet.ui.main.historyGroupHeaderOf
import de.schildbach.wallet.ui.transactions.TransactionRowView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.wallet.WalletEx
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet_test.R
import org.dash.wallet.common.data.PresentableTxMetadata
import org.dash.wallet.common.data.entity.SwapOrder
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.ui.components.merchantNameBitmap
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.TransactionMetadataProvider
import de.schildbach.wallet.transactions.TransactionUtils.isEntirelySelf
import de.schildbach.wallet.transactions.dashjTx
import de.schildbach.wallet.transactions.toTxInfo
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.transactions.TransactionWrapper
import de.schildbach.wallet.transactions.batchAndFilterUpdates
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class TxDisplayCacheService @Inject constructor(
    private val walletData: WalletData,
    private val walletApplication: WalletApplication,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val txGroupCacheDao: TxGroupCacheDao,
    private val metadataProvider: TransactionMetadataProvider,
    private val platformRepo: PlatformRepo,
    private val identityRepo: IdentityRepository,
    private val blockchainStateProvider: BlockchainStateProvider,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus,
    private val dashPayConfig: DashPayConfig,
    // Lazy: this service is constructed on the home screen's critical path,
    // while CutoverUiDataService pulls in the whole SDK graph. Only the
    // completeness check (a background coroutine) ever resolves it.
    private val cutoverUiDataService: dagger.Lazy<CutoverUiDataService>,
    // Lazy for the same reason: it pulls in the SDK sync graph, and only the
    // post-cutover completeness check reads it.
    private val l1SyncStatusService: dagger.Lazy<L1SyncStatusService>,
    private val giftCardRefunds: GiftCardRefundReconciler
) {

    companion object {
        private const val BATCHING_PERIOD = 500L

        /**
         * How long the sync-complete check waits for the SDK's record count
         * before giving up ([SDK_RECORD_COUNT_WAIT_POLLS] × interval = 2 min).
         * The bind it is waiting on took ~3 s on the S21; the window is sized
         * for a cold start on a slow device, not for a bind that never comes.
         */
        private const val SDK_RECORD_COUNT_WAIT_POLLS = 24
        private const val SDK_RECORD_COUNT_WAIT_INTERVAL_MS = 5_000L
        private val log = LoggerFactory.getLogger(TxDisplayCacheService::class.java)

        /** The wait before a failed pass of a collector is run again ([RetryTick]). */
        private const val RETRY_DELAY_MS = 10_000L
    }

    // Single-threaded worker scope — all mutations to wrappedTransactionList, metadata,
    // contacts, contactsByTxId run here to avoid data races.
    @VisibleForTesting
    val serviceScope = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())

    private val pagingConfig = PagingConfig(pageSize = 50, prefetchDistance = 20, enablePlaceholders = false)

    // In-memory sorted wrapped list
    @Volatile
    private var wrappedTransactionList: List<TransactionWrapper> = emptyList()

    private val _transactionsLoaded = MutableStateFlow(false)
    val transactionsLoaded: StateFlow<Boolean> = _transactionsLoaded.asStateFlow()

    private val _isBuildingCache = MutableStateFlow(false)
    val isBuildingCache: StateFlow<Boolean> = _isBuildingCache.asStateFlow()

    private val _currentPagingSource = MutableStateFlow<PagingSource<Int, TxDisplayCacheEntry>?>(null)

    private sealed class TxDataSource {
        object Empty : TxDataSource()

        /**
         * The live pipeline, bound to the [wallet] it runs for. [hydrated] is false only while
         * the warm-cache branch has published RoomLive (so the Pager is not held up) but the
         * group factories for [wallet] have not finished loading from the cache yet.
         */
        data class RoomLive(val wallet: WalletEx, val hydrated: Boolean = false) : TxDataSource()
    }
    private val _txDataSource = MutableStateFlow<TxDataSource>(TxDataSource.Empty)
    private val _liveFilterFlag = MutableStateFlow(0)

    // The Home filter's category mask (TxFilterUiState.queryMask; 0 = no filtering),
    // driven by setFilter() calls from the ViewModel.
    private val _currentFilter = MutableStateFlow(0)

    @Volatile private var metadata: Map<TxId, PresentableTxMetadata> = mapOf()

    /**
     * What the metadata collector has finished decorating the history rows with.
     * [metadata] is the latest emission, applied or not. Touched only by that collector.
     */
    private val metadataAppliedToRows = AppliedBaseline<TxId, PresentableTxMetadata>()

    /**
     * Runs a failed pass again when nothing else would: the wallet/filter decision
     * after a failed rebuild of an empty cache, and the metadata decoration that
     * [metadataAppliedToRows] still holds as started. Each re-run reads the state
     * as it is then, so it never acts on a wallet that has since been replaced.
     */
    private val historyInitRetry = RetryTick(serviceScope, RETRY_DELAY_MS)
    private val metadataRetry = RetryTick(serviceScope, RETRY_DELAY_MS)

    /** The mixing-group count at the last full [reconcileGroupMemos]; -1 = none yet this process. */
    @Volatile private var groupMemosReconciledForGroupCount = -1
    @Volatile private var contacts: Map<String, DashPayProfile> = mapOf()
    @Volatile private var contactsByTxId: Map<String, DashPayProfile> = mapOf()
    /**
     * Whether the contacts observer has received its baseline emission. Only
     * emissions AFTER the baseline represent contact-data CHANGES worth asking
     * the SDK pipeline to re-resolve tx attribution for (see the observer).
     * Touched only from the single-threaded [serviceScope].
     */
    private var contactsPrimed = false
    @Volatile private var minContactCreatedDate: LocalDate = LocalDate.MIN
    @Volatile private var chainLockBlockHeight: Int = 0
    private var wasReplaying: Boolean? = null

    // Published on one serviceScope worker thread and read on others (the same-wallet
    // fast-path check, and tests polling across threads), so the write must be visible.
    @Volatile private var coinJoinWrapperFactory: CoinJoinTxWrapperFactory? = null

    /**
     * Pre-built rows for the fast startup phase (from Room display cache). Set
     * directly by the init coroutine, independently of [_txDataSource] — see
     * that coroutine's own comment for why it owns only this flow.
     */
    private val _cachedRows = MutableStateFlow<List<HistoryRowView>>(emptyList())
    val cachedRows: StateFlow<List<HistoryRowView>> = _cachedRows.asStateFlow()

    /**
     * Live PagingData stream. Nothing is emitted while the data source is still
     * [TxDataSource.Empty]: the first emission is the first Room generation, so
     * any NotLoading refresh a collector sees is by construction a settled Room
     * answer — never a synthetic placeholder presented before Room has loaded a
     * page. The Fragment's cache→live swap gate relies on exactly that; a
     * placeholder emitted here once let it detach the cache adapter over an
     * empty live list. cachedIn() keeps pages across recompositions.
     */
    val transactions: Flow<PagingData<HistoryRowView>> = _txDataSource
        // RoomLive is re-published as hydration finishes and when the wallet changes; only
        // Empty<->RoomLive transitions should rebuild the Pager (_currentPagingSource.invalidate()
        // refreshes it otherwise).
        .distinctUntilChanged { old, new -> (old is TxDataSource.RoomLive) == (new is TxDataSource.RoomLive) }
        .flatMapLatest { source ->
            when (source) {
                is TxDataSource.Empty -> emptyFlow()
                is TxDataSource.RoomLive -> {
                    Pager(
                        config = pagingConfig,
                        pagingSourceFactory = {
                            txDisplayCacheDao.pagingSource(_liveFilterFlag.value)
                                .also { _currentPagingSource.value = it }
                        }
                    ).flow.map { pagingData ->
                        pagingData
                            .map { entry ->
                                entry.toTransactionRowView(
                                    contactsByTxId[entry.rowId],
                                    iconBitmapForEntry(entry)
                                ) as HistoryRowView
                            }
                            .insertSeparators { before: HistoryRowView?, after: HistoryRowView? ->
                                // A dated header per local day, then one trailing "Date unknown"
                                // header for the undated shielded rows (they sort last).
                                val afterHeader = (after as? TransactionRowView)?.let { historyGroupHeaderOf(it) }
                                    ?: return@insertSeparators null
                                val beforeHeader = (before as? TransactionRowView)?.let { historyGroupHeaderOf(it) }
                                if (beforeHeader != afterHeader) afterHeader else null
                            }
                    }
                }
            }
        }
        .cachedIn(serviceScope)

    init {
        // Load display cache for fast startup
        serviceScope.launch {
            val t0 = System.currentTimeMillis()
            val cachedRows = txDisplayCacheDao.getAll()
            log.info(
                "STARTUP tx_display_cache loaded {} rows in {}ms",
                cachedRows.size,
                System.currentTimeMillis() - t0
            )
            if (cachedRows.isNotEmpty()) {
                val contacts = contactsByTxId
                val historyRows = ArrayList<HistoryRowView>(cachedRows.size + 32)
                var prevHeader: HistoryRowView? = null
                for (entry in cachedRows) {
                    val txRow = entry.toTransactionRowView(
                        contacts[entry.rowId],
                        iconBitmapForEntryCold(entry)
                    )
                    val header = historyGroupHeaderOf(txRow)
                    if (header != prevHeader) {
                        historyRows.add(header)
                        prevHeader = header
                    }
                    historyRows.add(txRow)
                }
                // Only _cachedRows is this coroutine's to set: the Fragment shows these
                // through the separate cachedRows collector regardless of _txDataSource,
                // so _txDataSource/_transactionsLoaded stay the live pipeline's alone —
                // this coroutine deciding them too was a second writer racing it.
                _cachedRows.value = historyRows
            }
        }

        combine(_currentFilter, walletData.observeWallet(), historyInitRetry.ticks) { mask, wallet, _ ->
            mask to wallet
        }
            .flatMapLatest { (mask, wallet) ->
                if (wallet == null) return@flatMapLatest emptyFlow()
                // _txDataSource (not wrappedTransactionList) is the right "already running" check:
                // the RoomLive fast path below only loads active CoinJoin/CrowdNode groups into
                // wrappedTransactionList (initializeFactoriesFromCache), so a plain wallet with only
                // single-tx history leaves wrappedTransactionList empty forever. Keying on it here
                // made every later direction change retake this branch — which never invalidates
                // the Pager — so a filter pick silently updated _liveFilterFlag and changed nothing
                // on screen. But a bare "is a pipeline running" check doesn't answer "is it running
                // for THIS wallet" — a wallet wipe/replacement leaves it at RoomLive from the old
                // wallet, since clearDatabase() deliberately never resets it (protects an in-flight
                // rescan's recovery, see its own comment). RoomLive therefore carries the wallet its
                // pipeline runs for, and `hydrated` says that wallet's group factories finished
                // loading, so this compares them directly against this emission's wallet. A
                // cancelled or failed hydration leaves hydrated=false, so the check falls through
                // and the next emission retries instead of taking the flag-only fast path.
                // The same-wallet check also requires the cache to have rows: a wallet reset
                // (observeWalletReset) leaves _txDataSource at RoomLive, but clears the cache
                // table, so without a row count a direction change here would flip the filter
                // flag alone and never repopulate the cache from the now-empty wallet. The count
                // read runs on every emission, so a failed read must not throw — it would complete the
                // whole combine subscription through the catch below and no later filter pick
                // would ever reach the Pager again — and is instead treated as UNKNOWN:
                // assume the cache has rows, so the proven same wallet keeps the fast path
                // and anything else takes the warm-cache re-init, which only READS the
                // cache. Only a KNOWN zero may fall through to rebuildWrappedList: that
                // replaceAll()s the cache from dashj, which post-cutover can hold zero
                // transactions while the SDK-owned cache holds the real history, so an
                // unknown count reaching it would wipe valid rows (the exact rebuild
                // forceRebuildTransactionCache refuses).
                val cachedRowCount: Int? = try {
                    txDisplayCacheDao.getCount()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("display-cache row count read failed; treating it as unknown", e)
                    null
                }
                val liveSource = _txDataSource.value as? TxDataSource.RoomLive
                if (
                    liveSource != null &&
                    liveSource.wallet === wallet &&
                    liveSource.hydrated &&
                    (cachedRowCount == null || cachedRowCount > 0)
                ) {
                    log.info("filter changed to mask {} — switching filter flag only", mask)
                    _liveFilterFlag.value = mask
                    _currentPagingSource.value?.invalidate()
                } else if (cachedRowCount == null || cachedRowCount > 0) {
                    // Publish the live pipeline BEFORE hydrating the group factories: the
                    // cache rows are already there, so the live Pager must not wait on a
                    // hydration that only enriches CoinJoin/CrowdNode rows. Published with
                    // hydrated=false, a cancelled or failed hydration leaves it that way, so
                    // the same-wallet fast-path check above fails and the next emission
                    // re-enters this branch instead of taking the flag-only fast path.
                    _liveFilterFlag.value = mask
                    // The Pager only restarts on an Empty<->RoomLive transition, so the live
                    // Pager (still the previous wallet's) would otherwise keep running with its
                    // captured filter — invalidate it explicitly, as the same-wallet branch
                    // above does.
                    // A failed hydration must not end this subscription (the catch below
                    // completes the combine, and no later filter pick would ever reach the
                    // Pager again); the factory it leaves unpublished is what makes the next
                    // emission fail the same-wallet check above and retry the hydration here.
                    // A failed hydration also skips this emission's incremental collector:
                    // its factories are the only thing that keeps CoinJoin/CrowdNode rows
                    // grouped, and a row persisted ungrouped is never regrouped by the retry.
                    try {
                        val walletEx = wallet as WalletEx
                        _txDataSource.value = TxDataSource.RoomLive(walletEx)
                        _currentPagingSource.value?.invalidate()
                        _transactionsLoaded.value = true
                        initializeFactoriesFromCache(walletEx)
                        // Flip hydrated only on this wallet's own RoomLive: a rebuild that ran
                        // meanwhile (Empty, or another wallet's RoomLive) must not be overwritten.
                        _txDataSource.update { current ->
                            if (current is TxDataSource.RoomLive && current.wallet === walletEx) {
                                TxDataSource.RoomLive(walletEx, hydrated = true)
                            } else {
                                current
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("group factory hydration from cache failed; the next emission retries it", e)
                        historyInitRetry.schedule()
                        return@flatMapLatest emptyFlow()
                    }
                    // Hydrating over a count that could not be read may have found no
                    // rows at all, and nothing replays the wallet's settled transactions.
                    // The initialization stays pending until a count is read: a zero then
                    // takes the rebuild, anything else the flag-only path above.
                    if (cachedRowCount == null) historyInitRetry.schedule()
                } else {
                    // A failed rebuild must not end this subscription, and nothing else
                    // runs it again: the wallet and the filter have not changed, and the
                    // live Pager it would publish does not exist yet. The retry is a new
                    // emission, so it makes the whole decision above again from a fresh
                    // row count: once the SDK has written rows it takes the warm path,
                    // which publishes the live Pager and writes nothing.
                    try {
                        rebuildWrappedList(mask)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("history rebuild from the dashj wallet failed; retrying", e)
                        historyInitRetry.schedule()
                        return@flatMapLatest emptyFlow()
                    }
                }
                // Initialized from a known row count: a retry still waiting from an earlier
                // failure (a filter pick got here first) is withdrawn. Its tick would only
                // replace the collector below, and with it any update that collector is
                // still batching.
                if (cachedRowCount != null) historyInitRetry.cancel()
                val allFilter = TxDirectionFilter(TxDirection.ALL, wallet)
                walletData.observeTransactions(true, allFilter)
                    .batchAndFilterUpdates(BATCHING_PERIOD)
                    .onEachSurviving("wallet transactions") { txs -> updateWrappedListForTransactions(txs) }
            }
            .catch { e -> log.error("transaction filter flow error", e) }
            .launchIn(serviceScope)

        // The pre-cutover half of the schema-25 category re-flag, once per loaded wallet.
        walletData.observeWallet()
            .filterNotNull()
            .distinctUntilChanged { old, new -> old === new }
            .onEach { wallet -> reconcileSafely("legacy filter flags") { reflagLegacyDashjRows(wallet) } }
            .catch { e -> log.error("legacy filter re-flag flow error", e) }
            .launchIn(serviceScope)

        // Each collector below takes its emissions through [onEachSurviving]: one that
        // throws is logged and the next is still handled. A terminal catch alone ends
        // the collection for the rest of the process.
        // A retry tick delivers the latest metadata again, for the rows a failed
        // emission left undecorated: the provider does not emit unchanged metadata.
        combine(metadataProvider.observePresentableMetadata(), metadataRetry.ticks) { latest, _ -> latest }
            .onEachSurviving("metadata", onFailure = { metadataRetry.schedule() }) { newMetadata ->
                this.metadata = newMetadata

                // Swap rows first, and UNCONDITIONALLY: their decoration comes from the
                // swap-orders table by txid and needs no dashj wrapper, so it must not be
                // gated on either the changedIds diff below or on the wrapper being
                // resolvable (see reconcileSwapRows).
                if (!reconcileSafely("swap rows") { reconcileSwapRows() }) metadataRetry.schedule()
                // Gift-card rows and mixing-group memos the same way, for the same reason.
                if (!reconcileSafely("gift card rows") { reconcileGiftCardRows() }) metadataRetry.schedule()
                if (!reconcileSafely("refund rows") { reconcileRefundRows() }) metadataRetry.schedule()

                // Against what the rows were last decorated with, not the previous
                // emission, plus every row an emission that failed below had started on.
                val changedIds = metadataAppliedToRows.startApplying(newMetadata).mapTo(HashSet()) { it.toString() }
                if (!reconcileSafely("group memos") { reconcileGroupMemos(changedIds) }) metadataRetry.schedule()

                if (changedIds.isEmpty()) {
                    // PresentableTxMetadata.equals ignores the decoded icon bitmap, so a
                    // metadata emission that only adds/changes a merchant logo (a later
                    // observeBitmaps emission) produces no changedIds. Re-map the live pager
                    // so cached gift card rows pick up the now-available bitmap from the
                    // refreshed in-memory metadata, without rewriting any rows.
                    _currentPagingSource.value?.invalidate()
                    metadataAppliedToRows.markApplied(newMetadata)
                    return@onEachSurviving
                }

                // After the cutover dashj writes no rows ([dashjMayWriteDisplayRows]):
                // every changed row is decorated from the metadata directly, below.
                // Nor without a wallet: a wipe resets the cutover state after the wallet
                // has left memory, and the wrappers of that wallet cannot be rendered.
                val dashjWritesRows = dashjMayWriteDisplayRows(cutoverCommittedOrUnknown()) &&
                    walletApplication.hasWallet()
                val inMemoryWrappers = if (!dashjWritesRows) {
                    emptyList()
                } else {
                    wrappedTransactionList.filter { wrapper ->
                        wrapper.transactions.keys.any { it in changedIds }
                    }
                }
                val inMemoryTxIds = inMemoryWrappers.flatMap { it.transactions.keys }.toSet()
                val missingTxIds = if (dashjWritesRows) changedIds.filter { it !in inMemoryTxIds } else emptyList()
                val lazyWrappers = if (missingTxIds.isNotEmpty()) {
                    val cacheEntries = missingTxIds.chunked(500).flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                    val loadedById = HashMap<String, TransactionWrapper>()
                    cacheEntries.mapNotNull { entry ->
                        loadedById[entry.groupId]
                            ?: loadWrapperOnDemand(entry.groupId, entry.wrapperType)
                                ?.also { loadedById[it.id] = it }
                    }.distinctBy { it.id }
                } else emptyList()
                val affectedWrappers = (inMemoryWrappers + lazyWrappers).distinctBy { it.id }
                // Whether the rebuild below wrote its rows: it does not when the
                // cutover committed between the check above and its locked recheck.
                var dashjRebuildWrote = false
                if (affectedWrappers.isNotEmpty()) {
                    val newEntries = affectedWrappers.map { wrapper ->
                        val txId = wrapper.transactions.keys.firstOrNull { it in changedIds }
                            ?: wrapper.transactions.keys.first()
                        val row = TransactionRowView.fromTransactionWrapper(
                            wrapper,
                            walletData.transactionBag,
                            Constants.CONTEXT,
                            contact = contactsByTxId[txId],
                            metadata = newMetadata[TxId.wrap(txId)],
                            chainLockBlockHeight = chainLockBlockHeight
                        )
                        TxDisplayCacheEntry.fromTransactionRowView(
                            row,
                            walletApplication,
                            computeFilterFlags(wrapper),
                            newMetadata[TxId.wrap(txId)]?.customIconId?.toString()
                        )
                    }
                    // Ownership is checked again, and the rows read, merged and written,
                    // under the row-write lock: the check above was made before this
                    // rebuild suspended, the cutover can commit meanwhile, and a whole
                    // row written after that would undo what the SDK pass wrote.
                    displayCacheRefreshBus.rowWrites.withLock {
                        if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return@withLock
                        val rowIds = newEntries.map { it.rowId }
                        val existingByRowId = rowIds.chunked(500)
                            .flatMap { txDisplayCacheDao.getEntriesByIds(it) }
                            .associateBy { it.rowId }
                        val entries = newEntries.map { entry ->
                            val existing = existingByRowId[entry.rowId] ?: return@map entry
                            var result = entry
                            if (existing.service != null && result.service == null) {
                                result = result.copy(
                                    service      = existing.service,
                                    iconType     = existing.iconType,
                                    iconBgType   = existing.iconBgType,
                                    customIconId = result.customIconId ?: existing.customIconId
                                )
                            }
                            // Post-cutover preserve-guard: this rebuild comes from the
                            // dashj wrapper, which for an SDK-only tx reports value=0 /
                            // rate=null. A memo/tax edit must NOT clobber a value/rate
                            // that CutoverUiDataService already re-stamped onto the row,
                            // so keep the existing non-degenerate value/rate (mirrors the
                            // service-preservation guard above).
                            if (result.valueSatoshis == 0L && existing.valueSatoshis != 0L) {
                                result = result.copy(valueSatoshis = existing.valueSatoshis)
                            }
                            if (result.exchangeRateFiatCode == null &&
                                result.exchangeRateFiatValue == null &&
                                existing.exchangeRateFiatCode != null
                            ) {
                                result = result.copy(
                                    exchangeRateFiatCode  = existing.exchangeRateFiatCode,
                                    exchangeRateFiatValue = existing.exchangeRateFiatValue
                                )
                            }
                            // Post-cutover preserve-guard (direction/amount/status/icon): an
                            // SDK-stamped row carries the engine + contact correction that the dashj
                            // wrapper cannot reproduce — an SDK contact send surfaces only its +change,
                            // so this rebuild would revert the row to a "Received" misread (wrong icon,
                            // title, direction and status). A memo/tax-category edit must never change a
                            // tx's direction/amount/status, so when the existing row was SDK-stamped
                            // (it carries a contact identity, or the dashj rebuild degenerated to
                            // value 0 while the cached row holds a real value) preserve its
                            // value/icon/title/status/filter bucket across the rebuild. For a
                            // pre-cutover contact tx the existing row was built from the same dashj
                            // computation, so this copy is a no-op — behavior is byte-for-byte unchanged.
                            // This path only runs before the cutover
                            // ([dashjMayWriteDisplayRows]); after it dashj writes no rows.
                            val existingIsSdkStamped = existing.contactUserId != null ||
                                (entry.valueSatoshis == 0L && existing.valueSatoshis != 0L)
                            if (existingIsSdkStamped) {
                                // The swap decoration (convert icon, "Conversion"/
                                // "Converted" title, swapStatus) is METADATA-authoritative
                                // — this very path runs BECAUSE the swap-orders table
                                // changed — so it must pass the freeze or the home row
                                // stays "Sent"/"Conversion" until a manual cache wipe
                                // (2026-08-05 Maya field test). Value, exchange rate and
                                // the filter bucket stay frozen: the dashj rebuild still
                                // cannot be trusted for those, swap or not.
                                val swapDecorated = entry.swapStatus != null
                                result = result.copy(
                                    valueSatoshis = existing.valueSatoshis,
                                    iconType      = if (swapDecorated) entry.iconType else existing.iconType,
                                    iconBgType    = if (swapDecorated) entry.iconBgType else existing.iconBgType,
                                    title         = if (swapDecorated) entry.title else existing.title,
                                    statusText    = if (swapDecorated) entry.statusText else existing.statusText,
                                    filterFlags   = existing.filterFlags
                                )
                            }
                            result
                        }
                        txDisplayCacheDao.insertAll(entries)
                        titleRefundsAfterDashjWrite()
                        dashjRebuildWrote = true
                    }
                }

                // Changed txids the rebuild above did not reach: after the cutover all
                // of them, since dashj writes no rows then. Decorate the display-cache
                // row directly by txid instead (memo/service/custom icon only; see
                // [planMetadataRowDecorations]). A rebuild that was prepared and then
                // skipped at its locked recheck reached none of its rows either, so
                // they are decorated here: this emission is not delivered again.
                val wrappedTxIds = affectedWrappers.flatMapTo(mutableSetOf()) { it.transactions.keys }
                val rebuildSkipped = affectedWrappers.isNotEmpty() && !dashjRebuildWrote
                val wrapperlessIds =
                    metadataDecorationTxIds(changedIds, wrappedTxIds, dashjWritesRows && !rebuildSkipped)
                if (wrapperlessIds.isNotEmpty()) {
                    val existingRows = HashMap<String, TxDisplayCacheEntry>(wrapperlessIds.size)
                    for (chunk in wrapperlessIds.chunked(500)) {
                        txDisplayCacheDao.getEntriesByIds(chunk).forEach { existingRows[it.rowId] = it }
                    }
                    val decorated = planMetadataRowDecorations(
                        wrapperlessIds.associateWith { id -> newMetadata[TxId.wrap(id)] },
                        existingRows
                    )
                    if (decorated.isNotEmpty()) {
                        // Targeted updates: the rows read above only select what to
                        // decorate, so an SDK correction or a wallet wipe in between is
                        // never overwritten by that snapshot.
                        displayCacheRefreshBus.rowWrites.withLock {
                            for (row in decorated) {
                                // The service and icon the metadata carries, or null:
                                // the update keeps the row's CURRENT value for a null,
                                // not the one this pass read before the lock.
                                val meta = newMetadata[TxId.wrap(row.rowId)]
                                txDisplayCacheDao.updateMetadataDecoration(
                                    row.rowId, row.comment, meta?.service, meta?.customIconId?.toString()
                                )
                            }
                        }
                        _currentPagingSource.value?.invalidate()
                        log.info(
                            "metadata re-decorated {} wrapperless row(s): {}",
                            decorated.size,
                            decorated.take(8).joinToString { "${it.rowId.take(8)} memo=${it.comment.length} chars" }
                        )
                    }
                }
                metadataAppliedToRows.markApplied(newMetadata)
            }
            .catch { e -> log.error("metadata flow error", e) }
            .launchIn(serviceScope)

        identityRepo.observeContacts(
            "",
            de.schildbach.wallet.data.UsernameSortOrderBy.LAST_ACTIVITY,
            false
        ).distinctUntilChanged()
            .onEachSurviving("contacts") { contacts ->
                this.minContactCreatedDate = contacts.minOfOrNull { it.dashPayProfile.createdAt }?.let {
                    Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
                } ?: LocalDate.MIN
                val contactsByIdentity = contacts.associate { it.dashPayProfile.userId to it.dashPayProfile }
                this.contacts = contactsByIdentity
                this.contactsByTxId = mapOf()
                resolveAllContacts()
                // resolveAllContacts() above only re-attributes wrappers the dashj
                // wallet can see. Post-cutover the SDK pipeline owns the fresh rows,
                // and its DIP-15 attribution had NO reactive tie to the contact data:
                // a row planned before the sender's friendship keychain / profile
                // landed was cached contact-less (generic direction icon) and only
                // retried on the 60s reconcile ticker — or never, when the resolver
                // negative-cached a definitive-looking "no friendship match" that was
                // really just the keychain not existing yet. The only re-resolution
                // trigger was the addedContact edge inside one specific
                // updateContactRequests pass. Re-request it from the DATA instead:
                // this flow is Room-backed (contact-request + profile tables), so
                // every contact/profile change re-runs the SDK-side attribution too,
                // with the negative cache busted (requestContactReResolution), and
                // the row heals in place via the display-cache write → refresh-bus →
                // pager-invalidate chain. The FIRST emission is the baseline load of
                // an unchanged contact set (rows already attributed last session, and
                // startup must stay O(visible)) — skip it; the ticker converges any
                // straggler. Inert pre-cutover (no pipeline collector) and cheap:
                // distinctUntilChanged gates on real content changes and the walk
                // coalesces in the pipeline.
                if (contactsPrimed) {
                    cutoverUiDataService.get().requestContactReResolution()
                } else {
                    contactsPrimed = true
                }
            }
            .catch { e -> log.error("contacts flow error", e) }
            .launchIn(serviceScope)

        walletData.observeWalletReset()
            .onEachSurviving("wallet reset") {
                // A rescan deletes the blockstore, so the next service start
                // takes the missing-blockstore branch, which resets the held
                // (empty) dashj wallet — and dashj fires this event even for
                // an empty wallet. Post-cutover the rows are the SDK's, so the
                // rescan's keep-the-history policy applies here too (MO-1054).
                // A wallet wipe does not depend on this listener: it clears
                // the caches itself (clearDatabase).
                if (keptHistoryAcrossReset("dashj wallet reset")) return@onEachSurviving
                wrappedTransactionList = emptyList()
                contactsByTxId = mapOf()
                _cachedRows.value = emptyList()
                walletData.wallet?.let { wallet ->
                    coinJoinWrapperFactory = CoinJoinTxWrapperFactory(walletData.networkParameters, wallet as WalletEx)
                }
                _currentPagingSource.value?.invalidate()
            }
            .catch { e -> log.error("wallet reset flow error", e) }
            .launchIn(serviceScope)

        blockchainStateProvider.observeState()
            .onEachSurviving("blockchain state") { state ->
                if (state != null) {
                    chainLockBlockHeight = state.chainlockHeight
                    val prev = wasReplaying
                    wasReplaying = state.replaying
                    when {
                        prev == true && !state.replaying -> {
                            // Sync just completed in this session — verify cache is complete.
                            rebuildIfCacheIncomplete()
                        }
                        prev == null && !state.replaying -> {
                            // First observation and blockchain is already synced. A previous
                            // session may have been killed mid-replay (e.g. after a rescan),
                            // leaving the cache partial. Check now rather than waiting for a
                            // replaying→false transition that will never come.
                            rebuildIfCacheIncomplete()
                        }
                    }
                }
            }
            .catch { e -> log.error("blockchain state flow error (cache service)", e) }
            .launchIn(serviceScope)

        // An order that names its refund, when its details are opened, writes no display row.
        serviceScope.launch {
            giftCardRefunds.observeRefunds()
                .distinctUntilChanged()
                .onEachSurviving("gift card refunds") {
                    if (!reconcileSafely("refund rows") { reconcileRefundRows() }) metadataRetry.schedule()
                }
                .catch { e -> log.error("gift card refund flow error", e) }
                .collect {}
        }

        // Belt-and-suspenders home-list refresh: CutoverUiDataService signals the bus
        // immediately after every display-cache write (fresh SDK receive, direction/amount
        // correction, or a pending→confirmed IS-lock flip). Room's InvalidationTracker is
        // supposed to re-fire the live PagingSource on those upserts but on-device it can
        // miss the change, leaving a stale "Sending"/"Processing" row for minutes. Force the
        // active PagingSource to re-query on every signal — equivalent to adapter.refresh(),
        // and no more disruptive to scroll than any normal data change. Pre-cutover nothing
        // writes the cache, so the bus never fires and this is inert.
        displayCacheRefreshBus.changes
            .onEachSurviving("display cache refresh") {
                // The SDK writer authors rows with no notion of swap orders, so a row it
                // just inserted or re-stamped may have lost (or never had) its swap
                // decoration. Re-derive it from the swap orders before refreshing the
                // readers, so the list never settles on a plain "Sending" row for a swap.
                if (!reconcileSafely("swap rows") { reconcileSwapRows() }) metadataRetry.schedule()
                // Nor of gift cards: a purchase it inserted is a plain send until now.
                if (!reconcileSafely("gift card rows") { reconcileGiftCardRows() }) metadataRetry.schedule()
                if (!reconcileSafely("refund rows") { reconcileRefundRows() }) metadataRetry.schedule()
                // Nor of memos: a mixing group it just created has none.
                if (!reconcileSafely("group memos") { reconcileGroupMemos(changedTxIds = null) }) {
                    metadataRetry.schedule()
                }
                _currentPagingSource.value?.invalidate()
            }
            .catch { e -> log.error("display cache refresh bus flow error", e) }
            .launchIn(serviceScope)
    }

    /**
     * Called by the ViewModel when the Home filter selection changes: [mask] is the
     * selection's [de.schildbach.wallet.transactions.TxFilterUiState.queryMask] (0 = no
     * filtering). Primes the initial filter if not yet set; subsequent calls update in-place.
     */
    fun setFilter(mask: Int) {
        _currentFilter.value = mask
    }

    /**
     * Whether the history holds any Rewards / Masternode row, for the filter sheet's gated
     * rows: two EXISTS probes over the display cache, re-evaluated on every table change.
     * Room runs them off the main thread.
     */
    fun observeFilterGates(): Flow<TxFilterGates> = combine(
        txDisplayCacheDao.observeAnyRowWithFlag(TxDisplayCacheEntry.FLAG_REWARDS),
        txDisplayCacheDao.observeAnyRowWithFlag(TxDisplayCacheEntry.FLAG_MASTERNODE)
    ) { hasRewards, hasMasternode -> TxFilterGates(hasRewards, hasMasternode) }
        .distinctUntilChanged()

    /**
     * Synchronous in-memory lookup — returns null if [rowId] is not yet loaded.
     * Use [loadGroupWrapper] for a full lookup that falls through to the group cache.
     */
    fun getTransactionWrapper(rowId: String): TransactionWrapper? =
        wrappedTransactionList.find { it.id == rowId }

    /**
     * Returns the in-memory wrapper for [rowId], or loads it from the group cache on demand.
     */
    suspend fun loadGroupWrapper(rowId: String): TransactionWrapper? {
        wrappedTransactionList.find { it.id == rowId }?.let { return it }
        val firstEntry = txGroupCacheDao.getGroupEntries(rowId).firstOrNull() ?: return null
        return loadWrapperOnDemand(rowId, firstEntry.wrapperType)
    }

    /**
     * Called when blockchain sync transitions from replaying to synced.
     *
     * Measures the display cache against whichever engine actually OWNS the
     * transactions right now, and asks that engine — never the other one — to
     * close a gap it finds. See [decideCacheRebuild] for the two rule sets and
     * why the post-cutover one could not be expressed in dashj terms.
     */
    private fun rebuildIfCacheIncomplete() {
        // Single-flight: post-cutover a pass can park for up to two minutes
        // waiting for the SDK count, and a second trigger arriving in that
        // window would measure the same thing and duplicate the remedy.
        if (!completenessCheckInFlight.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                // If the wallet isn't loaded yet (blockchain state can fire before the wallet
                // is restored from disk), suspend until it becomes available.
                val wallet = walletData.wallet
                    ?: walletData.observeWallet().filterNotNull().first()
                val cutoverCommitted = cutoverCommittedOrUnknown()
                // An unreadable latch reads "not done": the check then costs one more walk.
                val postCutoverCheckDone = cutoverCommitted && runCatching {
                    dashPayConfig.get(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED) == true
                }.getOrDefault(false)
                val runPostCutoverCheck = cutoverCommitted && !postCutoverCheckDone
                // The post-cutover check runs once, when the one-time sync has
                // finished: measured mid-scan, the SDK count is still climbing
                // (run 17 logged SDK=0, then 7346, then 7460 across three ticks).
                if (runPostCutoverCheck) awaitSdkScanCaughtUp()
                // Post-cutover the SDK owns the transactions, so its record count IS
                // the measurement — and it only resolves once the cutover tx pipeline
                // is running, which is after the SDK bind and therefore after this
                // check's own trigger (the first blockchain-state observation, ~3 s
                // earlier on the S21). That trigger is an edge that never comes back,
                // so answering "unavailable" once meant the check never ran at all
                // for the whole session. Wait for the pipeline rather than reporting
                // a permanent unknown.
                val sdkRecordCount = if (runPostCutoverCheck) {
                    awaitSdkRecordCount(
                        polls = SDK_RECORD_COUNT_WAIT_POLLS,
                        intervalMs = SDK_RECORD_COUNT_WAIT_INTERVAL_MS,
                        onFirstMiss = {
                            log.info(
                                "sync-complete check: SDK record count not available yet (the " +
                                    "cutover tx pipeline binds after this trigger) — waiting up to {}s",
                                SDK_RECORD_COUNT_WAIT_POLLS * SDK_RECORD_COUNT_WAIT_INTERVAL_MS / 1000
                            )
                        },
                        read = { sdkRecordCountOrNull() }
                    )
                } else {
                    null
                }
                // Read AFTER the wait so every number in the decision describes
                // the same moment as the SDK count it is compared against.
                val walletTxCount = wallet.getTransactionCount(true)
                val cachedTxCount = txGroupCacheDao.getTotalTxCount()
                val groupCount = txGroupCacheDao.getGroupCount()
                val displayRowCount = txDisplayCacheDao.getCount()

                val decision = decideCacheRebuild(
                    cutoverCommitted = cutoverCommitted,
                    postCutoverCheckDone = postCutoverCheckDone,
                    sdkRecordCount = sdkRecordCount,
                    walletTxCount = walletTxCount,
                    cachedTxCount = cachedTxCount,
                    groupCount = groupCount,
                    displayRowCount = displayRowCount
                )
                log.info(
                    "Sync complete (cutoverCommitted={}): SDK={} records | dashj wallet={} txs | " +
                        "group cache={} txs/{} groups | display={} rows — {}",
                    cutoverCommitted, sdkRecordCount ?: "unavailable", walletTxCount,
                    cachedTxCount, groupCount, displayRowCount, decision.reason
                )
                when (decision.action) {
                    CacheRebuildAction.NONE -> Unit
                    CacheRebuildAction.DASHJ_REBUILD -> forceRebuildTransactionCache()
                    // The SDK owns the rows post-cutover, so the remedy is its own
                    // idempotent full reconcile walk — the dashj rebuild would erase
                    // them ([forceRebuildTransactionCache] refuses for that reason).
                    // A walk requested while the pipeline is still priming its first
                    // rows is not wrong, only early: it is the same idempotent pass
                    // the 60s ticker runs, so it costs one walk.
                    CacheRebuildAction.SDK_RECONCILE ->
                        runCatching { cutoverUiDataService.get().requestFullReconcile() }
                            .onFailure { log.warn("could not request an SDK reconcile pass", it) }
                }
                // Latch only a check that measured something: an unavailable SDK
                // count is retried on the next trigger.
                if (runPostCutoverCheck && sdkRecordCount != null) {
                    // Under the row-write lock: the seed rereads this latch inside the
                    // same lock, so a seed chosen before it cannot commit after it.
                    runCatching {
                        displayCacheRefreshBus.rowWrites.withLock {
                            dashPayConfig.set(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED, true)
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        log.warn("could not latch the post-cutover completeness check", it)
                    }
                }
            } finally {
                completenessCheckInFlight.set(false)
            }
        }
    }

    /**
     * Suspend until the SDK's L1 scan has caught up to the tip — the end of
     * the one-time sync after a cutover or restore. Unbounded on purpose: a
     * large restore scans for hours, and the single-flight guard keeps every
     * other trigger out meanwhile.
     */
    private suspend fun awaitSdkScanCaughtUp() {
        val caughtUp = l1SyncStatusService.get().sdkScanCaughtUp
        if (!caughtUp.first()) {
            log.info("sync-complete check: waiting for the SDK's one-time sync to reach the tip")
            caughtUp.first { it }
        }
    }

    /** Guards [rebuildIfCacheIncomplete]'s bounded wait against a second trigger. */
    private val completenessCheckInFlight = AtomicBoolean(false)

    /**
     * The persisted cutover verdict, through the SAME predicate the send path
     * and [CutoverUiDataService] evaluate. Reads the store rather than
     * [CutoverUiDataService.isCutoverActive] so the answer is correct before
     * the SDK pipelines have started.
     *
     * A read failure reports COMMITTED — the direction that refuses a
     * destructive dashj rebuild, and any dashj-side row write, it cannot prove
     * is safe.
     */
    private suspend fun cutoverCommittedOrUnknown(): Boolean = try {
        // The error-preserving read: [DashPayConfig.get] reads an unreadable store as
        // an absent key, which would parse as "not cut over" and let dashj write.
        !dashjEngineMayStart(
            CutoverState.fromStored(dashPayConfig.getPreservingErrors(DashPayConfig.CUTOVER_STATE))
        )
    } catch (e: Exception) {
        log.warn("could not read the cutover state; treating it as committed", e)
        true
    }

    /**
     * Whether the one-time post-cutover completeness check has run, which is when
     * the SDK's first full sync finished and seeding from dashj ends
     * ([dashjRebuildMode]). An unreadable latch reads as done: no seeding.
     */
    private suspend fun postCutoverCheckDoneOrUnknown(): Boolean = try {
        dashPayConfig.getPreservingErrors(DashPayConfig.POST_CUTOVER_COMPLETENESS_CHECKED) == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not read the post-cutover check latch; not seeding from dashj", e)
        true
    }

    /** The SDK's own wallet-relevant record count, or null when unavailable. */
    private suspend fun sdkRecordCountOrNull(): Int? = try {
        cutoverUiDataService.get().sdkWalletRecordCount()
    } catch (e: Exception) {
        log.warn("SDK record-count read failed; skipping the completeness check", e)
        null
    }

    /**
     * Wipes both caches and rebuilds them from the dashj wallet.
     *
     * REFUSES to run post-cutover, and requests an SDK reconcile instead — see
     * [dashjMayWriteDisplayRows]. Reachable from the home screen (a long
     * press on the History title offers "refresh"), so the refusal has to be
     * structural, not a convention.
     */
    fun forceRebuildTransactionCache() {
        serviceScope.launch {
            val wallet = walletData.wallet ?: return@launch
            // The ownership check and the wipe are one step under the row-write lock:
            // the SDK writes under it once the cutover is committed, so a cutover that
            // commits after the check cannot have its rows deleted here.
            val refused = displayCacheRefreshBus.rowWrites.withLock {
                if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) {
                    true
                } else {
                    // Both tables in one transaction: rows cleared with their
                    // memberships left behind would hide those transactions.
                    txDisplayCacheDao.replaceAllWithMemberships(emptyList(), emptyList())
                    false
                }
            }
            if (refused) {
                // The reconcile first: the counts below only feed the log line.
                runCatching { cutoverUiDataService.get().requestFullReconcile() }
                    .onFailure { log.warn("could not request the SDK reconcile", it) }
                val rows = countOrUnknown { txDisplayCacheDao.getCount() }
                val grouped = countOrUnknown { txGroupCacheDao.getTotalTxCount() }
                log.warn(
                    "not rebuilding the transaction cache from dashj: the cutover is committed and " +
                        "the SDK owns the {} display rows / {} group rows; requested an SDK reconcile instead",
                    rows, grouped
                )
                return@launch
            }
            wrappedTransactionList = emptyList()
            _txDataSource.value = TxDataSource.Empty
            rebuildWrappedList(_currentFilter.value)
        }
    }

    /**
     * Immediately clears the in-memory pre-built rows so that a new Activity started
     * after a blockchain reset does not display stale cached data.  Call this before
     * launching the new Activity (e.g. inside [WalletApplication.resetBlockchain]).
     * No Room I/O — safe to call from any thread including the main thread.
     */
    fun clearInMemoryCache() {
        _cachedRows.value = emptyList()
    }

    /**
     * The rescan (not wipe) half of [clearDatabase] — MO-1054.
     *
     * Post-cutover a rescan only rewinds the SDK's scan watermark
     * ([de.schildbach.wallet.service.platform.sdk.SdkWalletBinder.oweSpvRescanForReset]);
     * the SDK keeps every transaction record. Wiping the caches here threw
     * away rows whose source still holds them, and no change-feed delta
     * follows (the records did not change) — so the history sat empty,
     * under a "synced" header, until the pipeline's next full reconcile walk
     * (10 s after activation, then every 60 s, plus the walk itself). Keep
     * the rows and ask for that walk now instead: it is idempotent and
     * corrects any row in place.
     *
     * Pre-cutover dashj really does drop its transactions on a rescan and
     * re-adds them as the replay proceeds, so the wipe stays.
     */
    suspend fun clearDatabaseForRescan() {
        if (keptHistoryAcrossReset("rescan")) return
        resetInMemoryAfterClear()
    }

    /**
     * The shared post-cutover guard for both rescan-driven clears: the
     * teardown's [clearDatabaseForRescan] and the dashj wallet-reset event the
     * next service start raises. Returns true when the rows were kept (a
     * reconcile walk is requested in their place); false when both tables were
     * cleared here. The ownership check and the clear are one step under the
     * row-write lock ([clearTables]).
     */
    private suspend fun keptHistoryAcrossReset(trigger: String): Boolean {
        if (clearTables(onlyIfDashjOwns = true)) return false
        log.info(
            "{}: keeping {} display rows / {} group rows — the cutover is committed and the " +
                "SDK keeps its transactions across a rescan; requesting a reconcile walk instead",
            trigger, txDisplayCacheDao.getCount(), txGroupCacheDao.getTotalTxCount()
        )
        runCatching { cutoverUiDataService.get().requestFullReconcile() }
            .onFailure { log.warn("could not request an SDK reconcile pass after the {}", trigger, it) }
        return true
    }

    /** clear database tables during a wipe wallet or (pre-cutover) rescan operation */
    suspend fun clearDatabase() {
        clearTables(onlyIfDashjOwns = false)
        resetInMemoryAfterClear()
    }

    /**
     * Empty the display rows and the group memberships in one transaction, under
     * the row-write lock; true when they were cleared. With [onlyIfDashjOwns] (a
     * rescan) the cutover state is read under that lock and nothing is cleared
     * once it is committed: the SDK writes under the same lock from then on, so a
     * cutover that commits after an earlier check cannot have its rows deleted.
     * A wallet wipe clears whatever the state, and also the shielded-activity rows;
     * a rescan clears the L1 rows only.
     *
     * The lock also orders the group-memo marker reset against a reconcile in
     * flight. The marker is a group count: left as it is, the next wallet's
     * groups would be skipped once it has as many.
     */
    private suspend fun clearTables(onlyIfDashjOwns: Boolean): Boolean =
        displayCacheRefreshBus.rowWrites.withLock {
            if (onlyIfDashjOwns && !rescanMayClearHistoryCache(cutoverCommittedOrUnknown())) {
                return@withLock false
            }
            if (onlyIfDashjOwns) {
                // A rescan re-derives the L1 rows only: the shielded-activity rows are
                // not dashj-derived, and nothing dashj-side would write them back.
                txDisplayCacheDao.replaceAllWithMemberships(emptyList(), emptyList())
            } else {
                // A wallet wipe: every row, L1 and shielded, with the memberships.
                txDisplayCacheDao.clearAllWithMemberships()
            }
            groupMemosReconciledForGroupCount = -1
            true
        }

    private fun resetInMemoryAfterClear() {
        wrappedTransactionList = emptyList()
        _cachedRows.value = emptyList()
        // Invalidate the current PagingSource so it re-queries the now-empty table.
        // Do NOT set _txDataSource = Empty: that would stop the Pager, preventing
        // recovery as transactions are re-added during a rescan.
        _currentPagingSource.value?.invalidate()
    }

    private suspend fun rebuildWrappedList(filterMask: Int) {
        _isBuildingCache.value = true
        try {
            walletData.wallet?.let { wallet ->
                val t0 = System.currentTimeMillis()
                val cjFactory = CoinJoinTxWrapperFactory(walletData.networkParameters, wallet as WalletEx)

                val rawCount = wallet.getTransactions(true).size
                val t1 = System.currentTimeMillis()

                val wrapped = walletData.wrapAllTransactions(cjFactory)
                val t2 = System.currentTimeMillis()

                wrappedTransactionList = wrapped.sortedByDescending { it.groupDate }
                val t3 = System.currentTimeMillis()

                log.info(
                    "rebuildWrappedList: {} raw txs → {} wrappers → {} sorted | " +
                    "getTransactions={}ms wrapAll={}ms sort={}ms total={}ms",
                    rawCount, wrapped.size, wrappedTransactionList.size,
                    t1 - t0, t2 - t1, t3 - t2, t3 - t0
                )

                // Publish the factories now, BEFORE the first suspension (updateDisplayCache),
                // unlike initializeFactoriesFromCache, which publishes only after its last
                // hydrating read. The two paths differ in what the same-wallet fast-path
                // check can see: this rebuild is entered only on a KNOWN zero row count, and
                // wrapAllTransactions does not suspend, so the factories are fully hydrated
                // the moment they are published here — yet the fast path cannot match them
                // until the cache has rows, which only this rebuild's own replaceAll
                // provides. A rebuild cancelled before that commit is simply retried (the
                // count is still zero), and one cancelled after it keeps the factories
                // consistent with the rows it wrote. Publishing them only after the commit
                // instead left whatever factories were installed before (e.g. the empty
                // same-wallet ones a wallet reset installs) to be matched by the fast path
                // over this rebuild's rows, with no later re-hydration.
                coinJoinWrapperFactory = cjFactory

                updateDisplayCache(wrapped.toList(), filterMask, wallet as WalletEx)

                _isBuildingCache.value = false
                _transactionsLoaded.value = true

                log.info("STARTUP rebuildWrappedList DONE (_transactionsLoaded=true) at {}", System.currentTimeMillis())
                serviceScope.launch { resolveAllContacts() }
            }
        } finally {
            _isBuildingCache.value = false
        }
    }

    /**
     * Write a full dashj rebuild to the caches, in the mode that applies when the
     * write happens ([dashjRebuildMode]). The mode is decided and the write made
     * under the row-write lock, in one step: this rebuild starts before the
     * cutover on an upgrade launch and suspends more than once, and a mode read up
     * front could replace both tables after the SDK had begun writing them.
     * Memberships and rows are written, or not, together: a membership without
     * its row hides the transaction from the SDK pass for good.
     */
    private suspend fun updateDisplayCache(wrappers: List<TransactionWrapper>, filterFlag: Int, wallet: WalletEx) {
        val t0 = System.currentTimeMillis()

        fun renderEntry(wrapper: TransactionWrapper): TxDisplayCacheEntry {
            val txId = wrapper.transactions.keys.first()
            val row = TransactionRowView.fromTransactionWrapper(
                wrapper,
                walletData.transactionBag,
                Constants.CONTEXT,
                contact = contactsByTxId[txId],
                metadata = metadata[TxId.wrap(txId)],
                chainLockBlockHeight = chainLockBlockHeight
            )
            return TxDisplayCacheEntry.fromTransactionRowView(
                row,
                walletApplication,
                computeFilterFlags(wrapper),
                metadata[TxId.wrap(txId)]?.customIconId?.toString()
            )
        }

        // Set the filter flag BEFORE writing to Room so that when Room's invalidation
        // tracker fires the pagingSourceFactory callback (which reads _liveFilterFlag),
        // it already sees the correct flag rather than the stale previous value.
        _liveFilterFlag.value = filterFlag
        // Render outside the lock (the slow part), unless nothing will be written.
        // The mode is read again under the lock and can differ: it normally only
        // moves REPLACE -> SEED_MISSING -> NONE, but a failed read counts as NONE
        // and can succeed a moment later. Lists that were not rendered are never
        // written as if they were an empty wallet: the lock is released, the rows
        // rendered, and the decision made again.
        val likelyMode = dashjRebuildMode(cutoverCommittedOrUnknown(), postCutoverCheckDoneOrUnknown())
        var rendered = likelyMode != DashjRebuildMode.NONE
        var allEntries = if (rendered) wrappers.map { renderEntry(it) } else emptyList()
        var groupEntries = if (rendered) groupEntriesOf(wrappers) else emptyList()
        var mode: DashjRebuildMode
        while (true) {
            val written = displayCacheRefreshBus.rowWrites.withLock {
                val current = dashjRebuildMode(cutoverCommittedOrUnknown(), postCutoverCheckDoneOrUnknown())
                if (!canWriteRebuild(current, rendered)) return@withLock null
                when (current) {
                    // One transaction for both tables: memberships never commit
                    // without their rows.
                    DashjRebuildMode.REPLACE -> txDisplayCacheDao.replaceAllWithMemberships(allEntries, groupEntries)
                    // The upgrade launch: the history table is new and empty, and the held
                    // dashj wallet synced all of that history itself. Rows are only added,
                    // so one the SDK wrote meanwhile is never replaced.
                    DashjRebuildMode.SEED_MISSING -> txDisplayCacheDao.seedMissing(allEntries, groupEntries)
                    DashjRebuildMode.NONE -> Unit
                }
                if (current != DashjRebuildMode.NONE) titleRefundsAfterDashjWrite()
                current
            }
            if (written != null) {
                mode = written
                break
            }
            allEntries = wrappers.map { renderEntry(it) }
            groupEntries = groupEntriesOf(wrappers)
            rendered = true
        }
        log.info(
            "updateDisplayCache: dashj rebuild mode {} ({} rows rendered) in {}ms",
            mode, allEntries.size, System.currentTimeMillis() - t0
        )
        if (mode == DashjRebuildMode.NONE) {
            // Cutover committed and synced once: the rows are left to the SDK reconcile.
            runCatching { cutoverUiDataService.get().requestFullReconcile() }
                .onFailure { log.warn("could not request the SDK reconcile", it) }
        }
        _txDataSource.value = TxDataSource.RoomLive(wallet, hydrated = true)
        // The filter flag set above reaches the live Pager only through a new
        // PagingSource. Room invalidates the current one only when this rebuild changed
        // a row, and it often changes none: mode NONE writes nothing, and a REPLACE or
        // SEED_MISSING of a wallet with no L1 rows (a shielded-only history; getCount()
        // counts L1 rows only, so every filter change of such a wallet lands here)
        // changes nothing either. Invalidate it explicitly, as the fast path does. When
        // the live Pager is only being created now (the source was Empty), there is no
        // current source or a stale one, and invalidating it is harmless: the factory
        // reads the flag set above either way.
        _currentPagingSource.value?.invalidate()
    }

    private fun groupEntriesOf(wrappers: Collection<TransactionWrapper>): List<TxGroupCacheEntry> =
        wrappers.flatMap { wrapper ->
            val type = when (wrapper) {
                is CoinJoinMixingTxSet     -> TxGroupCacheEntry.TYPE_COINJOIN
                else                       -> TxGroupCacheEntry.TYPE_SINGLE
            }
            wrapper.transactions.values
                .sortedBy { it.updateTimeMillis }
                .mapIndexed { index, tx ->
                    TxGroupCacheEntry(
                        groupId     = wrapper.id,
                        txId        = tx.txId,
                        wrapperType = type,
                        groupDate   = wrapper.groupDate.toString(),
                        sortOrder   = index
                    )
                }
        }

    private suspend fun initializeFactoriesFromCache(wallet: WalletEx) {
        val t0 = System.currentTimeMillis()
        val cjFactory = CoinJoinTxWrapperFactory(walletData.networkParameters, wallet)

        val today = LocalDate.now().toString()
        val activeEntries = txGroupCacheDao.getActiveGroups(today)
        val byGroup = activeEntries.groupBy { it.groupId }
        val activeWrappers = mutableListOf<TransactionWrapper>()

        for ((groupId, rows) in byGroup) {
            val wrapperType = rows.first().wrapperType
            val txs = rows.sortedBy { it.sortOrder }.mapNotNull { row ->
                try {
                    wallet.getTransaction(Sha256Hash.wrap(row.txId))
                } catch (e: IllegalArgumentException) {
                    log.error("initializeFactoriesFromCache: invalid txId bytes for group {}", groupId, e)
                    null
                }
            }
            if (txs.isEmpty()) continue

            val wrapper = when (wrapperType) {
                TxGroupCacheEntry.TYPE_COINJOIN -> {
                    txs.forEach { cjFactory.tryInclude(it.toTxInfo(wallet, walletData.networkParameters)) }
                    cjFactory.wrappers.find { it.id == groupId }
                }
                else -> null
            }
            wrapper?.let { activeWrappers.add(it) }
        }

        wrappedTransactionList = activeWrappers.sortedByDescending { it.groupDate }
        // Publish the factories only now that hydration has finished. The caller marks
        // RoomLive hydrated for this wallet only after this function returns, so a
        // cancellation before this point leaves both untouched for the next emission to retry.
        coinJoinWrapperFactory = cjFactory
        log.info("initializeFactoriesFromCache: {} active groups loaded in {}ms",
            byGroup.size, System.currentTimeMillis() - t0)
    }

    private suspend fun loadWrapperOnDemand(groupId: String, wrapperType: String): TransactionWrapper? {
        val wallet = walletData.wallet ?: return null
        // Fall back to lazily built factories when none are published yet (e.g. the metadata
        // flow fires before rebuildWrappedList / initializeFactoriesFromCache has run). They
        // stay local to this call and are never published: only a hydrating path
        // (rebuildWrappedList, initializeFactoriesFromCache) may publish a factory, because
        // incremental callers group against the published one and a lazy factory has not
        // scanned the full active-group set. Each caller dedupes groups within a call, so a
        // per-call factory loses nothing.
        val cjFactory = coinJoinWrapperFactory ?: CoinJoinTxWrapperFactory(walletData.networkParameters, wallet as WalletEx)

        val entries = txGroupCacheDao.getGroupEntries(groupId)
        val txs = entries.sortedBy { it.sortOrder }.mapNotNull { row ->
            try {
                wallet.getTransaction(Sha256Hash.wrap(row.txId))
            } catch (e: IllegalArgumentException) {
                log.error("loadWrapperOnDemand: invalid txId bytes for group {}", groupId, e)
                null
            }
        }
        if (txs.isEmpty()) return null

        val wrapper = when (wrapperType) {
            TxGroupCacheEntry.TYPE_COINJOIN -> {
                txs.forEach { cjFactory.tryInclude(it.toTxInfo(wallet, walletData.networkParameters)) }
                cjFactory.wrappers.find { it.id == groupId }
            }
            else -> txs.firstOrNull()?.let { createSingleTxWrapper(it) }
        } ?: return null

        if (wrappedTransactionList.none { it.id == wrapper.id }) {
            wrappedTransactionList = (wrappedTransactionList + wrapper)
                .sortedByDescending { it.groupDate }
        }
        return wrapper
    }

    private suspend fun updateWrappedListForTransactions(txs: List<Transaction>) {
        val bag = walletData.transactionBag
        val params = walletData.networkParameters
        val txIdToWrapper = HashMap<String, TransactionWrapper>(wrappedTransactionList.size * 4)
        wrappedTransactionList.forEach { wrapper ->
            wrapper.transactions.keys.forEach { txId ->
                txIdToWrapper[txId] = wrapper
            }
        }

        val mutableList = wrappedTransactionList.toMutableList()
        val affectedWrappers = mutableSetOf<TransactionWrapper>()
        val unknownTxs = mutableListOf<Transaction>()

        for (tx in txs) {
            val existing = txIdToWrapper[tx.txId.toString()]
            if (existing != null) {
                existing.transactions[tx.txId.toString()] = tx.toTxInfo(bag, params)
                affectedWrappers.add(existing)
            } else {
                unknownTxs.add(tx)
            }
        }

        if (unknownTxs.isNotEmpty()) {
            val unknownKeys = unknownTxs.map { it.txId.toString() }
            val cachedByTxId = unknownKeys.chunked(500)
                .flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                .associateBy { it.txId }
            val loadedById = mutableList.associateByTo(HashMap()) { it.id }

            for (tx in unknownTxs) {
                val txKey = tx.txId.toString()
                val cacheEntry = cachedByTxId[txKey]

                if (cacheEntry != null) {
                    val wrapper = loadedById[cacheEntry.groupId]
                        ?: loadWrapperOnDemand(cacheEntry.groupId, cacheEntry.wrapperType)
                            ?.also { loadedById[it.id] = it }
                    if (wrapper != null) {
                        wrapper.transactions[tx.txId.toString()] = tx.toTxInfo(bag, params)
                        affectedWrappers.add(wrapper)
                        if (mutableList.none { it.id == wrapper.id }) {
                            mutableList.add(wrapper)
                        }
                        continue
                    }
                }

                var added = false

                val txInfo = tx.toTxInfo(bag, params)
                val (cjIncluded, cjWrapper) = coinJoinWrapperFactory?.tryInclude(txInfo) ?: (false to null)
                if (cjIncluded && cjWrapper != null) {
                    if (mutableList.none { it.id == cjWrapper.id }) {
                        mutableList.add(cjWrapper)
                    }
                    affectedWrappers.add(cjWrapper)
                    added = true
                }

                if (!added) {
                    val wrapper = createSingleTxWrapper(tx)
                    affectedWrappers.add(wrapper)
                    mutableList.add(wrapper)
                }
            }
        }

        if (mutableList.size != wrappedTransactionList.size) {
            mutableList.sortByDescending { it.groupDate }
        }
        wrappedTransactionList = mutableList

        if (affectedWrappers.isEmpty()) return

        // The wrapper list and group cache still follow dashj, for the row
        // click-through; the display rows are the SDK's after the cutover, so they are
        // not even rendered then. That includes the failed-transaction marking, which
        // only dashj can supply: the held wallet hears of a dead or conflicting
        // transaction only under the dashj sync diagnostic, and the SDK display path
        // has no error state yet.
        val dashjWritesRows = dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())
        val displayEntries = if (!dashjWritesRows) emptyList() else affectedWrappers.map { wrapper ->
            val txId = wrapper.transactions.keys.first()
            val row = TransactionRowView.fromTransactionWrapper(
                wrapper, walletData.transactionBag, Constants.CONTEXT,
                contact = contactsByTxId[txId],
                metadata = metadata[TxId.wrap(txId)],
                chainLockBlockHeight = chainLockBlockHeight
            )
            TxDisplayCacheEntry.fromTransactionRowView(
                row,
                walletApplication,
                computeFilterFlags(wrapper),
                metadata[TxId.wrap(txId)]?.customIconId?.toString()
            )
        }
        val groupEntries = affectedWrappers.flatMap { wrapper ->
            val type = when (wrapper) {
                is CoinJoinMixingTxSet     -> TxGroupCacheEntry.TYPE_COINJOIN
                else                       -> TxGroupCacheEntry.TYPE_SINGLE
            }
            wrapper.transactions.values
                .sortedBy { it.updateTimeMillis }
                .mapIndexed { index, tx ->
                    TxGroupCacheEntry(
                        groupId     = wrapper.id,
                        txId        = tx.txId,
                        wrapperType = type,
                        groupDate   = wrapper.groupDate.toString(),
                        sortOrder   = index
                    )
                }
        }
        // Memberships follow the rows: after the cutover dashj writes neither. Its
        // grouping heuristic can take a bridged SDK payment for a mixing
        // transaction, and a membership without its group row would hide that
        // payment from the SDK pass.
        //
        // Ownership is checked again and both writes are made under the row-write
        // lock: the check above was made before this batch suspended, the cutover can
        // commit meanwhile, and a whole row or a membership written after that would
        // undo, or hide a transaction from, what the SDK pass wrote.
        if (dashjWritesRows) {
            displayCacheRefreshBus.rowWrites.withLock {
                if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return@withLock
                if (displayEntries.isNotEmpty()) {
                    val beforeCount = txDisplayCacheDao.getCount()
                    // Never regress an SDK-stamped row: mid-rescan the dashj wrapper computes a
                    // "Received +change"/no-contact misread for a contact send the SDK already
                    // corrected — merge so contact identity and direction/shape are preserved.
                    txDisplayCacheDao.insertAll(mergeAllPreservingSdkStamped(displayEntries))
                    titleRefundsAfterDashjWrite()
                    val afterCount = txDisplayCacheDao.getCount()
                    if (afterCount != beforeCount) {
                        log.info(
                            "updateWrappedList: {} batch txs → {} affected wrappers | display {} → {} rows",
                            txs.size, affectedWrappers.size, beforeCount, afterCount
                        )
                    }
                }
                txGroupCacheDao.insertAll(groupEntries)
            }
        }

        if (unknownTxs.isNotEmpty()) {
            resolveContactsForTransactions(unknownTxs, affectedWrappers)
        }
    }

    private suspend fun resolveAllContacts() {
        if (contacts.isEmpty()) return
        if (!identityRepo.hasBlockchainIdentity) return

        val txsToResolve = wrappedTransactionList
            .map { it.transactions.values.first() }
            .filter { tx ->
                !tx.isEntirelySelf &&
                    tx.groupDate >= minContactCreatedDate &&
                    contactsByTxId[tx.txId] == null
            }

        if (txsToResolve.isEmpty()) return

        // Snapshot contacts before entering the parallel IO section so that IO threads
        // read an immutable map reference rather than the mutable serviceScope field.
        val contactsSnapshot = contacts
        val resolved = coroutineScope {
            txsToResolve
                .map { tx ->
                    async(Dispatchers.IO) {
                        try {
                            identityRepo.blockchainIdentity?.getContactForTransaction(tx.dashjTx)?.let { id ->
                                contactsSnapshot[id]?.let { profile -> tx.txId to profile }
                            }
                        } catch (e: Exception) {
                            log.warn("failed to resolve contact for tx {}: {}", tx.txId, e.message)
                            null
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()
                .toMap()
        }

        if (resolved.isNotEmpty()) {
            contactsByTxId = contactsByTxId + resolved
            _currentPagingSource.value?.invalidate()
            log.info("resolveAllContacts: resolved {} contacts for {} candidates", resolved.size, txsToResolve.size)

            val updatedEntries = wrappedTransactionList
                .filter { wrapper -> resolved.containsKey(wrapper.transactions.keys.first().toString()) }
                .map { wrapper ->
                    val txId = wrapper.transactions.keys.first()
                    val row = TransactionRowView.fromTransactionWrapper(
                        wrapper,
                        walletData.transactionBag,
                        Constants.CONTEXT,
                        contact = contactsByTxId[txId],
                        metadata = metadata[TxId.wrap(txId)],
                        chainLockBlockHeight = chainLockBlockHeight
                    )
                    TxDisplayCacheEntry.fromTransactionRowView(
                        row,
                        walletApplication,
                        computeFilterFlags(wrapper),
                        metadata[TxId.wrap(txId)]?.customIconId?.toString()
                    )
                }
            // After the cutover the SDK resolver attributes the row
            // ([CutoverUiDataService.requestContactReResolution]).
            if (updatedEntries.isNotEmpty()) {
                // Attach the freshly-resolved contact but never regress the SDK-stamped
                // value/direction/status of an already-corrected row (the dashj wrapper
                // misreads an SDK contact send as "Received +change").
                writeDashjRowsIfOwned(updatedEntries)
            }
        }
    }

    private suspend fun resolveContactsForTransactions(
        newTxs: List<Transaction>,
        affectedWrappers: Set<TransactionWrapper>
    ) {
        if (contacts.isEmpty() || !identityRepo.hasBlockchainIdentity) return

        val txsToResolve = newTxs.filter { tx ->
            !tx.isEntirelySelf(walletData.transactionBag) &&
                tx.updateTime
                    .toInstant()
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate() >= minContactCreatedDate &&
                contactsByTxId[tx.txId.toString()] == null
        }
        if (txsToResolve.isEmpty()) return

        // Snapshot contacts before entering the parallel IO section so that IO threads
        // read an immutable map reference rather than the mutable serviceScope field.
        val contactsSnapshot = contacts
        val resolved = coroutineScope {
            txsToResolve
                .map { tx ->
                    async(Dispatchers.IO) {
                        try {
                            identityRepo.blockchainIdentity?.getContactForTransaction(tx)
                                ?.let { id ->
                                    contactsSnapshot[id]?.let { profile ->
                                        tx.txId.toString() to profile
                                    }
                                }
                        } catch (e: Exception) {
                            log.warn(
                                "failed to resolve contact for new tx {}: {}",
                                tx.txId,
                                e.message
                            )
                            null
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()
                .toMap()
        }
        if (resolved.isEmpty()) return

        contactsByTxId = contactsByTxId + resolved
        _currentPagingSource.value?.invalidate()

        val updatedEntries = affectedWrappers
            .filter { wrapper ->
                resolved.containsKey(wrapper.transactions.keys.first().toString())
            }
            .map { wrapper ->
                val txId = wrapper.transactions.keys.first()
                val row = TransactionRowView.fromTransactionWrapper(
                    wrapper,
                    walletData.transactionBag,
                    Constants.CONTEXT,
                    contact = contactsByTxId[txId],
                    metadata = metadata[TxId.wrap(txId)],
                    chainLockBlockHeight = chainLockBlockHeight
                )
                TxDisplayCacheEntry.fromTransactionRowView(
                    row,
                    walletApplication,
                    computeFilterFlags(wrapper),
                    metadata[TxId.wrap(txId)]?.customIconId?.toString()
                )
            }
        if (updatedEntries.isNotEmpty()) {
            // Same preserve-merge as resolveAllContacts: attach the contact, keep the
            // SDK-stamped shape.
            writeDashjRowsIfOwned(updatedEntries)
        }
    }

    /**
     * Merge and write dashj-rendered [entries], if dashj still owns the rows. The
     * ownership check, the read of the current rows (the merge) and the write are
     * one step under the row-write lock: a check made before the caller suspended
     * says nothing once the cutover has committed, and a whole row written after
     * it would undo what the SDK pass wrote.
     */
    private suspend fun writeDashjRowsIfOwned(entries: List<TxDisplayCacheEntry>) {
        displayCacheRefreshBus.rowWrites.withLock {
            if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return@withLock
            txDisplayCacheDao.insertAll(mergeAllPreservingSdkStamped(entries))
            titleRefundsAfterDashjWrite()
        }
    }

    private fun createSingleTxWrapper(tx: Transaction): TransactionWrapper = object : TransactionWrapper {
        private val txInfo = tx.toTxInfo(walletData.transactionBag, walletData.networkParameters)
        override val id           = tx.txId.toString()
        override val transactions = hashMapOf(txInfo.txId to txInfo)
        override val groupDate    = txInfo.groupDate
        override fun tryInclude(tx: org.dash.wallet.common.transactions.TxInfo) = tx.txId == txInfo.txId
        override fun getValue() = org.dash.wallet.common.money.Dash(txInfo.netValueDuffs)
    }

    /**
     * Non-blocking lookup of the merchant/service icon bitmap for a cached row, using the
     * in-memory [metadata] map (already-decoded bitmaps). Returns null for rows without a
     * custom icon — the common case — so the static [iconType] drawable is used instead.
     * Safe to call from the Paging `map` lambda (no suspension, no disk I/O).
     *
     * Deliberately does NOT gate on [TxDisplayCacheEntry.customIconId]: rows cached by a
     * prior app version (or before the 19→20 migration) have a null column, but the bitmap
     * is still available here from the live metadata map, so existing gift card rows show
     * their merchant logo immediately on the live path without waiting for a rewrite or
     * rebuild. `metadata.icon` is only non-null for gift cards, so grouped/plain rows stay
     * unaffected; group rows whose rowId is not a tx hash simply fail the wrap and return null.
     */
    private fun iconBitmapForEntry(entry: TxDisplayCacheEntry): Bitmap? {
        val txId = try {
            TxId.wrap(entry.rowId)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val meta = metadata[txId] ?: return null
        // Real merchant logo, when present.
        meta.icon?.let { return it }
        // DashSpend gift card with no merchant logo → generate a full-name icon from the
        // merchant name (meta.title) instead of falling back to the static gift card icon.
        if (ServiceName.isDashSpend(meta.service) && !meta.title.isNullOrBlank()) {
            return generatedMerchantIcon(meta.title!!)
        }
        return null
    }

    /** Cache of generated full-name merchant icons, keyed by merchant name. */
    private val generatedMerchantIcons = ConcurrentHashMap<String, Bitmap>()

    /**
     * Returns a generated full-name icon for [merchantName], created once and cached.
     * Used for gift card transactions whose merchant has no logo.
     */
    private fun generatedMerchantIcon(merchantName: String): Bitmap =
        generatedMerchantIcons.computeIfAbsent(merchantName) {
            val sizePx = walletApplication.resources.getDimensionPixelSize(R.dimen.transaction_icon_size)
            merchantNameBitmap(walletApplication, it, sizePx)
        }

    /**
     * Cold-start variant: prefers the in-memory bitmap, then falls back to reading the
     * `icon_bitmaps` table directly (the metadata flow may not have populated [metadata]
     * yet when the fast-startup cache is first rendered).
     */
    private suspend fun iconBitmapForEntryCold(entry: TxDisplayCacheEntry): Bitmap? {
        iconBitmapForEntry(entry)?.let { return it }
        val iconId = entry.customIconId ?: return null
        return try {
            metadataProvider.getIcon(TxId.wrap(iconId))
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * Merge a dashj-rebuilt display [entry] over the [existing] cached row so the
     * rebuild can never REGRESS SDK-stamped state (mirrors the metadata-flow
     * preserve-guard, factored for the live-tx and contact-resolution writers).
     *
     * Post-cutover / post-restore, [CutoverUiDataService] corrects contact rows to
     * their authoritative shape (engine signed net → SENT −0.1 with the contact
     * identity), but the dashj-side writers here rebuild the same rowIds from the
     * dashj wrapper, which mid-rescan (inputs not yet connected) or for an
     * SDK-only tx computes a "Received +change" misread with no contact — on
     * device this flip-flopped a corrected SENT contact row back to a bare green
     * RECEIVED arrow until the next SDK pass (≤60s). Guards, all idempotent:
     *  - an existing service classification is kept (same as the metadata guard);
     *  - a degenerate rebuild (value 0 while the cached row holds a real value)
     *    keeps the cached value, and a null rate never clears a stamped rate;
     *  - contact attribution is never DROPPED: a rebuild without a contact keeps
     *    the cached contact columns;
     *  - the display SHAPE (value/icon/title/status/filter bucket) of a row
     *    carrying a contact identity is frozen ENTIRELY against this rebuild
     *    (not just on a direction flip: on-device a same-direction rebuild
     *    rewrote a contact send's −0.4 to −260, dashj's fee-only misread of a
     *    friendship payment). Only same-direction status PROGRESS passes
     *    through ("Sending"→"Sent", clearing a stale secondary status);
     *    degenerate rebuilds freeze the same way. Non-contact, non-degenerate
     *    rows pass through unchanged, so pre-cutover behaviour is untouched.
     */
    private fun mergePreservingSdkStamped(
        entry: TxDisplayCacheEntry,
        existing: TxDisplayCacheEntry?
    ): TxDisplayCacheEntry = mergeDisplayEntryPreservingSdkStamped(
        entry = entry,
        existing = existing,
        sendingTitle = walletApplication.getString(R.string.transaction_row_status_sending),
        sentTitle = walletApplication.getString(R.string.transaction_row_status_sent)
    )

    /** Batch [mergePreservingSdkStamped] over [entries] with one Room read for the existing rows. */
    private suspend fun mergeAllPreservingSdkStamped(
        entries: List<TxDisplayCacheEntry>
    ): List<TxDisplayCacheEntry> {
        if (entries.isEmpty()) return entries
        // Chunked: SQLite's IN-clause variable cap is 999 and rescan batches can be large.
        val existingByRowId = HashMap<String, TxDisplayCacheEntry>(entries.size)
        for (chunk in entries.map { it.rowId }.chunked(500)) {
            txDisplayCacheDao.getEntriesByIds(chunk).forEach { existingByRowId[it.rowId] = it }
        }
        return entries.map { mergePreservingSdkStamped(it, existingByRowId[it.rowId]) }
    }

    /**
     * Re-apply the swap decoration to every already-cached row whose txid has a
     * `swap_orders` record, from [snapshot] (the presentable metadata, which carries the
     * joined order). See [planSwapRowDecorations] for why this is derived from the order
     * rather than from a re-render of the transaction, and for the on-device latch it fixes.
     *
     * Cheap and idempotent: one Room read over the swap txids only (a handful), and a write
     * only for rows that actually differ — a settled swap row costs one query per trigger.
     */
    private suspend fun reconcileSwapRows() {
        if (metadata.values.none { it.swapOrder != null }) return
        // Chunked like every other reader here: SQLite's IN-clause variable cap is 999 and
        // a heavy DEX user's swap count is unbounded.
        val existingByRowId = HashMap<String, TxDisplayCacheEntry>()
        // Read and write under the row-write lock: this upserts whole rows, so an SDK
        // write in between would be undone by the rows read here. The metadata is
        // read inside it too, so of two concurrent passes the later one always
        // decorates from the newer snapshot.
        val decorated = displayCacheRefreshBus.rowWrites.withLock {
            val swapMetadata = metadata.values.filter { it.swapOrder != null }
            for (chunk in swapMetadata.map { it.txId.toString() }.chunked(500)) {
                txDisplayCacheDao.getEntriesByIds(chunk).forEach { existingByRowId[it.rowId] = it }
            }
            planSwapRowDecorations(swapMetadata, existingByRowId) { order ->
                walletApplication.getString(
                    TransactionRowView.swapTitleRes(order.status),
                    order.fromAsset,
                    order.toAsset
                )
            }.also { if (it.isNotEmpty()) txDisplayCacheDao.insertAll(it) }
        }
        if (decorated.isEmpty()) return
        // Same belt-and-suspenders as the rest of this service: Room's InvalidationTracker
        // can miss an upsert on-device, and a swap row that is already correct in the table
        // but stale on screen is the very symptom this reconciler exists to end.
        _currentPagingSource.value?.invalidate()
        log.info(
            "swap row reconcile: re-decorated {} of {} swap row(s) from swap_orders ({})",
            decorated.size,
            existingByRowId.size,
            decorated.joinToString { "${it.rowId.take(8)}→${it.title}" }
        )
    }

    /** Titles the rows of gift card refunds ([GiftCardRefundReconciler]). */
    private suspend fun reconcileRefundRows() {
        if (giftCardRefunds.titleRows(::refundRowTitle, receivedRowTitle())) {
            _currentPagingSource.value?.invalidate()
        }
    }

    /**
     * The same for rows dashj has just written: they are rendered from the transaction, which doesn't know it
     * is a refund. Call it in the same hold of the row-write lock as the write.
     */
    private suspend fun titleRefundsAfterDashjWrite() {
        val titled = reconcileSafely("refund rows") {
            giftCardRefunds.titleRowsLocked(::refundRowTitle, receivedRowTitle())
        }
        if (!titled) metadataRetry.schedule()
    }

    private fun refundRowTitle(merchant: String?): String =
        walletApplication.getString(TransactionRowView.refundTitleRes(merchant), merchant ?: "")

    private fun receivedRowTitle(): String =
        walletApplication.getString(R.string.transaction_row_status_received)

    /**
     * Re-apply the gift-card decoration to every already-cached row whose txid has
     * DashSpend metadata in [snapshot]. See [planGiftCardRowDecorations]. One Room
     * read over the gift-card txids, and a write only for rows that differ.
     */
    private suspend fun reconcileGiftCardRows() {
        if (metadata.values.none { ServiceName.isDashSpend(it.service) }) return
        // Read, plan and write under the row-write lock, from the metadata as it is
        // inside the lock: the metadata observer and the refresh bus both call this,
        // and a pass holding an older snapshot (no merchant name yet) must not write
        // its title over a newer pass's. Each write is still a targeted update of the
        // decoration columns.
        val decorated = displayCacheRefreshBus.rowWrites.withLock {
            val giftCardMetadata = metadata.values.filter { ServiceName.isDashSpend(it.service) }
            val existingByRowId = HashMap<String, TxDisplayCacheEntry>(giftCardMetadata.size)
            for (chunk in giftCardMetadata.map { it.txId.toString() }.chunked(500)) {
                txDisplayCacheDao.getEntriesByIds(chunk).forEach { existingByRowId[it.rowId] = it }
            }
            planGiftCardRowDecorations(giftCardMetadata, existingByRowId) { merchant ->
                walletApplication.getString(TransactionRowView.giftCardTitleRes(merchant), merchant ?: "")
            }.onEach { row ->
                txDisplayCacheDao.updateGiftCardDecoration(
                    rowId = row.rowId,
                    title = row.title,
                    iconType = row.iconType,
                    iconBgType = row.iconBgType,
                    service = row.service,
                    addFlags = GIFT_CARD_ROW_FLAGS
                )
            }
        }
        if (decorated.isEmpty()) return
        _currentPagingSource.value?.invalidate()
        log.info(
            "gift card row reconcile: re-decorated {} gift card row(s): {}",
            decorated.size,
            decorated.take(8).joinToString { it.rowId.take(8) }
        )
    }

    /**
     * Give mixing group rows the memo of their first member
     * ([planGroupMemoUpdates]). After the cutover only; before it the dashj rebuild
     * renders the group row.
     *
     * Every group is reconciled when the number of groups has changed since the
     * last pass: a memo can arrive before the SDK pass has created the group row,
     * and the metadata diff that carried it is not seen again. Otherwise only the
     * groups whose first member is among [changedTxIds] are, so a write signal for
     * an unrelated transaction costs one count query.
     */
    private suspend fun reconcileGroupMemos(changedTxIds: Set<String>?) {
        if (dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return
        val changed = try {
            displayCacheRefreshBus.rowWrites.withLock {
                val groupCount = txGroupCacheDao.getCoinJoinGroupIds().size
                val firstMembers = when {
                    groupCount != groupMemosReconciledForGroupCount -> txGroupCacheDao.getFirstGroupMembers()
                    changedTxIds.isNullOrEmpty() -> emptyList()
                    else -> changedTxIds.chunked(500).flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                }
                val memos = planGroupMemoUpdates(firstMembers) { txId -> metadata[TxId.wrap(txId)]?.memo ?: "" }
                val rows = memos.keys.chunked(500).flatMap { txDisplayCacheDao.getEntriesByIds(it) }
                // A memo whose group row does not exist yet (the SDK pass, or the
                // seed, has not written it) is not delivered again either.
                val present = rows.mapTo(HashSet()) { it.rowId }
                var missed = memos.any { (groupId, memo) -> memo.isNotEmpty() && groupId !in present }
                val written = rows.count { row ->
                    val memo = memos.getValue(row.rowId)
                    if (memo == row.comment) return@count false
                    val updated = txDisplayCacheDao.updateComment(row.rowId, memo) > 0
                    if (!updated) missed = true
                    updated
                }
                // A write that did not land leaves the marker unset, so the next
                // trigger looks at every group again.
                groupMemosReconciledForGroupCount = if (missed) -1 else groupCount
                written
            }
        } catch (e: Exception) {
            // The metadata change that named this group is not delivered again and the
            // group count has not changed: without this the failed memo would never be
            // retried. Unset the marker so the next trigger looks at every group.
            groupMemosReconciledForGroupCount = -1
            throw e
        }
        if (changed > 0) _currentPagingSource.value?.invalidate()
    }

    /** A diagnostic count for a log line: -1 when the read fails, never an exception. */
    private suspend fun countOrUnknown(read: suspend () -> Int): Int = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        -1
    }

    /**
     * Run one decoration reconciler so that its failure does not end the observer
     * it runs in: the `catch` of those flows completes the subscription, and no
     * later metadata emission or write signal would reach the history again. A
     * failed reconcile is retried on the next trigger: false is returned for the
     * caller to arrange one, since a settled wallet may never produce another.
     */
    private suspend fun reconcileSafely(what: String, block: suspend () -> Unit): Boolean =
        try {
            block()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("{} reconcile failed; retried on the next trigger", what, e)
            false
        }

    private fun computeFilterFlags(wrapper: TransactionWrapper): Int {
        if (wrapper is CoinJoinMixingTxSet) return dashjFilterFlags(isCoinJoinSet = true)
        val bag = walletData.transactionBag
        val txs = wrapper.transactions.values.map { it.dashjTx }
        val firstTxId = wrapper.transactions.keys.first()
        return dashjFilterFlags(
            isCoinJoinSet = false,
            anySent = txs.any { TxDirectionFilter(TxDirection.SENT, bag).matches(it) },
            anyReceived = txs.any { TxDirectionFilter(TxDirection.RECEIVED, bag).matches(it) },
            isGiftCard = ServiceName.isDashSpend(metadata[TxId.wrap(firstTxId)]?.service),
            special = dashjSpecialCategory(txs)
        )
    }

    /**
     * Give the cached rows of the held dashj wallet's coinbase and masternode special
     * transactions their Rewards / Masternode category ([planLegacyCategoryReflag]) — the
     * pre-cutover half of the schema-25 re-flag (see [de.schildbach.wallet.database.AppDatabaseMigrations.migration24to25]).
     * Rows written before the categories existed keep their old flags until something
     * rewrites them, and the warm-cache start never does. Runs once per wallet load,
     * off the main thread (the single-threaded IO [serviceScope]), only while dashj owns
     * the rows. Flags only, each row by compare-and-set; a row that is not cached, or that
     * another writer changed meanwhile, keeps its flags (the next load retries). Idempotent:
     * once the rows carry their category nothing is written. Fails closed: an unreadable
     * cutover state counts as committed (no write), and any read failure writes nothing.
     */
    private suspend fun reflagLegacyDashjRows(wallet: org.bitcoinj.wallet.Wallet) {
        if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return
        val specialByTxId = HashMap<String, Int>()
        // Dead (double-spent / conflicted) transactions included: the cache is built from
        // the same set (wrapAllTransactions reads getTransactions(true)) and keeps their
        // rows as error rows, so they need their category too.
        for (tx in wallet.getTransactions(true)) {
            val category = dashjSpecialCategory(listOf(tx))
            if (category != 0) specialByTxId[tx.txId.toString()] = category
        }
        if (specialByTxId.isEmpty()) return
        var changed = 0
        displayCacheRefreshBus.rowWrites.withLock {
            if (!dashjMayWriteDisplayRows(cutoverCommittedOrUnknown())) return@withLock
            val existing = HashMap<String, TxDisplayCacheEntry>()
            for (chunk in specialByTxId.keys.toList().chunked(500)) {
                txDisplayCacheDao.getEntriesByIds(chunk).forEach { existing[it.rowId] = it }
            }
            for (update in planLegacyCategoryReflag(existing, specialByTxId)) {
                changed += txDisplayCacheDao.updateFilterFlagsIfUnchanged(
                    update.rowId, update.expectedFlags, update.newFlags
                )
            }
        }
        if (changed > 0) {
            log.info("legacy filter re-flag: {} coinbase/masternode row(s) took their category", changed)
            _currentPagingSource.value?.invalidate()
        }
    }

    @VisibleForTesting
    fun close() {
        serviceScope.cancel()
    }
}

/**
 * PURE planner for the SWAP DECORATION of already-cached display rows — the
 * host-testable core of [TxDisplayCacheService.reconcileSwapRows].
 *
 * A swap row's decoration (convert icon on the orange halo, "Conversion …"/"Converted …"
 * title, [TxDisplayCacheEntry.swapStatus] for the row chip) is derived ENTIRELY from the
 * `swap_orders` record keyed by txid — exactly like the transaction-details screen
 * ([de.schildbach.wallet.ui.TransactionResultViewModel.swapOrder], which observes the
 * order directly). It needs NO dashj transaction, so unlike
 * [TransactionRowView.fromTransaction] this planner can decorate a row for a transaction
 * the held dashj wallet cannot render (an SDK-authored send whose inputs are unconnected,
 * or one it does not hold at all).
 *
 * That independence is the fix for the verified on-device latch (2026-08-07 Maya field
 * test): a Maya/SwapKit MAX sell's row was authored by the SDK writer
 * ([de.schildbach.wallet.service.platform.sdk.CutoverUiDataService]) which knows nothing
 * about swap orders, so it stayed titled "Sending" — permanently, because the SDK record's
 * `context` never advanced past mempool AND because the only writer that DID know about
 * the swap (the metadata flow) fires on a metadata DIFF and had already consumed the one
 * that mattered. Re-deriving the decoration from `swap_orders` on every metadata emission
 * and every display-cache write signal converges regardless of which writer authored the row.
 *
 * Idempotent by construction: a row that already matches is not returned, so a settled
 * swap row produces no write on any later pass. Only the decoration fields are touched —
 * value, exchange rate, contact identity, memo, time and the filter bucket are preserved,
 * since this planner has no authority over them.
 *
 * @param swapMetadata presentable metadata whose [PresentableTxMetadata.swapOrder] is set.
 * @param resolveTitle resolves an order to its row title; supply
 *        [TransactionRowView.swapTitleRes] formatted with the order's assets so this
 *        planner and the renderer can never disagree.
 */
internal fun planSwapRowDecorations(
    swapMetadata: Collection<PresentableTxMetadata>,
    existingByRowId: Map<String, TxDisplayCacheEntry>,
    resolveTitle: (SwapOrder) -> String
): List<TxDisplayCacheEntry> = swapMetadata.mapNotNull { meta ->
    val order = meta.swapOrder ?: return@mapNotNull null
    // Only rows the cache already displays are decorated. A swap whose row does not exist
    // yet is left to whichever writer authors it first; that write signals the refresh bus,
    // which brings us straight back here with the row present.
    val existing = existingByRowId[meta.txId.toString()] ?: return@mapNotNull null
    val decorated = existing.copy(
        title = resolveTitle(order),
        iconType = TxDisplayCacheEntry.ICON_CONVERT,
        iconBgType = TxDisplayCacheEntry.BG_ORANGE,
        // A swap row's live state is the chip fed by swapStatus ("Processing"/"Refunded"/
        // "Failed" — see TransactionAdapter.setSwapStatus), never a secondary status line;
        // this also clears the stale "Processing"/"Confirming" a plain-send writer stamped.
        statusText = "",
        // Keep an already-classified service when this metadata row carries none, so the
        // decoration cannot un-classify a row (the service column is what keeps the SDK
        // planner's plain-send re-stamp off this row).
        service = meta.service ?: existing.service,
        swapStatus = order.status.name
    )
    decorated.takeIf { it != existing }
}

/**
 * The Home filter flags of one dashj-era row (pure; [TxDisplayCacheService]'s writer):
 * a CoinJoin mixing set is [TxDisplayCacheEntry.FLAG_COINJOIN] alone; otherwise Sent /
 * Received by direction and a gift card is Gift card + Sent — unless the row is a
 * coinbase or a masternode special tx ([special], from [dashjSpecialCategory]), which
 * belongs to Rewards / Masternode ONLY (dashwallet-ios `categories(of:)`), gift-card bit kept.
 */
internal fun dashjFilterFlags(
    isCoinJoinSet: Boolean,
    anySent: Boolean = false,
    anyReceived: Boolean = false,
    isGiftCard: Boolean = false,
    special: Int = 0
): Int {
    if (isCoinJoinSet) return TxDisplayCacheEntry.FLAG_COINJOIN
    var flags = 0
    if (anySent) flags = flags or TxDisplayCacheEntry.FLAG_SENT
    if (anyReceived) flags = flags or TxDisplayCacheEntry.FLAG_RECEIVED
    if (isGiftCard) flags = flags or GIFT_CARD_ROW_FLAGS
    return if (special != 0) TxDisplayCacheEntry.withExclusiveCategories(flags, special) else flags
}

/** Whether a dashj transaction type is a masternode special tx (ProRegTx, ProUpServTx, ProUpRegTx, ProUpRevTx). */
internal fun isMasternodeSpecialTxType(type: Transaction.Type?): Boolean = when (type) {
    Transaction.Type.TRANSACTION_PROVIDER_REGISTER,
    Transaction.Type.TRANSACTION_PROVIDER_UPDATE_SERVICE,
    Transaction.Type.TRANSACTION_PROVIDER_UPDATE_REGISTRAR,
    Transaction.Type.TRANSACTION_PROVIDER_UPDATE_REVOKE -> true
    else -> false
}

/**
 * The exclusive category of a row's dashj transactions: [TxDisplayCacheEntry.FLAG_REWARDS]
 * when every one is a coinbase, [TxDisplayCacheEntry.FLAG_MASTERNODE] when every one is a
 * masternode special tx, else 0 (the row's direction decides).
 */
internal fun dashjSpecialCategory(txs: Collection<Transaction>): Int = when {
    txs.isEmpty() -> 0
    txs.all { it.isCoinBase || it.type == Transaction.Type.TRANSACTION_COINBASE } -> TxDisplayCacheEntry.FLAG_REWARDS
    txs.all { isMasternodeSpecialTxType(it.type) } -> TxDisplayCacheEntry.FLAG_MASTERNODE
    else -> 0
}

/** One flags-only re-flag of [planLegacyCategoryReflag]: [rowId] from [expectedFlags] to [newFlags]. */
internal data class FilterFlagsUpdate(val rowId: String, val expectedFlags: Int, val newFlags: Int)

/**
 * The flags-only updates that give cached rows their exclusive category (pure):
 * [specialByTxId] maps a txid to its [dashjSpecialCategory]; only rows present in
 * [existingByRowId] (keyed by txid) whose flags differ are returned. A missing row is
 * left alone (nothing to fix, or not readable: fail closed).
 */
internal fun planLegacyCategoryReflag(
    existingByRowId: Map<String, TxDisplayCacheEntry>,
    specialByTxId: Map<String, Int>
): List<FilterFlagsUpdate> = specialByTxId.mapNotNull { (txId, category) ->
    val row = existingByRowId[txId] ?: return@mapNotNull null
    val flags = TxDisplayCacheEntry.withExclusiveCategories(row.filterFlags, category)
    if (flags == row.filterFlags) null else FilterFlagsUpdate(row.rowId, row.filterFlags, flags)
}

/** The filter flags every gift-card row carries: a purchase is a send. */
internal const val GIFT_CARD_ROW_FLAGS = TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SENT

/**
 * PURE planner for the GIFT-CARD DECORATION of already-cached display rows, the
 * host-testable core of [TxDisplayCacheService.reconcileGiftCardRows].
 *
 * A gift card purchase's decoration (gift-card icon on the orange halo, the
 * "Gift card · merchant" title, the Gift Cards filter flag) comes from its
 * DashSpend metadata alone, the same as [TransactionRowView.fromTransaction]
 * derives it. It needs no dashj transaction, so this planner also reaches a row
 * the SDK writer inserted for a transaction the held dashj wallet does not have
 * (a restored post-cutover wallet), which neither that writer nor
 * [planMetadataRowDecorations] decorates. Like [planSwapRowDecorations] it runs
 * on every metadata emission and every display-cache write signal, so it does
 * not depend on which writer authored the row or on a metadata diff.
 *
 * Only the decoration is touched: value, status, time, rate, memo and contact
 * stay as cached. The filter flags gain the gift-card and sent bits, as
 * [TxDisplayCacheService]'s own flag computation gives a gift-card row. An
 * errored row keeps its error shape and a swap row its swap decoration.
 * Idempotent: a row that already matches is not returned.
 *
 * @param giftCardMetadata presentable metadata whose service is a DashSpend one.
 * @param resolveTitle resolves a merchant name (null when not known yet) to the
 *        row title; supply [TransactionRowView.giftCardTitleRes] formatted with it.
 */
internal fun planGiftCardRowDecorations(
    giftCardMetadata: Collection<PresentableTxMetadata>,
    existingByRowId: Map<String, TxDisplayCacheEntry>,
    resolveTitle: (String?) -> String
): List<TxDisplayCacheEntry> = giftCardMetadata.mapNotNull { meta ->
    if (!ServiceName.isDashSpend(meta.service)) return@mapNotNull null
    val existing = existingByRowId[meta.txId.toString()] ?: return@mapNotNull null
    if (existing.hasErrors || existing.swapStatus != null) return@mapNotNull null
    val decorated = existing.copy(
        title = resolveTitle(meta.title),
        iconType = TxDisplayCacheEntry.ICON_GIFT_CARD,
        iconBgType = TxDisplayCacheEntry.BG_ORANGE,
        service = meta.service,
        filterFlags = existing.filterFlags or GIFT_CARD_ROW_FLAGS
    )
    decorated.takeIf { it != existing }
}

/**
 * PURE planner for the METADATA DECORATION of already-cached display rows whose
 * transaction the held dashj wallet cannot render — the host-testable core of
 * [TxDisplayCacheService]'s wrapperless metadata re-decoration.
 *
 * The metadata-change observer's rebuild path needs a dashj [TransactionWrapper], but on
 * a restored post-cutover device the display rows are SDK-planned and their metadata
 * arrives as "SDK fallback rows" ([WalletTransactionMetadataProvider]) for txs the
 * wallet does not hold — so no wrapper ever resolves and the row could never learn its
 * memo (verified in the field: "platform metadata merged" with zero "row … bound with
 * metadata" renders across whole sessions). Like [planSwapRowDecorations], this planner
 * works off the display-cache row keyed by txid instead.
 *
 * Decoration ONLY, mirroring what the wrapper path's SDK-stamp preserve-guards let
 * metadata drive on such a row: [TxDisplayCacheEntry.comment] (the memo — metadata is
 * its source of truth, so a removed metadata row clears it), [TxDisplayCacheEntry.service]
 * (never un-classified) and [TxDisplayCacheEntry.customIconId] (the merchant/service
 * icon, rendered from live metadata at display time). Value, direction, icon, title,
 * status, time, rate, contact identity and the filter bucket are never touched
 * (a gift card's title, icon and filter flag come from [planGiftCardRowDecorations]).
 * Idempotent: a row that already matches is not returned.
 *
 * Stamping `service` here does NOT opt the row out of the SDK planner's later status
 * transitions: [de.schildbach.wallet.service.platform.sdk.planL1DisplaySync] and
 * [de.schildbach.wallet.service.platform.sdk.planL1InstantLockRowUpdate] treat a
 * service classification as decoration, not as the never-touch rich-row signal —
 * a row decorated while "Sending"/"Processing" still settles on its lock.
 *
 * @param metadataByTxId the CHANGED txids mapped to their new presentable metadata
 *        (null = the metadata row was removed).
 */
internal fun planMetadataRowDecorations(
    metadataByTxId: Map<String, PresentableTxMetadata?>,
    existingByRowId: Map<String, TxDisplayCacheEntry>
): List<TxDisplayCacheEntry> = metadataByTxId.mapNotNull { (txId, meta) ->
    // Only rows the cache already displays are decorated; a row planned LATER is
    // born decorated by the SDK planner's own build-time join.
    val existing = existingByRowId[txId] ?: return@mapNotNull null
    val decorated = existing.copy(
        comment = meta?.memo ?: "",
        service = meta?.service ?: existing.service,
        customIconId = meta?.customIconId?.toString() ?: existing.customIconId
    )
    decorated.takeIf { it != existing }
}

/**
 * PURE merge of a dashj-rebuilt display [entry] over the [existing] cached row —
 * the host-testable core of [TxDisplayCacheService.mergePreservingSdkStamped]
 * (see that method's KDoc for the full rationale). Kept free of Android/Room so
 * the guard's carve-outs can be unit-tested directly.
 *
 * Its callers run only before the cutover ([dashjMayWriteDisplayRows]). The
 * in-memory register of rows the SDK had claimed, which this merge used to
 * consult for non-contact rows, is gone with the writers it guarded against.
 */
internal fun mergeDisplayEntryPreservingSdkStamped(
    entry: TxDisplayCacheEntry,
    existing: TxDisplayCacheEntry?,
    sendingTitle: String,
    sentTitle: String
): TxDisplayCacheEntry {
    existing ?: return entry
    var result = entry
    if (existing.service != null && result.service == null) {
        result = result.copy(
            service      = existing.service,
            iconType     = existing.iconType,
            iconBgType   = existing.iconBgType,
            customIconId = result.customIconId ?: existing.customIconId
        )
    }
    val degenerateRebuild = entry.valueSatoshis == 0L && existing.valueSatoshis != 0L
    if (degenerateRebuild) {
        result = result.copy(valueSatoshis = existing.valueSatoshis)
    }
    if (result.exchangeRateFiatCode == null && existing.exchangeRateFiatCode != null) {
        result = result.copy(
            exchangeRateFiatCode  = existing.exchangeRateFiatCode,
            exchangeRateFiatValue = existing.exchangeRateFiatValue
        )
    }
    if (result.contactUserId == null && existing.contactUserId != null) {
        result = result.copy(
            contactUsername    = existing.contactUsername,
            contactDisplayName = existing.contactDisplayName,
            contactAvatarUrl   = existing.contactAvatarUrl,
            contactUserId      = existing.contactUserId
        )
    }
    // FULL shape freeze for contact/SDK-stamped rows. The previous guard only
    // froze on a SENT↔RECEIVED direction flip or a value-0 rebuild — verified
    // on-device to be full of holes: a contact send of −0.4 was rewritten by
    // this dashj-side path to −260 (fee-only: dashj counts the friendship
    // payment output as watched-own, so its net degenerates to −fee) with the
    // direction UNCHANGED and the value non-zero, so no rule fired and the
    // wrong value persisted. The dashj wrapper can never recompute the
    // authoritative value/direction of an SDK-authored tx (only the SDK's signed
    // wallet net can), so when the existing row carries a contact identity, is
    // registered as SDK-AUTHORITATIVE, or the rebuild is degenerate, NOTHING
    // display-shaping from the rebuild is trusted: value, icon, title, status and
    // filter bucket all stay as cached. The ONLY refresh allowed through is
    // same-direction status PROGRESS — dashj's legitimate job: flipping a
    // "Sending" title to "Sent", and clearing a stale secondary status
    // ("Processing"/"Confirming" → none). dashj may never (re)introduce a
    // secondary status or relabel an SDK-authored title ("Shielded", "Invitation").
    // Pre-cutover a contact row is rebuilt from the SAME dashj computation
    // that produced it, so the freeze is value-identical there (the one
    // deliberate exception: a contact row's "Processing"→"Confirming" text
    // swap no longer flows through these writers — cosmetic only).
    // Rows without contact data, not SDK-registered and non-degenerate are
    // untouched: byte-for-byte pre-cutover behavior.
    // dashj stays AUTHORITATIVE for transaction ERRORS (dead / conflicting /
    // double-spent): the SDK display path has no error concept and the planner carves
    // error rows out of every re-stamp, so a rebuild that newly reports hasErrors must
    // pass through whole — otherwise a failed tx would keep its "Sent" icon and title.
    val newlyErrored = entry.hasErrors && !existing.hasErrors
    val sdkStamped = existing.contactUserId != null
    if (!newlyErrored && (sdkStamped || degenerateRebuild)) {
        val sameDirection = entry.iconType == existing.iconType
        val allowStatusProgress = sameDirection && !degenerateRebuild
        val sendingToSent = allowStatusProgress &&
            existing.title == sendingTitle && entry.title == sentTitle
        val statusCleared = allowStatusProgress &&
            entry.statusText.isEmpty() && existing.statusText.isNotEmpty()
        // The swap decoration (convert icon, "Conversion"/"Converted" title,
        // swapStatus) is METADATA-authoritative — it comes from the swap-orders
        // table the tracking service maintains, not from a dashj recomputation —
        // so it must pass the freeze. The tracker flips PENDING→COMPLETED long
        // after the row was SDK-stamped; freezing the title pinned the row at
        // "Sent"/"Conversion" until a manual cache wipe (home-screen staleness
        // found in the 2026-08-05 Maya field test). Value, exchange rate,
        // contact identity and the filter bucket stay frozen: the dashj rebuild
        // still cannot be trusted for those, swap or not. A rebuild WITHOUT
        // swap metadata (entry.swapStatus == null) never undresses an existing
        // swap row — the freeze keeps the cached shape as before.
        val swapDecorated = entry.swapStatus != null
        result = result.copy(
            valueSatoshis = existing.valueSatoshis,
            iconType      = if (swapDecorated) entry.iconType else existing.iconType,
            iconBgType    = if (swapDecorated) entry.iconBgType else existing.iconBgType,
            title         = if (swapDecorated || sendingToSent) entry.title else existing.title,
            statusText    = if (swapDecorated || statusCleared) entry.statusText else existing.statusText,
            filterFlags   = existing.filterFlags
        )
    }
    return result
}

/**
 * Whether the dashj-side writers may write `tx_display_cache` rows: only before
 * the cutover. After it the SDK store is the source of a row's amount, direction
 * and status ([de.schildbach.wallet.service.platform.sdk.CutoverUiDataService]),
 * and the held dashj wallet, which no longer syncs, can only misread a
 * transaction the SDK built: it values a payment whose input it never saw as
 * its change received, "Processing" (dashpay/dash-wallet#1745). Memo, service
 * tag, merchant icon, swap and gift-card decoration reach the row from the
 * metadata without a dashj transaction ([planMetadataRowDecorations],
 * [planSwapRowDecorations], [planGiftCardRowDecorations]). The manual full
 * rebuild is refused the same way: every SDK send is bridged into the held
 * wallet, so it is not empty, and a rebuild from it would re-render each of them
 * from that incomplete view. The automatic rebuild of an empty cache has its own
 * rule ([dashjRebuildMode]). An unreadable cutover state arrives here as
 * committed (see `cutoverCommittedOrUnknown`).
 */
internal fun dashjMayWriteDisplayRows(cutoverCommitted: Boolean): Boolean = !cutoverCommitted

/**
 * What a collector has finished applying of the maps it is given, so that it can
 * ask what is left to apply. A collector that compares each emission with the
 * previous one loses the changes of an emission it failed to apply: the next
 * emission no longer differs.
 *
 * A failed emission may have applied some of its keys and not others, so a key it
 * started on stays reported, whatever its value becomes, until [markApplied].
 * Not thread-safe: one collector owns it.
 */
internal class AppliedBaseline<K, V> {
    private var applied: Map<K, V> = emptyMap()
    private val started = HashSet<K>()

    /**
     * The keys to apply from [current]: those whose value differs from the applied
     * one, those it no longer has, and those an earlier call returned that were
     * never marked applied.
     */
    fun startApplying(current: Map<K, V>): Set<K> {
        current.forEach { (key, value) -> if (value != applied[key]) started.add(key) }
        applied.keys.forEach { key -> if (key !in current) started.add(key) }
        return started.toSet()
    }

    /** Call when every key [startApplying] returned for [current] has been applied. */
    fun markApplied(current: Map<K, V>) {
        applied = current
        started.clear()
    }
}

/**
 * A signal to run a failed pass again after [delayMillis], for a collector whose
 * inputs will not emit again on their own. The collector combines [ticks] into its
 * inputs and calls [schedule] when a pass fails. Calls made while a tick is already
 * waiting are folded into it. The pass a tick starts works from the inputs as they
 * are then.
 */
internal class RetryTick(private val scope: CoroutineScope, private val delayMillis: Long) {
    private val _ticks = MutableStateFlow(0)
    val ticks: StateFlow<Int> = _ticks.asStateFlow()
    private val lock = Any()
    private var waiting: Job? = null

    fun schedule() = synchronized(lock) {
        if (waiting != null) return@synchronized
        // LAZY, so the job is in `waiting` before its body can clear it.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(delayMillis)
            synchronized(lock) {
                // A cancel() that came after the delay ended still withdraws the tick.
                if (waiting !== coroutineContext[Job]) return@launch
                // Cleared before the tick: a pass it starts that fails schedules the next one.
                waiting = null
                _ticks.value += 1
            }
        }
        waiting = job
        job.start()
    }

    /** Withdraws a tick that is still waiting: the work it was for has succeeded since. */
    fun cancel() = synchronized(lock) {
        waiting?.cancel()
        waiting = null
    }
}

private val collectorLog = LoggerFactory.getLogger("TxDisplayCacheService.collectors")

/**
 * [onEach] for a collector that has to outlive a failed emission: an exception
 * from [action] is logged and the next emission is still handled. Cancellation is
 * rethrown.
 *
 * With `onEach { … }.catch { … }` the first exception ends the collection, and
 * these collectors are launched once per process. A wallet wipe made the metadata
 * collector throw ("Wallet is null"), after which no gift-card title, memo or
 * service icon reached a history row until the app was restarted.
 *
 * The work of the failed emission is not repeated here: [onFailure] is where the
 * caller arranges that ([RetryTick], with [AppliedBaseline] for what is left to do).
 */
internal fun <T> Flow<T>.onEachSurviving(
    what: String,
    onFailure: () -> Unit = {},
    action: suspend (T) -> Unit
): Flow<T> = onEach { value ->
    try {
        action(value)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        collectorLog.error("{} emission failed; the collector keeps running", what, e)
        onFailure()
    }
}

/** What a full rebuild of the history caches from the dashj wallet may write. */
internal enum class DashjRebuildMode {
    /** Before the cutover: both caches are replaced from dashj. */
    REPLACE,

    /** The upgrade launch: rows and memberships the caches lack are added, none replaced. */
    SEED_MISSING,

    /** Nothing: the SDK reconcile fills the caches. */
    NONE
}

/**
 * The mode of the automatic rebuild that runs when the history cache is found
 * empty. Before the cutover dashj owns the caches. After it dashj may fill an
 * empty history once: an install upgraded from a version without the history
 * table commits the cutover on its first launch with that table empty, and the
 * held dashj wallet synced all of that history itself, mixing groups included.
 * That ends with the one-time post-cutover completeness check
 * ([postCutoverCheckDone]), which runs when the SDK's first full sync has
 * finished: from then on the SDK is the only source, and the held wallet also
 * holds SDK sends it cannot value. A fresh or restored wallet's dashj side is
 * empty, so seeding adds nothing there. Pure.
 */
internal fun dashjRebuildMode(cutoverCommitted: Boolean, postCutoverCheckDone: Boolean): DashjRebuildMode = when {
    !cutoverCommitted -> DashjRebuildMode.REPLACE
    !postCutoverCheckDone -> DashjRebuildMode.SEED_MISSING
    else -> DashjRebuildMode.NONE
}

/**
 * The memo each mixing group row takes after a metadata change, by group row
 * id. A transaction inside a group has no display row of its own; the group row
 * shows one member's memo. The dashj render took whichever member its hash map
 * listed first; this takes the first by sort order, the same on every run.
 * [memberships] are the group-cache entries of the changed transactions;
 * single-transaction entries are not groups. Pure.
 */
internal fun planGroupMemoUpdates(
    memberships: List<TxGroupCacheEntry>,
    memoOf: (String) -> String
): Map<String, String> = memberships
    .filter { it.wrapperType != TxGroupCacheEntry.TYPE_SINGLE && it.sortOrder == 0 }
    .associate { it.groupId to memoOf(it.txId) }

/**
 * The changed txids whose rows take the metadata decoration directly
 * ([planMetadataRowDecorations]): every one of them once dashj no longer writes
 * rows, else only those no dashj wrapper was rebuilt for. Pure.
 */
internal fun metadataDecorationTxIds(
    changedIds: Set<String>,
    rebuiltTxIds: Set<String>,
    dashjWritesRows: Boolean
): List<String> = if (dashjWritesRows) changedIds.filterNot { it in rebuiltTxIds } else changedIds.toList()

/**
 * Whether a blockchain rescan may wipe the display/group caches — the pure
 * core of [TxDisplayCacheService.clearDatabaseForRescan] and of the dashj
 * wallet-reset listener the rescan's next service start triggers (MO-1054).
 *
 * Only pre-cutover: there the dashj wallet drops its transactions and the
 * replay re-adds them. Post-cutover the SDK keeps its records across the
 * rescan, so a wipe only empties the history until the next reconcile walk.
 * An unreadable cutover state arrives here as committed (see
 * `cutoverCommittedOrUnknown`), which keeps the rows — the non-destructive
 * direction.
 */
internal fun rescanMayClearHistoryCache(cutoverCommitted: Boolean): Boolean = !cutoverCommitted

/**
 * Read [read] until it yields a count, up to [polls] retries [intervalMs]
 * apart; null means it stayed unavailable for the whole window.
 *
 * The sync-complete completeness check is edge-triggered (replaying→synced, or
 * the first already-synced observation) and post-cutover its only measurement
 * is the SDK's record count — which does not resolve until the cutover tx
 * pipeline has bound, a few seconds AFTER that edge. Reading once therefore
 * reported a permanent "unavailable" and the check silently never ran; the
 * edge does not come back to give it a second chance. [onFirstMiss] is invoked
 * once, only if the first read misses, so the wait is visible in the log
 * without a line on the common path where the count is already there.
 */
internal suspend fun awaitSdkRecordCount(
    polls: Int,
    intervalMs: Long,
    onFirstMiss: () -> Unit = {},
    read: suspend () -> Int?
): Int? {
    read()?.let { return it }
    onFirstMiss()
    repeat(polls) {
        delay(intervalMs)
        read()?.let { return it }
    }
    return null
}

/** What [decideCacheRebuild] asks the caller to do about an incomplete cache. */
internal enum class CacheRebuildAction { NONE, DASHJ_REBUILD, SDK_RECONCILE }

/** A [CacheRebuildAction] with the counts that justified it, for the log line. */
internal data class CacheRebuildDecision(
    val action: CacheRebuildAction,
    val reason: String
)

/**
 * Decide whether the display cache is missing rows, measured against the
 * engine that OWNS the transactions.
 *
 * ## Post-cutover ([cutoverCommitted])
 *
 * Runs ONCE per wallet, after the SDK's one-time sync first reaches the tip
 * ([postCutoverCheckDone] latches it). Records collapse into rows on a
 * CoinJoin wallet (per-day historical-mixing groups — dashj folded 7456
 * transactions into 434 rows on run 17's Wallet B), so the comparison below
 * reads "missing rows" on every pass there; run on every sync-complete tick it
 * requested a full reconcile each time (D-M-01 §4b). One reconcile after the
 * one-time sync is the useful part, and the 60s ticker keeps the cache
 * converged after it.
 *
 * Every row comes from the SDK ([CutoverUiDataService]), so the only source
 * with anything to compare against is the SDK's own wallet-relevant record
 * count. The dashj numbers below cannot express this: dashj is held at zero
 * transactions, so `walletTxCount > cachedTxCount` is `0 > n` and
 * `displayRowCount < groupCount` compares SDK-written display rows against a
 * group cache the SDK never writes — both permanently false, which is why the
 * check reported "cache is complete" over a frozen list.
 *
 * Records collapse into rows at most (per-day historical-mixing groups), so
 * FEWER rows than records is the only detectable gap and the comparison never
 * fires the other way.
 *
 * ## Pre-cutover
 *
 * Unchanged, and it is the dashj wallet that owns the rows:
 *   1. **Missing group-cache entries** — the group cache has fewer individual tx
 *      rows than the wallet (`walletTxCount > cachedTxCount`). Happens when the
 *      previous session was killed before its replay finished and the
 *      incremental update path never saw those txs.
 *   2. **Display / group-cache mismatch** — all tx entries are present but the
 *      display cache was not fully written, so it has fewer rows than there are
 *      distinct groups. Occurs when replayed txs merged into existing CoinJoin
 *      date-groups while the underlying tx membership changed.
 */
internal fun decideCacheRebuild(
    cutoverCommitted: Boolean,
    postCutoverCheckDone: Boolean,
    sdkRecordCount: Int?,
    walletTxCount: Int,
    cachedTxCount: Int,
    groupCount: Int,
    displayRowCount: Int
): CacheRebuildDecision {
    if (cutoverCommitted) {
        if (postCutoverCheckDone) {
            return CacheRebuildDecision(
                CacheRebuildAction.NONE,
                "the post-cutover check already ran once, after the one-time sync"
            )
        }
        if (sdkRecordCount == null) {
            return CacheRebuildDecision(
                CacheRebuildAction.NONE,
                "SDK record count unavailable — cannot judge completeness this pass"
            )
        }
        if (sdkRecordCount > displayRowCount) {
            return CacheRebuildDecision(
                CacheRebuildAction.SDK_RECONCILE,
                "display cache is missing rows (SDK holds $sdkRecordCount records, display has " +
                    "$displayRowCount rows) — requesting an SDK reconcile pass"
            )
        }
        return CacheRebuildDecision(
            CacheRebuildAction.NONE,
            "cache is complete (SDK holds $sdkRecordCount records, display has $displayRowCount rows)"
        )
    }

    // Fresh install / post-wipe: nothing in the wallet and nothing cached.
    if (walletTxCount == 0 && cachedTxCount == 0 && displayRowCount == 0) {
        return CacheRebuildDecision(CacheRebuildAction.NONE, "nothing in the wallet and nothing cached")
    }
    val txsMissing = walletTxCount > cachedTxCount
    val displayIncomplete = displayRowCount < groupCount
    return if (txsMissing || displayIncomplete) {
        CacheRebuildDecision(
            CacheRebuildAction.DASHJ_REBUILD,
            "rebuilding (txsMissing=$txsMissing, displayIncomplete=$displayIncomplete)"
        )
    } else {
        CacheRebuildDecision(CacheRebuildAction.NONE, "cache is complete")
    }
}

/**
 * Whether a dashj rebuild may write in [mode] with the lists it has: always when
 * they were [rendered]; when they were not (the mode read before rendering was
 * NONE), only if the mode is still NONE, which writes nothing. Unrendered lists
 * are empty, and writing them in another mode would replace the history with
 * nothing or seed nothing. Pure.
 */
internal fun canWriteRebuild(mode: DashjRebuildMode, rendered: Boolean): Boolean =
    rendered || mode == DashjRebuildMode.NONE
