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
                error.isTemporary -> TEMPORARILY_UNAVAILABLE
                else -> null
            }
        }
    }
}
