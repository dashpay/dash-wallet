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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [PaymentURI] validates the BIP21 `amount` syntax (bounded decimal: no sign, no exponent, at most
 * 8 integer digits and 8 decimals) before any numeric conversion.
 */
class PaymentUriAmountTest {
    private val address = "yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"

    private fun amountOf(amount: String): Long? = PaymentURI(null, "dash:$address?amount=$amount").amount?.value

    @Test
    fun `bounded BIP21 decimals parse as before`() {
        assertEquals(100_000_000L, amountOf("1"))
        assertEquals(10_000_000L, amountOf("0.10"))
        assertEquals(1L, amountOf("0.00000001"))
        assertEquals(2_100_000_000_000_000L, amountOf("21000000"))
        assertEquals(50_000_000L, amountOf(".5"))
        assertEquals(100_000_000L, amountOf("1."))
    }

    @Test(timeout = 5_000)
    fun `anything else is an invalid amount, rejected before numeric conversion`() {
        for (bad in listOf(
            "1e999999999",
            "1E-999999999",
            "1.23E3",
            "-1",
            "+1",
            "0.000000001",
            "123456789",
            "1" + "0".repeat(10_000),
            "0x10",
            "1,5",
            "abc",
            "."
        )) {
            assertThrows(bad.take(20), PaymentURI.OptionalFieldValidationException::class.java) { amountOf(bad) }
        }
    }
}
