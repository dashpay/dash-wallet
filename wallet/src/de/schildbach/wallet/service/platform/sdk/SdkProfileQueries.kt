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
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import de.schildbach.wallet.service.platform.SystemContractIds
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import org.dashj.platform.dpp.contract.DataContract
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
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
 * Pure JSON → dashj-model mapping for SDK profile document queries — the
 * Phase 3d translation layer (`docs/kotlin-sdk-migration-plan.md`).
 *
 * The FFI (`rs-sdk-ffi/src/document/queries/search.rs`) serializes each
 * document via dpp `to_object()`: system fields at the root (`$id`,
 * `$ownerId` as base58, `$revision`, `$createdAt`/`$updatedAt` as millis)
 * plus the profile properties (`displayName`, `publicMessage`, `avatarUrl`
 * as strings; `avatarHash`, `avatarFingerprint` as base64 strings). The
 * payload is either a bare JSON array of those objects or an object wrapping
 * it as `{"documents":[…],"total_count":N}` — both shapes are accepted.
 *
 * Synthesized [Document]s carry exactly what the routed callers consume:
 * `ownerId` (map keying), `createdAt`/`updatedAt`, and the data fields read
 * by `DashPayProfile.fromDocument` (whose byte-array getter accepts base64
 * strings via `HashUtils.byteArrayfromBase64orByteArray`, so avatar hashes
 * pass through untouched).
 *
 * Everything here is pure JVM (dashj-platform model classes + Gson): no
 * native calls, no Android, so it is covered by host unit tests.
 */
object SdkProfileMapping {

    const val DOCUMENT_TYPE = "profile"

    /**
     * A minimal, locally-built DashPay [DataContract] — just enough for the
     * non-null `Document.dataContract` field. Never sent anywhere and never
     * read by the routed callers; avoids a dashj network fetch of the real
     * contract on the SDK path.
     */
    fun minimalDashPayContract(contractId: Identifier): DataContract = DataContract(
        hashMapOf<String, Any?>(
            "\$id" to contractId.toString(),
            "ownerId" to ByteArray(32),
            "protocolVersion" to 1,
            "version" to 1,
            "documents" to hashMapOf<String, Any?>(DOCUMENT_TYPE to hashMapOf<String, Any?>())
        )
    )

    /**
     * rs-sdk-ffi where clause `$ownerId in [ids]` — mirrors dashj
     * `Profiles.getListHelper`'s `whereIn("$ownerId", ids)`. Identifiers are
     * base58, so they need no JSON escaping.
     */
    fun whereOwnerIdIn(ownerIds: List<Identifier>): String {
        val values = ownerIds.joinToString(",") { "\"$it\"" }
        return """[{"field":"${'$'}ownerId","operator":"in","value":[$values]}]"""
    }

    /**
     * rs-sdk-ffi where clause `$ownerId == id` — mirrors dashj
     * `Profiles.get(userId)`.
     */
    fun whereOwnerIdEquals(ownerId: Identifier): String =
        """[{"field":"${'$'}ownerId","operator":"=","value":"$ownerId"}]"""

    /** Drive requires ordering on the `in` field; dashj orders the same way. */
    const val ORDER_BY_OWNER_ID = """[{"field":"${'$'}ownerId","ascending":true}]"""

    /**
     * Map a document-search payload to synthetic profile [Document]s.
     * Returns null if the payload is not a JSON array (bare or wrapped in
     * `{"documents": …}`) — caller falls back to dashj. Entries missing the
     * required `$ownerId` are skipped defensively.
     */
    fun profileDocumentsFromJson(json: String, contract: DataContract): List<Document>? {
        val array = documentsArray(parseOrNull(json)) ?: return null
        return array.mapNotNull { element ->
            val obj = (element as? JsonObject) ?: return@mapNotNull null
            val ownerId = obj.stringOrNull("\$ownerId") ?: return@mapNotNull null
            // Malformed owner ids invalidate the whole payload keying, but a
            // single bad entry shouldn't break the rest — skip it.
            try {
                Identifier.from(ownerId)
            } catch (e: Exception) {
                return@mapNotNull null
            }
            profileDocument(obj, ownerId, contract)
        }
    }

    private fun profileDocument(obj: JsonObject, ownerId: String, contract: DataContract): Document {
        // Properties may sit at the root (dpp to_object) or under "data"
        // (other FFI surfaces) — read both.
        val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        fun property(key: String): JsonElement? = obj.get(key) ?: data?.get(key)

        val map = hashMapOf<String, Any?>(
            "\$id" to (obj.stringOrNull("\$id")?.let { idOrNull(it) } ?: SYNTHETIC_DOCUMENT_ID),
            "\$type" to DOCUMENT_TYPE,
            "\$dataContractId" to contract.id.toString(),
            "\$ownerId" to ownerId,
            "\$revision" to (obj.longOrNull("\$revision") ?: 1L)
        )
        obj.longOrNull("\$createdAt")?.let { map["\$createdAt"] = it }
        obj.longOrNull("\$updatedAt")?.let { map["\$updatedAt"] = it }

        // String fields; DashPayProfile.fromDocument reads them as String.
        for (key in listOf("displayName", "publicMessage", "avatarUrl")) {
            (property(key) as? JsonPrimitive)?.takeIf { it.isString }?.let { map[key] = it.asString }
        }
        // Byte-array fields; left as base64 strings —
        // HashUtils.byteArrayfromBase64orByteArray decodes them.
        for (key in listOf("avatarHash", "avatarFingerprint")) {
            (property(key) as? JsonPrimitive)?.takeIf { it.isString }?.let { map[key] = it.asString }
        }

        return Document(map, contract)
    }

    /** The DashPay profile's `shieldedAddress` property (MO-1243). */
    const val SHIELDED_ADDRESS = "shieldedAddress"

    /**
     * The profile of [ownerId] in a document-search payload, for the shielded address
     * publish (MO-1243): null when the payload holds no document (Platform has no profile),
     * the profile otherwise. Fails closed — throws — on a payload that is not a document
     * array, on documents of another owner only, and on a `shieldedAddress` that does not
     * decode: none of those says "no profile" or "no address".
     *
     * `shieldedAddress` is a byte array; the search JSON carries bytes as base64 strings
     * (platform-value's human-readable form), and a JSON number array is accepted too.
     */
    fun ownProfileFromJson(json: String, ownerId: Identifier, contract: DataContract): OwnProfileRead? {
        val array = documentsArray(parseOrNull(json))
            ?: throw IllegalStateException("malformed profile payload")
        if (array.size() == 0) return null
        val obj = array.mapNotNull { it as? JsonObject }
            .firstOrNull { it.stringOrNull("\$ownerId") == ownerId.toString() }
            ?: throw IllegalStateException("profile payload holds no document of the owner")
        val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val shieldedAddress = when (val element = obj.get(SHIELDED_ADDRESS) ?: data?.get(SHIELDED_ADDRESS)) {
            null, is JsonNull -> null
            else -> bytesOf(element) ?: throw IllegalStateException("malformed shieldedAddress in the profile")
        }
        return OwnProfileRead(profileDocument(obj, ownerId.toString(), contract), shieldedAddress)
    }

    private fun bytesOf(element: JsonElement): ByteArray? = when {
        element is JsonPrimitive && element.isString -> try {
            java.util.Base64.getDecoder().decode(element.asString)
        } catch (e: IllegalArgumentException) {
            null
        }
        element is JsonArray -> try {
            val bytes = ByteArray(element.size())
            element.forEachIndexed { i, value ->
                val n = value.asInt
                if (n !in 0..255) return null
                bytes[i] = n.toByte()
            }
            bytes
        } catch (e: RuntimeException) {
            null
        }
        else -> null
    }

    /**
     * The merged profile a confirmed SDK profile write returns (the JNI `profile_to_json` of
     * rs-platform-wallet `record_own_profile_write`): `displayName`, `publicMessage`,
     * `avatarUrl` as strings, `avatarHash` (32 bytes) and `avatarFingerprint` (8 bytes) as lower
     * hex, each present only when the profile has it. Null when [json] is not such an object or
     * any of those fields is malformed: unknown is never "cleared". It carries no timestamps.
     */
    fun writtenProfileFromJson(json: String?): WrittenProfile? {
        val obj = json?.let { parseOrNull(it) }?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        fun text(key: String): Result<String?> = when {
            obj.get(key) == null || obj.get(key).isJsonNull -> Result.success(null)
            else -> obj.stringOrNull(key)?.let { Result.success(it) }
                ?: Result.failure(IllegalStateException(key))
        }
        fun hex(key: String, size: Int): Result<ByteArray?> = text(key).mapCatching { value ->
            value?.let {
                check(it.length == size * 2) { key }
                ByteArray(size) { i -> it.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }
        }
        return try {
            WrittenProfile(
                displayName = text("displayName").getOrThrow(),
                publicMessage = text("publicMessage").getOrThrow(),
                avatarUrl = text("avatarUrl").getOrThrow(),
                avatarHash = hex("avatarHash", 32).getOrThrow(),
                avatarFingerprint = hex("avatarFingerprint", 8).getOrThrow()
            )
        } catch (e: RuntimeException) {
            null
        }
    }

    /** Accept `[…]` or `{"documents":[…]}`; anything else is malformed. */
    private fun documentsArray(element: JsonElement?): JsonArray? = when {
        element == null -> null
        element.isJsonArray -> element.asJsonArray
        element.isJsonObject ->
            element.asJsonObject.get("documents")?.takeIf { it.isJsonArray }?.asJsonArray
        else -> null
    }

    private fun idOrNull(base58: String): ByteArray? =
        try {
            Identifier.from(base58).toBuffer()
        } catch (e: Exception) {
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

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    /**
     * The document id is never read by the routed profile callers; entries
     * without one share a fixed 32-byte placeholder id.
     */
    private val SYNTHETIC_DOCUMENT_ID: ByteArray get() = ByteArray(32)
}

/** The text and avatar fields of a profile an SDK write returned ([SdkProfileMapping.writtenProfileFromJson]). */
class WrittenProfile(
    val displayName: String?,
    val publicMessage: String?,
    val avatarUrl: String?,
    val avatarHash: ByteArray?,
    val avatarFingerprint: ByteArray?
)

/**
 * The identity's own profile as read from Platform (MO-1243): [document] in the form
 * `DashPayProfile.fromDocument` reads (displayName, publicMessage, avatarUrl, the avatar
 * hashes, `$createdAt` / `$updatedAt`), and the published [shieldedAddress] (raw bytes, null
 * when none is published). Address data: never log it.
 */
class OwnProfileRead(val document: Document, val shieldedAddress: ByteArray?) {
    val displayName: String? get() = textField("displayName")
    val publicMessage: String? get() = textField("publicMessage")
    val avatarUrl: String? get() = textField("avatarUrl")

    private fun textField(key: String): String? = (document.data[key] as? String)?.takeIf { it.isNotEmpty() }

    override fun toString(): String = "OwnProfileRead(hasShieldedAddress=${shieldedAddress != null})"
}

/**
 * Phase 3d facade: routes the wallet's DashPay profile reads to the Dash
 * Platform Kotlin SDK behind the SAME runtime flag as the Phase 3c DPNS
 * reads, [DashPayConfig.USE_KOTLIN_SDK_DPNS_READS] (default OFF).
 *
 * ## Contract (identical to [SdkUsernameQueries])
 *
 * - Every public method returns **null when the SDK path must not be used**
 *   — flag off, SDK bootstrap failure, native query failure, or malformed
 *   payload — and the call site runs its existing dashj-platform code
 *   unchanged.
 * - Flag off (the default) leaves the dashj path byte-for-byte intact.
 * - The flag is re-read per lookup; toggles take effect on the next call.
 *
 * Routed call sites (the wallet's production profile reads):
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.updateDashPayProfile]
 *   (single, `platform.profiles.get`),
 * - [de.schildbach.wallet.service.platform.IdentityRepositoryImpl.searchUsernames]
 *   (batch, `platform.profiles.getList`),
 * - [de.schildbach.wallet.service.platform.PlatformSynchronizationService.updateContactProfiles]
 *   (batch, `platform.profiles.getList(ids, lastContactRequestTime)` — whose
 *   timestamp dashj's `getListHelper` ignores, verified against
 *   dashj-platform 4.0.0-RC2 bytecode, so the SDK query needs no `$updatedAt`
 *   clause for parity).
 *
 * Query parity with dashj `Profiles`: `dashpay.profile` documents,
 * `whereIn($ownerId, ids)` + `orderBy($ownerId)` batched in chunks of 100
 * (getList), `where($ownerId == id)` (get).
 */
@Singleton
class SdkProfileQueries internal constructor(
    private val source: SdkProfileSource,
    private val dashPayConfig: DashPayConfig,
    private val dashPayContractId: () -> Identifier?
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        dashPayConfig: DashPayConfig,
        systemContractIds: SystemContractIds
    ) : this(
        // The SDK contract fetch and the legacy-model mapping read the same
        // wallet-owned registry entry (no legacy Platform client).
        source = DashSdkProfileSource(
            sdkService,
            { systemContractIds.contractId(SystemContractIds.DASHPAY) }
        ),
        dashPayConfig = dashPayConfig,
        dashPayContractId = { systemContractIds.contractId(SystemContractIds.DASHPAY) }
    )

    /**
     * SDK-path replacement for `platform.profiles.get(userId)` in
     * `PlatformRepo.updateDashPayProfile`.
     *
     * @return `Optional.of(document)` when the profile exists,
     *   `Optional.empty()` when the SDK definitively reported no profile
     *   (dashj parity: `profiles.get` returns null then), or **null** when
     *   the caller must fall back to dashj.
     */
    suspend fun getProfileDocumentOrNull(userId: String): Optional<Document>? {
        if (!isEnabled()) return null
        return try {
            val contract = contractOrNull() ?: return null
            val ownerId = Identifier.from(userId)
            // Bounded per round trip: a DAPI node with an expired TLS cert
            // otherwise costs ~1.8 min before this class's existing dashj
            // fallback runs. A timeout takes that identical fallback path.
            val payload = boundedSdkPlatformQuery("profiles.get") {
                source.searchProfiles(
                    whereJson = SdkProfileMapping.whereOwnerIdEquals(ownerId),
                    orderByJson = null,
                    limit = 1
                )
            } ?: return null
            // The SDK's own null still means "definitively no profile".
            val json = payload.orElse(null) ?: return Optional.empty()
            val documents = SdkProfileMapping.profileDocumentsFromJson(json, contract)
            if (documents == null) {
                log.warn("SDK profile get returned malformed payload; falling back to dashj")
                return null
            }
            Optional.ofNullable(documents.firstOrNull())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK profile get failed; falling back to dashj for profiles.get", t)
            null
        }
    }

    /**
     * SDK-path replacement for `platform.profiles.getList(userIds[, time])`
     * in `IdentityRepository.searchUsernames` and
     * `PlatformSyncService.updateContactProfiles`.
     *
     * @return the (possibly empty) synthetic profile-document list, or
     *   **null** when the caller must fall back to dashj.
     */
    suspend fun getProfileDocumentsOrNull(userIds: List<Identifier>, bounded: Boolean = true): List<Document>? {
        if (!isEnabled()) return null
        if (userIds.isEmpty()) return emptyList()
        return try {
            val contract = contractOrNull() ?: return null
            val documents = ArrayList<Document>(userIds.size)
            // dashj Profiles.getList batches by 100 (Drive's in-clause cap).
            for (chunk in userIds.chunked(GET_LIST_CHUNK_SIZE)) {
                // Bounded PER CHUNK, not per batch, so a healthy multi-chunk
                // list is never truncated by the budget.
                val query: suspend () -> String? = {
                    source.searchProfiles(
                        whereJson = SdkProfileMapping.whereOwnerIdIn(chunk),
                        orderByJson = SdkProfileMapping.ORDER_BY_OWNER_ID,
                        limit = chunk.size
                    )
                }
                // [bounded] false: the caller bounds its own wait and tracks the native call's
                // whole lifetime (the Send to username screen's single-flight search).
                val payload = if (bounded) {
                    boundedSdkPlatformQuery("profiles.getList[${chunk.size}]", block = query)
                        ?: return null // timed out → dashj fallback for the whole batch
                } else {
                    Optional.ofNullable(query())
                }
                val json = payload.orElse(null) ?: continue // no payload = no documents for this chunk
                val mapped = SdkProfileMapping.profileDocumentsFromJson(json, contract)
                if (mapped == null) {
                    log.warn("SDK profile getList returned malformed payload; falling back to dashj")
                    return null
                }
                documents.addAll(mapped)
            }
            documents
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK profile getList failed; falling back to dashj for profiles.getList", t)
            null
        }
    }

    /**
     * The profile of [userId] as Platform has it now, read through the SDK alone, for the
     * shielded address publish (MO-1243). Unlike the reads above it has no dashj fallback and
     * no flag: it returns null only when Platform has no profile, and throws on every failure
     * (SDK down, timeout, malformed payload) — unknown is never "no profile".
     */
    suspend fun currentOwnProfile(userId: String): OwnProfileRead? = currentProfile(userId)

    /**
     * The profile of any identity [userId] as Platform has it now, read through the SDK alone
     * (no dashj fallback, no flag), for the contact pay choice (MO-1244): whether it publishes
     * a shielded address. Null only when Platform has no profile; throws on
     * every failure (SDK down, timeout, malformed payload), so a failed read is never "no
     * profile" or "no shielded address".
     */
    suspend fun currentProfile(userId: String): OwnProfileRead? {
        val id = checkNotNull(dashPayContractId()) { "DashPay contract id unavailable" }
        val contract = SdkProfileMapping.minimalDashPayContract(id)
        val ownerId = Identifier.from(userId)
        val payload = boundedSdkPlatformQuery("profiles.current") {
            source.searchProfiles(
                whereJson = SdkProfileMapping.whereOwnerIdEquals(ownerId),
                orderByJson = null,
                limit = 1
            )
        } ?: throw IllegalStateException("profile read timed out")
        val json = payload.orElse(null) ?: return null
        return SdkProfileMapping.ownProfileFromJson(json, ownerId, contract)
    }

    private suspend fun isEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_DPNS_READS; keeping dashj path", e)
        false
    }

    private fun contractOrNull(): DataContract? {
        val id = dashPayContractId()
        if (id == null) {
            log.warn("DashPay contract id unavailable; falling back to dashj")
            return null
        }
        return SdkProfileMapping.minimalDashPayContract(id)
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkProfileQueries::class.java)

        private const val GET_LIST_CHUNK_SIZE = 100
    }
}
