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

package de.schildbach.wallet.service.platform.sdk

import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TxMetadataBatchesTest {
    private fun item(memoLength: Int) = TxMetadataItem(ByteArray(32), timestamp = null, memo = "x".repeat(memoLength))

    @Test
    fun splitsOnActualWireSizeAndPreservesOrder() {
        // 34 bytes for txId, three for the memo tag/length, three for the enclosing repeated item.
        val full = item(4023)
        val next = item(1)
        val batches = txMetadataBatches(listOf(full, next))
        assertEquals(4063, batches.first().serializedSize)
        assertEquals(listOf(full.toProtobuf(), next.toProtobuf()), batches.map { it.itemsList.single() })
        assertThrows(IllegalArgumentException::class.java) { txMetadataBatches(listOf(next, item(4024))) }
        assertEquals(0, txMetadataBatches(emptyList()).size)
    }
}
