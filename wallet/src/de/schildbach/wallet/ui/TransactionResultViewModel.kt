/*
 * Copyright (c) 2022. Dash Core Group.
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

package de.schildbach.wallet.ui

import android.content.Intent
import androidx.lifecycle.*
import androidx.work.WorkInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.ShieldedHistoryMetaDao
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.TopUp
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.BlockchainService
import de.schildbach.wallet.service.BlockchainServiceImpl
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.AssetLockKind
import de.schildbach.wallet.service.platform.sdk.AssetLockKindResolver
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet.service.platform.sdk.SdkTopUpRecoveryService
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetailState
import de.schildbach.wallet.service.platform.sdk.datedBy
import de.schildbach.wallet.service.platform.sdk.platformActivityDetailFeed
import de.schildbach.wallet.service.platform.sdk.SdkTxDetail
import de.schildbach.wallet.service.platform.sdk.SdkTxDetailProvider
import de.schildbach.wallet.service.platform.sdk.UnconfirmedTxRemovalRequest
import de.schildbach.wallet.service.platform.sdk.UnconfirmedTxRemovalService
import de.schildbach.wallet.service.platform.sdk.toDefaultMetadata
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.money.MonetaryFormat
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.integrations.maya.data.SwapOrderDao
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

@HiltViewModel
class TransactionResultViewModel @Inject constructor(
    private val transactionMetadataProvider: TransactionMetadataProvider,
    private val giftCardDao: GiftCardDao,
    val walletData: WalletData,
    private val swapOrderDao: SwapOrderDao,
    val configuration: Configuration,
    private val dashPayProfileDao: DashPayProfileDao,
    private val topUpsDao: TopUpsDao,
    private val identityRepository: IdentityRepository,
    private val platformRepo: PlatformRepo,
    private val sdkTxDetailProvider: SdkTxDetailProvider,
    private val cutoverUiDataService: CutoverUiDataService,
    private val assetLockKindResolver: AssetLockKindResolver,
    private val sdkTopUpRecoveryService: SdkTopUpRecoveryService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val shieldedHistoryMetaDao: ShieldedHistoryMetaDao,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus,
    private val unconfirmedTxRemovalService: UnconfirmedTxRemovalService,
    val analytics: AnalyticsService,
    val walletApplication: WalletApplication
) : ViewModel() {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(TransactionResultViewModel::class.java)

        /** How long the sheet waits for a removal to finish before saying it finishes by itself. */
        private val REMOVAL_WAIT = 60.seconds
    }

    val dashFormat: MonetaryFormat = configuration.format.noCode()

    val wallet: Wallet?
        get() = walletData.wallet

    private val _transaction = MutableStateFlow<Transaction?>(null)
    val transaction: StateFlow<Transaction?>
        get() = _transaction

    /**
     * Step B1 fallback: the neutral SDK-sourced detail for a transaction
     * the dashj wallet does NOT hold (post-cutover SDK-only txs — the
     * blank-detail-sheet gap). Non-null only when [transaction] stayed
     * null and the SDK store had the row.
     */
    private val _sdkTxDetail = MutableStateFlow<SdkTxDetail?>(null)
    val sdkTxDetail: StateFlow<SdkTxDetail?>
        get() = _sdkTxDetail

    /**
     * Bug A: a direction/amount OVERRIDE for a transaction the dashj wallet
     * DOES hold but reads wrong post-cutover. An SDK-authored send is committed
     * into the held/frozen dashj wallet (rollback coherence), but that wallet
     * doesn't recognize the SDK send's inputs/outputs, so `tx.getValue(wallet)`
     * is 0 → the sheet mislabels it "Amount Received +0.00". When the cutover is
     * active we load the authoritative SDK row and expose it here; the binder
     * drives `isSent` + the net amount from it instead of `tx.getValue(wallet)`.
     * Non-null only when [transaction] IS non-null (the SDK-only, blank-sheet
     * case stays on [sdkTxDetail]). Permanently null pre-cutover.
     */
    private val _sdkDirectionOverride = MutableStateFlow<SdkTxDetail?>(null)
    val sdkDirectionOverride: StateFlow<SdkTxDetail?>
        get() = _sdkDirectionOverride

    /**
     * The shielded-pool activity entry a `shielded:` Home row opens (no Core
     * transaction exists for it), as of the latest activity emission. Null
     * until [loadPlatformActivity] has read it.
     */
    private val _platformActivityDetail = MutableStateFlow<PlatformActivityDetail?>(null)
    val platformActivityDetail: StateFlow<PlatformActivityDetail?> = _platformActivityDetail.asStateFlow()


    /**
     * True once the detail can no longer be shown (malformed id, no ready
     * wallet, the entry failed / disappeared, the wallet changed, the read
     * failed) — the sheet closes instead of showing a fabricated or stale detail.
     */
    private val _platformActivityLoadFailed = MutableStateFlow(false)
    val platformActivityLoadFailed: StateFlow<Boolean> = _platformActivityLoadFailed.asStateFlow()

    /**
     * The fiat rate stored on the shielded-activity row [loadPlatformActivity] follows
     * (the rate its Home row shows), or null while it has none — the sheet then shows
     * no fiat value, as the L1 sheet does for a transaction without a rate.
     */
    private val _platformActivityRate = MutableStateFlow<org.bitcoinj.utils.ExchangeRate?>(null)
    val platformActivityRate: StateFlow<org.bitcoinj.utils.ExchangeRate?> = _platformActivityRate.asStateFlow()

    private var platformActivityLoad: Job? = null

    /**
     * Follow the detail of a shielded-activity history row live
     * ([platformActivityDetailFeed]: pending → confirmed in place, a failed
     * entry closes the sheet), collected off the main thread in the ViewModel
     * scope. Idempotent across view recreation: a running follow is kept.
     */
    fun loadPlatformActivity(rowId: String) {
        if (platformActivityLoad != null) return
        // The rate lives on the display row (stamped by ShieldedHistoryRowSync), not in the
        // activity entry, and so does an undated receipt's first-seen date (MO-1248). A failed
        // read only leaves the fiat value hidden and the date unknown.
        val rowFacts = txDisplayCacheDao.observeEntryById(rowId)
            .map { it?.exchangeRateOrNull() to it?.time }
            .catch { t ->
                if (t is CancellationException) throw t
                log.warn("shielded activity detail: rate read failed ({})", t.javaClass.simpleName)
            }
        platformActivityLoad = viewModelScope.launch(Dispatchers.IO) {
            platformActivityViews(
                platformActivityDetailFeed(
                    shieldedBalanceService,
                    rowId,
                    // L1 display writes: an own withdrawal's Core payout closes its sheet.
                    refreshSignals = displayCacheRefreshBus.changes,
                    // Whom a private payment to a username paid: the To row names them, as
                    // History's "Sent to <name>" does. A failed read shows the address only.
                    tipRecipients = { shieldedHistoryMetaDao.getTipRecipients() }
                ),
                rowFacts
            ).collect { view ->
                // One collector: each publish is of the latest feed state and row together.
                _platformActivityRate.value = view.rate
                when (val state = view.state) {
                    is PlatformActivityDetailState.Shown -> _platformActivityDetail.value = state.detail
                    PlatformActivityDetailState.Unavailable -> {
                        // Value-free: no id, amount or memo.
                        log.warn("shielded activity detail unavailable")
                        _platformActivityLoadFailed.value = true
                    }
                    null -> Unit
                }
            }
        }
    }

    private val _transactionMetadata: MutableStateFlow<TransactionMetadata?> = MutableStateFlow(null)
    val transactionMetadata
        get() = _transactionMetadata.filterNotNull()

    val transactionIcon = _transactionMetadata
        .filterNotNull()
        .map { it.customIconId }
        .filterNotNull()
        .map { transactionMetadataProvider.getIcon(it) }
        .filterNotNull()
        .asLiveData()

    val merchantName = _transactionMetadata
        .filterNotNull()
        .filter { ServiceName.isDashSpend(it.service) }
        .map { giftCardDao.getCardForTransaction(it.txId.bytes).firstOrNull()?.merchantName }
        .filterNotNull()
        .asLiveData()

    /** The DEX swap this tx funded, or null if it isn't a swap. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val swapOrder = _transaction
        .filterNotNull()
        .flatMapLatest { swapOrderDao.observeOrder(it.txId.toTxId()) }
        .asLiveData()

    private val _contact = MutableLiveData<DashPayProfile?>()
    val contact: LiveData<DashPayProfile?>
        get() = _contact

    /** How a removal the user asked for ended, for the sheet to show once. */
    enum class RemovalOutcome {
        /** The transaction is gone and its coins are spendable again. */
        REMOVED,

        /** Recorded and being applied, but not finished within [REMOVAL_WAIT]; it finishes by itself. */
        FINISHING,

        /** Kept: it confirmed or locked before it could be removed, or something not removed now spends it. */
        KEPT,
        ON_NETWORK,
        EXPLORER_UNAVAILABLE,
        NOT_ELIGIBLE,
        FAILED
    }

    /**
     * "Remove if Not on Network" for the transaction on this sheet: whether it is offered, and
     * the removal the user asked for, if any. One state, so a recreated sheet shows the same thing.
     */
    data class RemovalUiState(
        /** The wallet holds this transaction as an unconfirmed payment of its own. */
        val offered: Boolean = false,
        /** A removal is being checked against the block explorer. */
        val checking: Boolean = false,
        /** The explorer said the network does not have it, and the wallet is removing it. */
        val removing: Boolean = false,
        /** How the last removal ended, until the sheet has shown it ([removalResultShown]). */
        val result: RemovalOutcome? = null
    ) {
        val inProgress: Boolean get() = checking || removing
    }

    private val _removalState = MutableStateFlow(RemovalUiState())
    val removalState: StateFlow<RemovalUiState> = _removalState.asStateFlow()

    private var removalTxId: Sha256Hash? = null

    /**
     * Removes this sheet's transaction in one go, as the button says: asks the explorer and
     * records the removal ([UnconfirmedTxRemovalService.request]), then has the blockchain service
     * reload the wallet without it (`ACTION_APPLY_TX_REMOVALS`) and waits for that to finish.
     * Runs in the ViewModel's scope, so rotating the sheet does not abandon it; the removal itself
     * runs in the service and finishes even if the sheet is closed.
     */
    fun requestRemoval() {
        val txId = removalTxId?.toString() ?: return
        if (_removalState.value.inProgress) return
        _removalState.update { it.copy(checking = true, result = null) }
        viewModelScope.launch {
            val outcome = when (unconfirmedTxRemovalService.request(txId)) {
                UnconfirmedTxRemovalRequest.RECORDED -> {
                    _removalState.update { it.copy(checking = false, removing = true) }
                    applyRecordedRemoval(txId)
                }
                UnconfirmedTxRemovalRequest.ON_NETWORK -> RemovalOutcome.ON_NETWORK
                UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE -> RemovalOutcome.EXPLORER_UNAVAILABLE
                UnconfirmedTxRemovalRequest.NOT_ELIGIBLE -> RemovalOutcome.NOT_ELIGIBLE
                UnconfirmedTxRemovalRequest.FAILED -> RemovalOutcome.FAILED
            }
            // Read again rather than assumed: a removed or recorded transaction is not offered.
            val offered = unconfirmedTxRemovalService.isOffered(txId)
            _removalState.update { it.copy(offered = offered, checking = false, removing = false, result = outcome) }
        }
    }

    private suspend fun applyRecordedRemoval(txId: String): RemovalOutcome {
        try {
            walletApplication.startService(
                Intent(BlockchainService.ACTION_APPLY_TX_REMOVALS, null, walletApplication, BlockchainServiceImpl::class.java)
            )
        } catch (e: Exception) {
            // Not started now (a background-start refusal, say): the next start applies it.
            log.warn("could not ask the blockchain service to apply the removal now", e)
            return RemovalOutcome.FINISHING
        }
        val finished = withTimeoutOrNull(REMOVAL_WAIT) { unconfirmedTxRemovalService.awaitFinished(txId) } == true
        return when {
            !finished -> RemovalOutcome.FINISHING
            // Nothing owed any more also when the removal was dropped: it confirmed or locked meanwhile.
            unconfirmedTxRemovalService.isGone(txId) -> RemovalOutcome.REMOVED
            else -> RemovalOutcome.KEPT
        }
    }

    /** The sheet has shown [RemovalUiState.result]; it is not shown again. */
    fun removalResultShown() {
        _removalState.update { it.copy(result = null) }
    }

    var topUpError: Boolean = false
    var topUpComplete: Boolean = false
    fun init(txId: Sha256Hash?) {
        txId?.let {
            removalTxId = txId
            viewModelScope.launch {
                val offered = unconfirmedTxRemovalService.isOffered(txId.toString())
                _removalState.update { it.copy(offered = offered) }
            }
            // should this be viewModelScope.launch(Dispatchers.IO) and not use withContext
            viewModelScope.launch {
                val tx = withContext(Dispatchers.IO) { walletData.wallet!!.getTransaction(txId) }
                if (tx != null) {
                    _transaction.value = tx
                    // Bug A: post-cutover the held dashj wallet can misread an
                    // SDK-authored send (value==0 → "Received +0.00"). When the
                    // cutover is active, load the authoritative SDK row and expose
                    // it as a direction/amount override the binder reads.
                    // Reads the EXPLICIT cutover gate — this used to test
                    // `sdkBalanceOrNull() != null`, which is equivalent only by
                    // accident of that flow being pinned to null pre-cutover.
                    if (cutoverUiDataService.isCutoverActive()) {
                        val override = withContext(Dispatchers.IO) { loadSdkDetailOrNull(txId) }
                        if (override != null) {
                            _sdkDirectionOverride.value = override
                        }
                    }
                    monitorTransactionMetadata(tx.txId)
                    findContact(tx)
                } else {
                    // Not in the dashj wallet — post-cutover this is an
                    // SDK-only transaction (a receive the held dashj wallet
                    // never saw). Serve the detail from the SDK store via
                    // the transaction_decode binding instead of a blank sheet.
                    val detail = withContext(Dispatchers.IO) { loadSdkDetailOrNull(txId) }
                    if (detail != null) {
                        _sdkTxDetail.value = detail
                        monitorTransactionMetadata(txId)
                    }
                }
            }
        }
    }

    private suspend fun loadSdkDetailOrNull(txId: Sha256Hash): SdkTxDetail? =
        try {
            sdkTxDetailProvider.load(txId.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Throwable, not Exception: the SDK's native-lib load can throw
            // UnsatisfiedLinkError / ExceptionInInitializerError on unsupported
            // ABIs — degrade to the plain sheet, don't crash.
            log.error("SDK tx-detail lookup failed for {}", txId, t)
            null
        }

    private fun monitorTransactionMetadata(txId: Sha256Hash) {
        // this might take some time, so let it run asynchronously
        viewModelScope.launch(Dispatchers.IO) {
            transactionMetadataProvider.importTransactionMetadata(txId.toTxId())
            transactionMetadataProvider.observeTransactionMetadata(txId.toTxId()).collect { metadata ->
                // For an SDK-only transaction (one the dashj wallet does not
                // hold) the provider has no wallet tx to import from, so it can
                // neither insert nor observe a row and this stream stays null
                // forever — leaving the tax-category field stuck on "Loading".
                // Fall back to a default-bearing metadata built from the SDK
                // detail so the sheet shows the default label promptly. dashj
                // txs always have a row, so this fallback is never hit for them.
                _transactionMetadata.value = metadata ?: defaultSdkTxMetadata()
            }
        }
    }

    /**
     * A default (no user-set category) [TransactionMetadata] for the current
     * SDK-only transaction, derived from [sdkTxDetail]. Used both to seed the
     * sheet's display promptly and as the row to persist a user's edit against
     * (the dashj wallet has no Transaction to create one from). Its null
     * taxCategory makes the binder show the default label — Income for a
     * receive, Expense for a send — matching dashj txs. Null when there is no
     * SDK detail (a dashj tx).
     */
    private fun defaultSdkTxMetadata(): TransactionMetadata? = _sdkTxDetail.value?.toDefaultMetadata()

    fun toggleTaxCategory() {
        // (txId, isOutgoing) from whichever source served the sheet —
        // the dashj transaction or the SDK-only detail fallback.
        val txIdAndOutgoing = transaction.value?.let {
            it.txId to (it.getValue(walletData.transactionBag).signum() < 0)
        } ?: sdkTxDetail.value?.let {
            Sha256Hash.wrap(it.txIdDisplayHex) to it.isSent
        }

        txIdAndOutgoing?.let { (txId, isOutgoing) ->
            val metadata = _transactionMetadata.value // can be null if there is no metadata in the table

            var currentTaxCategory = metadata?.taxCategory // can be null if user never specified a value

            if (currentTaxCategory == null) {
                currentTaxCategory = TaxCategory.getDefault(
                    metadata?.value?.isPositive ?: !isOutgoing,
                    metadata?.isTransfer ?: false
                )
            }
            // toggle the tax category and save
            val newTaxCategory = currentTaxCategory.toggle()
            // For an SDK-only tx (no dashj Transaction) the provider has no
            // wallet tx to create the row from, so hand it a fallback row built
            // from the SDK detail — otherwise the toggle would be dropped and
            // the category would not survive reopening the sheet.
            val fallback = if (transaction.value == null) defaultSdkTxMetadata() else null
            viewModelScope.launch(Dispatchers.IO) {
                transactionMetadataProvider.setTransactionTaxCategory(
                    txId.toTxId(),
                    newTaxCategory,
                    fallbackMetadata = fallback
                )
            }
        }
    }

    private suspend fun findContact(tx: Transaction) {
        // check hasIdentity since later we need blockchainIdentity
        if (!identityRepository.hasBlockchainIdentity) {
            _contact.postValue(null)
            return
        }

        val userId = withContext(Dispatchers.IO) {
            identityRepository.blockchainIdentity!!.getContactForTransaction(tx)
        }

        if (userId == null) {
            _contact.postValue(null)
            return
        }

        dashPayProfileDao.observeByUserId(userId)
            .distinctUntilChanged()
            .onEach(_contact::postValue)
            .launchIn(viewModelScope)
    }
    
    fun rescanBlockchain() {
        analytics.logEvent(AnalyticsConstants.Settings.RESCAN_BLOCKCHAIN_RESET, mapOf())
        walletApplication.resetBlockchain()
        configuration.updateLastBlockchainResetTime()
    }

    fun logEvent(eventName: String) {
        analytics.logEvent(eventName, mapOf())
    }

    fun topUpStatus(txId: Sha256Hash): Flow<TopUp?> = topUpsDao.observe(txId)

    /**
     * Credited state for an SDK-era top-up (which has no `topups`-table
     * row): true = credited, false = still pending (its lock awaits the
     * credit transfer in the SDK's recovery queue), null = not an SDK
     * top-up or state unknowable (SDK down). Read-only and no-boot.
     *
     * "True" here means "no pending lock found" — after a phrase restore
     * the tracked-lock table is empty, so an unclaimed top-up ALSO reads
     * as credited until chain rediscovery lands. Trust it for labels,
     * nothing stronger.
     */
    suspend fun sdkTopUpCredited(txId: Sha256Hash): Boolean? {
        val txHex = txId.toString()
        if (assetLockKindResolver.kindFor(txHex) != AssetLockKind.TOPUP) return null
        val pending = sdkTopUpRecoveryService.isTopUpPending(txHex) ?: return null
        return !pending
    }
}

/** What the Platform activity sheet shows at one moment: the feed's [state] (null until it has one) and the row's [rate]. */
internal data class PlatformActivityView(
    val state: PlatformActivityDetailState?,
    val rate: org.bitcoinj.utils.ExchangeRate?
)

/**
 * The Platform activity sheet's state from the latest of both inputs, through one stream: the
 * [feed]'s detail, dated by its Home row's time when the entry is undated
 * ([PlatformActivityDetail.datedBy]), with the row's rate ([rowFacts]: rate and time). Every
 * emission is of the newest value of each input, so a slower input can never republish an older
 * state over a newer one. A row that cannot be read counts as none (no rate, no date).
 */
internal fun platformActivityViews(
    feed: Flow<PlatformActivityDetailState>,
    rowFacts: Flow<Pair<org.bitcoinj.utils.ExchangeRate?, Long?>>
): Flow<PlatformActivityView> =
    combine(
        feed.map<PlatformActivityDetailState, PlatformActivityDetailState?> { it }.onStart { emit(null) },
        rowFacts.onStart { emit(null to null) }
    ) { state, (rate, time) ->
        val dated = if (state is PlatformActivityDetailState.Shown) {
            PlatformActivityDetailState.Shown(state.detail.datedBy(time))
        } else {
            state
        }
        PlatformActivityView(dated, rate)
    }.distinctUntilChanged()
