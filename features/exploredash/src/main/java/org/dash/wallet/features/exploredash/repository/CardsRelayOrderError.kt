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

/**
 * CardsRelay refusals of `POST /gift-cards` that get their own message, read from the parsed
 * [CardsRelayApiError]. Branches on the body's `code` (or 401 / 503), never on its `message`, as the
 * CardsRelay guide asks. Every other refusal keeps the generic "purchase failed" dialog. Nothing here
 * signs the user out: only `TokenAuthenticator` does, when CardsRelay rejects the refresh token.
 */
enum class CardsRelayOrderError {
    /** 403: orders left unpaid paused new orders for 24 hours. Lifts by itself; support can lift it sooner. */
    UNPAID_ORDERS_BLOCK,

    /** The daily spending limit is reached. */
    DAILY_LIMIT,

    /** Orders came too fast (too soon after the last one, or too many in a short window): wait, then retry. */
    TRY_AGAIN_SHORTLY,

    /** REQUEST_IN_PROGRESS still, after the repository's own retries: nothing was paid; try again later. */
    REQUEST_IN_PROGRESS,

    /** ORDER_REFUSED: CardsRelay gives no reason. Support can ask CardsRelay to lift a block. */
    ORDER_REFUSED,

    /** OUT_OF_STOCK: the amount sold out. Another amount or provider can still be chosen. */
    OUT_OF_STOCK,

    /** MERCHANT_DISABLED: CardsRelay doesn't sell this card now. Another provider can still be chosen. */
    MERCHANT_DISABLED,

    /**
     * A wallet bug the user can't fix: VALIDATION_ERROR naming `refundAddress` (missing, wrong network or bad
     * checksum), or IDEMPOTENCY_CONFLICT (one key sent with another order). A general error, logged.
     */
    WALLET_ERROR,

    /** 401 AUTH_INVALID, and the token refresh dropped the session: sign in again. */
    SIGN_IN_AGAIN,

    /**
     * 503 (checkout paused, a CardsRelay service down), or a 401 whose refresh could not reach a verdict
     * (no connection, rate limited, repeated 503): retry later. The user stays signed in.
     */
    TEMPORARILY_UNAVAILABLE;

    companion object {
        const val CODE_UNPAID_ORDERS_BLOCK = "UNPAID_ORDERS_BLOCK"
        const val CODE_DAILY_LIMIT_REACHED = "DAILY_LIMIT_REACHED"
        const val CODE_RATE_LIMITED = CardsRelayApiError.RATE_LIMITED
        const val CODE_REQUEST_IN_PROGRESS = CardsRelayRepository.REQUEST_IN_PROGRESS
        const val CODE_ORDER_REFUSED = "ORDER_REFUSED"
        const val CODE_OUT_OF_STOCK = "OUT_OF_STOCK"
        const val CODE_MERCHANT_DISABLED = "MERCHANT_DISABLED"
        const val CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT"
        const val FIELD_REFUND_ADDRESS = "refundAddress"

        private val TRY_AGAIN_SHORTLY_CODES = setOf(CODE_RATE_LIMITED)

        /**
         * @param isSignedIn whether CardsRelay tokens are still stored, read after the request failed. A 401
         *   reaches the screen when the access token was refused and its refresh did not succeed; the refresh
         *   clears the tokens only when CardsRelay rejected the refresh token, so tokens still stored mean the
         *   refresh failed for a reason that passes.
         */
        fun of(ex: CTXSpendException, isSignedIn: Boolean): CardsRelayOrderError? {
            val error = CardsRelayApiError.of(ex) ?: return null
            return when {
                error.isAuthInvalid -> if (isSignedIn) TEMPORARILY_UNAVAILABLE else SIGN_IN_AGAIN
                error.code == CODE_UNPAID_ORDERS_BLOCK -> UNPAID_ORDERS_BLOCK
                error.code == CODE_DAILY_LIMIT_REACHED -> DAILY_LIMIT
                error.code in TRY_AGAIN_SHORTLY_CODES -> TRY_AGAIN_SHORTLY
                error.code == CODE_REQUEST_IN_PROGRESS -> REQUEST_IN_PROGRESS
                error.code == CODE_ORDER_REFUSED -> ORDER_REFUSED
                error.code == CODE_OUT_OF_STOCK -> OUT_OF_STOCK
                error.code == CODE_MERCHANT_DISABLED -> MERCHANT_DISABLED
                error.code == CODE_IDEMPOTENCY_CONFLICT -> WALLET_ERROR
                error.code == CardsRelayApiError.VALIDATION_ERROR &&
                    FIELD_REFUND_ADDRESS in error.fields -> WALLET_ERROR
                error.isTemporary -> TEMPORARILY_UNAVAILABLE
                else -> null
            }
        }
    }
}
