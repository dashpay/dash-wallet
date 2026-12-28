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

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import org.dash.wallet.common.data.TxId

/**
 * What the queued [changes] publish for each transaction: the last value of every field that
 * [settings] let the user's wallet save ([saveAll] saves every field). The settings apply to every change, the
 * first one of a transaction included.
 */
internal fun metadataToPublish(
    changes: List<TransactionMetadataCacheItem>,
    settings: TransactionMetadataSettings,
    saveAll: Boolean
): Map<TxId, TransactionMetadataCacheItem> = changes
    .sortedBy { it.id } // the order they were queued in
    .map { it.onlySaved(settings, saveAll) }
    .groupBy { it.txId }
    .mapValues { (_, items) -> items.reduce { item, newer -> item.updatedWith(newer) } }

private fun TransactionMetadataCacheItem.onlySaved(
    settings: TransactionMetadataSettings,
    saveAll: Boolean
): TransactionMetadataCacheItem {
    val rates = settings.shouldSaveExchangeRates(saveAll)
    val giftCards = settings.shouldSaveGiftcardInfo(saveAll)
    return TransactionMetadataCacheItem(
        cacheTimestamp = cacheTimestamp,
        txId = txId,
        sentTimestamp = sentTimestamp.takeIf { rates },
        taxCategory = taxCategory.takeIf { settings.shouldSaveTaxCategory(saveAll) },
        currencyCode = currencyCode.takeIf { rates },
        rate = rate.takeIf { rates },
        memo = memo.takeIf { settings.shouldSavePrivateMemos(saveAll) },
        service = service?.takeIf { settings.shouldSaveService(it, saveAll) },
        customIconUrl = customIconUrl.takeIf { giftCards },
        giftCardNumber = giftCardNumber.takeIf { giftCards },
        giftCardPin = giftCardPin.takeIf { giftCards },
        // blank and 0 mean unknown, and must not replace what was saved earlier
        merchantName = merchantName.takeIf { giftCards && !it.isNullOrEmpty() },
        originalPrice = originalPrice.takeIf { giftCards && it != 0.0 },
        barcodeValue = barcodeValue.takeIf { giftCards },
        barcodeFormat = barcodeFormat.takeIf { giftCards },
        merchantUrl = merchantUrl.takeIf { giftCards },
        order = order.takeIf { giftCards },
        giftCardChallenge = giftCardChallenge.takeIf { giftCards },
        index = index.takeIf { giftCards }
    )
}

private fun TransactionMetadataCacheItem.updatedWith(newer: TransactionMetadataCacheItem): TransactionMetadataCacheItem {
    // a rate means nothing without its currency: the two change together
    val rateSource = if (newer.rate != null && newer.currencyCode != null) newer else this
    return TransactionMetadataCacheItem(
        cacheTimestamp = cacheTimestamp,
        txId = txId,
        sentTimestamp = newer.sentTimestamp ?: sentTimestamp,
        taxCategory = newer.taxCategory ?: taxCategory,
        currencyCode = rateSource.currencyCode,
        rate = rateSource.rate,
        memo = newer.memo ?: memo,
        service = newer.service ?: service,
        customIconUrl = newer.customIconUrl ?: customIconUrl,
        giftCardNumber = newer.giftCardNumber ?: giftCardNumber,
        giftCardPin = newer.giftCardPin ?: giftCardPin,
        merchantName = newer.merchantName ?: merchantName,
        originalPrice = newer.originalPrice ?: originalPrice,
        barcodeValue = newer.barcodeValue ?: barcodeValue,
        barcodeFormat = newer.barcodeFormat ?: barcodeFormat,
        merchantUrl = newer.merchantUrl ?: merchantUrl,
        order = newer.order ?: order,
        giftCardChallenge = newer.giftCardChallenge ?: giftCardChallenge,
        index = newer.index ?: index
    )
}
