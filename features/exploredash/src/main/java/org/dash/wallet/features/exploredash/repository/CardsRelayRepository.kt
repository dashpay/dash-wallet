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
package org.dash.wallet.features.exploredash.repository

import com.google.zxing.BarcodeFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.assignRefundAddressOffMain
import org.dash.wallet.common.cancelRefundAddressOffMain
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.holdRefundAddressOffMain
import org.dash.wallet.common.releaseRefundAddressOffMain
import org.dash.wallet.common.reserveRefundAddressStringOffMain
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayMerchantResponse
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderItem
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderRequest
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.DenominationType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.LoginRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.VerifyEmailRequest
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.dashspend.model.UpdatedMerchantDetails
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.service.cardsrelay.CardsRelayApi
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.slf4j.LoggerFactory
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * CardsRelay client API v1. Login, tokens and errors follow CTX; orders take one card and one
 * denomination (1 to 3 units) with an Idempotency-Key and a refund address, and a paid order
 * returns one entry in `cards` per unit.
 *
 * Merchant ids here are catalogue entry ids (`{productId}-fixed` / `{productId}-range`), which the
 * explore dataset stores as `gift_card_providers.sourceId`.
 */
class CardsRelayRepository(
    private val api: CardsRelayApi,
    private val config: CardsRelayConfig,
    private val tokenAuthenticator: TokenAuthenticator,
    private val walletDataProvider: WalletDataProvider
) : DashSpendRepository {
    companion object {
        private val log = LoggerFactory.getLogger(CardsRelayRepository::class.java)
        const val DASH_PAYMENT_KEY = "DASH.DASH"

        /** Code of a POST /gift-cards that is still being handled for the same Idempotency-Key. */
        const val REQUEST_IN_PROGRESS = "REQUEST_IN_PROGRESS"

        /** Retries of one order: the same Idempotency-Key and refund address each time. */
        const val MAX_ORDER_RETRIES = 2
        private val NO_RESPONSE_RETRY_DELAY = 1.seconds

        /** The longest `retryAfter` waited out here; a longer one is left to the user to retry later. */
        const val MAX_RETRY_AFTER_SECONDS = 10
    }

    private val merchantMap = ConcurrentHashMap<String, CardsRelayMerchantResponse>()

    override val userEmail: Flow<String?> = config.observeSecureData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)

    override suspend fun signup(email: String) = login(email)

    override suspend fun login(email: String): Boolean {
        api.login(LoginRequest(email = email))
        config.setSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL, email)
        return true
    }

    override suspend fun verifyEmail(code: String): Boolean {
        val email = config.getSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)
            ?: throw IllegalStateException("no CardsRelay email to verify")
        val response = api.verifyEmail(VerifyEmailRequest(email = email, code = code))
        val accessToken = response?.accessToken
        val refreshToken = response?.refreshToken

        if (accessToken.isNullOrBlank() || refreshToken.isNullOrBlank()) {
            return false
        }

        config.saveTokenState(accessToken, refreshToken)
        return config.getSecuredData(CTXSpendConfig.PREFS_KEY_ACCESS_TOKEN)?.isNotEmpty() ?: false
    }

    override suspend fun isUserSignedIn() =
        config.getSecuredData(CTXSpendConfig.PREFS_KEY_ACCESS_TOKEN)?.isNotEmpty() ?: false

    /** @see CTXSpendConfig.currentSession */
    suspend fun currentSession(): Int = config.currentSession()

    override suspend fun logout() {
        config.clearAll()
    }

    override suspend fun refreshToken(): Boolean = tokenAuthenticator.refreshAccessToken() != null

    suspend fun getAccountEmail(): String? = config.getSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)

    /** The browse endpoint needs no sign-in. */
    override suspend fun getMerchant(merchantId: String): UpdatedMerchantDetails? {
        val response = api.getMerchant(merchantId)
        merchantMap[merchantId] = response
        val isRange = response.denominationsType == CardsRelayConstants.MODE_RANGE
        val denominations = response.denominations.orEmpty().mapNotNull { it?.toDoubleOrNull() }
        return UpdatedMerchantDetails(
            id = response.id ?: merchantId,
            denominations = denominations,
            // the explore dataset stores a range card as min-max, which is what the purchase screens read
            denominationsType = if (isRange) DenominationType.MinMax.value else DenominationType.Fixed.value,
            savingsPercentage = response.savingsPercentage ?: 0,
            redeemType = response.redeemType ?: "",
            enabled = response.enabled,
            quantity = if (isRange) mapOf() else response.stockByDenomination(denominations)
        )
    }

    override suspend fun orderGiftcard(
        cryptoCurrency: String,
        fiatCurrency: String,
        order: GiftCardShoppingCart,
        merchantId: String
    ): List<GiftCardInfo> {
        val items = order.map { it }.filter { it.quantity > 0 }
        require(items.size == 1) { "CardsRelay takes one card and one denomination per order" }
        val item = items.first()
        require(item.quantity in 1..CardsRelayConstants.MAX_QUANTITY) {
            "CardsRelay takes up to ${CardsRelayConstants.MAX_QUANTITY} card(s) per order"
        }

        val merchant = merchantMap[merchantId] ?: api.getMerchant(merchantId).also { merchantMap[merchantId] = it }
        val isRange = merchant.denominationsType == CardsRelayConstants.MODE_RANGE
        // The cart was filled from an earlier read: order only what these details still sell
        require(merchant.enabled) { "CardsRelay merchant $merchantId is disabled" }
        val amount = BigDecimal.valueOf(item.value)
        val listed = merchant.denominations.orEmpty().mapNotNull { it?.toBigDecimalOrNull() }
        if (isRange) {
            val min = listed.minOrNull()
            val max = listed.maxOrNull()
            require(min != null && max != null && amount >= min && amount <= max) {
                "${item.value} is outside the CardsRelay range of $merchantId"
            }
        } else {
            require(listed.any { it.compareTo(amount) == 0 }) {
                "${item.value} is not a listed CardsRelay denomination of $merchantId"
            }
            val inStock = merchant.stockByDenomination(listOf(item.value))[item.value] ?: 0
            require(item.quantity <= inStock) { "only $inStock of ${item.value} in stock at $merchantId" }
        }
        // a regular (P2PKH) address of this wallet: CardsRelay never refunds to a shielded one, and the order
        // keeps it for good. One key per purchase attempt, for the retries of this order and for the address it
        // reserved, which is freed when the order is refused or delivers its card (updateRefundAddress).
        val idempotencyKey = UUID.randomUUID().toString()
        val refundAddress = walletDataProvider.reserveRefundAddressStringOffMain(idempotencyKey)
        val request = if (isRange) {
            require(item.quantity == 1) { "a CardsRelay range card is ordered one at a time" }
            CardsRelayOrderRequest(
                merchantId = merchantId,
                fiatCurrency = fiatCurrency,
                cryptoCurrency = cryptoCurrency,
                refundAddress = refundAddress,
                fiatAmount = BigDecimal.valueOf(item.value).setScale(2, RoundingMode.HALF_UP).toPlainString()
            )
        } else {
            CardsRelayOrderRequest(
                merchantId = merchantId,
                fiatCurrency = fiatCurrency,
                cryptoCurrency = cryptoCurrency,
                refundAddress = refundAddress,
                items = listOf(CardsRelayOrderItem(merchant.denominationString(item.value), item.quantity))
            )
        }
        val response = createOrder(idempotencyKey, request)
        val orderId = response.requireId()
        if (!walletDataProvider.assignRefundAddressOffMain(idempotencyKey, orderId)) {
            // before the payment: an order without a saved refund address is left to expire unpaid
            throw CTXSpendException("refund address of order $orderId not saved", ServiceName.CardsRelay)
        }
        log.info("CardsRelay order {} created: status {}, expires {}", orderId, response.status, response.expiresAt)

        if (response.paymentUrls?.get(DASH_PAYMENT_KEY).isNullOrEmpty()) {
            // no body in the exception: an order response can carry cards and addresses
            throw CTXSpendException(
                "CardsRelay order $orderId has no DASH payment url",
                ServiceName.CardsRelay,
                200,
                null
            )
        }

        val cardValue = if (isRange) {
            request.fiatAmount
        } else {
            BigDecimal(request.items!!.first().denomination).setScale(2, RoundingMode.HALF_UP).toPlainString()
        }
        // one local card per unit, like PiggyCards: they share the order id and are matched by position
        return (0 until item.quantity).map {
            response.toGiftCardInfo(orderId, cardFiatAmount = cardValue)
        }
    }

    /**
     * POST /gift-cards, retried up to [MAX_ORDER_RETRIES] times with the same [idempotencyKey] and
     * [request], so a retry can only return the order already created, never a second one: when no
     * response came back (the order may exist), and on REQUEST_IN_PROGRESS after its `retryAfter`, when that
     * is at most [MAX_RETRY_AFTER_SECONDS]: a longer wait is never cut short, the refusal is thrown instead.
     * Any other answer is CardsRelay's verdict and is thrown as it is. A refusal that leaves no order behind
     * frees the refund address; after a lost answer or REQUEST_IN_PROGRESS the order may exist, so it is kept.
     */
    private suspend fun createOrder(idempotencyKey: String, request: CardsRelayOrderRequest): CardsRelayOrderResponse {
        var retries = 0
        var orderMayExist = false
        while (true) {
            try {
                return api.createOrder(idempotencyKey, request)
            } catch (e: CTXSpendException) {
                val error = e.cardsRelayError
                val wait = (error?.retryAfterSeconds ?: 1).coerceAtLeast(1)
                if (error?.code != REQUEST_IN_PROGRESS || retries >= MAX_ORDER_RETRIES ||
                    wait > MAX_RETRY_AFTER_SECONDS
                ) {
                    if (!orderMayExist && e.isOrderRefusal()) {
                        walletDataProvider.cancelRefundAddressOffMain(idempotencyKey)
                    }
                    throw e
                }
                orderMayExist = true
                log.info("CardsRelay order still in progress: retrying in {} s with the same key", wait)
                delay(wait.seconds)
            } catch (e: IOException) {
                if (retries >= MAX_ORDER_RETRIES) {
                    throw e
                }
                orderMayExist = true
                log.warn("no answer to the CardsRelay order: retrying with the same key", e)
                delay(NO_RESPONSE_RETRY_DELAY)
            }
            retries++
        }
    }

    /** CardsRelay named a reason not to create the order. A 5xx or an unreadable body proves nothing. */
    private fun CTXSpendException.isOrderRefusal(): Boolean {
        val code = cardsRelayError?.code
        return errorCode in 400..499 && !code.isNullOrBlank() && code != REQUEST_IN_PROGRESS &&
            code != CardsRelayOrderError.CODE_IDEMPOTENCY_CONFLICT
    }

    override suspend fun getGiftCard(giftCardId: String): List<GiftCardInfo> =
        api.getOrder(giftCardId).also { updateRefundAddress(it) }.toGiftCardInfoList()

    /** [txId] is the 64 hex character transaction id. */
    override suspend fun getGiftCardByTxId(txId: String): List<GiftCardInfo> =
        api.getOrderByTxId(txId).also { updateRefundAddress(it) }.toGiftCardInfoList()

    /**
     * An order that delivered all its cards is owed no refund, so another order may use its refund address.
     * Any other keeps it, also after a reinstall lost the reservation. That includes one that names its refund:
     * the wallet ignores the address once the refund has reached it.
     */
    private suspend fun updateRefundAddress(order: CardsRelayOrderResponse) {
        val orderId = order.id?.takeIf { it.isNotBlank() } ?: return
        val address = order.refundAddress?.takeIf { it.isNotBlank() } ?: return
        val delivered = order.giftCardStatus() == GiftCardStatus.FULFILLED && !order.cards.isNullOrEmpty() &&
            order.refund == null && order.partialRefund == null
        if (delivered) {
            walletDataProvider.releaseRefundAddressOffMain(address, orderId)
        } else {
            walletDataProvider.holdRefundAddressOffMain(address, orderId)
        }
    }

    override fun getGiftCardDiscount(merchantId: String, denomination: Double): Double {
        val merchant = merchantMap[merchantId] ?: return 0.0
        val amount = BigDecimal.valueOf(denomination)
        val bps = if (merchant.denominationsType == CardsRelayConstants.MODE_RANGE) {
            merchant.savingsByRange.orEmpty().filterNotNull().firstOrNull { band ->
                val min = band.min?.toBigDecimalOrNull()
                val max = band.max?.toBigDecimalOrNull()
                min != null && max != null && amount >= min && amount <= max
            }?.bps
        } else {
            merchant.savingsByDenomination?.entries?.firstOrNull { (key, value) ->
                value != null && key.toBigDecimalOrNull()?.compareTo(amount) == 0
            }?.value
        } ?: merchant.savingsPercentage ?: 0
        return bps / 10000.0
    }

    /**
     * How many of each listed denomination one order may buy. A denomination missing from `stock`,
     * or with a null count, reads as sold out (0) rather than unlimited: only what the API says is
     * in stock can be chosen.
     */
    private fun CardsRelayMerchantResponse.stockByDenomination(denominations: List<Double>): Map<Double, Int> {
        val counts = stock.orEmpty().mapNotNull { (denomination, count) ->
            val amount = denomination.toBigDecimalOrNull()
            if (amount != null && count != null) amount to count else null
        }
        return denominations.associateWith { denomination ->
            val amount = BigDecimal.valueOf(denomination)
            counts.firstOrNull { (key, _) -> key.compareTo(amount) == 0 }?.second?.coerceAtLeast(0) ?: 0
        }
    }

    private fun CardsRelayMerchantResponse.denominationString(value: Double): String {
        val amount = BigDecimal.valueOf(value)
        return denominations.orEmpty().filterNotNull().firstOrNull { it.toBigDecimalOrNull()?.compareTo(amount) == 0 }
            ?: amount.stripTrailingZeros().toPlainString()
    }

    private fun barcodeFormatOf(format: String?): BarcodeFormat? = when (format?.lowercase()) {
        "code128", "code128a" -> BarcodeFormat.CODE_128
        "itf" -> BarcodeFormat.ITF
        "code39" -> BarcodeFormat.CODE_39
        "pdf417" -> BarcodeFormat.PDF_417
        "ean13" -> BarcodeFormat.EAN_13
        "upca" -> BarcodeFormat.UPC_A
        "qr" -> BarcodeFormat.QR_CODE
        else -> null
    }

    /** The order id; a body without one is not an order, and is refused rather than shown. */
    private fun CardsRelayOrderResponse.requireId(): String = id?.takeIf { it.isNotBlank() }
        ?: throw CTXSpendException("CardsRelay order response has no id", ServiceName.CardsRelay, 200, null)

    private fun CardsRelayOrderResponse.giftCardStatus(): GiftCardStatus = when (status?.lowercase()) {
        "unpaid" -> GiftCardStatus.UNPAID
        "paid" -> GiftCardStatus.PAID
        "fulfilled" -> GiftCardStatus.FULFILLED
        "rejected" -> GiftCardStatus.REJECTED
        // the guide: a status added later (or none) is to be read as paid, never as rejected
        else -> GiftCardStatus.PAID
    }

    private fun CardsRelayOrderResponse.toGiftCardInfo(
        orderId: String,
        cardFiatAmount: String? = paymentFiatAmount,
        index: Int = -1
    ): GiftCardInfo {
        val card = cards?.getOrNull(index)
        return GiftCardInfo(
            id = orderId,
            merchantName = null,
            status = giftCardStatus(),
            // barcodeUrl is a sample picture on mock cards and encodes nothing: never used
            barcodeUrl = null,
            barcodeContent = card?.barcodeValue?.takeIf { it.isNotBlank() },
            // null with a barcodeContent means the value is shown as text, not drawn
            barcodeFormat = barcodeFormatOf(card?.barcodeFormat),
            cardNumber = card?.number,
            cardPin = card?.pin,
            cryptoAmount = paymentCryptoAmount,
            cryptoCurrency = paymentCryptoCurrency,
            paymentCryptoNetwork = paymentCryptoCurrency,
            paymentId = orderId,
            // savings is exact; percentDiscount is rounded to one decimal place
            percentDiscount = savings?.let { BigDecimal(it).movePointLeft(2).toPlainString() } ?: percentDiscount,
            rate = rate,
            redeemUrl = card?.redeemUrl,
            redeemUrlChallenge = card?.redeemUrlChallenge,
            fiatAmount = cardFiatAmount,
            fiatCurrency = paymentFiatCurrency,
            paymentUrls = paymentUrls,
            rejectionReason = reason,
            refundTxId = refund?.txId,
            refundCryptoAmount = refund?.cryptoAmount,
            partialRefundCards = partialRefund?.cardsRefunded,
            partialRefundStatus = partialRefund?.status,
            partialRefundTxId = partialRefund?.txId
        )
    }

    private fun CardsRelayOrderResponse.toGiftCardInfoList(): List<GiftCardInfo> {
        val orderId = requireId()
        if (reason != null) {
            log.info("CardsRelay order {}: {} ({})", orderId, status, reason)
        }
        val cardList = cards.orEmpty()
        return if (cardList.isEmpty()) {
            listOf(toGiftCardInfo(orderId))
        } else {
            cardList.indices.map { toGiftCardInfo(orderId, index = it) }
        }
    }
}
