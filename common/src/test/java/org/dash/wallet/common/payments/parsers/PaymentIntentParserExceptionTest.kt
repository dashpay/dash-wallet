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

package org.dash.wallet.common.payments.parsers

import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.payments.bip70.PaymentProtocol
import org.dash.wallet.common.payments.bip70.PaymentProtocolException
import org.dash.wallet.common.payments.bip70.Protos
import org.dash.wallet.common.util.ResourceString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter

/** Callers log this exception and email its message, so neither may repeat the input (rule 6.2). */
class PaymentIntentParserExceptionTest {
    private val screenText = ResourceString(0, listOf())

    private fun printed(ex: Throwable) = StringWriter().also { ex.printStackTrace(PrintWriter(it)) }.toString()

    @Test
    fun theInnerMessage_isDropped_butItsTypeAndStackTraceAreKept() {
        val inner = PaymentProtocolException.InvalidPaymentURL("cannot handle ftp://merchant.example/i/secret")
        val ex = PaymentIntentParserException(inner, screenText)

        assertEquals("InvalidPaymentURL", ex.message)
        assertNull(ex.cause)
        assertFalse(printed(ex).contains("secret"))
        assertEquals(inner.stackTrace.first(), ex.stackTrace.first())
    }

    @Test
    fun aTypedExpiry_isKept_forItsRequestHash() {
        val expired = PaymentProtocolException.Expired("payment details expired", byteArrayOf(1, 2))
        assertSame(expired, PaymentIntentParserException(expired, screenText).cause)
    }

    @Test
    fun isWrongNetwork_onlyForAUriOfAnotherNetwork() {
        val wrongNetwork = PaymentURI.ParseException(PaymentIntentParserException.MISMATCHED_NETWORK)
        assertTrue(PaymentIntentParserException(wrongNetwork, screenText).isWrongNetwork)
        assertFalse(PaymentIntentParserException(PaymentURI.ParseException("bad"), screenText).isWrongNetwork)
        assertFalse(
            PaymentIntentParserException(
                IllegalStateException(PaymentIntentParserException.MISMATCHED_NETWORK),
                screenText
            ).isWrongNetwork
        )
    }

    @Test
    fun aRejectedInvoicesPaymentUrl_isInNeitherTheMessageNorTheStackTrace() {
        // OP_DUP OP_HASH160 <20 bytes> OP_EQUALVERIFY OP_CHECKSIG
        val script = byteArrayOf(0x76, 0xa9.toByte(), 20) + ByteArray(20) + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val details = Protos.PaymentDetails.newBuilder()
            .setNetwork("test")
            .setTime(System.currentTimeMillis() / 1000)
            .addOutputs(Protos.Output.newBuilder().setAmount(100_000).setScript(ByteString.copyFrom(script)))
            .setPaymentUrl("ftp://merchant.example/pay/private-order-token")
            .build()
        val request = Protos.PaymentRequest.newBuilder()
            .setSerializedPaymentDetails(details.toByteString())
            .build()

        val ex = assertThrows(PaymentIntentParserException::class.java) {
            runBlocking {
                DashPaymentIntentParser(AddressNetwork.fromId(AddressNetwork.ID_TESTNET))
                    .parse(request.toByteArray().inputStream(), PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
            }
        }

        assertEquals("InvalidPaymentURL", ex.message)
        assertFalse(printed(ex).contains("private-order-token"))
    }
}
