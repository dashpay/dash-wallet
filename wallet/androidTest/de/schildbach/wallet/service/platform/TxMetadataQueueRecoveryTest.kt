package de.schildbach.wallet.service.platform

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import android.util.Log
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.fetchTxMetadataDocuments
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dashfoundation.dashsdk.Network
import org.dash.wallet.txmetadata.TxMetadataItem
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Two processes on a disposable funded testnet wallet. See the migration plan for the debugger breakpoint. */
@RunWith(AndroidJUnit4::class)
class TxMetadataQueueRecoveryTest {
    @Test
    fun workManagerRecoversInterruptedPublish() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("queuePhase")
        val preflight = phase == "contractTimeout"
        val broadcast = phase == "broadcastSubmit" || phase == "missingBroadcast" || preflight
        assumeTrue(broadcast || phase in setOf("submit", "offlineSubmit", "verify", "absent"))
        if (broadcast) check(de.schildbach.wallet_test.BuildConfig.TX_METADATA_BROADCAST_TEST)
        val run = UUID.fromString(args.getString("queueRun")).toString()
        val owner = checkNotNull(args.getString("queueOwner"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val params = app.platformRepo().platform.params
        check(params.id == TestNet3Params.get().id)
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val config = app.config()
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        val evidence = context.getSharedPreferences("txmetadata-queue-$run", Context.MODE_PRIVATE)
        val workName = PublishTransactionMetadataOperation.uniqueWorkName(run)
        val wm = WorkManager.getInstance(context)
        fun work() = wm.getWorkInfosForUniqueWork(workName).get().singleOrNull()
        val fixtures = (1..2).map { i ->
            val tag = "queue-$run-$i"
            TxMetadataItem(Sha256Hash.hash(tag.toByteArray()), 1780000000000L + i, memo = tag.padEnd(2200, 'x'), service = tag)
        }
        val txIds = fixtures.map { TxId(it.txId.reversedArray()) }

        if (phase == "verify") {
            check(evidence.contains("pid") && evidence.getInt("pid", 0) != Process.myPid())
            val workId = checkNotNull(evidence.getString("workId", null))
            // Observe the persisted request. Verification never enqueues another request.
            val finished = withTimeout(600_000) {
                var info = checkNotNull(work())
                while (!info.state.isFinished) {
                    delay(500)
                    info = checkNotNull(work())
                }
                info
            }
            assertEquals(workId, finished.id.toString())
            assertEquals(finished.outputData.toString(), WorkInfo.State.SUCCEEDED, finished.state)
            assertTrue(queue.load().isEmpty())
            assertNull(config.getPreservingErrors(pending))
            Log.i(TAG, "Resumed work=$workId reached SUCCEEDED and cleared its queue and journal")
        }

        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        val manager = checkNotNull(sdk.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        val allIds = manager.sdk.fetchTxMetadataDocuments(WALLET_UTILS_ID, owner, 0).map { it.id }.toSet()
        val reader = SdkTxMetadataQueries(sdk)
        val documents = reader.fetch(owner, 0)
        if (phase == "absent") {
            assertEquals(checkNotNull(evidence.getStringSet("baseline", null)), allIds)
            assertTrue(documents.values.flatten().none { item -> fixtures.any { it.txId.contentEquals(item.txId) } })
            check(evidence.getInt("pid", Process.myPid()) != Process.myPid())
            val held = queue.load()
            val expected = fixtures.flatMapIndexed { i, item ->
                listOf(
                    TransactionMetadataCacheItem(1000L + i, txIds[i], memo = item.memo),
                    TransactionMetadataCacheItem(1000L + i, txIds[i], sentTimestamp = item.timestamp, service = item.service)
                )
            }
            assertEquals(expected, held)
            assertEquals(evidence.getString("rowIds", null), held.joinToString(",") { it.id.toString() })
            val saved = checkNotNull(config.getPreservingErrors(pending))
            assertEquals(evidence.getString("journalDigest", null), Sha256Hash.of(saved.toByteArray()).toString())
            assertEquals(Long.MAX_VALUE, config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE))
            val info = checkNotNull(work())
            assertEquals(evidence.getString("workId", null), info.id.toString())
            check(!info.state.isFinished)
            if (args.getString("queueAfterLookup") == "true") {
                assertEquals(WorkInfo.State.ENQUEUED, info.state)
                check(info.runAttemptCount > evidence.getInt("heldAttempt", Int.MAX_VALUE))
            }
            val status = withTimeout(20_000) { app.platformSync().txMetadataPublishStatus.first { it != null } }
            Log.i(TAG, "Restart verified run=$run work=${info.id} status=$status rows=4 same journal, no new document")
            return@runBlocking
        }
        if (broadcast || phase == "submit" || phase == "offlineSubmit") {
            check(config.getPreservingErrors(pending) == null)
            check(!config.isSavingToNetwork()) { "Use a disposable wallet with automatic publishing disabled" }
            check(documents.values.flatten().none { item -> fixtures.any { it.txId.contentEquals(item.txId) } })
            if (preflight && work()?.state == WorkInfo.State.FAILED) {
                // Re-run a failed read on the same disposable fixture, without seeding more edits.
                check(evidence.getStringSet("baseline", null) == allIds)
                val held = queue.load()
                check(held.size == 4)
                fixtures.forEachIndexed { i, item ->
                    val edits = held.filter { it.txId == txIds[i] }
                    check(edits.size == 2 && edits.first().memo == item.memo &&
                        edits.last().service == item.service && edits.last().sentTimestamp == item.timestamp)
                }
            } else {
                check(evidence.all.isEmpty() && work() == null)
                check(queue.load().isEmpty() && txIds.none { db.transactionMetadataDao().exists(it) })
                db.withTransaction {
                    fixtures.forEachIndexed { index, item ->
                        val id = txIds[index]
                        db.transactionMetadataDao().insert(TransactionMetadata(id, 1000L, Coin.ZERO, TransactionCategory.Sent))
                        queue.insertMemo(id, checkNotNull(item.memo), 1000L + index)
                        queue.insert(TransactionMetadataCacheItem(1000L + index, id, sentTimestamp = item.timestamp, service = item.service))
                    }
                }
            }
            // Exclude the emulator wallet's actual historical transactions from this opt-in Past upload.
            config.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, Long.MAX_VALUE)
            val rows = queue.load()
            assertEquals(4, rows.size)
            val firstRows = rows.filter { it.txId == txIds.first() }.map { it.id.toString() }.toSet()
            check(evidence.edit().putInt("pid", Process.myPid()).putStringSet("firstRows", firstRows)
                .putStringSet("baseline", allIds).commit())
            Log.i(TAG, "Ready run=$run pid=${Process.myPid()} rows=${rows.size} firstRows=$firstRows")
            val gate = File(context.cacheDir, "queue-armed-$run")
            withTimeout(300_000) { while (!gate.exists()) delay(200) }
            check(gate.delete())
            PublishTransactionMetadataOperation(context).create(run).enqueue().result.get()
            val workId = checkNotNull(work()).id.toString()
            check(evidence.edit().putString("workId", workId).commit())
            Log.i(TAG, "Enqueued work=$workId")
            if (broadcast) {
                val firstAttempt = withTimeout(600_000) {
                    var info = checkNotNull(work())
                    // A transient owner-history read can retry before the relay sees a signed RPC.
                    // Only a retry with a saved receipt can be the interrupted broadcast.
                    while (info.state != WorkInfo.State.ENQUEUED || info.runAttemptCount == 0 ||
                        (!preflight && config.getPreservingErrors(pending) == null)) {
                        check(!info.state.isFinished) { "Broadcast work ended: $info" }
                        delay(200)
                        info = checkNotNull(work())
                    }
                    info.runAttemptCount
                }
                if (preflight) {
                    assertNull(config.getPreservingErrors(pending))
                    assertEquals(rows, queue.load())
                    assertEquals(rows.map { it.id }, queue.load().map { it.id })
                    check(evidence.edit().putBoolean("unsent", true).commit())
                    Log.i(TAG, "Contract retry run=$run work=$workId rows=4 attempt=$firstAttempt")
                } else {
                    val saved = checkNotNull(config.getPreservingErrors(pending))
                    val journal = JSONObject(saved)
                    assertEquals(firstRows, journal.getJSONObject("rows").keys().asSequence().toSet())
                    val hash = journal.getString("ciphertextHash")
                    check(evidence.edit().putString("broadcastHash", hash).commit())
                    assertEquals(rows, queue.load())
                    assertEquals(rows.map { it.id }, queue.load().map { it.id })
                    assertEquals(Long.MAX_VALUE, config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE))
                    Log.i(TAG, "Broadcast held run=$run work=$workId hash=$hash attempt=$firstAttempt")
                    if (phase == "missingBroadcast") {
                        check(evidence.edit()
                            .putInt("heldAttempt", firstAttempt)
                            .putString("journalDigest", Sha256Hash.of(saved.toByteArray()).toString())
                            .putString("rowIds", rows.joinToString(",") { it.id.toString() })
                            .commit())
                        // End this process so the retry uses a fresh SDK connection to the relay.
                        return@runBlocking
                    }
                }
            }
            if (phase == "offlineSubmit") {
                val network = context.getSystemService(ConnectivityManager::class.java)
                // The host writes this gate only after observing the durable journal at create entry.
                val offline = File(context.cacheDir, "queue-offline-$run")
                withTimeout(600_000) {
                    while (!offline.exists() || network.activeNetwork != null ||
                        work()?.state != WorkInfo.State.ENQUEUED || config.getPreservingErrors(pending) != null) {
                        check(work()?.state?.isFinished != true) { "Offline work ended: ${work()}" }
                        delay(250)
                    }
                }
                check(offline.delete())
                val retained = queue.load()
                assertEquals(rows.map { it.id }, retained.map { it.id })
                assertEquals(rows, retained)
                assertEquals(Long.MAX_VALUE, config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE))
                Log.i(TAG, "Offline run=$run work=$workId retained all four rows, cleared the unsent journal and awaits retry")
            }
            withTimeout(600_000) {
                while (work()?.state?.isFinished == false) delay(500)
            }
            if (phase == "submit") error("The process should have been stopped at the first queue acknowledgement")
            assertEquals(WorkInfo.State.SUCCEEDED, work()?.state)
        } else {
            val baseline = checkNotNull(evidence.getStringSet("baseline", null))
            val added = documents.filterKeys { it.id !in baseline }
            assertEquals(baseline + added.keys.map { it.id }, allIds)
            assertEquals(2, added.size)
            val unsentHash = args.getString("queueUnsentHash")
            val hash = args.getString("queueHash") ?: evidence.getString("broadcastHash", null)
            check(evidence.getBoolean("unsent", false) || (unsentHash == null) != (hash == null))
            if (unsentHash != null) {
                assertTrue(documents.keys.none { Sha256Hash.of(it.encryptedMetadata).toString() == unsentHash })
            }
            args.getString("queueRowIds")?.let { rowIds ->
                assertEquals(evidence.getStringSet("firstRows", null), rowIds.split(',').toSet())
            }
            fixtures.forEachIndexed { i, expected ->
                val matches = documents.filterValues { items -> items.any { it.txId.contentEquals(expected.txId) } }
                val (doc, items) = matches.entries.single()
                assertTrue(doc.id !in baseline)
                assertEquals(expected.toProtobuf(), items.single().toProtobuf())
                if (i == 0 && hash != null) assertEquals(hash, Sha256Hash.of(doc.encryptedMetadata).toString())
                Log.i(TAG, "Verified batch=${i + 1} document=${doc.id} copies=1")
            }
        }
        Unit
    }

    private companion object { const val TAG = "TxMetadataQueueTest" }
}
