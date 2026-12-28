/*
 * Copyright (c) 2026. Dash Core Group.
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

import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GiftCardResponse
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardOrderItem
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** A new CTX order is handed to the payment step only while it can still be paid. */
class CTXSpendRepositoryOrderTest {
    private val api = mockk<CTXSpendApi>()
    private val repository = CTXSpendRepository(api, mockk(relaxed = true), mockk(relaxed = true))

    private fun answerWith(status: String, amounts: String = "") {
        coEvery { api.purchaseGiftCard(any()) } returns Gson().fromJson(
            """{"id": "order-1", "status": "$status", $amounts "paymentUrls": {"DASH.DASH": "dash:yPay?amount=0.1"}}""",
            GiftCardResponse::class.java
        )
    }

    private suspend fun order() = repository.orderGiftcard("DASH", "USD", CART, "merchant-1")

    @Test
    fun anUnpaidOrder_isReturnedForPayment() = runBlocking {
        answerWith("unpaid")

        val order = order().single()

        assertEquals(GiftCardStatus.UNPAID, order.status)
        assertEquals("dash:yPay?amount=0.1", order.paymentUrls?.get("DASH.DASH"))
    }

    @Test
    fun theCardsValue_isKeptApartFromWhatIsPaid() = runBlocking {
        answerWith("unpaid", """"paymentFiatAmount": "4.75", "cardFiatAmount": "5.00",""")
        val order = order().single()
        assertEquals("4.75", order.fiatAmount)
        assertEquals(5.0, order.cardValue, 0.0)

        // without it, the value is the one ordered
        answerWith("unpaid", """"paymentFiatAmount": "4.75",""")
        assertEquals(5.0, order().single().cardValue, 0.0)
    }

    @Test
    fun aLookedUpCard_hasItsValue_orNone() = runBlocking {
        val answer = { amounts: String ->
            Gson().fromJson("""{"id": "order-1", "status": "fulfilled", $amounts}""", GiftCardResponse::class.java)
        }
        coEvery { api.getGiftCardByTxId("tx") } returns
            answer(""""paymentFiatAmount": "4.75", "cardFiatAmount": "5.00"""")
        coEvery { api.getGiftCardByOrderId("order-1") } returns answer(""""paymentFiatAmount": "4.75"""")

        assertEquals(5.0, repository.getGiftCardByTxId("tx").single().cardValue, 0.0)
        assertEquals(0.0, repository.getGiftCard("order-1").single().cardValue, 0.0)
    }

    @Test
    fun anOrderThatIsAlreadyOver_isRefused_evenWithAPaymentUrl() {
        listOf("expired", "rejected").forEach { status ->
            answerWith(status)

            assertThrows(status, CTXSpendException::class.java) { runBlocking { order() } }
        }
    }

    private companion object {
        val CART = GiftCardShoppingCart(listOf(GiftCardOrderItem(5.0)))
    }
}
