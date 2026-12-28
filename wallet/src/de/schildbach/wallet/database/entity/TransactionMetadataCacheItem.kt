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
import androidx.room.PrimaryKey
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata

@Entity(tableName = "transaction_metadata_cache")
data class TransactionMetadataCacheItem(
    var cacheTimestamp: Long, // time added to the table
    var txId: TxId,
    var sentTimestamp: Long? = null,
    var taxCategory: TaxCategory? = null,
    var currencyCode: String? = null,
    var rate: String? = null,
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
    @PrimaryKey(autoGenerate = true)
    var id: Long = 0

    constructor(
        transactionMetadata: TransactionMetadata,
        giftCard: GiftCard? = null,
        customIconUrl: String? = null
    ) : this(
        System.currentTimeMillis(),
        transactionMetadata.txId,
        transactionMetadata.timestamp,
        transactionMetadata.taxCategory,
        transactionMetadata.currencyCode,
        transactionMetadata.rate,
        transactionMetadata.memo.ifEmpty { null },
        transactionMetadata.service,
        customIconUrl,
        giftCard?.number,
        giftCard?.pin,
        // an unknown name or price must not replace one saved earlier
        giftCard?.merchantName?.ifEmpty { null },
        giftCard?.price?.takeIf { it != 0.0 },
        giftCard?.barcodeValue,
        giftCard?.barcodeFormat?.toString(),
        giftCard?.merchantUrl,
        giftCard?.note,
        giftCard?.redeemUrlChallenge,
        giftCard?.index
    )

    /** For the log, which goes into support reports: what redeems the card, and the memo, are left out. */
    override fun toString(): String {
        fun hidden(value: String?) = value?.let { "[REDACTED]" }
        return "TransactionMetadataCacheItem(txId=$txId, cacheTimestamp=$cacheTimestamp, sentTimestamp=$sentTimestamp, " +
            "taxCategory=$taxCategory, currencyCode=$currencyCode, rate=$rate, memo=${hidden(memo)}, " +
            "service=$service, customIconUrl=$customIconUrl, giftCardNumber=${hidden(giftCardNumber)}, " +
            "giftCardPin=${hidden(giftCardPin)}, merchantName=$merchantName, originalPrice=$originalPrice, " +
            "barcodeValue=${hidden(barcodeValue)}, barcodeFormat=$barcodeFormat, " +
            "merchantUrl=${hidden(merchantUrl)}, order=$order, " +
            "giftCardChallenge=${hidden(giftCardChallenge)}, index=$index)"
    }

    fun isNotEmpty(): Boolean {
        return taxCategory != null || !memo.isNullOrEmpty() ||
            currencyCode != null || rate != null || service != null || customIconUrl != null ||
            giftCardNumber != null || giftCardPin != null || merchantName != null || originalPrice != null ||
            barcodeValue != null || barcodeFormat != null || merchantUrl != null ||
            order != null || giftCardChallenge != null || index != null
    }

    fun isEmpty(): Boolean = !isNotEmpty()

    /** only store changes (this - other) */
    operator fun minus(other: TransactionMetadataCacheItem): TransactionMetadataCacheItem {
        if (other.txId != txId) {
            throw IllegalArgumentException("other has a different txId ${other.txId} (other) != $txId (this)")
        }
        // a rate means nothing without its currency: when one changed, both are kept
        val sameRate = rate == other.rate && currencyCode == other.currencyCode
        return TransactionMetadataCacheItem(
            System.currentTimeMillis(),
            txId,
            sentTimestamp = if (sentTimestamp == other.sentTimestamp) null else sentTimestamp,
            taxCategory = if (taxCategory == other.taxCategory) null else taxCategory,
            currencyCode = if (sameRate) null else currencyCode,
            rate = if (sameRate) null else rate,
            memo = if (memo == other.memo) null else memo,
            service = if (service == other.service) null else service,
            customIconUrl = if (customIconUrl == other.customIconUrl) null else customIconUrl,
            giftCardNumber = if (giftCardNumber == other.giftCardNumber) null else giftCardNumber,
            giftCardPin = if (giftCardPin == other.giftCardPin) null else giftCardPin,
            merchantName = if (merchantName == other.merchantName) null else merchantName,
            originalPrice = if (originalPrice == other.originalPrice) null else originalPrice,
            barcodeValue = if (barcodeValue == other.barcodeValue) null else barcodeValue,
            barcodeFormat = if (barcodeFormat == other.barcodeFormat) null else barcodeFormat,
            merchantUrl = if (merchantUrl == other.merchantUrl) null else merchantUrl,
            order = if (order == other.order) null else order,
            giftCardChallenge = if (giftCardChallenge == other.giftCardChallenge) null else giftCardChallenge,
            index = if (index == other.index) null else index
        )
    }

    fun compare(currentItem: TransactionMetadata, giftCard: GiftCard?): Boolean {
        val txData =  txId == currentItem.txId &&
                (this.memo ?: "") == currentItem.memo &&
                this.taxCategory == currentItem.taxCategory &&
                this.service == currentItem.service &&
                this.currencyCode == currentItem.currencyCode &&
                this.rate == currentItem.rate
        val giftCardEquals = giftCard?.let {
            this.giftCardNumber == giftCard.number &&
                    this.giftCardPin == giftCard.pin &&
                    this.barcodeValue == giftCard.barcodeValue &&
                    this.barcodeFormat == giftCard.barcodeFormat.toString() &&
                    this.merchantName.orEmpty() == giftCard.merchantName &&
                    this.merchantUrl == giftCard.merchantUrl &&
                    (this.originalPrice ?: 0.0) == giftCard.price &&
                    this.order == giftCard.note &&
                    this.giftCardChallenge == giftCard.redeemUrlChallenge &&
                    this.index == giftCard.index
        }
        return txData && (giftCard == null || giftCardEquals == true)
    }
}
