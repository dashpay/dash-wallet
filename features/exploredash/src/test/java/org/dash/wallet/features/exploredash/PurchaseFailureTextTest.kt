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
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.purchaseFailureText
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** What the buyer is told about a failed order that has no dialog of its own (MO-1188). */
@RunWith(RobolectricTestRunner::class)
class PurchaseFailureTextTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun aLostConnection_saysNothingWasPaid_notTheExceptionText() {
        val reset = IOException("stream was reset: CANCEL")
        val ex = CTXSpendException("purchaseGiftCard error: ${reset.message}", ServiceName.CardsRelay, cause = reset)

        assertEquals(
            context.getString(R.string.gift_card_no_response, "CardsRelay"),
            purchaseFailureText(context, ex)
        )
    }

    @Test
    fun aFailureWithNoReason_isTheGeneralMessage_notTheExceptionText() {
        val ex = CTXSpendException(
            "purchaseGiftCard error: null",
            ServiceName.PiggyCards,
            cause = NullPointerException()
        )

        assertEquals(context.getString(R.string.gift_card_error), purchaseFailureText(context, ex))
    }

    @Test
    fun theProvidersReason_isKept() {
        fun keyed(key: String) = CTXSpendException(
            "response error",
            ServiceName.CTXSpend,
            400,
            """{"error": "$key", "message": "the provider's text"}"""
        )

        assertEquals(
            context.getString(R.string.gift_card_error_denomination),
            purchaseFailureText(context, keyed("ErrAmountDenominationInvalid"))
        )
        assertEquals("the provider's text", purchaseFailureText(context, keyed("ErrCurrencyMismatch")))
    }
}
