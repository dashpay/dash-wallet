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

import com.google.protobuf.ByteString
import de.schildbach.wallet.Constants
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.payments.bip70.Protos
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.DashPaymentIntentParser
import org.dash.wallet.common.payments.parsers.PaymentIntentParserException
import org.dash.wallet.common.util.Base43
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A serialized BIP70 request (`DASH:-<Base43>`) is decoded from right after its 6-character
 * prefix by both older parsers (the Send tab's [DashPaymentIntentParser] and the Home scan's
 * [InputParser]); the inherited offset of 9 dropped 3 payload characters, and a shorter input
 * threw an index exception instead of reporting a parse error.
 */
class SerializedPaymentRequestTest {
    private val network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
    private val duffs = 1_000_000L

    /** An unsigned testnet request paying [duffs] to a P2PKH script, as the BIP70 test server builds. */
    private fun serializedRequest(): String {
        val script = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + ByteArray(20) { (it + 1).toByte() } +
            byteArrayOf(0x88.toByte(), 0xac.toByte())
        val details = Protos.PaymentDetails.newBuilder()
            .setNetwork("test")
            .addOutputs(Protos.Output.newBuilder().setAmount(duffs).setScript(ByteString.copyFrom(script)))
            .setTime(System.currentTimeMillis() / 1000)
            .setMemo("serialized")
            .build()
        val request = Protos.PaymentRequest.newBuilder()
            .setPkiType("none")
            .setSerializedPaymentDetails(details.toByteString())
            .build()
        return "DASH:-" + Base43.encode(request.toByteArray())
    }

    private class Captured(val intent: PaymentIntent?, val errorRes: Int?, val thrown: Throwable?)

    private fun homeScanParse(input: String): Captured {
        var parsed: PaymentIntent? = null
        var errorRes: Int? = null
        val thrown = runCatching {
            object : InputParser.StringInputParser(input, false) {
                override fun handlePaymentIntent(paymentIntent: PaymentIntent) {
                    parsed = paymentIntent
                }

                override fun handleDirectTransaction(transaction: Transaction) = Unit

                override fun error(x: Exception?, messageResId: Int, vararg messageArgs: Any?) {
                    errorRes = messageResId
                }
            }.parse()
        }.exceptionOrNull()
        return Captured(parsed, errorRes, thrown)
    }

    @Test
    fun `the whole payload is decoded by both parsers`() {
        val input = serializedRequest()
        val sendTab = runBlocking { DashPaymentIntentParser(network).parse(input, true) }
        assertEquals(PaymentIntent.Standard.BIP70, sendTab.standard)
        assertEquals("serialized", sendTab.memo)
        assertEquals(duffs, sendTab.amount.value)

        val home = homeScanParse(input)
        assertNull(home.thrown)
        assertNull(home.errorRes)
        assertNotNull(home.intent)
        assertEquals(duffs, home.intent!!.amount.value)
    }

    @Test
    fun `an incomplete request is a parse error, never a crash`() {
        for (input in listOf("DASH:-", "DASH:-A", "DASH:-AB")) {
            try {
                runBlocking { DashPaymentIntentParser(network).parse(input, true) }
                fail("$input parsed")
            } catch (e: PaymentIntentParserException) {
                // The normal parse-error path.
            }
            val home = homeScanParse(input)
            assertNull(input, home.thrown)
            assertTrue(input, home.errorRes != null)
        }
    }
}
