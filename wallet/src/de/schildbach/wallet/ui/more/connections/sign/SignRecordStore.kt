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
import de.schildbach.wallet.service.platform.sdk.CoreOutput
import de.schildbach.wallet.service.platform.sdk.OwnIdentityWithdrawals
import de.schildbach.wallet.service.platform.sdk.OwnWithdrawal
import org.bitcoinj.core.Base58
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** How far an approved request got. Written before the step it describes, so a kill never understates it. */
enum class SignRecordState {
    /** Signed and stored. No node has a copy: nothing was sent, or every attempt was turned away. */
    SIGNED,

    /** Platform refused the signed bytes for lack of credits. Sending the same bytes again is safe. */
    LOW_BALANCE,

    /** Handed to the network at least once. It may have landed, so it must never be signed again. */
    SENT,

    /** Confirmed on Platform, but the wallet's history does not show it yet. */
    LANDED,

    /** Confirmed on Platform. */
    CONFIRMED
}

/** Where a record belongs. [chain] tells devnets apart, which all have the same selector in a link. */
data class SignScope(val chain: String, val walletId: String)

class SignRecord(
    val scope: SignScope,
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
        scope,
        hash,
        identityId,
        transactionId,
        if (state == SignRecordState.CONFIRMED) ByteArray(0) else signedBytes,
        state,
        process,
        now
    )

    /**
     * Whether a copy could be out. [SignRecordState.SIGNED] and [SignRecordState.LOW_BALANCE] say no only
     * to the run of the app that wrote them: after a restart the store may be an older copy of itself.
     */
    fun mayHaveBeenSent(currentProcess: String): Boolean = process != currentProcess ||
        state != SignRecordState.SIGNED && state != SignRecordState.LOW_BALANCE

    override fun toString(): String = "SignRecord(state=$state)"
}

/** The signed-request records, one per wallet, network and unsigned transition. An unreadable store throws. */
interface SignRecordStore {
    suspend fun find(scope: SignScope, hash: String): SignRecord?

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

    fun refusal(scope: SignScope, hash: String): Refusal?

    /** When each request whose outcome is still unknown was last sent, for a support report. */
    suspend fun pendingSince(): List<Long>

    /** Whether a request [identityId] signed was sent after [sentAfter] and has no known result. */
    suspend fun isPending(identityId: String, sentAfter: Long): Boolean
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
) : BaseConfig(context, PREFERENCES_NAME, walletDataProvider),
    SignRecordStore,
    ActiveSignerStore,
    OwnIdentityWithdrawals,
    AwaitedTopUps {

    companion object {
        const val PREFERENCES_NAME = "dashpay_sign"
        private val RECORDS = stringPreferencesKey("wallet_records")
        private val ACTIVE_SIGNERS = stringPreferencesKey("active_signers")
        private val AWAITED_TOP_UPS = stringPreferencesKey("awaited_top_up_payments")
        private val OWN_WITHDRAWALS = stringPreferencesKey("own_withdrawal_payouts")

        /** Confirmed records only answer "already done", so the oldest can go. Others are never dropped. */
        private const val MAX_CONFIRMED = 200
        private const val MAX_AWAITED_MS = 24 * 60 * 60 * 1000L
    }

    internal var clock: () -> Long = System::currentTimeMillis

    override suspend fun find(scope: SignScope, hash: String): SignRecord? =
        decode(getPreservingErrors(RECORDS)).firstOrNull { it.scope == scope && it.hash == hash }

    override suspend fun pendingSince(): List<Long> =
        decode(getPreservingErrors(RECORDS)).filter { it.state == SignRecordState.SENT }.map { it.updatedAt }

    override suspend fun isPending(identityId: String, sentAfter: Long): Boolean =
        decode(getPreservingErrors(RECORDS)).any {
            it.state == SignRecordState.SENT && it.identityId == identityId && it.updatedAt > sentAfter
        }

    override suspend fun activeSigner(scope: SignScope): String? =
        JSONObject(getPreservingErrors(ACTIVE_SIGNERS) ?: "{}").optString(scope.key).takeIf { it.isNotEmpty() }

    override suspend fun setActiveSigner(scope: SignScope, identityId: String) = editPreferences { preferences ->
        preferences[ACTIVE_SIGNERS] =
            JSONObject(preferences[ACTIVE_SIGNERS] ?: "{}").put(scope.key, identityId).toString()
    }

    private val SignScope.key: String get() = "$chain/$walletId"

    override suspend fun isAnyAwaited(identityId: String): Boolean =
        awaited(getPreservingErrors(AWAITED_TOP_UPS)).any { it.getString("identity") == identityId }

    override suspend fun await(payment: String, identityId: String, credits: BigInteger) = editAwaited { all ->
        val mark = JSONObject().put("payment", payment).put("identity", identityId)
            .put("credits", credits.toString()).put("since", clock())
        all.filterNot { it.getString("payment") == payment } + mark
    }

    override suspend fun forget(payment: String) = editAwaited { all ->
        all.filterNot { it.getString("payment") == payment }
    }

    override suspend fun settle(identityId: String, balance: BigInteger) = editAwaited { all ->
        all.filterNot { it.getString("identity") == identityId && BigInteger(it.getString("credits")) <= balance }
    }

    private suspend fun editAwaited(change: (List<JSONObject>) -> List<JSONObject>) = editPreferences { preferences ->
        preferences[AWAITED_TOP_UPS] = JSONArray(change(awaited(preferences[AWAITED_TOP_UPS]))).toString()
    }

    private fun awaited(raw: String?): List<JSONObject> = JSONArray(raw ?: "[]").let { array ->
        (0 until array.length()).map { array.getJSONObject(it) }
            .filter { clock() - it.getLong("since") < MAX_AWAITED_MS }
    }

    override suspend fun add(withdrawal: OwnWithdrawal) = editPreferences { preferences ->
        val all = JSONArray()
        (withdrawals(preferences[OWN_WITHDRAWALS]) + withdrawal).forEach {
            all.put(JSONObject().put("address", it.address).put("duffs", it.duffs).put("maxCoreFee", it.maxCoreFee))
        }
        preferences[OWN_WITHDRAWALS] = all.toString()
    }

    override suspend fun isAnyPaidBy(outputs: Collection<CoreOutput>): Boolean =
        withdrawals(getPreservingErrors(OWN_WITHDRAWALS)).any { outputs.any(it::isPaidBy) }

    private fun withdrawals(raw: String?): Set<OwnWithdrawal> = JSONArray(raw ?: "[]").let { array ->
        (0 until array.length()).map { array.getJSONObject(it) }
            .map { OwnWithdrawal(it.getString("address"), it.getLong("duffs"), it.getLong("maxCoreFee")) }
            .toSet()
    }

    private val refusals = ConcurrentHashMap<Pair<SignScope, String>, Refusal>()

    public override suspend fun onWalletWiped() {
        super.onWalletWiped()
        refusals.clear()
    }

    override fun refusal(scope: SignScope, hash: String): Refusal? = refusals[scope to hash]

    override suspend fun addIfAbsent(record: SignRecord): SignRecord {
        var stored = record
        editPreferences { preferences ->
            val records = decode(preferences[RECORDS])
            val existing = records.firstOrNull { it.matches(record) }
            stored = existing ?: record
            if (existing == null) preferences[RECORDS] = encode(records + record)
        }
        refusals.remove(record.scope to record.hash)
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
            refusals[record.scope to record.hash] = Refusal(record.identityId, result)
            preferences[RECORDS] = encode(records.filterNot { it.matches(record) })
        }
    }

    private fun SignRecord.matches(other: SignRecord) = scope == other.scope && hash == other.hash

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
    .put("chain", record.scope.chain)
    .put("wallet", record.scope.walletId)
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
        scope = SignScope(json.getString("chain"), json.getString("wallet")),
        hash = hash,
        identityId = identity,
        transactionId = transaction,
        signedBytes = bytes,
        state = state,
        process = json.getString("process"),
        updatedAt = json.getLong("updatedAt")
    )
}
