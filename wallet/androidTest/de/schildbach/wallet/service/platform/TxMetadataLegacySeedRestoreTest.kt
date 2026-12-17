package de.schildbach.wallet.service.platform

import android.os.Process
import android.util.Log
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.WalletTransactionMetadataProvider
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.fetchTxMetadataDocuments
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import de.schildbach.wallet_test.BuildConfig
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dashfoundation.dashsdk.Network
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in on testnet. Only "publish" spends credits. Use "lookup" after an ambiguous write. */
@RunWith(AndroidJUnit4::class)
class TxMetadataLegacySeedRestoreTest {
    private val tag = "TxLegacySeed"

    private fun fixture(run: String) = TxMetadataItem(
        txId = Sha256Hash.hash(run.toByteArray()), timestamp = 1_780_000_000_123L,
        memo = "Legacy testnet · café $run", exchangeRate = 43.123456789, currencyCode = "USD",
        taxCategory = "expense", service = "gift", customIconUrl = "https://example.invalid/icon",
        giftCardNumber = "0012345678", giftCardPin = "0042", merchantName = "Café Test",
        originalPrice = 12.987654321, barcodeValue = "0001234", barcodeFormat = "QR_CODE",
        merchantUrl = "https://example.invalid/redeem", otherData = mapOf("ref" to "001", "note" to "é"),
        order = "test-0009", giftCardChallenge = "synthetic-challenge", index = 2
    )

    @Test
    fun legacyWriteAndFreshInt05Restore() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("legacyPhase")
        assumeTrue(phase in setOf("publish", "lookup", "restore"))
        val run = UUID.fromString(args.getString("legacyRun")).toString()
        val owner = Identifier.from(checkNotNull(args.getString("legacyOwner")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val repo = app.platformRepo()
        val params = repo.platform.params
        check(params.id == TestNet3Params.get().id)
        Context.propagate(Context.getOrCreate(params))
        val service = app.sdkService()
        service.ensureStarted()
        val manager = checkNotNull(service.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        check(BuildConfig.DASH_SDK_VERSION.startsWith("5.2.0-int05-"))
        val contracts = SystemContractIds(params)
        val contract = checkNotNull(contracts.contractId(SystemContractIds.WALLET_UTILS))
        val item = fixture(run)
        val index = ByteBuffer.wrap(item.txId).int and Int.MAX_VALUE
        val evidence = context.getSharedPreferences("legacy-metadata-$run", android.content.Context.MODE_PRIVATE)
        if (phase == "restore") {
            val id = checkNotNull(args.getString("legacyDocument"))
            check(evidence.getInt("pid", 0) != Process.myPid())
            check(service.loadedWalletIds().isEmpty()) { "Start with an empty int05 wallet store" }
            val seed = checkNotNull(repo.getWalletSeed())
            val walletId = service.bindAppWallet(checkNotNull(seed.mnemonicCode), seed.creationTimeSeconds)
            check(!service.isIdentityManaged(walletId, owner.toBuffer()))
            val found = service.discoverIdentities(walletId, startIndex = 0)
            check(found.any { it.contentEquals(owner.toBuffer()) })
            check(service.isIdentityManaged(walletId, owner.toBuffer()))
            Log.i(tag, "Fresh int05 seed bind and identity discovery passed pid=" + Process.myPid())
            val reader = SdkTxMetadataQueries(service, contracts)
            verifyImport(app, reader, owner, id, index, run, item)
            return@runBlocking
        }

        val identities = app.identityRepository()
        if (identities.blockchainIdentity == null) identities.init()
        val identity = checkNotNull(identities.blockchainIdentity)
        assertEquals(owner, identity.uniqueIdentifier)
        assertEquals(0, identity.index)
        val unlock = repo.getWalletEncryptionKey()
        val legacy = repo.platform.platform
        val quorumKeys = parseQuorumThresholdKeys(checkNotNull(manager.sdk.system.currentQuorumsInfo()))
        legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorumKeys })
        suspend fun matches() = manager.sdk.fetchTxMetadataDocuments(contract, owner, 0)
            .filter { it.encryptionKeyIndex == index }

        if (phase == "publish") {
            check(legacy.hasApp("wallet-utils"))
            check(checkNotNull(identities.getIdentityBalance()).balance > 0)
            check(matches().isEmpty() && !evidence.contains("pid")) { "Use lookup for an existing run" }
            check(evidence.edit().putInt("pid", Process.myPid()).commit())
            Log.i(tag, "Calling legacy publishTxMetaData pid=" + Process.myPid() + " index=$index")
            identity.publishTxMetaData(listOf(item), unlock, index, TxMetadataDocument.VERSION_PROTOBUF)
        }
        val saved = checkNotNull((1..10).firstNotNullOfOrNull { attempt ->
            if (attempt > 1) delay(1500)
            matches().ifEmpty { null }?.single()
        }) { "No matching document. Repeat lookup only." }
        Log.i(tag, "Testnet document=" + saved.id + " key=" + saved.keyIndex + " index=$index")
        val query = DocumentQuery.Builder().where("\$id", "==", Identifier.from(saved.id)).limit(1).build()
        val doc = TxMetadataDocument(legacy.documents.get(contract, "txMetadata", query).single())
        assertEquals(owner, doc.ownerId)
        assertEquals(contract, doc.dataContractId)
        assertEquals(1L, doc.revision)
        assertEquals(saved.id, doc.id)
        assertEquals(saved.keyIndex, doc.keyIndex)
        assertEquals(index, doc.encryptionKeyIndex)
        assertArrayEquals(saved.encryptedMetadata, doc.encryptedMetadata)
        assertEquals(item.toProtobuf(), identity.decryptTxMetadata(doc, unlock).single().toProtobuf())
        Log.i(tag, "Legacy readback matched all 19 fields document=" + doc.id)
    }

    private suspend fun verifyImport(
        app: TxMetadataTestEntryPoint, reader: SdkTxMetadataQueries, owner: Identifier,
        id: String, index: Int, run: String, item: TxMetadataItem
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val config = app.config()
        val key = "legacy-restore-$run"
        try {
            val documents = db.transactionMetadataDocumentDao()
            val queue = db.transactionMetadataCacheDao()
            val provider = WalletTransactionMetadataProvider(
                db.transactionMetadataDao(), db.addressMetadataDao(), db.iconBitmapDao(),
                app.platformRepo().walletApplication, db.giftCardDao(), db.transactionRecordsDao(),
                db.swapOrderDao(), queue, documents, config, app.metadataSource()
            )
            val isolated = object : TransactionMetadataProvider by provider {
                override fun fetchPlatformIcon(txId: TxId, iconUrl: String) = Unit
            }
            val restore = TxMetadataRestore(isolated, queue, documents)
            val tx = TxId(item.txId.reversedArray())
            var updated = 0L
            assertEquals(0, documents.countAllRequests())
            restore.restore(key, config) { since, progress ->
                assertEquals(0L, since)
                val decoded = reader.fetch(owner, 0, since, progress)
                val (doc, items) = decoded.entries.single { it.key.id == id }
                assertEquals(index, doc.encryptionKeyIndex)
                assertEquals(TxMetadataDocument.VERSION_PROTOBUF, doc.encryptedMetadata.first().toInt())
                assertEquals(item.toProtobuf(), items.single().toProtobuf())
                updated = doc.updatedAt
                Log.i(tag, "int05 decoded all 19 fields document=$id")
                decoded
            }
            assertEquals(TxMetadataRestoreStatus.Result.COMPLETE, restore.status.value.result)
            val expected = TransactionMetadataDocument(
                id, updated, tx, item.timestamp, TaxCategory.Expense, item.currencyCode, item.exchangeRate,
                item.memo, item.service, item.customIconUrl, item.giftCardNumber, item.giftCardPin,
                item.merchantName, item.originalPrice, item.barcodeValue, item.barcodeFormat,
                item.merchantUrl, item.order, item.giftCardChallenge, item.index
            )
            assertEquals(expected, documents.getTransactionMetadata(tx).single())
            val metadata = checkNotNull(db.transactionMetadataDao().load(tx))
            assertEquals(item.timestamp, metadata.timestamp)
            assertEquals(item.memo, metadata.memo)
            assertEquals(item.exchangeRate, metadata.rate?.toDouble())
            assertEquals(item.currencyCode, metadata.currencyCode)
            assertEquals(TaxCategory.Expense, metadata.taxCategory)
            assertEquals(item.service, metadata.service)
            assertEquals(GiftCard(
                tx, checkNotNull(item.merchantName), checkNotNull(item.originalPrice), item.giftCardNumber,
                item.giftCardPin, item.barcodeValue, BarcodeFormat.QR_CODE, item.merchantUrl,
                item.order, checkNotNull(item.index), item.giftCardChallenge
            ), db.giftCardDao().getCardForTransaction(tx.bytes).single())
            assertTrue(queue.load().isEmpty())
            Log.i(tag, "Room document, transaction and gift card matched. Restored documents=" +
                restore.status.value.applied + " skipped=" + restore.status.value.skipped)
        } finally {
            db.close()
            config.remove(longPreferencesKey("tx_metadata_restore_v2_$key"))
            config.remove(stringSetPreferencesKey("tx_metadata_unreadable_$key"))
        }
    }
}
