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
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in on a disposable testnet install, using one run ID across three app processes. */
@RunWith(AndroidJUnit4::class)
class TxMetadataRescanTest {
    @Test
    fun repairsOlderPartialDocumentOnce() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("rescanPhase")
        assumeTrue(phase in setOf("interrupt", "repair", "verify"))
        val run = UUID.fromString(args.getString("rescanRun")).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        val evidence = context.getSharedPreferences("rescan-$run", Context.MODE_PRIVATE)
        val db = app.database()
        val documents = db.transactionMetadataDocumentDao()
        val metadata = db.transactionMetadataDao()
        val cards = db.giftCardDao()
        val queue = db.transactionMetadataCacheDao()
        val config = app.config()
        val ids = (1..4).map { TxId.of("$run-$it".toByteArray()) }
        val (held, missing, cleared, edited) = ids
        val latest = 1_700_000_000_000L
        val old = latest - 86_400_000L
        fun doc(time: Long) = SdkTxMetadataDocument("$run-$time", time, time, 1, 2, byteArrayOf())
        val partial = doc(old)
        val recent = doc(latest)
        val fixtures = linkedMapOf(
            partial to ids.mapIndexed { i, id ->
                TxMetadataItem(id.bytes.reversedArray(), old - i, memo = "remote-$i", service = "old-service",
                    merchantName = "old merchant", giftCardNumber = "card-$i")
            },
            recent to listOf(TxMetadataItem(edited.bytes.reversedArray(), service = "new-service"))
        )
        if (phase == "interrupt") {
            check(evidence.all.isEmpty() && !config.isSavingToNetwork())
            check(documents.countAllRequests() == 0 || documents.getLastTimestamp() <= latest)
            db.withTransaction {
                for (id in ids) {
                    check(!metadata.exists(id))
                    metadata.insert(TransactionMetadata(id, 0L, Coin.ZERO, TransactionCategory.Sent,
                        memo = when (id) {
                            held -> "held edit"
                            edited -> "local edit"
                            else -> ""
                        }, service = if (id == edited) "new-service" else null))
                }
                documents.insert(TransactionMetadataDocument(partial.id, old, held, memo = "remote-0"))
                documents.insert(TransactionMetadataDocument(recent.id, latest, edited, service = "new-service"))
                cards.insertGiftCard(GiftCard(edited, merchantName = "local merchant"))
                queue.insertMemo(cleared, "", latest + 1)
            }
            check(evidence.edit().putLong("edit", queue.findAfter(cleared, old).single().id).commit())
        } else {
            check(evidence.contains("pid") && evidence.getInt("pid", 0) != Process.myPid())
            assertEquals(if (phase == "verify") 4 else 1, documents.count(partial.id))
        }
        assertEquals(latest, documents.getLastTimestamp())
        val writes = mutableListOf<TxId>()
        val observed = object : TransactionMetadataDocumentDao by documents {
            override suspend fun insert(transactionMetadata: TransactionMetadataDocument) {
                documents.insert(transactionMetadata)
                writes += transactionMetadata.txId
                if (phase == "interrupt") {
                    assertEquals(2, documents.count(partial.id))
                    check(evidence.edit().putInt("pid", Process.myPid()).commit())
                    Process.killProcess(Process.myPid())
                    error("Process survived SIGKILL")
                }
            }
        }
        val restore = TxMetadataRestore(app.metadataProvider(), queue, observed)
        suspend fun sweep(owner: String, expected: Long) = restore.restore(owner, config) { since, _ ->
            assertEquals(expected, since)
            fixtures.filterKeys { it.updatedAt >= since }
        }
        sweep(run, if (phase == "verify") latest else 0L)
        check(phase != "interrupt")
        assertEquals(if (phase == "repair") 3 else 0, writes.size)
        if (phase == "repair") assertEquals(ids.drop(1).toSet(), writes.toSet())
        writes.clear()
        sweep(run, latest)
        if (phase == "verify") {
            // The persisted completion of one owner must never suppress another owner's scan.
            sweep("other-$run", 0L)
            sweep(run, latest)
        }
        assertTrue(writes.isEmpty())
        assertEquals(4, documents.count(partial.id))
        assertEquals(1, documents.count(recent.id))
        assertEquals(latest, documents.getLastTimestamp())
        assertEquals("held edit", metadata.load(held)?.memo)
        assertTrue(cards.getCardForTransaction(held.bytes).isEmpty())
        assertEquals("remote-1", metadata.load(missing)?.memo)
        assertEquals(old - 1, metadata.load(missing)?.timestamp)
        assertEquals("", metadata.load(cleared)?.memo)
        assertEquals("old-service", metadata.load(cleared)?.service)
        assertEquals("local edit", metadata.load(edited)?.memo)
        assertEquals("new-service", metadata.load(edited)?.service)
        assertEquals("local merchant", cards.getCardForTransaction(edited.bytes).single().merchantName)
        for ((i, id) in ids.withIndex()) {
            val row = documents.getTransactionMetadata(id).single { it.id == partial.id }
            assertEquals("remote-$i", row.memo)
            if (id != held) assertEquals("card-$i", cards.getCardForTransaction(id.bytes).single().number)
        }
        val edit = queue.load().single { it.txId in ids }
        assertEquals(evidence.getLong("edit", -1), edit.id)
        assertEquals(cleared, edit.txId)
        assertEquals("", edit.memo)
        assertEquals(latest + 1, edit.cacheTimestamp)
        check(evidence.edit().putInt("pid", Process.myPid()).commit())
        Log.i("TxRescan", "phase=$phase complete, four historical records, one newer record, one pending edit")
    }
}
