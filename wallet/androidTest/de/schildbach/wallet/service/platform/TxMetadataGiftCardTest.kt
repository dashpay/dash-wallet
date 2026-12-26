package de.schildbach.wallet.service.platform

import android.os.Build
import android.util.Log
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.ContactSupportViewModel
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dashfoundation.dashsdk.Network
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** TM-06/08/12. Opt in only on a disposable funded testnet emulator. No gift card purchase or email. */
@RunWith(AndroidJUnit4::class)
class TxMetadataGiftCardTest {
    private companion object { const val TAG = "TxGiftTest" }

    private class Fixture(run: String) {
        val marker = "g" + run.replace("-", "").take(15)
        private val digits = Sha256Hash.hash(run.toByteArray()).map { (it.toInt() and 255) % 10 }.joinToString("")
        val number = "00" + digits.take(14)
        val pin = "0" + digits.takeLast(9)
        val wire = (0..3).map { Sha256Hash.hash("tm-gift-$run-$it".toByteArray()) }
        val ids = wire.map { TxId(it.reversedArray()) }
        val sentTimes = longArrayOf(0, 0, 1780000000125L)

        // Keep expected projections independent of the production queue's selectFields/mergeFields.
        fun item(i: Int, categories: Boolean, details: Boolean, map: Boolean = false) = TxMetadataItem(
            wire[i], timestamp = if (details) sentTimes[i] else null,
            memo = if (details) "Café $marker-memo-$i" else null,
            exchangeRate = if (details) 47.238941 else null,
            currencyCode = if (details) "USD" else null,
            taxCategory = if (categories) "expense" else null,
            service = if (categories) "$marker-service-$i" else null,
            customIconUrl = if (details) "https://example.invalid/$marker-icon-$i" else null,
            giftCardNumber = if (details) number else null,
            giftCardPin = if (details) pin else null,
            merchantName = if (details) "$marker-商店" else null,
            originalPrice = if (details) 81.78329 else null,
            barcodeValue = if (details) "$marker-barcode-$i" else null,
            barcodeFormat = if (details) "QR_CODE" else null,
            merchantUrl = if (details) "https://example.invalid/$marker-link-$i" else null,
            otherData = if (map) mapOf("ref" to "$marker-extra", "note" to "é") else null,
            order = if (details) "$marker-order-$i" else null,
            giftCardChallenge = if (details) "$marker-challenge-$i" else null,
            index = if (details) i else null
        )

        fun row(i: Int, now: Long): TransactionMetadataCacheItem {
            val value = item(i, true, true)
            return TransactionMetadataCacheItem(
                now, ids[i], value.timestamp, TaxCategory.Expense, value.currencyCode, value.exchangeRate.toString(),
                value.memo, value.service, value.customIconUrl, value.giftCardNumber, value.giftCardPin, value.merchantName,
                value.originalPrice, value.barcodeValue, value.barcodeFormat, value.merchantUrl, value.order,
                value.giftCardChallenge, value.index
            )
        }

        val batches get() = listOf(
            listOf(item(0, true, false)),
            listOf(item(0, false, true), item(1, false, true)),
            listOf(item(1, true, false)),
            // otherData exists on the wire but has no Room queue column.
            listOf(item(2, true, true, map = true), TxMetadataItem(wire[3], 0L, memo = "", originalPrice = 0.0, index = 0))
        )
    }

    @Test
    fun filtersLegacyReadbackAndDiagnostics() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("giftPhase")
        assumeTrue(phase in setOf("publish", "verify"))
        val run = UUID.fromString(args.getString("giftRun")).toString()
        val owner = checkNotNull(args.getString("giftOwner"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WalletApplication
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val params = app.platformRepo().platform.params
        check(params.id == TestNet3Params.get().id)
        Context.propagate(Context.getOrCreate(params))
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        val manager = checkNotNull(sdk.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        val reader = SdkTxMetadataQueries(sdk)
        val config = app.config()
        val original = config.getTransactionMetadataSettings()
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val sync = app.platformSync() as PlatformSynchronizationService
        val fixture = Fixture(run)
        // Use the same timestamp in the transaction table and on the wire. Re-importing the
        // first rate also applies the wire timestamp, which controls Future eligibility.
        val guard = File(context.noBackupFilesDir, "gift-test-$run")
        if (phase == "verify") {
            val times = guard.readLines().map(String::toLong)
            check(times.size == 2)
            times.forEachIndexed { i, time -> fixture.sentTimes[i] = time }
        }
        val privacy = PrivacyScan(fixture)
        val wm = WorkManager.getInstance(context)
        val workName = PublishTransactionMetadataOperation.uniqueWorkName(run)
        fun work() = wm.getWorkInfosForUniqueWork(workName).get().singleOrNull()
        check(!original.saveToNetwork && config.getPreservingErrors(pending) == null)
        suspend fun history() = reader.fetch(owner, 0).filterValues { batch ->
            batch.any { row -> fixture.wire.any { it.contentEquals(row.txId) } }
        }
        suspend fun verifyBatches(count: Int) = history().also { docs ->
            check(docs.size == count) { "Expected $count fixture documents, found " + docs.size }
            for (batch in fixture.batches.take(count)) {
                val expected = batch.map { it.toProtobuf() }
                check(docs.values.count { rows -> rows.map { it.toProtobuf() } == expected } == 1) {
                    "Unexpected field value, presence or duplication after batch $count"
                }
            }
        }
        suspend fun insert(i: Int, oversized: Boolean) {
            val now = System.currentTimeMillis()
            check(now > config.getSaveAfterTimestamp())
            fixture.sentTimes[i] = now
            guard.appendText("$now\n")
            val id = fixture.ids[i]
            db.withTransaction {
                check(!db.transactionMetadataDao().exists(id))
                db.transactionMetadataDao().insert(TransactionMetadata(id, now, Coin.ZERO, TransactionCategory.Sent))
                val row = fixture.row(i, now)
                if (oversized) row.memo = checkNotNull(row.memo).padEnd(5000, 'x')
                queue.insert(row)
            }
        }
        if (phase == "publish") {
            check(queue.count() == 0 && work() == null && history().isEmpty())
            check(guard.createNewFile()) { "Already attempted. Do not replay an uncertain submission." }
            val lastPast = DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE
            val previousPast = config.getPreservingErrors(lastPast)
            val future = original.copy(
                saveToNetwork = true, saveFrequency = TxMetadataSaveFrequency.afterEveryTransaction,
                savePaymentCategory = false, saveTaxCategory = false, saveExchangeRates = false,
                savePrivateMemos = false, saveGiftcardInfo = false
            )
            check(!future.isValid())
            val categories = future.copy(savePaymentCategory = true, saveTaxCategory = true)
            val details = future.copy(saveExchangeRates = true, savePrivateMemos = true, saveGiftcardInfo = true)
            try {
                config.setTransactionMetadataSettings(categories)
                // Keep the actual ticker outside the eligibility window. Only the explicit ticks below advance time.
                delay(20)
                insert(0, oversized = true)
                config.set(lastPast, Long.MAX_VALUE)
                PublishTransactionMetadataOperation(context).create(run).enqueue().result.get()
                withTimeout(180_000) { while (work()?.state?.isFinished != true) delay(200) }
                val failed = checkNotNull(work())
                check(failed.state == WorkInfo.State.FAILED && failed.outputData.keyValueMap.isNotEmpty())
                privacy.checkText("worker output", failed.outputData.toString())
                check(config.getPreservingErrors(pending) == null && history().isEmpty())
                val held = queue.load().single()
                check(held.txId == fixture.ids[0] && held.memo?.length == 5000)
                privacy.report(context, app, "failure")
                Log.i(TAG, "Failed worker retained the only edit. No document submitted.")
                held.memo = fixture.item(0, true, true).memo
                queue.insert(held)
                suspend fun tick(n: Int) {
                    check(queue.load().all { it.txId in fixture.ids.take(2) })
                    sync.maybePublishChangeCache(System.currentTimeMillis() + 7 * 60_000)
                    check(config.getPreservingErrors(pending) == null) { "Pending create. Stop and reconcile." }
                    verifyBatches(n)
                    Log.i(TAG, "Verified Future batch $n")
                }
                tick(1)
                check(queue.load().single().let { it.memo != null && it.giftCardPin != null && it.service == null })
                config.setTransactionMetadataSettings(details)
                insert(1, oversized = false)
                tick(2)
                check(queue.load().single().let { it.txId == fixture.ids[1] && it.service != null && it.giftCardPin == null })
                config.setTransactionMetadataSettings(categories)
                tick(3)
                check(queue.count() == 0)
                tick(3) // Repeating an empty pass must not publish anything.
                check(queue.count() == 0)
            } finally {
                config.setTransactionMetadataSettings(original)
                if (previousPast == null) config.remove(lastPast) else config.set(lastPast, previousPast)
            }
            SdkTxMetadataPublisher(sdk).publish(owner, fixture.batches.last(), { false }) { _, range ->
                check(range == 0..1)
            }
            verifyBatches(4)
            privacy.report(context, app, "success")
            return@runBlocking
        }

        val saved = verifyBatches(4)
        check(queue.count() == 0)
        val failed = checkNotNull(work())
        check(failed.state == WorkInfo.State.FAILED && failed.outputData.keyValueMap.isNotEmpty())
        privacy.checkText("persisted worker error", failed.outputData.toString())
        val repo = app.platformRepo()
        val identities = app.identityRepository()
        if (identities.blockchainIdentity == null) identities.init()
        val identity = checkNotNull(identities.blockchainIdentity)
        check(identity.uniqueIdentifier.toString() == owner)
        val unlock = repo.getWalletEncryptionKey()
        val legacy = repo.platform.platform
        val quorums = parseQuorumThresholdKeys(checkNotNull(manager.sdk.system.currentQuorumsInfo()))
        legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorums })
        val contract = Identifier.from(WALLET_UTILS_ID)
        for ((document, rows) in saved) {
            val query = DocumentQuery.Builder().where("\$id", "==", Identifier.from(document.id)).limit(1).build()
            val remote = TxMetadataDocument(legacy.documents.get(contract, "txMetadata", query).single())
            check(remote.id == document.id && remote.ownerId.toString() == owner && remote.dataContractId == contract)
            check(remote.encryptedMetadata.contentEquals(document.encryptedMetadata))
            check(remote.encryptedMetadata.first().toInt() == TxMetadataDocument.VERSION_PROTOBUF)
            val decoded = identity.decryptTxMetadata(remote, unlock)
            check(decoded.size == rows.size)
            decoded.zip(rows).forEach { (old, fresh) -> assertMatchesLegacy(old, fresh) }
        }
        Log.i(TAG, "Legacy parity verified for ${saved.size} documents and ${saved.values.flatten().size} items")
        privacy.report(context, app, "restart")
    }

    /** Search for each canary even when embedded in a hex or Base64 dump of a larger message. */
    private class PrivacyScan(fixture: Fixture) {
        private val forbidden = buildSet {
            for (value in listOf(fixture.marker, fixture.number, fixture.pin)) {
                add(value)
                val bytes = value.toByteArray()
                val hex = Utils.HEX.encode(bytes)
                add(hex)
                add(hex.uppercase())
                for (offset in 0..2) {
                    val size = (bytes.size - offset) / 3 * 3
                    add(Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, offset + size)))
                }
            }
        }

        fun checkText(surface: String, text: String) {
            check(forbidden.none { text.contains(it) }) { "Sensitive gift card fixture detected in $surface" }
        }

        private fun scan(surface: String, stream: InputStream, gzip: Boolean) {
            val source = if (gzip) GZIPInputStream(stream) else stream
            source.reader(Charsets.ISO_8859_1).use { reader ->
                val buffer = CharArray(64 * 1024)
                var tail = ""
                while (true) {
                    val size = reader.read(buffer)
                    if (size < 0) break
                    val chunk = tail + String(buffer, 0, size)
                    checkText(surface, chunk)
                    tail = chunk.takeLast(64)
                }
            }
        }

        suspend fun report(context: WalletApplication, app: TxMetadataTestEntryPoint, stage: String) {
            val model = withContext(Dispatchers.Main) {
                ContactSupportViewModel(
                    app.configuration(), context, app.packageInfoProvider(), app.config(),
                    app.diagnosticSyncState(), app.shadowSync(), app.sdkService()
                )
            }
            val (body, attachments) = model.createReport("Testnet diagnostic check", false, false, true, true)
            checkText("report body", body)
            val names = attachments.map { checkNotNull(it.lastPathSegment) }
            check(names.any { it.startsWith("wallet.log") } && "logcat.txt" in names)
            check(names.any { it.startsWith("wallet-dump.") } && names.none { it.startsWith("tx-metadata-documents.") })
            for (uri in attachments) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use {
                    scan("report attachment", it, uri.lastPathSegment!!.endsWith(".gz"))
                }
            }
            val logs = listOf(WalletApplication.LOG_DIRECTORY, "sdk-logs", "datastore")
            for (path in logs) {
                val files = File(context.filesDir, path).walkTopDown().filter { it.isFile && it.length() > 0 }.toList()
                check(files.isNotEmpty()) { "Missing $path" }
                for (file in files) file.inputStream().use { scan(path, it, file.name.endsWith(".gz")) }
                Log.i(TAG, "$stage $path files=" + files.size + " matches=0")
            }
            Log.i(TAG, "$stage report body and " + names.size + " attachments including logcat matches=0")
        }
    }
}
