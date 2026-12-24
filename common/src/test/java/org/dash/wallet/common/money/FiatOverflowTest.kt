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

import org.dash.wallet.common.ui.CurrencyTextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The display conversion every fiat line shares: an overflow is "no fiat value", never a crash. */
class FiatOverflowTest {
    // 100,000,000 USD per DASH.
    private val hugeRate = ExchangeRate(Fiat.valueOf("USD", 100_000_000L * 10_000L))
    private val normalRate = ExchangeRate(Fiat.parseFiat("USD", "35.12"))

    @Test
    fun anOverflowingValue_isNull_notAnException() {
        val huge = Coin.valueOf(10_000_000L * 100_000_000L) // 10,000,000 DASH
        assertNull(hugeRate.coinToFiatOrNull(huge))
        assertNull(CurrencyTextView.absFiatValueOrNull(huge, hugeRate))
        assertNull(CurrencyTextView.absFiatValueOrNull(Coin.valueOf(-huge.value), hugeRate))
        assertNull(CurrencyTextView.absFiatValueOrNull(Coin.valueOf(Long.MIN_VALUE), normalRate))
    }

    @Test
    fun aNormalValue_isConvertedExactlyAsBefore() {
        val amount = Coin.parseCoin("1.5")
        assertEquals(normalRate.coinToFiat(amount), normalRate.coinToFiatOrNull(amount))
        assertEquals(normalRate.coinToFiat(amount), CurrencyTextView.absFiatValueOrNull(amount, normalRate))
        // A negative (sent) amount shows its absolute value, as before.
        assertEquals(
            normalRate.coinToFiat(amount),
            CurrencyTextView.absFiatValueOrNull(Coin.valueOf(-amount.value), normalRate)
        )
        assertEquals(Fiat.parseFiat("USD", "52.68"), normalRate.coinToFiatOrNull(amount))
    }
}
