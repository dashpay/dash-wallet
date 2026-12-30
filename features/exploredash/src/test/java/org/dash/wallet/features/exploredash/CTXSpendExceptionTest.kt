/*
 * Copyright (c) 2025. Dash Core Group.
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

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.money.TxIds
import org.dash.wallet.common.util.ResourceString
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.network.interceptor.ErrorHandlingInterceptor
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CTXSpendExceptionTest {
    @Test
    fun limitErrorTest() {
        val errorBody = """
            {
              "fields": {
                "fiatAmount": [
                  "above threshold"
                ],
                "message": "Bad request"
              }
            }
        """
        val exception = CTXSpendException("response error", ServiceName.CTXSpend, 400, errorBody)
        assertEquals(400, exception.errorCode)
        assertTrue(exception.isLimitError)
    }

    @Test
    fun serverErrorTest() {
        val errorBody = "code=500, message=Internal Server Error"
        val exception = CTXSpendException("response error", ServiceName.CTXSpend, 500, errorBody)
        assertEquals(500, exception.errorCode)
        assertFalse(exception.isLimitError)
        assertFalse(exception.isNetworkError)
    }

    @Test
    fun noInventoryTest() {
        val errorBody = "{\"code\":500,\"message\":\"Gift card 2626 is out of stock\"}"
        val exception = CTXSpendException("response error", ServiceName.PiggyCards, 500, errorBody)
        assertEquals(500, exception.errorCode)
        assertEquals(ServiceName.PiggyCards, exception.serviceName)
        assertTrue(exception.isOutOfStock)
        assertFalse(exception.isLimitError)
        assertFalse(exception.isNetworkError)
    }

    @Test
    fun readsTheKeyOfAKeyedError() {
        val errorBody = """{"error": "ErrMerchantDisabled", "message": "merchant disabled"}"""
        val exception = CTXSpendException("response error", ServiceName.CTXSpend, 400, errorBody)
        assertEquals("ErrMerchantDisabled", exception.errorKey)
        assertFalse(exception.isLimitError)
        assertFalse(exception.isOutOfStock)
    }

    @Test
    fun hasNoKeyWithoutAKeyedBody() {
        assertEquals(null, CTXSpendException("other type of error").errorKey)
        assertEquals(null, CTXSpendException("response error", ServiceName.CTXSpend, 500, "not json").errorKey)
        assertEquals(
            null,
            CTXSpendException("response error", ServiceName.CTXSpend, 400, """{"error": {"code": 7}}""").errorKey
        )
    }

    @Test
    fun aKeyedAmountErrorIsALimitError() {
        listOf(
            "ErrAmountAboveMaximum" to "requested amount is above the maximum threshold",
            "ErrAmountBelowMinimum" to "requested amount is below the minimum threshold"
        ).forEach { (key, message) ->
            val errorBody = """{"error": "$key", "message": "$message"}"""
            val exception = CTXSpendException("response error", ServiceName.CTXSpend, 400, errorBody)
            assertTrue(key, exception.isLimitError)
            assertFalse(key, exception.isOutOfStock)
        }
    }

    @Test
    fun aKeyedAmountErrorIsNotALimitErrorUnderAnotherStatus() {
        val errorBody = """{"error": "ErrAmountAboveMaximum", "message": "above the maximum threshold"}"""
        assertFalse(CTXSpendException("response error", ServiceName.CTXSpend, 500, errorBody).isLimitError)
    }

    @Test
    fun aKeyedStockErrorIsOutOfStock() {
        val errorBody = """{"error": "ErrNoAvailableStock", "message": "no available stock"}"""
        val exception = CTXSpendException("response error", ServiceName.CTXSpend, 400, errorBody)
        assertTrue(exception.isOutOfStock)
        assertFalse(exception.isLimitError)
    }

    @Test
    fun unknownErrorTest() {
        val exception = CTXSpendException("other type of error")
        assertEquals(null, exception.errorCode)
        assertFalse(exception.isLimitError)
    }

    @Test
    fun malformedJsonErrorTest() {
        val malformedErrorBody = "{ this is not valid json }"
        val exception = CTXSpendException("response error", ServiceName.CTXSpend, 400, malformedErrorBody)
        assertEquals(400, exception.errorCode)
        // Verify that parsing errors don't cause the app to consider this a limit error
        assertFalse(exception.isLimitError)
    }

    @Test
    fun resourceStringTest() {
        val exception = CTXSpendException(
            ResourceString(
                R.string.gift_card_rejected,
                listOf("giftcard-1", "00000-0000000-00001", TxIds.toBase58(TxIds.ZERO_HASH_HEX))
            ),
            GiftCardInfo(
                "giftcard-1",
                "netflix",
                GiftCardStatus.REJECTED
            )
        )
        assertEquals(null, exception.errorCode)
        assertFalse(exception.isLimitError)
    }

    private fun keyed(key: String, text: String, code: Int = 400) = CTXSpendException(
        "response error",
        ServiceName.CTXSpend,
        code,
        """{"error": "$key", "message": "$text"}"""
    )

    @Test
    fun keyedError_withOwnString_hasMessageAndKeepsCtxText() {
        val expected = mapOf(
            "ErrAmountDenominationInvalid" to R.string.gift_card_error_denomination,
            "ErrAmountFractional" to R.string.gift_card_error_fractional_amount,
            "ErrPurchaseLimitExceeded" to R.string.gift_card_error_purchase_limit,
            "ErrDiscountsExpired" to R.string.gift_card_error_discount_changed,
            "ErrProviderDiscountNotFound" to R.string.gift_card_error_discount_changed,
            "ErrDiscountsUnavailable" to R.string.gift_card_error_discount_unavailable,
            "ErrNoDiscountsAvailable" to R.string.gift_card_error_discount_unavailable,
            "ErrMerchantDisabled" to R.string.gift_card_error_merchant_unavailable,
            "ErrMerchantNotFound" to R.string.gift_card_error_merchant_unavailable,
            "ErrMaintenanceMode" to R.string.gift_card_error_service_unavailable,
            "ErrKillSwitchActive" to R.string.gift_card_error_service_unavailable,
            "ErrChainUnavailable" to R.string.gift_card_error_service_unavailable,
            "ErrRateUnavailable" to R.string.gift_card_error_service_unavailable,
            "ErrServerError" to R.string.gift_card_error_service_unavailable,
            "ErrRateLimitReached" to R.string.gift_card_error_rate_limit,
            "ErrPaymentCancelled" to R.string.gift_card_error_payment_expired,
            "ErrUserDisabled" to R.string.gift_card_error_account_disabled
        )
        expected.forEach { (key, message) ->
            val exception = keyed(key, "text for $key")
            assertEquals(key, message, exception.errorKeyMessage)
            assertEquals("text for $key", exception.errorKeyText)
        }
    }

    @Test
    fun keyedError_withoutOwnString_hasOnlyCtxText() {
        val exception = keyed("ErrCurrencyMismatch", "currency mismatch")
        assertEquals(null, exception.errorKeyMessage)
        assertEquals("currency mismatch", exception.errorKeyText)
    }

    @Test
    fun error_withoutKeyedBody_hasNeitherMessageNorText() {
        val noBody = CTXSpendException("response error", ServiceName.CTXSpend, 500)
        assertEquals(null, noBody.errorKeyMessage)
        assertEquals(null, noBody.errorKeyText)

        val plainBody = CTXSpendException("response error", ServiceName.CTXSpend, 500, "Internal Server Error")
        assertEquals(null, plainBody.errorKeyMessage)
        assertEquals(null, plainBody.errorKeyText)

        // CTX sends some keys with an empty message
        assertEquals(null, keyed("ErrUserPasswordInvalid", "", 200).errorKeyText)
    }

    @Test
    fun theLoggedText_hasTheErrorKeyAndMessage_neverTheBody() {
        val body = "{\"error\":\"ErrNoAvailableStock\",\"message\":\"No stock\",\"number\":\"6006491234567890\"}"

        val text = CTXSpendException("CTXSpend error 500", "CTXSpend", 500, body).toString()

        assertTrue(text, text.contains("ErrNoAvailableStock: No stock"))
        assertFalse(text, text.contains("6006491234567890"))
    }

    @Test
    fun aFailedCall_namesItsPath_withoutQueryOrUser() {
        val client = OkHttpClient.Builder()
            .addInterceptor(ErrorHandlingInterceptor("CTXSpend"))
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(500).message("no")
                    .body("{}".toResponseBody()).build()
            }
            .build()
        val request = Request.Builder().url("https://u:p@spend.ctx.com/gift-cards/order-1?token=t1").build()

        val thrown = assertThrows(CTXSpendException::class.java) { client.newCall(request).execute() }

        assertEquals("CTXSpend error 500 GET spend.ctx.com/gift-cards/order-1", thrown.message)
    }

    @Test
    fun theOrderStatusLine_namesTheOrderAndItsTransaction() {
        assertEquals(
            "CTXSpend order order-1 for tx ab12: PAID",
            GiftCardDetailsViewModel.orderStatusLine("CTXSpend", "order-1", "ab12", GiftCardStatus.PAID)
        )
        assertEquals(
            "PiggyCards order 104233 for tx ab12: no card returned",
            GiftCardDetailsViewModel.orderStatusLine("PiggyCards", "104233", "ab12", null)
        )
    }
}
