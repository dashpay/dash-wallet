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

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TxMetadataToPublishTest {
    private val txId = TxId.wrap("ab".repeat(32))
    private val nothing = TransactionMetadataSettings(
        savePaymentCategory = false,
        saveTaxCategory = false,
        saveExchangeRates = false,
        savePrivateMemos = false,
        saveGiftcardInfo = false
    )
    private val full = TransactionMetadataCacheItem(
        cacheTimestamp = 1,
        txId = txId,
        sentTimestamp = 2,
        taxCategory = TaxCategory.Expense,
        currencyCode = "USD",
        rate = "30",
        memo = "memo",
        service = ServiceName.CardsRelay,
        customIconUrl = "icon",
        giftCardNumber = "1234",
        giftCardPin = "99",
        merchantName = "Acme",
        originalPrice = 10.0,
        barcodeValue = "b",
        barcodeFormat = "QR_CODE",
        merchantUrl = "url",
        order = "order-1",
        giftCardChallenge = "c",
        index = 0
    )

    private fun publish(settings: TransactionMetadataSettings, vararg items: TransactionMetadataCacheItem) =
        metadataToPublish(items.toList(), settings, saveAll = false).getValue(txId)

    @Test
    fun `the only change of a transaction publishes nothing the user turned off`() {
        assertTrue(publish(nothing, full).isEmpty())
        // the sent time goes with the rate it belongs to
        assertNull(publish(nothing, full).sentTimestamp)
    }

    @Test
    fun `each setting saves its own fields, from the first change on`() {
        val memo = publish(nothing.copy(savePrivateMemos = true), full)
        assertEquals(TransactionMetadataCacheItem(cacheTimestamp = 1, txId = txId, memo = "memo"), memo)

        val categories = publish(nothing.copy(savePaymentCategory = true), full)
        assertEquals(ServiceName.CardsRelay, categories.service)
        assertNull(categories.giftCardNumber)
        assertNull(categories.giftCardPin)

        // a gift card is saved with its provider
        val giftCards = publish(nothing.copy(saveGiftcardInfo = true), full)
        assertEquals(
            full.copy(sentTimestamp = null, taxCategory = null, currencyCode = null, rate = null, memo = null),
            giftCards
        )
    }

    @Test
    fun `saveAll saves every field`() {
        assertEquals(full, metadataToPublish(listOf(full), nothing, saveAll = true).getValue(txId))
    }

    @Test
    fun `later changes replace earlier ones, field by field, in the order they were queued`() {
        val first = TransactionMetadataCacheItem(1, txId, memo = "old", merchantName = "Acme").apply { id = 1 }
        val second = TransactionMetadataCacheItem(2, txId, memo = "new", rate = "30").apply { id = 2 }

        val item = publish(TransactionMetadataSettings(), second, first)

        assertEquals("new", item.memo)
        assertEquals("Acme", item.merchantName)
        // a rate without its currency replaces nothing
        assertNull(item.rate)
        assertFalse(item.isEmpty())
        // the queued changes themselves are left as they were
        assertEquals("old", first.memo)
    }

    @Test
    fun `a rate that changed since it was saved is published with its currency, after another change`() {
        val memo = TransactionMetadataCacheItem(1, txId, memo = "memo").apply { id = 1 }
        val change = (full.copy(rate = "31") - full).apply { id = 2 }
        assertEquals("USD", change.currencyCode)

        val item = publish(TransactionMetadataSettings(), memo, change)

        assertEquals("31", item.rate)
        assertEquals("USD", item.currencyCode)
        // nothing changed: nothing to publish
        assertTrue((full - full).isEmpty())
    }

    @Test
    fun `an unknown name or price is never published, not even with saveAll`() {
        val saved = full.copy().apply { id = 1 }
        val unknown = TransactionMetadataCacheItem(2, txId, merchantName = "", originalPrice = 0.0, order = "order-2")
            .apply { id = 2 }

        val item = metadataToPublish(listOf(saved, unknown), nothing, saveAll = true).getValue(txId)

        assertEquals("Acme", item.merchantName)
        assertEquals(10.0, item.originalPrice)
        assertEquals("order-2", item.order)

        // nor taken from a saved card that lacks them
        val metadata = TransactionMetadata(txId, 1, Coin.ZERO, TransactionCategory.Sent)
        val past = TransactionMetadataCacheItem(metadata, GiftCard(txId, note = "order-1"))
        assertNull(past.merchantName)
        assertNull(past.originalPrice)
        assertEquals("order-1", past.order)
    }

    @Test
    fun `transactions are kept apart`() {
        val other = TxId.wrap("cd".repeat(32))
        val items = metadataToPublish(
            listOf(full, TransactionMetadataCacheItem(1, other, memo = "other")),
            TransactionMetadataSettings(),
            saveAll = false
        )
        assertEquals(setOf(txId, other), items.keys)
        assertEquals("other", items.getValue(other).memo)
    }

    @Test
    fun `the log text of metadata has nothing that redeems a card, and no memo`() {
        val txId = org.dash.wallet.common.data.TxId.wrap("ab".repeat(32))
        val secrets = listOf("secret-number", "secret-pin", "secret-barcode", "secret-url", "secret-code", "secret-memo")
        val item = TransactionMetadataCacheItem(
            1L, txId, memo = "secret-memo", giftCardNumber = "secret-number", giftCardPin = "secret-pin",
            merchantName = "Acme", barcodeValue = "secret-barcode", merchantUrl = "secret-url",
            order = "order-1", giftCardChallenge = "secret-code"
        )
        val document = de.schildbach.wallet.database.entity.TransactionMetadataDocument(
            "id", 1L, txId, memo = "secret-memo", giftCardNumber = "secret-number", giftCardPin = "secret-pin",
            merchantName = "Acme", barcodeValue = "secret-barcode", merchantUrl = "secret-url",
            order = "order-1", giftCardChallenge = "secret-code"
        )

        val metadata = org.dash.wallet.common.data.entity.TransactionMetadata(
            txId, 1L, org.dash.wallet.common.money.Coin.COIN,
            org.dash.wallet.common.transactions.TransactionCategory.Sent, memo = "secret-memo", service = "ctx"
        )
        assertEquals(false, "secret-memo" in metadata.toString())
        assertEquals(true, "$txId" in metadata.toString() && "service=ctx" in metadata.toString())

        listOf(item.toString(), document.toString()).forEach { text ->
            assertEquals(emptyList<String>(), secrets.filter { it in text })
            // still useful for support
            assertEquals(true, "Acme" in text && "order-1" in text && "$txId" in text)
        }
    }
}
