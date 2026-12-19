/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.more.connections.AppConnectKeyState.live
import de.schildbach.wallet.ui.more.connections.AppConnectKeyState.sameKey
import de.schildbach.wallet.ui.more.connections.AppConnectKeyState.sameKeyIdentity
import de.schildbach.wallet.ui.more.connections.protocol.AuthBinding
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import de.schildbach.wallet.ui.more.connections.protocol.KeyExchangeCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.wallet.Wallet
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.text.DateFormat
import java.util.Date

/**
 * The network and wallet part of a connection scope, `network:devnet:watching-key hash`. A record whose
 * scope starts with it and a `:` was written by this wallet (or a restore of its seed), whichever identity
 * it then held.
 */
internal fun connectWalletScope(wallet: Wallet): String {
    val network = Constants.NETWORK_PARAMETERS
    val devnet = if (network.id == NetworkParameters.ID_DEVNET) network.devNetName else ""
    return "${network.id}:$devnet:${Sha256Hash.of(wallet.watchingKey.pubKey)}"
}

internal class AppConnectIdentityMismatch(val requestedIdentityId: String, val walletIdentityId: String) :
    IllegalStateException("QR requests a different identity")

/**
 * One-QR, PV14 grant lifecycle, on the Dash Platform Kotlin SDK ([ConnectPlatform]). The mutex
 * covers approval, recovery and revocation.
 *
 * Signing: identity keys sign through the SDK's own signer; the app keys a login adds, and a fence
 * key, sign their own addition through a scope that holds them for that one identity update
 * (`PlatformWalletManager.withAdditionalSigningKeys`). The per-operation authorization and scope
 * checks run immediately before each write, before that scope is entered: the scope is one
 * operation, so a check inside it would see nothing the check before it did not.
 *
 * Writes follow iOS's `AppConnectWriteExecutor`: the grant record (the intent) is saved before any
 * submit, each write has a 60 s budget and is never retried here, a consensus error is a refusal and
 * anything else is resolved by reading state again (the identity, or the response document by its
 * `appEphemeralPubKeyHash`).
 */
internal class AppConnectSession(
    private val platform: ConnectPlatform,
    private val wallet: () -> Wallet?,
    private val identityId: () -> String?,
    private val config: DashConnectConfig,
    private val network: NetworkParameters = Constants.NETWORK_PARAMETERS
) {
    companion object {
        const val RESPONSE_CONTRACT = "H8F9mP1BM55TE1ShsxPZHzhyinaMdY9bMmP85mkDhcJJ"
        const val RESPONSE_TYPE = "loginKeyResponse"
        val RESPONSE_FIELDS = listOf("appEphemeralPubKeyHash", "walletEphemeralPubKey", "encryptedPayload")
        private const val DASHPAY = "Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7"
        private val SYSTEM_CONTRACTS = setOf(RESPONSE_CONTRACT, DASHPAY,
            "4fJLR2GYTPFdomuTVvNy3VRrvWgvkKPzqehEBpNf2nk6", "rUnsWrFu3PKyRMGk2mxmZVBPbQuZx2qtHeFjURoQevX",
            "GWRSAVFMjXx8HpQFaNJMqBV7MBgMK4br5UESsB4S31Ec", "7CSFGeF4WNzgDmx94zwvHkYaG3Dx4XEe5LFsFgJswLbm",
            "43gujrzZgXqcKBiScLa4T8XTDnRhenR9BLx8GWVHjPxF", "BsjE6tQxG47wffZCRQCovFx5rYrAYYC3rTVRWKro27LA",
            "6voHRaoiPcfmMhbqCA9dixH98xcgPQ9UEcuaXjpVu3LD", "EG7RGfV8fDTayC2FyVr8HwdpJh3fXDbVztcfE94UmN88")

        /**
         * The SDK accepts a proof up to 31 minutes old, so a block time is only a lower bound on
         * Platform's time. A grant must still be usable that much later.
         */
        const val PROOF_TIME_TOLERANCE_MS = 31 * 60_000L
        private val log = LoggerFactory.getLogger(AppConnectSession::class.java)
    }

    private val mutex = Mutex()

    fun scope(): String {
        val wallet = wallet() ?: error("Wallet unavailable")
        return "${connectWalletScope(wallet)}:${identityIdString()}"
    }

    private fun identityIdString() = identityId() ?: error("Identity unavailable")
    private fun identityIdBytes(): ByteArray = Base58.decode(identityIdString()).also {
        check(it.size == 32) { "Identity unavailable" }
    }
    private fun checkScope(expected: String) = check(scope() == expected) { "Wallet, identity or network changed. Scan again." }
    private suspend fun readIdentity(): ConnectIdentity = platform.identity(identityIdBytes()) ?: error("Identity not found")

    /** The SDK's version read probes the network first, so a failed read is null, not the version it started with. */
    private suspend fun requireProtocolVersion() {
        val version = platform.protocolVersion() ?: error(ConnectAvailability.VERSION_UNKNOWN_ERROR)
        check(version >= ConnectAvailability.MIN_PROTOCOL_VERSION) { ConnectAvailability.VERSION_TOO_OLD_ERROR }
    }

    private fun requestHash(request: DashKeyRequest) = Base58.encode(KeyExchangeCrypto.hash256(
        request.requireAppConnect().bytes
    ))

    suspend fun prepare(request: DashKeyRequest): AppConnectPlan = withContext(Dispatchers.IO) {
        val parsed = request.requireAppConnect()
        val scope = scope()
        val identity = readIdentity()
        requireProtocolVersion()
        val blockTime = identity.blockTime
        parsed.requireFresh(System.currentTimeMillis())
        parsed.identityHint?.let { hint ->
            if (!hint.contentEquals(identity.id)) {
                throw AppConnectIdentityMismatch(Base58.encode(hint), identity.idString)
            }
        }
        // A retry must show and use the original approved limits, not a new rolling expiry.
        val prior = config.getGrants().firstOrNull { it.getString("id") == "$scope:${requestHash(request)}" }
        val selectedAuth = prior?.let { indices(it, "authIndices") } ?: parsed.auth.indices.toSet()
        check(0 in selectedAuth && selectedAuth.all { it in parsed.auth.indices }) { "Stored grant does not match request" }
        val saved = prior?.let { record -> decodeKeys(record).filter { it.purpose == KeyPurpose.AUTHENTICATION } }
        check(saved == null || saved.size == selectedAuth.size) { "Stored grant does not match request" }
        // The approved limits replace the QR's before the expiry check, so it judges the expiry that will be used.
        val grants = parsed.auth.mapIndexed { index, grant ->
            val position = selectedAuth.sorted().indexOf(index)
            if (saved == null || position < 0) {
                AppConnectLimits.clamp(grant, blockTime, requireUsableExpiry = index in selectedAuth)
            } else {
                grant.copy(totalBudget = saved[position].totalBudget, expiresAt = saved[position].expiresAt)
                    .also { AppConnectLimits.requireUsableExpiry(it, blockTime) }
            }
        }
        val groupScopes = validateOwnership(request, grants)
        checkScope(scope)
        val text = buildString {
            append("App ID: ${Base58.encode(request.contractId)}\nQR label is not verified branding.\n\n")
            parsed.callback?.let { append("Return address: ${it.host} (not opened automatically).\n") }
            append("Requested ${maxOf(0, (System.currentTimeMillis() - parsed.createdAt) / 1000)} seconds ago.\n")
            append("Only these application keys are shared. Recovery phrase and master key are never shared. The app cannot register names or change identity keys. CRITICAL grants can spend your Platform credits on token purchases within the approved bounds and budgets. Payments credit the purchased token's contract owner, which may differ from the app owner; other credit transfers are not authorized.")
        }
        val encChoices = parsed.encryption.map {
            "${if (it.purpose == 1) "Encryption" else "Decryption"} key for this app (shared across sessions; omitted if another wallet controls it)."
        }
        AppConnectPlan(requestHash(request), scope, identity.idString, grants, text,
            selectedAuth, encChoices,
            prior?.let { indices(it, "encIndices") } ?: encChoices.indices.toSet(), prior != null, blockTime,
            groupScopes = groupScopes, previousGroupScopes = readApprovedGroupScopes(prior), requestedAt = parsed.createdAt)
            .let { if (it.recovering) it else it.withRequestedLimits() }
    }

    private suspend fun validateOwnership(request: DashKeyRequest, grants: List<AuthBinding>): Map<String, ConnectGroup> {
        val groups = mutableMapOf<String, ConnectGroup>()
        check(Base58.encode(request.contractId) !in SYSTEM_CONTRACTS) { "System contracts cannot be apps" }
        val app = platform.contract(request.contractId) ?: error("App contract not found")
        check(!app.isSystemContract) { "System contracts cannot be apps" }
        grants.forEach { grant ->
            if (grant.kind == 2) {
                val id = Base58.encode(grant.id)
                // A group read here must be the app owner's. One that cannot be read is not refused: like
                // iOS it is shown as administered (owner and admins unknown) and the user decides.
                val group = groups[id] ?: readGroupForConsent(grant.id)?.also { group ->
                    check(group.id.contentEquals(grant.id) && group.ownerId.contentEquals(app.ownerId)) {
                        "Requested group is not owned by the app"
                    }
                } ?: ConnectGroup.unreadable(grant.id)
                groups[id] = group
            } else {
                val owner = platform.contract(grant.id)?.ownerId
                val profileException = grant.kind == 1 && Base58.encode(grant.id) == DASHPAY && grant.documentType == "profile"
                check(owner?.contentEquals(app.ownerId) == true || profileException) { "A requested bound target is not owned by the app" }
            }
        }
        request.requireAppConnect().encryption.forEach {
            check(it.contractId.contentEquals(request.contractId)) { "Encryption must be bound to the app contract" }
            check(if (it.purpose == 1) app.requiresEncryptionKey else app.requiresDecryptionKey) {
                "App contract has not opted into this encryption key"
            }
        }
        return groups
    }

    /**
     * The group for the consent decision, or null when it cannot be read: not found, timed out or
     * failed. Cancellation is never swallowed.
     */
    private suspend fun readGroupForConsent(groupId: ByteArray): ConnectGroup? {
        val id = Base58.encode(groupId)
        val group = try {
            platform.contractGroup(groupId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("DashConnect contract group {} unreadable, treating it as administered: {}", id, e.toString())
            return null
        }
        if (group == null) log.warn("DashConnect contract group {} not found, treating it as administered", id)
        return group
    }

    /**
     * A derived pair whose public key is the one its private key gives: a mismatch registers nothing,
     * and the pair is closed (its private key wiped) before the throw, whether or not a caller holds it.
     */
    private fun ConnectKeyPair.verified(): ConnectKeyPair = also {
        val matches = try {
            KeyExchangeCrypto.compressedPublicKey(privateKey).contentEquals(publicKey)
        } catch (e: Exception) {
            close()
            throw e
        }
        if (!matches) {
            close()
            error("Derived key does not match its public key")
        }
    }

    /**
     * Every key this wallet derives for one app encryption binding (iOS `derivableEncryptionKeys`):
     * rotation 0, then 1, 2, … while the previous one is on the identity, no more than the identity
     * has keys of [purpose]; on testnet and devnet also the pre-rotation path, last. The caller closes
     * them.
     */
    private suspend fun derivableEncryptionKeys(identity: ConnectIdentity, contractId: ByteArray, purpose: KeyPurpose): List<ConnectKeyPair> {
        val keys = mutableListOf<ConnectKeyPair>()
        try {
            fun onIdentity(publicKey: ByteArray) = identity.keys.any { it.purpose == purpose && it.dataEquals(publicKey) }
            keys += platform.appEncryptionKey(identity.id, contractId, purpose, 0).verified()
            val maxRotations = maxOf(1, identity.keys.count { it.purpose == purpose })
            var next = 1
            while (onIdentity(keys.last().publicKey) && keys.size < maxRotations) {
                val key = platform.appEncryptionKey(identity.id, contractId, purpose, next)
                if (!onIdentity(key.publicKey)) {
                    key.close()
                    break
                }
                keys += key.verified()
                next++
            }
            if (network.id == NetworkParameters.ID_TESTNET || network.id == NetworkParameters.ID_DEVNET) {
                keys += platform.legacyAppEncryptionKey(identity.id, contractId, purpose).verified()
            }
            return keys
        } catch (e: Throwable) {
            keys.forEach { it.close() }
            throw e
        }
    }

    suspend fun approve(request: DashKeyRequest, plan: AppConnectPlan): DAppConnection = withContext(Dispatchers.IO) {
        val parsed = request.requireAppConnect()
        mutex.withLock {
            val authorize = coroutineContext.connectionAuthorization()
            checkScope(plan.scope)
            check(plan.requestHash == requestHash(request)) { "Approval does not match QR" }
            plan.requireMatches(request)
            check(0 in plan.selectedAuth && plan.selectedAuth.all { it in plan.grants.indices }) { "Primary grant is required" }
            check(plan.selectedEncryption.all { it in parsed.encryption.indices })
            parsed.requireFresh(System.currentTimeMillis())
            val selectedGrants = plan.selectedAuth.sorted().map { plan.grants[it] }
            plan.requireGroupScopes(validateOwnership(request, selectedGrants))
            val recordId = "${plan.scope}:${plan.requestHash}"
            var record = config.getGrants().firstOrNull { it.getString("id") == recordId }
            plan.requireStoredGroupConsent(record)
            check(record?.optString("state") != "disabled" && record?.optBoolean("permanentRevocationConfirmed") != true) {
                "This QR has already been revoked. Scan a new one."
            }
            authorize()
            checkScope(plan.scope)
            parsed.requireFresh(System.currentTimeMillis())
            // Every derived private key; wiped when the approval ends, however it ends.
            val derived = mutableListOf<ConnectKeyPair>()
            var ephemeral: ByteArray? = null
            try {
                var identity = readIdentity()
                check(identity.idString == plan.identityId) { "Identity changed. Scan again." }
                requireProtocolVersion()
                val time = identity.blockTime
                // Key IDs belong to the identity, not to an app or connection.
                requireOtherRegistrationsSettled(plan.scope, recordId, identity, time)
                // The rule preparation and the editable limits applied, on the block time read just now.
                check(selectedGrants.all { grant ->
                    grant.expiresAt?.let { it > time + AppConnectLimits.MIN_LIFETIME } == true
                }) { "Grant expired. Scan again." }
                val keys = mutableListOf<ConnectKey>()
                // The private keys sent to the app, in the order of [keys].
                val payloadKeys = mutableListOf<ByteArray>()
                var nextId = (identity.keys.maxOfOrNull { it.id } ?: -1) + 1
                plan.grants.forEachIndexed { index, grant ->
                    if (index !in plan.selectedAuth) return@forEachIndexed
                    val leaf = KeyExchangeCrypto.sessionRequestLeaf(request.appEphemeralPubKey, index)
                    val pair = platform.sessionKey(identity.id, leaf).also { derived += it }.verified()
                    payloadKeys += pair.privateKey
                    keys += ConnectKey(nextId++, KeyType.ECDSA_HASH160, KeyPurpose.AUTHENTICATION,
                        if (grant.securityLevel == 1) SecurityLevel.CRITICAL else SecurityLevel.HIGH,
                        bounds(grant), KeyExchangeCrypto.hash160(pair.publicKey),
                        totalBudget = grant.totalBudget, expiresAt = grant.expiresAt)
                }
                // A retry keeps the encryption slots its saved record was prepared with.
                val recordedEncryption = record?.let { saved ->
                    decodeKeys(saved).filter { it.purpose == KeyPurpose.ENCRYPTION || it.purpose == KeyPurpose.DECRYPTION }
                }
                parsed.encryption.forEachIndexed { index, binding ->
                    if (index !in plan.selectedEncryption) return@forEachIndexed
                    val purpose = if (binding.purpose == 1) KeyPurpose.ENCRYPTION else KeyPurpose.DECRYPTION
                    if (!AppConnectKeyState.recordsEncryptionBinding(recordedEncryption, binding.contractId, purpose)) {
                        return@forEachIndexed
                    }
                    val ours = derivableEncryptionKeys(identity, binding.contractId, purpose).also { derived += it }
                    val candidates = identity.keys.filter { key ->
                        key.purpose == purpose && (key.bounds as? ConnectBounds.SingleContract)?.id?.contentEquals(binding.contractId) == true
                    }
                    val indexedId = platform.currentContractKeyId(identity.id, binding.contractId, purpose)
                    val current = AppConnectKeyState.currentEncryptionKey(indexedId, candidates, ours.map { it.publicKey }, time)
                    when {
                        // The identity's current key is this wallet's: send it again, register nothing.
                        current != null -> {
                            payloadKeys += ours.first { current.dataEquals(it.publicKey) }.privateKey
                            keys += current
                        }
                        // No key for the contract and purpose at all: register rotation 0 and send it.
                        indexedId == null && candidates.isEmpty() -> {
                            val first = ours.first()
                            payloadKeys += first.privateKey
                            keys += ConnectKey(nextId++, KeyType.ECDSA_SECP256K1, purpose, SecurityLevel.MEDIUM,
                                ConnectBounds.SingleContract(binding.contractId), first.publicKey)
                        }
                        // Another wallet's key, or a disabled current one: left out (a rotation is never part of a login).
                        else -> Unit
                    }
                }
                if (record != null) {
                    val saved = decodeKeys(record)
                    check(saved.size == keys.size && saved.zip(keys).all { (a, b) -> sameKey(a, b, false) }) {
                        "Previous attempt has different grants. Disconnect it before trying again."
                    }
                    keys.clear()
                    keys.addAll(saved)
                } else {
                    check(keys.filter { it.purpose == KeyPurpose.AUTHENTICATION }.none { added ->
                        identity.keys.any { it.dataEquals(added.data) }
                    }) { "This ephemeral request key was already used. Scan a new QR." }
                    val eph = ECKey()
                    val ephemeralKey = eph.privKeyBytes.also { ephemeral = it }
                    val payload = KeyExchangeCrypto.encryptAppConnect(payloadKeys,
                        ephemeralKey, request.appEphemeralPubKey, identity.id)
                    val response = JSONObject().put("hash", Base58.encode(KeyExchangeCrypto.hash160(request.appEphemeralPubKey)))
                        .put("public", Base58.encode(eph.pubKey)).put("payload", Base58.encode(payload))
                    record = JSONObject().put("id", recordId).put("scope", plan.scope).put("app", Base58.encode(request.contractId))
                        .put("connection", parsed.connectionId?.let { Base58.encode(it) }.orEmpty())
                        .put("label", request.label).put("state", "prepared").put("response", response)
                        .put("updatedAt", System.currentTimeMillis())
                        .put("authIndices", JSONArray(plan.selectedAuth.sorted()))
                        .put("encIndices", JSONArray(plan.selectedEncryption.sorted()))
                        .put("keys", JSONArray(keys.map { it.toRecordJson() }))
                        .put("groupScopes", plan.groupScopesJson())
                    checkScope(plan.scope)
                    config.saveGrant(record)
                }
                val grantRecord = checkNotNull(record)
                val registered = keys.all { expected -> identity.keys.any { sameKey(it, expected) && live(it, time) } }
                val oldRecords = matchingRecords(plan.scope, Base58.encode(request.contractId)).filter {
                    it.getString("id") != recordId && parsed.connectionId != null &&
                        it.optString("connection") == grantRecord.optString("connection") &&
                        (it.optString("state") != "disabled" || !it.optBoolean("permanentRevocationConfirmed"))
                }
                val disable = AppConnectKeyState.revocableIds(AppConnectKeyState.inspect(
                    oldRecords.flatMap { decodeKeys(it) }, identity.keys, time))
                if (!registered || disable.isNotEmpty()) {
                    val additions = keys.filter { expected -> identity.keys.none { sameKey(it, expected) && live(it, time) } }
                    check(additions.none { addition -> identity.keys.any { it.id == addition.id } }) {
                        "Pending key IDs are occupied. Disconnect and scan a new QR."
                    }
                    check(additions.size <= 6) { "A grant must fit in one atomic key registration" }
                    checkScope(plan.scope)
                    parsed.requireFresh(System.currentTimeMillis())
                    // The intent, recorded before the submit: a retry reads the identity first.
                    config.saveGrant(grantRecord.withGrantState("pending").put("groupScopes", plan.groupScopesJson()))
                    checkScope(plan.scope)
                    identity = updateIdentityInBatches(additions, disable,
                        read = { checkScope(plan.scope); readIdentity() }) { current, add, ids ->
                        requireMasterKey(current)
                        checkScope(plan.scope)
                        parsed.requireFresh(System.currentTimeMillis())
                        plan.requireGroupScopes(validateOwnership(request, selectedGrants))
                        checkScope(plan.scope)
                        parsed.requireFresh(System.currentTimeMillis())
                        val outcome = platform.updateIdentity(current.id, add, ids, signingKeysFor(add, derived)) {
                            authorize()
                            checkScope(plan.scope)
                        }
                        requireNotRefused(outcome, "app key registration")
                    }
                }
                identity = awaitGrantConfirmation(
                    read = {
                        authorize()
                        checkScope(plan.scope)
                        readIdentity()
                    },
                    confirmed = { current ->
                        checkScope(plan.scope)
                        keys.all { expected -> current.keys.any { sameKey(it, expected) && live(it, current.blockTime) } } &&
                            disable.all { id -> current.keys.any { it.id == id && it.disabledAt != null } }
                    }
                )
                checkScope(plan.scope)
                config.saveGrant(grantRecord.withGrantState("confirmed"))
                oldRecords.forEach { config.saveGrant(settleConfirmedRevocation(it, null)) }
                plan.requireGroupScopes(validateOwnership(request, selectedGrants))
                authorize()
                checkScope(plan.scope)
                // Keep the exact scope approved for this response alongside its key set.
                grantRecord.put("groupScopes", plan.groupScopesJson())
                config.saveGrant(grantRecord)
                publish(identity, grantRecord, plan.scope, authorize)
                checkScope(plan.scope)
                config.saveGrant(grantRecord.withGrantState("active"))
                DAppConnection(Base58.encode(request.contractId), connectionDisplayName(request.label), "",
                    ConnectionStatus.ACTIVE, System.currentTimeMillis(), plan.scope)
            } finally {
                derived.forEach { it.close() }
                KeyExchangeCrypto.wipe(ephemeral)
            }
        }
    }

    /** The SECP256K1 keys among [add], which sign their own addition, with their private keys from [derived]. */
    private fun signingKeysFor(add: List<ConnectKey>, derived: List<ConnectKeyPair>): List<ConnectKeyPair> =
        add.filter { it.type == KeyType.ECDSA_SECP256K1 }.map { key ->
            checkNotNull(derived.firstOrNull { key.dataEquals(it.publicKey) }) { "Key ${key.id} is not one this wallet derived" }
        }

    /** A refusal is final for this attempt; any other outcome is settled by reading state again. */
    private fun requireNotRefused(outcome: ConnectWriteOutcome, what: String) {
        when (outcome) {
            is ConnectWriteOutcome.Refused -> throw ConnectWriteRefusedException(what, outcome.error)
            is ConnectWriteOutcome.Unknown -> log.warn("DashConnect {} outcome unknown; reading state again", what, outcome.error)
            ConnectWriteOutcome.Submitted -> Unit
        }
    }

    /** The SDK picks the MASTER key that signs an identity update; this only fails early without one. */
    private fun requireMasterKey(identity: ConnectIdentity) = check(identity.keys.any {
        it.purpose == KeyPurpose.AUTHENTICATION && it.securityLevel == SecurityLevel.MASTER && it.bounds == null &&
            live(it, identity.blockTime)
    }) { "This identity has no usable master key" }

    private fun bounds(grant: AuthBinding): ConnectBounds = when (grant.kind) {
        0 -> ConnectBounds.SingleContract(grant.id)
        1 -> ConnectBounds.DocumentType(grant.id, checkNotNull(grant.documentType) { "Document type missing" })
        else -> ConnectBounds.ContractGroup(grant.id)
    }

    private fun decodeKeys(record: JSONObject): List<ConnectKey> {
        val keys = record.getJSONArray("keys")
        return (0 until keys.length()).map { ConnectKey.fromRecordJson(keys.getJSONObject(it)) }
    }

    private fun needsRegistrationRecovery(record: JSONObject) = record.optString("state") != "prepared" &&
        (record.optString("state") != "disabled" || !record.optBoolean("permanentRevocationConfirmed"))

    internal suspend fun requireOtherRegistrationsSettled(scope: String, recordId: String, identity: ConnectIdentity, time: Long) {
        val otherRecords = config.getGrants().filter {
            it.getString("scope") == scope && it.getString("id") != recordId
        }
        requireSettled(otherRecords, identity, time)
    }

    private fun requireSettled(records: List<JSONObject>, identity: ConnectIdentity, time: Long) {
        check(records.filter { needsRegistrationRecovery(it) }.none { record ->
            AppConnectKeyState.unresolved(AppConnectKeyState.inspect(decodeKeys(record), identity.keys, time))
        }) { "Registration outcome is still unknown. Try again after it confirms; the grant record has been retained." }
    }

    private fun indices(record: JSONObject, name: String): Set<Int> = record.getJSONArray(name).let { values ->
        (0 until values.length()).map { values.getInt(it) }.toSet()
    }

    private suspend fun matchingRecords(scope: String, app: String) = config.getGrants().filter {
        it.getString("scope") == scope && it.getString("app") == app
    }

    private fun response(record: JSONObject) = record.getJSONObject("response")

    private fun fields(record: JSONObject): Map<String, ByteArray> = response(record).let {
        mapOf("appEphemeralPubKeyHash" to Base58.decode(it.getString("hash")),
            "walletEphemeralPubKey" to Base58.decode(it.getString("public")), "encryptedPayload" to Base58.decode(it.getString("payload")))
    }

    private suspend fun find(identity: ConnectIdentity, record: JSONObject): List<ConnectResponse> =
        platform.responses(identity.id, Base58.decode(response(record).getString("hash")))

    private fun exact(doc: ConnectResponse, record: JSONObject) = fields(record).all { (name, bytes) ->
        doc.fields[name]?.contentEquals(bytes) == true
    }

    internal suspend fun responsesToDelete(record: JSONObject, scope: String): List<JSONObject> =
        matchingRecords(scope, record.getString("app")).filter {
            it.getString("id") != record.getString("id") && it.optString("state") == "disabled" &&
                it.optBoolean("permanentRevocationConfirmed")
        }

    private suspend fun publish(identity: ConnectIdentity, record: JSONObject, scope: String, authorize: () -> Unit) {
        val encryptionKeys = decodeKeys(record).filter { it.purpose == KeyPurpose.ENCRYPTION || it.purpose == KeyPurpose.DECRYPTION }
        if (encryptionKeys.isNotEmpty()) {
            // Read again: a recorded key may have been disabled since the grant was confirmed.
            val current = readIdentity()
            check(current.id.contentEquals(identity.id)) { "Identity changed. Response was not published." }
            encryptionKeys.forEach { key ->
                val contract = checkNotNull(key.bounds) { "Application encryption key has no contract" }.id
                val indexedId = platform.currentContractKeyId(identity.id, contract, key.purpose)
                check(AppConnectKeyState.stillCurrentEncryptionKey(indexedId, key, current.keys, current.blockTime)) {
                    "Current application encryption key changed. Response was not published."
                }
            }
        }
        val existing = find(identity, record)
        check(existing.all { exact(it, record) }) { "Conflicting response exists for this QR" }
        // Independent connections may still need their responses. Only confirmed revoked grants are obsolete.
        responsesToDelete(record, scope).forEach { old -> deleteResponse(identity, old, scope, authorize) }
        if (existing.isNotEmpty()) return
        checkScope(scope)
        // Its returned id is a pre-broadcast placeholder: the response is confirmed by reading it back.
        val outcome = platform.createResponse(identity.id, fields(record)) {
            authorize()
            checkScope(scope)
        }
        requireNotRefused(outcome, "connection response")
        awaitResponseConfirmation(read = {
            authorize()
            checkScope(scope)
            find(identity, record)
        }, exact = { exact(it, record) }, report = { attempt, result ->
            log.info("DashConnect response confirmation attempt {}: {}", attempt, result)
        })
    }

    /**
     * Deletes the record's response documents and returns how many there were (0 when already absent).
     * A deletion whose outcome is unknown counts only once a read-back finds no exact response left;
     * otherwise this throws, so the caller keeps the grant record and settles nothing.
     */
    private suspend fun deleteResponse(
        identity: ConnectIdentity,
        record: JSONObject,
        scope: String,
        authorize: () -> Unit
    ): Int {
        // Read before every delete: a delete's refusal says only that it "may have been sent".
        val docs = find(identity, record)
        var unknown = false
        docs.forEach { doc ->
            check(exact(doc, record)) { "Stored response differs from Platform; refusing to delete" }
            checkScope(scope)
            val outcome = platform.deleteResponse(identity.id, doc) {
                authorize()
                checkScope(scope)
            }
            requireNotRefused(outcome, "response deletion")
            if (outcome is ConnectWriteOutcome.Unknown) unknown = true
        }
        if (unknown) {
            awaitGrantConfirmation(
                read = {
                    authorize()
                    checkScope(scope)
                    find(identity, record)
                },
                confirmed = { remaining -> remaining.none { exact(it, record) } },
                failureMessage = "Response deletion is not confirmed. The grant record was retained; retry to recover."
            )
        }
        return docs.size
    }

    suspend fun disconnect(app: String, expectedScope: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = expectedScope
            checkScope(scope)
            val records = matchingRecords(scope, app)
            check(records.isNotEmpty()) { "No revocable grant record for this connection" }
            revokeRecords(records, scope, app)
        }
    }

    suspend fun revokePrepared(request: DashKeyRequest, plan: AppConnectPlan) = withContext(Dispatchers.IO) {
        mutex.withLock {
            checkScope(plan.scope)
            check(plan.requestHash == requestHash(request)) { "Approval does not match QR" }
            val record = matchingRecords(plan.scope, Base58.encode(request.contractId))
                .firstOrNull { it.getString("id") == "${plan.scope}:${plan.requestHash}" }
            // Approval may have failed before it durably prepared or submitted any keys.
            if (record != null) revokeRecords(listOf(record), plan.scope)
        }
    }

    private suspend fun revokeRecords(records: List<JSONObject>, scope: String, completeApp: String? = null) {
        // Ids, counts and key ids only: never keys, payloads or anything secret.
        val apps = completeApp?.let { listOf(it) } ?: records.map { it.optString("app") }.distinct()
        log.info(
            "DashConnect revoke started for app {}: {} grant record(s), complete={}",
            apps, records.size, completeApp != null
        )
        try {
            revokeRecordsLogged(records, scope, completeApp, apps)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            log.info("DashConnect revoke for app {} cancelled: {}", apps, cancelled.message)
            throw cancelled
        } catch (error: Exception) {
            log.warn("DashConnect revoke for app {} failed", apps, error)
            throw error
        }
    }

    private suspend fun revokeRecordsLogged(
        records: List<JSONObject>,
        scope: String,
        completeApp: String?,
        apps: List<String>
    ) {
        val authorize = kotlin.coroutines.coroutineContext.connectionAuthorization()
        checkScope(scope)
        var identity = readIdentity()
        val time = identity.blockTime
        val disable = AppConnectKeyState.revocableIds(AppConnectKeyState.inspect(
            records.flatMap { decodeKeys(it) }, identity.keys, time))
        // Occupying one missing authentication ID prevents that entire atomic registration
        // from ever landing. The replacement key belongs only to this wallet, not the app.
        val fences = mutableListOf<ConnectKey>()
        val fenceKeys = mutableListOf<ConnectKeyPair>()
        try {
            records.filter { needsRegistrationRecovery(it) }.forEach { record ->
                val id = AppConnectKeyState.fenceId(AppConnectKeyState.inspect(decodeKeys(record), identity.keys, time))
                if (id != null && fences.none { it.id == id }) {
                    check(identity.keys.none { it.id == id }) { "Fence ID is already occupied" }
                    val pair = platform.fenceKey(identity.id, id).also { fenceKeys += it }.verified()
                    check((identity.keys + fences).none {
                        it.dataEquals(pair.publicKey) || it.dataEquals(KeyExchangeCrypto.hash160(pair.publicKey))
                    }) { "Wallet key is already in use. The pending registration was not fenced." }
                    fences += ConnectKey(id, KeyType.ECDSA_SECP256K1, KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH, null, pair.publicKey)
                }
            }
            log.info("DashConnect revoke for app {}: {} key id(s) to disable {}, {} fence key(s) {}",
                apps, disable.size, disable, fences.size, fences.map { it.id })
            if (disable.isNotEmpty() || fences.isNotEmpty()) {
                identity = updateIdentityInBatches(fences, disable, read = { checkScope(scope); readIdentity() }) { current, add, ids ->
                    submitIdentityUpdate(current, add, ids, signingKeysFor(add, fenceKeys), scope, authorize)
                    // Not yet confirmed: updateIdentityInBatches reads Platform back after this returns.
                    log.info(
                        "DashConnect revoke for app {}: identity update submitted, disabled key ids {}, added key ids {}",
                        apps, ids, add.map { it.id }
                    )
                }
                log.info("DashConnect revoke for app {}: identity update confirmed on Platform", apps)
            }
        } finally {
            fenceKeys.forEach { it.close() }
        }
        records.forEach { record ->
            val deleted = deleteResponse(identity, record, scope, authorize)
            log.info(
                "DashConnect revoke for app {}: response of grant {} {}",
                apps, record.optString("id").substringAfterLast(':'),
                if (deleted > 0) "deleted ($deleted)" else "already absent"
            )
        }
        checkScope(scope)
        val confirmedTime = identity.blockTime
        val unresolved = records.filter { needsRegistrationRecovery(it) &&
            AppConnectKeyState.unresolved(AppConnectKeyState.inspect(decodeKeys(it), identity.keys, confirmedTime)) }
        val unknown = completeApp?.let { unrecordedAppKeys(identity, it, scope) }
        checkScope(scope)
        records.filter { it !in unresolved }.forEach {
            config.saveGrant(settleConfirmedRevocation(it, unknown))
        }
        log.info("DashConnect revoke for app {}: {} grant(s) settled, {} unresolved, {} unrecorded app key id(s) {}",
            apps, records.size - unresolved.size, unresolved.size, unknown?.size ?: 0, unknown.orEmpty())
        check(unresolved.isEmpty()) {
            "Confirmed keys were revoked, but a registration outcome is still unknown. Retry to finish revocation; pending records have been retained."
        }
        check(unknown.isNullOrEmpty()) {
            "Recorded keys were revoked, but other enabled application keys (${unknown?.joinToString()}) remain. " +
                "Local history is incomplete, possibly after wallet recovery. Complete revocation is not confirmed."
        }
    }

    private suspend fun submitIdentityUpdate(current: ConnectIdentity, add: List<ConnectKey>, ids: List<Int>,
                                             signingKeys: List<ConnectKeyPair>, scope: String, authorize: () -> Unit) {
        requireMasterKey(current)
        checkScope(scope)
        val outcome = platform.updateIdentity(current.id, add, ids, signingKeys) {
            authorize()
            checkScope(scope)
        }
        requireNotRefused(outcome, "identity update")
    }

    /**
     * Enabled keys that can edit the DashPay profile but that no local grant record holds, e.g. after
     * a wallet restore, or from another wallet with the same identity.
     */
    suspend fun sharedProfileKeys(expectedScope: String): List<Int> = withContext(Dispatchers.IO) {
        checkScope(expectedScope)
        sharedProfileKeyIds(readIdentity(), expectedScope)
    }

    private suspend fun sharedProfileKeyIds(identity: ConnectIdentity, scope: String): List<Int> {
        // Prepared records count, so a key from an approval still in flight is never listed.
        val recorded = config.getGrants().filter { it.getString("scope") == scope }.flatMap { decodeKeys(it) }
        return AppConnectKeyState.unrecordedKeys(identity.keys, recorded) { key ->
            val bounds = key.bounds
            bounds is ConnectBounds.DocumentType && bounds.idString == DASHPAY && bounds.documentType == "profile"
        }
    }

    /** Disables those of [ids] that are still unlinked profile keys; a key recorded since is left alone. */
    suspend fun revokeSharedProfileKeys(ids: List<Int>, expectedScope: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = expectedScope
            val authorize = kotlin.coroutines.coroutineContext.connectionAuthorization()
            checkScope(scope)
            val identity = readIdentity()
            val disable = sharedProfileKeyIds(identity, scope).filter { it in ids }
            if (disable.isEmpty()) return@withLock
            updateIdentityInBatches(emptyList(), disable, read = { checkScope(scope); readIdentity() }) { current, add, keys ->
                submitIdentityUpdate(current, add, keys, emptyList(), scope, authorize)
            }
            checkScope(scope)
        }
    }

    internal suspend fun unrecordedAppKeys(identity: ConnectIdentity, app: String, scope: String): List<Int> {
        // Only an enabled authentication key with contract bounds can belong to an app.
        if (identity.keys.none { it.purpose == KeyPurpose.AUTHENTICATION && it.bounds != null &&
                it.disabledAt == null }) return emptyList()
        // Other locally recorded apps may legitimately have the same DashPay profile bounds.
        val recorded = config.getGrants().filter { it.getString("scope") == scope }.flatMap { decodeKeys(it) }
        val appId = Base58.decode(app)
        // Read only when a key needs it: an identity with no unrecorded key needs no contract reads.
        var appOwner: ByteArray? = null
        suspend fun owner(): ByteArray = appOwner ?: (platform.contract(appId)?.ownerId ?: error("App contract not found"))
            .also { appOwner = it }
        return AppConnectKeyState.unrecordedKeys(identity.keys, recorded) { key ->
            val bounds = checkNotNull(key.bounds)
            val target = bounds.id
            when (bounds) {
                // Unlike approval, a group that cannot be read fails closed: revocation must not be
                // reported complete while a key of the app may survive.
                is ConnectBounds.ContractGroup -> checkNotNull(platform.contractGroup(target)) {
                    "Contract group ownership could not be established. Complete revocation is not confirmed."
                }.ownerId.contentEquals(owner())
                is ConnectBounds.DocumentType -> target.contentEquals(appId) ||
                    (bounds.idString == DASHPAY && bounds.documentType == "profile") ||
                    (bounds.idString !in SYSTEM_CONTRACTS && contractOwner(target).contentEquals(owner()))
                is ConnectBounds.SingleContract -> target.contentEquals(appId) ||
                    (bounds.idString !in SYSTEM_CONTRACTS && contractOwner(target).contentEquals(owner()))
            }
        }
    }

    private suspend fun contractOwner(target: ByteArray): ByteArray =
        checkNotNull(platform.contract(target)) {
            "Contract ownership could not be established. Complete revocation is not confirmed."
        }.ownerId

    /** Platform time and, per app, the expiry of each authentication key that may still authorize it. */
    internal class PlatformAuthorization(val time: Long, val expiries: Map<String, List<Long>?>)

    /**
     * What Platform holds now for each app in [activeRecords]: its recorded keys still enabled, and any
     * enabled key of the app this wallet has no record of (e.g. registered on another device). An app whose
     * ownership cannot be established maps to null; the result is null when the identity cannot be read.
     */
    internal suspend fun platformAuthorization(
        expectedScope: String,
        activeRecords: Map<String, List<JSONObject>>
    ): PlatformAuthorization? = withContext(Dispatchers.IO) {
        try {
            checkScope(expectedScope)
            val identity = readIdentity()
            val expiries = activeRecords.mapValues { (app, records) ->
                try {
                    val unrecorded = unrecordedAppKeys(identity, app, expectedScope)
                    enabledAuthenticationExpiries(records, identity.keys) + identity.keys
                        .filter { it.id in unrecorded }.map { it.expiresAt ?: Long.MAX_VALUE }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
            }
            checkScope(expectedScope)
            PlatformAuthorization(identity.blockTime, expiries)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    /**
     * Platform expiry of each authentication key in [records] that is still enabled in [current]; a key
     * without an expiry counts as never expiring. Limits can change on Platform without changing the key.
     */
    internal fun enabledAuthenticationExpiries(records: List<JSONObject>, current: List<ConnectKey>): List<Long> =
        records.flatMap { record ->
            val keys = record.getJSONArray("keys")
            (0 until keys.length()).map { keys.getJSONObject(it) }
        }.filter { it.getInt("purpose") == KeyPurpose.AUTHENTICATION.ffiValue }.mapNotNull { json ->
            // Decode only keys still on the identity; a matching ID alone does not prove it is the same key.
            current.firstOrNull { it.id == json.optInt("id", -1) && it.disabledAt == null }
                ?.takeIf { sameKeyIdentity(it, ConnectKey.fromRecordJson(json)) }
                ?.let { it.expiresAt ?: Long.MAX_VALUE }
        }

    /** The terms the recorded keys grant, with their current Platform limits; null when no key is recorded. */
    suspend fun terms(app: String, expectedScope: String): ConnectionTerms? = withContext(Dispatchers.IO) {
        checkScope(expectedScope)
        // Each login adds a grant record. Every one that may still authorize access counts; fully
        // revoked logins are history, so they describe the connection only when nothing else is left.
        val records = matchingRecords(expectedScope, app)
        val live = records.filter { it.optString("state") != "disabled" ||
            !it.optBoolean("permanentRevocationConfirmed") || !it.optBoolean("appRevocationConfirmed") }
        val recorded = live.ifEmpty { listOfNotNull(records.maxByOrNull { it.optLong("updatedAt") }) }
            .flatMap { decodeKeys(it) }
        if (recorded.isEmpty()) return@withContext null
        // Platform can change a key's budget or expiry without changing the key, so describe each one
        // as Platform holds it now; a key no longer on the identity keeps its recorded terms.
        val identity = readIdentity()
        val current = identity.keys
        val keys = recorded.map { key -> current.firstOrNull { sameKeyIdentity(it, key) } ?: key }
        // What is left on each key still enabled on the identity; an unreadable one shows as unavailable.
        val funding = keys.filter { key -> key.purpose == KeyPurpose.AUTHENTICATION && key.disabledAt == null &&
            key.totalBudget != null && current.any { sameKeyIdentity(it, key) } }
            .distinctBy { it.id }
            .map { key ->
                val remaining = try {
                    platform.remainingBudget(identity.id, key.id)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    log.warn("Cannot read the remaining budget of key {}", key.id, error)
                    null
                }
                KeyFunding(capabilityKind(key), (key.bounds as? ConnectBounds.DocumentType)?.documentType,
                    checkNotNull(key.totalBudget), remaining)
            }
        checkScope(expectedScope)
        // A renewal disables the previous login's keys before the app confirms; they authorize nothing now.
        // A disconnect disables every authentication key but keeps encryption keys, so with no authentication
        // key left enabled the recorded keys describe what the app could do.
        val enabled = keys.filter { it.disabledAt == null }
        recordedTerms(if (enabled.any { it.purpose == KeyPurpose.AUTHENTICATION }) enabled else keys)
            .copy(keyFunding = funding)
    }

    suspend fun details(app: String, expectedScope: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = expectedScope
            checkScope(scope)
            val identity = readIdentity()
            val time = identity.blockTime
            val keys = matchingRecords(scope, app).flatMap { decodeKeys(it) }
                .filter { it.purpose == KeyPurpose.AUTHENTICATION }.distinctBy { it.id }
            val lines = keys.map { expected ->
                val current = identity.keys.firstOrNull { sameKeyIdentity(it, expected) }
                when {
                    current == null -> "Key ${expected.id}: not confirmed on identity"
                    current.disabledAt != null -> "Key ${expected.id}: permanently disabled"
                    !live(current, time) -> "Key ${expected.id}: expired but still enabled. Revoke access to disable it permanently."
                    else -> {
                        val remaining = try {
                            platform.remainingBudget(identity.id, current.id)
                        } catch (error: Exception) {
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            null
                        }
                        "Key ${current.id}: ${remaining?.let { "${formatDash(it)} DASH remaining" } ?: if (current.totalBudget == null) "No budget limit" else "Remaining budget unavailable"}\n" +
                            "Expires: ${current.expiresAt?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "No expiry"}"
                    }
                }
            }
            val text = lines.joinToString("\n\n")
            checkScope(scope)
            val historyWarning = try {
                val unknown = unrecordedAppKeys(identity, app, scope)
                if (unknown.isEmpty()) "" else "\n\nLocal history is incomplete. Other enabled application keys: ${unknown.joinToString()}. " +
                    "Revoking recorded keys alone will not revoke all access."
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                "\n\nAdditional authorization ownership checks are unavailable. Complete revocation cannot be verified. " +
                    "Revoke access is still available for recorded keys; incomplete checks will retain the recovery records."
            }
            checkScope(scope)
            text.ifEmpty { "This connection has no recorded key IDs. Review its keys on your identity; local removal cannot revoke access." } + historyWarning
        }
    }
}
