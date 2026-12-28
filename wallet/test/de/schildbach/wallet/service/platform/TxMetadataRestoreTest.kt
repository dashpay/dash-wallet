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
import de.schildbach.wallet.service.platform.sdk.readTxMetadataPages
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.service.WalletTransactionMetadataProvider
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.IconBitmap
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
        coEvery { documents.repairIgnoredMemoClears() } returns 0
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
        coEvery { documents.repairIgnoredMemoClears() } returns 0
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
        coEvery { documents.repairIgnoredMemoClears() } returns 0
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
        coEvery { documents.repairIgnoredMemoClears() } returns 0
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
        coEvery { documents.repairIgnoredMemoClears() } returns 0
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
    fun pointRecoveryPreservesPageOrderBeforeImportingTiedEdits() = runBlocking {
        verifyTiedRetry(sameSweep = true)
    }

    @Test
    fun earlierTieRecoveredAfterRestartCannotUndoAlreadyImportedClear() = runBlocking {
        verifyTiedRetry()
    }

    @Test
    fun earlierTieRecoveredOutsideWindowCannotUndoAlreadyImportedClear() = runBlocking {
        verifyTiedRetry(outsideWindow = true)
    }

    @Test
    fun legacyJournalWithoutCursorOrderPreservesAlreadyImportedClear() = runBlocking {
        verifyTiedRetry(outsideWindow = true, legacyJournal = true)
    }

    @Test
    fun laterTieRecoveredOutsideWindowReplacesEarlierRemoteMemo() = runBlocking {
        verifyTiedRetry(outsideWindow = true, recoverFirst = false)
    }

    @Test
    fun recoveredSuccessorPreservesNewerServiceAndLocalGiftCardEdits() = runBlocking {
        verifyTiedRetry(outsideWindow = true, recoverFirst = false, newerEdits = true)
    }

    @Test
    fun laterTieRecoveredAfterLocalEditPreservesTheQueuedMemo() = runBlocking {
        verifyTiedRetry(outsideWindow = true, recoverFirst = false, localEdit = true)
    }

    private suspend fun verifyTiedRetry(
        sameSweep: Boolean = false, outsideWindow: Boolean = false, recoverFirst: Boolean = true,
        localEdit: Boolean = false, legacyJournal: Boolean = false, newerEdits: Boolean = false
    ) {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val rows = db.transactionMetadataDao()
            val docs = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val provider = WalletTransactionMetadataProvider(
                rows, db.addressMetadataDao(), db.iconBitmapDao(), mockk { every { wallet } returns null },
                db.giftCardDao(), db.transactionRecordsDao(), db.swapOrderDao(), queue, docs, config, mockk()
            )
            val tx = TxId.of("tied".toByteArray())
            val firstIcon = "https://example.test/first"
            val lastIcon = "https://example.test/last"
            val requests = mutableListOf<String>()
            val recording = object : TransactionMetadataProvider by provider {
                override fun fetchPlatformIcon(txId: TxId, iconUrl: String) {
                    assertFalse(db.inTransaction())
                    requests += iconUrl
                }
            }
            rows.insert(TransactionMetadata(tx, 1, Coin.ZERO, TransactionCategory.Sent))
            val owner = org.bitcoinj.core.Base58.encode(ByteArray(32) { 42 })
            val first = "zFirst"
            val last = "aLast"
            val missing = if (recoverFirst) first else last
            val orderKey = stringSetPreferencesKey("tx_metadata_retry_order_owner")
            val expected = if (recoverFirst) "" else "replacement"
            fun row(id: String, time: Long, payload: String) =
                """{"${'$'}id":"$id","${'$'}ownerId":"$owner","${'$'}updatedAt":$time,"keyIndex":1,"encryptionKeyIndex":2,"encryptedMetadata":"$payload"}"""
            val tied = listOf(first, last).map { row(it, 100, if (it == missing) "!!" else "AQ==") }
            val newer = row("newer", 200, "AQ==")
            val reads = mutableListOf<String>()
            suspend fun sweep() {
                val restore = TxMetadataRestore(recording, queue, docs)
                restore.restore("owner", config) { since, progress ->
                    val data = readTxMetadataPages(owner, since, progress, fetchById = {
                        reads += it
                        row(it, 100, "AQ==")
                    }) { _, _, _, _ ->
                        val page = if (since > 100) listOf(newer) else if (outsideWindow) tied + newer else tied
                        """{"documents":[${page.joinToString()}]}"""
                    }
                    data.associateWith { doc ->
                        val memo = when (doc.id) {
                            first -> "original"
                            last -> expected
                            else -> null
                        }
                        val bytes = tx.bytes.reversedArray()
                        val item = when (doc.id) {
                            first -> TxMetadataItem(
                                bytes, memo = memo, service = "first", taxCategory = "income",
                                exchangeRate = 10.0, currencyCode = "USD", merchantName = "first",
                                giftCardNumber = "first", giftCardPin = "first", originalPrice = 10.0,
                                customIconUrl = firstIcon
                            )
                            last -> TxMetadataItem(
                                bytes, memo = memo, service = "last", taxCategory = "expense",
                                exchangeRate = 12.0, currencyCode = "EUR", merchantName = "last",
                                giftCardNumber = "last", giftCardPin = "last", originalPrice = 12.0,
                                customIconUrl = lastIcon
                            )
                            else -> TxMetadataItem(bytes, service = if (newerEdits) "first" else null, timestamp = 900)
                        }
                        listOf(item)
                    }
                }
            }
            if (sameSweep) {
                prefs[retryKey] = setOf(missing)
            } else {
                sweep()
                assertEquals(setOf(missing), prefs[retryKey])
                assertFalse(prefs[orderKey].isNullOrEmpty())
                if (legacyJournal) prefs.remove(orderKey)
                assertEquals(if (recoverFirst) expected else "original", rows.load(tx)?.memo)
                assertEquals(if (recoverFirst) lastIcon else firstIcon, requests.single())
                val visibleUrl = if (newerEdits) "https://example.test/local" else requests.single()
                val visibleId = TxId.of(visibleUrl.toByteArray())
                db.iconBitmapDao().addBitmap(IconBitmap(visibleId, byteArrayOf(1), visibleUrl, 1, 1))
                rows.updateIconId(tx, visibleId)
                requests.clear()
                if (newerEdits) {
                    val cards = db.giftCardDao()
                    cards.updateGiftCard(cards.getCardForTransaction(tx.bytes).single().copy(pin = "local"))
                }
                if (localEdit) {
                    rows.updateMemo(tx, "mine")
                    queue.insertMemo(tx, "mine", 300)
                }
            }
            sweep()
            assertEquals(listOf(missing), reads)
            val expectedIcons = when {
                sameSweep -> listOf(firstIcon, lastIcon)
                recoverFirst || newerEdits -> emptyList()
                else -> listOf(lastIcon)
            }
            assertEquals(expectedIcons, requests)
            assertEquals(lastIcon, docs.getTransactionIconUrl(tx))
            if (lastIcon in requests) {
                val newestId = TxId.of(lastIcon.toByteArray())
                val staleId = TxId.of(firstIcon.toByteArray())
                assertEquals(1, docs.attachPlatformIconIfCurrent(tx, lastIcon, newestId))
                assertEquals(0, docs.attachPlatformIconIfCurrent(tx, firstIcon, staleId))
                assertEquals(newestId, rows.load(tx)?.customIconId)
            }
            assertNull(prefs[retryKey])
            assertNull(prefs[orderKey])
            assertEquals(if (localEdit) "mine" else expected, rows.load(tx)?.memo)
            assertEquals(expected, docs.getTransactionMemo(tx))
            val restored = checkNotNull(rows.load(tx))
            assertEquals(if (newerEdits) "first" else "last", restored.service)
            assertEquals(restored.service, docs.getTransactionService(tx))
            assertEquals("last", docs.getGiftCardNumber(tx))
            assertEquals("last", docs.getGiftCardPin(tx))
            assertEquals(TaxCategory.Expense, restored.taxCategory)
            assertEquals("12.0", restored.rate)
            assertEquals("EUR", restored.currencyCode)
            val card = db.giftCardDao().getCardForTransaction(tx.bytes).single()
            assertEquals("last", card.merchantName)
            assertEquals("last", card.number)
            assertEquals(if (newerEdits) "local" else "last", card.pin)
            assertEquals(12.0, card.price, 0.0)
            if (outsideWindow) assertEquals(900L, restored.timestamp)
            assertEquals(1, docs.count(first))
            assertEquals(1, docs.count(last))
            if (localEdit) {
                assertEquals("mine", queue.load().single().memo)
            } else {
                assertTrue(queue.load().isEmpty())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun historicalSweepKeepsNewerMemoClearWhenOlderNoteIsImportedLast() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val rows = db.transactionMetadataDao()
            val docs = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val provider = WalletTransactionMetadataProvider(
                rows, db.addressMetadataDao(), db.iconBitmapDao(), mockk { every { wallet } returns null },
                db.giftCardDao(), db.transactionRecordsDao(), db.swapOrderDao(), queue, docs, config, mockk()
            )
            val restore = TxMetadataRestore(provider, queue, docs)
            val id = TxId.of("historical".toByteArray())
            rows.insert(TransactionMetadata(id, 1, Coin.ZERO, TransactionCategory.Sent))
            // A prior import puts both missing documents behind the incremental window.
            docs.insert(TransactionMetadataDocument("recent", 200, id, service = "control"))
            val note = SdkTxMetadataDocument("note", 115, 115, 1, 1, byteArrayOf())
            val clear = SdkTxMetadataDocument("clear", 120, 120, 1, 1, byteArrayOf())
            restore.restore("owner", config) { since, _ ->
                assertEquals(0L, since)
                // Search returns ascending timestamps. Historical import visits the clear first.
                linkedMapOf(
                    note to listOf(TxMetadataItem(id.bytes.reversedArray(), memo = "old")),
                    clear to listOf(TxMetadataItem(id.bytes.reversedArray(), memo = ""))
                )
            }
            assertEquals(2, restore.status.value.applied)
            assertEquals(1, docs.count(note.id))
            assertEquals(1, docs.count(clear.id))
            assertEquals(120L, docs.lastMemoTimestamp(id))
            assertEquals("", docs.getTransactionMemo(id))
            assertEquals("", rows.load(id)?.memo)
            assertTrue(queue.load().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun clearedMemoSurvivesRefreshAndOnlyANewerEditCanReplaceIt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val rows = db.transactionMetadataDao()
            val docs = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val provider = WalletTransactionMetadataProvider(
                rows, db.addressMetadataDao(), db.iconBitmapDao(), mockk { every { wallet } returns null },
                db.giftCardDao(), db.transactionRecordsDao(), db.swapOrderDao(), queue, docs, config, mockk()
            )
            val restore = TxMetadataRestore(provider, queue, docs)
            val id = TxId.of("edited".toByteArray())
            rows.insert(TransactionMetadata(id, 1, Coin.ZERO, TransactionCategory.Sent))
            suspend fun receive(t: Long, value: String?) {
                val doc = SdkTxMetadataDocument("memo-$t", t, t, 1, 1, byteArrayOf())
                restore.restore("owner", config) { _, _ ->
                    mapOf(doc to listOf(TxMetadataItem(id.bytes.reversedArray(), memo = value, service = "control")))
                }
            }
            receive(100, "old")
            receive(110, null)
            assertEquals("old", rows.load(id)?.memo)
            receive(120, "")
            assertEquals("", docs.getTransactionMemo(id))
            assertEquals("", rows.load(id)?.memo)
            receive(130, null)
            receive(115, "late old note")
            receive(120, "")
            assertEquals("", rows.load(id)?.memo)
            assertEquals("control", rows.load(id)?.service)
            val legacy = mockk<org.bitcoinj.core.Transaction> {
                every { txId } returns org.bitcoinj.core.Sha256Hash.wrap(id.bytes)
                every { exchangeRate } returns null
                every { memo } returns "old"
            }
            provider.syncTransaction(legacy)
            assertEquals("", rows.load(id)?.memo)
            assertTrue(queue.load().isEmpty())
            receive(140, "replacement")
            assertEquals("replacement", rows.load(id)?.memo)
            receive(200, null)
            receive(145, "") // Point retry behind the watermark, newer than the last memo.
            assertEquals("", rows.load(id)?.memo)
            rows.updateMemo(id, "local")
            queue.insertMemo(id, "local", 160L)
            receive(150, "")
            assertEquals("local", rows.load(id)?.memo)
            assertEquals("local", queue.load().single().memo)
            assertEquals("", docs.getTransactionMemo(id))
        } finally {
            db.close()
        }
    }

    @Test
    fun missingRateRepairLeavesRealRatesAndPendingEditsAlone() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val rows = db.transactionMetadataDao()
            val queue = db.transactionMetadataCacheDao()
            val docs = db.transactionMetadataDocumentDao()
            val bad = TransactionMetadata(TxId.of(byteArrayOf(1)), 42, Coin.ZERO, TransactionCategory.Sent,
                rate = "null", memo = "local")
            val absent = bad.copy(txId = TxId.of(byteArrayOf(2)), rate = null)
            val real = bad.copy(txId = TxId.of(byteArrayOf(3)), rate = "0.0001", currencyCode = "USD")
            listOf(bad, absent, real).forEach { rows.insert(it) }
            queue.insertMemo(bad.txId, "local", 50)
            val pending = queue.load()
            assertEquals(1, docs.repairMissingRates())
            assertEquals(0, docs.repairMissingRates())
            assertEquals(bad.copy(rate = null), rows.load(bad.txId))
            assertEquals(absent, rows.load(absent.txId))
            assertEquals(real, rows.load(real.txId))
            assertEquals(pending, queue.load())
        } finally {
            db.close()
        }
    }

    @Test
    fun upgradeRepairsOnlyKnownStaleMemosOnceWithoutRefetching() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val rows = db.transactionMetadataDao()
            val docs = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val restore = TxMetadataRestore(mockk(), queue, docs)
            suspend fun fixture(name: String, displayed: String): TxId {
                val id = TxId.of(name.toByteArray())
                rows.insert(TransactionMetadata(id, 1, Coin.ZERO, TransactionCategory.Sent, memo = displayed))
                docs.insert(TransactionMetadataDocument("note", 10, id, memo = "old"))
                docs.insert(TransactionMetadataDocument("clear", 20, id, memo = ""))
                docs.insert(TransactionMetadataDocument("unrelated", 30, id, service = "control"))
                return id
            }
            val stale = fixture("stale", "old")
            val local = fixture("local", "local only")
            val queued = fixture("queued", "old")
            val replaced = fixture("replaced", "old")
            queue.insertMemo(queued, "old", 40)
            docs.insert(TransactionMetadataDocument("new", 40, replaced, memo = "old"))
            prefs[checkpoint] = 40L
            suspend fun sweep() = restore.restore("owner", config) { since, _ ->
                assertEquals(40L, since)
                emptyMap()
            }
            sweep()
            assertEquals("", rows.load(stale)?.memo)
            assertEquals("local only", rows.load(local)?.memo)
            assertEquals("old", rows.load(queued)?.memo)
            assertEquals("old", rows.load(replaced)?.memo)
            assertEquals(queued, queue.load().single().txId)
            rows.updateMemo(stale, "old")
            sweep()
            assertEquals("old", rows.load(stale)?.memo)
        } finally {
            db.close()
        }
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
                    txId: TxId, metadata: TransactionMetadata, giftCard: GiftCard?, fillMissingOnly: Boolean, memoPresent: Boolean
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
