/*
 * Copyright 2026 Dash Core Group.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.service.platform.sdk

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import org.bouncycastle.crypto.params.KeyParameter
import org.dashfoundation.dashsdk.Sdk
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.contract.DataContract
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.wallet.TxMetadataItem
import org.slf4j.LoggerFactory
import javax.inject.Inject

class SdkTxMetadataQueries @Inject constructor(
    private val service: DashSdkService,
    private val contractIds: SystemContractIds
) {
    suspend fun fetch(
        identity: BlockchainIdentity, updatedSince: Long, walletKey: KeyParameter?
    ): Map<TxMetadataDocument, List<TxMetadataItem>> {
        service.ensureStarted()
        val sdk = checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
        val contractId = checkNotNull(contractIds.contractId(SystemContractIds.WALLET_UTILS))
        val documents = sdk.fetchTxMetadataDocuments(contractId, identity.uniqueIdentifier, updatedSince)
        return documents.decryptTxMetadata(identity, walletKey)
    }
}

private val log = LoggerFactory.getLogger(SdkTxMetadataQueries::class.java)
private const val DOCUMENT_TYPE = "txMetadata"
private const val PAGE_SIZE = 100

internal fun List<TxMetadataDocument>.decryptTxMetadata(
    identity: BlockchainIdentity, walletKey: KeyParameter?
): Map<TxMetadataDocument, List<TxMetadataItem>> = buildMap {
    for (doc in this@decryptTxMetadata) {
        try {
            put(doc, identity.decryptTxMetadata(doc, walletKey))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Could not decrypt txMetadata document {}", doc.id)
        }
    }
}

internal suspend fun Sdk.fetchTxMetadataDocuments(
    contractId: Identifier, owner: Identifier, updatedSince: Long
): List<TxMetadataDocument> = contracts.fetch(contractId.toString()).use { contract ->
    readTxMetadataPages(contractId, owner, updatedSince) { where, order, limit, startAfter ->
        documents.search(contract, DOCUMENT_TYPE, where, order, limit = limit, startAfter = startAfter)
    }
}

/** Finish the entire sweep before handing any documents to the wallet for import and checkpointing. */
internal suspend fun readTxMetadataPages(
    contractId: Identifier, owner: Identifier, updatedSince: Long,
    search: suspend (where: String, order: String, limit: Int, startAfter: String?) -> String?
): List<TxMetadataDocument> {
    val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$updatedSince}]"""
    val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""
    // The legacy decryptor takes a Document. Its constructor needs a local contract object
    // even though decryption only reads the two key indices and the encrypted payload.
    val legacyContract = DataContract(
        mapOf("\$id" to contractId, "ownerId" to ByteArray(32), "documents" to hashMapOf<String, Any?>())
    )
    val fetched = mutableListOf<TxMetadataDocument>()
    val seen = mutableSetOf<String>()
    var startAfter: String? = null
    while (true) {
        val response = search(where, order, PAGE_SIZE, startAfter)
        val page = JsonParser.parseString(checkNotNull(response) { "Missing txMetadata search response" })
            .asJsonObject.getAsJsonArray("documents")
        for (entry in page) {
            val doc = entry.asJsonObject.toTxMetadataDocument(legacyContract)
            check(doc.ownerId == owner) { "txMetadata search returned an unexpected owner" }
            check(seen.add(doc.id)) { "txMetadata search repeated a document" }
            fetched.add(doc)
        }
        if (page.size() < PAGE_SIZE) break
        startAfter = fetched.last().id
    }
    return fetched
}

private fun JsonObject.toTxMetadataDocument(contract: DataContract): TxMetadataDocument {
    val fields = mapOf(
        "\$id" to get("\$id").asString,
        "\$ownerId" to get("\$ownerId").asString,
        "\$type" to DOCUMENT_TYPE,
        "\$dataContractId" to contract.id,
        "\$revision" to (get("\$revision")?.takeUnless { it.isJsonNull }?.asLong ?: 1L),
        "\$createdAt" to get("\$createdAt")?.takeUnless { it.isJsonNull }?.asLong,
        "\$updatedAt" to get("\$updatedAt").asLong,
        "keyIndex" to get("keyIndex").asLong,
        "encryptionKeyIndex" to get("encryptionKeyIndex").asLong,
        "encryptedMetadata" to get("encryptedMetadata").asString
    )
    return TxMetadataDocument(Document(fields, contract))
}
