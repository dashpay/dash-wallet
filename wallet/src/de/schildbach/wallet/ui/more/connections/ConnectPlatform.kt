/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.SdkContractBounds
import de.schildbach.wallet.service.platform.sdk.SdkIdentityJson
import de.schildbach.wallet.service.platform.sdk.SdkIdentityKeyRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Base58
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.queries.FetchedIdentityPublicKey
import org.dashfoundation.dashsdk.security.AdditionalSigningKey
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.util.Base64

/** An identity's keys as Platform proved them, with the block time of that proof. */
internal class ConnectIdentity(id: ByteArray, val keys: List<ConnectKey>, val blockTime: Long) {
    val id: ByteArray = id.copyOf()
    val idString: String get() = Base58.encode(id)
}

/** What DashConnect reads of a data contract: its owner and whether it takes identity encryption keys. */
internal class ConnectContract(
    ownerId: ByteArray,
    val requiresEncryptionKey: Boolean,
    val requiresDecryptionKey: Boolean
) {
    val ownerId: ByteArray = ownerId.copyOf()

    /** System contracts are owned by the all-zero identity. */
    val isSystemContract: Boolean get() = ownerId.all { it == 0.toByte() }
}

/**
 * A contract group as the iOS consent model reads it: its owner and admins, never its members
 * (decision 2 of docs/dashconnect-kotlin-sdk-migration.md).
 *
 * A group whose lookup failed is [unreadable]: like iOS, it carries a sentinel owner that no identity
 * has and no admins, and counts as administered, so the approve sheet warns instead of refusing. The
 * sentinel is stored in the grant record as-is, so the consent it was shown with reads back the same.
 */
class ConnectGroup(id: ByteArray, ownerId: ByteArray, adminIds: List<ByteArray>) {
    val id: ByteArray = id.copyOf()
    val ownerId: ByteArray = ownerId.copyOf()
    val adminIds: List<ByteArray> = adminIds.map { it.copyOf() }

    /** False when the owner and admins could not be read ([unreadable]). */
    val readable: Boolean get() = !ownerId.contentEquals(UNKNOWN_OWNER)

    /** Admins can add contracts to the group without the key holder's approval, or nobody knows who can. */
    val administered: Boolean get() = !readable || adminIds.isNotEmpty()

    companion object {
        private val UNKNOWN_OWNER = ByteArray(32) { 0xFF.toByte() }

        /** A group whose owner and admins could not be read; treated as administered. */
        fun unreadable(id: ByteArray) = ConnectGroup(id, UNKNOWN_OWNER, emptyList())
    }
}

/** A `loginKeyResponse` document as stored: its real `$id` and its byte fields. */
internal class ConnectResponse(id: ByteArray, val fields: Map<String, ByteArray>) {
    val id: ByteArray = id.copyOf()
}

/**
 * A derived key pair. The private half is the caller's to wipe ([close]); it never leaves the
 * operation that derived it.
 */
internal class ConnectKeyPair(val publicKey: ByteArray, val privateKey: ByteArray) : AutoCloseable {
    override fun close() {
        privateKey.fill(0)
    }
}

/**
 * What became of one write, mapped as iOS's `AppConnectWriteExecutor` does: a consensus error is a
 * refusal (nothing landed); any other failure, a timeout included, leaves the outcome unknown, and
 * the caller reads state again before deciding anything. No write is retried here.
 */
internal sealed class ConnectWriteOutcome {
    object Submitted : ConnectWriteOutcome()
    class Refused(val error: Throwable) : ConnectWriteOutcome()
    class Unknown(val error: Throwable) : ConnectWriteOutcome()
}

/** Platform refused a write (a consensus error): it did not land. */
internal class ConnectWriteRefusedException(what: String, cause: Throwable) :
    IllegalStateException("Platform refused the $what. Nothing was changed by it.", cause)

/** A Platform read did not answer in time: the answer is unknown, never absent. */
internal class ConnectReadTimeoutException(label: String) :
    IllegalStateException("Platform did not answer ($label). Check your connection and try again.")

/** [t] as a write outcome: a consensus error anywhere in its cause chain is a refusal. */
internal fun classifyConnectWriteFailure(t: Throwable): ConnectWriteOutcome {
    var link: Throwable? = t
    var depth = 0
    while (link != null && depth < 16) {
        if ((link as? DashSdkError)?.consensusError != null) return ConnectWriteOutcome.Refused(t)
        link = link.cause
        depth++
    }
    return ConnectWriteOutcome.Unknown(t)
}

/**
 * The Platform operations DashConnect needs, on the Dash Platform Kotlin SDK. One implementation
 * ([SdkConnectPlatform]); the interface exists so [AppConnectSession] runs against a fake in unit
 * tests. There is no legacy path: DashConnect runs only after the cutover.
 *
 * Every write takes `beforeSubmit`, which the session uses for its per-operation authorization and
 * scope checks; it runs before the signing scope is entered (the scope is one operation), and a
 * throw from it means nothing was submitted.
 */
internal interface ConnectPlatform {
    /** The identity's keys and the proof's block time; null when Platform proves no such identity. */
    suspend fun identity(identityId: ByteArray): ConnectIdentity?

    /** The network's protocol version, or null when it could not be read. */
    suspend fun protocolVersion(): Int?

    suspend fun contract(contractId: ByteArray): ConnectContract?

    /**
     * The group's owner and admins; null when Platform proves no such group. Throws when unreadable.
     * Approval treats both as an unreadable, administered group; revocation fails closed on both.
     */
    suspend fun contractGroup(groupId: ByteArray): ConnectGroup?

    /** Platform's current key of [purpose] for the identity and contract (possibly disabled), or null. */
    suspend fun currentContractKeyId(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose): Int?

    /** Credits left of the key's budget; null for a key without one. */
    suspend fun remainingBudget(identityId: ByteArray, keyId: Int): BigInteger?

    /** The owner's `loginKeyResponse` documents for [appEphemeralPubKeyHash]. */
    suspend fun responses(ownerId: ByteArray, appEphemeralPubKeyHash: ByteArray): List<ConnectResponse>

    /** The identity's DPNS username in display form, or null. */
    suspend fun username(identityId: ByteArray): String?

    /** DIP-13 sub-feature 6: the session authentication key for [leaf]. */
    suspend fun sessionKey(identityId: ByteArray, leaf: ByteArray): ConnectKeyPair

    /** DIP-13 sub-feature 7: one half of the app encryption pair at [rotation]. */
    suspend fun appEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose, rotation: Int): ConnectKeyPair

    /** The app encryption key at the pre-rotation path (testnet and devnet only). */
    suspend fun legacyAppEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose): ConnectKeyPair

    /** The wallet's own identity key at key index [keyId], used to fence a key id. */
    suspend fun fenceKey(identityId: ByteArray, keyId: Int): ConnectKeyPair

    /**
     * Adds [add] and disables [disable] in one identity update. [signingKeys] are the keys being
     * added that must sign it themselves (SECP256K1); identity keys sign through the SDK's signer.
     */
    suspend fun updateIdentity(
        identityId: ByteArray,
        add: List<ConnectKey>,
        disable: List<Int>,
        signingKeys: List<ConnectKeyPair>,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome

    suspend fun createResponse(ownerId: ByteArray, fields: Map<String, ByteArray>, beforeSubmit: suspend () -> Unit): ConnectWriteOutcome

    suspend fun deleteResponse(ownerId: ByteArray, response: ConnectResponse, beforeSubmit: suspend () -> Unit): ConnectWriteOutcome
}

/** The [ConnectPlatform] on the running SDK. Fails closed: every failure propagates. */
internal class SdkConnectPlatform(
    private val sdkService: DashSdkService
) : ConnectPlatform {
    companion object {
        private val log = LoggerFactory.getLogger(SdkConnectPlatform::class.java)

        /** iOS `AppConnectWriteExecutor`: one write, no retry. */
        const val WRITE_TIMEOUT_MS = 60_000L
        const val READ_TIMEOUT_MS = 60_000L
        private val responseContractId: ByteArray by lazy { Base58.decode(AppConnectSession.RESPONSE_CONTRACT) }
    }

    private suspend fun sdk(): org.dashfoundation.dashsdk.Sdk {
        sdkService.ensureStarted()
        return checkNotNull(sdkService.sdkOrNull()) { "Dash Platform SDK unavailable" }
    }

    private suspend fun manager(): PlatformWalletManager {
        sdkService.ensureStarted()
        return checkNotNull(sdkService.walletManagerOrNull()) { "Dash Platform SDK wallet unavailable" }
    }

    private fun PlatformWalletManager.wallet(): ManagedPlatformWallet =
        checkNotNull(wallets.value.values.singleOrNull()) { "Dash Platform SDK wallet not loaded" }

    private class Box<T>(val value: T)

    /** A bounded read: a timeout is a failure ("unknown"), never the SDK's own null. */
    private suspend fun <T> read(label: String, block: suspend () -> T): T =
        (withTimeoutOrNull(READ_TIMEOUT_MS) { Box(block()) } ?: throw ConnectReadTimeoutException(label)).value

    override suspend fun identity(identityId: ByteArray): ConnectIdentity? {
        val sdk = sdk()
        val proved = read("identity keys") { sdk.identities.fetchPublicKeysWithBlockTime(identityId) }
        val typed = proved.keys ?: return null
        // The typed read carries no contract bounds; the JSON of the same query does.
        val json = read("identity key bounds") { sdk.identities.fetchPublicKeys(Base58.encode(identityId)) }
            ?: error("Identity keys could not be read. Try again.")
        val records = SdkIdentityJson.parsePublicKeys(json)
        check(sameKeys(typed, records)) { "Identity keys changed while they were read. Try again." }
        return ConnectIdentity(identityId, records.map { it.toConnectKey() }, proved.blockTimeMs)
    }

    /** The two reads describe the same keys (they are separate queries, possibly of different nodes). */
    private fun sameKeys(typed: List<FetchedIdentityPublicKey>, records: List<SdkIdentityKeyRecord>): Boolean =
        typed.size == records.size && typed.all { fetched ->
            val k = fetched.key
            records.any {
                it.id == k.keyId && it.data.contentEquals(k.data) && it.purpose == k.purpose.ffiValue &&
                    it.securityLevel == k.securityLevel.ffiValue && it.type == k.keyType.ffiValue &&
                    it.disabledAt == k.disabledAt && it.expiresAt == k.expiresAt &&
                    it.totalBudget == k.totalBudget?.let { budget -> BigInteger(java.lang.Long.toUnsignedString(budget)) }
            }
        }

    private fun SdkIdentityKeyRecord.toConnectKey() = ConnectKey(
        id = id,
        type = ConnectKey.keyType(type),
        purpose = ConnectKey.keyPurpose(purpose),
        securityLevel = ConnectKey.securityLevel(securityLevel),
        bounds = when (val b = contractBounds) {
            null -> null
            is SdkContractBounds.SingleContract -> ConnectBounds.SingleContract(b.id.toBuffer())
            is SdkContractBounds.DocumentType -> ConnectBounds.DocumentType(b.id.toBuffer(), b.documentTypeName)
            is SdkContractBounds.ContractGroup -> ConnectBounds.ContractGroup(b.id.toBuffer())
        },
        data = data,
        readOnly = readOnly,
        disabledAt = disabledAt,
        totalBudget = totalBudget,
        expiresAt = expiresAt
    )

    override suspend fun protocolVersion(): Int? = sdkService.currentProtocolVersion()

    override suspend fun contract(contractId: ByteArray): ConnectContract? {
        val sdk = sdk()
        val json = read("data contract") { sdk.contracts.fetchJson(Base58.encode(contractId)) } ?: return null
        return parseContract(json, contractId)
    }

    override suspend fun contractGroup(groupId: ByteArray): ConnectGroup? {
        val sdk = sdk()
        val info = read("contract group") { sdk.groups.contractGroupInfo(Base58.encode(groupId)) } ?: return null
        return ConnectGroup(groupId, identifier(info.ownerId, "group owner"), info.adminIds.map { identifier(it, "group admin") })
    }

    override suspend fun currentContractKeyId(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose): Int? {
        val sdk = sdk()
        val identity = Base58.encode(identityId)
        val json = read("contract keys") {
            sdk.identities.fetchContractKeys(listOf(identity), Base58.encode(contractId), listOf(purpose.ffiValue), null)
        } ?: return null
        return parseContractKeyId(json, identity, purpose)
    }

    override suspend fun remainingBudget(identityId: ByteArray, keyId: Int): BigInteger? {
        val sdk = sdk()
        val json = read("key budget") {
            sdk.identities.fetchKeysRemainingBudgets(Base58.encode(identityId), listOf(keyId))
        } ?: error("Remaining budget unavailable")
        val value = (JsonParser.parseString(json) as? JsonObject)?.get(keyId.toString()) ?: return null
        if (value is JsonNull) return null
        return BigInteger(value.asString)
    }

    override suspend fun responses(ownerId: ByteArray, appEphemeralPubKeyHash: ByteArray): List<ConnectResponse> {
        val sdk = sdk()
        // Byte-array where values go as base64 (platform-value's text rule), identifiers as base58.
        val where = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("field", "appEphemeralPubKeyHash"); addProperty("operator", "==")
                addProperty("value", Base64.getEncoder().encodeToString(appEphemeralPubKeyHash))
            })
            add(JsonObject().apply {
                addProperty("field", "\$ownerId"); addProperty("operator", "==")
                addProperty("value", Base58.encode(ownerId))
            })
        }.toString()
        val json = read("connection response") {
            sdk.contracts.fetch(AppConnectSession.RESPONSE_CONTRACT).use { contract ->
                sdk.documents.search(contract, AppConnectSession.RESPONSE_TYPE, where, null, 100)
            }
        } ?: error("Connection responses could not be read")
        return parseResponses(json)
    }

    override suspend fun username(identityId: ByteArray): String? {
        val sdk = sdk()
        val json = read("username") { sdk.dpns.usernames(Base58.encode(identityId), 1) } ?: return null
        val array = JsonParser.parseString(json) as? JsonArray ?: return null
        return array.firstNotNullOfOrNull { (it as? JsonObject)?.get("label")?.takeIf { label -> label.isJsonPrimitive }?.asString }
    }

    override suspend fun sessionKey(identityId: ByteArray, leaf: ByteArray): ConnectKeyPair {
        val manager = manager()
        val (private, public) = manager.deriveConnectKey(
            manager.wallet().walletId, PlatformWalletManager.ConnectSubFeature.SESSION_AUTHENTICATION, identityId, leaf
        )
        return ConnectKeyPair(public, private)
    }

    override suspend fun appEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose, rotation: Int): ConnectKeyPair {
        val manager = manager()
        val (private, public) = manager.deriveConnectKey(
            manager.wallet().walletId, PlatformWalletManager.ConnectSubFeature.APP_ENCRYPTION, identityId, contractId,
            connectPurpose(purpose), rotation
        )
        return ConnectKeyPair(public, private)
    }

    override suspend fun legacyAppEncryptionKey(identityId: ByteArray, contractId: ByteArray, purpose: KeyPurpose): ConnectKeyPair {
        val manager = manager()
        val (private, public) = manager.deriveLegacyAppEncryptionKey(
            manager.wallet().walletId, identityId, contractId, connectPurpose(purpose)
        )
        return ConnectKeyPair(public, private)
    }

    private fun connectPurpose(purpose: KeyPurpose) = when (purpose) {
        KeyPurpose.ENCRYPTION -> PlatformWalletManager.ConnectKeyPurpose.ENCRYPTION
        KeyPurpose.DECRYPTION -> PlatformWalletManager.ConnectKeyPurpose.DECRYPTION
        else -> throw IllegalArgumentException("Not an app encryption purpose: $purpose")
    }

    override suspend fun fenceKey(identityId: ByteArray, keyId: Int): ConnectKeyPair {
        val manager = manager()
        val identityIndex = checkNotNull(sdkService.databaseOrNull()?.identityDao()?.getByIdentityId(identityId)?.identityIndex) {
            "This wallet's identity slot is unknown, so the pending registration was not fenced"
        }
        val (private, public) = manager.deriveIdentityKeyPair(
            manager.wallet().walletId, KeyType.ECDSA_SECP256K1, identityIndex, keyId
        )
        return ConnectKeyPair(public, private)
    }

    override suspend fun updateIdentity(
        identityId: ByteArray,
        add: List<ConnectKey>,
        disable: List<Int>,
        signingKeys: List<ConnectKeyPair>,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        val manager = manager()
        val wallet = manager.wallet()
        val pubkeys = add.map { it.toIdentityPubkey() }
        beforeSubmit()
        return submit("identity update") {
            if (signingKeys.isEmpty()) {
                manager.identityUpdates.update(wallet.handle, identityId, pubkeys, disable, manager.signerHandle)
            } else {
                // The SDK copies the keys for this one operation and zeroes its copies afterwards.
                manager.withAdditionalSigningKeys(signingKeys.map { AdditionalSigningKey(it.publicKey, it.privateKey) }) { handle ->
                    manager.identityUpdates.update(wallet.handle, identityId, pubkeys, disable, handle)
                }
            }
        }
    }

    override suspend fun createResponse(
        ownerId: ByteArray,
        fields: Map<String, ByteArray>,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        val manager = manager()
        val wallet = manager.wallet()
        beforeSubmit()
        // The returned `$id` is the pre-broadcast placeholder, not the stored document's: not used.
        return submit("connection response") {
            manager.documentTransactions.create(
                wallet.handle, ownerId, responseContractId, AppConnectSession.RESPONSE_TYPE, hexProperties(fields), manager.signerHandle
            )
        }
    }

    override suspend fun deleteResponse(
        ownerId: ByteArray,
        response: ConnectResponse,
        beforeSubmit: suspend () -> Unit
    ): ConnectWriteOutcome {
        val manager = manager()
        val wallet = manager.wallet()
        beforeSubmit()
        // loginKeyResponse is index-only: deleted by its values. Refusals are untyped ("may have been sent").
        return submit("response deletion") {
            manager.documentTransactions.deleteByValues(
                wallet.handle, ownerId, responseContractId, AppConnectSession.RESPONSE_TYPE, response.id,
                hexProperties(response.fields), manager.signerHandle
            )
        }
    }

    private suspend fun submit(what: String, block: suspend () -> Unit): ConnectWriteOutcome = try {
        if (withTimeoutOrNull(WRITE_TIMEOUT_MS) { block(); true } == null) {
            log.warn("DashConnect {} did not answer within {} ms; its outcome is unknown", what, WRITE_TIMEOUT_MS)
            ConnectWriteOutcome.Unknown(ConnectReadTimeoutException(what))
        } else {
            ConnectWriteOutcome.Submitted
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: LinkageError) {
        // The SDK's native library is missing: nothing can have been sent.
        ConnectWriteOutcome.Refused(IllegalStateException("Dash Platform SDK native library unavailable", e))
    } catch (e: Exception) {
        classifyConnectWriteFailure(e).also { log.warn("DashConnect {} failed: {}", what, it.javaClass.simpleName, e) }
    }
}

/** The create's property format: byte arrays as hex. */
internal fun hexProperties(fields: Map<String, ByteArray>): String =
    JsonObject().apply { fields.forEach { (name, bytes) -> addProperty(name, Utils.HEX.encode(bytes)) } }.toString()

private fun identifier(base58: String, what: String): ByteArray {
    val bytes = try {
        Base58.decode(base58)
    } catch (e: Exception) {
        throw IllegalStateException("Invalid $what identifier", e)
    }
    check(bytes.size == 32) { "Invalid $what identifier" }
    return bytes
}

/**
 * A data contract's JSON as `contracts.fetchJson` returns it (rs-dpp serde, camelCase):
 * `{"id":"<base58>","ownerId":"<base58>","config":{"requiresIdentityEncryptionBoundedKey":null|n,...},...}`.
 * A missing owner throws; a missing config reads as taking no encryption keys.
 */
internal fun parseContract(json: String, expectedId: ByteArray): ConnectContract {
    val obj = JsonParser.parseString(json) as? JsonObject ?: error("Data contract is not a JSON object")
    obj.get("id")?.takeIf { it.isJsonPrimitive }?.let {
        check(identifier(it.asString, "contract").contentEquals(expectedId)) { "Platform returned a different contract" }
    }
    val owner = obj.get("ownerId")?.takeIf { it.isJsonPrimitive } ?: error("Data contract has no owner")
    val config = obj.get("config") as? JsonObject
    fun requires(name: String): Boolean = config?.get(name)?.let { it !is JsonNull } ?: false
    return ConnectContract(
        identifier(owner.asString, "contract owner"),
        requires("requiresIdentityEncryptionBoundedKey"),
        requires("requiresIdentityDecryptionBoundedKey")
    )
}

/**
 * `identities.fetchContractKeys` for one identity and purpose:
 * `{"<identity>":{"encryption":{"id":7,...,"disabled_at":null}|null}}`. The key id, disabled or not.
 */
internal fun parseContractKeyId(json: String, identity: String, purpose: KeyPurpose): Int? {
    val root = JsonParser.parseString(json) as? JsonObject ?: error("Contract keys are not a JSON object")
    val entry = root.get(identity) as? JsonObject ?: return null
    val key = entry.get(purpose.name.lowercase()) ?: return null
    if (key is JsonNull) return null
    val id = (key as? JsonObject)?.get("id") ?: error("Contract key has no id")
    return id.asInt.also { require(it >= 0) { "Invalid contract key id" } }
}

/** `documents.search`: `{"documents":[{"$id":"<base58>","appEphemeralPubKeyHash":"<base64>",...}],...}`. */
internal fun parseResponses(json: String): List<ConnectResponse> {
    val root = JsonParser.parseString(json) as? JsonObject ?: error("Document search is not a JSON object")
    val documents = root.get("documents") as? JsonArray ?: error("Document search has no documents")
    return documents.map { element: JsonElement ->
        val doc = element as? JsonObject ?: error("Document is not a JSON object")
        val id = identifier(doc.get("\$id")?.asString ?: error("Document has no id"), "document")
        ConnectResponse(id, AppConnectSession.RESPONSE_FIELDS.associateWith { name ->
            val value = doc.get(name)?.takeIf { it.isJsonPrimitive }?.asString ?: error("Document field $name is missing")
            Base64.getDecoder().decode(value)
        })
    }
}
