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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.Brand
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.ExchangeRateResult
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.GiftcardResponse
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.OrderResponse
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.OrderStatusResponse
import org.dash.wallet.features.exploredash.network.service.piggycards.PiggyCardsApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.PiggyCardsRepository
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.purchaseFailureText
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * PiggyCards explains an order that cannot be paid in `payMessage`, as plain text, next to an empty or
 * unsupported payment URL. The buyer is told that reason, not the general failure.
 */
@RunWith(RobolectricTestRunner::class)
class PiggyCardsPaymentReasonTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val api = mockk<PiggyCardsApi>(relaxed = true)
    private val repository = PiggyCardsRepository(
        api,
        mockk(relaxed = true) { every { observeSecureData(any()) } returns flowOf("user@example.com") }
    )

    private suspend fun failedOrder(payTo: String, payMessage: String): CTXSpendException {
        coEvery { api.getBrands(any()) } returns listOf(Brand("45", "Acme"))
        coEvery { api.getGiftCards(any(), any()) } returns Gson().fromJson(
            """{"code": 200, "message": "", "data": [{"id": 1, "name": "Acme (instant delivery)",
                "description": "", "image": "", "price_type": "fixed", "currency": "USD",
                "discount_percentage": 5.0, "min_denomination": 10.0, "max_denomination": 10.0,
                "denomination": "10", "fee": 0, "quantity": 3, "brand_id": 45}]}""",
            GiftcardResponse::class.java
        )
        coEvery { api.createOrder(any()) } returns OrderResponse("order-1", payTo, payMessage)
        coEvery { api.getExchangeRate(any()) } returns ExchangeRateResult("USD", 30.0, "")
        coEvery { api.getOrderStatus(any()) } returns Gson().fromJson(
            """{"code": 200, "message": "", "data": {"orderId": "order-1", "payTo": "", "delivery_time": "",
                "status": "Payment pending", "cards": [{"name": "Acme", "cardStatus": ""}]}}""",
            OrderStatusResponse::class.java
        )
        repository.getMerchant("45")
        val failure = runCatching {
            repository.orderGiftcard("DASH", "USD", GiftCardShoppingCart(10.0, 1), "45")
        }.exceptionOrNull()
        return failure as? CTXSpendException ?: throw AssertionError("not a provider error", failure)
    }

    @Test
    fun aMissingOrUnsupportedPaymentUrl_showsTheProvidersReason() = runTest {
        for (payTo in listOf("", "https://piggy.cards/pay")) {
            val ex = failedOrder(payTo, "Payments are paused for this card")
            assertEquals("payTo '$payTo'", "Payments are paused for this card", purchaseFailureText(context, ex))
        }
    }

    @Test
    fun aBlankReason_isTheGeneralMessage() = runTest {
        val ex = failedOrder("", " ")
        assertEquals(context.getString(R.string.gift_card_error), purchaseFailureText(context, ex))
    }
}
