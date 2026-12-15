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
import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.dpp.identifier.Identifier

/** One in-flight create per owner. int05 chooses the document ID on submission. */
internal class TxMetadataPublishJournal(private val config: DashPayConfig, owner: Identifier) {
    private val key = stringPreferencesKey("pending_txmetadata_create_$owner")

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
