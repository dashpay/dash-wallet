package de.schildbach.wallet.service.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.Network
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.wallet.TxMetadataItem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TxMetadataGenericCreateTest {
    @Test
    fun legacyWalletReadsInt05Document() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val ownerArg = args.getString("txMetadataWriteOwner")
        val confirmedId = args.getString("txMetadataDocumentId")
        val preflight = args.getString("txMetadataPreflight") == "true"
        assumeTrue(preflight || !confirmedId.isNullOrBlank() || !ownerArg.isNullOrBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        val repo = app.platformRepo()
        val params = repo.platform.params
        check(params.id == TestNet3Params.get().id) { "A testnet wallet is required" }
        Context.propagate(Context.getOrCreate(params))
        val identities = app.identityRepository()
        if (identities.blockchainIdentity == null) identities.init()
        val identity = checkNotNull(identities.blockchainIdentity) { "No registered testnet identity" }
        val owner = identity.uniqueIdentifier
        ownerArg?.let { assertEquals(Identifier.from(it), owner) }
        val encryptionKey = repo.getWalletEncryptionKey()
        check(!checkNotNull(repo.walletApplication.wallet).isEncrypted || encryptionKey != null) {
            "Unlock the test wallet first"
        }

        val service = app.sdkService()
        service.ensureStarted()
        val manager = checkNotNull(service.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        val contract = checkNotNull(SystemContractIds(params).contractId(SystemContractIds.WALLET_UTILS))
        val legacy = repo.platform.platform
        val quorumKeys = parseQuorumThresholdKeys(checkNotNull(manager.sdk.system.currentQuorumsInfo()))
        legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorumKeys })
        val memo = "int05 generic txMetadata testnet round trip"
        val txId = Sha256Hash.hash(memo.toByteArray(Charsets.UTF_8))
        val fixture = TxMetadataItem(
            txId, timestamp = 1_780_000_000_000L, memo = memo, exchangeRate = 42.125,
            currencyCode = "USD", service = "testnet", otherData = mapOf("fixture" to "int05-publisher")
        )

        // Supplying a confirmed ID repeats only the legacy read, including after an interrupted run.
        val publisher = SdkTxMetadataPublisher(service, SystemContractIds(params))
        val id = confirmedId?.let { Identifier.from(it) } ?: run {
            val wallet = manager.wallets.value.values.singleOrNull() ?: error("No single SDK wallet is bound")
            check(wallet.dashpay.syncState(owner.toBuffer()) != null) { "Identity is not managed by this SDK wallet" }
            if (preflight) {
                check(checkNotNull(identities.getIdentityBalance()).balance > 0) { "Testnet identity is unfunded" }
                Log.i(TAG, "Testnet fixture ready owner=$owner")
                return@runBlocking
            }
            var submitted: Identifier? = null
            publisher.publish(identity, listOf(fixture), { false }) { id, range ->
                Log.i(TAG, "int05 confirmed document=$id owner=$owner")
                assertEquals(0..0, range)
                submitted = id
            }
            checkNotNull(submitted)
        }

        val query = DocumentQuery.Builder().where("\$id", "==", id).limit(1).build()
        val document = checkNotNull((1..10).firstNotNullOfOrNull { attempt ->
            if (attempt > 1) delay(1_000)
            legacy.documents.get(contract, "txMetadata", query).singleOrNull()
        }) { "Legacy client could not find confirmed document $id" }
        val fetched = TxMetadataDocument(document)
        assertEquals(id.toString(), fetched.id)
        assertEquals(owner, fetched.ownerId)
        assertEquals(contract, fetched.dataContractId)
        assertEquals(1L, fetched.revision)
        assertEquals(TxMetadataDocument.VERSION_PROTOBUF, fetched.encryptedMetadata.first().toInt())
        val item = identity.decryptTxMetadata(fetched, encryptionKey).single()
        // The earlier legacy-encrypted fixture contains just the transaction ID and memo.
        if (id.toString() != "HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s") {
            assertEquals(fixture.toProtobuf(), item.toProtobuf())
        }
        assertTrue(publisher.hasPublished(owner, Sha256Hash.of(fetched.encryptedMetadata).toString()))
        assertArrayEquals(txId, item.txId)
        assertEquals(memo, item.memo)
        val restored = SdkTxMetadataQueries(service, SystemContractIds(params))
            .fetch(owner, identity.index, checkNotNull(fetched.updatedAt))
            .entries.single { it.key.id == fetched.id }
        assertEquals(item.toProtobuf(), restored.value.single().toProtobuf())
        Log.i(TAG, "SDK restore and legacy wallet decoded the same fields for document=$id")
    }

    private companion object {
        const val TAG = "TxMetadataRoundTrip"
    }
}
