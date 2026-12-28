package de.schildbach.wallet.service.platform

import org.dash.wallet.txmetadata.TxMetadataItem
import org.dashj.platform.wallet.TxMetadataItem as LegacyItem
import org.dashj.platform.wallet.WalletUtils
import org.junit.Assert.assertTrue

/** Legacy equals ignores timestamps. Check fields independently of either encoder, without printing values. */
internal fun assertMatchesLegacy(legacy: LegacyItem, wallet: TxMetadataItem) {
    assertTrue("txId", legacy.txId.contentEquals(wallet.txId))
    assertTrue("timestamp", legacy.timestamp == wallet.timestamp)
    assertTrue("memo", legacy.memo == wallet.memo)
    assertTrue("exchangeRate", legacy.exchangeRate == wallet.exchangeRate)
    assertTrue("currencyCode", legacy.currencyCode == wallet.currencyCode)
    assertTrue("taxCategory", legacy.taxCategory == wallet.taxCategory)
    assertTrue("service", legacy.service == wallet.service)
    assertTrue("customIconUrl", legacy.customIconUrl == wallet.customIconUrl)
    assertTrue("giftCardNumber", legacy.giftCardNumber == wallet.giftCardNumber)
    assertTrue("giftCardPin", legacy.giftCardPin == wallet.giftCardPin)
    assertTrue("merchantName", legacy.merchantName == wallet.merchantName)
    assertTrue("originalPrice", legacy.originalPrice == wallet.originalPrice)
    assertTrue("barcodeValue", legacy.barcodeValue == wallet.barcodeValue)
    assertTrue("barcodeFormat", legacy.barcodeFormat == wallet.barcodeFormat)
    assertTrue("merchantUrl", legacy.merchantUrl == wallet.merchantUrl)
    assertTrue("otherData", legacy.otherData == wallet.otherData)
    assertTrue("order", legacy.order == wallet.order)
    assertTrue("giftCardChallenge", legacy.giftCardChallenge == wallet.giftCardChallenge)
    assertTrue("index", legacy.index == wallet.index)
    assertTrue("import eligibility", legacy.isNotEmpty() == wallet.isNotEmpty())
    // Protobuf message equality checks optional presence but ignores map iteration order.
    val encoded = WalletUtils.TxMetadataItem.parseFrom(wallet.toProtobuf().toByteArray())
    assertTrue("legacy protobuf readback", legacy.toProtobuf() == encoded)
}
