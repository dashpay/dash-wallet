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

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seam over the Kotlin SDK's native document search (`sdk.documents.search` against the DashPay
 * contract's `contactRequest` type), so the mapping in [SdkContactRequestQueries] runs in host
 * unit tests with fake JSON: the native calls need `libdash_sdk`.
 */
interface SdkContactRequestSource {
    /**
     * Search `contactRequest` documents on the DashPay contract. [whereJson] and [orderByJson]
     * are rs-sdk-ffi where/order clause arrays; limit 0 is the server default. Returns the
     * search payload JSON, or null if the SDK returned no payload.
     */
    suspend fun searchContactRequests(whereJson: String, orderByJson: String?, limit: Int): String?
}

/** Production [SdkContactRequestSource] over [DashSdkDashPayDocumentSearch]. */
internal class DashSdkContactRequestSource(
    private val documents: DashSdkDashPayDocumentSearch
) : SdkContactRequestSource {
    override suspend fun searchContactRequests(whereJson: String, orderByJson: String?, limit: Int): String? =
        documents.search(SdkContactRequestMapping.DOCUMENT_TYPE, whereJson, orderByJson, limit)
}

/**
 * A DashPay contact request, as the wallet reads it through the Kotlin SDK.
 *
 * [ownerId] sent it to [toUserId]. [encryptedPublicKey] is the sender's friendship key, sealed
 * for the recipient, and is passed through as it is. [createdAt] is milliseconds.
 *
 * This is what the wallet stores of a request ([toDashPayContactRequest]). It is not a Platform
 * document: there is no document id, revision or data contract here, and none is made up.
 */
class PlatformContactRequest(
    val ownerId: Identifier,
    val toUserId: Identifier,
    val accountReference: Int,
    val encryptedPublicKey: ByteArray,
    val senderKeyIndex: Int,
    val recipientKeyIndex: Int,
    val createdAt: Long,
    val encryptedAccountLabel: ByteArray? = null,
    val autoAcceptProof: ByteArray? = null
) {
    /** The row the wallet stores for this request. */
    fun toDashPayContactRequest(): DashPayContactRequest = DashPayContactRequest(
        userId = ownerId.toString(),
        toUserId = toUserId.toString(),
        accountReference = accountReference,
        encryptedPublicKey = encryptedPublicKey,
        senderKeyIndex = senderKeyIndex,
        recipientKeyIndex = recipientKeyIndex,
        timestamp = createdAt,
        encryptedAccountLabel = encryptedAccountLabel,
        autoAcceptProof = autoAcceptProof
    )

    override fun equals(other: Any?): Boolean =
        other is PlatformContactRequest &&
            ownerId == other.ownerId &&
            toUserId == other.toUserId &&
            accountReference == other.accountReference &&
            encryptedPublicKey.contentEquals(other.encryptedPublicKey) &&
            senderKeyIndex == other.senderKeyIndex &&
            recipientKeyIndex == other.recipientKeyIndex &&
            createdAt == other.createdAt &&
            encryptedAccountLabel.contentEquals(other.encryptedAccountLabel) &&
            autoAcceptProof.contentEquals(other.autoAcceptProof)

    override fun hashCode(): Int {
        var result = ownerId.hashCode()
        result = 31 * result + toUserId.hashCode()
        result = 31 * result + accountReference
        result = 31 * result + encryptedPublicKey.contentHashCode()
        result = 31 * result + senderKeyIndex
        result = 31 * result + recipientKeyIndex
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + encryptedAccountLabel.contentHashCode()
        result = 31 * result + autoAcceptProof.contentHashCode()
        return result
    }

    override fun toString(): String =
        "PlatformContactRequest(ownerId=$ownerId, toUserId=$toUserId, accountReference=$accountReference)"
}

/**
 * Pure JSON → [PlatformContactRequest] mapping for the Kotlin SDK's contact-request document
 * queries.
 *
 * The FFI (`rs-sdk-ffi/src/document/queries/search.rs`) serializes each document via dpp
 * `to_object()`: system fields at the root (`$ownerId` as base58, `$createdAt` as millis) plus
 * the request's properties (`toUserId` as base58; `accountReference`, `senderKeyIndex` and
 * `recipientKeyIndex` as numbers; `encryptedPublicKey`, `encryptedAccountLabel` and
 * `autoAcceptProof` as base64 strings). The payload is either a bare JSON array of those objects
 * or an object wrapping it as `{"documents":[…],"total_count":N}`: both shapes are accepted.
 *
 * Everything here is pure JVM (Gson and the identifier type): no native calls, no Android, so it
 * is covered by host unit tests.
 */
object SdkContactRequestMapping {

    const val DOCUMENT_TYPE = "contactRequest"

    /** The largest value of the document's three unsigned 32-bit numbers. */
    private const val MAX_UNSIGNED_INT = 0xFFFF_FFFFL

    /**
     * rs-sdk-ffi where clause `$ownerId == ownerId && toUserId == toUserId`, the contract's
     * `ownerIdUserId` index. Identifiers are base58, so they need no JSON escaping.
     */
    fun whereSentTo(ownerId: Identifier, toUserId: Identifier): String =
        """[{"field":"${'$'}ownerId","operator":"=","value":"$ownerId"},""" +
            """{"field":"toUserId","operator":"=","value":"$toUserId"}]"""

    /**
     * Maps a document-search payload to contact requests.
     *
     * Returns null when any part of the payload cannot be read: it is not a JSON array (bare or
     * wrapped in `{"documents": …}`), an entry is not an object, a field the contract requires
     * (`$ownerId`, `toUserId`, `accountReference`, `encryptedPublicKey`, `senderKeyIndex`,
     * `recipientKeyIndex`, `$createdAt`) is missing or not of its type, or an optional field
     * that is set is not base64. Nothing unreadable is skipped: the entry may be the request
     * the caller asked about, and a request stored with a made-up key index or account
     * reference would send the contact's payments to the wrong place.
     *
     * An optional field that is missing, or JSON null, is unset.
     */
    fun contactRequestsFromJson(json: String): List<PlatformContactRequest>? {
        val array = documentsArray(parseOrNull(json)) ?: return null
        val requests = ArrayList<PlatformContactRequest>(array.size())
        for (element in array) {
            val obj = (element as? JsonObject) ?: return null
            requests.add(contactRequest(obj) ?: return null)
        }
        return requests
    }

    private fun contactRequest(obj: JsonObject): PlatformContactRequest? {
        // Properties may sit at the root (dpp to_object) or under "data"
        // (other FFI surfaces) — read both.
        val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject

        /** The field when it is set: null when it is missing or JSON null. */
        fun set(key: String): JsonElement? = (obj.get(key) ?: data?.get(key))?.takeUnless { it.isJsonNull }

        fun text(key: String): String? = (set(key) as? JsonPrimitive)?.takeIf { it.isString }?.asString

        /** A whole number in the range of an unsigned 32-bit value, as the row's `Int` holds it. */
        fun unsignedInt(key: String): Int? {
            val number = (set(key) as? JsonPrimitive)?.takeIf { it.isNumber } ?: return null
            val value = wholeNumberOrNull(number) ?: return null
            return value.takeIf { it in 0..MAX_UNSIGNED_INT }?.toInt()
        }

        /** Null when the field is unset, [Unreadable] when it is set and not base64. */
        fun optionalBytes(key: String): Any? {
            set(key) ?: return null
            return text(key)?.let { bytesOrNull(it) } ?: Unreadable
        }

        val ownerId = text("\$ownerId")?.let { identifierOrNull(it) } ?: return null
        val toUserId = text("toUserId")?.let { identifierOrNull(it) } ?: return null
        val accountReference = unsignedInt("accountReference") ?: return null
        val encryptedPublicKey = text("encryptedPublicKey")?.let { bytesOrNull(it) } ?: return null
        val senderKeyIndex = unsignedInt("senderKeyIndex") ?: return null
        val recipientKeyIndex = unsignedInt("recipientKeyIndex") ?: return null
        val createdAt = (set("\$createdAt") as? JsonPrimitive)?.takeIf { it.isNumber }
            ?.let { wholeNumberOrNull(it) } ?: return null
        val encryptedAccountLabel = optionalBytes("encryptedAccountLabel")
        val autoAcceptProof = optionalBytes("autoAcceptProof")
        if (encryptedAccountLabel === Unreadable || autoAcceptProof === Unreadable) return null
        return PlatformContactRequest(
            ownerId = ownerId,
            toUserId = toUserId,
            accountReference = accountReference,
            encryptedPublicKey = encryptedPublicKey,
            senderKeyIndex = senderKeyIndex,
            recipientKeyIndex = recipientKeyIndex,
            createdAt = createdAt,
            encryptedAccountLabel = encryptedAccountLabel as ByteArray?,
            autoAcceptProof = autoAcceptProof as ByteArray?
        )
    }

    /** Marks an optional field that is set and cannot be read as its type. */
    private object Unreadable

    /** The value of a JSON number with no fraction that fits a `Long`; null for any other. */
    private fun wholeNumberOrNull(number: JsonPrimitive): Long? =
        try {
            number.asBigDecimal.longValueExact()
        } catch (e: ArithmeticException) {
            null
        } catch (e: NumberFormatException) {
            null
        }

    /** Accept `[…]` or `{"documents":[…]}`; anything else is malformed. */
    private fun documentsArray(element: JsonElement?): JsonArray? = when {
        element == null -> null
        element.isJsonArray -> element.asJsonArray
        element.isJsonObject ->
            element.asJsonObject.get("documents")?.takeIf { it.isJsonArray }?.asJsonArray
        else -> null
    }

    private fun identifierOrNull(base58: String): Identifier? =
        try {
            Identifier.from(base58)
        } catch (e: Exception) {
            null
        }

    /** The bytes of a base64 string, with or without padding; null when it is not base64. */
    private fun bytesOrNull(base64: String): ByteArray? =
        try {
            Base64.getDecoder().decode(base64)
        } catch (e: IllegalArgumentException) {
            null
        }

    private fun parseOrNull(json: String): JsonElement? =
        try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            null
        }
}

/**
 * The wallet's DashPay contact-request reads, through the Dash Platform Kotlin SDK only.
 *
 * ## Contract
 *
 * - A method returns **null when the answer is unknown**: an id is malformed, the SDK could not
 *   start, the query failed or timed out ([timeoutMs] per round trip), the call completed with
 *   no payload, the payload could not be read, or it holds a request other than the ones asked
 *   about. Unknown is not "no request". There is no second client to ask.
 * - A definite "no request" is `Optional.empty()`. The SDK reports it as a payload with no
 *   documents, never as no payload.
 * - These reads consult no feature flag.
 *
 * Call site: the read-back after a contact request was sent
 * ([de.schildbach.wallet.service.platform.PlatformDocumentBroadcastService.sendContactRequest]).
 * The contact sync still reads contact requests through the legacy client.
 */
@Singleton
class SdkContactRequestQueries internal constructor(
    private val source: SdkContactRequestSource,
    private val timeoutMs: Long = SDK_CONTACT_REQUEST_READ_TIMEOUT_MS
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkContactRequestSource(
            DashSdkDashPayDocumentSearch(
                sdkService,
                { systemContractIds.contractId(SystemContractIds.DASHPAY) }
            )
        )
    )

    /**
     * The contact request identity [ownUserId] sent to identity [toUserId]: the newest one when
     * Platform holds several (one per account reference).
     *
     * @return the request, `Optional.empty()` when the node that answered holds none, or
     *   **null** when the answer is unknown.
     */
    suspend fun sentContactRequestOrNull(ownUserId: String, toUserId: String): Optional<PlatformContactRequest>? {
        return try {
            val ownerId = Identifier.from(ownUserId)
            val recipientId = Identifier.from(toUserId)
            // Bounded per round trip. A timeout is an unknown answer like any other failure.
            val payload = boundedSdkPlatformQuery("contactRequests.sentTo", timeoutMs) {
                source.searchContactRequests(
                    whereJson = SdkContactRequestMapping.whereSentTo(ownerId, recipientId),
                    orderByJson = null,
                    limit = 0
                )
            } ?: return null
            // No request is a payload with no documents. No payload at all is no answer.
            val json = payload.orElse(null)
            if (json == null) {
                log.warn("SDK contact request read returned no payload; the request is unknown")
                return null
            }
            val requests = SdkContactRequestMapping.contactRequestsFromJson(json)
            if (requests == null) {
                log.warn("SDK contact request read returned a malformed payload")
                return null
            }
            // The query names the sender and the recipient. An answer with any other request
            // broke that condition and says nothing about the one asked for.
            if (requests.any { it.ownerId != ownerId || it.toUserId != recipientId }) {
                log.warn("SDK contact request read returned a request between other identities")
                return null
            }
            Optional.ofNullable(requests.maxByOrNull { it.createdAt })
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK contact request read failed", t)
            null
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkContactRequestQueries::class.java)
    }
}
