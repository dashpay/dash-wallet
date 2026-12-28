/*
 * Copyright 2023 Dash Core Group.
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
package org.dash.wallet.common.data.entity

import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.PrimaryKey
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.transactions.TransactionCategory

@Entity(tableName = "transaction_metadata")
data class TransactionMetadata(
    @PrimaryKey var txId: TxId,
    var timestamp: Long,
    var value: Coin,
    var type: TransactionCategory,
    var taxCategory: TaxCategory? = null,
    var currencyCode: String? = null,
    var rate: String? = null,
    var memo: String = "",
    var service: String? = null,
    var customIconId: TxId? = null
) {
    @Ignore
    val canToggle = type.canToggle

    @Ignore
    val isTransfer = type.isTransfer

    @Ignore
    val defaultTaxCategory = TaxCategory.getDefault(value.isPositive, isTransfer)

    /** [customIconId] as a hex string; dashj-free accessor. */
    val customIconIdHex: String? get() = customIconId?.toString()

    /** For the log, which goes into support reports: the private memo is left out. */
    override fun toString(): String {
        val hiddenMemo = if (memo.isEmpty()) "" else "[REDACTED]"
        return "TransactionMetadata(txId=$txId, timestamp=$timestamp, value=$value, type=$type, " +
            "taxCategory=$taxCategory, currencyCode=$currencyCode, rate=$rate, memo=$hiddenMemo, " +
            "service=$service, customIconId=$customIconId)"
    }

    fun isNotEmpty(): Boolean {
        return timestamp != 0L || taxCategory != null || memo.isNotEmpty() || currencyCode != null ||
            rate != null || service != null || customIconId != null
    }
}
