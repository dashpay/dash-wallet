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

package org.dash.wallet.common.money

import org.dash.wallet.common.payments.parsers.PaymentURI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal

/**
 * [Coin.parseCoin] refuses an amount whose magnitude could not be a Dash amount BEFORE any
 * arithmetic: `movePointRight` would otherwise expand "1e999999999" into a billion-digit
 * BigInteger and exhaust memory.
 */
class CoinParseTest {
    private companion object {
        /** Coin's private limit on a parsed string's length. */
        const val MAX_PARSE_CHARS = 64
    }


    @Test(timeout = 5_000)
    fun `a huge positive exponent is refused quickly`() {
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("1e999999999") }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("1E999999999") }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoinInexact("1e999999999") }
        assertThrows(IllegalArgumentException::class.java) { Dash.parse("1e999999999") }
    }

    @Test(timeout = 5_000)
    fun `a huge negative exponent is refused quickly`() {
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("1e-999999999") }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoinInexact("1e-999999999") }
    }

    @Test(timeout = 5_000)
    fun `an overlong string is refused`() {
        val overlong = "1" + "0".repeat(MAX_PARSE_CHARS)
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin(overlong) }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("0." + "0".repeat(100_000) + "1") }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoinInexact(overlong) }
    }

    @Test
    fun `more integer digits than a long of duffs holds are refused`() {
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("100000000000") }
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoin("1e11") }
        // previously wrapped around silently
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoinInexact("100000000000") }
    }

    @Test
    fun `parseCoinInexact refuses a value just past a long of duffs instead of wrapping`() {
        assertThrows(IllegalArgumentException::class.java) { Coin.parseCoinInexact("92233720368.54775808") }
        assertEquals(Long.MAX_VALUE, Coin.parseCoinInexact("92233720368.54775807").value)
        // Truncated toward zero, both signs.
        assertEquals(1L, Coin.parseCoinInexact("0.000000019").value)
        assertEquals(-1L, Coin.parseCoinInexact("-0.000000019").value)
    }

    @Test
    fun `ordinary amounts still parse`() {
        assertEquals(0L, Coin.parseCoin("0").value)
        assertEquals(100_000_000L, Coin.parseCoin("1").value)
        assertEquals(10_000_000L, Coin.parseCoin("0.10").value)
        assertEquals(2_100_000_000_000_000L, Coin.parseCoin("21000000").value)
        assertEquals(1L, Coin.parseCoin("0.00000001").value)
        assertEquals(-50_000_000L, Coin.parseCoin("-0.5").value)
        assertEquals(1L, Coin.parseCoinInexact("0.000000019").value)
    }

    @Test
    fun `BigDecimal renderings in exponent notation still parse`() {
        // BigDecimal.toString() switches to exponent notation below 1E-6; the integrations
        // pass it to Dash.parse.
        assertEquals("1E-8", BigDecimal("0.00000001").toString())
        assertEquals(1L, Coin.parseCoin(BigDecimal("0.00000001").toString()).value)
        assertEquals(15L, Dash.parse("1.5E-7").duffs)
        assertEquals(123_000_000_000L, Coin.parseCoin("1.23E3").value)
    }

    @Test(timeout = 5_000)
    fun `a dash URI with a huge exponent amount is an invalid URI, not a crash`() {
        assertThrows(PaymentURI.ParseException::class.java) {
            PaymentURI(null, "dash:yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U?amount=1e999999999")
        }
        assertThrows(PaymentURI.ParseException::class.java) {
            PaymentURI(null, "dash:yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U?amount=1e-999999999")
        }
    }
}
