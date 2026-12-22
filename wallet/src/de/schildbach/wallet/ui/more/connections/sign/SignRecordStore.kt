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

package de.schildbach.wallet.ui.more.connections.sign

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import org.bitcoinj.core.Base58
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** How far an approved request got. Written before the step it describes, so a kill never understates it. */
enum class SignRecordState {
    /** Signed and stored. No node has a copy: nothing was sent, or every attempt was turned away. */
    SIGNED,

    /** Handed to the network at least once. It may have landed, so it must never be signed again. */
    SENT,

    /** Confirmed on Platform. */
    CONFIRMED
}

class SignRecord(
    val network: DashConnectNetwork,
    /** SHA-256 of the unsigned transition, as hex. */
    val hash: String,
    /** Base58 id of the identity that signed. */
    val identityId: String,
    val transactionId: String,
    /** Empty once [SignRecordState.CONFIRMED]: nothing is sent again after that. */
    val signedBytes: ByteArray,
    val state: SignRecordState,
    /** The run of the app that wrote [state]. */
    val process: String,
    val updatedAt: Long
) {
    fun with(state: SignRecordState, process: String, now: Long) = SignRecord(
        network,
        hash,
        identityId,
        transactionId,
        if (state == SignRecordState.CONFIRMED) ByteArray(0) else signedBytes,
        state,
        process,
        now
    )

    /**
     * Whether a copy could be out. [SignRecordState.SIGNED] says no only to the run of the app that
     * wrote it: after a restart the store may be an older copy of itself.
     */
    fun mayHaveBeenSent(currentProcess: String): Boolean =
        state != SignRecordState.SIGNED || process != currentProcess

    override fun toString(): String = "SignRecord(state=$state)"
}

/** The signed-request records, one per network and unsigned transition. An unreadable store throws. */
interface SignRecordStore {
    suspend fun find(network: DashConnectNetwork, hash: String): SignRecord?

    /** Adds [record], or returns the one already stored for the same request and changes nothing. */
    suspend fun addIfAbsent(record: SignRecord): SignRecord

    /** Moves an existing record to [state]; a record that is gone (a wiped wallet) stays gone. */
    suspend fun update(record: SignRecord, state: SignRecordState, process: String, now: Long): SignRecord?

    /**
     * Ends a request the network refused for good: its record goes, and [result] is remembered until
     * the app process ends, the same request is stored again or the wallet is reset. Nothing is
     * remembered for a record that is gone, which belonged to a wallet that was reset.
     */
    suspend fun refuse(record: SignRecord, result: SubmitResult)

    fun refusal(network: DashConnectNetwork, hash: String): Refusal?
}

/**
 * [SignRecordStore] in its own DataStore. Reads keep their errors: "could not read" must never pass
 * for "never signed", which would sign a second copy. A wallet reset clears it; the same wallet
 * restored later signs the same bytes with the same nonce, so at most one copy can land.
 */
@Singleton
class DashPaySignConfig @Inject constructor(
    context: Context,
    walletDataProvider: WalletDataProvider
) : BaseConfig(context, PREFERENCES_NAME, walletDataProvider), SignRecordStore {

    companion object {
        const val PREFERENCES_NAME = "dashpay_sign"
        private val RECORDS = stringPreferencesKey("records")

        /** Confirmed records only answer "already done", so the oldest can go. Others are never dropped. */
        private const val MAX_CONFIRMED = 200
    }

    override suspend fun find(network: DashConnectNetwork, hash: String): SignRecord? =
        decode(getPreservingErrors(RECORDS)).firstOrNull { it.network == network && it.hash == hash }

    private val refusals = ConcurrentHashMap<Pair<DashConnectNetwork, String>, Refusal>()

    public override suspend fun onWalletWiped() {
        super.onWalletWiped()
        refusals.clear()
    }

    override fun refusal(network: DashConnectNetwork, hash: String): Refusal? = refusals[network to hash]

    override suspend fun addIfAbsent(record: SignRecord): SignRecord {
        var stored = record
        editPreferences { preferences ->
            val records = decode(preferences[RECORDS])
            val existing = records.firstOrNull { it.matches(record) }
            stored = existing ?: record
            if (existing == null) preferences[RECORDS] = encode(records + record)
        }
        refusals.remove(record.network to record.hash)
        return stored
    }

    override suspend fun update(
        record: SignRecord,
        state: SignRecordState,
        process: String,
        now: Long
    ): SignRecord? {
        var updated: SignRecord? = null
        editPreferences { preferences ->
            val records = decode(preferences[RECORDS])
            updated = records.firstOrNull { it.matches(record) }?.with(state, process, now)
            updated?.let { changed ->
                preferences[RECORDS] = encode(records.map { if (it.matches(record)) changed else it })
            }
        }
        return updated
    }

    override suspend fun refuse(record: SignRecord, result: SubmitResult) = editPreferences { preferences ->
        val records = decode(preferences[RECORDS])
        // Inside the edit, so a wallet reset comes either before all of this or after it.
        if (records.any { it.matches(record) }) {
            refusals[record.network to record.hash] = Refusal(record.identityId, result)
            preferences[RECORDS] = encode(records.filterNot { it.matches(record) })
        }
    }

    private fun SignRecord.matches(other: SignRecord) = network == other.network && hash == other.hash

    private fun encode(records: List<SignRecord>): String {
        val dropped = records.filter { it.state == SignRecordState.CONFIRMED }
            .sortedByDescending { it.updatedAt }.drop(MAX_CONFIRMED).toSet()
        val array = JSONArray()
        records.filterNot { it in dropped }.forEach { array.put(encodeSignRecord(it)) }
        return array.toString()
    }

    private fun decode(raw: String?): List<SignRecord> {
        if (raw == null) return emptyList()
        val array = JSONArray(raw)
        return (0 until array.length()).map { decodeSignRecord(array.getJSONObject(it)) }
    }
}

private val HEX_32 = Regex("[0-9a-f]{64}")

internal fun encodeSignRecord(record: SignRecord): JSONObject = JSONObject()
    .put("network", record.network.code)
    .put("hash", record.hash)
    .put("identity", record.identityId)
    .put("transaction", record.transactionId)
    .put("bytes", Base64.getEncoder().encodeToString(record.signedBytes))
    .put("state", record.state.name)
    .put("process", record.process)
    .put("updatedAt", record.updatedAt)

/** Strict: a record that does not decode exactly throws rather than reading as another state. */
internal fun decodeSignRecord(json: JSONObject): SignRecord {
    val state = SignRecordState.valueOf(json.getString("state"))
    val bytes = Base64.getDecoder().decode(json.getString("bytes"))
    val hash = json.getString("hash")
    val transaction = json.getString("transaction")
    val identity = json.getString("identity")
    require(HEX_32.matches(hash) && HEX_32.matches(transaction)) { "Malformed sign record" }
    require(Base58.decode(identity).size == 32) { "Malformed sign record" }
    require(state == SignRecordState.CONFIRMED || bytes.isNotEmpty()) { "Malformed sign record" }
    return SignRecord(
        network = requireNotNull(DashConnectNetwork.fromCode(json.getString("network"))) { "Malformed sign record" },
        hash = hash,
        identityId = identity,
        transactionId = transaction,
        signedBytes = bytes,
        state = state,
        process = json.getString("process"),
        updatedAt = json.getLong("updatedAt")
    )
}
