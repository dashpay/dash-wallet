package de.schildbach.wallet.service.platform

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.service.WalletTransactionMetadataProvider
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dash.wallet.txmetadata.txMetadataBatches
import org.dashfoundation.dashsdk.Network
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** TM-10. Opt in on a disposable funded testnet wallet. Run edit, publish and verify separately. */
@RunWith(AndroidJUnit4::class)
class TxMetadataPublishEditTest {
    @Test
    fun editBetweenSubmissionAndAcknowledgement() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("editPhase")
        assumeTrue(phase in setOf("edit", "publish", "verify"))
        val run = UUID.fromString(args.getString("editRun")).toString()
        val owner = checkNotNull(args.getString("editOwner"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val config = app.config()
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val rows = db.transactionMetadataDao()
        val provider = app.metadataProvider()
        val sync = app.platformSync() as PlatformSynchronizationService
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        val evidence = context.getSharedPreferences("edit-$run", Context.MODE_PRIVATE)
        check(!config.isSavingToNetwork() && config.getPreservingErrors(pending) == null)
        val items = (1..2).map { index ->
            val label = "edit-$run-$index"
            TxMetadataItem(Sha256Hash.hash(label.toByteArray()), timestamp = null, memo = label.padEnd(2200, 'x'))
        }
        check(txMetadataBatches(items).size == 2)
        val ids = items.map { TxId(it.txId.reversedArray()) }
        val later = TxMetadataItem(items.first().txId, timestamp = null, memo = "later-$run")
        val reader = SdkTxMetadataQueries(sdk)
        suspend fun history() = reader.fetch(owner, 0).filterValues { batch ->
            batch.any { item -> items.any { it.txId.contentEquals(item.txId) } }
        }
        suspend fun verifyHistory(expected: List<TxMetadataItem>) = history().also { documents ->
            check(documents.size == expected.size)
            check(documents.keys.map { it.id }.distinct().size == expected.size)
            documents.entries.forEachIndexed { i, (doc, payload) ->
                check(doc.id == evidence.getString("document-$i", null))
                check(payload.single().toProtobuf() == expected[i].toProtobuf())
            }
        }
        suspend fun checkHeld() {
            val held = queue.load().single()
            check(held.txId == ids.first() && held.memo == later.memo)
            check(held.id == evidence.getLong("id", -1) && held.cacheTimestamp == evidence.getLong("time", -1))
            check(rows.load(ids.first())?.memo == later.memo)
        }
        suspend fun checkJournal(id: Long, time: Long) {
            val receipt = JSONObject(checkNotNull(config.getPreservingErrors(pending))).getJSONObject("rows")
            check(receipt.length() == 1 && receipt.getLong(id.toString()) == time)
        }
        if (phase == "edit") {
            check(evidence.all.isEmpty() && history().isEmpty() && queue.count() == 0)
            db.withTransaction {
                ids.forEachIndexed { i, id ->
                    check(!rows.exists(id))
                    rows.insert(TransactionMetadata(id, 1L, Coin.ZERO, TransactionCategory.Sent))
                    provider.setTransactionMemo(id, checkNotNull(items[i].memo))
                }
            }
            val originals = queue.load()
            check(originals.map { it.txId } == ids)
            var callbacks = 0
            val result = sync.publishChangeCache(System.currentTimeMillis(), saveAll = true,
                beforeAcknowledge = { documentId ->
                    val i = callbacks++
                    val submitted = originals[i]
                    checkJournal(submitted.id, submitted.cacheTimestamp)
                    check(evidence.edit().putString("document-$i", documentId).commit())
                    if (i == 0) {
                        // Suspend the SDK receipt callback while a separate wallet edit commits.
                        check(queue.load().map { it.id } == originals.map { it.id })
                        withContext(Dispatchers.Default) {
                            provider.setTransactionMemo(ids.first(), checkNotNull(later.memo))
                        }
                        val updated = queue.load()
                        check(updated.size == 3 && updated.take(2).map { it.id } == originals.map { it.id })
                        val edit = updated.last()
                        check(edit.memo == later.memo && edit.txId == ids.first())
                        check(evidence.edit().putLong("id", edit.id).putLong("time", edit.cacheTimestamp)
                            .putInt("pid", Process.myPid()).commit())
                        checkJournal(submitted.id, submitted.cacheTimestamp)
                    } else {
                        // Batch one was acknowledged. Batch two and the later edit must still exist.
                        check(queue.load().map { it.id } == listOf(submitted.id, evidence.getLong("id", -1)))
                    }
                })
            check(callbacks == 2 && result == TxMetadataSaveInfo(2, 2))
            check(config.getPreservingErrors(pending) == null)
            checkHeld()
            verifyHistory(items)
            Log.i("TxEditTest", "Two batches confirmed once, later row retained")
            return@runBlocking
        }
        check(evidence.getInt("pid", 0) != Process.myPid())
        if (phase == "publish") {
            checkHeld()
            verifyHistory(items)
            val result = sync.publishChangeCache(System.currentTimeMillis(), saveAll = true,
                beforeAcknowledge = { documentId ->
                    checkHeld()
                    checkJournal(evidence.getLong("id", -1), evidence.getLong("time", -1))
                    check(evidence.edit().putString("document-2", documentId).putInt("pid", Process.myPid()).commit())
                })
            check(result == TxMetadataSaveInfo(1, 1))
            check(queue.count() == 0)
            check(sync.publishChangeCache(System.currentTimeMillis(), saveAll = true) == TxMetadataSaveInfo.NONE)
        }
        check(queue.count() == 0 && config.getPreservingErrors(pending) == null)
        val documents = verifyHistory(items + later)
        check(rows.load(ids.first())?.memo == later.memo)
        if (phase == "verify") {
            // Independent reader, with no pre-existing display rows, queue or document receipts.
            val key = "edit-reader-$run"
            val fresh = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                val stored = fresh.transactionMetadataDocumentDao()
                val changes = fresh.transactionMetadataCacheDao()
                val display = fresh.transactionMetadataDao()
                val importer = WalletTransactionMetadataProvider(
                    display, fresh.addressMetadataDao(), fresh.iconBitmapDao(), app.platformRepo().walletApplication,
                    fresh.giftCardDao(), fresh.transactionRecordsDao(), fresh.swapOrderDao(), changes, stored,
                    config, app.metadataSource()
                )
                val restore = TxMetadataRestore(importer, changes, stored)
                repeat(2) { pass ->
                    restore.restore(key, config) { _, _ -> documents }
                    check(restore.status.value.applied == if (pass == 0) 3 else 0)
                    check(stored.countAllRequests() == 3 && changes.count() == 0)
                    check(display.load(ids.first())?.memo == later.memo)
                    check(display.load(ids.last())?.memo == items.last().memo)
                }
            } finally {
                fresh.close()
                config.remove(longPreferencesKey("tx_metadata_restore_v2_$key"))
                config.remove(booleanPreferencesKey("tx_metadata_memo_clears_$key"))
            }
        }
        Log.i("TxEditTest", "phase=$phase exact encrypted document count=3, queue empty, later edit visible")
    }
}
