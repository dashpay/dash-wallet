package de.schildbach.wallet.service.platform

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.schildbach.wallet.service.platform.sdk.SdkSourcedMasternodeListManager
import de.schildbach.wallet.service.platform.sdk.parseQuorumThresholdKeys
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Context
import org.bitcoinj.params.MainNetParams
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.config.SdkConfig
import org.dashfoundation.dashsdk.queries.DataContractRef
import org.dashj.platform.dapiclient.model.DocumentQuery
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.Platform
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TxMetadataPaginationTest {
    // Read-only comparison on a caller-selected mainnet history with >100 documents.
    // A timestamp tie spanning a page boundary should cause the comparison to fail.
    @Test
    fun timestampWindowsMatchDocumentIdCursor() = runBlocking {
        val ownerArgument = InstrumentationRegistry.getArguments().getString("txMetadataMainnetOwner")
        assumeTrue(!ownerArgument.isNullOrBlank())
        val owner = Identifier.from(checkNotNull(ownerArgument))
        Sdk.create(SdkConfig(network = Network.MAINNET)).use { sdk ->
            val params = MainNetParams.get()
            val quorumKeys = parseQuorumThresholdKeys(checkNotNull(sdk.system.currentQuorumsInfo()))
            val legacy = Platform(params)
            legacy.setMasternodeListManager(SdkSourcedMasternodeListManager(Context.getOrCreate(params)) { quorumKeys })
            val expected = readWithIdCursor(legacy, owner)
            assertTrue("Choose a mainnet identity with more than $PAGE_SIZE documents", expected.size > PAGE_SIZE)

            sdk.contracts.fetch(WALLET_UTILS_CONTRACT).use { contract ->
                val actual = mutableListOf<String>()
                var lastTime: Long? = null
                while (true) {
                    val page = sdk.readPage(contract, owner, ">", lastTime, PAGE_SIZE)
                    for (i in 0 until page.length()) actual += page.getJSONObject(i).getString("\$id")
                    if (page.length() < PAGE_SIZE) break
                    val nextTime = page.getJSONObject(page.length() - 1).getLong("\$updatedAt")
                    check(lastTime == null || nextTime > lastTime) { "Timestamp window did not advance" }
                    lastTime = nextTime
                }
                assertEquals("Timestamp windows missed or repeated documents", expected.size, actual.size)
                assertTrue("Document IDs or order differ from the exclusive cursor", expected == actual)
            }
        }
    }

    @Test
    fun timestampCannotResumeInsideATie() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val ownerArg = args.getString("txMetadataTieOwner")
        val timeArg = args.getString("txMetadataTieMillis")
        assumeTrue(!ownerArg.isNullOrBlank() && !timeArg.isNullOrBlank())
        val owner = Identifier.from(checkNotNull(ownerArg))
        val time = checkNotNull(timeArg).toLong()

        Sdk.create(SdkConfig(network = Network.MAINNET)).use { sdk ->
            sdk.contracts.fetch(WALLET_UTILS_CONTRACT).use { contract ->
                val peers = sdk.readPage(contract, owner, "=", time, 2)
                assertEquals("Choose an owner and timestamp with at least two documents", 2, peers.length())
                val first = sdk.readPage(contract, owner, ">=", time, 1).getJSONObject(0)
                assertEquals(time, first.getLong("\$updatedAt"))
                val inclusive = sdk.readPage(contract, owner, ">=", first.getLong("\$updatedAt"), 1)
                assertEquals(first.getString("\$id"), inclusive.getJSONObject(0).getString("\$id"))
                val exclusive = sdk.readPage(contract, owner, ">", first.getLong("\$updatedAt"), 1)
                assertTrue(exclusive.length() == 0 || exclusive.getJSONObject(0).getLong("\$updatedAt") > time)
            }
        }
    }

    private suspend fun Sdk.readPage(
        contract: DataContractRef, owner: Identifier, operator: String, time: Long?, limit: Int
    ): JSONArray {
        val ownerClause = """{"field":"${'$'}ownerId","operator":"=","value":"$owner"}"""
        val where = if (time == null) {
            "[$ownerClause]"
        } else {
            """[$ownerClause,{"field":"${'$'}updatedAt","operator":"$operator","value":$time}]"""
        }
        val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""
        val result = documents.search(contract, "txMetadata", where, order, limit = limit)
        return JSONObject(checkNotNull(result)).getJSONArray("documents")
    }

    private fun readWithIdCursor(platform: Platform, owner: Identifier): List<String> {
        val ids = linkedSetOf<String>()
        var after: Identifier? = null
        while (true) {
            val query = DocumentQuery.Builder().where("\$ownerId", "==", owner).orderBy("\$updatedAt")
                .limit(PAGE_SIZE).startAfter(after).build()
            val page = platform.documents.get("wallet-utils.txMetadata", query)
            for (doc in page) check(ids.add(doc.id.toString())) { "Exclusive cursor repeated a document" }
            if (page.size < PAGE_SIZE) break
            after = page.last().id
        }
        return ids.toList()
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val WALLET_UTILS_CONTRACT = "7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm"
    }
}
