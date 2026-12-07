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

package de.schildbach.wallet.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A removal of one unconfirmed transaction the user asked for and that is not finished yet (see
 * `UnconfirmedTxRemoval.kt`). It is written before anything is deleted and stays until every
 * step is done, so a process death at any point leaves the next start knowing what is owed.
 *
 * @property walletIdHex the SDK wallet the transaction belongs to, 64 lower-case hex characters
 * @property txIdHex the transaction id as displayed, 64 lower-case hex characters
 * @property firstSeenSecs when the wallet first recorded it (Unix seconds), 0 when unknown; the
 *   recovery rescan starts before this
 * @property excised true once its rows are gone from the SDK store; what is left then is the
 *   app's own cleanup (the pending-payment record, the history row, the recovery rescan)
 */
data class OwedUnconfirmedTxRemoval(
    val walletIdHex: String,
    val txIdHex: String,
    val firstSeenSecs: Long,
    val excised: Boolean = false
) {
    init {
        require(isHex64(walletIdHex)) { "malformed wallet id" }
        require(isHex64(txIdHex)) { "malformed transaction id" }
        require(firstSeenSecs >= 0) { "negative first-seen time" }
    }

    internal fun toJson(): JSONObject = JSONObject()
        .put(KEY_WALLET, walletIdHex)
        .put(KEY_TX, txIdHex)
        .put(KEY_FIRST_SEEN, firstSeenSecs)
        .put(KEY_EXCISED, excised)

    companion object {
        private const val KEY_WALLET = "walletId"
        private const val KEY_TX = "txId"
        private const val KEY_FIRST_SEEN = "firstSeenSecs"
        private const val KEY_EXCISED = "excised"

        private fun isHex64(value: String) =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        /** @throws Exception when a field is missing or malformed: the entry is then unreadable */
        internal fun fromJson(json: JSONObject) = OwedUnconfirmedTxRemoval(
            walletIdHex = json.getString(KEY_WALLET),
            txIdHex = json.getString(KEY_TX),
            firstSeenSecs = json.getLong(KEY_FIRST_SEEN),
            excised = json.getBoolean(KEY_EXCISED)
        )
    }
}

/**
 * The removals of unconfirmed transactions that are owed. Cleared with the wallet by a wipe, like
 * every [BaseConfig].
 *
 * Every read here is strict: an unreadable store or entry throws instead of reading as "nothing
 * owed", because the callers decide on it whether rows are deleted and whether a removal is
 * finished. Every write reads and writes inside one DataStore edit, so it is ordered against a
 * wipe's clear and against the other writes.
 */
@Singleton
open class UnconfirmedTxRemovalConfig @Inject constructor(
    private val appContext: Context,
    walletDataProvider: WalletDataProvider
) : BaseConfig(appContext, PREFERENCES_NAME, walletDataProvider) {
    companion object {
        const val PREFERENCES_NAME = "unconfirmed_tx_removals"
        val OWED_REMOVALS = stringPreferencesKey("owed_removals")
    }

    /**
     * Every owed removal.
     *
     * @throws Exception when the store cannot be read, or holds anything that does not decode
     */
    open suspend fun getAllOrThrow(): List<OwedUnconfirmedTxRemoval> =
        parse(appContext.dataStore.data.first()[OWED_REMOVALS])

    /**
     * Every owed removal, as it changes.
     *
     * @throws Exception (in the flow) when the store cannot be read, or holds anything that does
     *   not decode
     */
    open fun observeAllOrThrow(): Flow<List<OwedUnconfirmedTxRemoval>> =
        appContext.dataStore.data.map { parse(it[OWED_REMOVALS]) }

    /** Records [removal]; one for the same wallet and transaction is replaced. */
    open suspend fun add(removal: OwedUnconfirmedTxRemoval) = addAll(listOf(removal))

    /**
     * Records every one of [removals] in one write, so the transactions of one chain are owed
     * together or not at all. One for the same wallet and transaction is replaced.
     */
    open suspend fun addAll(removals: List<OwedUnconfirmedTxRemoval>) = rewrite { stored ->
        stored.filterNot { old -> removals.any { it.isFor(old) } } + removals
    }

    /** Marks the removal of [removal]'s transaction as having its rows gone. */
    open suspend fun markExcised(removal: OwedUnconfirmedTxRemoval) = rewrite { stored ->
        stored.map { if (it.isFor(removal)) it.copy(excised = true) else it }
    }

    /** Forgets the removal of [removal]'s transaction: nothing of it is owed any more. */
    open suspend fun remove(removal: OwedUnconfirmedTxRemoval) = rewrite { stored ->
        stored.filterNot { it.isFor(removal) }
    }

    /** Forgets every one of [removals] in one write, so a chain is never left partly owed. */
    open suspend fun removeAll(removals: List<OwedUnconfirmedTxRemoval>) = rewrite { stored ->
        stored.filterNot { old -> removals.any { it.isFor(old) } }
    }

    private fun OwedUnconfirmedTxRemoval.isFor(other: OwedUnconfirmedTxRemoval) =
        walletIdHex == other.walletIdHex && txIdHex == other.txIdHex

    /** Read and write in one edit; an unreadable store aborts the write and leaves it as it is. */
    private suspend fun rewrite(change: (List<OwedUnconfirmedTxRemoval>) -> List<OwedUnconfirmedTxRemoval>) {
        appContext.dataStore.edit { preferences ->
            val stored = parse(preferences[OWED_REMOVALS])
            val changed = change(stored)
            if (changed != stored) {
                if (changed.isEmpty()) {
                    preferences.remove(OWED_REMOVALS)
                } else {
                    preferences[OWED_REMOVALS] = JSONArray().apply { changed.forEach { put(it.toJson()) } }.toString()
                }
            }
        }
    }

    /**
     * Only a missing preference is "nothing owed". Anything else must decode entirely.
     *
     * @throws IllegalStateException otherwise, without the stored text or the parser's message
     */
    private fun parse(value: String?): List<OwedUnconfirmedTxRemoval> {
        if (value == null) return emptyList()
        return try {
            val array = JSONArray(value)
            List(array.length()) { OwedUnconfirmedTxRemoval.fromJson(array.getJSONObject(it)) }
        } catch (e: Exception) {
            throw IllegalStateException(
                "owed transaction removals are unreadable (${value.length} chars, ${e.javaClass.simpleName})"
            )
        }
    }
}
