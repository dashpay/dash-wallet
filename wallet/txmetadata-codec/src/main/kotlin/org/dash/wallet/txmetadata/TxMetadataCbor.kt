package org.dash.wallet.txmetadata

import co.nstant.`in`.cbor.CborDecoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.DoublePrecisionFloat
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.Number as CborNumber
import co.nstant.`in`.cbor.model.SimpleValue
import co.nstant.`in`.cbor.model.UnicodeString

/** Read-only version 0 mapping. Historical writers used text keys and a binary transaction ID. */
internal fun decodeCborItems(bytes: ByteArray): List<TxMetadataItem> {
    val array = CborDecoder.decode(bytes).single() as CborArray
    return array.dataItems.filterNot { it == SimpleValue.NULL }.map { (it as CborMap).toMetadataItem() }
}

private fun CborMap.toMetadataItem(): TxMetadataItem {
    fun text(name: String) = (get(UnicodeString(name)) as? UnicodeString)?.string
    fun decimal(name: String) = (get(UnicodeString(name)) as? DoublePrecisionFloat)?.value
    fun integer(name: String) = (get(UnicodeString(name)) as? CborNumber)?.value

    // The old decoder narrowed every integer to Int when possible. Its model then
    // accepted only Long timestamps and Int indices. Preserve that distinction.
    val timestamp = integer("timestamp")?.takeIf { it.bitLength() in 32..63 }?.toLong()
    val index = integer("index")?.takeIf { it.bitLength() <= 31 }?.toInt()
    val other = get(UnicodeString("otherData")) as? CborMap
    return TxMetadataItem(
        txId = (get(UnicodeString("txId")) as ByteString).bytes,
        timestamp = timestamp,
        memo = text("memo"),
        exchangeRate = decimal("exchangeRate"),
        currencyCode = text("currencyCode"),
        taxCategory = text("taxCategory"),
        service = text("service"),
        customIconUrl = text("customIconUrl"),
        giftCardNumber = text("giftCardNumber"),
        giftCardPin = text("giftCardPin"),
        merchantName = text("merchantName"),
        originalPrice = decimal("originalPrice"),
        barcodeValue = text("barcodeValue"),
        barcodeFormat = text("barcodeFormat"),
        merchantUrl = text("merchantUrl"),
        otherData = other?.keys?.associate { key ->
            (key as UnicodeString).string to (other[key] as UnicodeString).string
        },
        order = text("order"),
        giftCardChallenge = text("giftCardChallenge"),
        index = index
    )
}
