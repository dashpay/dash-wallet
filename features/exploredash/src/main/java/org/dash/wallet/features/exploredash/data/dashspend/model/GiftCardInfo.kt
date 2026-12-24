package org.dash.wallet.features.exploredash.data.dashspend.model

import com.google.zxing.BarcodeFormat
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCardRefund
import java.math.BigDecimal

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
    val paymentUrls: Map<String, String>? = buildMap { },
    /** Why a rejected order was rejected, where the service says (CardsRelay: REFUND_PENDING, REFUNDED, ...). */
    val rejectionReason: String? = null,
    /** The address of this wallet a refund of the order goes to, where the service takes one. */
    val refundAddress: String? = null,
    /** The refund transaction, once the service has sent one. */
    val refundTxId: String? = null,
    /** The DASH refunded (after the network fee), when the service gives it. */
    val refundCryptoAmount: String? = null,
    /** Cards of a multi-card order that could not be issued and are refunded, if any. */
    val partialRefundCards: Int? = null,
    /** REFUND_PENDING or REFUNDED for [partialRefundCards]. */
    val partialRefundStatus: String? = null
) {
    override fun toString(): String {
        return "GiftCardInfo(id='$id', merchantName='$merchantName', status=$status, " +
            "cryptoAmount='$cryptoAmount', cryptoCurrency='$cryptoCurrency', " +
            "paymentCryptoNetwork='$paymentCryptoNetwork', paymentId='$paymentId', " +
            "percentDiscount='$percentDiscount', rate='$rate', " +
            "fiatAmount='$fiatAmount', fiatCurrency='$fiatCurrency', " +
            "paymentUrls=$paymentUrls, barcodeUrl=${if (barcodeUrl != null) "[REDACTED]" else null}, " +
            "cardNumber=${if (cardNumber != null) "[REDACTED]" else null}, " +
            "cardPin=${if (cardPin != null) "[REDACTED]" else null}, " +
            "redeemUrl=${if (redeemUrl != null) "[REDACTED]" else null}, " +
            "redeemUrlChallenge=${if (redeemUrlChallenge != null) "[REDACTED]" else null})"
    }
}

/** Where the order paid by [paymentTxId] is refunded, or null when the service gave no address or DASH amount. */
fun GiftCardInfo.toRefund(paymentTxId: String): GiftCardRefund? {
    val address = refundAddress?.takeIf { it.isNotBlank() } ?: return null
    val duffs = try {
        BigDecimal(cryptoAmount?.trim().orEmpty()).movePointRight(DASH_DECIMALS).longValueExact()
    } catch (e: ArithmeticException) {
        return null
    } catch (e: NumberFormatException) {
        return null
    }
    return if (duffs > 0) GiftCardRefund(TxId.wrap(paymentTxId), address, duffs) else null
}

/** The refund transaction the service names, or null when it names none or not a transaction id. */
fun GiftCardInfo.namedRefund(): TxId? =
    refundTxId?.trim()?.takeIf { TX_ID.matches(it) }?.let { TxId.wrap(it.lowercase()) }

private const val DASH_DECIMALS = 8
private val TX_ID = Regex("[0-9a-fA-F]{64}")
