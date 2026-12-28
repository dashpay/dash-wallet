package de.schildbach.wallet.service.platform

import android.os.Build
import android.os.Process
import android.util.Log
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.data.CreditBalanceInfo
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dashfoundation.dashsdk.Network
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.slf4j.LoggerFactory

/** TM-07. Run weekly, restart and thresholds in separate processes on one disposable testnet clone. */
@RunWith(AndroidJUnit4::class)
class TxMetadataWeeklyTest {
    private companion object {
        const val TAG = "TxWeeklyTest"
        const val DAY = 86_400_000L
    }

    @Test
    fun automaticPublishing() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("weeklyPhase")
        assumeTrue(phase in setOf("weekly", "restart", "thresholds", "inspect", "stageReceipt", "recover"))
        val run = UUID.fromString(args.getString("weeklyRun")).toString()
        val owner = checkNotNull(args.getString("weeklyOwner"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val reader = SdkTxMetadataQueries(sdk)
        val config = app.config()
        val sync = app.platformSync() as PlatformSynchronizationService
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val display = db.transactionMetadataDao()
        val evidence = context.getSharedPreferences("weekly-$run", android.content.Context.MODE_PRIVATE)
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        val lastPush = DashPayConfig.LAST_METADATA_PUSH
        val wire = (0..12).map { Sha256Hash.hash("weekly-$run-$it".toByteArray()) }
        val ids = wire.map { TxId(it.reversedArray()) }
        fun memo(i: Int) = "automatic-$run-$i"
        suspend fun add(i: Int) = db.withTransaction {
            check(!display.exists(ids[i]))
            // Older than the randomized 3–6 minute holdback, newer than this fixture's opt-in.
            val timestamp = System.currentTimeMillis() - 10 * 60_000L
            display.insert(TransactionMetadata(ids[i], timestamp, Coin.ZERO, TransactionCategory.Sent))
            app.metadataProvider().setTransactionMemo(ids[i], memo(i))
        }
        fun expected(i: Int) = TxMetadataItem(
            wire[i], timestamp = null, memo = memo(i),
            taxCategory = if (i == 0 || i == 2) "expense" else null
        ).toProtobuf()
        suspend fun remote() = reader.fetch(owner, 0).filterValues { batch ->
            batch.any { item -> wire.any { it.contentEquals(item.txId) } }
        }
        suspend fun verify(vararg batches: IntRange): String {
            val history = remote()
            check(history.size == batches.size) { "Unexpected number of fixture documents: " + history.size }
            val documents = batches.map { range ->
                val expected = range.map { expected(it) }
                history.entries.single { (_, items) -> items.map { it.toProtobuf() } == expected }.key.id
            }
            check(documents.toSet().size == batches.size)
            check(config.getPreservingErrors(pending) == null)
            check(config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) != true)
            return documents.first()
        }
        suspend fun checkHeldEdit() {
            val row = queue.load().single()
            check(row.txId == ids[2] && row.memo == memo(2))
            check(row.id == evidence.getLong("row", -1) && row.cacheTimestamp == evidence.getLong("time", -1))
            check(config.getPreservingErrors(lastPush) == evidence.getLong("lastPush", -1))
            check(verify(0..1) == evidence.getString("document", null))
        }

        if (phase == "stageReceipt" || phase == "recover") {
            // Reconstruct an interrupted confirmation using only the legacy test's known synthetic fixture.
            val legacyRun = UUID.fromString(args.getString("weeklyLegacyRun")).toString()
            val hash = Sha256Hash.hash(legacyRun.toByteArray())
            val tx = TxId(hash.reversedArray())
            val value = "Legacy testnet · café $legacyRun"
            suspend fun fixture() = reader.fetch(owner, 0).entries.single { (_, items) ->
                items.any { it.txId.contentEquals(hash) }
            }.also {
                val item = it.value.single()
                check(item.memo == value && item.taxCategory == "expense")
            }.key
            val document = fixture()
            val journal = TxMetadataPublishJournal(config, owner)
            val now = System.currentTimeMillis()
            if (phase == "stageReceipt") {
                check(!config.isSavingToNetwork() && config.getPreservingErrors(pending) == null)
                check(!evidence.contains("pid") && !display.exists(tx) && queue.count() == 0 && remote().isEmpty())
                config.setTransactionMetadataSettings(config.getTransactionMetadataSettings().copy(
                    saveToNetwork = true, saveFrequency = TxMetadataSaveFrequency.oncePerWeek,
                    savePrivateMemos = true, saveTaxCategory = true
                ))
                config.set(DashPayConfig.TRANSACTION_METADATA_SAVE_AFTER, now - DAY)
                config.set(lastPush, now - 8 * DAY)
                display.insert(TransactionMetadata(tx, now - 600_000, Coin.ZERO, TransactionCategory.Sent))
                app.metadataProvider().setTransactionMemo(tx, value)
                app.metadataProvider().setTransactionTaxCategory(tx, TaxCategory.Expense)
                val rows = queue.load()
                check(rows.size == 2 && rows.all { it.txId == tx })
                journal.record(document.encryptedMetadata, rows)
                config.set(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED, true)
                check(evidence.edit().putInt("pid", Process.myPid()).putString("document", document.id).commit())
                return@runBlocking
            }
            check(evidence.getInt("pid", Process.myPid()) != Process.myPid())
            check(document.id == evidence.getString("document", null))
            check(queue.count() == 2 && config.getPreservingErrors(pending) != null)
            check(checkNotNull(config.getPreservingErrors(lastPush)) < now - 7 * DAY)
            sync.initSync(runFirstUpdateBlocking = false)
            withTimeout(90_000) {
                while (config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) == true) delay(250)
            }
            val saved = checkNotNull(config.getPreservingErrors(lastPush))
            check(saved >= now && queue.count() == 0 && config.getPreservingErrors(pending) == null)
            add(2)
            val held = queue.load().single()
            repeat(2) { sync.maybePublishChangeCache(saved + DAY) }
            check(queue.load().single().let { it.id == held.id && it.cacheTimestamp == held.cacheTimestamp && it.memo == memo(2) })
            check(config.getPreservingErrors(lastPush) == saved && config.getPreservingErrors(pending) == null)
            check(fixture().id == document.id && remote().isEmpty())
            Log.i(TAG, "Timer confirmed one existing document after restart. Two rows cleared, later edit held")
            return@runBlocking
        }

        if (phase == "inspect") {
            val saved = config.getPreservingErrors(lastPush) ?: 0
            check(evidence.contains("pid"))
            val age = (System.currentTimeMillis() - saved) / DAY
            val receipt = config.getPreservingErrors(pending)
            val docs = remote()
            if (docs.isEmpty()) {
                val held = queue.load()
                check(held.map { it.txId } == listOf(ids[0], ids[0], ids[1]))
                check(held[0].memo == memo(0) && held[1].taxCategory == TaxCategory.Expense && held[2].memo == memo(1))
                check(receipt != null && config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) == true)
            } else {
                check(docs.size == 1 && docs.values.single().map { it.toProtobuf() } == (0..1).map { expected(it) })
                if (receipt != null) {
                    check(org.json.JSONObject(receipt).getString("ciphertextHash") ==
                        Sha256Hash.of(docs.keys.single().encryptedMetadata).toString())
                }
            }
            Log.i(TAG, "Read-only weekly history documents=${docs.size} queued=${queue.count()} pending=${receipt != null} ageDays=$age")
            return@runBlocking
        }
        check(config.getPreservingErrors(pending) == null)
        val settings = config.getTransactionMetadataSettings()
        if (phase == "weekly") {
            check(!settings.saveToNetwork && queue.count() == 0 && remote().isEmpty())
            val balance = checkNotNull(sdk.walletManagerOrNull()?.sdk?.identities?.fetchBalance(owner))
            check(CreditBalanceInfo(balance).isBalanceEnough()) { "Fund the testnet identity before starting TM-07" }
            check(!evidence.contains("pid") && evidence.edit().putInt("pid", Process.myPid()).commit())
            val now = System.currentTimeMillis()
            config.set(lastPush, now - 6 * DAY)
            config.setTransactionMetadataSettings(settings.copy(
                saveToNetwork = true, saveFrequency = TxMetadataSaveFrequency.oncePerWeek,
                savePrivateMemos = true, saveTaxCategory = true
            ))
            config.set(DashPayConfig.TRANSACTION_METADATA_SAVE_AFTER, now - DAY)
            add(0)
            app.metadataProvider().setTransactionTaxCategory(ids[0], TaxCategory.Expense)
            add(1)
            val original = queue.load()
            check(original.size == 3 && original.map { it.txId }.distinct() == ids.take(2))
            // At exactly seven days the strict weekly comparison still holds the original rows.
            sync.maybePublishChangeCache(now)
            sync.maybePublishChangeCache(now + DAY)
            check(queue.load() == original && queue.load().map { it.id } == original.map { it.id })
            check(config.getPreservingErrors(lastPush) == now - 6 * DAY && remote().isEmpty())
            Log.i(TAG, "Recent and exact seven-day checks held all three edits")

            // No direct publish calls below. initSync arms the real ticker, which emits immediately
            // and again every three minutes. Count publish batches, excluding journal lookups.
            val starts = AtomicInteger()
            val initialTick = CompletableDeferred<Unit>()
            val repeatTick = CompletableDeferred<Unit>()
            val logger = LoggerFactory.getLogger(PlatformSynchronizationService::class.java) as Logger
            val observer = object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.message.startsWith("publishing {} tx metadata items to platform")) starts.incrementAndGet()
                    if (event.message.startsWith("TxMetadata publish: not publishing")) {
                        if (starts.get() == 0) initialTick.complete(Unit) else repeatTick.complete(Unit)
                    }
                }
            }.apply { start() }
            logger.addAppender(observer)
            try {
                config.set(lastPush, System.currentTimeMillis())
                sync.initSync(runFirstUpdateBlocking = false)
                withTimeout(30_000) { initialTick.await() }
                check(starts.get() == 0 && queue.count() == 3)
                val dueAt = System.currentTimeMillis()
                config.set(lastPush, dueAt - 8 * DAY)
                Log.i(TAG, "Initial timer pass held the queue. Weekly interval now expired")
                withTimeout(540_000) {
                    while ((config.getPreservingErrors(lastPush) ?: 0) < dueAt) {
                        check(config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) != true) {
                            "Scheduled publish failed. Use inspect before any further tests on this clone"
                        }
                        delay(250)
                    }
                }
                val savedAt = checkNotNull(config.getPreservingErrors(lastPush))
                check(queue.count() == 0 && starts.get() == 1)
                val document = verify(0..1)
                // A later eligible edit proves that the next skip isn't just an empty queue.
                add(2)
                val held = queue.load().single()
                check(evidence.edit().putString("document", document).putLong("lastPush", savedAt)
                    .putLong("row", held.id).putLong("time", held.cacheTimestamp).commit())
                Log.i(TAG, "Weekly ticker published one document for two transactions. Waiting for next tick")
                withTimeout(300_000) { repeatTick.await() }
                check(starts.get() == 1)
                checkHeldEdit()
                Log.i(TAG, "Repeat ticker pass held the next edit and kept the same document and save time")
            } finally {
                logger.detachAppender(observer)
                observer.stop()
            }
            return@runBlocking
        }

        check(evidence.getInt("pid", Process.myPid()) != Process.myPid())
        check(settings.saveToNetwork && settings.saveFrequency == TxMetadataSaveFrequency.oncePerWeek)
        checkHeldEdit()
        if (phase == "restart") {
            // Past the short throttle, but still inside the new weekly interval.
            repeat(2) { sync.maybePublishChangeCache(System.currentTimeMillis() + DAY) }
            checkHeldEdit()
            Log.i(TAG, "Restart kept the same weekly document, save time and pending row")
            return@runBlocking
        }

        // Complete TM-07 on the same clone. Consume the held edit alongside nine new IDs.
        val ten = settings.copy(saveFrequency = TxMetadataSaveFrequency.afterTenTransactions)
        val tick = System.currentTimeMillis() + DAY
        config.setTransactionMetadataSettings(ten)
        app.metadataProvider().setTransactionTaxCategory(ids[2], TaxCategory.Expense)
        for (i in 3..10) add(i)
        check(queue.count() == 10 && queue.load().map { it.txId }.distinct().size == 9)
        sync.maybePublishChangeCache(tick)
        check(queue.count() == 10 && verify(0..1) == evidence.getString("document", null))
        add(11)
        repeat(2) { sync.maybePublishChangeCache(tick) }
        check(queue.count() == 0)
        verify(0..1, 2..11)
        config.setTransactionMetadataSettings(ten.copy(saveFrequency = TxMetadataSaveFrequency.afterEveryTransaction))
        add(12)
        repeat(2) { sync.maybePublishChangeCache(tick) }
        check(queue.count() == 0)
        verify(0..1, 2..11, 12..12)
        config.setTransactionMetadataSettings(settings.copy(saveToNetwork = false))
        app.metadataProvider().setTransactionMemo(ids[12], "local-$run")
        repeat(2) { sync.maybePublishChangeCache(tick) }
        check(queue.load().single().memo == "local-$run")
        check(verify(0..1, 2..11, 12..12) == evidence.getString("document", null))
        Log.i(TAG, "Nine/ten distinct, after-every and off passed. Only the local-only edit remains")
    }
}
