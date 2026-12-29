/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.main

import android.os.LocaleList
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.asFlow
import androidx.lifecycle.asLiveData
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.UserAlertDao
import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.livedata.SeriousErrorLiveData
import de.schildbach.wallet.security.BiometricHelper
import de.schildbach.wallet.service.DeviceInfoProvider
import de.schildbach.wallet.service.platform.ContactRequestNotificationService
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.TxDisplayCacheService
import de.schildbach.wallet.service.platform.PlatformService
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.service.platform.sdk.CoinJoinFundsMigrationService
import de.schildbach.wallet.service.platform.sdk.MIXED_FUNDS_PROMPT_HARD_SUPPRESSED
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.service.platform.sdk.observeSettledIdentityShieldedBalance
import de.schildbach.wallet.service.L1SyncStatusService
import de.schildbach.wallet.service.L1SyncUiStatus
import de.schildbach.wallet.transactions.TxFilterCategory
import de.schildbach.wallet.transactions.TxFilterUiState
import de.schildbach.wallet.ui.dashpay.BaseContactsViewModel
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.work.SendContactRequestOperation
import de.schildbach.wallet.ui.payments.send.awaitAdvancedMode
import de.schildbach.wallet.ui.payments.username.UsernamePayExecution
import de.schildbach.wallet.ui.payments.username.UsernamePayExecutor
import de.schildbach.wallet.util.getTimeSkew
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.MonetaryFormat
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.WalletEx
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.CurrencyInfo
import org.dash.wallet.common.data.SingleLiveEvent
import org.dash.wallet.common.data.SyncStage
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.RateRetrievalState
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.services.analytics.AnalyticsTimer
import org.dash.wallet.common.transactions.TransactionWrapper
import org.dash.wallet.common.util.readRetryDelayMs
import org.dash.wallet.integrations.maya.api.DispatchingSwapProvider
import org.dash.wallet.integrations.maya.utils.SwapBackend
import org.slf4j.LoggerFactory
import java.util.Currency
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MainViewModel @Inject constructor(
    val analytics: AnalyticsService,
    private val config: Configuration,
    private val walletUIConfig: WalletUIConfig,
    exchangeRatesProvider: ExchangeRatesProvider,
    val walletData: WalletData,
    private val walletApplication: WalletApplication,
    private val identityRepository: IdentityRepository,
    val platformRepo: PlatformRepo,
    private val platformService: PlatformService,
    private val platformSyncService: PlatformSyncService,
    blockchainIdentityDataDao: BlockchainIdentityConfig,
    private val savedStateHandle: SavedStateHandle,
    blockchainStateProvider: BlockchainStateProvider,
    val biometricHelper: BiometricHelper,
    private val deviceInfo: DeviceInfoProvider,
    private val invitationsDao: InvitationsDao,
    private val usernameRequestDao: UsernameRequestDao,
    userAlertDao: UserAlertDao,
    dashPayProfileDao: DashPayProfileDao,
    private val dashPayConfig: DashPayConfig,
    dashPayContactRequestDao: DashPayContactRequestDao,
    private val txDisplayCacheService: TxDisplayCacheService,
    private val coinJoinFundsMigrationService: CoinJoinFundsMigrationService,
    l1SyncStatusService: L1SyncStatusService,
    private val contactRequestNotificationService: ContactRequestNotificationService,
    private val swapProvider: DispatchingSwapProvider,
    sdkBindRetryService: de.schildbach.wallet.service.platform.sdk.SdkBindRetryService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val usernamePayExecutor: UsernamePayExecutor
) : BaseContactsViewModel(blockchainIdentityDataDao, dashPayProfileDao, dashPayContactRequestDao) {
    var restoringBackup: Boolean = false

    /**
     * The L1 chain-sync state every sync-aware home screen renders —
     * "is it synced", "what percent", "did it fail" — with NO indication of
     * which engine produced it ([L1SyncStatusService] makes that choice at
     * the seam). Replaces the old `sdkOwnsL1` UI flag and the two parallel
     * SDK/dashj feed pairs the Fragments used to select between.
     */
    val syncStatus: StateFlow<L1SyncUiStatus> =
        l1SyncStatusService.status
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), L1SyncUiStatus())

    val balanceDashFormat: MonetaryFormat = config.format.noCode().minDecimals(0)
    val fiatFormat: MonetaryFormat = Constants.LOCAL_FORMAT.minDecimals(0).optionalDecimals(0, 2)

    // Transaction list state delegated to TxDisplayCacheService
    val transactionsLoaded: StateFlow<Boolean> get() = txDisplayCacheService.transactionsLoaded
    val isBuildingCache: StateFlow<Boolean> get() = txDisplayCacheService.isBuildingCache
    val cachedRows: StateFlow<List<HistoryRowView>> get() = txDisplayCacheService.cachedRows
    val transactions: Flow<PagingData<HistoryRowView>> get() = txDisplayCacheService.transactions

    /**
     * The Home history filter (multi-select categories + the Rewards/Masternode gates).
     * ViewModel state only: it survives rotation with this ViewModel and is never
     * persisted, so every launch starts with everything selected (dashwallet-ios parity).
     */
    private val _txFilterState = MutableStateFlow(TxFilterUiState())
    val txFilterState: StateFlow<TxFilterUiState> = _txFilterState.asStateFlow()

    private val _isBlockchainSynced = MutableLiveData<Boolean>()
    val isBlockchainSynced: LiveData<Boolean>
        get() = _isBlockchainSynced

    private val _isBlockchainSyncFailed = MutableLiveData<Boolean>()
    val isBlockchainSyncFailed: LiveData<Boolean>
        get() = _isBlockchainSyncFailed

    private val _blockchainSyncPercentage = MutableLiveData<Int>()
    val blockchainSyncPercentage: LiveData<Int>
        get() = _blockchainSyncPercentage
    // Diagnostic bookkeeping for the blockchain-state collector below; both are
    // overwritten by its first emission and are never read before that, so they seed
    // at 0. They deliberately do NOT seed from `walletData.wallet.lastBlockSeenHeight`
    // any more: MainViewModel is constructed from MainActivity.onCreate (on the main
    // thread, while the lock screen is drawing), and that accessor takes dashj's fair
    // wallet read lock — which on a large wallet mid-sync can be held by the autosave
    // serializer for seconds. See the ANR note on the collector.
    private var chainHeight: Int = 0
    private var headersHeight: Int = 0
    private var lastIsBlockchainSynced: Boolean? = null
    private val _syncStage = MutableStateFlow(SyncStage.OFFLINE)
    val syncStage: StateFlow<SyncStage>
        get() = _syncStage

    private val _exchangeRate = MutableLiveData<ExchangeRate>()
    val exchangeRate: LiveData<ExchangeRate>
        get() = _exchangeRate

    private val _rateStale = MutableStateFlow(RateRetrievalState.DEFAULT)
    val rateStale: Flow<RateRetrievalState>
        get() = _rateStale
    val currentStaleRateState
        get() = _rateStale.value
    var rateStaleDismissed = false

    private val _totalBalance = MutableLiveData<Coin>()
    val totalBalance: LiveData<Coin>
        get() = _totalBalance

    /**
     * The home-screen header balance ONLY: the transparent (L1) total plus
     * the shielded balance. Every other screen keeps showing the L1-only
     * [totalBalance] / `observeTotalBalance()`.
     */
    private val _homeBalance = MutableLiveData<Coin>()
    val homeBalance: LiveData<Coin>
        get() = _homeBalance

    /**
     * True while [homeBalance] is missing the shielded part because it is not
     * known yet (see [homeShieldedBalance]) — the home header keeps its
     * "Syncing balance" indicator on until it arrives.
     */
    private val _homeShieldedPending = MutableStateFlow(false)
    val homeShieldedPending: StateFlow<Boolean> = _homeShieldedPending.asStateFlow()

    private val _temporaryHideBalance = MutableStateFlow<Boolean?>(null)
    // Eagerly, not WhileSubscribed: MainViewModel is activity-scoped and already
    // lives for the activity's lifetime, so this stays collected even with no
    // active screen observer, closing the stale-replay window WhileSubscribed(5000)
    // used to leave open (a fresh collector — e.g. a fragment returning to the
    // screen — used to replay a stale cached value instead of the preference just
    // persisted elsewhere; thepastaclaw/coderabbitai review #1645).
    //
    // observePreservingErrors + retryWhen, not observe: observe()'s own
    // IOException rescue (BaseConfig.data) swallows the error and completes the
    // flow after one emission — harmless under WhileSubscribed (the next
    // resubscribe restarts it), but Eagerly collects exactly once for this
    // ViewModel's lifetime, so that completion would otherwise freeze hideBalance
    // forever. Fail closed and keep retrying instead, same shape as
    // homeShieldedBalanceFlow below; initialValue = true fails closed the same
    // way until the first real read lands.
    val hideBalance = walletUIConfig.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE)
        .combine(_temporaryHideBalance) { autoHide, temporaryHide ->
            temporaryHide ?: autoHide ?: false
        }
        .retryWhen { e, attempt ->
            log.warn("hideBalance read failed (attempt {})", attempt, e)
            emit(true)
            delay(readRetryDelayMs(attempt))
            true
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )
    /**
     * The Settings "Advanced mode" switch, cached. A Home scan routes on [readAdvancedMode]
     * instead, which waits for the stored value.
     * False (basic mode) until the first read lands and while a read is failing:
     * observeAdvancedMode() emits false on an error and keeps retrying, so this
     * Eagerly-collected flow never completes.
     */
    val advancedMode: StateFlow<Boolean> = walletUIConfig.observeAdvancedMode()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false
        )

    /**
     * The Advanced mode setting as stored, for a decision that may run before [advancedMode]'s
     * first read has landed (a scan result delivered to a recreated activity). See
     * [awaitAdvancedMode].
     */
    suspend fun readAdvancedMode(): Boolean =
        awaitAdvancedMode(walletUIConfig.observeAdvancedMode(), fallback = { advancedMode.value })

    private val _remindMetadata = MutableStateFlow(false)
    val remindMetadata = _remindMetadata.asStateFlow()
    val showTapToHideHint = walletUIConfig.observe(WalletUIConfig.SHOW_TAP_TO_HIDE_HINT).asLiveData()

    private val _isNetworkUnavailable = MutableLiveData<Boolean>()
    val isNetworkUnavailable: LiveData<Boolean>
        get() = _isNetworkUnavailable

    val currencyChangeDetected = SingleLiveEvent<Pair<String, String>>()

    // DashPay
    private val isPlatformAvailable = MutableStateFlow(false)

    val isAbleToCreateIdentityLiveData = MediatorLiveData<Boolean>().apply {
        addSource(isPlatformAvailable.asLiveData()) {
            value = combineLatestData()
        }
//        addSource(_isBlockchainSynced) {
//            value = combineLatestData()
//        }
        addSource(blockchainIdentity) {
            value = combineLatestData()
        }
//        addSource(_totalBalance) {
//            value = combineLatestData()
//        }
    }

    val isAbleToCreateIdentity: StateFlow<Boolean> = combine(
        isPlatformAvailable,
        blockchainIdentity.asFlow()
    ) { isPlatformAvailable, identity ->
        combineLatestData()
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val showCreateUsernameEvent = SingleLiveEvent<Unit>()

    /**
     * Post-upgrade MIXED-FUNDS prompt: this wallet still holds coins on the
     * CoinJoin keychain that the app can no longer spend, and the user has
     * not yet chosen what to do with them. Fires only after the L1 view is
     * current enough to trust the balance — see
     * [CoinJoinFundsMigrationService.shouldPrompt] — and re-fires after
     * activity/ViewModel recreation or lock-unlock until a choice is made
     * (see [recheckMixedFundsMigrationPrompt]).
     */
    /**
     * Mirrors the service/dialog emergency kill-switch so the startup and
     * lock-dismiss triggers cannot diverge from the sheet's own gate.
     */
    private val mixedFundsPromptSuppressed = MIXED_FUNDS_PROMPT_HARD_SUPPRESSED

    val showMixedFundsMigration = SingleLiveEvent<Unit>()

    /**
     * In-memory throttle for [showMixedFundsMigration]: stops the
     * blockchain-state flow re-firing while the sheet is (presumably) up.
     * Deliberately NOT persisted in [savedStateHandle] — a recreated
     * activity/ViewModel must re-offer the forced choice until the permanent
     * latch ([DashPayConfig.MIXED_FUNDS_MIGRATION_DONE]) is set by an actual
     * migration.
     */
    private var mixedFundsPromptShownThisSession = false

    /**
     * One-time post-UPGRADE sync explainer
     * ([de.schildbach.wallet.ui.cutover.CutoverSyncNoticeDialogFragment]).
     * Fires while the persisted marker
     * ([DashPayConfig.CUTOVER_UPGRADE_NOTICE_PENDING], armed only on the
     * upgrade seam) is set; the sheet clears the marker when the user
     * acknowledges it, which is what makes it once-ever.
     */
    val showCutoverUpgradeNotice = SingleLiveEvent<Unit>()

    /**
     * "SDK setup pending": why the SDK wallet bind is blocked, null while
     * bound. MainActivity shows
     * [de.schildbach.wallet.ui.cutover.SdkBindPendingDialogFragment] while
     * this is non-null (docs/upgrade-memory-and-sync-plan.md, Phase 1a item 3).
     */
    val sdkBindBlocker: StateFlow<de.schildbach.wallet.service.platform.sdk.SdkBindBlocker?> =
        sdkBindRetryService.blocker

    /**
     * A previous process died while a private payment to a username may have been in flight
     * ([UsernamePayExecution.InterruptedByRestart]): MainActivity shows the pay flow's "payment
     * status unknown" notice at launch, so a user who never reopens that flow still learns of it.
     * Injecting [usernamePayExecutor] here runs its restore at launch (a marker read only; an
     * unreadable marker is an interruption). Both screens read the executor's one state, so an
     * acknowledgement in either clears it for both.
     */
    val usernamePayInterrupted: Flow<Boolean> =
        usernamePayExecutor.state.map { it == UsernamePayExecution.InterruptedByRestart }.distinctUntilChanged()

    val isUsernamePayInterrupted: Boolean
        get() = usernamePayExecutor.state.value == UsernamePayExecution.InterruptedByRestart

    /** The user closed the launch notice: the executor clears the marker (once) and returns to Idle. */
    fun acknowledgeUsernamePayInterrupted() {
        usernamePayExecutor.acknowledge(UsernamePayExecution.InterruptedByRestart)
    }

    val sendContactRequestState = SendContactRequestOperation.allOperationsStatus(walletApplication)
    val seriousErrorLiveData = SeriousErrorLiveData(platformRepo)
    var processingSeriousError = false

    /**
     * The home-screen bell badge. Sourced from the application-scoped
     * [ContactRequestNotificationService] rather than recomputed inside a
     * `ContactsBasedLiveData`: that class registers its contacts-updated listener
     * only while something observes it, so a contact request that arrived while the
     * user was on another screen never triggered a recount. The service keeps the
     * value current regardless of what is on screen.
     *
     * Exposed as the service's own StateFlow rather than through `asLiveData()`:
     * that wrapper stops collecting a few seconds after its last observer
     * detaches and keeps serving the value it had then, so the bell could render
     * the pre-navigation count for a beat on the way back to the home screen.
     */
    val notificationCount: StateFlow<Int> =
        contactRequestNotificationService.unseenNotificationCount

    private var contactRequestTimer: AnalyticsTimer? = null

    // end DashPay

    init {
        // An earlier version saved its single-choice filter here (a TxFilterType); the
        // filter is no longer saved, so drop the stale value instead of carrying it into
        // every later save.
        savedStateHandle.remove<Any>(LEGACY_FILTER_KEY)
        // Prime the service with the initial (unfiltered) selection, then keep the gated
        // filter rows in step with the history. A failed gate read keeps the previous
        // gates (unknown is never "offered") and is retried.
        txDisplayCacheService.setFilter(_txFilterState.value.queryMask)
        txDisplayCacheService.observeFilterGates()
            .flowOn(Dispatchers.IO)
            .retryWhen { e, attempt ->
                log.warn("filter gate read failed (attempt {}): {}", attempt, e.javaClass.simpleName)
                delay(readRetryDelayMs(attempt))
                true
            }
            .onEach { gates -> updateTxFilter { it.withGates(gates) } }
            .launchIn(viewModelScope)
        log.info("STARTUP MainViewModel init at {}", System.currentTimeMillis())

        // ANR FIX — this collector MUST NOT run on the main thread.
        //
        // The blockchain_state row is rewritten roughly once a SECOND for the whole
        // duration of a sync (SdkBlockchainStateService polls the L1 progress feed at
        // 1 Hz and BlockchainStateDataProvider.updateSdkBlockchainState saves the row),
        // so this body executes ~1 Hz while syncing. `launchIn(viewModelScope)` runs it
        // on Dispatchers.Main.immediate, and the body reads
        // `walletData.wallet.lastBlockSeenHeight` — a dashj accessor that takes the
        // wallet's lock. That lock is a FAIR ReentrantReadWriteLock
        // (org.bitcoinj.utils.Threading.readWriteLock passes fair=true), so a reader is
        // queued strictly FIFO behind every pending writer. During a sync of a large
        // wallet the write lock is held for many seconds at a time by
        // Wallet.saveToFileStream (the 5s autosave serializes the ENTIRE wallet
        // protobuf — every transaction and every CoinJoin keychain key) and by
        // receiveFromBlock. The result on a ~100k-transaction CoinJoin wallet is a
        // main-thread stall that exceeds the 5s ANR threshold, once per emission, for
        // the whole sync window — and that stops the moment the sync does.
        //
        // Post-cutover this got strictly worse: BlockchainState.replaying is hardcoded
        // false, so the `if (!state.replaying)` guard below — which used to suppress
        // this log for exactly the duration of a replay — is now always true.
        //
        // flowOn() applies to everything UPSTREAM of it, i.e. to this onEach, so the
        // body now runs on Dispatchers.IO. Everything it touches is safe there:
        // updateSyncStatus/updatePercentage only call LiveData.postValue (designed for
        // background threads) and never read LiveData.value (which is only updated on
        // the main thread and would be racy to read here), and headersHeight/
        // chainHeight/lastIsBlockchainSynced are confined to this one sequential
        // collector.
        blockchainStateProvider.observeState()
            .filterNotNull()
            .onEach { state ->
                updateSyncStatus(state)
                updatePercentage(state)
                headersHeight = state.mnlistHeight
                chainHeight = state.bestChainHeight
                if (!state.replaying) {
                    log.info(
                        "blockchain state update: mnlist={}; chain={}",
                        headersHeight,
                        chainHeight
                    )
                }
            }
            .flowOn(Dispatchers.IO)
            .catch { e -> log.error("blockchain state flow error", e) }
            .launchIn(viewModelScope)

        // Post-upgrade MIXED-FUNDS prompt: fired once the L1 view is current
        // enough that a zero/non-zero CoinJoin balance means something — the
        // service owns that predicate, and it now requires TRUE sync
        // completion (BlockchainState.isSynced()), so the forced prompt can
        // never land on top of a still-wrong mid-scan balance. Never blocks
        // startup: this is a background collector, and a wallet with no mixed
        // funds never emits.
        //
        // The latch here is deliberately IN-MEMORY (not SavedStateHandle): it
        // only throttles the flow re-firing while the sheet is already up.
        // If the activity is recreated before the user chose — e.g. the lock
        // screen engaged and tore the sheet down — the fresh ViewModel starts
        // unlatched and the prompt re-shows, because the only thing that may
        // silence it for good is the permanent latch the service sets when
        // shield/keep-spendable actually runs
        // ([DashPayConfig.MIXED_FUNDS_MIGRATION_DONE], via `shouldPrompt()`).
        blockchainStateProvider.observeState()
            .filterNotNull()
            .onEach {
                if (mixedFundsPromptShownThisSession || mixedFundsPromptSuppressed) return@onEach
                // A persisted IN-FLIGHT marker re-shows the sheet in its
                // post-choice PROCESSING presentation (a broadcast whose
                // result is not user-visible yet — e.g. the lock screen tore
                // the sheet down during the confirmation window) unless its
                // "could not confirm" guidance was already acknowledged;
                // otherwise the service decides whether the forced choice is due.
                if (coinJoinFundsMigrationService.shouldPresentPrompt()) {
                    mixedFundsPromptShownThisSession = true
                    showMixedFundsMigration.postCall()
                }
            }
            .catch { e -> log.error("mixed-funds migration prompt flow error", e) }
            .launchIn(viewModelScope)

        // One-time post-UPGRADE sync explainer. Observed (not read once)
        // because the marker is armed asynchronously during wallet load, which
        // can land after this ViewModel is constructed.
        dashPayConfig.observe(DashPayConfig.CUTOVER_UPGRADE_NOTICE_PENDING)
            .distinctUntilChanged()
            .onEach { pending -> if (pending == true) showCutoverUpgradeNotice.postCall() }
            .catch { e -> log.error("cutover upgrade-notice flow error", e) }
            .launchIn(viewModelScope)

        // Re-arm the in-flight completion watcher after a process restart:
        // it clears the marker once the migration's result becomes visible
        // (no-op when nothing is in flight).
        coinJoinFundsMigrationService.startInFlightWatcherIfNeeded()

        // Phase 5d: the displayed balance follows whichever engine owns L1
        // this launch. observeTotalBalance() is cutover-aware at the
        // WalletData facade (WalletApplication overlays the SDK's
        // live L1 balance via CutoverUiDataService once the cutover is
        // committed), so EVERY balance consumer switches consistently —
        // pre-cutover this is byte-identical to the dashj-only feed.
        walletData.observeTotalBalance()
            .onEach { _totalBalance.value = it }
            .catch { e -> log.error("total balance flow error", e) }
            .launchIn(viewModelScope)

        // Home header only: L1 total + shielded balance.
        walletData.observeTotalBalance()
            .combine(observeHomeShieldedBalance()) { transparent, shielded ->
                _homeShieldedPending.value = shielded == null
                transparent.add(Coin.valueOf((shielded ?: Dash.ZERO).duffs))
            }
            .onEach { _homeBalance.value = it }
            .catch { e -> log.error("home balance flow error", e) }
            .launchIn(viewModelScope)

        walletUIConfig
            .observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .flatMapLatest { code ->
                exchangeRatesProvider.observeExchangeRate(code)
                    .filterNotNull()
            }
            .onEach(_exchangeRate::postValue)
            .catch { e -> log.error("exchange rate flow error", e) }
            .launchIn(viewModelScope)

        walletUIConfig
            .observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .flatMapLatest { code ->
                exchangeRatesProvider.observeStaleRates(code)
            }
            .onEach(_rateStale::emit)
            .catch { e -> log.error("stale rates flow error", e) }
            .launchIn(viewModelScope)

        // DashPay
        startContactRequestTimer()

        // Prime the bell badge for this launch. The service holds the count across
        // screens, but on a cold start nothing has computed it yet and the periodic
        // contact sync may be minutes away.
        contactRequestNotificationService.refreshCountInBackground()

        dashPayConfig.observe(DashPayConfig.LAST_SEEN_NOTIFICATION_TIME)
            .filterNotNull()
            .distinctUntilChanged()
            .onEach { lastSeenNotification ->
                startContactRequestTimer()
                if (_isBlockchainSynced.value == true) {
                    forceUpdateNotificationCount()
                }
                if (lastSeenNotification != DashPayConfig.DISABLE_NOTIFICATIONS) {
                    userAlertDao.observe(lastSeenNotification)
                        .filterNotNull()
                        .distinctUntilChanged()
                        .onEach { forceUpdateNotificationCount() }
                        .launchIn(viewModelScope)
                }
            }
            .catch { e -> log.error("dashpay notification flow error", e) }
            .launchIn(viewModelScope)

        blockchainStateProvider.observeSyncStage()
            .distinctUntilChanged()
            .onEach { syncStage ->
                if (syncStage == SyncStage.PREBLOCKS || syncStage == SyncStage.BLOCKS && !isPlatformAvailable.value) {
                    isPlatformAvailable.value = if (Constants.SUPPORTS_PLATFORM) {
                        platformService.isPlatformAvailable()
                    } else {
                        false
                    }
                }
                _syncStage.value = syncStage ?: SyncStage.OFFLINE
            }
            .catch { e -> log.error("sync stage flow error", e) }
            .launchIn(viewModelScope)

        // Self-heal a transient DAPI "unavailable" verdict. The sync-stage
        // check above fires only when the STAGE changes (distinctUntilChanged),
        // so a `false` returned once the stage settles at BLOCKS would latch
        // forever — permanently hiding both Join DashPay entry points (the home
        // card and the More-screen DashPay section, each gated on
        // isAbleToCreateIdentity) until an app restart. Retry until Platform is
        // reachable, then stop; nothing here flips it back to false.
        if (Constants.SUPPORTS_PLATFORM) {
            viewModelScope.launch {
                while (isActive && !isPlatformAvailable.value) {
                    if (runCatching { platformService.isPlatformAvailable() }.getOrDefault(false)) {
                        isPlatformAvailable.value = true
                    } else {
                        delay(PLATFORM_AVAILABILITY_RETRY_MS)
                    }
                }
            }
        }
        restoringBackup = config.isRestoringBackup
    }

    fun logEvent(event: String) {
        analytics.logEvent(event, mapOf())
    }

    fun logError(ex: Exception, details: String) {
        analytics.logError(ex, details)
    }

    /**
     * The shielded part of [homeBalance]: zero unless the shielded feature is
     * on (`SUPPORTS_PLATFORM` and `USE_KOTLIN_SDK_SHIELDED`). The runtime is
     * brought up at startup by [PlatformSyncService]; null — the header shows
     * the shielded part as pending — until it is READY (see
     * [homeShieldedBalance]), and while a read is failing. It includes the
     * Identity Shielded balance (MO-1242) when the user has one, so after a shielded spend it is
     * pending until that balance has been read again
     * ([observeSettledIdentityShieldedBalance]).
     */
    private fun observeHomeShieldedBalance(): Flow<Dash?> = homeShieldedBalanceFlow(
        // WITHOUT the IOException rescue: only a flag READ as disabled or
        // unset may authorize a zero; an unreadable one is unknown.
        enabledFlag = dashPayConfig.observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED)
            .map { Constants.SUPPORTS_PLATFORM && it == true },
        // The RAW store, not the display hold: Home adds it to live Core, so a
        // held pre-spend amount could double count (see [homeShieldedBalance]).
        live = { shieldedBalanceService.observeShieldedBalance() },
        status = { shieldedBalanceService.shieldedSyncStatus },
        reconciling = { shieldedBalanceService.shieldedSpendReconciling },
        // Read again after a spend: the amount read before it is never added.
        identity = { shieldedBalanceService.observeSettledIdentityShieldedBalance() },
        onError = { e, attempt -> log.error("home shielded balance flow error (attempt {})", attempt, e) }
    )

    fun triggerHideBalance() {
        _temporaryHideBalance.value = !hideBalance.value

        if (_temporaryHideBalance.value == true) {
            logEvent(AnalyticsConstants.Home.HIDE_BALANCE)
        } else {
            logEvent(AnalyticsConstants.Home.SHOW_BALANCE)
        }

        viewModelScope.launch { walletUIConfig.set(WalletUIConfig.SHOW_TAP_TO_HIDE_HINT, false) }
    }

    /** The filter sheet's "All" row: every category selected. */
    fun selectAllTxFilters() = updateTxFilter(logChange = true) { it.withAll() }

    /** A filter row's "Only" button: [category] alone. */
    fun selectOnlyTxFilter(category: TxFilterCategory) = updateTxFilter(logChange = true) { it.withOnly(category) }

    /** A filter row's checkbox; the last checked offered box stays checked. */
    fun toggleTxFilter(category: TxFilterCategory) = updateTxFilter(logChange = true) { it.withToggled(category) }

    /**
     * Apply [transform] to the filter state and hand the resulting query mask to the
     * history service (applied live). [logChange]: a user change, logged once when the
     * selection actually changed.
     */
    private fun updateTxFilter(logChange: Boolean = false, transform: (TxFilterUiState) -> TxFilterUiState) {
        val before = _txFilterState.value
        val after = transform(before)
        if (after == before) return
        _txFilterState.value = after
        if (after.queryMask != before.queryMask) txDisplayCacheService.setFilter(after.queryMask)
        if (logChange && after.selected != before.selected) logFilterChangedEvent(after)
    }

    /**
     * The existing filter analytics event, with which categories are shown: "all_transactions",
     * a single category's name (the old values for Sent / Received / Gift cards) or "multiple".
     * No new events; nothing about the history itself is logged.
     */
    private fun logFilterChangedEvent(state: TxFilterUiState) {
        val single = state.selectedOffered.singleOrNull()
        val parameter = when {
            state.allSelected -> "all_transactions"
            single == TxFilterCategory.SENT -> "sent_transactions"
            single == TxFilterCategory.RECEIVED -> "received_transactions"
            single == TxFilterCategory.GIFT_CARD -> "gift_cards"
            // Rewards and Masternode are offered only to a wallet whose history holds such
            // a row, so naming them would tell analytics a fact about the history. They log
            // "multiple", a value every wallet also produces (several ungated categories).
            single == TxFilterCategory.REWARDS || single == TxFilterCategory.MASTERNODE -> "multiple"
            single == TxFilterCategory.SHIELDED_SENT -> "shielded_sent"
            single == TxFilterCategory.SHIELDED_RECEIVED -> "shielded_received"
            else -> "multiple"
        }
        analytics.logEvent(
            AnalyticsConstants.Home.TRANSACTION_FILTER,
            mapOf(
                AnalyticsConstants.Parameter.VALUE to parameter
            )
        )

        if (!state.allSelected && single == TxFilterCategory.GIFT_CARD) {
            analytics.logEvent(AnalyticsConstants.DashSpend.FILTER_GIFT_CARD, mapOf())
        }
    }

    fun processDirectTransaction(tx: Transaction) {
        walletData.processDirectTransaction(tx)
    }

    suspend fun getDeviceTimeSkew(force: Boolean): Pair<Boolean, Long> {
        return try {
            val timeSkew = getTimeSkew(force)
            return Pair(abs(timeSkew) > TIME_SKEW_TOLERANCE, timeSkew)
        } catch (_: Exception) {
            // Ignore errors
            Pair(false, 0)
        }
    }

    fun detectUserCountry() = viewModelScope.launch {
        if (walletUIConfig.get(WalletUIConfig.EXCHANGE_CURRENCY_DETECTED) == true) {
            return@launch
        }

        val selectedCurrencyCode = walletUIConfig.get(WalletUIConfig.SELECTED_CURRENCY)
        val country = deviceInfo.getSimOrNetworkCountry()

        if (country.isNotEmpty()) {
            updateCurrencyExchange(country.uppercase(Locale.getDefault()))
        } else if (selectedCurrencyCode == null) {
            setDefaultCurrency()
        }
    }

    fun setExchangeCurrencyCodeDetected(currencyCode: String?) {
        viewModelScope.launch {
            currencyCode?.let { walletUIConfig.set(WalletUIConfig.SELECTED_CURRENCY, it) }
            walletUIConfig.set(WalletUIConfig.EXCHANGE_CURRENCY_DETECTED, true)
        }
    }


    /**
     * Check whether app was ever updated or if it is an installation that was never updated.
     * Show dialog to update if it's being updated or change it automatically.
     *
     * @param countryCode countryCode ISO 3166-1 alpha-2 country code.
     */
    private suspend fun updateCurrencyExchange(countryCode: String) {
        log.info("Updating currency exchange rate based on country: $countryCode")
        val l = Locale("", countryCode)
        val currency = Currency.getInstance(l)
        var newCurrencyCode = currency.currencyCode
        val currentCurrencyCode = walletUIConfig.getExchangeCurrencyCode()

        if (!currentCurrencyCode.equals(newCurrencyCode, ignoreCase = true)) {
            if (config.wasUpgraded()) {
                currencyChangeDetected.postValue(Pair(currentCurrencyCode, newCurrencyCode))
            } else {
                if (CurrencyInfo.hasObsoleteCurrency(newCurrencyCode)) {
                    log.info("found obsolete currency: $newCurrencyCode")
                    newCurrencyCode = CurrencyInfo.getUpdatedCurrency(newCurrencyCode)
                }
                // check to see if we use a different currency code for exchange rates
                newCurrencyCode = CurrencyInfo.getOtherName(newCurrencyCode)
                log.info("Setting Local Currency: $newCurrencyCode")
                walletUIConfig.set(WalletUIConfig.EXCHANGE_CURRENCY_DETECTED, true)
                walletUIConfig.set(WalletUIConfig.SELECTED_CURRENCY, newCurrencyCode)
            }
        }

        // Fallback to default
        if (walletUIConfig.get(WalletUIConfig.SELECTED_CURRENCY) == null) {
            setDefaultExchangeCurrencyCode()
        }
    }

    private suspend fun setDefaultCurrency() {
        val countryCode = getCurrentCountry()
        log.info("Setting default currency:")

        try {
            log.info("Local Country: $countryCode")
            val l = Locale("", countryCode)
            val currency = Currency.getInstance(l)
            var newCurrencyCode = currency.currencyCode

            if (CurrencyInfo.hasObsoleteCurrency(newCurrencyCode)) {
                log.info("found obsolete currency: $newCurrencyCode")
                newCurrencyCode = CurrencyInfo.getUpdatedCurrency(newCurrencyCode)
            }

            // check to see if we use a different currency code for exchange rates
            newCurrencyCode = CurrencyInfo.getOtherName(newCurrencyCode)
            log.info("Setting Local Currency: $newCurrencyCode")
            walletUIConfig.set(WalletUIConfig.SELECTED_CURRENCY, newCurrencyCode)

            // Fallback to default
            if (walletUIConfig.get(WalletUIConfig.SELECTED_CURRENCY) == null) {
                setDefaultExchangeCurrencyCode()
            }
        } catch (x: IllegalArgumentException) {
            log.info("Cannot obtain currency for $countryCode: ", x)
            setDefaultExchangeCurrencyCode()
        }
    }

    private suspend fun setDefaultExchangeCurrencyCode() {
        log.info("Using default Country: US")
        log.info(
            "Using default currency: " +
                org.dash.wallet.common.util.Constants.DEFAULT_EXCHANGE_CURRENCY
        )
        walletUIConfig.set(
            WalletUIConfig.SELECTED_CURRENCY,
            org.dash.wallet.common.util.Constants.DEFAULT_EXCHANGE_CURRENCY
        )
    }

    private fun getCurrentCountry(): String {
        return LocaleList.getDefault()[0].country
    }

    // DashPay

    fun reportContactRequestTime() {
        contactRequestTimer?.logTiming()
        contactRequestTimer = null
    }

    private fun forceUpdateNotificationCount() {
        contactRequestNotificationService.refreshCountInBackground()
        viewModelScope.launch(Dispatchers.IO) {
            platformSyncService.updateContactRequests()
        }
    }

    private var lastContactResumeRefreshMs = 0L

    /**
     * Force a network contact-request refresh when the user returns to the
     * home screen. The periodic [PlatformSyncService] poll is scoped to the
     * blockchain service, which auto-tears-down after a few minutes and does
     * not reliably re-arm the ticker across service restarts — leaving
     * multi-minute windows (even in foreground) where contact requests and
     * acceptances aren't fetched. Opening the Contacts screen already forces a
     * poll; this closes the gap for the home screen too so the notification
     * bell refreshes without the user having to drill in.
     *
     * Throttled to [CONTACT_RESUME_REFRESH_THROTTLE_MS] so rapid app switching
     * can't hammer the network, and gated on an established identity + a synced
     * chain (the underlying [PlatformSyncService.updateContactRequests] also
     * self-gates, but skipping the coroutine hop when there's nothing to do
     * keeps resume cheap). Safe no-op for users without a DashPay identity.
     */
    fun refreshContactsOnResume() {
        if (!identityRepository.hasBlockchainIdentity || _isBlockchainSynced.value != true) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastContactResumeRefreshMs < CONTACT_RESUME_REFRESH_THROTTLE_MS) {
            return
        }
        lastContactResumeRefreshMs = now
        forceUpdateNotificationCount()
    }

    suspend fun dismissUsernameCreatedCardIfDone(): Boolean {
        val data = blockchainIdentityDataDao.loadBase()

        if (data.creationState == IdentityCreationState.DONE) {
            identityRepository.doneAndDismiss()
            return true
        }

        return false
    }

    fun dismissUsernameCreatedCard() {
        viewModelScope.launch {
            identityRepository.doneAndDismiss()
        }
    }

    fun joinDashPay() {
        showCreateUsernameEvent.call()
    }

    fun startBlockchainService() {
        walletApplication.startBlockchainService(true)
    }

    suspend fun getProfile(profileId: String): DashPayProfile? {
        return platformRepo.loadProfileByUserId(profileId)
    }

    /**
     * The requested username in the user's own DISPLAY form ("contested1"),
     * never the DPNS-normalized label ("c0ntested1"). The identity restore
     * path historically persisted the normalized label into the USERNAME
     * pref (observed live on the More-screen tile), so when the stored
     * value matches a known request's normalizedLabel, the request's
     * display label wins — see [resolveRequestedUsernameDisplay].
     */
    suspend fun getRequestedUsername(): String {
        val stored = blockchainIdentityDataDao.get(BlockchainIdentityConfig.USERNAME) ?: ""
        if (stored.isEmpty()) return stored
        val identityId = blockchainIdentityDataDao.get(BlockchainIdentityConfig.IDENTITY_ID)
        val candidates = try {
            usernameRequestDao.getRequestsByNormalizedLabel(stored)
        } catch (e: Exception) {
            emptyList()
        }
        return resolveRequestedUsernameDisplay(stored, identityId, candidates)
    }
    suspend fun getInviteHistory() = invitationsDao.loadAll()

    private fun combineLatestData(): Boolean {
        return if (!Constants.SUPPORTS_PLATFORM) {
            log.info("platform is not supported")
            false
        } else {
            val isPlatformAvailable = isPlatformAvailable.value
            val identity = blockchainIdentity.value
            val noIdentityCreatedOrInProgress =
                identity == null || identity.creationState == IdentityCreationState.NONE
            log.info(
                "platform available: {}; no identity creation is progress: {}",
                isPlatformAvailable,
                noIdentityCreatedOrInProgress
            )
            return /*isSynced &&*/ isPlatformAvailable && noIdentityCreatedOrInProgress
        }
    }

    private fun startContactRequestTimer() {
        contactRequestTimer = AnalyticsTimer(
            analytics,
            log,
            AnalyticsConstants.Process.PROCESS_CONTACT_REQUEST_RECEIVE
        )
    }

    fun addCoinJoinToWallet() {
        try {
            val encryptionKey = platformRepo.getWalletEncryptionKey()
                ?: throw IllegalStateException("cannot obtain wallet encryption key")
            (walletApplication.wallet as WalletEx).initializeCoinJoin(encryptionKey, 0)
        } catch (e: Exception) {
            log.error("problem adding CoinJoin support to wallet: ", e)
        }
    }

    fun observeMostRecentTransaction() = walletData.observeMostRecentTransaction().distinctUntilChanged()

    /** Delegates to [TxDisplayCacheService.forceRebuildTransactionCache]. */
    fun forceRebuildTransactionCache() = txDisplayCacheService.forceRebuildTransactionCache()

    /** Delegates to [TxDisplayCacheService.getTransactionWrapper]. */
    fun getTransactionWrapper(rowId: String): TransactionWrapper? =
        txDisplayCacheService.getTransactionWrapper(rowId)

    /** Delegates to [TxDisplayCacheService.loadGroupWrapper]. */
    suspend fun loadGroupWrapper(rowId: String): TransactionWrapper? =
        txDisplayCacheService.loadGroupWrapper(rowId)

    fun metadataReminder() {
        viewModelScope.launch {
            if (hasIdentity && !dashPayConfig.isTransactionMetadataInfoShown()) {
                // have there been 10 transactions since the last update?
                val installedDate = dashPayConfig.getMetadataFeatureInstalled()
                walletData.wallet?.let { wallet: Wallet ->
                    // O(transaction count) under dashj's wallet read lock — must never
                    // run on Dispatchers.Main.immediate, which is what a bare
                    // viewModelScope.launch gives you. On a large CoinJoin wallet this
                    // is a multi-second main-thread stall (i.e. a guaranteed ANR).
                    val count = withContext(Dispatchers.IO) {
                        wallet.getTransactions(true).count { tx ->
                            tx.updateTime.time > installedDate
                        }
                    }
                    if (count >= 10) {
                        _remindMetadata.value = true
                    }
                }
            }
        }
    }

    private fun updateSyncStatus(state: BlockchainState) {
        // Dedup against lastIsBlockchainSynced, NOT _isBlockchainSynced.value: this runs on the
        // Dispatchers.IO collector, but LiveData.value is only updated on the main thread once the
        // runnable posted by postValue() is processed, so a background-thread read of .value can
        // observe a stale value and cause missed/redundant posts.
        val isSynced = state.isSynced()
        if (lastIsBlockchainSynced != isSynced) {
            lastIsBlockchainSynced = isSynced
            _isBlockchainSynced.postValue(isSynced)
        }
        _isBlockchainSyncFailed.postValue(state.syncFailed())
        _isNetworkUnavailable.postValue(state.impediments.contains(BlockchainState.Impediment.NETWORK))
    }

    private fun updatePercentage(state: BlockchainState) {
        var percentage = state.percentageSync
        if (state.replaying && state.percentageSync == 100) {
            percentage = 0
        }
        _blockchainSyncPercentage.postValue(percentage)
    }

    /**
     * Selects the cross-chain swap backend before entering the Dash DEX portal so
     * the portal doesn't inherit a stale provider left over from a previous Buy/Sell
     * selection. Mirrors BuyAndSellViewModel.setSwapBackend. SwapKit exposes both Buy
     * and Sell and falls back to Maya automatically when no SwapKit API key is set.
     */
    fun setSwapBackend(backend: SwapBackend) {
        swapProvider.setBackend(backend)
    }

    /**
     * Re-evaluate the mixed-funds prompt after the lock screen is dismissed:
     * if it engaged while the sheet was up (dismissing it) and no choice has
     * been recorded yet, `shouldPrompt()` is still true and the prompt is
     * re-fired. If a migration DID broadcast but its result is not visible
     * yet (the persisted in-flight marker), the sheet is re-fired too — it
     * opens straight in its processing presentation, so the confirmation
     * window is never an unexplained near-zero balance. Once the result
     * lands (marker cleared) this is a no-op.
     */
    fun recheckMixedFundsMigrationPrompt() {
        if (mixedFundsPromptSuppressed) return
        viewModelScope.launch {
            try {
                // The in-flight marker re-shows the PROCESSING presentation
                // (a broadcast migration whose result is not visible yet) —
                // but not "could not confirm" guidance the user already
                // closed, which would otherwise return on every resume;
                // shouldPrompt() covers the pre-decision forced choice.
                if (coinJoinFundsMigrationService.shouldPresentPrompt()) {
                    mixedFundsPromptShownThisSession = true
                    showMixedFundsMigration.postCall()
                }
            } catch (e: Exception) {
                log.error("mixed-funds migration prompt recheck error", e)
            }
        }
    }

    companion object {
        private const val TIME_SKEW_TOLERANCE = 3600000L // 1 hour
        /** Where an earlier version saved its filter ([de.schildbach.wallet.transactions.TxFilterType]); removed on start. */
        internal const val LEGACY_FILTER_KEY = "tx_direction"
        /** Retry cadence for the self-healing Platform-availability poll (see init). */
        private const val PLATFORM_AVAILABILITY_RETRY_MS = 30_000L

        /**
         * Throttle window for the on-resume contact-request refresh (see
         * [refreshContactsOnResume]). The background [PlatformSyncService]
         * ticker runs every 15s while its sync service is alive; matching that
         * cadence here means returning to the app never fires a redundant
         * network poll on top of a tick that just ran, while still refreshing
         * promptly across the multi-minute gaps left when the blockchain
         * service tears down and the ticker isn't re-armed.
         */
        private const val CONTACT_RESUME_REFRESH_THROTTLE_MS = 15_000L

        private val log = LoggerFactory.getLogger(MainViewModel::class.java)
    }
}

/**
 * The shielded part of the home header as a flow — host-testable: zero while
 * [enabledFlag] reads false, otherwise [homeShieldedBalance] over the live
 * sources; null while the amount is unknown.
 *
 * Fail closed: an error anywhere — the flag read included — emits null (the
 * header marks the shielded amount pending instead of ending the whole
 * home-balance flow on a stale total) and re-subscribes the whole branch
 * after [retryDelayMs], so it recovers once the reads do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun homeShieldedBalanceFlow(
    enabledFlag: Flow<Boolean>,
    live: () -> Flow<Dash>,
    status: () -> Flow<ShieldedSyncStatus>,
    reconciling: () -> Flow<Boolean>,
    identity: () -> Flow<IdentityShieldedBalance>,
    onError: (Throwable, Long) -> Unit,
    retryDelayMs: (Long) -> Long = ::readRetryDelayMs
): Flow<Dash?> = enabledFlag
    .distinctUntilChanged()
    .flatMapLatest { enabled ->
        if (!enabled) {
            flowOf(Dash.ZERO)
        } else {
            combine(live(), status(), reconciling(), identity()) { balance, syncStatus, spendReconciling, own ->
                homeShieldedBalance(syncStatus, balance, spendReconciling, own)
            }
        }
    }
    .retryWhen { e, attempt ->
        onError(e, attempt)
        emit(null)
        delay(retryDelayMs(attempt))
        true
    }
    .distinctUntilChanged()

/**
 * The shielded amount the home header adds to the L1 total — pure and
 * host-testable. `observeShieldedBalance()` reads `Dash.ZERO` until the
 * runtime is READY and during a re-scan, so only a READY balance is used;
 * otherwise the amount is unknown (null) and the header shows it as pending.
 * The persisted last-known balance is deliberately NOT used here: it is one
 * install-wide value that can't be proven to belong to the loaded wallet.
 *
 * While a local shielded spend is reconciling ([spendReconciling]) the amount
 * is unknown too, even while READY (READY persists through later passes, so
 * it does not mean the spend has settled). The header ADDS this amount to the
 * live Core balance: after a Shielded → own-Core withdrawal Core can see the
 * payout before the note store reflects the debit, so any pre-spend figure —
 * the raw store's or the More card's held display value — would count the
 * same funds twice. [live] is therefore the raw store
 * (`observeShieldedBalance`), never the display hold.
 *
 * Platform identity is deliberately NOT consulted: with the shielded flag
 * on, `SdkWalletBinder` binds identity-free wallets too (fund → shield →
 * create identity), so a wallet without an identity can hold shielded
 * funds. Ownership comes from the bound runtime itself — the service tears
 * its READY state down when it stops.
 *
 * The Identity Shielded balance ([identity], MO-1242) is money the wallet can
 * spend too, so it is added: none when the user has no registered identity,
 * and while it is unknown the whole shielded part is unknown.
 */
internal fun homeShieldedBalance(
    status: ShieldedSyncStatus,
    live: Dash,
    spendReconciling: Boolean,
    identity: IdentityShieldedBalance
): Dash? {
    if (status != ShieldedSyncStatus.READY || spendReconciling) return null
    return when (identity) {
        IdentityShieldedBalance.None -> live
        IdentityShieldedBalance.Unknown -> null
        is IdentityShieldedBalance.Known -> live + identity.balance
    }
}

/**
 * Pick the DISPLAY form of the requested username, pure and host-testable.
 *
 * [stored] is whatever the USERNAME pref holds — the display form the user
 * typed ("contested1") on the direct creation path, but the DPNS-normalized
 * label ("c0ntested1", homoglyphs folded o→0/l→1) when the identity restore
 * path persisted `blockchainIdentity.primaryUsername` from the contested-
 * names index. [candidates] are the locally known username requests whose
 * normalizedLabel equals [stored]; the one belonging to [identityId] (any,
 * when the identity is unknown) carries the display label the contender
 * document was created with. Falls back to [stored] when no request
 * matches — never worse than the old behavior.
 */
internal fun resolveRequestedUsernameDisplay(
    stored: String,
    identityId: String?,
    candidates: List<UsernameRequest>
): String {
    val match = candidates.firstOrNull { identityId == null || it.identity == identityId }
        ?: return stored
    return match.username.ifEmpty { stored }
}
