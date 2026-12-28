package de.schildbach.wallet.service.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.service.platform.sdk.txMetadataIdentity
import de.schildbach.wallet.service.platform.sdk.txMetadataRootIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.Network
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dash.wallet.txmetadata.TxMetadataItem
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
        val params = de.schildbach.wallet.Constants.NETWORK_PARAMETERS
        check(params.id == TestNet3Params.get().id) { "A testnet wallet is required" }
        Context.propagate(Context.getOrCreate(params))
        val owner = checkNotNull(app.identityConfig().ownIdentityIdOrThrow())
        ownerArg?.let { assertEquals(it, owner) }
        val service = app.sdkService()
        service.ensureStarted()
        val manager = checkNotNull(service.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull())
        val managed = wallet.txMetadataIdentity(owner)
        val root = service.txMetadataRootIndex(managed)
        val reader = SdkTxMetadataQueries(service)
        val fixtureRun = args.getString("txMetadataRun")?.let { java.util.UUID.fromString(it) }
        val memo = "int05 generic txMetadata testnet round trip" + (fixtureRun?.let { " $it" } ?: "")
        val txId = Sha256Hash.hash(memo.toByteArray(Charsets.UTF_8))
        val fixture = TxMetadataItem(
            txId, timestamp = 1_780_000_000_000L, memo = memo, exchangeRate = 42.125,
            currencyCode = "USD", service = "testnet", otherData = mapOf("fixture" to "int05-publisher")
        )

        // Complete both SDK paths before initializing the independent legacy reader.
        val publisher = SdkTxMetadataPublisher(service)
        val before = reader.fetch(owner, 0)
        val existing = before.filterValues { items -> items.any { it.txId.contentEquals(txId) } }
        if (preflight) {
            check(checkNotNull(manager.sdk.identities.fetchBalance(owner)) > 0) { "Testnet identity is unfunded" }
            val otherOwner = org.bitcoinj.core.Base58.encode(ByteArray(32))
            val failure = runCatching { reader.fetch(otherOwner, 0) }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "SDK wallet does not manage the txMetadata owner")
            check(fixtureRun == null || existing.isEmpty()) { "Fixture already published" }
            Log.i(TAG, "Testnet fixture ready index=" + managed.registrationIndex + " root=$root documents=" + before.size)
            return@runBlocking
        }
        val id = confirmedId ?: run {
            check(fixtureRun != null && existing.isEmpty()) { "Use a fresh txMetadataRun UUID for a new submission" }
            var submitted: String? = null
            publisher.publish(owner, listOf(fixture), { false }) { id, range ->
                Log.i(TAG, "int05 confirmed document=$id owner=$owner")
                assertEquals(0..0, range)
                submitted = id
            }
            checkNotNull(submitted)
        }
        val restored = reader.fetch(owner, 0)
        val (saved, items) = restored.entries.single { it.key.id == id }
        if (fixtureRun != null) {
            assertEquals(root, saved.keyIndex)
            assertEquals(1, restored.values.flatten().count { it.txId.contentEquals(txId) })
            assertTrue(fixture.toProtobuf() == items.single().toProtobuf())
        }
        assertTrue(publisher.hasPublished(owner, Sha256Hash.of(saved.encryptedMetadata).toString()))

        val repo = app.platformRepo()
        val identities = app.identityRepository()
        if (identities.blockchainIdentity == null) identities.init()
        val identity = checkNotNull(identities.blockchainIdentity)
        assertEquals(owner, identity.uniqueIdentifier.toString())
        assertEquals(identity.index, managed.registrationIndex)
        val legacyKeys = checkNotNull(identity.identity)
        val legacyRoot = legacyKeys.getFirstPublicKey(
            org.dashj.platform.sdk.Purpose.ENCRYPTION, org.dashj.platform.sdk.SecurityLevel.MEDIUM
        ) ?: legacyKeys.getFirstPublicKey(
            org.dashj.platform.sdk.Purpose.AUTHENTICATION, org.dashj.platform.sdk.SecurityLevel.HIGH
        )
        assertEquals(checkNotNull(legacyRoot).id, root)
        val encryptionKey = repo.getWalletEncryptionKey()
        val contract = Identifier.from(WALLET_UTILS_ID)
        val legacy = repo.platform.platform
        val quorumKeys = parseQuorumThresholdKeys(checkNotNull(manager.sdk.system.currentQuorumsInfo()))
        legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorumKeys })
        val query = DocumentQuery.Builder().where("\$id", "==", Identifier.from(id)).limit(1).build()
        val document = checkNotNull((1..10).firstNotNullOfOrNull { attempt ->
            if (attempt > 1) delay(1_000)
            legacy.documents.get(contract, "txMetadata", query).singleOrNull()
        }) { "Legacy client could not find confirmed document $id" }
        val fetched = TxMetadataDocument(document)
        assertEquals(id, fetched.id)
        assertEquals(owner, fetched.ownerId.toString())
        assertEquals(contract, fetched.dataContractId)
        assertEquals(1L, fetched.revision)
        assertEquals(TxMetadataDocument.VERSION_PROTOBUF, fetched.encryptedMetadata.first().toInt())
        val item = identity.decryptTxMetadata(fetched, encryptionKey).single()
        // The earlier legacy-encrypted fixture contains just the transaction ID and memo.
        if (id != "HfNSs3JmrqZwna9QDoa2EbhmL7jtC7aybsRx8xaLEJ6s") {
            assertMatchesLegacy(item, fixture)
        }
        assertArrayEquals(saved.encryptedMetadata, fetched.encryptedMetadata)
        assertArrayEquals(txId, item.txId)
        assertTrue(memo == item.memo)
        assertMatchesLegacy(item, items.single())
        Log.i(TAG, "SDK restore and legacy wallet decoded the same fields for document=$id")
    }

    private companion object {
        const val TAG = "TxMetadataRoundTrip"
    }
}
