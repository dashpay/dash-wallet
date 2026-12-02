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

package de.schildbach.wallet.database.entity

import org.dash.wallet.common.data.TxId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The diff of a metadata item against what is saved keeps a rate with its currency. */
class TransactionMetadataCacheItemDiffTest {

    private val txId = TxId.wrap("3f0a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8")

    private fun item(currencyCode: String?, rate: String?, memo: String? = "rent") =
        TransactionMetadataCacheItem(0L, txId, currencyCode = currencyCode, rate = rate, memo = memo)

    @Test
    fun aChangedRateKeepsItsUnchangedCurrency() {
        val diff = item("USD", "28.15") - item("USD", "24.5")

        assertEquals("USD", diff.currencyCode)
        assertEquals("28.15", diff.rate)
        assertNull(diff.memo)
    }

    @Test
    fun aChangedCurrencyKeepsItsUnchangedRate() {
        val diff = item("EUR", "28.15") - item("USD", "28.15")

        assertEquals("EUR", diff.currencyCode)
        assertEquals("28.15", diff.rate)
    }

    @Test
    fun anUnchangedRatePairIsLeftOut() {
        val diff = item("USD", "28.15", memo = "new") - item("USD", "28.15", memo = "old")

        assertNull(diff.currencyCode)
        assertNull(diff.rate)
        assertEquals("new", diff.memo)
    }
}
