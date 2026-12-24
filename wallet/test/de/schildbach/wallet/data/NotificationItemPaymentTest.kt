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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * MO-1248: a profile lists the private payments to the user from History's shielded rows, whose
 * ids are never txids: such a row opens its Platform activity detail and never reaches
 * `Sha256Hash.wrap`.
 */
class NotificationItemPaymentTest {
    private fun row(rowId: String) = TxDisplayCacheEntry(
        rowId = rowId,
        title = "Sent to Alice",
        valueSatoshis = -100L,
        iconType = TxDisplayCacheEntry.ICON_SENT,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        statusText = "Pending",
        comment = "",
        transactionAmount = 1,
        time = 1_000L,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = null,
        exchangeRateFiatValue = null,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = "AliceId",
        source = TxDisplayCacheEntry.SOURCE_SHIELDED
    )

    @Test
    fun aShieldedPayment_hasNoTxid_andIsKeyedByItsActivityRow() {
        val rowId = "shielded:0:${"ab".repeat(32)}"
        val item = NotificationItemPayment(correctedDisplay = row(rowId))
        assertEquals(rowId, item.activityRowId)
        assertNull(item.txId)
        assertEquals(rowId, item.getId())
        assertEquals(1_000L, item.getDate())
    }

    @Test
    fun aCorePayment_keepsItsTxid() {
        val txid = "cd".repeat(32)
        val item = NotificationItemPayment(correctedDisplay = row(txid).copy(source = TxDisplayCacheEntry.SOURCE_L1))
        assertNull(item.activityRowId)
        assertEquals(txid, item.txId.toString())
        assertEquals(txid, item.getId())
    }
}
