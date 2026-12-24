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

package org.dash.wallet.common.data

import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.data.entity.usableRateOrNull
import org.dash.wallet.common.money.Fiat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ExchangeRate.fiat]: a rate that does not fit is zero (no usable rate), never another rate.
 * [usableRateOrNull] refuses it.
 */
class ExchangeRateFiatTest {

    private fun unitsOf(rate: String) = ExchangeRate("USD", rate).fiat.value

    @Test
    fun aRateThatFits_isExact_andCutToEightDecimals() {
        assertEquals(Fiat.parseFiat("USD", "30.5"), ExchangeRate("USD", "30.5").fiat)
        assertEquals(3_012_345_678L, unitsOf("30.123456789"))
        assertEquals(3_099_999_999L, unitsOf("30.999999999999"))
        assertEquals(1_200_000_000_000L, unitsOf("1.2E4"))
        assertEquals(Long.MAX_VALUE, unitsOf("92233720368.54775807"))
    }

    @Test
    fun aRateTooLargeForALong_isZero_neverWrapped() {
        listOf(
            "92233720368.54775808", // Long.MAX_VALUE + 1: wrapped to a negative rate
            "184467440737.09551617", // 2^64 + 1: wrapped to 0.00000001
            "-184467440737.09551615", // wrapped to 0.00000001 too
            "1E+2147483647"
        ).forEach { rate -> assertEquals(rate, 0L, unitsOf(rate)) }
    }

    @Test
    fun aRateThatIsMalformedOrNotPositive_isNoRate() {
        assertEquals(Fiat.parseFiat("USD", "30"), usableRateOrNull(ExchangeRate("USD", "30")))
        listOf(null, "", "abc", "NaN", "0", "0.000000001", "-30").forEach { rate ->
            assertNull("rate $rate", usableRateOrNull(ExchangeRate("USD", rate)))
        }
        assertNull(usableRateOrNull(null))
        // Too large for a Long of fiat units: it wrapped to 0.00000001, and to a negative one.
        assertNull(usableRateOrNull(ExchangeRate("USD", "184467440737.09551617")))
        assertNull(usableRateOrNull(ExchangeRate("USD", "92233720368.54775808")))
        // More decimals than a fiat unit has are cut, not refused.
        assertEquals(Fiat.parseFiat("USD", "30.12345678"), usableRateOrNull(ExchangeRate("USD", "30.123456789")))
    }
}
