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
package de.schildbach.wallet.database.entity

import androidx.room.Entity
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.TaxCategory

@Entity(tableName = "transaction_metadata_platform", primaryKeys = ["id", "txId"])
data class TransactionMetadataDocument(
    val id: String,
    val timestamp: Long,
    var txId: TxId,
    var sentTimestamp: Long? = null,
    var taxCategory: TaxCategory? = null,
    var currencyCode: String? = null,
    var rate: Double? = null,
    var memo: String? = null,
    var service: String? = null,
    var customIconUrl: String? = null,
    var giftCardNumber: String? = null,
    var giftCardPin: String? = null,
    var merchantName: String? = null,
    var originalPrice: Double? = null,
    var barcodeValue: String? = null,
    var barcodeFormat: String? = null,
    var merchantUrl: String? = null,
    var order: String? = null,
    var giftCardChallenge: String? = null,
    var index: Int? = null
) {
    /** For the log, which goes into support reports: what redeems the card, and the memo, are left out. */
    override fun toString(): String {
        fun hidden(value: String?) = value?.let { "[REDACTED]" }
        return "TransactionMetadataDocument(txId=$txId, timestamp=$timestamp, sentTimestamp=$sentTimestamp, " +
            "taxCategory=$taxCategory, currencyCode=$currencyCode, rate=$rate, memo=${hidden(memo)}, " +
            "service=$service, customIconUrl=$customIconUrl, giftCardNumber=${hidden(giftCardNumber)}, " +
            "giftCardPin=${hidden(giftCardPin)}, merchantName=$merchantName, originalPrice=$originalPrice, " +
            "barcodeValue=${hidden(barcodeValue)}, barcodeFormat=$barcodeFormat, " +
            "merchantUrl=${hidden(merchantUrl)}, order=$order, " +
            "giftCardChallenge=${hidden(giftCardChallenge)}, index=$index)"
    }
}
