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

package de.schildbach.wallet.service.platform

import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.dpp.identifier.Identifier

/** Null status means the active identity has no outstanding submission. */
enum class TxMetadataPublishStatus { PENDING, RETRY_QUEUED, CHECKING }

private fun journalKey(owner: String) = stringPreferencesKey("pending_txmetadata_create_$owner")

/** Reconstruct status from the same journal that prevents a duplicate create, including older
 * journals and scheduled publishes with no WorkManager request. Never expose its contents. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeTxMetadataPublishStatus(
    config: DashPayConfig,
    owners: Flow<String?>,
    checkingOwner: Flow<String?>,
    retryQueued: () -> Flow<Boolean>
): Flow<TxMetadataPublishStatus?> = owners.distinctUntilChanged().flatMapLatest { owner ->
    if (owner.isNullOrBlank()) return@flatMapLatest flowOf(null)
    config.observe(journalKey(owner)).map { it != null }.distinctUntilChanged().flatMapLatest { pending ->
        if (!pending) flowOf(null)
        else combine(checkingOwner, retryQueued()) { checking, queued ->
            when {
                checking == owner -> TxMetadataPublishStatus.CHECKING
                queued -> TxMetadataPublishStatus.RETRY_QUEUED
                else -> TxMetadataPublishStatus.PENDING
            }
        }
    }
}.distinctUntilChanged()

/** One in-flight create per owner. int05 chooses the document ID on submission. */
internal class TxMetadataPublishJournal(private val config: DashPayConfig, owner: Identifier) {
    private val key = journalKey(owner.toString())

    suspend fun record(envelope: ByteArray, rows: List<TransactionMetadataCacheItem>) {
        val ids = JsonObject()
        rows.forEach { ids.addProperty(it.id.toString(), it.cacheTimestamp) }
        val entry = JsonObject().apply {
            addProperty("ciphertextHash", Sha256Hash.of(envelope).toString())
            add("rows", ids)
        }
        config.set(key, entry.toString())
    }

    suspend fun clear() = config.remove(key)

    suspend fun reconcile(dao: TransactionMetadataChangeCacheDao, isConfirmed: suspend (String) -> Boolean): Boolean {
        val saved = config.getPreservingErrors(key) ?: return true
        val entry = JsonParser.parseString(saved).asJsonObject
        if (!isConfirmed(entry.get("ciphertextHash").asString)) return false
        val rows = entry.getAsJsonObject("rows")
        dao.removeSnapshot(rows.entrySet().associate { (id, timestamp) -> id.toLong() to timestamp.asLong })
        clear()
        return true
    }
}
