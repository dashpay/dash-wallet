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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.ffi.NativeMnemonicBridge
import org.dashfoundation.dashsdk.security.MnemonicResolverAndPersister
import org.dashj.platform.dpp.identifier.Identifier
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dash.wallet.txmetadata.decodeTxMetadata
import org.slf4j.LoggerFactory
import java.util.Base64
import javax.inject.Inject

/** One restore sweep. Publisher history reads omit this and never run restore retries. */
internal abstract class TxMetadataReadProgress(val retryIds: Set<String>) {
    val unreadableIds = mutableSetOf<String>()
    var latestPageTimestamp = 0L
        private set

    fun observeTimestamp(timestamp: Long) {
        latestPageTimestamp = maxOf(latestPageTimestamp, timestamp)
    }

    abstract fun pageFetched(count: Int, unreadable: Int, last: Boolean)
    abstract fun documentChecked(readable: Boolean)
    abstract fun retryFetched(readable: Boolean)
}

class SdkTxMetadataQueries @Inject constructor(
    private val service: DashSdkService,
    private val contractIds: SystemContractIds
) {
    internal suspend fun fetch(
        owner: Identifier, identityIndex: Int, updatedSince: Long, progress: TxMetadataReadProgress? = null
    ): Map<SdkTxMetadataDocument, List<TxMetadataItem>> = withContext(Dispatchers.IO) {
        require(identityIndex >= 0)
        val manager = service.startedWalletManager()
        val contractId = checkNotNull(contractIds.contractId(SystemContractIds.WALLET_UTILS))
        val documents = manager.sdk.fetchTxMetadataDocuments(contractId, owner, updatedSince, progress)
        if (documents.isEmpty()) return@withContext emptyMap()

        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull()) { "No single SDK wallet is bound" }
        check(service.isIdentityManaged(wallet.walletIdHex, owner.toBuffer())) { "SDK wallet does not manage this identity" }
        val storage = checkNotNull(service.walletStorageOrNull()) { "SDK wallet storage unavailable" }
        MnemonicResolverAndPersister(storage).use { resolver ->
            documents.decryptTxMetadata(resolver, wallet.walletId, manager.network, identityIndex, progress)
        }
    }
}

internal class SdkTxMetadataDocument(
    val id: String,
    val createdAt: Long?,
    val updatedAt: Long,
    val keyIndex: Int,
    val encryptionKeyIndex: Int,
    val encryptedMetadata: ByteArray
)

private val log = LoggerFactory.getLogger(SdkTxMetadataQueries::class.java)
private const val DOCUMENT_TYPE = "txMetadata"
private const val PAGE_SIZE = 100

internal suspend fun List<SdkTxMetadataDocument>.decryptTxMetadata(
    resolver: NativeMnemonicBridge, walletId: ByteArray, network: Network, identityIndex: Int,
    progress: TxMetadataReadProgress? = null
): Map<SdkTxMetadataDocument, List<TxMetadataItem>> = buildMap {
    for (doc in this@decryptTxMetadata) {
        currentCoroutineContext().ensureActive()
        // A locked keystore or a lost wallet binding must abort the sweep before import/checkpointing.
        val items = SdkTxMetadataKeys.withKey(
            resolver, walletId, network, identityIndex, doc.keyIndex, doc.encryptionKeyIndex
        ) { key ->
            readDocumentOrNull { decodeTxMetadata(doc.encryptedMetadata, key) }
        }
        if (items != null) put(doc, items) else progress?.unreadableIds?.add(doc.id)
        progress?.documentChecked(items != null)
    }
}

private inline fun <T> readDocumentOrNull(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    log.warn("Skipping unreadable txMetadata document ({})", e.javaClass.simpleName)
    null
}

internal suspend fun Sdk.fetchTxMetadataDocuments(
    contractId: Identifier, owner: Identifier, updatedSince: Long, progress: TxMetadataReadProgress? = null
): List<SdkTxMetadataDocument> = contracts.fetch(contractId.toString()).use { contract ->
    readTxMetadataPages(owner, updatedSince, progress, fetchById = { id ->
        documents.fetch(contract, DOCUMENT_TYPE, id)
    }) { where, order, limit, startAfter ->
        documents.search(contract, DOCUMENT_TYPE, where, order, limit = limit, startAfter = startAfter)
    }
}

/** Finish the entire sweep before handing any documents to the wallet for import and checkpointing. */
internal suspend fun readTxMetadataPages(
    owner: Identifier, updatedSince: Long, progress: TxMetadataReadProgress? = null,
    fetchById: (suspend (String) -> String?)? = null,
    search: suspend (where: String, order: String, limit: Int, startAfter: String?) -> String?
): List<SdkTxMetadataDocument> {
    val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$updatedSince}]"""
    val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""
    val fetched = mutableListOf<SdkTxMetadataDocument>()
    val seen = mutableSetOf<String>()
    var startAfter: String? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val response = search(where, order, PAGE_SIZE, startAfter)
        val page = JsonParser.parseString(checkNotNull(response) { "Missing txMetadata search response" })
            .asJsonObject.getAsJsonArray("documents")
        val before = fetched.size
        for (entry in page) {
            val row = entry.asJsonObject
            val id = row.get("\$id").asString
            check(row.get("\$ownerId").asString == owner.toString()) { "txMetadata search returned an unexpected owner" }
            check(seen.add(id)) { "txMetadata search repeated a document" }
            val doc = readDocumentOrNull {
                val updated = row.get("\$updatedAt").asBigDecimal.longValueExact()
                progress?.observeTimestamp(updated)
                row.toMetadataDocument(id, updated)
            }
            if (doc != null) fetched.add(doc) else progress?.unreadableIds?.add(id)
            // The transport cursor also advances over documents whose payload cannot be read.
            startAfter = id
        }
        progress?.pageFetched(page.size(), page.size() - (fetched.size - before), page.size() < PAGE_SIZE)
        if (page.size() < PAGE_SIZE) break
    }
    // A failed point read must not block importing the regular pages or any other retry.
    // The inclusive query may already have returned some of the journaled documents.
    if (progress != null && progress.retryIds.isNotEmpty()) {
        val lookup = checkNotNull(fetchById) { "Missing txMetadata lookup" }
        val pagedDocuments = fetched.size
        for (id in progress.retryIds - seen) {
            currentCoroutineContext().ensureActive()
            val doc = readDocumentOrNull {
                val row = JsonParser.parseString(checkNotNull(lookup(id))).asJsonObject
                check(row.get("\$id").asString == id && row.get("\$ownerId").asString == owner.toString())
                row.toMetadataDocument(id, row.get("\$updatedAt").asBigDecimal.longValueExact())
            }
            if (doc != null) fetched.add(doc) else progress.unreadableIds.add(id)
            progress.retryFetched(doc != null)
        }
        if (fetched.size > pagedDocuments) fetched.sortBy { it.updatedAt }
    }
    return fetched
}

private fun JsonObject.toMetadataDocument(id: String, updated: Long) = SdkTxMetadataDocument(
    id = id,
    createdAt = get("\$createdAt")?.takeUnless { it.isJsonNull }?.asLong,
    updatedAt = updated,
    keyIndex = keyIndex("keyIndex"),
    encryptionKeyIndex = keyIndex("encryptionKeyIndex"),
    encryptedMetadata = Base64.getDecoder().decode(get("encryptedMetadata").asString)
)

private fun JsonObject.keyIndex(name: String): Int = get(name).asBigDecimal.intValueExact().also { require(it >= 0) }
