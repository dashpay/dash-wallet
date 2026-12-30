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

package de.schildbach.wallet.database.dao

import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** [withShieldedRowRates]: the stable first-seen fiat rate of the shielded history rows. */
class TxDisplayCacheShieldedRatesTest {
    private fun row(id: String, code: String? = null, value: Long? = null, title: String = "Sent") =
        TxDisplayCacheEntry(
            rowId = "shielded:0:$id",
            title = title,
            valueSatoshis = -100L,
            iconType = TxDisplayCacheEntry.ICON_SENT,
            iconBgType = TxDisplayCacheEntry.BG_SENT,
            statusText = "",
            comment = "",
            transactionAmount = 1,
            time = 1_000L,
            hasErrors = false,
            service = null,
            exchangeRateFiatCode = code,
            exchangeRateFiatValue = value,
            contactUsername = null,
            contactDisplayName = null,
            contactAvatarUrl = null,
            contactUserId = null,
            source = TxDisplayCacheEntry.SOURCE_SHIELDED
        )

    private fun List<TxDisplayCacheEntry>.rates() = map { it.exchangeRateFiatCode to it.exchangeRateFiatValue }

    @Test
    fun newRow_takesTheCurrentRate() {
        val out = withShieldedRowRates(listOf(row("01")), emptyMap(), "USD", 3_241_670_000L)
        assertEquals(listOf("USD" to 3_241_670_000L), out.rates())
    }

    @Test
    fun noCurrentRate_leavesTheRowUnrated() {
        val planned = row("01")
        assertSame(planned, withShieldedRowRates(listOf(planned), emptyMap(), null, null).single())
        // Half a rate is no rate.
        assertEquals(listOf(null to null), withShieldedRowRates(listOf(planned), emptyMap(), "USD", null).rates())
        assertEquals(listOf(null to null), withShieldedRowRates(listOf(planned), emptyMap(), null, 1L).rates())
    }

    @Test
    fun storedRate_winsOverTheCurrentRate_andSurvivesAChangedRow() {
        val stored = row("01", "USD", 3_241_670_000L, title = "Sending")
        val out = withShieldedRowRates(
            listOf(row("01", title = "Sent")),
            mapOf(stored.rowId to stored),
            "EUR",
            2_900_000_000L
        )
        assertEquals(listOf("USD" to 3_241_670_000L), out.rates())
        assertEquals("Sent", out.single().title)
    }

    @Test
    fun storedRowWithoutRate_isFilledWithTheCurrentRate() {
        val stored = row("01")
        val out = withShieldedRowRates(listOf(row("01")), mapOf(stored.rowId to stored), "USD", 5L)
        assertEquals(listOf("USD" to 5L), out.rates())
    }

    @Test
    fun eachRowIsDecidedOnItsOwn() {
        val stored = row("01", "USD", 7L)
        val out = withShieldedRowRates(
            listOf(row("01"), row("02")),
            mapOf(stored.rowId to stored),
            null,
            null
        )
        assertEquals(listOf("USD" to 7L, null to null), out.rates())
    }
}
