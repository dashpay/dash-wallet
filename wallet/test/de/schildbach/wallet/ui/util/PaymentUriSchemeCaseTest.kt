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

package de.schildbach.wallet.ui.util

import de.schildbach.wallet.Constants
import de.schildbach.wallet_test.R
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.Base58
import org.dash.wallet.common.payments.parsers.DashPaymentIntentParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * URI schemes are case-insensitive: a contact's `DASH:<address>?user=…` QR (uppercase for a
 * compact alphanumeric QR) reaches the contact payment flow through both older parsers, the
 * Send tab's [DashPaymentIntentParser] and the Home scan's [InputParser], as `dash:` does.
 */
class PaymentUriSchemeCaseTest {
    private val network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
    private val address = Base58.encodeChecked(network.addressHeader, ByteArray(20) { (it + 1).toByte() })

    @Test
    fun `the Send tab parser reads an uppercase scheme`() {
        for (scheme in listOf("dash", "DASH", "Dash")) {
            val intent = runBlocking {
                DashPaymentIntentParser(network).parse("$scheme:$address?user=alice&label=Alice", true)
            }
            assertEquals(scheme, "alice", intent.payeeUsername)
            assertEquals(scheme, "Alice", intent.memo)
        }
    }

    @Test
    fun `the Home scan parser reads an uppercase scheme`() {
        for (scheme in listOf("dash", "DASH", "Dash")) {
            var parsed: PaymentIntent? = null
            var errorRes: Int? = null
            object : InputParser.StringInputParser("$scheme:$address?user=alice", false) {
                override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
                    parsed = paymentIntent
                }

                override fun handleDirectTransaction(transaction: Transaction) = Unit

                override fun error(x: Exception?, messageResId: Int, vararg messageArgs: Any?) {
                    errorRes = messageResId
                }
            }.parse()
            assertNull(scheme, errorRes)
            assertEquals(scheme, "alice", parsed?.payeeUsername)
        }
    }

    @Test
    fun `an answer that names no type is reported, not thrown`() {
        var errorRes: Int? = null
        object : InputParser.StreamInputParser(null, ByteArrayInputStream(ByteArray(0))) {
            override fun handlePaymentIntent(paymentIntent: PaymentIntent) = Unit

            override fun error(x: Exception?, messageResId: Int, vararg messageArgs: Any?) {
                errorRes = messageResId
            }
        }.parse()
        assertEquals(R.string.input_parser_cannot_classify, errorRes)
    }
}
