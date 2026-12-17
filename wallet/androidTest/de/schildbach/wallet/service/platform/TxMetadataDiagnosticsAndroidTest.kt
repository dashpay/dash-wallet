package de.schildbach.wallet.service.platform

import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.service.WalletTransactionMetadataProvider
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDecryptProbe
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDocument
import de.schildbach.wallet.service.platform.sdk.TxMetadataDecryptProbeSource
import de.schildbach.wallet.service.platform.sdk.decodeTxMetadata
import de.schildbach.wallet.service.platform.sdk.encryptTxMetadata
import de.schildbach.wallet.service.platform.sdk.txMetadataBatches
import de.schildbach.wallet.service.platform.sdk.txMetadataProperties
import de.schildbach.wallet.ui.more.ContactSupportViewModel
import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.common.util.Constants
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.slf4j.LoggerFactory

/** Synthetic data only. No document submission, identity, or icon download is required. */
@RunWith(AndroidJUnit4::class)
class TxMetadataDiagnosticsAndroidTest {
    @Test
    fun restorePublishAndProbeKeepPrivateFieldsOutOfDiagnostics() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val params = TestNet3Params.get()
        Context.propagate(Context.getOrCreate(params))
        val tx = Transaction(params)
        val txId = TxId(tx.txId.bytes)
        val item = TxMetadataItem(
            txId = txId.bytes.reversedArray(), timestamp = 1780000000123L, memo = "txpriv-memo\\nsecond line",
            exchangeRate = 47.2389, currencyCode = "XPR", taxCategory = "expense",
            service = "txpriv-service", customIconUrl = "invalid:txpriv-icon", giftCardNumber = "0042650198334712",
            giftCardPin = "087452", merchantName = "txpriv-merchant", originalPrice = 81.7832,
            barcodeValue = "txpriv-barcode", barcodeFormat = "QR_CODE", merchantUrl = "https://example.invalid/txpriv-link",
            otherData = mapOf("note" to "txpriv-extra"), order = "txpriv-order",
            giftCardChallenge = "txpriv-challenge", index = 2
        )
        val batch = txMetadataBatches(listOf(item)).single()
        val payload = Base64.getEncoder().encodeToString(batch.toByteArray())
        val forbidden = listOf("txpriv-", "0042650198334712", "087452", "47.2389", "81.7832", "XPR",
            "1780000000123", "QR_CODE", payload, txId.toString())
        fun checkClean(output: String) {
            assertTrue("Sensitive fixture field in diagnostic output", forbidden.none { it in output })
        }

        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val providerLog = LoggerFactory.getLogger(WalletTransactionMetadataProvider::class.java) as Logger
        val previousLevel = providerLog.level
        val layout = PatternLayout().apply {
            this.context = root.loggerContext
            pattern = "%msg%n%ex"
            start()
        }
        val output = StringBuffer()
        val capture = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) { output.append(layout.doLayout(event)) }
        }.apply { start() }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val config = app.config()
        val owner = Identifier.from(UUID.randomUUID().toString().toByteArray().copyOf(32))
        val journal = TxMetadataPublishJournal(config, owner)
        val run = "privacy-$owner"
        val file = File(context.filesDir, WalletApplication.LOG_DIRECTORY + "/wallet.log")
        val before = file.length()
        root.addAppender(capture)
        providerLog.level = Level.DEBUG
        try {
            val key = ByteArray(32) { 34 }
            val envelope = encryptTxMetadata(batch, key)
            val props = txMetadataProperties(4, 77, envelope)
            assertEquals(setOf("keyIndex", "encryptionKeyIndex", "encryptedMetadata"), props.keys().asSequence().toSet())
            assertEquals(4, props.getInt("keyIndex"))
            assertEquals(77, props.getInt("encryptionKeyIndex"))
            assertEquals(org.bitcoinj.core.Utils.HEX.encode(envelope), props.getString("encryptedMetadata"))
            val document = SdkTxMetadataDocument("fixture", null, 12345L, 4, 77, envelope)
            val docs = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val dao = db.transactionMetadataDao()
            dao.insert(TransactionMetadata(txId, 0L, Coin.ZERO, TransactionCategory.Invalid))
            val provider = WalletTransactionMetadataProvider(
                dao, db.addressMetadataDao(), db.iconBitmapDao(), app.platformRepo().walletApplication,
                db.giftCardDao(), db.transactionRecordsDao(), db.swapOrderDao(), queue, docs, config, app.metadataSource()
            )
            val restore = TxMetadataRestore(provider, queue, docs)
            restore.restore(run, config) { _, _ -> mapOf(document to decodeTxMetadata(envelope, key)) }
            assertEquals(1, restore.status.value.applied)
            val row = checkNotNull(dao.load(txId))
            val card = db.giftCardDao().getCardForTransaction(txId.bytes).single()
            check(row.memo == item.memo && card.pin == item.giftCardPin && card.number == item.giftCardNumber)
            journal.record(envelope, listOf(TransactionMetadataCacheItem(row, card, item.customIconUrl)))
            checkClean(checkNotNull(config.get(stringPreferencesKey("pending_txmetadata_create_$owner"))))
            provider.syncTransaction(tx)
            check(tx.memo == item.memo)
            dao.updateExchangeRate(txId, "XPR", "txpriv-invalid-rate")
            tx.exchangeRate = null
            provider.syncTransaction(tx)
            assertTrue(Constants.PRIVATE_HTTP_CLIENT.interceptors.isEmpty())

            // Probe payloads are plaintext in base64. Failures may contain raw JSON in nested causes.
            var fail = false
            val source = object : TxMetadataDecryptProbeSource {
                override suspend fun boundWalletIdOrNull() = "txpriv-wallet"
                override suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray) = true
                override suspend fun fetchEncryptedDocuments(
                    walletIdHex: String, ownerId: ByteArray, contractId: ByteArray, documentType: String, sinceMs: Long
                ): String {
                    if (fail) throw IllegalArgumentException("txpriv-error", Exception(payload))
                    return """[{"id":"txpriv-doc","payload":"$payload"}]"""
                }
            }
            val probe = SdkTxMetadataDecryptProbe(source, { owner.toString() }, { owner }, { 1 })
            assertTrue(probe.runProof().contains("verdict=PROVEN"))
            fail = true
            assertTrue(probe.runProof().startsWith("failed:"))
            val logged = output.toString()
            assertTrue(logged.contains("Platform metadata merged"))
            assertTrue(logged.contains("Failed to parse metadata exchange rate"))
            assertTrue(logged.contains("verdict=PROVEN") && logged.contains("SDK fetch failed"))
            checkClean(logged)
            val written = java.io.RandomAccessFile(file, "r").use {
                it.seek(before)
                ByteArray((it.length() - before).toInt()).also(it::readFully).decodeToString()
            }
            assertTrue(written.contains("TxMetadata fetch summary"))
            checkClean(written)
            val authority = context.packageName + ".file_attachment"
            FileProvider.getUriForFile(context, authority, file)
            val oldLog = File(context.filesDir, "log/wallet.log")
            val denied = runCatching { FileProvider.getUriForFile(context, authority, oldLog) }.exceptionOrNull()
            check(denied is IllegalArgumentException)

            // Report generation also collects any saved crash traces. Opt in only on a disposable install.
            if (InstrumentationRegistry.getArguments().getString("checkSupportReport") == "true") {
                val model = withContext(Dispatchers.Main) {
                    ContactSupportViewModel(
                        app.configuration(), context.applicationContext as WalletApplication,
                        app.packageInfoProvider(), config, app.diagnosticSyncState(), app.shadowSync(), app.sdkService()
                    )
                }
                val (text, attachments) = model.createReport("Privacy test", false, false, true, true)
                checkClean(text)
                val names = attachments.map { checkNotNull(it.lastPathSegment) }
                check(names.any { it.startsWith("wallet.log") } && "logcat.txt" in names)
                check(names.any { it.startsWith("wallet-dump.") })
                check(names.none { it.startsWith("tx-metadata-documents.") })
                for (uri in attachments) {
                    checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        val stream = if (uri.lastPathSegment!!.endsWith(".gz")) GZIPInputStream(input) else input
                        stream.bufferedReader().forEachLine { line ->
                            check("txpriv-" !in line && "0042650198334712" !in line && "087452" !in line && payload !in line)
                        }
                    }
                }
                android.util.Log.i("TxPrivacyTest", "Verified support report and " + names.size + " attachments")
            }
        } finally {
            root.detachAppender(capture)
            providerLog.level = previousLevel
            capture.stop()
            layout.stop()
            db.close()
            journal.clear()
            config.remove(longPreferencesKey("tx_metadata_restore_v2_$run"))
        }
    }
}
