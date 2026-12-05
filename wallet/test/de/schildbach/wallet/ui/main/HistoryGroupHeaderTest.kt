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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.service.platform.sdk.shieldedHistoryRowId
import de.schildbach.wallet.ui.transactions.TransactionRowView
import org.bitcoinj.core.Coin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The Home history's group headers: one per local day, then a trailing "Date unknown" group. */
class HistoryGroupHeaderTest {
    private val utc = ZoneOffset.UTC
    private val shieldedId = shieldedHistoryRowId(0, "ab".repeat(32))
    private val l1Id = "cd".repeat(32)

    private fun row(id: String, time: Long) = TransactionRowView(
        title = null,
        id = id,
        value = Coin.valueOf(1),
        exchangeRate = null,
        contact = null,
        icon = 0,
        iconBitmap = null,
        iconBackground = null,
        statusRes = -1,
        comment = "",
        transactionAmount = 1,
        time = time,
        timeFormat = 0,
        hasErrors = false,
        service = null,
        txWrapper = null
    )

    @Test
    fun datedRows_groupByLocalDay() {
        val day = LocalDate.of(2026, 12, 1)
        val morning = day.atStartOfDay(utc).toInstant().toEpochMilli() + 1_000
        val evening = morning + 20 * 3_600_000L
        assertEquals(HistoryRowView(null, day), historyGroupHeaderOf(row(l1Id, morning), utc))
        assertEquals(historyGroupHeaderOf(row(l1Id, morning), utc), historyGroupHeaderOf(row(shieldedId, evening), utc))
        assertNotEquals(
            historyGroupHeaderOf(row(l1Id, morning), utc),
            historyGroupHeaderOf(row(l1Id, morning - 2_000), utc)
        )
    }

    @Test
    fun undatedShieldedRows_shareOneDateUnknownHeader_l1RowsNever() {
        val unknownA = historyGroupHeaderOf(row(shieldedId, -(1L shl 62) + 5), utc)
        val unknownB = historyGroupHeaderOf(row(shieldedHistoryRowId(1, "ef".repeat(32)), 0L), utc)
        assertTrue(unknownA.isDateUnknown)
        assertNull(unknownA.localDate)
        assertEquals(unknownA, unknownB)
        // An L1 row at time 0 keeps its (epoch) date header — L1 grouping is unchanged.
        val l1 = historyGroupHeaderOf(row(l1Id, 0L), utc)
        assertFalse(l1.isDateUnknown)
        assertEquals(LocalDate.of(1970, 1, 1), l1.localDate)
        assertNotEquals(unknownA, l1)
    }
}
