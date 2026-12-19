package de.schildbach.wallet.service.platform

import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.database.entity.TxMetadataField
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class TxMetadataFilterTest {
    private val id = TxId.of("test".toByteArray())
    private val mixed = TransactionMetadataCacheItem(
        10, id, sentTimestamp = 1, rate = "42.5", currencyCode = "USD", taxCategory = TaxCategory.Expense,
        memo = "", service = "merchant", customIconUrl = "icon", giftCardNumber = "fixture",
        giftCardPin = "pin", merchantName = "merchant", originalPrice = 1.5, barcodeValue = "barcode",
        barcodeFormat = "format", merchantUrl = "url", order = "order", giftCardChallenge = "challenge", index = 0
    )

    @Test
    fun allFilterCombinationsPartitionEveryFieldAndPreserveExplicitClears() {
        val fields = TxMetadataField.entries
        for (bits in 0 until (1 shl fields.size)) {
            val selected = fields.filterIndexed { index, _ -> bits and (1 shl index) != 0 }.toSet()
            val settings = TransactionMetadataSettings(
                savePrivateMemos = TxMetadataField.MEMO in selected,
                savePaymentCategory = TxMetadataField.SERVICE in selected,
                saveTaxCategory = TxMetadataField.TAX in selected,
                saveExchangeRates = TxMetadataField.EXCHANGE in selected,
                saveGiftcardInfo = TxMetadataField.GIFT_CARD in selected
            )
            assertEquals(selected, settings.publishFields(false))
            assertEquals(fields.toSet(), settings.publishFields(true))
            val sent = mixed.selectFields(selected)
            val held = mixed.selectFields(fields.toSet() - selected)
            assertFalse(held.selectFields(selected).hasQueuedFields())
            assertEquals(selected.isNotEmpty(), sent.hasQueuedFields())
            sent.mergeFields(held, fields.toSet())
            assertEquals(mixed, sent)
        }
        assertTrue(TransactionMetadataCacheItem(1, id, memo = "").hasQueuedFields())
        assertTrue(TransactionMetadataCacheItem(1, id, sentTimestamp = 10).hasQueuedFields())
    }

    @Test
    fun futureRequiresBothANewTransactionAndANewEditWhilePastKeepsAllRows() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.transactionMetadataCacheDao()
            suspend fun add(txTime: Long, editTime: Long, label: String) {
                val tx = TxId.of(label.toByteArray())
                db.transactionMetadataDao().insert(TransactionMetadata(
                    tx, txTime, Coin.ZERO, TransactionCategory.Sent
                ))
                dao.insertMemo(tx, label, editTime)
            }
            add(0, 130, "unknown")
            add(80, 90, "off")
            add(80, 140, "old")
            add(100, 150, "boundary")
            add(110, 90, "queued before opt-in")
            add(120, 160, "new")
            add(200, 210, "too recent")
            assertEquals(listOf("new"), dao.getCachedItemsBefore(200, 100).map { it.memo })
            assertTrue(dao.getCachedItemsBefore(200, Long.MAX_VALUE).isEmpty())
            assertEquals(7, dao.getCachedItemsBefore(300).size)
            assertEquals(7, dao.count())
        } finally {
            db.close()
        }
    }

    @Test
    fun confirmationAfterRestartOnlyConsumesSentFieldsAndPreservesLaterEdits() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.transactionMetadataCacheDao()
            dao.insert(mixed)
            dao.insertService(id, "newer service", 11)
            dao.insertMemo(id, "held", 12)
            val before = dao.load()
            val config = mockk<DashPayConfig>(relaxed = true)
            val key = stringPreferencesKey("pending_txmetadata_create_test")
            val entry = slot<String>()
            coEvery { config.set(key, capture(entry)) } returns Unit
            coEvery { config.getPreservingErrors(key) } answers { entry.captured }
            val sent = setOf(TxMetadataField.SERVICE, TxMetadataField.EXCHANGE)
            TxMetadataPublishJournal(config, "test").record(byteArrayOf(1), before.take(2), sent)
            assertFalse(entry.captured.contains("merchant"))
            assertFalse(entry.captured.contains("fixture"))
            val restarted = TxMetadataPublishJournal(config, "test")
            assertFalse(restarted.reconcile(dao) { false })
            assertEquals(before, dao.load())
            dao.insertMemo(id, "newer", 13)
            val later = dao.load().last()
            val expected = listOf(
                mixed.copy(service = null, sentTimestamp = null, currencyCode = null, rate = null),
                before.last(), later
            )
            // Simulate dying after Room committed the acknowledgement but before the journal cleared.
            repeat(2) {
                assertTrue(restarted.reconcile(dao) { true })
                assertEquals(expected, dao.load())
                assertEquals(listOf(before.first().id, before.last().id, later.id), dao.load().map { it.id })
            }
            val snapshot = dao.load().associate { it.id to it.cacheTimestamp }
            dao.insert(later.copy(cacheTimestamp = 14).also { it.id = later.id })
            dao.acknowledgeSnapshot(snapshot, TxMetadataField.entries.toSet())
            assertEquals(14L, dao.load().single().cacheTimestamp)
        } finally {
            db.close()
        }
    }
}
