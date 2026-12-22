/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger
import java.util.Base64

/** The shared App Connect vectors (`app-connect-vectors.json`), carried as `dashpay://connect`. */
internal object ConnectVectors {
    val json: JsonObject by lazy {
        JsonParser.parseReader(ConnectVectors::class.java.getResourceAsStream("/app-connect-vectors.json")!!.reader()).asJsonObject
    }

    fun connectUri(body: ByteArray, network: String, callback: String? = null): String =
        "dashpay://connect?v=2&n=$network&r=${Base64.getUrlEncoder().withoutPadding().encodeToString(body)}" +
            (callback?.let { "&cb=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: "")

    /** The request vector (devnet, with its callback) as a `dashpay://connect` URI. */
    val requestUri: String by lazy {
        val request = json.getAsJsonObject("request")
        val legacy = request["uri"].asString
        val cb = legacy.substringAfter("cb=", "").takeIf { it.isNotEmpty() }?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        connectUri(Utils.HEX.decode(request["bytes"].asString), "d", cb)
    }

    /** The renewal vector (testnet, no callback). */
    val renewUri: String by lazy {
        connectUri(Utils.HEX.decode(json.getAsJsonObject("renewRequest")["bytes"].asString), "t")
    }

    fun request(): DashKeyRequest = DashConnectUri.parseConnectRequest(requestUri)
}

internal val TIME = 1_790_000_000_000L

internal fun id32(seed: Int) = ByteArray(32) { seed.toByte() }

internal fun masterKey(id: Int = 0) = ConnectKey(id, KeyType.ECDSA_SECP256K1, KeyPurpose.AUTHENTICATION, SecurityLevel.MASTER,
    null, ECKey().pubKey)

internal fun highKey(id: Int = 1) = ConnectKey(id, KeyType.ECDSA_SECP256K1, KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH,
    null, ECKey().pubKey)

internal fun appKey(
    id: Int,
    bounds: ConnectBounds = ConnectBounds.ContractGroup(id32(7)),
    budget: Long? = 1000,
    expiry: Long? = TIME + 86_400_000,
    data: ByteArray = ByteArray(20) { 1 },
    disabledAt: Long? = null,
    level: SecurityLevel = SecurityLevel.CRITICAL
) = ConnectKey(id, KeyType.ECDSA_HASH160, KeyPurpose.AUTHENTICATION, level, bounds, data,
    disabledAt = disabledAt, totalBudget = budget?.let { BigInteger.valueOf(it) }, expiresAt = expiry)

internal fun ConnectKey.with(
    disabledAt: Long? = this.disabledAt,
    totalBudget: BigInteger? = this.totalBudget,
    expiresAt: Long? = this.expiresAt
) = ConnectKey(id, type, purpose, securityLevel, bounds, data, readOnly, disabledAt, totalBudget, expiresAt)

/**
 * A [ConnectPlatform] held in memory. Writes apply to [keys] as Platform would (unless an outcome
 * is forced) and are recorded. Derived keys are deterministic per input, so a later derivation of
 * the same key gives the same pair.
 */
internal class FakeConnectPlatform(
    val identityId: ByteArray = id32(8),
    var keys: MutableList<ConnectKey> = mutableListOf(masterKey(0), highKey(1)),
    var blockTime: Long = System.currentTimeMillis()
) : ConnectPlatform {
    var identityFound = true
    /** Overrides [blockTime] for reads when set (a moving Platform clock). */
    var blockTimeSource: (() -> Long)? = null
    var identityReads = 0
    var identityError: Throwable? = null
    var protocolVersion: Int? = 14
    val contracts = mutableMapOf<String, ConnectContract>()
    val groups = mutableMapOf<String, ConnectGroup>()
    var groupError: Throwable? = null
    val groupReads = mutableListOf<String>()
    val contractReads = mutableListOf<String>()
    /** Current contract key id by "contract:purpose". */
    val contractKeyIds = mutableMapOf<String, Int>()
    val budgets = mutableMapOf<Int, BigInteger?>()
    var budgetError: Throwable? = null
    val documents = mutableListOf<ConnectResponse>()
    var username: String? = null

    class Update(val add: List<ConnectKey>, val disable: List<Int>, val signingKeys: List<Pair<ByteArray, ByteArray>>)
    val updates = mutableListOf<Update>()
    val created = mutableListOf<Map<String, ByteArray>>()
    val deleted = mutableListOf<ConnectResponse>()
    /** Forces an outcome (and skips applying the write) when it returns non-null. */
    var updateOutcome: (Update) -> ConnectWriteOutcome? = { null }
    var createOutcome: () -> ConnectWriteOutcome? = { null }
    var deleteOutcome: () -> ConnectWriteOutcome? = { null }
    /** Every pair handed out, to check they were wiped. */
    val handedOut = mutableListOf<ConnectKeyPair>()
    val events = mutableListOf<String>()

    fun contractId(contract: ByteArray, owner: ByteArray, encryption: Boolean = false, decryption: Boolean = false) {
        contracts[Base58.encode(contract)] = ConnectContract(owner, encryption, decryption)
    }

    override suspend fun identity(identityId: ByteArray): ConnectIdentity? {
        identityReads++
        events += "read"
        identityError?.let { throw it }
        check(identityId.contentEquals(this.identityId)) { "unexpected identity" }
        return if (identityFound) ConnectIdentity(identityId, keys.toList(), blockTimeSource?.invoke() ?: blockTime) else null
    }

    override suspend fun protocolVersion(): Int? = protocolVersion

    /** Overrides [contracts] when set (to throw, or to change state mid-read). */
    var contractAnswer: ((ByteArray) -> ConnectContract?)? = null

    override suspend fun contract(contractId: ByteArray): ConnectContract? {
        contractReads += Base58.encode(contractId)
        contractAnswer?.let { return it(contractId) }
        return contracts[Base58.encode(contractId)]
    }

    override suspend fun contractGroup(groupId: ByteArray): ConnectGroup? {
        groupReads += Base58.encode(groupId)
        groupError?.let { throw it }
        return groups[Base58.encode(groupId)]
    }

    override suspend fun currentContractKeyId(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose): Int? =
        contractKeyIds["${Base58.encode(contractId)}:$purpose"]

    val budgetReads = mutableListOf<Int>()

    override suspend fun remainingBudget(identityId: ByteArray, keyId: Int): BigInteger? {
        budgetReads += keyId
        budgetError?.let { throw it }
        return budgets[keyId]
    }

    override suspend fun responses(ownerId: ByteArray, appEphemeralPubKeyHash: ByteArray): List<ConnectResponse> =
        documents.filter { it.fields["appEphemeralPubKeyHash"]?.contentEquals(appEphemeralPubKeyHash) == true }

    override suspend fun username(identityId: ByteArray): String? = username

    private fun pair(vararg parts: Any): ConnectKeyPair {
        val seed = Sha256Hash.hash(parts.joinToString("|") { if (it is ByteArray) Utils.HEX.encode(it) else it.toString() }.toByteArray())
        val key = ECKey.fromPrivate(seed)
        return ConnectKeyPair(key.pubKey, key.privKeyBytes).also { handedOut += it }
    }

    override suspend fun sessionKey(identityId: ByteArray, leaf: ByteArray) = pair("session", identityId, leaf)

    /** Hands out app encryption keys whose public key is not their private key's ([AppConnectSession]'s check). */
    var mismatchedAppKeys = false

    override suspend fun appEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose, rotation: Int) =
        pair("app", identityId, contractId, purpose, rotation).let { pair ->
            if (!mismatchedAppKeys) pair else ConnectKeyPair(ECKey().pubKey, pair.privateKey)
        }

    override suspend fun legacyAppEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose) =
        pair("legacy", identityId, contractId, purpose)

    override suspend fun fenceKey(identityId: ByteArray, keyId: Int) = pair("fence", identityId, keyId)

    override suspend fun updateIdentity(
        identityId: ByteArray,
        add: List<ConnectKey>,
        disable: List<Int>,
        signingKeys: List<ConnectKeyPair>,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        beforeSubmit()
        val update = Update(add, disable, signingKeys.map { it.publicKey.copyOf() to it.privateKey.copyOf() })
        updates += update
        events += "update"
        updateOutcome(update)?.let { return it }
        apply(update)
        return ConnectWriteOutcome.Submitted
    }

    /** Lands [update] as Platform would: disables, adds, and makes an added encryption key the contract's current one. */
    fun apply(update: Update) {
        keys = (keys.map { key -> if (key.id in update.disable) key.with(disabledAt = blockTime) else key } + update.add).toMutableList()
        update.add.filter { it.purpose == KeyPurpose.ENCRYPTION || it.purpose == KeyPurpose.DECRYPTION }.forEach { key ->
            contractKeyIds["${Base58.encode(checkNotNull(key.bounds).id)}:${key.purpose}"] = key.id
        }
    }

    override suspend fun createResponse(
        ownerId: ByteArray,
        fields: Map<String, ByteArray>,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        beforeSubmit()
        created += fields
        events += "create"
        createOutcome()?.let { return it }
        documents += ConnectResponse(Sha256Hash.hash(fields.getValue("encryptedPayload")), fields)
        return ConnectWriteOutcome.Submitted
    }

    override suspend fun deleteResponse(
        ownerId: ByteArray,
        response: ConnectResponse,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        beforeSubmit()
        deleted += response
        events += "delete"
        deleteOutcome()?.let { return it }
        documents.removeAll { it.id.contentEquals(response.id) }
        return ConnectWriteOutcome.Submitted
    }
}

/**
 * An [AppConnectSession] over a [FakeConnectPlatform], a mocked wallet and an in-memory grant store
 * whose `saveGrant` upserts by id (a copy, as DataStore would keep it).
 */
internal class SessionFixture(
    val platform: FakeConnectPlatform = FakeConnectPlatform(),
    network: org.bitcoinj.core.NetworkParameters = org.bitcoinj.params.TestNet3Params.get()
) {
    var watchingKey: ByteArray = ByteArray(33) { 1 }
    val wallet = io.mockk.mockk<org.bitcoinj.wallet.Wallet>(relaxed = true).also {
        io.mockk.every { it.watchingKey.pubKey } answers { watchingKey }
    }
    val grants = mutableListOf<org.json.JSONObject>()
    val saved = mutableListOf<org.json.JSONObject>()
    val config = io.mockk.mockk<DashConnectConfig>(relaxed = true).also { config ->
        io.mockk.coEvery { config.getGrants() } answers { grants.map { org.json.JSONObject(it.toString()) } }
        io.mockk.coEvery { config.saveGrant(any()) } answers {
            val grant = org.json.JSONObject(firstArg<org.json.JSONObject>().toString())
            saved += grant
            grants.removeAll { it.getString("id") == grant.getString("id") }
            grants += grant
        }
    }
    var identityId: String? = Base58.encode(platform.identityId)
    val session = AppConnectSession(platform, { wallet }, { identityId }, config, network)

    fun scope() = session.scope()

    fun grant(id: String, app: String, state: String, keys: List<ConnectKey>, extra: (org.json.JSONObject) -> Unit = {}) =
        org.json.JSONObject().put("id", id).put("scope", scope()).put("app", app).put("state", state)
            .put("keys", org.json.JSONArray(keys.map { it.toRecordJson() })).also(extra).also { grants += it }
}
