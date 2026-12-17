package org.dash.wallet.txmetadata

import com.google.protobuf.ByteString
import org.dash.wallet.txmetadata.wire.TxMetadataWire.TxMetadataItem as WireItem

/** Wire-order transaction ID. Null means absent, including for optional numbers and empty strings. */
class TxMetadataItem(
    val txId: ByteArray,
    val timestamp: Long? = 0L,
    val memo: String? = null,
    val exchangeRate: Double? = null,
    val currencyCode: String? = null,
    val taxCategory: String? = null,
    val service: String? = null,
    val customIconUrl: String? = null,
    val giftCardNumber: String? = null,
    val giftCardPin: String? = null,
    val merchantName: String? = null,
    val originalPrice: Double? = null,
    val barcodeValue: String? = null,
    val barcodeFormat: String? = null,
    val merchantUrl: String? = null,
    val otherData: Map<String, String>? = null,
    val order: String? = null,
    val giftCardChallenge: String? = null,
    val index: Int? = null
) {
    override fun toString(): String = "TxMetadataItem(redacted)"

    // A timestamp of zero alone has never represented an edit. Other present defaults do.
    fun isNotEmpty(): Boolean =
        (timestamp != null && timestamp != 0L) || memo != null || exchangeRate != null ||
            currencyCode != null || taxCategory != null || service != null || customIconUrl != null ||
            giftCardNumber != null || giftCardPin != null || merchantName != null || originalPrice != null ||
            barcodeValue != null || barcodeFormat != null || merchantUrl != null || !otherData.isNullOrEmpty() ||
            order != null || giftCardChallenge != null || index != null

    fun toProtobuf(): WireItem {
        val builder = WireItem.newBuilder().setTxId(ByteString.copyFrom(txId))
        timestamp?.let(builder::setTimestamp)
        memo?.let(builder::setMemo)
        exchangeRate?.let(builder::setExchangeRate)
        currencyCode?.let(builder::setCurrencyCode)
        taxCategory?.let(builder::setTaxCategory)
        service?.let(builder::setService)
        customIconUrl?.let(builder::setCustomIconUrl)
        giftCardNumber?.let(builder::setGiftCardNumber)
        giftCardPin?.let(builder::setGiftCardPin)
        merchantName?.let(builder::setMerchantName)
        originalPrice?.let(builder::setOriginalPrice)
        barcodeValue?.let(builder::setBarcodeValue)
        barcodeFormat?.let(builder::setBarcodeFormat)
        merchantUrl?.let(builder::setMerchantUrl)
        otherData?.let(builder::putAllOtherData)
        order?.let(builder::setOrder)
        giftCardChallenge?.let(builder::setGiftCardChallenge)
        index?.let(builder::setIndex)
        return builder.build()
    }
}

internal fun WireItem.toMetadataItem() = TxMetadataItem(
    txId = txId.toByteArray(),
    timestamp = if (hasTimestamp()) timestamp else null,
    memo = if (hasMemo()) memo else null,
    exchangeRate = if (hasExchangeRate()) exchangeRate else null,
    currencyCode = if (hasCurrencyCode()) currencyCode else null,
    taxCategory = if (hasTaxCategory()) taxCategory else null,
    service = if (hasService()) service else null,
    customIconUrl = if (hasCustomIconUrl()) customIconUrl else null,
    giftCardNumber = if (hasGiftCardNumber()) giftCardNumber else null,
    giftCardPin = if (hasGiftCardPin()) giftCardPin else null,
    merchantName = if (hasMerchantName()) merchantName else null,
    originalPrice = if (hasOriginalPrice()) originalPrice else null,
    barcodeValue = if (hasBarcodeValue()) barcodeValue else null,
    barcodeFormat = if (hasBarcodeFormat()) barcodeFormat else null,
    merchantUrl = if (hasMerchantUrl()) merchantUrl else null,
    otherData = otherDataMap.ifEmpty { null },
    order = if (hasOrder()) order else null,
    giftCardChallenge = if (hasGiftCardChallenge()) giftCardChallenge else null,
    index = if (hasIndex()) index else null
)
