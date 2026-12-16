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
 * What a failed CardsRelay order lookup (`GET /gift-cards/{id}` or `?txid=`) means for the gift card
 * screen, read from the parsed [CardsRelayApiError]. Null: any other failure, handled as before.
 */
enum class CardsRelayOrderLookupError {
    /**
     * 503, or a 401 whose refresh could not reach a verdict (tokens still stored): CardsRelay's side or the
     * connection. Keep polling and keep the user signed in.
     */
    TEMPORARY,

    /** 401 and the refresh dropped the session: the user has to sign in again to see the order. */
    SIGN_IN_AGAIN,

    /**
     * NOT_FOUND while signed in: CardsRelay shows an order only to the email that placed it, so the user is
     * most likely signed in with another email.
     */
    OTHER_ACCOUNT;

    companion object {
        /**
         * @param isSignedIn whether CardsRelay tokens are still stored, read after the lookup failed (see
         *   [CardsRelayOrderError.of]).
         */
        fun of(ex: Throwable, isSignedIn: Boolean): CardsRelayOrderLookupError? {
            val error = (ex as? CTXSpendException)?.let { CardsRelayApiError.of(it) } ?: return null
            return when {
                error.isAuthInvalid -> if (isSignedIn) TEMPORARY else SIGN_IN_AGAIN
                error.isTemporary -> TEMPORARY
                error.code == CardsRelayApiError.NOT_FOUND -> if (isSignedIn) OTHER_ACCOUNT else SIGN_IN_AGAIN
                else -> null
            }
        }
    }
}
