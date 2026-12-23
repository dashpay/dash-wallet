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

package org.dash.wallet.features.exploredash

import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsRelayOrderErrorTest {
    private fun cardsRelay(status: Int, body: String?) =
        CTXSpendException("CardsRelay error $status POST /gift-cards", ServiceName.CardsRelay, status, body)

    @Test
    fun unpaidOrdersBlockIsRecognised() {
        val ex = cardsRelay(403, """{"code":"UNPAID_ORDERS_BLOCK","message":"Too many unpaid orders"}""")
        assertEquals("UNPAID_ORDERS_BLOCK", ex.apiErrorCode)
        assertEquals(CardsRelayOrderError.UNPAID_ORDERS_BLOCK, CardsRelayOrderError.of(ex, isSignedIn = true))
    }

    @Test
    fun dailyLimitIsRecognised() {
        val ex = cardsRelay(422, """{"code":"DAILY_LIMIT_REACHED","message":"Daily limit"}""")
        assertEquals(CardsRelayOrderError.DAILY_LIMIT, CardsRelayOrderError.of(ex, isSignedIn = true))
    }

    @Test
    fun rateLimitedMeansTryAgainShortly() {
        val ex = cardsRelay(429, """{"code":"RATE_LIMITED","message":"Slow down","retryAfter":30}""")
        assertEquals(CardsRelayOrderError.TRY_AGAIN_SHORTLY, CardsRelayOrderError.of(ex, isSignedIn = true))
    }

    @Test
    fun otherCodesKeepTheGenericDialog() {
        // ORDER_REFUSED is deliberately unspecific: no dedicated message, no automatic retry
        val refused = cardsRelay(403, """{"code":"ORDER_REFUSED","message":"x"}""")
        assertNull(CardsRelayOrderError.of(refused, isSignedIn = true))
        val outOfStock = cardsRelay(422, """{"code":"OUT_OF_STOCK","message":"x"}""")
        assertNull(CardsRelayOrderError.of(outOfStock, isSignedIn = true))
    }

    @Test
    fun branchesOnTheCodeNotTheStatusOrMessage() {
        // a 403 without the code is not the unpaid-orders block, whatever the message says
        assertNull(CardsRelayOrderError.of(cardsRelay(403, """{"message":"UNPAID_ORDERS_BLOCK"}"""), isSignedIn = true))
        assertNull(CardsRelayOrderError.of(cardsRelay(403, "Forbidden"), isSignedIn = true))
        assertNull(CardsRelayOrderError.of(cardsRelay(403, null), isSignedIn = true))
        assertNull(CardsRelayOrderError.of(cardsRelay(403, """{"code":403}"""), isSignedIn = true))
    }

    @Test
    fun otherProvidersAreNotMapped() {
        val ctx = CTXSpendException(
            "CTX error",
            ServiceName.CTXSpend,
            403,
            """{"code":"UNPAID_ORDERS_BLOCK"}"""
        )
        assertNull(CardsRelayOrderError.of(ctx, isSignedIn = true))
    }

    @Test
    fun theProviderTextComesFromTheTypedError() {
        val ex = cardsRelay(422, """{"code":"OUT_OF_STOCK","message":"No cards left"}""")
        assertEquals("No cards left", ex.errorKeyText)
        assertNull(cardsRelay(422, """{"code":"OUT_OF_STOCK","message":" "}""").errorKeyText)
        assertNull(cardsRelay(500, "Internal Server Error").errorKeyText)
        assertNull(cardsRelay(500, null).errorKeyText)
    }

    @Test
    fun otherProvidersErrorShapesAreNotReadFromACardsRelayBody() {
        val body = """{"error":"ErrAmountAboveMaximum","fields":{"fiatAmount":["above threshold"]}}"""
        val ex = cardsRelay(400, body)
        assertNull(ex.errorKey)
        assertNull(ex.errorKeyMessage)
        assertFalse(ex.isLimitError)

        val ctx = CTXSpendException("CTX error", ServiceName.CTXSpend, 400, body)
        assertEquals("ErrAmountAboveMaximum", ctx.errorKey)
        assertTrue(ctx.isLimitError)
    }
}
