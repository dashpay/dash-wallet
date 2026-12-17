package de.schildbach.wallet.service.platform

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Phase
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Result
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
import org.dash.wallet.txmetadata.TxMetadataItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class TxMetadataRestoreTest {
    private val checkpoint = longPreferencesKey("tx_metadata_restore_v2_owner")
    private val retryKey = stringSetPreferencesKey("tx_metadata_unreadable_owner")
    private val prefs = mutablePreferencesOf()
    private val config = mockk<DashPayConfig> {
        coEvery { getPreservingErrors<Any>(any()) } answers { prefs[firstArg<Preferences.Key<Any>>()] }
        coEvery { set(retryKey, any()) } answers { prefs[retryKey] = secondArg() }
        coEvery { editPreferences(any()) } answers { firstArg<(MutablePreferences) -> Unit>()(prefs) }
    }

    @Test
    fun failedFetchRetriesAndConcurrentRefreshUsesTheCompletedScan() = runBlocking {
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
            restore.restore("owner", config) { since, _ ->
                requests += since
                throw IOException("page unavailable")
            }
            fail("Failed page must abort the scan")
        } catch (_: IOException) {
            assertNull(prefs[checkpoint])
        }
        assertEquals(Result.FAILED, restore.status.value.result)
        assertEquals(Phase.FETCHING, restore.status.value.phase)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val retry = async {
            restore.restore("owner", config) { since, _ ->
                requests += since
                entered.complete(Unit)
                release.await()
                response
            }
        }
        entered.await()
        assertNull(restore.status.value.result)
        val refresh = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            restore.restore("owner", config) { since, _ ->
                requests += since
                response
            }
        }
        release.complete(Unit)
        retry.await()
        refresh.await()
        assertEquals(listOf(0L, 0L, 100L), requests)
        assertEquals(Result.COMPLETE, restore.status.value.result)
        assertEquals(0, restore.status.value.applied)
        assertNotNull(prefs[checkpoint])
    }

    @Test
    fun failedIncrementalPageReplacesPriorSuccessAndKeepsTheOverlapForRetry() = runBlocking {
        prefs[checkpoint] = 0L
        val documents = mockk<TransactionMetadataDocumentDao>()
        val latest = System.currentTimeMillis() - 1000
        coEvery { documents.countAllRequests() } returns 1
        coEvery { documents.getLastTimestamp() } returns latest
        val restore = TxMetadataRestore(mockk(), mockk(), documents)
        val bounds = mutableListOf<Long>()
        suspend fun sweep(fail: Boolean) = restore.restore("owner", config) { since, progress ->
            bounds += since
            assertNull(restore.status.value.result)
            if (fail) {
                progress.pageFetched(100, 0, last = false)
                throw IOException("second page")
            }
            emptyMap()
        }
        sweep(false)
        assertEquals(Result.COMPLETE, restore.status.value.result)
        assertTrue(runCatching { sweep(true) }.exceptionOrNull() is IOException)
        assertEquals(Result.FAILED, restore.status.value.result)
        assertEquals(100, restore.status.value.fetched)
        assertEquals(0, restore.status.value.applied)
        sweep(false)
        assertEquals(List(3) { latest - 600_000L }, bounds)
        assertEquals(Result.COMPLETE, restore.status.value.result)
        assertEquals(0, restore.status.value.fetched)
    }

    @Test
    fun incompleteDocumentsAndFailedCheckpointAreNeverSuccessful() = runBlocking {
        val documents = mockk<TransactionMetadataDocumentDao>()
        coEvery { documents.countAllRequests() } returns 0
        val restore = TxMetadataRestore(mockk(), mockk(), documents)
        val failure = IOException("could not record completion")
        coEvery { config.editPreferences(any()) } throws failure
        val result = runCatching { restore.restore("owner", config) { _, _ -> emptyMap() } }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(Phase.FINALIZING, restore.status.value.phase)
        assertEquals(Result.FAILED, restore.status.value.result)

        coEvery { config.editPreferences(any()) } answers { firstArg<(MutablePreferences) -> Unit>()(prefs) }
        restore.restore("owner", config) { _, progress ->
            progress.unreadableIds += setOf("bad-payload", "bad-envelope")
            progress.pageFetched(2, 1, last = true)
            progress.documentChecked(readable = false)
            emptyMap()
        }
        assertEquals(Result.INCOMPLETE, restore.status.value.result)
        assertEquals(2, restore.status.value.fetched)
        assertEquals(2, restore.status.value.skipped)
        assertEquals(0, restore.status.value.applied)
    }

    @Test
    fun unreadableOnlyHistoryKeepsItsWindowAndRetryIdsAcrossRestarts() = runBlocking {
        val documents = mockk<TransactionMetadataDocumentDao>()
        coEvery { documents.countAllRequests() } returns 0
        suspend fun sweep(owner: String, expected: Long, ids: Set<String>) {
            val restore = TxMetadataRestore(mockk(), mockk(), documents)
            restore.restore(owner, config) { since, progress ->
                assertEquals(expected, since)
                assertEquals(ids, progress.retryIds)
                if (owner == "owner") {
                    progress.observeTimestamp(12345L)
                    progress.unreadableIds += "bad"
                    progress.pageFetched(1, 1, last = true)
                }
                emptyMap()
            }
            assertEquals(if (owner == "owner") Result.INCOMPLETE else Result.COMPLETE, restore.status.value.result)
        }
        sweep("owner", 0L, emptySet())
        sweep("other", 0L, emptySet())
        repeat(3) { sweep("owner", 12345L, setOf("bad")) }
        assertEquals(setOf("bad"), prefs[retryKey])
    }

    @Test
    fun failedJournalWritePreventsImportAndFailedCheckpointRetainsRecoveredId() = runBlocking {
        val documents = mockk<TransactionMetadataDocumentDao>()
        coEvery { documents.countAllRequests() } returns 1
        coEvery { documents.getLastTimestamp() } returns 100L
        val restore = TxMetadataRestore(mockk(), mockk(), documents)
        val doc = SdkTxMetadataDocument("old", null, 1L, 1, 1, byteArrayOf())
        prefs[checkpoint] = 100L
        val failure = IOException("write failed")
        coEvery { config.set(retryKey, any()) } throws failure
        val result = runCatching {
            restore.restore("owner", config) { _, progress ->
                progress.unreadableIds += "bad"
                mapOf(doc to emptyList())
            }
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(100L, prefs[checkpoint])
        assertNull(prefs[retryKey])
        prefs[retryKey] = setOf(doc.id)
        coEvery { documents.importedTxIds(doc.id) } returns emptyList()
        coEvery { config.editPreferences(any()) } throws failure
        val failed = runCatching {
            restore.restore("owner", config) { _, _ -> mapOf(doc to emptyList()) }
        }
        assertSame(failure, failed.exceptionOrNull())
        assertEquals(setOf(doc.id), prefs[retryKey])
        assertEquals(Result.FAILED, restore.status.value.result)
    }

    @Test
    fun cancellationBeforeLastRecordRollsBackOnlyThatDocument() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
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
            // A prior unreadable document becomes decodable, then its transaction is interrupted.
            prefs[retryKey] = setOf("doc-20")
            val interrupted = TxMetadataRestore(provider, db.transactionMetadataCacheDao(), failing)
            try {
                interrupted.restore("owner", config) { _, _ -> fixtures }
                fail("Cancellation did not propagate")
            } catch (e: CancellationException) {
                assertEquals("stop before final record", e.message)
            }
            assertNull(prefs[checkpoint])
            assertEquals(setOf("doc-20"), prefs[retryKey])
            assertEquals(Result.CANCELLED, interrupted.status.value.result)
            assertEquals(1, interrupted.status.value.applied)
            assertEquals(2, interrupted.status.value.pending)
            interrupted.resetStatus()
            assertEquals(TxMetadataRestoreStatus(), interrupted.status.value)
            assertEquals(10L, documents.getLastTimestamp())
            assertEquals(listOf(ids.first()), documents.load().map { it.txId })
            assertEquals(listOf(ids.first()), metadata.load().map { it.txId })
            assertEquals(listOf(ids.first()), icons)
            for (txId in ids.drop(1)) assertTrue(cards.getCardForTransaction(txId.bytes).isEmpty())

            val restore = TxMetadataRestore(provider, db.transactionMetadataCacheDao(), documents)
            restore.restore("owner", config) { since, progress ->
                assertEquals(0L, since)
                assertEquals(setOf("doc-20"), progress.retryIds)
                fixtures
            }
            assertEquals(Result.COMPLETE, restore.status.value.result)
            assertNull(prefs[retryKey])
            assertNotNull(prefs[checkpoint])
            restore.restore("owner", config) { since, _ ->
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
