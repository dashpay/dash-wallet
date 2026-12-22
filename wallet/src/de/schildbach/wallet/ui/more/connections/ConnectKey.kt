/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.json.JSONObject
import java.math.BigInteger
import java.util.Base64

/**
 * The contract bounds of an identity key as DashConnect reads and records them. [id] is a 32-byte
 * contract id, or a contract group id for [ContractGroup].
 */
internal sealed class ConnectBounds(val type: String, id: ByteArray) {
    val id: ByteArray = id.copyOf()

    init {
        require(id.size == 32) { "contract bounds id must be 32 bytes" }
    }

    class SingleContract(id: ByteArray) : ConnectBounds("singleContract", id)
    class DocumentType(id: ByteArray, val documentType: String) : ConnectBounds("documentType", id)
    class ContractGroup(id: ByteArray) : ConnectBounds("contractGroup", id)

    val idString: String get() = Base58.encode(id)

    /** The record format the legacy model wrote (`ContractBounds.toJSON`): kept so stored grants still read. */
    fun toRecordJson(): JSONObject = JSONObject().put("type", type).put("identifier", idString).also {
        if (this is DocumentType) it.put("documentType", documentType)
    }

    fun toSdk(): ContractBounds = when (this) {
        is SingleContract -> ContractBounds.SingleContract(id)
        is DocumentType -> ContractBounds.SingleContractDocumentType(id, documentType)
        is ContractGroup -> ContractBounds.ContractGroup(id)
    }

    override fun equals(other: Any?): Boolean = other is ConnectBounds && other.type == type &&
        other.id.contentEquals(id) && (other as? DocumentType)?.documentType == (this as? DocumentType)?.documentType

    override fun hashCode(): Int = 31 * type.hashCode() + id.contentHashCode()

    override fun toString(): String = "$type:$idString" + ((this as? DocumentType)?.let { "/${it.documentType}" } ?: "")

    companion object {
        fun fromRecordJson(json: JSONObject): ConnectBounds {
            val id = Base58.decode(json.getString("identifier"))
            return when (val type = json.getString("type")) {
                "singleContract" -> SingleContract(id)
                "documentType" -> DocumentType(id, json.getString("documentType"))
                "contractGroup" -> ContractGroup(id)
                else -> throw IllegalArgumentException("Unknown contract bounds type $type")
            }
        }
    }
}

/**
 * An identity public key as DashConnect reads it from Platform (through the Kotlin SDK) and records
 * it in a grant. Enums are the SDK's ([KeyType], [KeyPurpose], [SecurityLevel]), whose ordinals are
 * rs-dpp's discriminants.
 */
internal class ConnectKey(
    val id: Int,
    val type: KeyType,
    val purpose: KeyPurpose,
    val securityLevel: SecurityLevel,
    val bounds: ConnectBounds?,
    data: ByteArray,
    val readOnly: Boolean = false,
    val disabledAt: Long? = null,
    /** Credits; null for a key without a budget. */
    val totalBudget: BigInteger? = null,
    val expiresAt: Long? = null
) {
    private val bytes = data.copyOf()
    val data: ByteArray get() = bytes.copyOf()

    init {
        require(id >= 0) { "key id must be non-negative" }
        require(totalBudget == null || (totalBudget.signum() >= 0 && totalBudget.bitLength() <= 64)) {
            "key budget must fit an unsigned 64-bit value"
        }
    }

    fun dataEquals(other: ByteArray): Boolean = bytes.contentEquals(other)

    /**
     * The record format the legacy model wrote (`IdentityPublicKey.toJSON`), so grants recorded
     * before the move to the SDK and after it read the same way: numeric enums, base64 data, the
     * limits and `version` 1 only when a limit is set.
     */
    fun toRecordJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type.ffiValue)
        .put("purpose", purpose.ffiValue)
        .put("securityLevel", securityLevel.ffiValue)
        .put("data", Base64.getEncoder().encodeToString(bytes))
        .put("readOnly", readOnly)
        .also { json ->
            disabledAt?.let { json.put("disabledAt", it) }
            if (totalBudget != null || expiresAt != null) json.put("version", 1)
            totalBudget?.let { json.put("totalBudget", it) }
            expiresAt?.let { json.put("expiresAt", it) }
            bounds?.let { json.put("contractBounds", it.toRecordJson()) }
        }

    /** The key to add in an identity update. */
    fun toIdentityPubkey(): IdentityPubkey = IdentityPubkey(
        keyId = id,
        keyType = type,
        purpose = purpose,
        securityLevel = securityLevel,
        pubkeyBytes = bytes.copyOf(),
        readOnly = readOnly,
        contractBounds = bounds?.toSdk(),
        totalBudget = totalBudget?.let {
            require(it.bitLength() <= 63) { "key budget out of range" }
            it.toLong()
        },
        expiresAt = expiresAt
    )

    override fun toString(): String =
        "ConnectKey(id=$id, $purpose/$securityLevel/$type, bounds=$bounds, disabledAt=$disabledAt, " +
            "totalBudget=$totalBudget, expiresAt=$expiresAt)"

    companion object {
        /**
         * Reads a key from a grant record. Every field the legacy writer always wrote is required: a
         * malformed record throws rather than reading as a different key.
         */
        fun fromRecordJson(json: JSONObject): ConnectKey {
            fun optLong(name: String): Long? = if (!json.has(name) || json.isNull(name)) null else json.getLong(name)
            return ConnectKey(
                id = json.getInt("id"),
                type = keyType(json.getInt("type")),
                purpose = keyPurpose(json.getInt("purpose")),
                securityLevel = securityLevel(json.getInt("securityLevel")),
                bounds = json.optJSONObject("contractBounds")?.let { ConnectBounds.fromRecordJson(it) },
                data = Base64.getDecoder().decode(json.getString("data")),
                readOnly = json.optBoolean("readOnly", false),
                disabledAt = optLong("disabledAt"),
                totalBudget = if (!json.has("totalBudget") || json.isNull("totalBudget")) null
                else BigInteger(json.get("totalBudget").toString()),
                expiresAt = optLong("expiresAt")
            )
        }

        fun keyType(value: Int): KeyType =
            KeyType.entries.firstOrNull { it.ffiValue == value } ?: throw IllegalArgumentException("Unknown key type $value")

        fun keyPurpose(value: Int): KeyPurpose =
            KeyPurpose.entries.firstOrNull { it.ffiValue == value } ?: throw IllegalArgumentException("Unknown key purpose $value")

        fun securityLevel(value: Int): SecurityLevel = SecurityLevel.entries.firstOrNull { it.ffiValue == value }
            ?: throw IllegalArgumentException("Unknown security level $value")
    }
}
