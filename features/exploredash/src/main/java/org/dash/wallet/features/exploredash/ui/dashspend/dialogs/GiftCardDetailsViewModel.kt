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
import android.graphics.Bitmap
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
import org.dash.wallet.common.util.LogPrivacy
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.Barcode
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.repository.PiggyCardsRepository
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject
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
    // The sheet has stopped asking the provider: the card arrived, the order ended, or asking failed
    val pollingStopped: Boolean = false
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
    private val walletData: WalletDataProvider,
    private val ctxSpendConfig: CTXSpendConfig
) : ViewModel() {
    /** Card numbers and barcode URLs may be logged in full only on a test network (rule 6.1). */
    private val logFullDetail: Boolean
        get() = LogPrivacy.fullDetail(walletData.networkId)

    @Volatile
    private var lastOrderStatusLogged: String? = null

    companion object {
        private val log = LoggerFactory.getLogger(GiftCardDetailsViewModel::class.java)

        internal fun orderStatusLine(service: String, orderId: String?, txid: String, status: GiftCardStatus?) =
            "$service order $orderId for tx $txid: ${status ?: "no card returned"}"
    }

    lateinit var transactionId: String
        private set
    private var cardIndex: Int = 0
    private var tickerJob: Job? = null

    private var retries = 3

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
            }
            .launchIn(viewModelScope)

        giftCardDao.observeCardForTransaction(TxIds.toBytes(transactionId))
            .filterNotNull()
            .distinctUntilChanged()
            .onEach { giftCards ->
                _uiState.update { currentState ->
                    currentState.copy(
                        giftCards = giftCards,
                        barcodes = giftCards.map {
                            when {
                                it.barcodeValue != null && it.barcodeFormat != null ->
                                    Barcode(it.barcodeValue!!, it.barcodeFormat!!)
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
                // A card restored from the network has no order id (note). CTX can still be asked for
                // the order by its transaction id, so such a card is polled too.
                val needsPolling = waiting.any { it.note != null } ||
                    (waiting.isNotEmpty() && isCtxTransaction(transactionId))
                // An ended order stays ended: a later change to its row (a restore filling in the
                // merchant name) must not start the asking again and take its error off the screen
                if (needsPolling && !uiState.value.hasOrderEnded && tickerJob?.isActive != true) {
                    _uiState.update { it.copy(pollingStopped = false) }
                    tickerJob = TickerFlow(period = 0.5.seconds, initialDelay = 1.seconds)
                        .cancellable()
                        .onEach { fetchGiftCardInfo(transactionId) }
                        .launchIn(viewModelScope)
                }
            }
            .launchIn(viewModelScope)
    }

    private suspend fun isCtxTransaction(txid: String) = withContext(Dispatchers.IO) {
        metadataProvider.getTransactionMetadata(txid)?.service == ServiceName.CTXSpend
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
                tickerJob = TickerFlow(period = 0.5.seconds, initialDelay = 1.seconds)
                    .cancellable()
                    .onEach { fetchGiftCardInfo(transactionId) }
                    .launchIn(viewModelScope)
            }
        }
    }

    /**
     * Logs the order number with its transaction and status, which support needs to look a purchase
     * up with the provider. The screen polls, so only a change is logged.
     */
    private fun logOrderStatus(service: String, orderId: String?, txid: String, status: GiftCardStatus?) {
        val line = orderStatusLine(service, orderId, txid, status)
        if (line != lastOrderStatusLogged) {
            lastOrderStatusLogged = line
            log.info(line)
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

                var orderId: String? = null
                try {
                    orderId = giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).firstOrNull()?.note
                    val giftCards = if (orderId != null) {
                        ctxSpendRepository.getGiftCard(orderId)
                    } else {
                        ctxSpendRepository.getGiftCardByTxId(TxIds.toBase58(txid))
                    }
                    val giftCard = giftCards.firstOrNull()
                    // A card restored from the network has no order number of its own.
                    orderId = orderId ?: giftCard?.id
                    logOrderStatus(ServiceName.CTXSpend, orderId, txid, giftCard?.status)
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
                                    updateGiftCard(0, giftCard.cardNumber, giftCard.cardPin)
                                    val barcodeForLog = LogPrivacy.url(giftCard.barcodeUrl, logFullDetail)
                                    log.info("CTXSpend: saving barcode for: {}", barcodeForLog)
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
                                                    giftCard.merchantName ?: "unknown merchant"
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
                                    updateGiftCardWithURL(index = 0, giftCard.redeemUrl, giftCard.redeemUrlChallenge)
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
                                log.error("CTX order {} for tx {} is {}", giftCard.id, txid, outcome)
                                analyticsService.logError(
                                    CTXSpendException("CTXSpend returned error: $outcome", giftCard, ""),
                                    "CTX returned error: $outcome ${
                                    giftCard.merchantName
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
                        log.error("CTX returned no gift card for order {}, tx {}", orderId, txid)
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
                    log.error("Failed to fetch gift card info for order {}, tx {}", orderId, txid, ex)
                    _uiState.update { it.copy(error = ex) }
                }
            }
            ServiceName.PiggyCards -> {
                val email = piggyCardsRepository.getAccountEmail()

                if (!piggyCardsRepository.isUserSignedIn() || email.isNullOrEmpty()) {
                    log.error("not logged in to DashSpend (PiggyCards) while attempting to fetch gift card info")
                    _uiState.update {
                        it.copy(
                            error = CTXSpendException(ResourceString(R.string.log_in_to_ctxspend_account))
                        )
                    }
                    cancelTicker()
                    return@withContext
                }

                val orderId = giftCardDao.getCardForTransaction(TxIds.toBytes(txid)).firstOrNull()?.note
                if (orderId == null) {
                    log.error("piggycards order # is missing for $txid")
                    return@withContext
                }
                log.info(
                    "piggycard tx: {} and order: {}",
                    walletData.getTransactionHex(txid),
                    orderId
                )

                try {
                    val giftCards = piggyCardsRepository.getGiftCard(orderId)
                    val giftCard = giftCards.firstOrNull()
                    logOrderStatus(ServiceName.PiggyCards, orderId, txid, giftCard?.status)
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
                                        txid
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
                                        txid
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
                                            AnalyticsConstants.Parameter.ARG1 to "PiggyCards",
                                            AnalyticsConstants.Parameter.ARG2 to (
                                                giftCard.merchantName ?: "unknown merchant"
                                                )
                                        )
                                    )
                                    ctxSpendConfig.set(CTXSpendConfig.PREFS_LAST_PURCHASE_START, -1L)
                                }
                                if (uiState.value.giftCards.size < giftCards.size) {
                                    // add dummy cards so every server card has a local row.
                                    // index is the row's primary-key component; keep it
                                    // contiguous from the current max so positions line up.
                                    val cardToCopy = uiState.value.giftCards.maxByOrNull { it.index }
                                    if (cardToCopy != null) {
                                        val nextIndex = cardToCopy.index + 1
                                        val missing = giftCards.size - uiState.value.giftCards.size
                                        val added = (0 until missing).map { i ->
                                            cardToCopy.copyCard(
                                                index = nextIndex + i,
                                                number = null,
                                                pin = null,
                                                merchantUrl = null,
                                                barcodeFormat = null,
                                                barcodeValue = null
                                            )
                                        }
                                        added.forEach { giftCardDao.insertGiftCard(it) }
                                        _uiState.update { state ->
                                            state.copy(giftCards = state.giftCards + added)
                                        }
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
                                val localCards = uiState.value.giftCards.sortedBy { it.index }
                                giftCards.forEachIndexed { position, giftCard ->
                                    val cardIndex = localCards.getOrNull(position)?.index
                                    if (cardIndex == null) {
                                        log.error(
                                            "no local row for server card position $position " +
                                                "(${localCards.size} local, ${giftCards.size} server) for $txid"
                                        )
                                        return@forEachIndexed
                                    }
                                    if (!giftCard.cardNumber.isNullOrEmpty()) {
                                        updateGiftCard(cardIndex, giftCard.cardNumber, giftCard.cardPin)
                                        val barcodeForLog = LogPrivacy.url(giftCard.barcodeUrl, logFullDetail)
                                        log.info("PiggyCards: saving barcode for: {}", barcodeForLog)
                                        giftCard.barcodeUrl?.let {
                                            if (!saveBarcodeUrl(it, cardIndex)) {
                                                saveBarcode(giftCard, cardIndex)
                                            }
                                        }
                                    } else if (giftCard.redeemUrl?.isNotEmpty() == true) {
                                        updateGiftCardWithURL(
                                            cardIndex,
                                            giftCard.redeemUrl,
                                            giftCard.redeemUrlChallenge
                                        )
                                    }
                                }
                                cancelTicker()
                                uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = null
                                )
                            }

                            GiftCardStatus.REJECTED -> {
                                log.error("PiggyCards order {} for tx {} is rejected", orderId, txid)
                                analyticsService.logError(
                                    CTXSpendException("PiggyCards returned error: rejected", giftCard, ""),
                                    "PiggyCards returned error: rejected ${
                                    giftCard.merchantName
                                    } for ${giftCard.fiatAmount} ${giftCard.fiatCurrency}"
                                )
                                val newState = uiState.value.copy(
                                    status = giftCard.status,
                                    queries = uiState.value.queries + 1,
                                    error = CTXSpendException(
                                        ResourceString(
                                            R.string.gift_card_rejected,
                                            listOf(
                                                GiftCardProviderType.PiggyCards.name,
                                                giftCard.id,
                                                giftCard.paymentId ?: "",
                                                txid
                                            )
                                        ),
                                        giftCard,
                                        ServiceName.PiggyCards
                                    )
                                )
                                cancelTicker()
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
                        log.error("PiggyCards returned no gift card for order {}, tx {}", orderId, txid)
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
                    log.error("Failed to fetch gift card info for order {}, tx {}", orderId, txid, ex)
                    _uiState.update { it.copy(error = ex) }
                }
            }
            else -> {
            }
        }
    }

    private suspend fun updateGiftCard(index: Int, number: String, pinCode: String?) {
        val giftCard = uiState.value.giftCards.find { it.index == index } ?: return
        applicationScope.launch {
            metadataProvider.updateGiftCardMetadata(
                giftCard.copyCard(
                    number = number,
                    pin = pinCode
                )
            )
        }.join()

        logOnPurchaseEvents(giftCard)
    }

    private suspend fun updateGiftCardWithURL(index: Int, redeemUrl: String, redeemUrlChallenge: String?) {
        val giftCard = uiState.value.giftCards.find { it.index == index } ?: return

        applicationScope.launch {
            metadataProvider.updateGiftCardMetadata(
                giftCard.copyCard(
                    merchantUrl = redeemUrl,
                    redeemUrlChallenge = redeemUrlChallenge
                )
            )
        }.join()

        logOnPurchaseEvents(giftCard)
    }

    private suspend fun saveBarcode(giftCard: GiftCardInfo, index: Int) {
        val number = giftCard.cardNumber ?: return
        val value = giftCard.barcodeContent?.takeIf { it.isNotEmpty() }
            ?: number.replace(" ", "").replace("-", "")
        saveBarcode(value, giftCard.barcodeFormat ?: BarcodeFormat.CODE_128, index)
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
                    applicationScope.launch {
                        metadataProvider.updateGiftCardBarcode(
                            transactionId,
                            index,
                            cardNumber.replace(" ", "").replace("-", ""),
                            format
                        )
                    }.join()
                    return true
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

            return if (decodeResult != null) {
                applicationScope.launch {
                    metadataProvider.updateGiftCardBarcode(
                        transactionId,
                        index,
                        decodeResult.first.replace(" ", "").replace("-", ""),
                        decodeResult.second
                    )
                }.join()
                true
            } else {
                log.error("ScanBarcode returned null: {}", LogPrivacy.url(barcodeUrl, logFullDetail))
                false
            }
        } catch (ex: Exception) {
            log.error("Failed to resize and decode barcode: {}", LogPrivacy.url(barcodeUrl, logFullDetail), ex)
            false
        }
    }

    fun logEvent(event: String) {
        analyticsService.logEvent(event, mapOf())
    }

    private fun logOnPurchaseEvents(giftCard: GiftCard) {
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
