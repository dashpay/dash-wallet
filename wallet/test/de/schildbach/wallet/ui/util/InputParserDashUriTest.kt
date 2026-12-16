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
import org.bitcoinj.core.Address
import org.bitcoinj.core.ECKey
import java.math.BigInteger
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.data.PaymentIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Basic Send's [InputParser.StringInputParser]: a `dash:` URI that fails to parse (here an amount
 * the bounded BIP21 check refuses) is reported as an invalid URI, never turned into an
 * address-only payment that drops its `r=`. Loose address extraction stays for unstructured text.
 */
class InputParserDashUriTest {
    /** An address of the flavor's own network (testnet or mainnet), so the success cases hold in every flavor. */
    private val address = Address.fromKey(Constants.NETWORK_PARAMETERS, ECKey.fromPrivate(BigInteger.valueOf(7L))).toBase58()

    private class Recording(input: String) : InputParser.StringInputParser(input, true) {
        val intents = mutableListOf<PaymentIntent>()
        val errors = mutableListOf<Int>()
        override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
            intents += paymentIntent
        }
        override fun handleDirectTransaction(transaction: Transaction) = Unit
        override fun error(x: Exception?, messageResId: Int, vararg messageArgs: Any?) {
            errors += messageResId
        }
    }

    private fun parse(input: String) = Recording(input).apply { parse() }

    @Test
    fun `an invoice URI with a refused amount is an invalid URI, not an address payment`() {
        for (input in listOf(
            "dash:$address?amount=1e3&r=https://merchant.example/i/1",
            "DASH:$address?amount=1e3&r=https://merchant.example/i/1",
            "pay:$address?amount=1e3&r=https://merchant.example/i/1",
            "dash:$address?amount=${"0".repeat(100)}1&r=https://merchant.example/i/1"
        )) {
            val parsed = parse(input)
            assertTrue(input.take(12), parsed.intents.isEmpty())
            assertEquals(input.take(12), listOf(R.string.input_parser_invalid_bitcoin_uri), parsed.errors)
        }
    }

    @Test
    fun `an AnyPay invoice in any case with a refused amount is an invalid URI, not an address payment`() {
        for (input in listOf(
            "PAY:$address?amount=1e3&r=https://merchant.example/i/1",
            "Pay:$address?amount=1e3&r=https://merchant.example/i/1"
        )) {
            val parsed = parse(input)
            assertTrue(input.take(12), parsed.intents.isEmpty())
            assertEquals(input.take(12), listOf(R.string.input_parser_invalid_bitcoin_uri), parsed.errors)
        }
    }

    @Test
    fun `unstructured text still finds an address`() {
        val parsed = parse("please pay $address thanks")
        assertEquals(1, parsed.intents.size)
        assertTrue(parsed.errors.isEmpty())
    }
}
