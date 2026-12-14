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

import org.dash.wallet.common.data.ServiceName

/**
 * CardsRelay refusals of `POST /gift-cards` that get their own message. Branches on the body's
 * `code`, never on its `message` or on the HTTP status alone, as the CardsRelay guide asks.
 * Every other refusal keeps the generic "purchase failed" dialog. None of these sign the user out:
 * only 401 is an auth failure.
 */
enum class CardsRelayOrderError {
    /** 403: orders left unpaid paused new orders for 24 hours. Lifts by itself; support can lift it sooner. */
    UNPAID_ORDERS_BLOCK,

    /** The daily spending limit is reached. */
    DAILY_LIMIT,

    /** Orders came too fast (too soon after the last one, or too many in a short window): wait, then retry. */
    TRY_AGAIN_SHORTLY;

    companion object {
        const val CODE_UNPAID_ORDERS_BLOCK = "UNPAID_ORDERS_BLOCK"
        const val CODE_DAILY_LIMIT_REACHED = "DAILY_LIMIT_REACHED"
        const val CODE_RATE_LIMITED = "RATE_LIMITED"

        private val TRY_AGAIN_SHORTLY_CODES = setOf(CODE_RATE_LIMITED)

        fun of(ex: CTXSpendException): CardsRelayOrderError? {
            if (ex.serviceName != ServiceName.CardsRelay) {
                return null
            }
            return when (ex.apiErrorCode) {
                CODE_UNPAID_ORDERS_BLOCK -> UNPAID_ORDERS_BLOCK
                CODE_DAILY_LIMIT_REACHED -> DAILY_LIMIT
                in TRY_AGAIN_SHORTLY_CODES -> TRY_AGAIN_SHORTLY
                else -> null
            }
        }
    }
}
