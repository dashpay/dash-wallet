package de.schildbach.wallet.service.platform

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDocument
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class TxMetadataRestoreTest {
    @Test
    fun failedFetchRetriesAndConcurrentRefreshUsesTheCompletedScan() = runBlocking {
        val config = mockk<DashPayConfig>()
        var complete = false
        coEvery { config.getPreservingErrors<Boolean>(any()) } answers { complete }
        coEvery { config.set(any(), true) } answers { complete = true }
        val documents = mockk<TransactionMetadataDocumentDao>()
        coEvery { documents.countAllRequests() } returns 1
        coEvery { documents.getLastTimestamp() } returns 100L
        val restore = TxMetadataRestore(mockk(), mockk(), documents)
        val held = SdkTxMetadataDocument("held", 100L, 100L, 1, 2, byteArrayOf())
        val id = TxId.of("held".toByteArray())
        coEvery { documents.importedTxIds(held.id) } returns listOf(id)
        val response = mapOf(held to listOf(TxMetadataItem(id.bytes.reversedArray(), memo = "held")))
        val requests = mutableListOf<Long>()
        try {
            restore.restore("owner", config) { since ->
                requests += since
                throw IOException("page unavailable")
            }
            fail("Failed page must abort the scan")
        } catch (_: IOException) {
            assertFalse(complete)
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val retry = async {
            restore.restore("owner", config) { since ->
                requests += since
                entered.complete(Unit)
                release.await()
                response
            }
        }
        entered.await()
        val refresh = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            restore.restore("owner", config) { since ->
                requests += since
                response
            }
        }
        release.complete(Unit)
        retry.await()
        refresh.await()
        assertEquals(listOf(0L, 0L, 100L), requests)
        assertTrue(complete)
    }

    @Test
    fun cancellationBeforeLastRecordRollsBackOnlyThatDocument() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val config = mockk<DashPayConfig>()
            var complete = false
            coEvery { config.getPreservingErrors<Boolean>(any()) } answers { complete }
            coEvery { config.set(any(), true) } answers { complete = true }
            val documents = db.transactionMetadataDocumentDao()
            val metadata = db.transactionMetadataDao()
            val cards = db.giftCardDao()
            val icons = mutableListOf<TxId>()
            val provider = object : TransactionMetadataProvider by mockk<TransactionMetadataProvider>() {
                override suspend fun <T> withBatchedImport(txIds: Collection<TxId>, block: suspend () -> T): T {
                    assertFalse(db.inTransaction())
                    return block()
                }

                override suspend fun syncPlatformMetadata(
                    txId: TxId, metadata: TransactionMetadata, giftCard: GiftCard?, fillMissingOnly: Boolean
                ) {
                    db.transactionMetadataDao().insert(metadata)
                    cards.insertGiftCard(checkNotNull(giftCard))
                }

                override fun fetchPlatformIcon(txId: TxId, iconUrl: String) {
                    assertFalse(db.inTransaction())
                    icons += txId
                }
            }
            val failing = object : TransactionMetadataDocumentDao by documents {
                override suspend fun insert(transactionMetadata: TransactionMetadataDocument) {
                    if (transactionMetadata.memo == "last") throw CancellationException("stop before final record")
                    documents.insert(transactionMetadata)
                }
            }
            fun doc(time: Long) = SdkTxMetadataDocument("doc-$time", time, time, 1, 1, byteArrayOf())
            fun item(n: Int, memo: String) = TxMetadataItem(ByteArray(32) { n.toByte() }, memo = memo,
                merchantName = "merchant", customIconUrl = "https://example.test/$n")
            val fixtures = linkedMapOf(doc(10) to listOf(item(1, "committed")),
                doc(20) to listOf(item(2, "first"), item(3, "last")))
            val ids = fixtures.values.flatten().map { TxId(it.txId.reversedArray()) }
            try {
                TxMetadataRestore(provider, db.transactionMetadataCacheDao(), failing).restore("owner", config) { fixtures }
                fail("Cancellation did not propagate")
            } catch (e: CancellationException) {
                assertEquals("stop before final record", e.message)
            }
            assertFalse(complete)
            assertEquals(10L, documents.getLastTimestamp())
            assertEquals(listOf(ids.first()), documents.load().map { it.txId })
            assertEquals(listOf(ids.first()), metadata.load().map { it.txId })
            assertEquals(listOf(ids.first()), icons)
            for (txId in ids.drop(1)) assertTrue(cards.getCardForTransaction(txId.bytes).isEmpty())

            val restore = TxMetadataRestore(provider, db.transactionMetadataCacheDao(), documents)
            restore.restore("owner", config) { since ->
                assertEquals(0L, since)
                fixtures
            }
            assertTrue(complete)
            restore.restore("owner", config) { since ->
                assertEquals(20L, since)
                fixtures.filterKeys { it.updatedAt >= since }
            }
            assertEquals(ids, icons)
            assertEquals(3, documents.countAllRequests())
            assertEquals(ids.toSet(), metadata.load().map { it.txId }.toSet())
            for (txId in ids) assertEquals(1, cards.getCardForTransaction(txId.bytes).size)
        } finally {
            db.close()
        }
    }
}
