/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.features.exploredash.ui.dashspend

import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.*
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.money.MoneyFormat
import org.dash.wallet.common.money.fiatToDash
import org.dash.wallet.common.money.moneyFormat
import org.dash.wallet.common.observeTotalDashBalance
import org.dash.wallet.common.services.*
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.util.Constants
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderDao
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.DenominationType
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.UpdatedMerchantDetails
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.data.explore.MerchantDao
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.repository.DashSpendRepository
import org.dash.wallet.features.exploredash.repository.DashSpendRepositoryFactory
import org.dash.wallet.features.exploredash.repository.PiggyCardsRepository
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.dash.wallet.features.exploredash.utils.CTXSpendConstants
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.dash.wallet.features.exploredash.utils.PiggyCardsConstants
import org.dash.wallet.features.exploredash.utils.PiggyCardsConstants.SUPPORT_PIGGY_CARDS_TEST_MERCHANT
import org.dash.wallet.features.exploredash.utils.PiggyCardsTestMerchants
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import javax.inject.Inject

data class DashSpendState(
    val email: String? = null,
    val isLoggedIn: Boolean = false
)

data class GiftCardOrderItem(
    val value: Double = 0.00,
    val quantity: Int = 1,
    var productId: Int = 0
) {
    companion object {
        val DEFAULT = GiftCardOrderItem()
    }
    val valueAsString: String
        get() = DecimalFormat.getNumberInstance().apply {
            minimumFractionDigits = 2
        }.format(value)
}

data class GiftCardShoppingCart constructor(
    private val items: ArrayList<GiftCardOrderItem>
) {
    constructor(items: List<GiftCardOrderItem>) : this(ArrayList(items))
    constructor(value: Double, quantity: Int) :
        this(arrayListOf(GiftCardOrderItem(value, quantity)))

    fun add(item: GiftCardOrderItem) = items.add(item)
    fun copy(): GiftCardShoppingCart {
        return GiftCardShoppingCart(
            items.map { it.copy() }
        )
    }
    fun first() = items.first()
    fun get(index: Int) = items[index]
    fun<R> map(transform: (GiftCardOrderItem) -> R): List<R> = items.map(transform)
    fun<R> mapIndexed(transform: (Int, GiftCardOrderItem) -> R): List<R> = items.mapIndexed(transform)

    fun forEach(function: (GiftCardOrderItem) -> Unit) {
        items.forEach(function)
    }
    fun cardCount(): Int = items.sumOf { it.quantity }
}

/** How far a gift card purchase has got, held by the view model so it survives dialog recreation. */
enum class GiftCardSubmissionState {
    IDLE,

    /** A payment is being submitted right now. */
    IN_PROGRESS,

    /** Submitted with an unknown result. It may have reached the merchant, so never resubmit. */
    PENDING,

    /** Paid for. */
    COMPLETED
}

/** A second purchase was attempted while one was already submitted or unresolved. */
class DuplicateGiftCardSubmissionException(val state: GiftCardSubmissionState) :
    Exception("A gift card purchase is already $state")

@HiltViewModel
class DashSpendViewModel @Inject constructor(
    private val walletDataProvider: WalletDataProvider,
    exchangeRates: ExchangeRatesProvider,
    var configuration: Configuration,
    private val sendPaymentService: SendPaymentService,
    private val repositoryFactory: DashSpendRepositoryFactory,
    private val transactionMetadata: TransactionMetadataProvider,
    private val giftCardDao: GiftCardDao,
    private val giftCardProviderDao: GiftCardProviderDao,
    networkState: NetworkStateInt,
    private val analytics: AnalyticsService,
    private val savedStateHandle: SavedStateHandle,
    private val exploreDao: MerchantDao,
    private val ctxSpendConfig: CTXSpendConfig,
    blockchainStateProvider: BlockchainStateProvider,
    private val unresolvedPayments: UnresolvedPaymentsProvider
) : ViewModel() {

    companion object {
        private val log = LoggerFactory.getLogger(DashSpendViewModel::class.java)

        const val DEFAULT_UNRESOLVED_OBSERVATION_RETRY_MS = 1_000L

        /** Test seam: the first wait before observing pending payments again after a failed read. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        var unresolvedObservationRetryDelayMs = DEFAULT_UNRESOLVED_OBSERVATION_RETRY_MS

        /** The longest wait between attempts to observe pending payments again. */
        private const val UNRESOLVED_OBSERVATION_RETRY_MAX_MS = 60_000L

        /** Reads of the fee reserve before one whose balance moved under it is kept. */
        private const val FEE_RESERVE_READ_ATTEMPTS = 3

        /** Decimal places a card discount is priced to: discounts are whole hundredths of a percent. */
        private const val DISCOUNT_SCALE = 6

        private const val MERCHANT_ID_KEY = "merchant_id"
        private const val BALANCE_KEY = "balance"
        private const val SELECTED_PROVIDER_KEY = "selected_provider"
    }

    var selectedProvider: GiftCardProviderType? = null
        set(value) {
            field = value
            savedStateHandle[SELECTED_PROVIDER_KEY] = value?.name
        }
    private var stateTrackingJob: Job? = null

    private val providers: Map<GiftCardProviderType, DashSpendRepository> by lazy {
        mapOf(
            GiftCardProviderType.CTX to repositoryFactory.create(GiftCardProviderType.CTX),
            GiftCardProviderType.PiggyCards to repositoryFactory.create(GiftCardProviderType.PiggyCards),
            GiftCardProviderType.CardsRelay to repositoryFactory.create(GiftCardProviderType.CardsRelay)
        )
    }
    private val ctxSpendRepository = providers[GiftCardProviderType.CTX]!!
    private val piggyCardsRepository = providers[GiftCardProviderType.PiggyCards]!!
    private val cardsRelayRepository = providers[GiftCardProviderType.CardsRelay]!!

    val dashFormat: MoneyFormat
        get() = configuration.moneyFormat

    private val _balance = MutableLiveData<Dash>().apply {
        savedStateHandle.get<Long>(BALANCE_KEY)?.let {
            value = Dash.valueOf(it)
        }
    }
    val balance: LiveData<Dash>
        get() = _balance

    /**
     * A balance and the fee reserve read against it, published as one value so a purchase screen
     * never pairs a reserve with a balance it was not read for.
     *
     * [feeReserve] is what the purchase screens take off the balance before comparing a card's
     * cost with it. When the payment engine gives its Max ([SendPaymentService.maxSendable]),
     * whatever the balance holds above that Max, so the ceiling is the Max itself: the fee, and
     * any coins a payment cannot spend. Otherwise the fee headroom
     * ([SendPaymentService.sendFeeReserve]). The flat reserve until the first read.
     */
    data class PurchaseFunds(
        val balance: Dash?,
        val feeReserve: Dash,
        /** Whether [feeReserve] was taken against the engine's Max read with [balance]. */
        val readAgainstMax: Boolean = false
    ) {
        /**
         * What is left of [balance] for a purchase once [feeReserve] is held back; zero when the
         * balance does not cover it, null while the balance is unknown. The purchase screens
         * compare a card's cost with this, not with the whole balance, so an order is never
         * placed that the payment cannot fund.
         */
        val ceiling: Dash?
            get() = balance?.let { Dash.valueOf((it.duffs - feeReserve.duffs).coerceAtLeast(0L)) }
    }

    private val _purchaseFunds = MutableStateFlow(PurchaseFunds(_balance.value, Constants.SEND_FEE_RESERVE))
    val purchaseFunds: StateFlow<PurchaseFunds> = _purchaseFunds.asStateFlow()

    val balanceWithDiscount: Dash?
        get() = _giftCardMerchant.value?.let { merchant -> withDiscount(_purchaseFunds.value, merchant) }

    /**
     * The face value of cards [funds] can pay for at [merchant]'s discount; null while the
     * balance is unknown. The reserve comes off the balance before the discount is applied: the
     * discounted payment and its fee both come out of the balance. Negative when the balance is
     * below the reserve, and left so: the amount screen reads a zero ceiling as "no limit".
     * A balance equal to the reserve leaves nothing: one duff short, not zero.
     */
    private fun withDiscount(funds: PurchaseFunds, merchant: Merchant): Dash? = funds.balance?.let { balance ->
        val payable = (balance.duffs - funds.feeReserve.duffs).let { if (it == 0L) -1L else it }
        Dash.valueOf((payable / (1.0 - merchant.savingsFraction)).toLong())
    }

    /** What [checkCartAgainstCeiling] found. */
    enum class CartCheck {
        FITS,
        TOO_BIG,

        /**
         * The ceiling cannot be told now: the reserve read failed, or the engine builds the
         * payment and could not give its Max (the scan is not at the tip, as during a DashPay
         * rewind, when the shown balance is held and is not what the engine can spend).
         */
        UNKNOWN
    }

    /**
     * Whether the cart can still be paid for, checked once the user has authenticated and before
     * the provider is asked for an order. The ceiling is read again here, so an order is never
     * placed against one read before the confirmation, and only this read counts: one that fails,
     * or that finds no Max where the engine builds the payment
     * ([SendPaymentService.paysWithinMaxSendable]), is [CartCheck.UNKNOWN], not the last snapshot.
     * The cart is priced at [cartPrice], the price the confirmation shows.
     */
    suspend fun checkCartAgainstCeiling(): CartCheck {
        val funds = readFeeReserve() ?: return CartCheck.UNKNOWN
        // Reposted as the other reads do, so the amount screen's limit follows this read too.
        funds.balance?.let(_balance::postValue)
        if (!funds.readAgainstMax && sendPaymentService.paysWithinMaxSendable()) return CartCheck.UNKNOWN
        val rate = _exchangeRate.value ?: return CartCheck.UNKNOWN
        val ceiling = funds.ceiling ?: return CartCheck.UNKNOWN
        val cost = rate.fiatToDash(FiatValue.parseFiat(Constants.USD_CURRENCY, cartPrice().toPlainString()))
        return if (cost.isGreaterThan(ceiling)) CartCheck.TOO_BIG else CartCheck.FITS
    }

    /**
     * What the cart costs in USD, rounded up to the cent: each denomination at its own discount
     * ([getGiftCardDiscount]), not the merchant's best. The one price the confirmation shows and
     * checkout checks against the ceiling, so the two never differ by a cent.
     */
    fun cartPrice(): BigDecimal = priceOf(giftCardOrderInfo.value)

    /**
     * What [cards] (denomination to quantity) cost in USD at the selected provider's discount for
     * each denomination. Rounded up to the cent, except for CardsRelay, which quotes to the
     * nearest cent: rounding up there shows a cent more than the order will ask for.
     */
    fun priceOf(cards: Map<Double, Int>): BigDecimal =
        cards.entries.sumOf { (denomination, quantity) ->
            denomination.toBigDecimal()
                .multiply(quantity.toBigDecimal())
                // In decimal: 1.0 - 0.0247 is 0.9753000000000001 as a double, which rounds a
                // $500 card up to $487.66 instead of $487.65. The discount itself can carry a
                // double's error too (PiggyCards' (4.3 - 1.5) / 100 is 0.027999999999999997);
                // discounts are whole hundredths of a percent, so six places drop only that.
                .multiply(
                    BigDecimal.ONE.subtract(
                        getGiftCardDiscount(denomination).toBigDecimal().setScale(DISCOUNT_SCALE, RoundingMode.HALF_UP)
                    )
                )
        }.setScale(
            2,
            if (selectedProvider == GiftCardProviderType.CardsRelay) RoundingMode.HALF_UP else RoundingMode.UP
        )

    /**
     * Reads the fee reserve again and republishes the balance, so a screen that opens after a
     * failed or early read does not keep the flat reserve until the balance next changes.
     */
    fun refreshFeeReserve() {
        viewModelScope.launch {
            // The balance the reserve was taken against, not [_balance]'s value: a post still
            // pending is not in it yet, and reposting the older value would replace it. A newer
            // balance is posted after this by the collector, which reads its own reserve first.
            readFeeReserve()?.balance?.let(_balance::postValue)
        }
    }

    /**
     * The newest balance the wallet reported, set before it is posted. What a reserve read is
     * taken against and what a refresh republishes. The saved balance until the first report.
     */
    @Volatile
    private var latestBalance: Dash? = _balance.value

    /** One read at a time, so an older read never publishes over a newer one. */
    private val feeReserveRead = Mutex()

    /**
     * Reads the reserve against [latestBalance], publishes it and returns it; null when the read
     * failed. Taken against the engine's Max, the reserve is only right for the balance it was
     * read with, so a read that the balance overtakes is repeated (a few times; a balance that
     * keeps moving is followed by the collector's own reads).
     */
    private suspend fun readFeeReserve(): PurchaseFunds? = feeReserveRead.withLock {
        try {
            var funds = fundsFor(latestBalance)
            repeat(FEE_RESERVE_READ_ATTEMPTS - 1) {
                if (latestBalance == funds.balance) return@repeat
                funds = fundsFor(latestBalance)
            }
            _purchaseFunds.value = funds
            funds
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The amount screen follows the new balance with the last reserve; it is only a
            // guide. Checkout does not use this: it reads again ([checkCartAgainstCeiling]).
            log.warn("could not read the send fee reserve; keeping {}", _purchaseFunds.value.feeReserve, e)
            _purchaseFunds.value = _purchaseFunds.value.copy(balance = latestBalance, readAgainstMax = false)
            null
        }
    }

    private suspend fun fundsFor(balance: Dash?): PurchaseFunds {
        val max = sendPaymentService.maxSendable()
        return if (max != null && balance != null) {
            PurchaseFunds(balance, Dash.valueOf((balance.duffs - max.duffs).coerceAtLeast(0L)), readAgainstMax = true)
        } else {
            PurchaseFunds(balance, sendPaymentService.sendFeeReserve())
        }
    }

    private val _dashSpendState = MutableStateFlow(DashSpendState())
    val dashSpendState: StateFlow<DashSpendState>
        get() = _dashSpendState.asStateFlow()

    private val _exchangeRate: MutableLiveData<ExchangeRate> = MutableLiveData()
    val usdExchangeRate: LiveData<ExchangeRate>
        get() = _exchangeRate

    private val _isFixedDenomination = MutableStateFlow<Boolean?>(null)
    val isFixedDenomination: StateFlow<Boolean?> = _isFixedDenomination.asStateFlow()

    private val _isFixedDenominationMultiple = MutableStateFlow<Boolean?>(null)
    val isFixedDenominationMultiple: StateFlow<Boolean?> = _isFixedDenominationMultiple.asStateFlow()

    private val _giftCardOrderInfo = MutableStateFlow<Map<Double, Int>>(emptyMap())
    val giftCardOrderInfo: StateFlow<Map<Double, Int>> = _giftCardOrderInfo.asStateFlow()

    val isNetworkAvailable = networkState.isConnected.asLiveData()

    private val _giftCardMerchant = MutableStateFlow<Merchant?>(null)
    val giftCardMerchant: StateFlow<Merchant?> = _giftCardMerchant.asStateFlow()

    /**
     * The merchant whose CardsRelay details this view model last read live and found enabled. Null
     * while a read is pending or after one failed: CardsRelay orders only from those live details,
     * so a confirmation restored after a rotation cannot order before the new read succeeds.
     */
    @Volatile
    private var cardsRelayLiveDetailsFor: String? = null

    /**
     * Whether [purchaseGiftCard] can order from the merchant now held: always for CTX and PiggyCards, and for
     * CardsRelay only while that merchant's live details are loaded.
     */
    fun canOrderFromHeldDetails(): Boolean = selectedProvider != GiftCardProviderType.CardsRelay ||
        _giftCardMerchant.value?.merchantId.let { it != null && it == cardsRelayLiveDetailsFor }

    fun setGiftCardMerchant(merchant: Merchant?) {
        log.info(
            "setGiftCardMerchant called with merchant: ${merchant?.name}, denominations: ${merchant?.denominations}"
        )
        _giftCardMerchant.value = merchant
        // Save merchant ID to state handle for restoration
        savedStateHandle[MERCHANT_ID_KEY] = merchant?.merchantId
    }

    var minCardPurchaseDash: Dash = Dash.ZERO
    var minCardPurchaseFiat: FiatValue = FiatValue.valueOf(Constants.USD_CURRENCY, 0)
    var maxCardPurchaseDash: Dash = Dash.ZERO
    var maxCardPurchaseFiat: FiatValue = FiatValue.valueOf(Constants.USD_CURRENCY, 0)

    var openedCTXSpendTermsAndConditions = false

    private val _isBlockchainReplaying = MutableStateFlow(false)
    val isBlockchainReplaying = _isBlockchainReplaying.asStateFlow()

    init {
        exchangeRates
            .observeExchangeRate(Constants.USD_CURRENCY)
            .onEach(_exchangeRate::postValue)
            .launchIn(viewModelScope)

        walletDataProvider
            .observeTotalDashBalance()
            .distinctUntilChanged()
            .onEach { balance ->
                // The reserve follows the coins the balance is made of. A failed read keeps the
                // last one; the flat reserve until the first succeeds.
                latestBalance = balance
                readFeeReserve()
                _balance.postValue(balance)
            }
            .launchIn(viewModelScope)

        // Save balance changes to SavedStateHandle
        _balance.observeForever { balance ->
            savedStateHandle[BALANCE_KEY] = balance?.duffs
        }

        blockchainStateProvider.observeState()
            .filterNotNull()
            .combine(blockchainStateProvider.observeFirstSyncDone()) { state, firstSyncDone ->
                // Same gate as SendCoinsViewModel: a not-yet-synced wallet
                // cannot pay, so it reuses the REPLAYING signal (and its
                // translated hint) instead of letting the send fail deep in
                // the SDK path and surfacing raw exception text. The
                // persisted `replaying` flag itself is untouched. Only until
                // the wallet has finished its first scan: after that a
                // catch-up does not block a purchase; a sync failure still does.
                _isBlockchainReplaying.value = state.blocksFixedPayment(firstSyncDone)
            }
            .launchIn(viewModelScope)

        // The engine's Max can change while the total does not: a replay rebuilds the ledger
        // behind a held total, and coins confirm without moving it. Read the reserve again when
        // the sync state moves (a replay starts or ends, a block arrives), so the ceiling is not
        // left at a figure read mid-replay until the balance next changes.
        blockchainStateProvider.observeState()
            .filterNotNull()
            // The scan reaching the tip too: the replay flag and the header height can both
            // stay put while it does, and the engine's Max becomes readable then.
            .map { Triple(it.replaying, it.bestChainHeight, it.percentageSync == 100) }
            .distinctUntilChanged()
            .onEach { readFeeReserve()?.balance?.let(_balance::postValue) }
            .launchIn(viewModelScope)
        // ...and when the engine's Max becomes readable or stops being, by the engine's own
        // evidence: a reconnect at the same height can change it with none of the above moving.
        sendPaymentService.observeMaxSendableReadable()
            .onEach { readFeeReserve()?.balance?.let(_balance::postValue) }
            .launchIn(viewModelScope)
    }

    suspend fun purchaseGiftCard(): List<GiftCardInfo> = withContext(Dispatchers.IO) {
        _giftCardMerchant.value?.merchantId?.let {
            ctxSpendConfig.set(CTXSpendConfig.PREFS_LAST_PURCHASE_START, System.currentTimeMillis())
            val giftCardOrderShoppingCart = GiftCardShoppingCart(
                giftCardOrderInfo.value.map {
                    GiftCardOrderItem(
                        it.key,
                        it.value
                    )
                }
            )
            val provider = giftCardProviderDao.getProviderByMerchantId(it, selectedProvider!!.name)
            when (selectedProvider) {
                GiftCardProviderType.CTX -> {
                    try {
                        ctxSpendRepository.orderGiftcard(
                            merchantId = provider!!.sourceId,
                            fiatCurrency = Constants.USD_CURRENCY,
                            order = giftCardOrderShoppingCart,
                            cryptoCurrency = Constants.DASH_CURRENCY
                        )
                    } catch (e: CTXSpendException) {
                        log.error("purchaseGiftCard error: CTXSpendException", e)
                        throw e
                    } catch (e: Exception) {
                        log.error("purchaseGiftCard error: {}", e::class.java.simpleName, e)
                        throw CTXSpendException(
                            "purchaseGiftCard error: ${e.message}",
                            ServiceName.CTXSpend,
                            null,
                            null,
                            e
                        )
                    }
                }
                GiftCardProviderType.PiggyCards -> {
                    try {
                        piggyCardsRepository.orderGiftcard(
                            cryptoCurrency = Constants.DASH_CURRENCY,
                            merchantId = provider!!.sourceId,
                            order = giftCardOrderShoppingCart,
                            fiatCurrency = Constants.USD_CURRENCY
                        )
                    } catch (e: CTXSpendException) {
                        log.error("purchaseGiftCard error: CTXSpendException", e)
                        throw e
                    } catch (e: Exception) {
                        log.error("purchaseGiftCard error: {}", e::class.java.simpleName, e)
                        throw CTXSpendException(
                            "purchaseGiftCard error: ${e.message}",
                            ServiceName.PiggyCards,
                            null,
                            null,
                            e
                        )
                    }
                }
                GiftCardProviderType.CardsRelay -> {
                    if (cardsRelayLiveDetailsFor != it) {
                        log.warn("CardsRelay order refused: the live details of {} are not loaded", it)
                        throw CTXSpendException(
                            "purchaseGiftCard error: the card's live details are not loaded",
                            ServiceName.CardsRelay
                        )
                    }
                    try {
                        cardsRelayRepository.orderGiftcard(
                            cryptoCurrency = Constants.DASH_CURRENCY,
                            merchantId = provider!!.sourceId,
                            order = giftCardOrderShoppingCart,
                            fiatCurrency = Constants.USD_CURRENCY
                        )
                    } catch (e: CTXSpendException) {
                        log.error("purchaseGiftCard error: CTXSpendException", e)
                        throw e
                    } catch (e: Exception) {
                        log.error("purchaseGiftCard error: {}", e::class.java.simpleName, e)
                        throw CTXSpendException(
                            "purchaseGiftCard error: ${e.message}",
                            ServiceName.CardsRelay,
                            null,
                            null,
                            e
                        )
                    }
                }

                null -> {
                    throw IllegalArgumentException("no giftcard provider")
                }
            }
        } ?: throw CTXSpendException("purchaseGiftCard error: no merchant")
    }

    private val _submissionState = MutableStateFlow(GiftCardSubmissionState.IDLE)

    /** What the claimed purchase was confirmed with ([tryStartSubmission]); taken by [payAndRecordOrder]. */
    private val purchaseContext = java.util.concurrent.atomic.AtomicReference<GiftCardPurchaseContext?>(null)

    /**
     * The screen state a purchase is paid and recorded with, read without suspending. The
     * selection lives on this navigation-scoped view model and stays writable, while
     * [payAndRecordOrder] is NonCancellable and outlives the screen that started it; reading it
     * after any wait would attribute the payment to whatever was picked meanwhile.
     *
     * The provider, not the merchant's source field: those disagree for a PiggyCards order on a
     * CTX-sourced merchant, and the provider is what GiftCardDetailsViewModel routes by.
     */
    private fun currentPurchaseContext() = GiftCardPurchaseContext(
        session = sendPaymentService.currentWalletSession(),
        provider = selectedProvider?.serviceName ?: ServiceName.CTXSpend,
        merchantName = _giftCardMerchant.value?.name ?: "",
        merchantIconUrl = _giftCardMerchant.value?.logoLocation
    )

    /**
     * What the wallet has on disk about a payment that outlived the screen which sent it. The
     * in-memory state above cannot answer that: it is created fresh as IDLE every time this view
     * model is, while the merchant may still be holding a transaction from before the process
     * died. Kept as a flow rather than read once, so resolving the payment - committed once the
     * network shows it, or released once it is judged never sent - lifts the block by itself and
     * does not shut the user out of gift cards for good.
     *
     * Null until the store has actually been read. A plain false there would make "we have not
     * looked yet" indistinguishable from "nothing is pending", which is the one direction this
     * flag must never guess in: every reader below treats anything other than an explicit false
     * as a reason to refuse. A read that fails publishes null for the same reason (unknown, so
     * blocked), and the observation is started again with backoff rather than left completed: a
     * completed flow is never restarted by [SharingStarted.Eagerly], and a transient storage error
     * would otherwise block gift cards for the rest of this view model's life even after storage
     * recovered.
     */
    private val unresolvedPurchaseOnDisk: StateFlow<Boolean?> = unresolvedPayments
        .observeUnresolvedGiftCardPurchase()
        .map<Boolean, Boolean?> { it }
        .retryWhen { cause, attempt ->
            if (cause is CancellationException) return@retryWhen false
            log.error("could not read pending payments; keeping gift card purchases blocked and retrying", cause)
            emit(null)
            delay(
                (unresolvedObservationRetryDelayMs shl attempt.coerceAtMost(6).toInt())
                    .coerceAtMost(UNRESOLVED_OBSERVATION_RETRY_MAX_MS)
            )
            true
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Survives dialog recreation because this view model is scoped to the navigation graph, not
     * to a fragment, so a dialog rebuilt after the activity is destroyed still sees that a
     * purchase is outstanding, and survives process death through the durable record above.
     *
     * An in-memory state other than IDLE is reported as it stands: it describes this session's own
     * submission, which the store has nothing to say about while it is still under way.
     */
    val submissionState: StateFlow<GiftCardSubmissionState> =
        combine(_submissionState, unresolvedPurchaseOnDisk) { state, unresolved ->
            if (state == GiftCardSubmissionState.IDLE && unresolved != false) {
                GiftCardSubmissionState.PENDING
            } else {
                state
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, GiftCardSubmissionState.PENDING)

    /**
     * Starts a new purchase from a clean state. Called only when the confirmation screen is
     * genuinely created by the user, never when it is rebuilt after activity recreation, so an
     * outstanding purchase stays blocked while a later, separate order is still allowed.
     *
     * A submission that is still running is left alone: it belongs to a purchase already in
     * flight, and this view model outlives the screen that started it.
     *
     * One this session left unresolved is cleared, though, because this field is not what decides
     * whether the user may buy - [unresolvedPurchaseOnDisk] is, and it goes on saying so through
     * both [submissionState] and [tryStartSubmission] whatever is written here. Keeping the field
     * at PENDING as well would add nothing and take something away: this view model is scoped to
     * the navigation graph while the payment is not, so a transaction the verifier commits seconds
     * later, or releases after the grace period, would leave every later purchase dead until the
     * user happened to leave the graph. Clearing it here lets the block lift with the record that
     * justifies it, and not before.
     */
    fun beginNewPurchase() {
        if (_submissionState.value == GiftCardSubmissionState.IN_PROGRESS) {
            log.info("not resetting submission state, a purchase is still in progress")
            return
        }
        _submissionState.value = GiftCardSubmissionState.IDLE
        purchaseContext.set(null)
    }

    /**
     * Claims the right to submit, atomically, returning false when a purchase is already under
     * way or unresolved.
     *
     * Callers must claim before creating the order at the merchant. Leaving the claim to
     * [payAndRecordOrder] let two quick taps both get past the check and each create an order,
     * because the first had not reached that point yet. Release an unused claim with
     * [releaseUnusedSubmission].
     *
     * Needs the store to have said, in so many words, that nothing is outstanding. While the first
     * read is still in flight the honest answer is that we do not know, and handing out a claim on
     * that is how the same order gets paid for twice.
     */
    fun tryStartSubmission(): Boolean {
        val claimed = unresolvedPurchaseOnDisk.value == false &&
            _submissionState.compareAndSet(GiftCardSubmissionState.IDLE, GiftCardSubmissionState.IN_PROGRESS)
        if (claimed) {
            // What the user confirmed, taken at the tap: the wallet (review 4304575003) and the
            // provider and merchant (review 4307041834). The order is created at the merchant, and
            // more, before payAndRecordOrder runs; neither a wipe nor a new selection in between
            // may change who pays or how the purchase is recorded.
            purchaseContext.set(currentPurchaseContext())
        }
        return claimed
    }

    /** Gives back a claim that never reached submission, so the user can try again. */
    fun releaseUnusedSubmission() {
        if (_submissionState.compareAndSet(GiftCardSubmissionState.IN_PROGRESS, GiftCardSubmissionState.IDLE)) {
            purchaseContext.set(null)
        }
    }

    /**
     * Submits the payment and records the ordered cards as one operation that neither the
     * caller's lifecycle nor process death can pull apart.
     *
     * The cards are written while the transaction is built and before anything is sent, because
     * from that moment the payment can outlive this process: [PendingDirectPayment] keeps the
     * transaction and the provider, not the order ids or redemption challenges, and those exist
     * nowhere else. If the send then definitively fails, the rows are removed again.
     *
     * @throws DuplicateGiftCardSubmissionException if a purchase is already under way or
     *   unresolved, so a recreated dialog cannot pay for the same order twice.
     * @throws PaymentSubmissionPendingException if the submission result is unknown. The state
     *   stays [GiftCardSubmissionState.PENDING], blocking any further purchase.
     */
    suspend fun payAndRecordOrder(
        paymentUri: String,
        giftCards: List<GiftCardInfo>
    ): String {
        // Everything this purchase is paid and recorded with, bound before anything here can
        // suspend: what the user confirmed when the caller claimed at the tap
        // ([tryStartSubmission]), else the screen as it is now. The lookup and the IO dispatch
        // below both wait. The payment service refuses the purchase, with nothing sent, once its
        // wallet has been wiped or replaced (review 4304575003), and the provider and merchant
        // are never read again (review 4307041834).
        val context = purchaseContext.getAndSet(null) ?: currentPurchaseContext()
        return withContext(NonCancellable) {
            payAndRecordOrderNow(paymentUri, giftCards, context)
        }
    }

    private suspend fun payAndRecordOrderNow(
        paymentUri: String,
        giftCards: List<GiftCardInfo>,
        context: GiftCardPurchaseContext
    ): String {
        // Read the durable record here rather than trust the flow above: this runs on a claim that
        // may have been taken moments after the view model was built, before the store had been
        // read once, and the in-memory state says nothing about a payment from before the process
        // died. A claim is no protection against a purchase this process never saw.
        if (unresolvedPayments.hasUnresolvedGiftCardPurchase()) {
            throw DuplicateGiftCardSubmissionException(GiftCardSubmissionState.PENDING)
        }

        // Accepts a claim already made by the caller, and claims one itself otherwise, so this
        // stays a guard of last resort for any caller that does not pre-claim.
        if (_submissionState.value != GiftCardSubmissionState.IN_PROGRESS &&
            !_submissionState.compareAndSet(GiftCardSubmissionState.IDLE, GiftCardSubmissionState.IN_PROGRESS)
        ) {
            throw DuplicateGiftCardSubmissionException(_submissionState.value)
        }

        var recordedTxId: String? = null
        return try {
            val txId = createSendingRequestFromDashUri(paymentUri, context) { newTxId ->
                saveGiftCardDummy(newTxId, giftCards, context.merchantName)
                recordedTxId = newTxId
            }
            _submissionState.value = GiftCardSubmissionState.COMPLETED
            txId
        } catch (ex: PaymentSubmissionPendingException) {
            // The merchant may hold this payment, so the purchase stays blocked for good.
            _submissionState.value = GiftCardSubmissionState.PENDING
            throw ex
        } catch (e: Exception) {
            // Nothing was sent, or the send definitively failed, so any rows written for this
            // transaction describe an order that was never placed.
            recordedTxId?.let { txId ->
                try {
                    transactionMetadata.forgetTransaction(TxId.wrap(txId))
                } catch (ce: Exception) {
                    log.error("could not discard the order recorded for failed payment {}", txId, ce)
                }
            }
            _submissionState.value = GiftCardSubmissionState.IDLE
            throw e
        }
    }

    suspend fun createSendingRequestFromDashUri(
        paymentUri: String,
        context: GiftCardPurchaseContext,
        onTransactionCreated: (suspend (String) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        // Only the snapshot ([GiftCardPurchaseContext]) from here on, never the live selection.
        val provider = context.provider
        val merchantIconUrl = context.merchantIconUrl

        val txId = sendPaymentService.payAndGetTxId(
            paymentUri,
            provider,
            // The purchase screen cannot record this itself for a payment that stays unresolved:
            // marking a gift card transaction needs the transaction to be in the wallet. Carry it
            // so recovery can restore the expense category and merchant icon after committing.
            PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = merchantIconUrl),
            onTransactionCreated = onTransactionCreated,
            session = context.session
        )
        log.info("ctx spend transaction: $txId")
        // The payment is sent: from here on nothing may fail the purchase, or the caller would treat
        // it as unsent, discard the order and let the user pay again. The SDK routes attribute it
        // themselves from the recovery metadata; this covers the pre-cutover dashj route, and is
        // only cosmetic (expense category, merchant icon), so a failure is logged, not thrown.
        try {
            transactionMetadata.markGiftCardTransaction(TxId.wrap(txId), provider, merchantIconUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("could not mark sent gift card payment {} as a gift card purchase", txId, e)
        }
//        BitcoinURI(paymentUri).message?.let { memo ->
//            if (memo.isNotBlank()) {
//                transactionMetadata.setTransactionMemo(transaction.txId, memo)
//            }
//        }
        txId
    }

    /** updates merchant details according to the currently selected provider [selectedProvider]
     *
     */
    suspend fun updateMerchantDetails(merchant: Merchant): Merchant = refreshedMerchantDetails(merchant) ?: merchant

    /**
     * [merchant] with the selected provider's live details (amounts, stock, savings, enabled), or
     * null when they could not be read. [updateMerchantDetails] falls back to the cached merchant;
     * a caller that must not sell from cached data (CardsRelay) can refuse instead.
     */
    suspend fun refreshedMerchantDetails(merchant: Merchant): Merchant? = withContext(Dispatchers.IO) {
        val isCardsRelay = selectedProvider == GiftCardProviderType.CardsRelay
        if (isCardsRelay) {
            cardsRelayLiveDetailsFor = null
        }
        // previously this API call would only be made if we didn't have the min and max card values,
        // but now we need to call this every time to get an updated savings percentage and to see if
        // the merchant is enabled
        val response = try {
            getMerchant(merchant, selectedProvider!!.name)
        } catch (ex: Exception) {
            log.error("failed to get merchant ${merchant.merchantId}", ex)
            null
        }

        try {
            response?.let { apiResponse ->
                // Refresh the provider row that matches the selected provider. The cached
                // denominationsType from the explore dataset can disagree with what the
                // provider's API currently sells (e.g. a merchant switching between fixed
                // cards and a min-max range card), so it must be replaced here — the
                // purchase screen decides the Fixed/Flexible mode from this row.
                val refresh = { giftCardProvider: GiftCardProvider ->
                    giftCardProvider.copy(
                        savingsPercentage = apiResponse.savingsPercentage,
                        active = apiResponse.enabled,
                        denominationsType = apiResponse.denominationsType
                    )
                }
                val selected = selectedProvider?.name
                val updatedProviders = if (merchant.giftCardProviders.any { it.provider == selected }) {
                    merchant.giftCardProviders.map { if (it.provider == selected) refresh(it) else it }
                } else {
                    // A merchant restored from Room has no provider rows (they are @Ignore'd).
                    // Keep the row this refresh resolved, so checkout can find the card's
                    // discount (getGiftCardDiscount) rather than price it at face value.
                    val resolved = selected?.let { provider ->
                        giftCardProviderDao.getProviderByMerchantId(merchant.merchantId!!, provider)
                    }
                    merchant.giftCardProviders + listOfNotNull(resolved?.let(refresh))
                }

                return@withContext merchant.deepCopy(
                    savingsPercentage = apiResponse.savingsPercentage,
                    giftCardProviders = updatedProviders
                ).also { copy ->
                    copy.minCardPurchase = apiResponse.minimumCardPurchase
                    copy.maxCardPurchase = apiResponse.maximumCardPurchase
                    copy.active = apiResponse.enabled
                    copy.fixedDenomination = apiResponse.denominationType == DenominationType.Fixed
                    copy.denominations = apiResponse.denominations
                    copy.denominationsType = apiResponse.denominationsType
                    copy.quantities = apiResponse.quantity
                    if (isCardsRelay && apiResponse.enabled) {
                        cardsRelayLiveDetailsFor = merchant.merchantId
                    }
                }
            }
        } catch (e: Exception) {
            log.warn("updated merchant details contains unexpected data:", e)
        }

        return@withContext null
    }

    /**
     * obtains updated merchant data from all providers
     *
     * returns a new [Merchant] object
     */

    suspend fun updateMerchantDetailsForAllProviders(merchant: Merchant): Merchant {
        val response = try {
            getMerchants(merchant)
        } catch (ex: Exception) {
            log.error("failed to get merchant ${merchant.merchantId}", ex)
            null
        }

        try {
            response?.apply {
                return merchant.deepCopy(
                    savingsPercentage = if (this.first.isNotEmpty()) {
                        this.first.maxOf { it.savingsPercentage }
                    } else {
                        0
                    },
                    giftCardProviders = this.second
                )
            }
        } catch (e: Exception) {
            log.warn("updated merchant details contains unexpected data:", e)
        }
        return merchant
    }

    private suspend fun getMerchant(merchant: Merchant, provider: String): UpdatedMerchantDetails? {
        val giftCardProvider = giftCardProviderDao.getProviderByMerchantId(merchant.merchantId!!, provider)
        return giftCardProvider?.let {
            // check for PiggyCards test cards
            if (SUPPORT_PIGGY_CARDS_TEST_MERCHANT && it.provider == GiftCardProviderType.PiggyCards.name) {
                val sourceId = merchant.sourceId!!
                // if (sourceId == PiggyCardsConstants.PIGGY_CARDS_TEST_BRAND_ID) {
                PiggyCardsTestMerchants.ALL.find { it.merchantId == merchant.merchantId }?.let {
                    return (piggyCardsRepository as PiggyCardsRepository).getMerchant(
                        sourceId,
                        DenominationType.fromString(it.providerDenominationsType)
                    )
                }
            }
            providers[GiftCardProviderType.fromProviderName(it.provider)]?.getMerchant(
                giftCardProvider.sourceId
            )
        }
    }

    private suspend fun getMerchants(merchant: Merchant): Pair<List<UpdatedMerchantDetails>, List<GiftCardProvider>> {
        val providers = giftCardProviderDao.getProvidersByMerchantId(merchant.merchantId!!)
        val merchantResponseList = arrayListOf<UpdatedMerchantDetails>()
        val providerResponseList = arrayListOf<GiftCardProvider>()
        providers.forEach { provider ->
            val details: UpdatedMerchantDetails? = when (provider.provider) {
                "CTX" -> {
                    if (ctxSpendRepository.isUserSignedIn()) {
                        ctxSpendRepository.getMerchant(provider.sourceId)
                    } else {
                        null
                    }
                }

                "PiggyCards" -> {
                    if (piggyCardsRepository.isUserSignedIn()) {
                        if (SUPPORT_PIGGY_CARDS_TEST_MERCHANT) {
                            PiggyCardsTestMerchants.ALL.find { it.merchantId == merchant.merchantId }?.let { testData ->
                                (piggyCardsRepository as PiggyCardsRepository).getMerchant(
                                    provider.sourceId,
                                    DenominationType.fromString(testData.providerDenominationsType)
                                )
                            }
                        } else {
                            piggyCardsRepository.getMerchant(provider.sourceId)
                        }
                    } else {
                        null
                    }
                }

                // the catalogue needs no sign-in
                GiftCardProviderType.CardsRelay.name -> try {
                    cardsRelayRepository.getMerchant(provider.sourceId)
                } catch (e: Exception) {
                    log.warn("could not refresh CardsRelay merchant {}", provider.sourceId, e)
                    null
                }

                else -> null
            }

            if (details != null) {
                merchantResponseList.add(details)
                providerResponseList.add(
                    provider.copy(
                        savingsPercentage = details.savingsPercentage,
                        active = details.enabled,
                        // The explore dataset's cached type goes stale when a merchant switches
                        // between fixed cards and a range card. ItemDetails picks the range or
                        // fixed subtitle from this row, so leaving it cached would disagree with
                        // the purchase screen, which resolves the mode from the same live data.
                        denominationsType = details.denominationsType
                    )
                )
            } else {
                providerResponseList.add(provider)
            }
        }
        return Pair(merchantResponseList, providerResponseList)
    }

    fun refreshMinMaxCardPurchaseValues() {
        _giftCardMerchant.value?.let { merchant ->
            val minCardPurchase = merchant.minCardPurchase ?: 0.0
            val maximumCardPurchase = merchant.maxCardPurchase ?: 0.0
            minCardPurchaseFiat = FiatValue.parseFiat(Constants.USD_CURRENCY, minCardPurchase.toString())
            maxCardPurchaseFiat = FiatValue.parseFiat(Constants.USD_CURRENCY, maximumCardPurchase.toString())
            updatePurchaseLimits()
        }
    }

    fun withinLimits(purchaseAmount: Dash): Boolean {
        return _giftCardMerchant.value?.let { merchant ->
            if (merchant.fixedDenomination) {
                true
            } else {
                !purchaseAmount.isLessThan(minCardPurchaseDash) &&
                    !purchaseAmount.isGreaterThan(maxCardPurchaseDash)
            }
        } ?: false
    }

    fun withinLimits(purchaseAmount: FiatValue): Boolean {
        return _giftCardMerchant.value?.let { merchant ->
            if (merchant.fixedDenomination) {
                true
            } else {
                !purchaseAmount.isLessThan(minCardPurchaseFiat) &&
                    !purchaseAmount.isGreaterThan(maxCardPurchaseFiat)
            }
        } ?: false
    }

    fun observeDashSpendState(provider: GiftCardProviderType?) {
        val serviceRepository = providers[provider]
        stateTrackingJob?.cancel()

        if (provider == null || serviceRepository == null) {
            return
        }

        stateTrackingJob = serviceRepository.userEmail
            .distinctUntilChanged()
            .onEach { email ->
                val isLoggedIn = serviceRepository.isUserSignedIn()
                _dashSpendState.value = _dashSpendState.value.copy(
                    email = email,
                    isLoggedIn = isLoggedIn
                )
            }.launchIn(viewModelScope)
    }

    suspend fun isUserSignedInService(provider: GiftCardProviderType): Boolean {
        return providers[provider]?.isUserSignedIn() == true
    }

    suspend fun signUp(provider: GiftCardProviderType, email: String): Boolean {
        return providers[provider]?.signup(email) == true
    }

    suspend fun signIn(provider: GiftCardProviderType, email: String): Boolean {
        return providers[provider]?.login(email) == true
    }

    suspend fun verifyEmail(provider: GiftCardProviderType, code: String): Boolean {
        return providers[provider]?.verifyEmail(code) == true
    }

    /**
     * Asks [provider] to email a new sign-in code to the address the current sign-in started with.
     * False when there is no such address (the user has to start the sign-in again).
     */
    suspend fun resendCode(provider: GiftCardProviderType): Boolean {
        val repository = providers[provider] ?: return false
        val email = repository.userEmail.first()?.takeIf { it.isNotBlank() } ?: return false
        return repository.login(email)
    }

    suspend fun logout(provider: GiftCardProviderType) {
        providers[provider]?.logout()
    }

    /**
     * Records the ordered cards against [txId]. Suspends until the rows are written: the caller
     * may be about to dismiss this screen, and on the payment-pending path nothing else holds the
     * order details, so losing the write would strand the purchase with no way back to the order.
     */
    suspend fun saveGiftCardDummy(
        txId: String,
        giftCards: List<GiftCardInfo>,
        merchantName: String = _giftCardMerchant.value?.name ?: ""
    ) {
        log.info("saving {} dummy gift cards: {}", giftCards.size, txId)
        var index = 0
        val giftCard = giftCards.map {
            GiftCard.fromHex(
                txId = txId,
                merchantName = merchantName,
                // what was paid can be less than the card's value
                price = it.cardValue.takeIf { value -> value != 0.0 } ?: it.fiatAmount?.toDouble() ?: 0.0,
                merchantUrl = it.redeemUrl,
                redeemUrlChallenge = it.redeemUrlChallenge,
                note = it.id,
                index = index++
            )
        }
        giftCardDao.insertGiftCards(giftCard)
    }

    fun setIsFixedDenomination(isFixed: Boolean?) {
        _isFixedDenomination.value = isFixed
    }

    fun setIsFixedDenominationMultiple(isMultiple: Boolean?) {
        _isFixedDenominationMultiple.value = isMultiple
    }

    fun setGiftCardOrderInfo(fiat: FiatValue, quantity: Int) {
        _giftCardOrderInfo.value = mapOf(fiat.toBigDecimal().toDouble() to quantity)
    }

    fun setGiftCardOrderQuantities(quantities: Map<Double, Int>) {
        _giftCardOrderInfo.value = quantities
    }

    fun resetSelectedDenomination() {
        _giftCardOrderInfo.value = emptyMap()
    }

    fun logEvent(eventName: String) {
        analytics.logEvent(eventName, mapOf())
    }

    suspend fun checkToken(): Boolean {
        return try {
            if (!ctxSpendRepository.isUserSignedIn()) {
                true
            } else {
                (ctxSpendRepository as CTXSpendRepository).checkToken()
            }
        } catch (ex: Exception) {
            false
        }
    }

    @VisibleForTesting
    internal fun getSupportEmail(sendToService: Boolean, serviceName: String) = when {
        sendToService && serviceName == ServiceName.CTXSpend -> arrayOf(
            CTXSpendConstants.REPORT_EMAIL,
            "support@dash.org"
        )
        sendToService && serviceName == ServiceName.PiggyCards -> arrayOf(
            PiggyCardsConstants.REPORT_EMAIL,
            "support@dash.org"
        )
        sendToService && serviceName == ServiceName.CardsRelay -> arrayOf(
            CardsRelayConstants.REPORT_EMAIL,
            "support@dash.org"
        )
        else -> arrayOf("support@dash.org")
    }

    fun createEmailIntent(
        subject: String,
        sendToService: Boolean,
        ex: CTXSpendException?,
        orderedCards: List<GiftCard> = emptyList()
    ) = Intent(Intent.ACTION_SEND).apply {
        setType("message/rfc822")
        putExtra(Intent.EXTRA_EMAIL, getSupportEmail(sendToService, ex?.serviceName ?: ""))
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, createReportEmail(ex, orderedCards))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun getSavedMerchantId(): String? {
        return savedStateHandle.get<String>(MERCHANT_ID_KEY)
    }

    fun getSavedProvider(): String? {
        return savedStateHandle.get<String>(SELECTED_PROVIDER_KEY)
    }

    /**
     * The support report. [orderedCards] are the saved cards of an order opened from the transaction history:
     * its merchant and amounts come from them, not from the purchase screen, which has none or another's.
     */
    @VisibleForTesting
    internal fun createReportEmail(ex: CTXSpendException?, orderedCards: List<GiftCard> = emptyList()): String {
        val report = StringBuilder()
        report.append("${ex?.serviceName ?: "DashSpend"} Issue Report").append("\n")
        val savedCard = orderedCards.firstOrNull()
        if (savedCard != null) {
            report.append("Merchant details").append("\n")
                .append("name: ").append(savedCard.merchantName.ifBlank { "N/A" }).append("\n")
        } else {
            appendSelectedMerchant(report)
        }

        ex?.txId?.let {
            report.append("\n")
            report.append("Transaction (base58): ").append(it).append("\n")
        }

        report.append("\n")
        report.append("Purchase Details").append("\n")
        // amount to number of cards, as the purchase screen holds them
        val amounts = if (savedCard != null) {
            // a card restored without its price has 0
            orderedCards.groupingBy { if (it.price > 0) it.price.toString() else "N/A" }.eachCount()
        } else {
            giftCardOrderInfo.value
        }
        report.append("amount(s) entered: ").append(amounts.keys.joinToString(", ")).append("\n")
        report.append("quantity: ").append(amounts.values.joinToString(", ")).append("\n")
        report.append("order: ").append(ex?.orderId ?: savedCard?.note).append("\n")
        report.append("\n")
        ex?.let { exception ->
            exception.message?.let {
                report.append(it).append("\n")
            }
            exception.errorCode?.let {
                report.append("code: ").append(it).append("\n")
            }
            if (exception.serviceName == ServiceName.CardsRelay) {
                exception.apiErrorCode?.let { report.append("error code: ").append(it).append("\n") }
                exception.giftCardResponse?.rejectionReason?.let {
                    report.append("reason: ").append(it).append("\n")
                }
            }
            exception.errorBody?.let {
                report.append("body:\n").append(it).append("\n")
            }
            exception.giftCardResponse?.let { giftCard ->
                // CardsRelay: never the card number, PIN or redeem link, which redeem the card
                val redeemsCard = exception.serviceName == ServiceName.CardsRelay
                report.append("Gift Card Information: ").append("\n")
                    .append("id: ").append(giftCard.id).append("\n")
                    .append("status: ").append(giftCard.status).append("\n")
                if (!redeemsCard) {
                    report.append("barcodeUrl: ").append(giftCard.barcodeUrl ?: "N/A").append("\n")
                        .append("cardNumber: ").append(giftCard.cardNumber ?: "N/A").append("\n")
                        .append("cardPin: ").append(giftCard.cardPin ?: "N/A").append("\n")
                }
                report.append("cryptoAmount: ").append(giftCard.cryptoAmount ?: "N/A").append("\n")
                    .append("cryptoCurrency: ").append(giftCard.cryptoCurrency ?: "N/A").append("\n")
                    .append("paymentCryptoNetwork: ").append(giftCard.paymentCryptoNetwork).append("\n")
                    .append("paymentId: ").append(giftCard.paymentId).append("\n")
                    .append("percentDiscount: ").append(giftCard.percentDiscount).append("\n")
                    .append("rate: ").append(giftCard.rate).append("\n")
                if (!redeemsCard) {
                    report.append("redeemUrl: ").append(giftCard.redeemUrl).append("\n")
                }
                report.append("fiatAmount: ").append(giftCard.fiatAmount ?: "N/A").append("\n")
                    .append("fiatCurrency: ").append(giftCard.fiatCurrency ?: "N/A").append("\n")
                    .append("paymentUrls: ").append(giftCard.paymentUrls?.toString() ?: "N/A").append("\n")
            }
            exception.cause?.let {
                report.append("Stack trace\n").append(exception.stackTraceToString())
            }
        }
        return report.toString()
    }

    private fun appendSelectedMerchant(report: StringBuilder) {
        _giftCardMerchant.value?.let { merchant ->
            report.append("Merchant details").append("\n")
                .append("name: ").append(merchant.name).append("\n")
                .append("id: ").append(merchant.merchantId).append("\n")
                .append("min: ").append(merchant.minCardPurchase).append("\n")
                .append("max: ").append(merchant.maxCardPurchase).append("\n")
                .append("discount: ").append(merchant.savingsFraction).append("\n")
                .append("denominations type: ").append(merchant.denominationsType).append("\n")
                .append("denominations: ").append(merchant.denominations).append("\n")
                .append("quantities: ").append(merchant.quantities).append("\n")
                .append("\n")
        } ?: run {
            report.append("No merchant selected").append("\n")
        }
    }

    suspend fun getMerchantById(merchantId: String): Merchant? = withContext(Dispatchers.IO) {
        exploreDao.getMerchantById(merchantId)
    }

    fun getGiftCardDiscount(denomination: Double): Double {
        val merchantId = giftCardMerchant.value?.giftCardProviders?.find {
            it.provider == selectedProvider?.name
        }?.sourceId
        return merchantId?.let {
            when (selectedProvider) {
                GiftCardProviderType.CTX -> ctxSpendRepository.getGiftCardDiscount(merchantId, denomination)
                GiftCardProviderType.PiggyCards -> piggyCardsRepository.getGiftCardDiscount(merchantId, denomination)
                GiftCardProviderType.CardsRelay -> cardsRelayRepository.getGiftCardDiscount(merchantId, denomination)
                else -> 0.0
            }
        } ?: 0.0
    }

    private fun updatePurchaseLimits() {
        _exchangeRate.value?.let {
            minCardPurchaseDash = it.fiatToDash(minCardPurchaseFiat)
            maxCardPurchaseDash = it.fiatToDash(maxCardPurchaseFiat)
        }
    }

    fun logError(ctxSpendException: Throwable, message: String) {
        analytics.logError(ctxSpendException, message)
    }

    fun getFirstCardValueAsFiat(): FiatValue {
        val firstCardValue = giftCardOrderInfo.value.keys.firstOrNull() ?: 0.0
        return FiatValue.parseFiat(
            Constants.USD_CURRENCY,
            firstCardValue.toBigDecimal().setScale(2, RoundingMode.UP).toString()
        )
    }

    fun getFirstCardQuantity(): Int {
        return giftCardOrderInfo.value.values.firstOrNull() ?: 1
    }
}

/**
 * What a gift card purchase is paid and recorded with, taken once when the user confirms: the
 * wallet that pays ([session]) and the provider and merchant it is attributed to.
 */
data class GiftCardPurchaseContext(
    val session: WalletSession?,
    val provider: String,
    val merchantName: String,
    val merchantIconUrl: String?
)
