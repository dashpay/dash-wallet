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

package org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model

import com.google.gson.annotations.SerializedName

data class CardsRelayOrderItem(
    @SerializedName("denomination") val denomination: String,
    @SerializedName("quantity") val quantity: Int
)

/**
 * POST /gift-cards. A fixed card is ordered with [items]; a range card with [fiatAmount] alone
 * (one card of that amount). [refundAddress] is required and cannot be changed later.
 */
data class CardsRelayOrderRequest(
    @SerializedName("merchantId") val merchantId: String,
    @SerializedName("fiatCurrency") val fiatCurrency: String,
    @SerializedName("cryptoCurrency") val cryptoCurrency: String,
    @SerializedName("refundAddress") val refundAddress: String,
    @SerializedName("items") val items: List<CardsRelayOrderItem>? = null,
    @SerializedName("fiatAmount") val fiatAmount: String? = null
)

data class CardsRelayCard(
    @SerializedName("redeemType") val redeemType: String? = null,
    @SerializedName("number") val number: String? = null,
    @SerializedName("pin") val pin: String? = null,
    /** A sample picture on mock cards only; it encodes nothing and is never shown. */
    @SerializedName("barcodeUrl") val barcodeUrl: String? = null,
    /** What the card's barcode encodes; can be present whatever the redeemType. */
    @SerializedName("barcodeValue") val barcodeValue: String? = null,
    /** code128, code128a, itf, code39, pdf417, ean13, upca or qr. */
    @SerializedName("barcodeFormat") val barcodeFormat: String? = null,
    @SerializedName("redeemUrl") val redeemUrl: String? = null,
    @SerializedName("redeemUrlChallenge") val redeemUrlChallenge: String? = null
) {
    /** Says which fields are present, never their values: a card's number, pin and links redeem it. */
    override fun toString(): String =
        "CardsRelayCard(redeemType=$redeemType, number=${number.redacted()}, pin=${pin.redacted()}, " +
            "barcodeValue=${barcodeValue.redacted()}, barcodeFormat=$barcodeFormat, " +
            "redeemUrl=${redeemUrl.redacted()}, redeemUrlChallenge=${redeemUrlChallenge.redacted()})"
}

private fun String?.redacted(): String? = this?.let { "[REDACTED]" }

/**
 * Set on a multi-card order that ended fulfilled with only some of its cards issued: [cardsRefunded]
 * cards are refunded. [status] (REFUND_PENDING or REFUNDED) says whether the refund was sent.
 */
data class CardsRelayPartialRefund(
    @SerializedName("cardsRefunded") val cardsRefunded: Int? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName("txId") val txId: String? = null,
    @SerializedName("cryptoAmount") val cryptoAmount: String? = null,
    @SerializedName("address") val address: String? = null,
    @SerializedName("sentAt") val sentAt: String? = null
)

data class CardsRelayRefund(
    @SerializedName("txId") val txId: String? = null,
    @SerializedName("cryptoAmount") val cryptoAmount: String? = null,
    @SerializedName("address") val address: String? = null,
    @SerializedName("sentAt") val sentAt: String? = null
)

/**
 * The body of POST /gift-cards, GET /gift-cards/{id} and GET /gift-cards?txid=. Every field is
 * nullable because Gson fills them without Kotlin's null checks; `CardsRelayRepository` refuses a
 * body without [id] and reads a missing [status] as an unknown one (paid).
 */
data class CardsRelayOrderResponse(
    @SerializedName("id") val id: String? = null,
    /** unpaid, paid, fulfilled or rejected; an unknown status is to be read as paid. */
    @SerializedName("status") val status: String? = null,
    /** Set when rejected: QUOTE_EXPIRED, UNDERPAID, CANCELLED, REFUND_PENDING or REFUNDED. */
    @SerializedName("reason") val reason: String? = null,
    @SerializedName("paymentCryptoAmount") val paymentCryptoAmount: String? = null,
    @SerializedName("paymentCryptoCurrency") val paymentCryptoCurrency: String? = null,
    @SerializedName("paymentFiatAmount") val paymentFiatAmount: String? = null,
    @SerializedName("paymentFiatCurrency") val paymentFiatCurrency: String? = null,
    @SerializedName("rate") val rate: String? = null,
    @SerializedName("percentDiscount") val percentDiscount: String? = null,
    /** The order's saving in signed basis points; exact, where [percentDiscount] is rounded. */
    @SerializedName("savings") val savings: Int? = null,
    @SerializedName("paymentUrls") val paymentUrls: Map<String, String>? = null,
    @SerializedName("expiresAt") val expiresAt: String? = null,
    @SerializedName("refundAddress") val refundAddress: String? = null,
    @SerializedName("cards") val cards: List<CardsRelayCard>? = null,
    @SerializedName("refund") val refund: CardsRelayRefund? = null,
    @SerializedName("partialRefund") val partialRefund: CardsRelayPartialRefund? = null
) {
    /** Leaves out the cards, payment link and addresses; enough to tell orders apart in a log. */
    override fun toString(): String =
        "CardsRelayOrderResponse(id=$id, status=$status, reason=$reason, cards=${cards?.size}, " +
            "refund=${refund != null}, partialRefund=${partialRefund?.status})"
}

data class CardsRelaySavingsBand(
    @SerializedName("min") val min: String? = null,
    @SerializedName("max") val max: String? = null,
    @SerializedName("bps") val bps: Int? = null
)

/**
 * GET /merchants/{id}: live detail for one catalogue entry ({productId}-fixed or -range). Nullable
 * throughout for the same reason as [CardsRelayOrderResponse], list items and map values included (Gson
 * fills a JSON null into them); a missing [enabled] reads as disabled.
 */
data class CardsRelayMerchantResponse(
    @SerializedName("id") val id: String? = null,
    @SerializedName("enabled") val enabled: Boolean = false,
    /** fixed or range; a range has [denominations] = [min, max]. */
    @SerializedName("denominationsType") val denominationsType: String? = null,
    @SerializedName("denominations") val denominations: List<String?>? = null,
    /** Lowest saving across the card, signed basis points net of fees. */
    @SerializedName("savingsPercentage") val savingsPercentage: Int? = null,
    @SerializedName("savingsByDenomination") val savingsByDenomination: Map<String, Int?>? = null,
    @SerializedName("savingsByRange") val savingsByRange: List<CardsRelaySavingsBand?>? = null,
    @SerializedName("redeemType") val redeemType: String? = null,
    /** Fixed cards only: how many of each denomination one order may buy (0 = sold out). */
    @SerializedName("stock") val stock: Map<String, Int?>? = null
)
