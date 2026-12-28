package de.schildbach.wallet.service.platform

import com.google.zxing.BarcodeFormat
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataWorker
import org.dash.wallet.common.data.PresentableTxMetadata
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GiftCardResponse
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.piggycards.model.OrderGiftCard
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.ui.dashspend.giftCardSupportReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TxMetadataDiagnosticsTest {
    @Test
    fun formattingRowsAndCardsNeverSerializesTheirContents() {
        val tx = TxId(ByteArray(32) { 45 })
        val row = TransactionMetadata(
            tx, 123456L, Coin.ZERO, TransactionCategory.Invalid, TaxCategory.Expense,
            "USD", "357.813", "private memo", "private service"
        )
        val card = GiftCard(
            tx, "merchant", 88.13, "0055512345678", "08654", "barcode", BarcodeFormat.QR_CODE,
            "https://invalid/claim", "order", 3, "challenge"
        )
        val document = TransactionMetadataDocument(
            "doc", 123456L, tx, row.timestamp, row.taxCategory, row.currencyCode, 357.813, row.memo, row.service,
            "icon", card.number, card.pin, card.merchantName, card.price, card.barcodeValue,
            card.barcodeFormat?.name, card.merchantUrl, card.note, card.redeemUrlChallenge, card.index
        )
        val values = listOf(
            row, card, document, TransactionMetadataCacheItem(row, card, "icon"),
            PresentableTxMetadata(tx, row.memo, row.service),
            GiftCardResponse("order", "fulfilled", cardNumber = card.number, cardPin = card.pin),
            OrderGiftCard("merchant", card.number, card.pin, "barcode", "fulfilled", "claim", "answer")
        )
        values.forEach {
            assertTrue("Unexpected diagnostic fields in " + it.javaClass.simpleName,
                it.toString() == it.javaClass.simpleName + "(redacted)")
        }
    }

    @Test
    fun reportsAndWorkManagerCannotEchoAnErrorBodyOrNestedCause() {
        val raw = "memo-newline\ncard=0055512345678 pin=08654"
        val error = CTXSpendException(raw, raw, 422, raw, IllegalArgumentException(raw)).apply {
            giftCardResponse = GiftCardInfo(raw, merchantName = raw, cardNumber = raw, cardPin = raw, barcodeUrl = raw)
            txId = raw
        }
        assertEquals("DashSpend error (code=422)", error.toString())
        assertEquals("GiftCardInfo(status=UNPAID)", error.giftCardResponse.toString())
        assertEquals(
            "DashSpend issue report\nHTTP status 422\nGift card status UNPAID\nFailure type IllegalArgumentException\n",
            giftCardSupportReport(error)
        )
        assertEquals("Transaction metadata upload failed (CTXSpendException)",
            PublishTransactionMetadataWorker.failureMessage(error))
    }
}
