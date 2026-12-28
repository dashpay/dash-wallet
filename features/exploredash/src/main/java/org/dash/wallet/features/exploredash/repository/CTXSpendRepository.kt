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

package org.dash.wallet.features.exploredash.repository

import androidx.annotation.StringRes
import com.google.gson.Gson
import com.google.gson.stream.MalformedJsonException
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.util.ResourceString
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GetMerchantResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GiftCardResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.LoginRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.PurchaseGiftCardRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.VerifyEmailRequest
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.dashspend.model.UpdatedMerchantDetails
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendApi
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.net.ssl.SSLHandshakeException

class CTXSpendException(
    message: String,
    val serviceName: String? = null,
    val errorCode: Int? = null,
    val errorBody: String? = null,
    cause: Throwable? = null
) : IOException(message, cause) {
    var resourceString: ResourceString? = null
    var giftCardResponse: GiftCardInfo? = null
    var txId: String? = null

    /** The provider's own explanation, written for the buyer, when it did not come in a JSON error body. */
    var providerReason: String? = null

    /** The order was not fulfilled but its payment is being, or has been, refunded: nothing for the user to do. */
    var isRefund: Boolean = false

    /**
     * The body as a map, parsed on first use, for the CTX and PiggyCards shapes. Always empty for CardsRelay:
     * its body has another shape and is read through [cardsRelayError] only, so it is parsed once.
     */
    private val errorMap: Map<String, Any> by lazy {
        try {
            if (errorBody != null && serviceName != ServiceName.CardsRelay) {
                @Suppress("UNCHECKED_CAST")
                Gson().fromJson(errorBody, Map::class.java) as? Map<String, Any> ?: emptyMap()
            } else {
                emptyMap()
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** The typed CardsRelay error, or null for other providers and for failures without an HTTP status. */
    val cardsRelayError: CardsRelayApiError? by lazy {
        if (serviceName == ServiceName.CardsRelay && errorCode != null) {
            CardsRelayApiError.parse(errorCode, errorBody)
        } else {
            null
        }
    }

    constructor(
        message: ResourceString,
        giftCardResponse: GiftCardInfo? = null,
        serviceName: String? = null
    ) : this("", serviceName) {
        this.resourceString = message
        this.giftCardResponse = giftCardResponse
    }

    constructor(message: String, giftCardResponse: GiftCardInfo?, txId: String) : this(message) {
        this.giftCardResponse = giftCardResponse
        this.txId = txId
    }

    /** The provider's error code from a JSON error body (CardsRelay: `code`, UPPER_SNAKE), if there is one. */
    val apiErrorCode: String?
        get() = if (serviceName == ServiceName.CardsRelay) cardsRelayError?.code else errorMap["code"] as? String

    /** CTX's key for the error, from a body of the shape {"error": "<key>", "message": "<text>"}. */
    val errorKey: String?
        get() = errorMap["error"] as? String

    /** The provider's English text for the error. For logs and support reports; the screen shows [errorKeyMessage]. */
    val errorKeyText: String?
        get() = (cardsRelayError?.message ?: errorMap["message"] as? String)?.takeIf { it.isNotBlank() }

    /** The translated message for [errorKey], or null when the key is absent or has none. */
    @get:StringRes
    val errorKeyMessage: Int?
        get() = ERROR_KEY_MESSAGES[errorKey]

    val isLimitError: Boolean
        get() {
            val fiatAmount = ((errorMap["fields"] as? Map<*, *>)?.get("fiatAmount") as? List<*>)?.firstOrNull()
            return errorCode == 400 && (
                fiatAmount == "above threshold" || fiatAmount == "below threshold" ||
                    errorKey == ERR_AMOUNT_ABOVE_MAXIMUM || errorKey == ERR_AMOUNT_BELOW_MINIMUM
                )
        }
    val isNetworkError: Boolean
        get() = cause?.let { it is SSLHandshakeException } ?: false

    /**
     * The provider's answer never arrived (no connection, a timeout, a connection cut off). A cause that is
     * another provider error, or JSON that could not be read, means there was an answer.
     */
    val isNoResponse: Boolean
        get() = errorCode == null &&
            cause.let { it is IOException && it !is CTXSpendException && it !is MalformedJsonException }
    val isRegionNotAllowed: Boolean
        get() = errorBody == "Client Transactions Not Allowed For This Region"

    val isOutOfStock: Boolean
        get() {
            val message = errorMap["message"] as? String ?: ""
            val outOfStockRegex = Regex("Gift card \\d+ is out of stock")
            return errorCode == 500 && outOfStockRegex.matches(message) || outOfStockRegex.matches(errorBody ?: "") ||
                errorKey == ERR_NO_AVAILABLE_STOCK
        }

    val orderId: String?
        get() = giftCardResponse?.id

    override fun toString(): String {
        return "DashSpend error: $message\n  $giftCardResponse\n  $errorCode: $errorBody"
    }

    companion object {
        // CTX error keys the purchase screen has its own message for
        private const val ERR_AMOUNT_ABOVE_MAXIMUM = "ErrAmountAboveMaximum"
        private const val ERR_AMOUNT_BELOW_MINIMUM = "ErrAmountBelowMinimum"
        private const val ERR_NO_AVAILABLE_STOCK = "ErrNoAvailableStock"

        // CTX error keys a buyer can meet that have no screen of their own; several keys share a message
        private val ERROR_KEY_MESSAGES = mapOf(
            "ErrAmountDenominationInvalid" to R.string.gift_card_error_denomination,
            "ErrAmountFractional" to R.string.gift_card_error_fractional_amount,
            "ErrPurchaseLimitExceeded" to R.string.gift_card_error_purchase_limit,
            "ErrDiscountsExpired" to R.string.gift_card_error_discount_changed,
            "ErrProviderDiscountNotFound" to R.string.gift_card_error_discount_changed,
            "ErrDiscountsUnavailable" to R.string.gift_card_error_discount_unavailable,
            "ErrNoDiscountsAvailable" to R.string.gift_card_error_discount_unavailable,
            "ErrMerchantDisabled" to R.string.gift_card_error_merchant_unavailable,
            "ErrMerchantNotFound" to R.string.gift_card_error_merchant_unavailable,
            "ErrMaintenanceMode" to R.string.gift_card_error_service_unavailable,
            "ErrKillSwitchActive" to R.string.gift_card_error_service_unavailable,
            "ErrChainUnavailable" to R.string.gift_card_error_service_unavailable,
            "ErrRateUnavailable" to R.string.gift_card_error_service_unavailable,
            "ErrServerError" to R.string.gift_card_error_service_unavailable,
            "ErrRateLimitReached" to R.string.gift_card_error_rate_limit,
            "ErrPaymentCancelled" to R.string.gift_card_error_payment_expired,
            "ErrUserDisabled" to R.string.gift_card_error_account_disabled
        )
    }
}

class CTXSpendRepository @Inject constructor(
    private val api: CTXSpendApi,
    private val config: CTXSpendConfig,
    private val tokenAuthenticator: TokenAuthenticator
) : DashSpendRepository {
    companion object {
        private val REFRESH_TOKEN_EXPIRATION = TimeUnit.DAYS.toMillis(90)
    }
    private val giftCardMap = hashMapOf<String, GetMerchantResponse>()

    override val userEmail: Flow<String?> = config.observeSecureData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)

    override suspend fun signup(email: String) = login(email)

    override suspend fun login(email: String): Boolean {
        api.login(LoginRequest(email = email))
        config.setSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL, email)
        config.set(CTXSpendConfig.PREFS_DEVICE_UUID, UUID.randomUUID().toString())
        return true
    }

    override suspend fun verifyEmail(code: String): Boolean {
        val email = config.getSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)
        val response = api.verifyEmail(VerifyEmailRequest(email = email!!, code = code))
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

    override suspend fun logout() {
        config.clearAll()
    }

    suspend fun reset() {
        config.clearTokenState()
    }

    suspend fun purchaseGiftCard(
        cryptoCurrency: String,
        fiatCurrency: String,
        fiatAmount: String,
        merchantId: String
    ): GiftCardResponse {
        return api.purchaseGiftCard(
            purchaseGiftCardRequest = PurchaseGiftCardRequest(
                cryptoCurrency = "DASH",
                fiatCurrency = fiatCurrency,
                fiatAmount = fiatAmount,
                merchantId = merchantId
            )
        )
    }

    override suspend fun orderGiftcard(
        cryptoCurrency: String,
        fiatCurrency: String,
        order: GiftCardShoppingCart,
        merchantId: String
    ): List<GiftCardInfo> {
        val fiatAmount = order.first().valueAsString
        val response = purchaseGiftCard(
            merchantId = merchantId,
            fiatAmount = fiatAmount,
            fiatCurrency = fiatCurrency,
            cryptoCurrency = cryptoCurrency
        )

        val status = GiftCardStatus.valueOf(response.status.uppercase())
        // An order that is already over must not reach the payment step
        if (status == GiftCardStatus.REJECTED || status == GiftCardStatus.EXPIRED) {
            throw CTXSpendException("CTX order ${response.id} is ${response.status}", ServiceName.CTXSpend)
        }

        return listOf(
            GiftCardInfo(
                response.id,
                response.merchantName,
                status = status,
                cryptoAmount = response.cryptoAmount,
                cryptoCurrency = response.cryptoCurrency,
                paymentCryptoNetwork = response.paymentCryptoNetwork,
                paymentId = response.paymentId,
                percentDiscount = response.percentDiscount,
                rate = response.rate,
                redeemUrl = response.redeemUrl,
                redeemUrlChallenge = response.redeemUrlChallenge,
                fiatAmount = response.fiatAmount,
                fiatCurrency = response.fiatCurrency,
                // the card ordered: its value is what was asked for
                cardFiatAmount = response.cardFiatAmount?.takeIf { it.isNotBlank() } ?: fiatAmount,
                paymentUrls = response.paymentUrls
            )
        )
    }

    override suspend fun getGiftCard(giftCardId: String): List<GiftCardInfo> {
        val response = getGiftCardByOrderId2(giftCardId)

        return response?.let { card ->
            listOf(
                GiftCardInfo(
                    card.id,
                    merchantName = card.merchantName,
                    status = GiftCardStatus.valueOf(card.status.uppercase()),
                    barcodeUrl = card.barcodeUrl,
                    barcodeFormat = card.barcodeFormat(),
                    barcodeContent = card.barcodeContent,
                    cardNumber = card.cardNumber,
                    cardPin = card.cardPin,
                    cryptoAmount = card.cryptoAmount,
                    cryptoCurrency = card.cryptoCurrency,
                    paymentCryptoNetwork = card.paymentCryptoNetwork,
                    paymentId = card.paymentId,
                    percentDiscount = card.percentDiscount,
                    rate = card.rate,
                    redeemUrl = card.redeemUrl,
                    redeemUrlChallenge = card.redeemUrlChallenge,
                    fiatAmount = card.fiatAmount,
                    fiatCurrency = card.fiatCurrency,
                    cardFiatAmount = card.cardFiatAmount,
                    paymentUrls = card.paymentUrls
                )
            )
        } ?: listOf()

//        return response?.result?.map { card ->
//            GiftCardInfo(
//                card.id,
//                merchantName = card.merchantName,
//                status = GiftCardStatus.valueOf(card.status.uppercase()),
//                barcodeUrl = card.barcodeUrl,
//                cardNumber = card.cardNumber,
//                cardPin = card.cardPin,
//                cryptoAmount = card.cryptoAmount,
//                cryptoCurrency = card.cryptoCurrency,
//                paymentCryptoNetwork = card.paymentCryptoNetwork,
//                paymentId = card.paymentId,
//                percentDiscount = card.percentDiscount,
//                rate = card.rate,
//                redeemUrl = card.redeemUrl,
//                redeemUrlChallenge = card.redeemUrlChallenge,
//                fiatAmount = card.fiatAmount,
//                fiatCurrency = card.fiatCurrency,
//                paymentUrls = card.paymentUrls
//            )
//        } ?: listOf()
    }

    override suspend fun getGiftCardByTxId(giftCardId: String): List<GiftCardInfo> {
        val response = _getGiftCardByTxId(giftCardId)

        return response?.let {
            listOf(
                GiftCardInfo(
                    response.id,
                    merchantName = response.merchantName,
                    status = GiftCardStatus.valueOf(response.status.uppercase()),
                    barcodeUrl = response.barcodeUrl,
                    barcodeFormat = response.barcodeFormat(),
                    barcodeContent = response.barcodeContent,
                    cardNumber = response.cardNumber,
                    cardPin = response.cardPin,
                    cryptoAmount = response.cryptoAmount,
                    cryptoCurrency = response.cryptoCurrency,
                    paymentCryptoNetwork = response.paymentCryptoNetwork,
                    paymentId = response.paymentId,
                    percentDiscount = response.percentDiscount,
                    rate = response.rate,
                    redeemUrl = response.redeemUrl,
                    redeemUrlChallenge = response.redeemUrlChallenge,
                    fiatAmount = response.fiatAmount,
                    fiatCurrency = response.fiatCurrency,
                    cardFiatAmount = response.cardFiatAmount,
                    paymentUrls = response.paymentUrls
                )
            )
        } ?: listOf()
    }

    override suspend fun getMerchant(merchantId: String): UpdatedMerchantDetails? {
        val response = api.getMerchant(merchantId)
        return response?.let {
            giftCardMap[merchantId] = it
            UpdatedMerchantDetails(
                id = response.id,
                savingsPercentage = response.discount,
                denominationsType = response.denominationsType,
                denominations = response.denominations.map { denom -> denom.toDouble() },
                redeemType = response.redeemType,
                enabled = response.enabled
            )
        }
    }

    suspend fun checkToken(): Boolean {
        val refreshTokenTime = config.get(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN_TIME)
        val refreshToken = config.getSecuredData(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN)

        return if (refreshToken.isNullOrBlank()) {
            reset()
            false
        } else if (refreshTokenTime == null) {
            refreshToken()
        } else if ((System.currentTimeMillis() - refreshTokenTime) < REFRESH_TOKEN_EXPIRATION) {
            true
        } else {
            refreshToken()
        }
    }

//    override suspend fun getMerchant(merchantId: String): GetMerchantResponse? =
//        api.getMerchant(merchantId)

    private suspend fun _getGiftCardByTxId(txid: String): GiftCardResponse? {
        return api.getGiftCardByTxId(txid)
    }

    private suspend fun getGiftCardByOrderId2(orderId: String): GiftCardResponse? {
        return api.getGiftCardByOrderId(orderId)
    }

    override suspend fun refreshToken(): Boolean {
        // Delegate to the authenticator so this shares the same process-wide lock and token
        // persistence as the OkHttp retry path, avoiding overlapping refreshes that could
        // clear a token another caller just rotated.
        return tokenAuthenticator.refreshAccessToken() != null
    }

    suspend fun getCTXSpendEmail(): String? {
        return config.getSecuredData(CTXSpendConfig.PREFS_KEY_CTX_PAY_EMAIL)
    }

    override fun getGiftCardDiscount(merchantId: String, denomination: Double): Double {
        return giftCardMap[merchantId]?.discount?.let {
            it.toDouble() / 10000.0
        } ?: 0.0
    }
}

interface CTXSpendRepositoryInt {
    suspend fun purchaseGiftCard(
        cryptoCurrency: String,
        fiatCurrency: String,
        fiatAmount: String,
        merchantId: String
    ): GiftCardResponse?

    suspend fun getGiftCardByTxid(txid: String): GiftCardResponse?
    suspend fun refreshToken(): Boolean
}
