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

package org.dash.wallet.features.exploredash.utils

import java.net.URLEncoder

/**
 * CardsRelay client API v1. Mainnet uses the production server ([BASE_URL]); testnet and devnets
 * use staging ([DEV_BASE_URL]), which takes testnet DASH. `CardsRelayRemoteDataSource` picks one
 * by network, as `RemoteDataSource` does for CTX.
 */
object CardsRelayConstants {
    const val BASE_URL = "https://api.cardsrelay.com/"
    const val DEV_BASE_URL = "https://api-staging1.cardsrelay.com/"

    /** Same header and value as CTX ([CTXSpendConstants.CLIENT_ID]); matched exactly by the server. */
    const val CLIENT_ID = "dcg_android"

    const val TERMS_URL = "https://cardsrelay.com/terms"
    const val REPORT_EMAIL = "dash@support.cardsrelay.com"

    /** Where a buyer checks an order and asks for help with it; it asks for the account's email. */
    private const val ORDER_HELP_URL = "https://cardsrelay.com/order-help"

    /**
     * One card per order at launch (MO-1186). The API takes up to 3 units of one denomination, but
     * CardsRelay has not settled how to refund only some of the cards in an order: raise this once it has.
     */
    const val MAX_QUANTITY = 1

    const val MODE_FIXED = "fixed"
    const val MODE_RANGE = "range"

    /** Rejection reasons that mean the payment is being, or has been, returned. */
    const val REASON_REFUND_PENDING = "REFUND_PENDING"
    const val REASON_REFUNDED = "REFUNDED"

    /** A payment that reached an order after its window closed, or after CardsRelay cancelled it. */
    const val REASON_QUOTE_EXPIRED = "QUOTE_EXPIRED"
    const val REASON_CANCELLED = "CANCELLED"

    /** A payment worth less than the order: CardsRelay accepts it (the order moves to paid) or refunds it. */
    const val REASON_UNDERPAID = "UNDERPAID"

    /** Rejected orders whose state still moves on (to paid or to REFUNDED): keep polling them. */
    val REFUND_TO_COME = setOf(REASON_REFUND_PENDING, REASON_QUOTE_EXPIRED, REASON_CANCELLED, REASON_UNDERPAID)

    fun orderHelpUrl(orderId: String): String = "$ORDER_HELP_URL?orderId=${URLEncoder.encode(orderId, "UTF-8")}"
}
