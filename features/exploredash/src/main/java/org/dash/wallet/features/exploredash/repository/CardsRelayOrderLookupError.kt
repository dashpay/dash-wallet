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
     * 503, or a 401 that the token refresh did not cure: keep polling. A 503 is CardsRelay's side. After a
     * 401 the refresh has either kept the session (it failed for a reason that passes) or cleared the tokens,
     * and the next poll's sign-in check stops polling and asks the user to sign in in that case.
     */
    TEMPORARY,

    /**
     * NOT_FOUND: CardsRelay accepted the access token (a refused one is a 401) but shows an order only to
     * the email that placed it, so the user is most likely signed in with another email.
     */
    OTHER_ACCOUNT;

    companion object {
        fun of(ex: Throwable): CardsRelayOrderLookupError? {
            val error = (ex as? CTXSpendException)?.let { CardsRelayApiError.of(it) } ?: return null
            return when {
                error.isAuthInvalid || error.isTemporary -> TEMPORARY
                error.code == CardsRelayApiError.NOT_FOUND -> OTHER_ACCOUNT
                else -> null
            }
        }
    }
}
