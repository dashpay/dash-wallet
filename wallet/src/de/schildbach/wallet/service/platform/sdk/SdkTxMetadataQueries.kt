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
import de.schildbach.wallet.service.platform.WALLET_UTILS_ID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.ffi.NativeMnemonicBridge
import org.dashfoundation.dashsdk.security.MnemonicResolverAndPersister
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dash.wallet.txmetadata.decodeTxMetadata
import org.slf4j.LoggerFactory
import java.util.Base64
import javax.inject.Inject

/** One restore sweep. Publisher history reads omit this and never run restore retries. */
internal abstract class TxMetadataReadProgress(val retryIds: Set<String>) {
    val unreadableIds = mutableSetOf<String>()
    // Record search order before decoding. A later sweep may only see the retry by ID.
    val pageTimestamps = linkedMapOf<String, Long>()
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
    private val service: DashSdkService
) {
    internal suspend fun fetch(
        owner: String, updatedSince: Long, progress: TxMetadataReadProgress? = null
    ): Map<SdkTxMetadataDocument, List<TxMetadataItem>> = withContext(Dispatchers.IO) {
        val manager = service.startedWalletManager()
        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull()) { "No single SDK wallet is bound" }
        val identity = wallet.txMetadataIdentity(owner)
        val documents = manager.sdk.fetchTxMetadataDocuments(WALLET_UTILS_ID, owner, updatedSince, progress)
        if (documents.isEmpty()) return@withContext emptyMap()

        val storage = checkNotNull(service.walletStorageOrNull()) { "SDK wallet storage unavailable" }
        MnemonicResolverAndPersister(storage).use { resolver ->
            documents.decryptTxMetadata(resolver, wallet.walletId, manager.network, identity.registrationIndex, progress)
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
    contractId: String, owner: String, updatedSince: Long, progress: TxMetadataReadProgress? = null
): List<SdkTxMetadataDocument> = contracts.fetch(contractId).use { contract ->
    readTxMetadataPages(owner, updatedSince, progress, fetchById = { id ->
        documents.fetch(contract, DOCUMENT_TYPE, id)
    }) { where, order, limit, startAfter ->
        documents.search(contract, DOCUMENT_TYPE, where, order, limit = limit, startAfter = startAfter)
    }
}

/** Finish the entire sweep before handing any documents to the wallet for import and checkpointing. */
internal suspend fun readTxMetadataPages(
    owner: String, updatedSince: Long, progress: TxMetadataReadProgress? = null,
    fetchById: (suspend (String) -> String?)? = null,
    search: suspend (where: String, order: String, limit: Int, startAfter: String?) -> String?
): List<SdkTxMetadataDocument> {
    txMetadataIdBytes(owner)
    val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$updatedSince}]"""
    val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""
    // Replacing a null value keeps the row's original position, including across pages.
    val rows = linkedMapOf<String, SdkTxMetadataDocument?>()
    // Every row advances pagination. Only a parsed row satisfies a journaled retry.
    val pendingRetries = progress?.retryIds.orEmpty().toMutableSet()
    var startAfter: String? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val response = search(where, order, PAGE_SIZE, startAfter)
        val page = JsonParser.parseString(checkNotNull(response) { "Missing txMetadata search response" })
            .asJsonObject.getAsJsonArray("documents")
        var unreadable = 0
        for (entry in page) {
            val row = entry.asJsonObject
            val id = row.get("\$id").asString
            check(row.get("\$ownerId").asString == owner) { "txMetadata search returned an unexpected owner" }
            check(id !in rows) { "txMetadata search repeated a document" }
            val doc = readDocumentOrNull {
                val updated = row.get("\$updatedAt").asBigDecimal.longValueExact()
                progress?.observeTimestamp(updated)
                progress?.pageTimestamps?.put(id, updated)
                row.toMetadataDocument(id, updated)
            }
            rows[id] = doc
            if (doc != null) {
                pendingRetries.remove(id)
            } else if (id !in pendingRetries) {
                progress?.unreadableIds?.add(id)
                unreadable++
            }
            // The transport cursor also advances over documents whose payload cannot be read.
            startAfter = id
        }
        progress?.pageFetched(page.size(), unreadable, page.size() < PAGE_SIZE)
        if (page.size() < PAGE_SIZE) break
    }
    // A failed point read must not block importing the regular pages or any other retry.
    var addedOutsidePage = false
    if (progress != null && pendingRetries.isNotEmpty()) {
        val lookup = checkNotNull(fetchById) { "Missing txMetadata lookup" }
        for (id in pendingRetries) {
            currentCoroutineContext().ensureActive()
            val doc = readDocumentOrNull {
                val row = JsonParser.parseString(checkNotNull(lookup(id))).asJsonObject
                check(row.get("\$id").asString == id && row.get("\$ownerId").asString == owner)
                row.toMetadataDocument(id, row.get("\$updatedAt").asBigDecimal.longValueExact())
            }
            val onPage = id in rows
            if (doc != null) {
                rows[id] = doc
                if (!onPage) addedOutsidePage = true
            } else {
                progress.unreadableIds.add(id)
            }
            // A malformed row already counted as fetched. Decryption checks a recovered row.
            if (!onPage) {
                progress.retryFetched(doc != null)
            } else if (doc == null) {
                progress.documentChecked(false)
            }
        }
    }
    val fetched = rows.values.filterNotNullTo(mutableListOf())
    if (addedOutsidePage) fetched.sortBy { it.updatedAt }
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
