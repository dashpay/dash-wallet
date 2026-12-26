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

package de.schildbach.wallet.service.platform.sdk

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.room.Room
import androidx.room.withTransaction
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.WalletTransactionMetadataProvider
import de.schildbach.wallet.service.platform.PlatformSynchronizationService
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.service.platform.SystemContractIds
import de.schildbach.wallet.service.platform.TxMetadataRestore
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Phase
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Result
import de.schildbach.wallet.ui.txMetadataRestoreMessage
import de.schildbach.wallet_test.R
import de.schildbach.wallet.service.platform.TxMetadataTestEntryPoint
import de.schildbach.wallet.util.MnemonicCodeExt
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Utils
import org.bitcoinj.crypto.KeyCrypterAESCBC
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.Script
import org.bitcoinj.wallet.AuthenticationKeyChain
import org.bitcoinj.wallet.DeterministicSeed
import org.bitcoinj.wallet.WalletEx
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.ffi.NativeMnemonicBridge
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.contract.DataContract
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.KeyType
import org.dashj.platform.sdk.platform.Platform
import org.dashj.platform.wallet.TxMetadata
import org.dashj.platform.wallet.TxMetadataItem
import org.dash.wallet.txmetadata.encryptTxMetadata
import org.dash.wallet.txmetadata.txMetadataBatches
import de.schildbach.wallet.service.platform.assertMatchesLegacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64
import java.util.EnumSet
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TxMetadataTiedRestoreTest {
    private val network = TestNet3Params.get()
    private val owner = Identifier.from(ByteArray(32) { 42 })
    private val contractId = checkNotNull(SystemContractIds(network).contractId(SystemContractIds.WALLET_UTILS))
    private val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$TIME}]"""
    private val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""

    private fun id(index: Int) = Identifier.from(ByteArray(32).apply { this[lastIndex] = index.toByte() })

    private fun page(docs: List<JsonObject>): String = JsonObject().apply {
        add("documents", JsonArray().also { array -> docs.forEach { array.add(it) } })
        addProperty("total_count", docs.size)
    }.toString()

    private fun row(doc: TxMetadataDocument) = JsonObject().apply {
        addProperty("\$id", doc.id)
        addProperty("\$ownerId", owner.toString())
        addProperty("\$updatedAt", TIME)
        addProperty("keyIndex", doc.keyIndex)
        addProperty("encryptionKeyIndex", doc.encryptionKeyIndex)
        addProperty("encryptedMetadata", Base64.getEncoder().encodeToString(doc.encryptedMetadata))
    }

    private fun fullItem(index: Int) = TxMetadataItem(
        txId = id(index).toBuffer(), timestamp = TIME - index, memo = "memo $index",
        exchangeRate = 43.123456789, currencyCode = "USD", taxCategory = "expense",
        service = "gift", customIconUrl = "https://example.test/icon", giftCardNumber = "00123",
        giftCardPin = "0042", merchantName = "Café", originalPrice = 12.987654321,
        barcodeValue = "001234", barcodeFormat = "QR_CODE", merchantUrl = "https://example.test/redeem",
        otherData = mapOf("reference" to "001", "description" to "é"), order = "order-9",
        giftCardChallenge = "challenge", index = 0
    )

    private fun legacyDocuments(
        identity: BlockchainIdentity, platform: Platform, conflicts: Boolean
    ): List<TxMetadataDocument> {
        val contract = DataContract(mapOf("\$id" to contractId, "ownerId" to ByteArray(32), "documents" to hashMapOf<String, Any?>()))
        val cipher = KeyCrypterAESCBC()
        val codec = TxMetadata(platform)
        return (1..if (conflicts) 102 else 101).map { index ->
            val version = if (index % 2 == 0) TxMetadataDocument.VERSION_CBOR else TxMetadataDocument.VERSION_PROTOBUF
            val keyIndex = 1 + version
            val encryptionIndex = 7 + version
            val key = cipher.deriveKey(
                identity.privateKeyAtPath(keyIndex, TxMetadataDocument.childNumber, encryptionIndex, KeyType.ECDSA_SECP256K1, null)
            )
            val items = if (conflicts && index >= 100) {
                val tx = id(100).toBuffer()
                listOf(when (index) {
                    100 -> TxMetadataItem(tx, timestamp = null, memo = "page one")
                    101 -> TxMetadataItem(tx, timestamp = null, memo = "page two")
                    else -> TxMetadataItem(tx, timestamp = null, service = "independent")
                })
            } else if (index >= 100) listOf(
                fullItem(index), TxMetadataItem(id(200).toBuffer(), timestamp = null),
                TxMetadataItem(id(201).toBuffer(), timestamp = 0L, memo = "", index = 0)
            ) else listOf(TxMetadataItem(id(index).toBuffer(), timestamp = null, memo = "memo $index"))
            val encrypted = cipher.encrypt(codec.getBuffer(version, items), key)
            val fields = mapOf(
                "\$id" to id(index), "\$ownerId" to owner, "\$type" to "txMetadata", "\$dataContractId" to contractId,
                "\$updatedAt" to TIME, "keyIndex" to keyIndex.toLong(), "encryptionKeyIndex" to encryptionIndex.toLong(),
                "encryptedMetadata" to byteArrayOf(version.toByte()) + encrypted.initialisationVector + encrypted.encryptedBytes
            )
            TxMetadataDocument(Document(fields, contract))
        }
    }

    private suspend fun withEncryptedFixtures(
        conflicts: Boolean = false,
        check: suspend (TxMetadataTestEntryPoint, BlockchainIdentity, List<TxMetadataDocument>, NativeMnemonicBridge) -> Unit
    ) {
        Context.propagate(Context.getOrCreate(network))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // A clean install can run instrumentation before wallet startup loads the word list.
        MnemonicCodeExt.initMnemonicCode(context)
        val seed = DeterministicSeed(ByteArray(16), "", 0L)
        val wallet = WalletEx.fromSeed(network, seed, Script.ScriptType.P2PKH)
        val auth = AuthenticationGroupExtension(wallet)
        wallet.addExtension(auth)
        auth.addKeyChains(network, seed, EnumSet.of(AuthenticationKeyChain.KeyChainType.BLOCKCHAIN_IDENTITY))
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val platform = app.platformRepo().platform.platform
        val identity = BlockchainIdentity(platform, 0, wallet, auth).also { it.uniqueIdentifier = owner }
        val docs = legacyDocuments(identity, platform, conflicts)
        val phrase = checkNotNull(seed.mnemonicCode).joinToString(" ").toByteArray()
        val resolver = object : NativeMnemonicBridge() {
            override fun resolveMnemonicInto(walletId: ByteArray, out: ByteArray): Int {
                phrase.copyInto(out)
                return phrase.size
            }
        }
        try {
            check(app, identity, docs, resolver)
        } finally {
            phrase.fill(0)
        }
    }

    /** TM-09. Cursor order, not timestamp alone, determines the last supplied value. */
    @Test
    fun conflictingEditsAcrossPagesSurviveRetryAndLocalRemerge() = runBlocking {
        withEncryptedFixtures(conflicts = true) { app, identity, docs, resolver ->
            val tail = docs.takeLast(3).map { identity.decryptTxMetadata(it, null).single() }
            assertEquals(listOf("page one", "page two", null), tail.map { it.memo })
            assertEquals("independent", tail.last().service)
            for (local in listOf(false, true)) {
                for (interrupt in listOf(false, true)) {
                    verifyConflict(app, docs, resolver, local, interrupt)
                }
            }
        }
    }

    private suspend fun verifyConflict(
        app: TxMetadataTestEntryPoint, docs: List<TxMetadataDocument>, resolver: NativeMnemonicBridge,
        local: Boolean, interrupt: Boolean
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString()
        val config = app.config()
        val marker = longPreferencesKey("tx_metadata_restore_v2_$run")
        val tx = TxId(id(100).toBuffer().reversedArray())
        val expected = if (local) "local" else "page two"
        val failure = IllegalStateException("interrupt inside document 101")
        val order = docs.map { it.id }
        var queuedId: Long? = null
        suspend fun withDatabase(block: suspend (AppDatabase) -> Unit) {
            val db = Room.databaseBuilder(context, AppDatabase::class.java, run).build()
            try {
                block(db)
            } finally {
                db.close()
            }
        }
        suspend fun attempt(db: AppDatabase, stop: Boolean) {
            val rows = db.transactionMetadataDao()
            val queue = db.transactionMetadataCacheDao()
            val stored = db.transactionMetadataDocumentDao()
            val observed = object : TransactionMetadataDocumentDao by stored {
                override suspend fun insert(transactionMetadata: TransactionMetadataDocument) {
                    stored.insert(transactionMetadata)
                    if (stop && transactionMetadata.id == order[100]) throw failure
                }
            }
            val provider = WalletTransactionMetadataProvider(
                rows, db.addressMetadataDao(), db.iconBitmapDao(), app.platformRepo().walletApplication,
                db.giftCardDao(), db.transactionRecordsDao(), db.swapOrderDao(), queue, stored, config, app.metadataSource()
            )
            val restore = TxMetadataRestore(provider, queue, observed)
            suspend fun sweep() = restore.restore(run, config) { since, progress ->
                val cursors = mutableListOf<String?>()
                val fetched = readTxMetadataPages(owner.toString(), since, progress) { _, _, limit, cursor ->
                    assertEquals(100, limit)
                    cursors += cursor
                    val offset = if (cursor == null) 0 else {
                        assertEquals(order[99], cursor)
                        100
                    }
                    page(docs.drop(offset).take(limit).map(::row))
                }
                assertEquals(listOf(null, order[99]), cursors)
                assertEquals(order, fetched.map { it.id })
                assertTrue(fetched.all { it.updatedAt == TIME })
                fetched.decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0, progress)
            }
            if (stop) {
                assertSame(failure, runCatching { sweep() }.exceptionOrNull())
                assertEquals(Result.FAILED, restore.status.value.result)
                assertNull(config.getPreservingErrors(marker))
                assertEquals(order.take(100), stored.load().map { it.id })
                assertEquals(if (local) "local" else "page one", rows.load(tx)?.memo)
                return
            }
            suspend fun verify() {
                assertEquals(order, stored.load().map { it.id })
                assertEquals(order.takeLast(3), stored.getTransactionMetadata(tx).map { it.id })
                assertEquals("page two", stored.getTransactionMemo(tx))
                assertEquals(expected, rows.load(tx)?.memo)
                assertEquals("independent", rows.load(tx)?.service)
                assertEquals(listOfNotNull(queuedId), queue.load().map { it.id })
                if (local) {
                    val edit = queue.load().single()
                    assertEquals(tx, edit.txId)
                    assertEquals("local", edit.memo)
                    assertEquals(TIME + 1, edit.cacheTimestamp)
                }
            }
            sweep()
            assertEquals(if (interrupt) 2 else 102, restore.status.value.applied)
            verify()
            sweep()
            assertEquals(0, restore.status.value.applied)
            verify()
            // Rebuild missing display fields from the persisted order, leaving local edits intact.
            if (!local) rows.update(checkNotNull(rows.load(tx)).copy(memo = "", service = null))
            val sync = app.platformSync() as PlatformSynchronizationService
            repeat(2) {
                sync.remergeStoredPlatformMetadata(stored.load(), queue, provider)
                verify()
            }
        }
        try {
            withDatabase { db ->
                db.withTransaction {
                    for (i in 1..100) {
                        val key = TxId(id(i).toBuffer().reversedArray())
                        db.transactionMetadataDao().insert(TransactionMetadata(key, 1L, Coin.ZERO, TransactionCategory.Sent))
                    }
                    if (local) {
                        db.transactionMetadataDao().updateMemo(tx, "local")
                        db.transactionMetadataCacheDao().insertMemo(tx, "local", TIME + 1)
                        queuedId = db.transactionMetadataCacheDao().load().single().id
                    }
                }
                attempt(db, interrupt)
            }
            if (interrupt) withDatabase { attempt(it, false) }
        } finally {
            context.deleteDatabase(run)
            config.remove(marker)
            config.remove(booleanPreferencesKey("tx_metadata_memo_clears_$run"))
        }
    }

    @Test
    fun restores101EncryptedDocumentsWithTheSameTimestamp() = runBlocking {
        withEncryptedFixtures { app, identity, docs, resolver ->
            val cursors = mutableListOf<String?>()
            val documents = readTxMetadataPages(owner.toString(), TIME) { filter, sort, limit, startAfter ->
                assertEquals(where, filter)
                assertEquals(order, sort)
                assertEquals(100, limit)
                cursors.add(startAfter)
                val offset = startAfter?.let { cursor ->
                    val index = docs.indexOfFirst { it.id == cursor }
                    check(index >= 0) { "Unknown cursor $cursor" }
                    index + 1
                } ?: 0
                page(docs.drop(offset).take(limit).map(::row))
            }
            verifyFailedPageAndRetry(app, docs, resolver)
            val restored = documents.decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0)
            assertEquals(listOf(null, id(100).toString()), cursors)
            assertEquals(105, restored.values.sumOf { it.size })
            assertEquals(docs.map { it.id }, restored.keys.map { it.id })
            assertEquals(setOf(TIME), restored.keys.map { it.updatedAt }.toSet())
            for ((doc, actual) in docs.zip(restored.values)) {
                val expected = identity.decryptTxMetadata(doc, null)
                assertEquals(expected.size, actual.size)
                expected.zip(actual).forEach { (legacy, wallet) -> assertMatchesLegacy(legacy, wallet) }
            }
            for (index in listOf(100, 101)) {
                val batch = restored.getValue(documents[index - 1])
                assertMatchesLegacy(fullItem(index), batch.first())
                assertEquals(null, batch[1].memo)
                assertEquals("", batch[2].memo)
                assertEquals(0, batch[2].index)
                // Legacy CBOR reads the integer 0 as Int and its timestamp mapper accepts Long only.
                assertEquals(if (index == 100) null else 0L, batch[2].timestamp)
            }
            val good = documents.last()
            val bad = SdkTxMetadataDocument("truncated", null, TIME, good.keyIndex, good.encryptionKeyIndex, byteArrayOf(1))
            assertEquals(listOf(good), listOf(bad, good).decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0).keys.toList())
        }
    }

    @Test
    fun legacyWalletDecryptsWalletEncodedBatchWithAllFields() = runBlocking {
        withEncryptedFixtures { _, identity, docs, resolver ->
            val original = docs.last()
            val source = SdkTxMetadataDocument(
                original.id, null, TIME, original.keyIndex, original.encryptionKeyIndex, original.encryptedMetadata
            )
            val items = listOf(source).decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0).values.single()
            val batch = txMetadataBatches(items).single()
            val envelope = SdkTxMetadataKeys.withKey(
                resolver, WALLET_ID, Network.TESTNET, 0, original.keyIndex, original.encryptionKeyIndex
            ) { key -> encryptTxMetadata(batch, key) }
            assertEquals(TxMetadataDocument.VERSION_PROTOBUF, envelope.first().toInt())
            assertFalse(original.encryptedMetadata.contentEquals(envelope))
            val contract = DataContract(mapOf("\$id" to contractId, "ownerId" to ByteArray(32), "documents" to hashMapOf<String, Any?>()))
            val fields = mapOf(
                "\$id" to id(102), "\$ownerId" to owner, "\$type" to "txMetadata", "\$dataContractId" to contractId,
                "\$updatedAt" to TIME, "keyIndex" to original.keyIndex.toLong(),
                "encryptionKeyIndex" to original.encryptionKeyIndex.toLong(), "encryptedMetadata" to envelope
            )
            val result = identity.decryptTxMetadata(TxMetadataDocument(Document(fields, contract)), null)
            assertEquals(3, result.size)
            result.zip(items).forEach { (legacy, wallet) -> assertMatchesLegacy(legacy, wallet) }
        }
    }

    /** Exercise the real pager, decryptor, importer and status messages against isolated Room tables. */
    private suspend fun verifyFailedPageAndRetry(
        app: TxMetadataTestEntryPoint, docs: List<TxMetadataDocument>, resolver: NativeMnemonicBridge
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val documents = db.transactionMetadataDocumentDao()
        val config = app.config()
        val run = UUID.randomUUID().toString()
        val marker = longPreferencesKey("tx_metadata_restore_v2_$run")
        val failure = IllegalStateException("page two unavailable")
        try {
            lateinit var restore: TxMetadataRestore
            // Keep the synthetic transactions and icon URLs out of the installed wallet.
            val provider = object : TransactionMetadataProvider by app.metadataProvider() {
                override suspend fun <T> withBatchedImport(txIds: Collection<TxId>, block: suspend () -> T) = block()
                override fun fetchPlatformIcon(txId: TxId, iconUrl: String) = Unit
                override suspend fun syncPlatformMetadata(
                    txId: TxId, metadata: TransactionMetadata, giftCard: GiftCard?, fillMissingOnly: Boolean, memoPresent: Boolean
                ) {
                    val progress = restore.status.value
                    assertEquals(Phase.IMPORTING, progress.phase)
                    assertNull(progress.result)
                    assertEquals(101, progress.pending)
                    if (metadata.memo == "memo 51") {
                        // The current item is inside the transaction and must not count yet.
                        assertEquals(50, progress.applied)
                        assertEquals(50f / 101f, context.resources.txMetadataRestoreMessage(progress)?.fraction)
                    }
                    db.transactionMetadataDao().insert(metadata)
                }
            }
            restore = TxMetadataRestore(provider, db.transactionMetadataCacheDao(), documents)
            suspend fun sweep(fail: Boolean, expectedSince: Long = 0L) = restore.restore(run, config) { since, progress ->
                assertEquals(expectedSince, since)
                val fetched = readTxMetadataPages(owner.toString(), since, progress) { _, _, limit, cursor ->
                    if (cursor == null) {
                        assertEquals(0, restore.status.value.fetched)
                        page(docs.take(limit).map(::row))
                    } else {
                        assertEquals(id(100).toString(), cursor)
                        val loading = restore.status.value
                        assertEquals(Phase.FETCHING, loading.phase)
                        assertEquals(100, loading.fetched)
                        assertEquals(1, loading.pages)
                        assertNull(loading.result)
                        if (fail) throw failure
                        page(docs.drop(limit).map(::row))
                    }
                }
                fetched.decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0, progress).also {
                    assertEquals(Phase.DECRYPTING, restore.status.value.phase)
                    assertEquals(101, restore.status.value.checked)
                    assertNull(restore.status.value.result)
                }
            }
            assertSame(failure, runCatching { sweep(true) }.exceptionOrNull())
            val failed = restore.status.value
            assertEquals(Result.FAILED, failed.result)
            assertEquals(100, failed.fetched)
            assertEquals(0, failed.applied)
            assertEquals(0, documents.countAllRequests())
            assertNull(config.getPreservingErrors(marker))
            val message = checkNotNull(context.resources.txMetadataRestoreMessage(failed))
            assertTrue(message.warning)
            assertEquals(context.getString(R.string.tx_metadata_restore_failed), message.title)
            assertEquals(context.getString(R.string.tx_metadata_restore_failed_page, 2, 100), message.detail)

            sweep(false)
            val done = restore.status.value
            assertEquals(Result.COMPLETE, done.result)
            assertEquals(2, done.pages)
            assertEquals(101, done.fetched)
            assertEquals(101, done.applied)
            val stored = documents.load()
            assertEquals(101, stored.map { it.id }.distinct().size)
            // Both boundary documents include a transaction ID with no metadata to import.
            assertEquals(103, stored.size)
            val idOnly = TxId(id(200).toBuffer().reversedArray())
            assertTrue(stored.none { it.txId == idOnly })
            assertEquals(TIME, config.getPreservingErrors(marker))
            assertEquals(context.getString(R.string.tx_metadata_restore_complete),
                context.resources.txMetadataRestoreMessage(done)?.title)

            // The inclusive checkpoint returns the full timestamp tie on the next refresh.
            sweep(fail = false, expectedSince = TIME)
            val repeat = restore.status.value
            assertEquals(Result.COMPLETE, repeat.result)
            assertEquals(2, repeat.pages)
            assertEquals(101, repeat.fetched)
            assertEquals(0, repeat.applied)
            assertEquals(stored, documents.load())
            assertEquals(TIME, config.getPreservingErrors(marker))
        } finally {
            db.close()
            config.remove(marker)
        }
    }

    /** Supply the same retryRun UUID with retryPhase 0, 1, 2 and 3 to use four app processes. */
    @Test
    fun retriesUnreadableDocumentsOutsideTheWindow() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("retryPhase")?.toInt()
        val run = if (phase == null) UUID.randomUUID().toString() else UUID.fromString(args.getString("retryRun")).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "retry-$run.db"
        val checkpoint = longPreferencesKey("tx_metadata_restore_v2_$run")
        val retryKey = stringSetPreferencesKey("tx_metadata_unreadable_$run")
        val oldMarker = booleanPreferencesKey("tx_metadata_atomic_import_rescan_v1_$run")
        withEncryptedFixtures { app, _, docs, resolver ->
            val config = app.config()
            val permanent = docs[0].id
            val repaired = docs[1].id
            val broken = row(docs[0]).apply { addProperty("encryptedMetadata", "!!") }
            val truncated = row(docs[1]).apply { addProperty("encryptedMetadata", "AQ==") }
            val latest = TIME + 86_400_000L
            val newer = row(docs[2]).apply { addProperty("\$updatedAt", latest) }
            val newest = row(docs[3]).apply { addProperty("\$updatedAt", latest + 1) }
            for (step in if (phase == null) 0..3 else phase..phase) {
                require(step in 0..3)
                if (step == 0) config.set(oldMarker, true)
                val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
                try {
                    val docsDao = db.transactionMetadataDocumentDao()
                    val provider = object : TransactionMetadataProvider by app.metadataProvider() {
                        override suspend fun <T> withBatchedImport(txIds: Collection<TxId>, block: suspend () -> T) = block()
                        override suspend fun syncPlatformMetadata(
                            txId: TxId, metadata: TransactionMetadata, giftCard: GiftCard?, fillMissingOnly: Boolean, memoPresent: Boolean
                        ) {
                            assertEquals(metadata.memo == "memo 2", fillMissingOnly)
                            db.transactionMetadataDao().insert(metadata)
                        }
                    }
                    val restore = TxMetadataRestore(provider, db.transactionMetadataCacheDao(), docsDao)
                    val reads = mutableListOf<String>()
                    val expected = listOf(0L, latest, latest + 1, latest + 1)[step]
                    restore.restore(run, config) { since, progress ->
                        assertEquals(expected, since)
                        val rows = readTxMetadataPages(owner.toString(), since, progress, fetchById = { id ->
                            reads += id
                            when (id) {
                                permanent -> broken.toString()
                                repaired -> if (step == 1) throw java.io.IOException("offline") else row(docs[1]).toString()
                                else -> throw AssertionError("Unexpected retry")
                            }
                        }) { filter, _, _, cursor ->
                            assertNull(cursor)
                            assertEquals(where.replace(TIME.toString(), expected.toString()), filter)
                            page(when (step) {
                                0 -> listOf(broken, truncated, newer)
                                1 -> listOf(newer, newest)
                                else -> listOf(newest)
                            })
                        }
                        rows.decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0, progress)
                    }
                    val both = setOf(permanent, repaired)
                    val expectedReads = when (step) {
                        0 -> emptySet()
                        3 -> setOf(permanent)
                        else -> both
                    }
                    assertEquals(expectedReads, reads.toSet())
                    assertEquals(expectedReads.size, reads.size)
                    assertEquals(if (step < 2) both else setOf(permanent), config.getPreservingErrors(retryKey))
                    assertEquals(if (step == 0) latest else latest + 1, config.getPreservingErrors(checkpoint))
                    val status = restore.status.value
                    assertEquals(Result.INCOMPLETE, status.result)
                    assertEquals(if (step < 2) 2 else 1, status.skipped)
                    assertEquals(if (step == 3) 0 else 1, status.applied)
                    assertEquals(0, docsDao.count(permanent))
                    assertEquals(if (step < 2) 0 else 1, docsDao.count(repaired))
                    assertEquals(minOf(step + 1, 3), docsDao.countAllRequests())
                    if (step >= 2) assertEquals("memo 2", docsDao.load().single { it.id == repaired }.memo)
                    android.util.Log.i("TxRetry", "pid=" + android.os.Process.myPid() + " step=$step since=$expected " +
                        "lookups=" + reads.size + " pending=" + status.skipped + " rows=" + docsDao.countAllRequests())
                } finally {
                    db.close()
                }
            }
            if (phase == null || phase == 3) {
                context.deleteDatabase(name)
                config.remove(oldMarker)
                config.remove(checkpoint)
                config.remove(retryKey)
            }
        }
    }

    @Test
    fun walletKeyFailureAbortsRestore() = runBlocking {
        val failure = IllegalStateException("keystore unavailable")
        val resolver = object : NativeMnemonicBridge() {
            override fun resolveMnemonicInto(walletId: ByteArray, out: ByteArray): Int = throw failure
        }
        val doc = SdkTxMetadataDocument("fixture", null, TIME, 4, 7, ByteArray(33))
        val result = runCatching { listOf(doc).decryptTxMetadata(resolver, WALLET_ID, Network.TESTNET, 0) }
        assertSame(failure, result.exceptionOrNull())
    }

    private companion object {
        // Platform's published testnet wallet ID for the BIP39 zero-entropy fixture.
        val WALLET_ID = Utils.HEX.decode("0c9776ef403f2da80ef4cb3884a96d591805934effc0e014eadd2bb98a94ea6c")
        const val TIME = 1780000000000L
    }
}
