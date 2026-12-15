package de.schildbach.wallet.service.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.Network
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.wallet.TxMetadataItem
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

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
        var submitted: TxMetadataDocument? = null

        // Supplying a confirmed ID repeats only the legacy read, including after an interrupted run.
        val id = confirmedId?.let { Identifier.from(it) } ?: run {
            val wallet = manager.wallets.value.values.singleOrNull() ?: error("No single SDK wallet is bound")
            check(wallet.dashpay.syncState(owner.toBuffer()) != null) { "Identity is not managed by this SDK wallet" }
            val draft = TxMetadataDocument(identity.createTxMetadata(
                listOf(TxMetadataItem(txId, memo = memo)), encryptionKey, SecureRandom().nextInt(Int.MAX_VALUE),
                TxMetadataDocument.VERSION_PROTOBUF
            ).single())
            if (preflight) {
                check(checkNotNull(identities.getIdentityBalance()).balance > 0) { "Testnet identity is unfunded" }
                Log.i(TAG, "Testnet fixture ready owner=$owner")
                return@runBlocking
            }
            val properties = JSONObject()
                .put("keyIndex", draft.keyIndex)
                .put("encryptionKeyIndex", draft.encryptionKeyIndex)
                .put("encryptedMetadata", Utils.HEX.encode(draft.encryptedMetadata))
            submitted = draft
            val confirmed = manager.documentTransactions.create(
                wallet.handle, owner.toBuffer(), contract.toBuffer(), "txMetadata", properties.toString(),
                manager.signerHandle
            )
            val documentId = Identifier.from(JSONObject(confirmed).getString("\$id"))
            Log.i(TAG, "int05 confirmed document=$documentId owner=$owner")
            documentId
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
        submitted?.let {
            assertEquals(it.keyIndex, fetched.keyIndex)
            assertEquals(it.encryptionKeyIndex, fetched.encryptionKeyIndex)
            assertArrayEquals(it.encryptedMetadata, fetched.encryptedMetadata)
        }
        val item = identity.decryptTxMetadata(fetched, encryptionKey).single()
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
