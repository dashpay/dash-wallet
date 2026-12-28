package org.dash.wallet.features.exploredash.data.dashspend.model

import com.google.zxing.BarcodeFormat
import org.dash.wallet.common.data.TxId

enum class GiftCardStatus {
    UNPAID,
    PAID,
    FULFILLED,
    REJECTED,

    // CTX closed the order because its payment window ran out
    EXPIRED
}

data class GiftCardInfo(
    val id: String,
    val merchantName: String? = "",
    val status: GiftCardStatus = GiftCardStatus.UNPAID, // unpaid, paid, fulfilled, rejected, expired
    val barcodeUrl: String? = "",
    val barcodeFormat: BarcodeFormat? = null,
    val barcodeContent: String? = "",
    val cardNumber: String? = "",
    val cardPin: String? = "",

    val cryptoAmount: String? = "",
    val cryptoCurrency: String? = "",
    val paymentCryptoNetwork: String? = "",
    val paymentId: String? = "",
    val percentDiscount: String? = "",
    val rate: String? = "",
    val redeemUrl: String? = "",
    val redeemUrlChallenge: String? = "",
    val fiatAmount: String? = "",
    val fiatCurrency: String? = "",
    /** The card's own value, where the service gives it apart from [fiatAmount], which can be what was paid. */
    val cardFiatAmount: String? = null,
    val paymentUrls: Map<String, String>? = buildMap { },
    /** Why a rejected order was rejected, where the service says (CardsRelay: REFUND_PENDING, REFUNDED, ...). */
    val rejectionReason: String? = null,
    /** The refund transaction, once the service has sent one. */
    val refundTxId: String? = null,
    /** The DASH refunded (after the network fee), when the service gives it. */
    val refundCryptoAmount: String? = null,
    /** Cards of a multi-card order that could not be issued and are refunded, if any. */
    val partialRefundCards: Int? = null,
    /** REFUND_PENDING or REFUNDED for [partialRefundCards]. */
    val partialRefundStatus: String? = null,
    /** The transaction that refunds [partialRefundCards], once the service has sent it. */
    val partialRefundTxId: String? = null
) {
    /** [cardFiatAmount] as a number, 0 when it isn't known. */
    val cardValue: Double get() = cardFiatAmount?.toDoubleOrNull() ?: 0.0

    override fun toString(): String {
        return "GiftCardInfo(id='$id', merchantName='$merchantName', status=$status, " +
            "cryptoAmount='$cryptoAmount', cryptoCurrency='$cryptoCurrency', " +
            "paymentCryptoNetwork='$paymentCryptoNetwork', paymentId='$paymentId', " +
            "percentDiscount='$percentDiscount', rate='$rate', " +
            "fiatAmount='$fiatAmount', fiatCurrency='$fiatCurrency', cardFiatAmount='$cardFiatAmount', " +
            "paymentUrls=$paymentUrls, barcodeUrl=${if (barcodeUrl != null) "[REDACTED]" else null}, " +
            "cardNumber=${if (cardNumber != null) "[REDACTED]" else null}, " +
            "cardPin=${if (cardPin != null) "[REDACTED]" else null}, " +
            "redeemUrl=${if (redeemUrl != null) "[REDACTED]" else null}, " +
            "redeemUrlChallenge=${if (redeemUrlChallenge != null) "[REDACTED]" else null})"
    }
}

/** The refund transaction the service names, of the whole order or some of its cards; null without a usable id. */
fun GiftCardInfo.namedRefund(): TxId? = listOfNotNull(refundTxId, partialRefundTxId)
    .map { it.trim() }
    .firstOrNull { TX_ID.matches(it) }
    ?.let { TxId.wrap(it.lowercase()) }

private val TX_ID = Regex("[0-9a-fA-F]{64}")
