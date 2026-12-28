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
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seam over the Kotlin SDK's native document search (`sdk.documents.search`
 * against the DashPay contract's `profile` type), so the
 * mapping/orchestration in [SdkProfileQueries] is host-JVM unit-testable
 * with fake JSON — the native calls need `libdash_sdk`.
 */
interface SdkProfileSource {
    /**
     * Search `profile` documents on the DashPay contract. [whereJson] /
     * [orderByJson] are rs-sdk-ffi where/order clause arrays
     * (`[{field, operator, value}]` / `[{field, ascending}]`); limit 0 =
     * server default. Returns the search payload JSON, or null if the SDK
     * returned no payload.
     */
    suspend fun searchProfiles(whereJson: String, orderByJson: String?, limit: Int): String?
}

/**
 * Production [SdkProfileSource]: boots the SDK on demand, fetches (and
 * caches, per SDK handle) the DashPay [org.dashfoundation.dashsdk.queries.DataContractRef],
 * and queries `sdk.documents`.
 */
internal class DashSdkProfileSource(
    private val service: DashSdkService,
    private val dashPayContractId: () -> Identifier?
) : SdkProfileSource {

    private var cachedContract: org.dashfoundation.dashsdk.queries.DataContractRef? = null
    private var cachedForSdk: org.dashfoundation.dashsdk.Sdk? = null

    private suspend fun sdk(): org.dashfoundation.dashsdk.Sdk {
        service.ensureStarted()
        return checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
    }

    private suspend fun contract(sdk: org.dashfoundation.dashsdk.Sdk): org.dashfoundation.dashsdk.queries.DataContractRef {
        synchronized(this) {
            cachedContract?.takeIf { cachedForSdk === sdk }?.let { return it }
        }
        val id = checkNotNull(dashPayContractId()) { "DashPay contract id unavailable" }
        val fetched = sdk.contracts.fetch(id.toString())
        synchronized(this) {
            // A racing fetch may have won; keep the first and close ours.
            val existing = cachedContract?.takeIf { cachedForSdk === sdk }
            if (existing != null) {
                fetched.close()
                return existing
            }
            cachedContract = fetched
            cachedForSdk = sdk
            return fetched
        }
    }

    override suspend fun searchProfiles(whereJson: String, orderByJson: String?, limit: Int): String? {
        val sdk = sdk()
        return sdk.documents.search(
            contract = contract(sdk),
            documentType = SdkProfileMapping.DOCUMENT_TYPE,
            whereJson = whereJson,
            orderByJson = orderByJson,
            limit = limit
        )
    }
}

/**
 * A DashPay profile, as the wallet reads it through the Kotlin SDK.
 *
 * [ownerId] is the identity the profile belongs to. The texts are empty when the profile does
 * not set them, the two avatar digests null. [createdAt] and [updatedAt] are milliseconds, 0
 * when the document carries none.
 *
 * This is what the wallet stores of a profile ([toDashPayProfile]). It is not a Platform
 * document: there is no document id, revision or data contract here, and none is made up.
 */
class PlatformProfile(
    val ownerId: Identifier,
    val displayName: String = "",
    val publicMessage: String = "",
    val avatarUrl: String = "",
    val avatarHash: ByteArray? = null,
    val avatarFingerprint: ByteArray? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
) {
    /** The row the wallet stores for this profile under [username]. */
    fun toDashPayProfile(username: String): DashPayProfile = DashPayProfile(
        ownerId.toString(),
        username,
        displayName,
        publicMessage,
        avatarUrl,
        avatarHash,
        avatarFingerprint,
        createdAt,
        updatedAt
    )

    override fun equals(other: Any?): Boolean =
        other is PlatformProfile &&
            ownerId == other.ownerId &&
            displayName == other.displayName &&
            publicMessage == other.publicMessage &&
            avatarUrl == other.avatarUrl &&
            avatarHash.contentEquals(other.avatarHash) &&
            avatarFingerprint.contentEquals(other.avatarFingerprint) &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt

    override fun hashCode(): Int {
        var result = ownerId.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + publicMessage.hashCode()
        result = 31 * result + avatarUrl.hashCode()
        result = 31 * result + avatarHash.contentHashCode()
        result = 31 * result + avatarFingerprint.contentHashCode()
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }

    override fun toString(): String = "PlatformProfile(ownerId=$ownerId, displayName=$displayName)"
}

/**
 * Pure JSON → [PlatformProfile] mapping for the Kotlin SDK's profile document queries.
 *
 * The FFI (`rs-sdk-ffi/src/document/queries/search.rs`) serializes each document via dpp
 * `to_object()`: system fields at the root (`$ownerId` as base58, `$createdAt`/`$updatedAt` as
 * millis) plus the profile properties (`displayName`, `publicMessage`, `avatarUrl` as strings;
 * `avatarHash`, `avatarFingerprint` as base64 strings). The payload is either a bare JSON array
 * of those objects or an object wrapping it as `{"documents":[…],"total_count":N}`: both shapes
 * are accepted.
 *
 * Everything here is pure JVM (Gson and the identifier type): no native calls, no Android, so it
 * is covered by host unit tests.
 */
object SdkProfileMapping {

    const val DOCUMENT_TYPE = "profile"

    /**
     * rs-sdk-ffi where clause `$ownerId in [ids]`. Identifiers are base58, so they need no JSON
     * escaping.
     */
    fun whereOwnerIdIn(ownerIds: List<Identifier>): String {
        val values = ownerIds.joinToString(",") { "\"$it\"" }
        return """[{"field":"${'$'}ownerId","operator":"in","value":[$values]}]"""
    }

    /** rs-sdk-ffi where clause `$ownerId == id`. */
    fun whereOwnerIdEquals(ownerId: Identifier): String =
        """[{"field":"${'$'}ownerId","operator":"=","value":"$ownerId"}]"""

    /** Drive requires ordering on the `in` field. */
    const val ORDER_BY_OWNER_ID = """[{"field":"${'$'}ownerId","ascending":true}]"""

    /**
     * Maps a document-search payload to profiles.
     *
     * Returns null when any part of the payload cannot be read: it is not a JSON array (bare or
     * wrapped in `{"documents": …}`), an entry is not an object or has no valid `$ownerId`, or a
     * field that is present is not of its type (a text or a digest that is not a string, a
     * digest that is not base64, a time that is not a number). Nothing unreadable is skipped or
     * read as absent. An entry with no readable owner may be the profile of an identity the
     * caller asked about, and an unreadable field is not an unset one: taken for absent,
     * either would let a blank or poorer profile replace the one the identity has.
     *
     * A field that is missing, or JSON null, is unset.
     */
    fun profilesFromJson(json: String): List<PlatformProfile>? {
        val array = documentsArray(parseOrNull(json)) ?: return null
        val profiles = ArrayList<PlatformProfile>(array.size())
        for (element in array) {
            val obj = (element as? JsonObject) ?: return null
            val ownerId = obj.stringOrNull("\$ownerId")?.let { identifierOrNull(it) } ?: return null
            profiles.add(profile(obj, ownerId) ?: return null)
        }
        return profiles
    }

    private fun profile(obj: JsonObject, ownerId: Identifier): PlatformProfile? {
        // Properties may sit at the root (dpp to_object) or under "data"
        // (other FFI surfaces) — read both.
        val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject

        /** The field when it is set: null when it is missing or JSON null. */
        fun set(key: String): JsonElement? = (obj.get(key) ?: data?.get(key))?.takeUnless { it.isJsonNull }

        // Each reader answers Unreadable for a field that is set and not of its type.
        fun text(key: String): Any? {
            val value = set(key) ?: return null
            return (value as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: Unreadable
        }
        fun bytes(key: String): Any? {
            val encoded = text(key) ?: return null
            return (encoded as? String)?.let { bytesOrNull(it) } ?: Unreadable
        }
        fun millis(key: String): Any? {
            val value = obj.get(key)?.takeUnless { it.isJsonNull } ?: return null
            return (value as? JsonPrimitive)?.takeIf { it.isNumber }?.asLong ?: Unreadable
        }

        val fields = listOf(
            text("displayName"), text("publicMessage"), text("avatarUrl"),
            bytes("avatarHash"), bytes("avatarFingerprint"),
            millis("\$createdAt"), millis("\$updatedAt")
        )
        if (fields.any { it === Unreadable }) return null
        return PlatformProfile(
            ownerId = ownerId,
            displayName = fields[0] as String? ?: "",
            publicMessage = fields[1] as String? ?: "",
            avatarUrl = fields[2] as String? ?: "",
            avatarHash = fields[3] as ByteArray?,
            avatarFingerprint = fields[4] as ByteArray?,
            createdAt = fields[5] as Long? ?: 0L,
            updatedAt = fields[6] as Long? ?: 0L
        )
    }

    /** Marks a field that is set and cannot be read as its type. */
    private object Unreadable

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

    /** The bytes of a base64 digest, with or without padding; null when it is not base64. */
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

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
}

/**
 * The wallet's DashPay profile reads, through the Dash Platform Kotlin SDK only.
 *
 * ## Contract
 *
 * - Every method returns **null when the answer is unknown**: the SDK could not start, the query
 *   failed or timed out ([timeoutMs] per round trip), the call completed with no payload, the
 *   payload could not be read, or it holds a profile of an identity that was not asked about.
 *   Unknown is not "no profile". There is no second client to
 *   ask, so the caller keeps what it has stored and reads again later.
 * - A definite "no profile" is `Optional.empty()` for one identity, and simply no entry for
 *   that identity in a batch. The SDK reports it as a payload with no documents, never as no
 *   payload.
 * - These reads consult no feature flag.
 *
 * Call sites:
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.updateDashPayProfile] (one identity),
 * - [de.schildbach.wallet.service.platform.IdentityRepositoryImpl.searchUsernames] and
 *   [de.schildbach.wallet.service.platform.PlatformSynchronizationService.updateContactProfiles]
 *   (batches),
 * - the own profile on identity recovery
 *   ([de.schildbach.wallet.service.platform.IdentityRepositoryImpl]).
 *
 * Queries: `dashpay.profile` documents, `where($ownerId == id)` for one identity, and
 * `whereIn($ownerId, ids)` + `orderBy($ownerId)` in chunks of 100 (Drive's in-clause cap) for a
 * batch.
 */
@Singleton
class SdkProfileQueries internal constructor(
    private val source: SdkProfileSource,
    private val timeoutMs: Long = SDK_PROFILE_READ_TIMEOUT_MS
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkProfileSource(
            sdkService,
            { systemContractIds.contractId(SystemContractIds.DASHPAY) }
        )
    )

    /**
     * The profile of identity [userId].
     *
     * @return the profile, `Optional.empty()` when Platform holds none for the identity, or
     *   **null** when the answer is unknown.
     */
    suspend fun profileOfIdentityOrNull(userId: String): Optional<PlatformProfile>? {
        return try {
            val ownerId = Identifier.from(userId)
            // Bounded per round trip. A timeout is an unknown answer like any other failure.
            val payload = boundedSdkPlatformQuery("profiles.get", timeoutMs) {
                source.searchProfiles(
                    whereJson = SdkProfileMapping.whereOwnerIdEquals(ownerId),
                    orderByJson = null,
                    limit = 1
                )
            } ?: return null
            // No profile is a payload with no documents. No payload at all is no answer.
            val json = payload.orElse(null)
            if (json == null) {
                log.warn("SDK profile read returned no payload; the profile is unknown")
                return null
            }
            val profiles = SdkProfileMapping.profilesFromJson(json)
            if (profiles == null) {
                log.warn("SDK profile read returned a malformed payload")
                return null
            }
            // The query names one owner. An answer with a profile of anyone else broke that
            // condition and says nothing about this identity: unknown, not "no profile".
            if (profiles.any { it.ownerId != ownerId }) {
                log.warn("SDK profile read returned a profile of another identity")
                return null
            }
            Optional.ofNullable(profiles.firstOrNull())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK profile read failed", t)
            null
        }
    }

    /**
     * The profiles of the identities [userIds]. An identity with no profile has no entry.
     *
     * @return the (possibly empty) list, or **null** when the answer is unknown for any part of
     *   the batch: a partial list would read as "no profile" for the identities it lacks.
     */
    suspend fun profilesOfIdentitiesOrNull(userIds: List<Identifier>): List<PlatformProfile>? {
        if (userIds.isEmpty()) return emptyList()
        return try {
            val asked = userIds.toSet()
            val profiles = ArrayList<PlatformProfile>(userIds.size)
            for (chunk in userIds.chunked(GET_LIST_CHUNK_SIZE)) {
                // Bounded PER CHUNK, not per batch, so a healthy multi-chunk
                // list is never truncated by the budget.
                val payload = boundedSdkPlatformQuery("profiles.getList[${chunk.size}]", timeoutMs) {
                    source.searchProfiles(
                        whereJson = SdkProfileMapping.whereOwnerIdIn(chunk),
                        orderByJson = SdkProfileMapping.ORDER_BY_OWNER_ID,
                        limit = chunk.size
                    )
                } ?: return null // timed out: unknown for the whole batch
                // No profiles is a payload with no documents. No payload is no answer, and the
                // batch is unknown with it.
                val json = payload.orElse(null)
                if (json == null) {
                    log.warn("SDK profile list read returned no payload; the profiles are unknown")
                    return null
                }
                val mapped = SdkProfileMapping.profilesFromJson(json)
                if (mapped == null) {
                    log.warn("SDK profile list read returned a malformed payload")
                    return null
                }
                // The query names its owners. An answer with a profile of anyone else broke
                // that condition and says nothing about the ones asked: unknown as a whole.
                if (mapped.any { it.ownerId !in asked }) {
                    log.warn("SDK profile list read returned a profile of an identity not asked about")
                    return null
                }
                profiles.addAll(mapped)
            }
            profiles
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK profile list read failed", t)
            null
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkProfileQueries::class.java)

        private const val GET_LIST_CHUNK_SIZE = 100
    }
}
