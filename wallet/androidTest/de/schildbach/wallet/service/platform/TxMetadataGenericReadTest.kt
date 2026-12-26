package de.schildbach.wallet.service.platform

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.config.SdkConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class TxMetadataGenericReadTest {
    @Test
    fun firstPageMatchesLegacyDocuments() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("txMetadataTestnet") == "true")
        val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$OWNER"}]"""
        val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""

        Sdk.create(SdkConfig(network = Network.TESTNET)).use { sdk ->
            sdk.contracts.fetch(WALLET_UTILS_CONTRACT).use { contract ->
                val result = sdk.documents.search(contract, "txMetadata", where, order, limit = fixtures.size)
                val docs = JSONObject(checkNotNull(result)).getJSONArray("documents")
                assertEquals(fixtures.size, docs.length())
                for ((index, expected) in fixtures.withIndex()) {
                    val doc = docs.getJSONObject(index)
                    assertEquals(expected.id, doc.getString("\$id"))
                    assertEquals(OWNER, doc.getString("\$ownerId"))
                    assertEquals(expected.updatedAt, doc.getLong("\$updatedAt"))
                    assertEquals(1, doc.getInt("\$revision"))
                    assertEquals(4, doc.getInt("keyIndex"))
                    assertEquals(expected.encryptionKeyIndex, doc.getInt("encryptionKeyIndex"))
                    val ciphertext = Base64.getDecoder().decode(doc.getString("encryptedMetadata"))
                    val digest = MessageDigest.getInstance("SHA-256").digest(ciphertext)
                    assertEquals(expected.sha256, digest.joinToString("") { "%02x".format(it) })
                }
            }
        }
    }

    private data class Fixture(val id: String, val updatedAt: Long, val encryptionKeyIndex: Int, val sha256: String)

    private companion object {
        const val WALLET_UTILS_CONTRACT = "7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm"
        const val OWNER = "GWxo63N5g9op3JBoMEtR39SMjSN25ieAwh5h8LQb986z"

        // Public testnet data read through legacy TxMetadata.get(owner) on 2026-12-08.
        // The hashes cover TxMetadataDocument.encryptedMetadata, including its IV.
        val fixtures = listOf(
            Fixture("1SQge7Uyj8NbG5EsNDaiBicMikLDyqsmWpFaLwhLUsH", 1790575119501L, 1,
                "da3afa961f676c86ed686d361c317d4482d28d3a225c4a41abca0921b63d2cae"),
            Fixture("FDDkLVLNPTBo2eym2zAkEPwpZX8toVEmQUoYcNNuLRDP", 1790575663510L, 3,
                "32928250366ed45312f32cff0c81ac245b2b47fb423f64891ec1c33ec1f37266"),
            Fixture("34XDNzN9B1B6bVsPweyijo33hK8SxjJ5yPSyfQB5QFQF", 1790577833050L, 4,
                "79a5e98a6f9cfab5fe8b1788203b9e8da78b2ff3cca085e81585eb51b132dd66")
        )
    }
}
