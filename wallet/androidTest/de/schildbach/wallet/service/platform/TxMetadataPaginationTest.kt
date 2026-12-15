package de.schildbach.wallet.service.platform

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.fetchTxMetadataDocuments
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.params.MainNetParams
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.config.SdkConfig
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.Platform
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TxMetadataPaginationTest {
    // Read-only comparison on a caller-selected mainnet history with >100 documents.
    @Test
    fun restoreMatchesLegacyDocumentIdCursor() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val ownerArgument = args.getString("txMetadataMainnetOwner")
        val since = args.getString("txMetadataMainnetSince")?.toLong()
        assumeTrue(!ownerArgument.isNullOrBlank())
        val owner = Identifier.from(checkNotNull(ownerArgument))
        Sdk.create(SdkConfig(network = Network.MAINNET)).use { sdk ->
            val params = MainNetParams.get()
            val quorumKeys = parseQuorumThresholdKeys(checkNotNull(sdk.system.currentQuorumsInfo()))
            val legacy = Platform(params)
            legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorumKeys })
            val expected = readWithIdCursor(legacy, owner, since ?: 0)
            assertTrue("Choose a mainnet identity with more than $PAGE_SIZE documents", expected.size > PAGE_SIZE)
            if (since != null) {
                assertEquals("Choose a window that splits a timestamp across pages", expected[99].second, expected[100].second)
            }
            val actual = sdk.fetchTxMetadataDocuments(Identifier.from(WALLET_UTILS_CONTRACT), owner, since ?: 0)
            assertEquals(expected, actual.map { it.id to it.updatedAt })
        }
    }

    @Test
    fun documentCursorContinuesInsideATie() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val ownerArg = args.getString("txMetadataTieOwner")
        val timeArg = args.getString("txMetadataTieMillis")
        assumeTrue(!ownerArg.isNullOrBlank() && !timeArg.isNullOrBlank())
        val owner = Identifier.from(checkNotNull(ownerArg))
        val time = checkNotNull(timeArg).toLong()

        Sdk.create(SdkConfig(network = Network.MAINNET)).use { sdk ->
            sdk.contracts.fetch(WALLET_UTILS_CONTRACT).use { contract ->
                val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":"=","value":$time}]"""
                val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""
                suspend fun ids(limit: Int, after: String? = null): List<String> {
                    val result = sdk.documents.search(contract, "txMetadata", where, order, limit, startAfter = after)
                    val page = JSONObject(checkNotNull(result)).getJSONArray("documents")
                    return (0 until page.length()).map { page.getJSONObject(it).getString("\$id") }
                }
                val peers = ids(2)
                assertEquals("Choose an owner and timestamp with at least two documents", 2, peers.size)
                val first = ids(1).single()
                assertEquals(peers, listOf(first, ids(1, first).single()))
            }
        }
    }

    private fun readWithIdCursor(platform: Platform, owner: Identifier, since: Long): List<Pair<String, Long>> {
        val rows = linkedMapOf<String, Long>()
        var after: Identifier? = null
        while (true) {
            val query = DocumentQuery.Builder().where("\$ownerId", "==", owner)
                .where("\$updatedAt", ">=", since).orderBy("\$updatedAt")
                .limit(PAGE_SIZE).startAfter(after).build()
            val page = platform.documents.get("wallet-utils.txMetadata", query)
            for (doc in page) {
                check(rows.put(doc.id.toString(), checkNotNull(doc.updatedAt)) == null) { "Exclusive cursor repeated a document" }
            }
            if (page.size < PAGE_SIZE) break
            after = page.last().id
        }
        return rows.toList()
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val WALLET_UTILS_CONTRACT = "7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm"
    }
}
