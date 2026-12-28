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

package org.dash.wallet.features.exploredash.ui.dashspend.dialogs

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.google.zxing.BarcodeFormat
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.dash.wallet.common.BuildConfig
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.getTransactionHex
import org.dash.wallet.common.money.TxIds
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.services.getIcon
import org.dash.wallet.common.services.getTransactionMetadata
import org.dash.wallet.common.services.observeTransactionMetadata
import org.dash.wallet.common.services.updateGiftCardBarcode
import org.dash.wallet.common.util.*
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.Barcode
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderLookupError
import org.dash.wallet.features.exploredash.repository.CardsRelayRefundChecker
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.repository.DashSpendRepository
import org.dash.wallet.features.exploredash.repository.PiggyCardsRepository
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

data class GiftCardUIState(
    val giftCards: List<GiftCard> = emptyList(),
    val index: Int = 0,
    val icon: Bitmap? = null,
    val barcodes: List<Barcode?> = listOf(),
    val date: LocalDateTime? = null,
    val error: Exception? = null,
    val serviceName: String? = null,
    val status: GiftCardStatus? = null,
    val queries: Int = 0,
    /** Information about the order shown under its cards (CardsRelay: cards being refunded). */
    val notice: ResourceString? = null,
    /**
     * CardsRelay: the order can't be looked up until the user signs in to the account that placed it
     * (signed out, or signed in with another email). The card is not shown as on its way, and [notice]
     * says what to do. Signed out (no sign-in read on two polls in a row), the poll
     * keeps checking and looks the order up once it reads one; another account's order stops polling. A
     * lookup made after a sign-in was read clears it, whether it gets an answer or gives up.
     */
    val accountRequired: Boolean = false,
    /**
     * CardsRelay: the sheet has asked for about [GiftCardDetailsViewModel.CARDS_RELAY_WAIT_FOR_DELAY] without
     * a card, so it says the card is taking longer than usual. Timed rather than counted: after that the order
     * is checked only every 15 seconds, and a count of answers would put the message off by minutes.
     */
    val isTakingLonger: Boolean = false,
    // The sheet has stopped asking the provider: the card arrived, the order ended, or asking failed
    val pollingStopped: Boolean = false,
    /** The saved cards were read and there are none: only the payment's provider was restored. */
    val noSavedCard: Boolean = false
) {
    private val position: Int get() = giftCards.indexOfFirst { it.index == index }
    val giftCard: GiftCard? get() = position.takeIf { it >= 0 }?.let { giftCards[it] }
    val barcode: Barcode? get() = position.takeIf { it >= 0 }?.let { barcodes.getOrNull(it) }

    /** The provider closed the order without a card, so its error is shown without waiting. */
    val hasOrderEnded: Boolean get() = status == GiftCardStatus.REJECTED || status == GiftCardStatus.EXPIRED
}

@HiltViewModel
class GiftCardDetailsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val applicationScope: CoroutineScope,
    private val giftCardDao: GiftCardDao,
    private val metadataProvider: TransactionMetadataProvider,
    private val analyticsService: AnalyticsService,
    private val ctxSpendRepository: CTXSpendRepository,
    private val piggyCardsRepository: PiggyCardsRepository,
    private val cardsRelayRepository: CardsRelayRepository,
    private val walletData: WalletDataProvider,
    private val ctxSpendConfig: CTXSpendConfig,
    private val refundChecker: CardsRelayRefundChecker
) : ViewModel() {
    companion object {
        private val log = LoggerFactory.getLogger(GiftCardDetailsViewModel::class.java)
        private val POLL_INITIAL_DELAY = 1.seconds
        private val FAST_POLL_PERIOD = 0.5.seconds
        private val FAST_POLL_WINDOW = 60.seconds
        private val SLOW_POLL_PERIOD = 5.seconds

        // CardsRelay: a card can stay paid for hours while CardsRelay retries, so after about 30 seconds
        // (when the sheet says it is taking longer than usual) the order is checked every 15 seconds
        internal val CARDS_RELAY_WAIT_FOR_DELAY = 30.seconds
        private val CARDS_RELAY_FAST_POLL_WINDOW = CARDS_RELAY_WAIT_FOR_DELAY
        private val CARDS_RELAY_SLOW_POLL_PERIOD = 15.seconds

        /** The wait before the next poll, [elapsed] after the first one. */
        internal fun pollPeriod(elapsed: Duration, isCardsRelay: Boolean): Duration = when {
            isCardsRelay && elapsed < CARDS_RELAY_FAST_POLL_WINDOW -> FAST_POLL_PERIOD
            isCardsRelay -> CARDS_RELAY_SLOW_POLL_PERIOD
            elapsed < FAST_POLL_WINDOW -> FAST_POLL_PERIOD
            else -> SLOW_POLL_PERIOD
        }

        /**
         * CardsRelay: polls in a row that read no sign-in before the card is shown as needing one. A
         * secure read that fails (decryption, Keystore, DataStore IO) also reads as none, so one such
         * read is not taken as a sign-out.
         */
        private const val SIGNED_OUT_READS_TO_SHOW = 2

        /**
         * CardsRelay, an order looked up by its transaction (no order id stored): 404s in a row before the
         * sheet says the order may belong to another email, about 10 minutes at the CardsRelay rate (some 60
         * checks in the first 30 seconds, then one every 15 seconds). CardsRelay answers 404 until it has
         * recorded the payment, which can take minutes for one that is too small, so the sheet keeps asking.
         */
        internal const val TX_NOT_FOUND_READS_TO_SHOW = 100

        /** How long a card saved from a looked-up order may take to reach [uiState] before it is asked for again. */
        private val SAVED_CARD_WAIT = 5.seconds
    }

    lateinit var transactionId: String
        private set
    private var cardIndex: Int = 0
    private var tickerJob: Job? = null

    /** The one check of a delivered card's order for cards that were not restored with it. */
    private var orderCheck: Job? = null

    private var retries = 3

    // CardsRelay: polls in a row whose sign-in check read none (see SIGNED_OUT_READS_TO_SHOW)
    private var signedOutReads = 0

    // CardsRelay: txid lookups in a row that found no order (see TX_NOT_FOUND_READS_TO_SHOW)
    private var txNotFoundReads = 0

    // CardsRelay: the cards shown were saved from an order found by its transaction, not from a purchase
    private var isRestoredOrder = false

    /** Wall-clock milliseconds the poll timer reads; a test points it at its scheduler's time. */
    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    private val _uiState = MutableStateFlow(GiftCardUIState())
    val uiState: StateFlow<GiftCardUIState> = _uiState.asStateFlow()

    fun init(transactionId: String, cardIndex: Int = 0) {
        // The sheet calls this each time its view is created (a rotation). The observers below are
        // already running then: starting them again would restart polling for an order that has ended
        if (this::transactionId.isInitialized && this.transactionId == transactionId && this.cardIndex == cardIndex) {
            return
        }
        this.transactionId = transactionId
        this.cardIndex = cardIndex

        metadataProvider.observeTransactionMetadata(transactionId)
            .filterNotNull()
            .onEach { metadata ->
                val providerFound = uiState.value.serviceName == null && metadata.service != null
                _uiState.update { currentState ->
                    currentState.copy(
                        date = LocalDateTime.ofInstant(
                            Instant.ofEpochMilli(metadata.timestamp),
                            ZoneId.systemDefault()
                        ),
                        icon = metadata.customIconIdHex?.let { metadataProvider.getIcon(it) },
                        serviceName = metadata.service
                    )
                }
                // a restored card can arrive before its provider is known: once it is, check again. Only
                // then: another change to the transaction's metadata must not restart polling that stopped
                if (providerFound) {
                    startPollingIfNeeded(uiState.value.giftCards, metadata.service)
                }
            }
            .launchIn(viewModelScope)

        giftCardDao.observeCardForTransaction(TxIds.toBytes(transactionId))
            .filterNotNull()
            .distinctUntilChanged()
            .onEach { giftCards ->
                _uiState.update { currentState ->
                    currentState.copy(
                        giftCards = giftCards,
                        noSavedCard = giftCards.isEmpty(),
                        barcodes = giftCards.map {
                            when {
                                it.barcodeValue != null && it.barcodeFormat != null ->
                                    Barcode(it.barcodeValue!!, it.barcodeFormat!!)
                                it.barcodeValue != null ->
                                    // a value with no format we can draw is shown as text, never as the number
                                    null
                                it.number != null ->
                                    // in case the barcodeValue is missing
                                    Barcode(it.number!!, BarcodeFormat.CODE_128)
                                else -> null
                            }
                        },
                        index = cardIndex
                    )
                }

                val waiting = giftCards.filter { card -> card.number == null && card.merchantUrl.isNullOrEmpty() }
                if (giftCards.isNotEmpty() && waiting.isEmpty()) {
                    // The card is here (it can arrive from the network while the sheet is open), so an
                    // error from asking the provider for it no longer applies
                    _uiState.update { it.copy(error = null) }
                }
                startPollingIfNeeded(giftCards, serviceOf(transactionId))
            }
            .launchIn(viewModelScope)
    }

    /**
     * Starts polling when a card of [giftCards] is still waiting and its order can be asked for: it has an
     * order id (note), or [service] can find the order by its transaction (CTX, CardsRelay) for a card
     * restored from the network without one, or when no card was restored at all, only the payment's
     * provider. Called when the cards change and when the provider becomes known, which for a restored
     * card can come later. Nothing here suspends, so the check and the start are one step on the main thread.
     */
    private fun startPollingIfNeeded(giftCards: List<GiftCard>, service: String?) {
        val waiting = giftCards.filter { card -> card.number == null && card.merchantUrl.isNullOrEmpty() }
        val findsByTransaction = service == ServiceName.CTXSpend || service == ServiceName.CardsRelay
        val needsPolling = waiting.any { it.note != null } ||
            (findsByTransaction && (waiting.isNotEmpty() || uiState.value.noSavedCard))
        // An ended order stays ended: a later change to its row (a restore filling in the
        // merchant name) must not start the asking again and take its error off the screen
        if (!needsPolling && tickerJob == null) {
            findMissingCards(giftCards, service)
        }
        if (needsPolling && !uiState.value.hasOrderEnded && tickerJob?.isActive != true) {
            _uiState.update { it.copy(pollingStopped = false) }
            tickerJob = pollingFlow(isCardsRelay = service == ServiceName.CardsRelay)
                .cancellable()
                .onEach { fetchGiftCardInfo(transactionId) }
                .launchIn(viewModelScope)
        }
    }

    /**
     * The network keeps only the first card of an order, so a delivered card that is alone may have been
     * restored without the others. Asks for its order once and saves the cards that are missing. A failure is
     * only logged: the card on screen is complete, and the next opening asks again. PiggyCards only: a CTX or
     * CardsRelay order bought in the wallet has one card.
     */
    private fun findMissingCards(giftCards: List<GiftCard>, service: String?) {
        val card = giftCards.singleOrNull() ?: return
        val orderId = card.note
        if (orderCheck != null || service != ServiceName.PiggyCards || orderId.isNullOrEmpty()) return
        orderCheck = viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!piggyCardsRepository.isUserSignedIn()) return@launch
                val order = piggyCardsRepository.getGiftCard(orderId)
                val txIdBytes = TxIds.toBytes(transactionId)
                if (order.size < 2 || giftCardDao.getCardForTransaction(txIdBytes).size != 1) return@launch
                // they were bought earlier: one that is still to be delivered is not a new purchase
                isRestoredOrder = true
                // Saved in one step with their barcodes: once the rows are there the order is not checked again
                val missing = order.drop(1).mapIndexed { i, info ->
                    missingCard(card, card.index + 1 + i, info, barcodeOf(info))
                }
                giftCardDao.insertGiftCards(missing)
                log.info("saved {} more cards of the order of {}", missing.size, transactionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SQLiteConstraintException) {
                log.info("the other cards of {} were saved in the meantime", transactionId)
            } catch (e: Exception) {
                log.warn("could not check the order of {} for more cards", transactionId, e)
            }
        }
    }

    /** A card of the order of [saved] that has no row yet. Its value isn't known: an order can mix values. */
    private fun missingCard(
        saved: GiftCard,
        index: Int,
        info: GiftCardInfo? = null,
        barcode: Barcode? = null
    ) = saved.copyCard(
        index = index,
        price = 0.0,
        number = info?.cardNumber?.ifEmpty { null },
        pin = info?.cardPin?.ifEmpty { null },
        merchantUrl = info?.redeemUrl?.ifEmpty { null },
        redeemUrlChallenge = info?.redeemUrlChallenge,
        barcodeValue = barcode?.value,
        barcodeFormat = barcode?.barcodeFormat
    )

    /**
     * Polls the service for the order at the rate [pollPeriod] gives: every [FAST_POLL_PERIOD] at first,
     * then less often. A card normally arrives within seconds; one that is being retried or held for
     * review can stay paid for minutes or hours, and needs no request twice a second.
     */
    private fun pollingFlow(isCardsRelay: Boolean): Flow<Unit> = flow {
        _uiState.update { it.copy(isTakingLonger = false) }
        delay(POLL_INITIAL_DELAY)
        val start = clock()
        while (true) {
            emit(Unit)
            val elapsed = (clock() - start).milliseconds
            // the provider can become known after polling started (a card restored before its metadata)
            val cardsRelay = isCardsRelay || uiState.value.serviceName == ServiceName.CardsRelay
            if (cardsRelay && elapsed >= CARDS_RELAY_WAIT_FOR_DELAY && !uiState.value.isTakingLonger) {
                _uiState.update { it.copy(isTakingLonger = true) }
            }
            delay(pollPeriod(elapsed, cardsRelay))
        }
    }

    /** The order's merchant: the provider's answer, else the name saved with the card (CardsRelay sends none). */
    private fun merchantNameOf(giftCard: GiftCardInfo): String? =
        giftCard.merchantName?.takeIf { it.isNotBlank() }
            ?: uiState.value.giftCards.firstNotNullOfOrNull { card -> card.merchantName.takeIf { it.isNotBlank() } }

    private suspend fun serviceOf(txid: String) = withContext(Dispatchers.IO) {
        metadataProvider.getTransactionMetadata(txid)?.service
    }

    // for testing/debugging only
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            if (tickerJob?.isActive != true) {
                // let's delete the card numbers and other information to force a reload
                val cards = giftCardDao.getCardForTransaction(TxIds.toBytes(transactionId))
                val newCards = cards.map {
                    it.copyCard(
                        number = null,
                        pin = null,
                        barcodeValue = null,
                        barcodeFormat = null,
                        merchantUrl = null
                    )
                }
                newCards.forEach {
                    giftCardDao.updateGiftCard(it)
                }
                _uiState.update { it.copy(pollingStopped = false) }
                tickerJob = pollingFlow(isCardsRelay = serviceOf(transactionId) == ServiceName.CardsRelay)
                    .cancellable()
                    .onEach { fetchGiftCardInfo(transactionId) }
                    .launchIn(viewModelScope)
            }
        }
    }

    private suspend fun fetchGiftCardInfo(txid: String) = withContext(Dispatchers.IO) {
        val metadata = metadataProvider.getTransactionMetadata(txid)
        when (metadata?.service) {
            ServiceName.CTXSpend -> {
                val email = ctxSpendRepository.getCTXSpendEmail()

                if (!ctxSpendRepository.isUserSignedIn() || email.isNullOrEmpty()) {
                    log.error("not logged in to DashSpend (CTX) while attempting to fetch gift card info")
                    _uiState.update {
                        it.copy(
                            error = CTXSpendException(ResourceString(R.string.log_in_to_ctxspend_account))
                        )
                    }
                    cancelTicker()
                    return@withContext
                }

                try {
                    val orderId = giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).firstOrNull()?.note
                    val giftCards = if (orderId != null) {
                        ctxSpendRepository.getGiftCard(orderId)
                    } else {
                        ctxSpendRepository.getGiftCardByTxId(TxIds.toBase58(txid))
                    }
                    val giftCard = giftCards.firstOrNull()
                    if (giftCard != null && !saveCardsIfMissing(txid, giftCards)) {
                        log.warn("the CTX card of {} is not saved yet: asking again", txid)
                        return@withContext
                    }
                    // Single state update with all changes
                    val newState = if (giftCard != null) {
                        when (giftCard.status) {
                            GiftCardStatus.UNPAID -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = CTXSpendException(
                                        "gift card status unpaid, but transaction sent",
                                        giftCard,
                                        TxIds.toBase58(txid)
                                    )
                                )
                            }

                            GiftCardStatus.PAID -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = CTXSpendException(
                                        "gift card status paid, not fulfilled",
                                        giftCard,
                                        TxIds.toBase58(txid)
                                    )
                                )
                            }

                            GiftCardStatus.FULFILLED -> {
                                if (!giftCard.cardNumber.isNullOrEmpty()) {
                                    savedCard(0)?.let { updateGiftCard(it, giftCard.cardNumber, giftCard) }
                                    log.info("CTXSpend: saving the barcode")
                                    saveBarcode(giftCard, 0)
                                    val startPurchaseTime =
                                        ctxSpendConfig.get(CTXSpendConfig.PREFS_LAST_PURCHASE_START) ?: -1
                                    if (startPurchaseTime != -1L) {
                                        if (BuildConfig.DEBUG) {
                                            log.info(
                                                "event:process_gift_card_purchase: {} s",
                                                (System.currentTimeMillis() - startPurchaseTime).toDouble() / 1000
                                            )
                                        }
                                        analyticsService.logEvent(
                                            AnalyticsConstants.Process.PROCESS_GIFT_CARD_PURCHASE,
                                            hashMapOf(
                                                AnalyticsConstants.Parameter.TIME to (
                                                    System.currentTimeMillis() - startPurchaseTime
                                                    ).toDouble() / 1000,
                                                AnalyticsConstants.Parameter.ARG1 to "CTX",
                                                AnalyticsConstants.Parameter.ARG2 to (
                                                    merchantNameOf(giftCard) ?: "unknown merchant"
                                                    )
                                            )
                                        )
                                        ctxSpendConfig.set(CTXSpendConfig.PREFS_LAST_PURCHASE_START, -1L)
                                    }
                                    val state = uiState.value.copy(
                                        status = giftCard.status,
                                        queries = uiState.value.queries + 1,
                                        error = null
                                    )
                                    cancelTicker()
                                    state
                                } else if (giftCard.redeemUrl?.isNotEmpty() == true) {
                                    log.info("CTXSpend returned a redeem url card")
                                    savedCard(0)?.let { updateGiftCardWithURL(it, giftCard.redeemUrl, giftCard) }
                                    val newState = uiState.value.copy(
                                        status = giftCard.status,
                                        queries = uiState.value.queries + 1,
                                        error = null
                                    )
                                    cancelTicker()
                                    newState
                                } else {
                                    uiState.value.copy(
                                        status = giftCard.status,
                                        queries = uiState.value.queries + 1,
                                        error = null
                                    )
                                }
                            }

                            // The order is over and will not produce a card: stop polling and say why
                            GiftCardStatus.REJECTED, GiftCardStatus.EXPIRED -> {
                                val expired = giftCard.status == GiftCardStatus.EXPIRED
                                val outcome = if (expired) "expired" else "rejected"
                                log.error("CTXSpend returned error: $outcome")
                                analyticsService.logError(
                                    CTXSpendException("CTXSpend returned error: $outcome", giftCard, ""),
                                    "CTX returned error: $outcome ${
                                    merchantNameOf(giftCard)
                                    } for ${giftCard.fiatAmount} ${giftCard.fiatCurrency}"
                                )
                                val state = uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = CTXSpendException(
                                        ResourceString(
                                            if (expired) R.string.gift_card_expired else R.string.gift_card_rejected,
                                            listOf(
                                                GiftCardProviderType.CTX.name,
                                                giftCard.id,
                                                giftCard.paymentId ?: "",
                                                txid
                                            )
                                        ),
                                        giftCard,
                                        ServiceName.CTXSpend
                                    )
                                )
                                cancelTicker()
                                state
                            }

                            else -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = null
                                )
                            }
                        }
                    } else {
                        if (retries > 0) {
                            retries--
                            return@withContext
                        }
                        cancelTicker()
                        log.error("CTXSpend returned null gift card")
                        uiState.value.copy(
                            queries = uiState.value.queries + 1,
                            error = CTXSpendException(
                                ResourceString(
                                    R.string.gift_card_unknown_error,
                                    listOf(txid)
                                )
                            )
                        )
                    }

                    // newState is a snapshot from before the calls above: write back only what this poll
                    // decided, so cards, barcodes and the stop mark set in the meantime are kept
                    _uiState.update {
                        it.copy(status = newState.status, queries = newState.queries, error = newState.error)
                    }
                } catch (ex: Exception) {
                    if (retries > 0) {
                        retries--
                        return@withContext
                    }
                    cancelTicker()
                    log.error("Failed to fetch gift card info", ex)
                    _uiState.update { it.copy(error = ex) }
                }
            }
            // Both return one entry per card of a multi-card order, matched to local rows by position
            ServiceName.PiggyCards, ServiceName.CardsRelay -> {
                val isCardsRelay = metadata.service == ServiceName.CardsRelay
                val providerName = if (isCardsRelay) {
                    GiftCardProviderType.CardsRelay.name
                } else {
                    GiftCardProviderType.PiggyCards.name
                }
                val repository: DashSpendRepository = if (isCardsRelay) cardsRelayRepository else piggyCardsRepository
                val email = if (isCardsRelay) {
                    cardsRelayRepository.getAccountEmail()
                } else {
                    piggyCardsRepository.getAccountEmail()
                }

                if (!repository.isUserSignedIn() || email.isNullOrEmpty()) {
                    // CardsRelay keeps polling: the check is a local read, and an encrypted store that was
                    // unreadable for a moment, or a sign-in on another screen, is picked up by the next poll
                    if (isCardsRelay && ++signedOutReads < SIGNED_OUT_READS_TO_SHOW) {
                        log.warn("no CardsRelay sign-in read while fetching gift card info: checking again")
                        return@withContext
                    }
                    log.error("not logged in to DashSpend ($providerName) while attempting to fetch gift card info")
                    _uiState.update {
                        it.copy(
                            error = CTXSpendException(ResourceString(R.string.log_in_to_ctxspend_account)),
                            // CardsRelay shows an order only to the email that placed it
                            notice = if (isCardsRelay) {
                                ResourceString(R.string.gift_card_sign_in_to_see_order, listOf(providerName))
                            } else {
                                it.notice
                            },
                            accountRequired = isCardsRelay || it.accountRequired
                        )
                    }
                    if (!isCardsRelay) {
                        cancelTicker()
                    }
                    return@withContext
                }
                signedOutReads = 0

                val orderId = giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).firstOrNull()?.note
                if (orderId == null && !isCardsRelay) {
                    log.error("piggycards order # is missing for $txid")
                    return@withContext
                }
                if (isCardsRelay) {
                    log.info("CardsRelay tx: {} and order: {}", txid, orderId)
                } else {
                    log.info(
                        "piggycard tx: {} and order: {}",
                        walletData.getTransactionHex(txid),
                        orderId
                    )
                }

                var question: CardsRelayRefundChecker.Question? = null
                try {
                    question = if (isCardsRelay) refundChecker.nextQuestion() else null
                    // CardsRelay can also find an order by the transaction that paid it
                    val giftCards = if (orderId != null) {
                        repository.getGiftCard(orderId)
                    } else {
                        repository.getGiftCardByTxId(txid)
                    }
                    if (isFromEndedSession(question)) {
                        log.info("the CardsRelay session ended while its order was looked up: asking again")
                        return@withContext
                    }
                    txNotFoundReads = 0
                    val giftCard = giftCards.firstOrNull()
                    if (question != null && giftCard != null) {
                        refundChecker.record(TxId.wrap(txid), giftCard, question)
                        if (!saveCardsIfMissing(txid, giftCards)) {
                            log.warn("the CardsRelay cards of {} are not saved yet: asking again", txid)
                            return@withContext
                        }
                        saveOrderIdIfMissing(txid, giftCard.id)
                    }
                    // Single state update with all changes
                    val newState = if (giftCard != null) {
                        when (giftCard.status) {
                            GiftCardStatus.UNPAID -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = waitingError(
                                        "gift card status unpaid, but transaction sent",
                                        giftCard,
                                        txid,
                                        isCardsRelay
                                    )
                                )
                            }

                            GiftCardStatus.PAID -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = waitingError(
                                        "gift card status paid, not fulfilled",
                                        giftCard,
                                        txid,
                                        isCardsRelay
                                    )
                                )
                            }

                            GiftCardStatus.FULFILLED -> {
                                val startPurchaseTime =
                                    ctxSpendConfig.get(CTXSpendConfig.PREFS_LAST_PURCHASE_START) ?: -1
                                if (startPurchaseTime != -1L) {
                                    if (BuildConfig.DEBUG) {
                                        log.info(
                                            "event:process_gift_card_purchase: {} s",
                                            (System.currentTimeMillis() - startPurchaseTime).toDouble() / 1000
                                        )
                                    }
                                    analyticsService.logEvent(
                                        AnalyticsConstants.Process.PROCESS_GIFT_CARD_PURCHASE,
                                        hashMapOf(
                                            AnalyticsConstants.Parameter.TIME to (
                                                System.currentTimeMillis() - startPurchaseTime
                                                ).toDouble() / 1000,
                                            AnalyticsConstants.Parameter.ARG1 to providerName,
                                            AnalyticsConstants.Parameter.ARG2 to (
                                                merchantNameOf(giftCard) ?: "unknown merchant"
                                                )
                                        )
                                    )
                                    ctxSpendConfig.set(CTXSpendConfig.PREFS_LAST_PURCHASE_START, -1L)
                                }
                                // Read from the table, not from uiState: the observer shows added rows
                                // when it gets to them, and a row counted twice would shift the others
                                val txIdBytes = TxIds.toBytes(txid)
                                val savedCards = giftCardDao.getCardForTransaction(txIdBytes)
                                if (savedCards.size < giftCards.size) {
                                    // add dummy cards so every server card has a local row.
                                    // index is the row's primary-key component; keep it
                                    // contiguous from the current max so positions line up.
                                    val cardToCopy = savedCards.maxByOrNull { it.index }
                                    if (cardToCopy != null) {
                                        val nextIndex = cardToCopy.index + 1
                                        val missing = giftCards.size - savedCards.size
                                        giftCardDao.insertGiftCards(
                                            (0 until missing).map { i -> missingCard(cardToCopy, nextIndex + i) }
                                        )
                                    } else {
                                        log.error(
                                            "no local gift card rows to map ${giftCards.size} server cards for $txid"
                                        )
                                    }
                                }
                                // Cards in an order share the same order id (note), so the
                                // server list and the local rows can only be matched by
                                // position. Map each server position to the actual local
                                // row index rather than assuming indices are 0..n-1.
                                val localCards = giftCardDao.getCardForTransaction(txIdBytes).sortedBy { it.index }
                                giftCards.forEachIndexed { position, giftCard ->
                                    val localCard = localCards.getOrNull(position)
                                    if (localCard == null) {
                                        log.error(
                                            "no local row for server card position $position " +
                                                "(${localCards.size} local, ${giftCards.size} server) for $txid"
                                        )
                                        return@forEachIndexed
                                    }
                                    if (isCardsRelay && !giftCard.redeemUrl.isNullOrEmpty()) {
                                        // a CardsRelay link card also has a number: keep both, in one write
                                        updateGiftCardWithURL(
                                            localCard,
                                            giftCard.redeemUrl,
                                            giftCard,
                                            giftCard.cardNumber,
                                            giftCard.cardPin
                                        )
                                    } else if (isCardsRelay && !giftCard.cardNumber.isNullOrEmpty()) {
                                        updateCardsRelayCard(localCard, giftCard)
                                    } else if (!giftCard.cardNumber.isNullOrEmpty()) {
                                        updateGiftCard(localCard, giftCard.cardNumber, giftCard)
                                        log.info("$providerName: saving the barcode of card ${localCard.index}")
                                        giftCard.barcodeUrl?.let {
                                            if (!saveBarcodeUrl(it, localCard.index)) {
                                                saveBarcode(giftCard, localCard.index)
                                            }
                                        }
                                    } else if (giftCard.redeemUrl?.isNotEmpty() == true) {
                                        updateGiftCardWithURL(localCard, giftCard.redeemUrl, giftCard)
                                    }
                                }
                                cancelTicker()
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = null,
                                    notice = if (isCardsRelay) partialRefundNotice(giftCard) else null
                                )
                            }

                            GiftCardStatus.REJECTED -> {
                                // reported once: a CardsRelay order with a refund to come is still polled
                                if (uiState.value.status != GiftCardStatus.REJECTED) {
                                    log.error("$providerName returned error: rejected")
                                    analyticsService.logError(
                                        CTXSpendException("$providerName returned error: rejected", giftCard, ""),
                                        "$providerName returned error: rejected ${
                                        merchantNameOf(giftCard)
                                        } for ${giftCard.fiatAmount} ${giftCard.fiatCurrency}"
                                    )
                                }
                                val newState = uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = if (isCardsRelay) {
                                        cardsRelayRejection(giftCard, txid)
                                    } else {
                                        CTXSpendException(
                                            ResourceString(
                                                R.string.gift_card_rejected,
                                                listOf(
                                                    providerName,
                                                    giftCard.id,
                                                    giftCard.paymentId ?: "",
                                                    txid
                                                )
                                            ),
                                            giftCard,
                                            ServiceName.PiggyCards
                                        )
                                    }
                                )
                                // a CardsRelay refund still to come moves on to REFUNDED: keep watching
                                if (!(isCardsRelay && giftCard.rejectionReason in CardsRelayConstants.REFUND_TO_COME)) {
                                    cancelTicker()
                                }
                                newState
                            }

                            else -> {
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = null
                                )
                            }
                        }
                    } else {
                        if (retries > 0) {
                            retries--
                            return@withContext
                        }
                        cancelTicker()
                        log.error("$providerName returned null gift card")
                        uiState.value.copy(
                            queries = uiState.value.queries + 1,
                            error = CTXSpendException(
                                ResourceString(
                                    R.string.gift_card_unknown_error,
                                    listOf(txid)
                                )
                            )
                        )
                    }

                    // newState is a snapshot from before the calls above: write back only what this poll
                    // decided, so cards, barcodes and the stop mark set in the meantime are kept. The service
                    // answered for this account: an account notice left from an earlier poll no longer
                    // applies (a notice this answer set itself is kept)
                    _uiState.update {
                        it.copy(
                            status = newState.status,
                            queries = newState.queries,
                            error = newState.error,
                            notice = newState.notice.takeUnless { notice -> it.accountRequired && notice == it.notice },
                            accountRequired = false
                        )
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    if (isFromEndedSession(question)) {
                        log.info("the CardsRelay session ended while its order was looked up: {}", ex.message)
                        return@withContext
                    }
                    when (if (isCardsRelay) CardsRelayOrderLookupError.of(ex) else null) {
                        // keep polling; a session the refresh dropped is caught by the next poll's sign-in check
                        CardsRelayOrderLookupError.TEMPORARY -> {
                            log.warn("CardsRelay order lookup failed for now: {}", ex.message)
                            // kept, if nothing else is, so the sheet can say it is taking longer (and offer
                            // support) when CardsRelay has not answered once in 30 seconds. A sign-in was read
                            // for this lookup, so an account notice from an earlier poll, and its error, no
                            // longer hold
                            _uiState.update {
                                it.copy(
                                    error = if (it.accountRequired) ex else it.error ?: ex,
                                    accountRequired = false,
                                    notice = if (it.accountRequired) null else it.notice
                                )
                            }
                            return@withContext
                        }
                        // found by its transaction: CardsRelay answers 404 until it has recorded the payment
                        // (minutes for one that is too small), so keep asking
                        // after many, say it may be another email's order, and keep asking: an answer clears it
                        CardsRelayOrderLookupError.OTHER_ACCOUNT -> if (orderId == null) {
                            if (++txNotFoundReads < TX_NOT_FOUND_READS_TO_SHOW) {
                                log.info("CardsRelay has no order for this transaction yet")
                                // kept as the error so the sheet can say it is taking longer; a sign-in was read
                                // for this lookup, so a sign-in notice from an earlier poll no longer holds
                                _uiState.update {
                                    it.copy(
                                        error = ex,
                                        accountRequired = false,
                                        notice = if (it.accountRequired) null else it.notice
                                    )
                                }
                            } else {
                                log.warn("CardsRelay still has no order for this transaction")
                                _uiState.update {
                                    it.copy(
                                        error = ex,
                                        notice = ResourceString(
                                            R.string.gift_card_order_other_account,
                                            listOf(providerName)
                                        ),
                                        accountRequired = true
                                    )
                                }
                            }
                            return@withContext
                        } else {
                            cancelTicker()
                            log.error("CardsRelay did not find the order for the signed-in email")
                            _uiState.update {
                                it.copy(
                                    error = ex,
                                    notice = ResourceString(
                                        R.string.gift_card_order_other_account,
                                        listOf(providerName)
                                    ),
                                    accountRequired = true
                                )
                            }
                            return@withContext
                        }
                        null -> {}
                    }
                    if (retries > 0) {
                        retries--
                        return@withContext
                    }
                    cancelTicker()
                    log.error("Failed to fetch gift card info", ex)
                    // a sign-in was read for this lookup, so an account notice from an earlier poll no longer holds
                    _uiState.update {
                        it.copy(
                            error = ex,
                            accountRequired = false,
                            notice = if (it.accountRequired) null else it.notice
                        )
                    }
                }
            }
            else -> {
            }
        }
    }

    /**
     * What a rejected CardsRelay order means for the user. A refund pending or sent needs nothing from
     * them, so it is not presented as a failure to report; other reasons name the order and payment.
     */
    private fun cardsRelayRejection(giftCard: GiftCardInfo, txid: String): CTXSpendException =
        when (giftCard.rejectionReason) {
            // The wallet paid, so a payment that reached a closed order is either honoured (a late
            // payment within 24 hours) or returned: never ask for it again.
            CardsRelayConstants.REASON_QUOTE_EXPIRED -> CTXSpendException(
                ResourceString(R.string.gift_card_order_expired_paid),
                giftCard,
                ServiceName.CardsRelay
            ).apply { isRefund = true }
            CardsRelayConstants.REASON_CANCELLED -> CTXSpendException(
                ResourceString(R.string.gift_card_order_cancelled_paid),
                giftCard,
                ServiceName.CardsRelay
            ).apply { isRefund = true }
            CardsRelayConstants.REASON_REFUND_PENDING -> CTXSpendException(
                ResourceString(R.string.gift_card_refund_pending),
                giftCard,
                ServiceName.CardsRelay
            ).apply { isRefund = true }
            // not final: CardsRelay may accept a payment that is only slightly short (paid), or refund it.
            // The order can't be topped up, so the user is never asked to send the difference.
            CardsRelayConstants.REASON_UNDERPAID -> CTXSpendException(
                ResourceString(R.string.gift_card_order_underpaid),
                giftCard,
                ServiceName.CardsRelay
            ).apply { isRefund = true }
            // REFUNDED is what confirms the refund; the refund object that names it can be missing
            CardsRelayConstants.REASON_REFUNDED -> CTXSpendException(
                refundedMessage(giftCard.refundTxId, giftCard.refundCryptoAmount),
                giftCard,
                ServiceName.CardsRelay
            ).apply { isRefund = true }
            else -> CTXSpendException(
                ResourceString(
                    R.string.gift_card_rejected_order,
                    listOf(GiftCardProviderType.CardsRelay.name, giftCard.id, txid)
                ),
                giftCard,
                ServiceName.CardsRelay
            )
        }

    /**
     * The error kept while an order is not delivered yet. A CardsRelay one names its provider, so a
     * support report leaves out what redeems the card; PiggyCards' keeps no provider, as before.
     */
    private fun waitingError(message: String, giftCard: GiftCardInfo, txid: String, isCardsRelay: Boolean) =
        if (isCardsRelay) {
            CTXSpendException(message, ServiceName.CardsRelay).apply {
                giftCardResponse = giftCard
                txId = txid
            }
        } else {
            CTXSpendException(message, giftCard, txid)
        }

    private fun refundedMessage(txId: String?, cryptoAmount: String?): ResourceString {
        val tx = txId?.takeIf { it.isNotBlank() }
        val amount = cryptoAmount?.takeIf { it.isNotBlank() }
        return when {
            tx != null && amount != null -> ResourceString(R.string.gift_card_refunded_amount_tx, listOf(amount, tx))
            tx != null -> ResourceString(R.string.gift_card_refunded_tx, listOf(tx))
            amount != null -> ResourceString(R.string.gift_card_refunded_amount, listOf(amount))
            else -> ResourceString(R.string.gift_card_refunded)
        }
    }

    /**
     * Saves the cards of an [order] found by its transaction when none were restored with the payment.
     * CTX names the merchant; CardsRelay does not. The card's value, where the order gives it, is saved when
     * the card is delivered: a card waiting without one is how a reopened sheet knows it is no new purchase
     * ([logOnPurchaseEvents]). The saved cards reach [uiState] through their observer only, so an older read
     * can't replace a card restored in the meantime.
     *
     * @return whether [uiState] has the cards
     */
    private suspend fun saveCardsIfMissing(txid: String, order: List<GiftCardInfo>): Boolean {
        if (uiState.value.giftCards.isNotEmpty()) return true
        if (giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).isEmpty()) {
            try {
                giftCardDao.insertGiftCards(
                    order.mapIndexed { index, card ->
                        GiftCard.fromHex(
                            txId = txid,
                            merchantName = card.merchantName.orEmpty(),
                            note = card.id,
                            index = index
                        )
                    }
                )
                isRestoredOrder = true
                log.info("saved the order found for {}", txid)
            } catch (e: SQLiteConstraintException) {
                log.info("the card of {} was restored while its order was looked up", txid)
            }
        }
        return withTimeoutOrNull(SAVED_CARD_WAIT) { uiState.first { it.giftCards.isNotEmpty() } } != null
    }

    /**
     * Saves the [orderId] of an order found by its transaction to the cards restored without one: the order
     * number and the help page need it, and the order is asked for by it from then on. A failure is only
     * logged: the order's answer still shows, and the next one tries again.
     */
    private suspend fun saveOrderIdIfMissing(txid: String, orderId: String) {
        if (orderId.isBlank()) return
        val cards = giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).filter { it.note.isNullOrBlank() }
        if (cards.isEmpty()) return
        applicationScope.launch {
            try {
                cards.forEach { card ->
                    metadataProvider.updateGiftCardMetadata(
                        GiftCard.fromHex(txId = txid, index = card.index, note = orderId)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // here, as nothing else catches it: this scope would end the app
                log.warn("the order id of {} could not be saved", txid, e)
            }
        }.join()
    }

    /**
     * Whether the CardsRelay session [question] was asked in has ended (signed out, another sign-in, a wallet
     * reset), so its answer, or its failure, says nothing about the account signed in now. So does one whose
     * session can't be read: the next poll asks again.
     */
    private suspend fun isFromEndedSession(question: CardsRelayRefundChecker.Question?): Boolean {
        if (question == null) return false
        return try {
            question.session != cardsRelayRepository.currentSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("the CardsRelay session could not be read", e)
            true
        }
    }

    /**
     * Saves a CardsRelay card in one write: its number and pin, and the barcode it gives as
     * barcodeValue and barcodeFormat. Without a value the card number is drawn, as for other
     * providers; a value in a format the wallet cannot draw is kept and shown as text.
     * Like every delivery it writes only what the provider gave: the card on screen can be older than the
     * saved one, and must not be written back over it.
     */
    private suspend fun updateCardsRelayCard(card: GiftCard, giftCard: GiftCardInfo) {
        val barcodeValue = giftCard.barcodeContent?.takeIf { it.isNotBlank() }
        applicationScope.launch {
            metadataProvider.updateGiftCardMetadata(
                GiftCard.fromHex(
                    txId = transactionId,
                    index = card.index,
                    number = giftCard.cardNumber,
                    pin = giftCard.cardPin,
                    barcodeValue = barcodeValue,
                    barcodeFormat = barcodeValue?.let { giftCard.barcodeFormat }
                )
            )
        }.join()

        logOnPurchaseEvents(card)
    }

    /** Some cards of a fulfilled multi-card CardsRelay order could not be issued and are refunded. */
    private fun partialRefundNotice(giftCard: GiftCardInfo): ResourceString? {
        val cards = giftCard.partialRefundCards?.takeIf { it > 0 } ?: return null
        return if (giftCard.partialRefundStatus == CardsRelayConstants.REASON_REFUNDED) {
            ResourceString(R.string.gift_card_partial_refunded, listOf(cards))
        } else {
            ResourceString(R.string.gift_card_partial_refund_pending, listOf(cards))
        }
    }

    private fun savedCard(index: Int): GiftCard? = uiState.value.giftCards.find { it.index == index }

    /** Saves the [number] of [card], with the pin and value that [delivered] gives, and the merchant if it has none. */
    private suspend fun updateGiftCard(card: GiftCard, number: String, delivered: GiftCardInfo) {
        applicationScope.launch {
            metadataProvider.updateGiftCardMetadata(
                GiftCard.fromHex(
                    txId = transactionId,
                    merchantName = delivered.merchantName?.takeIf { it.isNotBlank() }.orEmpty(),
                    index = card.index,
                    price = delivered.cardValue,
                    number = number,
                    pin = delivered.cardPin
                )
            )
        }.join()

        logOnPurchaseEvents(card)
    }

    /** Saves the link of [card], with the challenge and value that [delivered] gives, and the merchant if it has none. */
    private suspend fun updateGiftCardWithURL(
        card: GiftCard,
        redeemUrl: String,
        delivered: GiftCardInfo,
        number: String? = null,
        pin: String? = null
    ) {
        applicationScope.launch {
            metadataProvider.updateGiftCardMetadata(
                GiftCard.fromHex(
                    txId = transactionId,
                    merchantName = delivered.merchantName?.takeIf { it.isNotBlank() }.orEmpty(),
                    index = card.index,
                    price = delivered.cardValue,
                    merchantUrl = redeemUrl,
                    redeemUrlChallenge = delivered.redeemUrlChallenge,
                    number = number,
                    pin = pin
                )
            )
        }.join()

        logOnPurchaseEvents(card)
    }

    /** The barcode of a delivered card: the one its url shows, else as [barcodeWithoutUrl]. */
    private suspend fun barcodeOf(giftCard: GiftCardInfo): Barcode? {
        if (giftCard.cardNumber.isNullOrEmpty()) return null
        return giftCard.barcodeUrl?.let { barcodeFromUrl(it) } ?: barcodeWithoutUrl(giftCard)
    }

    /** The barcode the provider gives as text, else the card number. */
    private fun barcodeWithoutUrl(giftCard: GiftCardInfo): Barcode? {
        val number = giftCard.cardNumber ?: return null
        val value = giftCard.barcodeContent?.takeIf { it.isNotEmpty() }
            ?: number.replace(" ", "").replace("-", "")
        return Barcode(value, giftCard.barcodeFormat ?: BarcodeFormat.CODE_128)
    }

    private suspend fun saveBarcode(giftCard: GiftCardInfo, index: Int) {
        barcodeWithoutUrl(giftCard)?.let { saveBarcode(it.value, it.barcodeFormat, index) }
    }

    private suspend fun saveBarcode(value: String, cardFormat: BarcodeFormat, index: Int) {
        try {
            applicationScope.launch {
                metadataProvider.updateGiftCardBarcode(
                    transactionId,
                    index,
                    value,
                    cardFormat
                )
            }.join()
        } catch (ex: Exception) {
            log.error("Failed to save barcode for card $index", ex)
        }
    }

    private suspend fun saveBarcodeUrl(barcodeUrl: String, index: Int): Boolean {
        val barcode = barcodeFromUrl(barcodeUrl) ?: return false
        saveBarcode(barcode.value, barcode.barcodeFormat, index)
        return true
    }

    /** The barcode [barcodeUrl] names or shows, or null. The url encodes the card number: never log it. */
    private suspend fun barcodeFromUrl(barcodeUrl: String): Barcode? {
        return try {
            // first try to read the url
            // example: "https://piggy.cards/index.php?route=tool/barcode\u0026type=code-128\u0026text=98081562014457367722189
            val url = barcodeUrl.toUri()
            if (url.getQueryParameter("route") == "tool/barcode") {
                val cardNumber = url.getQueryParameter("text")
                val format = when (url.getQueryParameter("type")) {
                    "code-128" -> BarcodeFormat.CODE_128
                    else -> null
                }
                if (cardNumber != null && format != null) {
                    return Barcode(cardNumber.replace(" ", "").replace("-", ""), format)
                }
            }
            val imageRequest = ImageRequest.Builder(context)
                .data(barcodeUrl)
                .allowHardware(false) // Qr.scanBarcode needs CPU access to the pixels
                // the URL encodes the card number; keep the barcode out of Coil's caches
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val bitmap = requireNotNull(context.imageLoader.execute(imageRequest).drawable) {
                "failed to load barcode image"
            }.toBitmap()
            val decodeResult = Qr.scanBarcode(bitmap)

            if (decodeResult != null) {
                Barcode(decodeResult.first.replace(" ", "").replace("-", ""), decodeResult.second)
            } else {
                log.error("the barcode image could not be read")
                null
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log.error("Failed to load and decode the barcode image: {}", ex.javaClass.simpleName)
            null
        }
    }

    /**
     * CardsRelay's help page for the order of [state], or null when there is none: another provider, or a card
     * without its order id.
     */
    fun orderHelpUrl(state: GiftCardUIState): String? {
        val orderId = state.giftCard?.note
        if (state.serviceName != ServiceName.CardsRelay || orderId.isNullOrBlank()) return null
        return CardsRelayConstants.orderHelpUrl(orderId)
    }

    fun logEvent(event: String) {
        analyticsService.logEvent(event, mapOf())
    }

    private fun logOnPurchaseEvents(giftCard: GiftCard) {
        // Bought earlier, only found again now. The saved card says so after the sheet is reopened: a purchase
        // saves its merchant and price, a recovered order lacks one of them
        if (isRestoredOrder || giftCard.merchantName.isBlank() || giftCard.price == 0.0) return
        analyticsService.logEvent(AnalyticsConstants.DashSpend.SUCCESSFUL_PURCHASE, mapOf())
        analyticsService.logEvent(
            AnalyticsConstants.DashSpend.MERCHANT_NAME,
            mapOf(AnalyticsConstants.Parameter.VALUE to giftCard.merchantName)
        )
    }

    private fun cancelTicker() {
        tickerJob?.cancel()
        tickerJob = null
        retries = 0
        _uiState.update { it.copy(pollingStopped = true) }
    }
}
