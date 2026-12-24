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

package de.schildbach.wallet.data

import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationItemPaymentTest {
    private fun payment(id: String) = NotificationItemPayment(
        correctedDisplay = mockk<TxDisplayCacheEntry> {
            every { rowId } returns id
            every { time } returns 5
        }
    )

    @Test
    fun `a payment a signed request made has a row to open and no transaction`() {
        val rowId = "signed:other:${"ab".repeat(32)}:0:recipient"
        assertEquals(rowId, payment(rowId).signedRowId)
        assertEquals("sorting reads the id of every row", rowId, payment(rowId).getId())
    }

    @Test
    fun `any other payment is its transaction`() {
        val txId = "ab".repeat(32)
        assertNull(payment(txId).signedRowId)
        assertEquals(txId, payment(txId).getId())
        assertEquals(txId, payment(txId).txId.toString())
    }
}
