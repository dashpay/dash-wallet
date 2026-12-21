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
import com.google.gson.JsonSyntaxException
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GetMerchantResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GiftCardResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Parsed with a plain Gson, as the CTX Retrofit service does. */
class GetMerchantResponseDiscountTest {
    private val gson = Gson()

    private fun discount(fields: String): Int = gson.fromJson(
        """{"id": "merchant-1", "denominationsType": "fixed", "denominations": ["25"], $fields}""",
        GetMerchantResponse::class.java
    ).discount

    @Test
    fun readsTheNamesSentToday() {
        assertEquals(380, discount(""""savingsPercentage": 380, "userDiscount": 380"""))
        assertEquals(380, discount(""""savingsPercentage": 380"""))
        assertEquals(380, discount(""""userDiscount": 380"""))
    }

    @Test
    fun readsTheNewNameOnItsOwn() {
        assertEquals(380, discount(""""userDiscountBasisPoints": 380"""))
    }

    @Test
    fun prefersTheNewNameOverTheOldOnes() {
        assertEquals(
            380,
            discount(""""userDiscountBasisPoints": 380, "savingsPercentage": 250, "userDiscount": 400""")
        )
        assertEquals(
            0,
            discount(""""userDiscountBasisPoints": 0, "savingsPercentage": 250, "userDiscount": 400""")
        )
    }

    @Test
    fun fallsBackToTheOldNamesWhenTheNewOneIsNull() {
        assertEquals(400, discount(""""userDiscountBasisPoints": null, "userDiscount": 400"""))
    }

    @Test
    fun hasNoDiscountWhenNoNameIsSent() {
        assertEquals(0, discount(""""redeemType": "barcode""""))
    }

    @Test
    fun refusesAMerchantWhoseNewDiscountIsNotANumber() {
        assertThrows(JsonSyntaxException::class.java) {
            discount(""""userDiscountBasisPoints": "five percent", "userDiscount": 400""")
        }
    }

    @Test
    fun aGiftCardParsesWithOnlyTheNewDiscountNames() {
        val giftCard = gson.fromJson(
            """
            {
                "id": "gift-card-1",
                "status": "fulfilled",
                "paymentId": "payment-1",
                "operatorDiscountBasisPoints": 500,
                "userDiscountBasisPoints": 380
            }
            """.trimIndent(),
            GiftCardResponse::class.java
        )

        assertEquals("fulfilled", giftCard.status)
        assertEquals(null, giftCard.percentDiscount)
    }
}
