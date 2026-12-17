package de.schildbach.wallet.service.platform

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDocument
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in on a disposable testnet install. The first invocation deliberately kills instrumentation. */
@RunWith(AndroidJUnit4::class)
class TxMetadataRestoreRestartTest {
    @Test
    fun restartMidDocument() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("restorePhase")
        assumeTrue(phase in setOf("interrupt", "verify", "repair"))
        val run = UUID.fromString(args.getString("restoreRun")).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        val evidence = context.getSharedPreferences("restore-$run", Context.MODE_PRIVATE)
        val db = app.database()
        val documents = db.transactionMetadataDocumentDao()
        val queue = db.transactionMetadataCacheDao()
        val metadata = db.transactionMetadataDao()
        val cards = db.giftCardDao()
        val middle = "$run-51"
        val fixtures = (1..101).associate { n ->
            val doc = SdkTxMetadataDocument("$run-$n", TIME, TIME, 1, 2, byteArrayOf())
            doc to (1..if (n == 51) 4 else 1).map { i ->
                val tag = "$run-$n-$i"
                TxMetadataItem(Sha256Hash.hash(tag.toByteArray()), TIME - i, memo = tag, service = "service-$n",
                    merchantName = if (n == 51) "merchant-$i" else null)
            }
        }
        fun id(item: TxMetadataItem) = TxId(item.txId.reversedArray())
        val interrupted = fixtures.entries.single { it.key.id == middle }.value
        val local = id(interrupted[2])
        val all = fixtures.values.flatten().map(::id).toSet()
        val writes = mutableListOf<TxId>()
        val observed = object : TransactionMetadataDocumentDao by documents {
            override suspend fun insert(transactionMetadata: TransactionMetadataDocument) {
                documents.insert(transactionMetadata)
                writes += transactionMetadata.txId
                if (phase == "interrupt" && transactionMetadata.id == middle && documents.count(middle) == 2) {
                    assertEquals(52, writes.size)
                    assertEquals(interrupted[1].memo, metadata.load(id(interrupted[1]))?.memo)
                    assertEquals("merchant-2", cards.getCardForTransaction(id(interrupted[1]).bytes).single().merchantName)
                    check(evidence.edit().putInt("pid", Process.myPid()).commit())
                    Process.killProcess(Process.myPid())
                    error("Process survived SIGKILL")
                }
            }
        }
        val restore = TxMetadataRestore(app.metadataProvider(), queue, observed)
        var expectedSince = 0L
        suspend fun sweep() = restore.restore(run, app.config()) { since, _ ->
            assertEquals(expectedSince, since)
            fixtures.filterKeys { it.updatedAt >= since }
        }
        if (phase == "interrupt") {
            check(evidence.all.isEmpty() && !app.config().isSavingToNetwork())
            check(documents.countAllRequests() == 0 || documents.getLastTimestamp() <= TIME)
            db.withTransaction {
                all.forEach { txId ->
                    check(!metadata.exists(txId))
                    metadata.insert(TransactionMetadata(txId, 1000L, Coin.ZERO, TransactionCategory.Sent,
                        memo = if (txId == local) "pending" else "before"))
                }
                queue.insertMemo(local, "pending", TIME + 1)
            }
            check(evidence.edit().putLong("queued", queue.findAfter(local, TIME).single().id).commit())
            sweep()
            error("Did not reach the interruption point")
        }

        check(evidence.contains("pid") && evidence.getInt("pid", 0) != Process.myPid())
        val before = documents.count(middle)
        val beforeRows = documents.load().count { it.id.startsWith("$run-") }
        val beforeMemos = interrupted.map { metadata.load(id(it))?.memo }
        val beforeCards = interrupted.sumOf { cards.getCardForTransaction(id(it).bytes).size }
        sweep()
        Log.i("TxRestoreRestart", "rows before=$beforeRows middle=$before cards=$beforeCards after=${documents.count(middle)} resumed=${writes.size}")
        assertEquals("items after restart", 4, documents.count(middle))
        if (phase == "repair") {
            // The legacy build already resumed once and skipped the rest of document 51.
            assertEquals(102, beforeRows)
            assertEquals(2, before)
            assertEquals(2, beforeCards)
            assertEquals(interrupted.drop(2).map(::id), writes)
        } else {
            assertEquals(50, beforeRows)
            assertEquals(0, before)
            assertEquals(0, beforeCards)
            assertEquals(listOf("before", "before", "pending", "before"), beforeMemos)
            assertEquals(fixtures.values.drop(50).flatten().map(::id), writes)
        }
        writes.clear()
        expectedSince = TIME
        sweep()
        assertTrue("overlap re-applied records", writes.isEmpty())
        val rows = documents.load().filter { it.id.startsWith("$run-") }
        assertEquals(104, rows.size)
        assertEquals(all, rows.map { it.txId }.toSet())
        val byTx = rows.associateBy { it.txId }
        for ((doc, items) in fixtures) for (item in items) {
            val tx = id(item)
            val row = byTx.getValue(tx)
            assertEquals(doc.id, row.id)
            assertEquals(item.memo, row.memo)
            val visible = checkNotNull(metadata.load(tx))
            assertEquals(if (tx == local) "pending" else item.memo, visible.memo)
            assertEquals(item.service, visible.service)
            assertEquals(item.timestamp, visible.timestamp)
            if (doc.id == middle) assertEquals(item.merchantName, cards.getCardForTransaction(tx.bytes).single().merchantName)
        }
        val edit = queue.load().single { it.txId in all }
        assertEquals(evidence.getLong("queued", -1), edit.id)
        assertEquals(local, edit.txId)
        assertEquals("pending", edit.memo)
        assertEquals(TIME + 1, edit.cacheTimestamp)
    }

    private companion object {
        const val TIME = 1_700_000_000_000L
    }
}
