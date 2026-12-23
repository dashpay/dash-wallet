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

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.service.platform.DpnsNames
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.contract.DataContract
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.DomainDocument
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seam over the Kotlin SDK's native DPNS queries (`sdk.dpns`), so the
 * mapping/orchestration in [SdkUsernameQueries] is host-JVM unit-testable
 * with fake JSON — the native calls themselves need `libdash_sdk`.
 */
interface SdkDpnsSource {
    /**
     * Resolve a DPNS name to its record JSON (`{"identityId": "<base58>"}`),
     * or null if the SDK returned no payload. An unregistered name surfaces
     * as a thrown [DashSdkError] (see [SdkDpnsMapping.isUnregisteredName]).
     */
    suspend fun resolve(name: String): String?

    /**
     * Prefix-search DPNS names; returns a JSON array of
     * `{"label","normalizedLabel","fullName","ownerId","recordsIdentityId"?}`
     * objects, or null if the SDK returned no payload. limit 0 = server default.
     */
    suspend fun search(prefix: String, limit: Int): String?

    /**
     * DPNS names held by an identity (owner of the domain document OR listed
     * in `records.dashUniqueIdentityId` / `records.dashAliasIdentityId` —
     * `rs-sdk-ffi/src/dpns/queries/usernames.rs`). Same JSON array shape as
     * [search], or null if the SDK returned no payload. limit 0 = server
     * default (10 — always pass an explicit limit for dashj parity).
     */
    suspend fun usernames(identityId: String, limit: Int): String?
}

/** Production [SdkDpnsSource]: boots the SDK on demand and queries `sdk.dpns`. */
internal class DashSdkDpnsSource(private val service: DashSdkService) : SdkDpnsSource {

    private suspend fun sdk(): org.dashfoundation.dashsdk.Sdk {
        service.ensureStarted()
        return checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
    }

    override suspend fun resolve(name: String): String? = sdk().dpns.resolve(name)

    override suspend fun search(prefix: String, limit: Int): String? =
        sdk().dpns.search(prefix, limit)

    override suspend fun usernames(identityId: String, limit: Int): String? =
        sdk().dpns.usernames(identityId, limit)
}

/**
 * Pure JSON → dashj-model mapping for the Kotlin SDK's DPNS query results —
 * the Phase 3c translation layer (`docs/kotlin-sdk-migration-plan.md`).
 *
 * The SDK returns *projections* of the DPNS domain document (identity id for
 * resolve; label/owner tuples for search), not full documents. This mapper
 * synthesizes minimal [Document]s carrying exactly the fields the wallet's
 * DPNS read path consumes ([org.dashj.platform.sdk.platform.DomainDocument]:
 * `label`, `normalizedLabel`, `records.identity` → `dashUniqueIdentityId`,
 * parent domain). Fields the SDK does not provide (`$createdAt`, alias
 * records, preorder salt) are left absent — no current caller on the routed
 * paths reads them (verified: `PlatformSyncService`, `RequestUserNameViewModel`,
 * `IdentityRepository.searchUsernames` pipeline).
 *
 * Everything here is pure JVM (dashj-platform model classes + Gson): no
 * native calls, no Android, so it is covered by host unit tests.
 */
object SdkDpnsMapping {

    /**
     * True only when [t] is the SDK's proven "nobody holds [queriedName]"
     * answer to `dpns.resolve(queriedName)`. The FFI reports it as an error
     * rather than a null payload: `rs-sdk-ffi/src/dpns/queries/resolve.rs`
     * returns exactly `InternalError("Name '<queriedName>' not found")` for
     * `Ok(None)`, and wraps every failure as `"Failed to resolve DPNS name:
     * …"`. Anything else is a failure, whatever its words: a missing DPNS
     * contract, an HTTP 404 or a quorum refetch can say "not found", and the
     * SDK's NotFound code is also assigned by substring and to missing
     * dependencies. Reading one of those as an absent name would turn a
     * contact into a stranger and pay a link's address.
     */
    fun isUnregisteredName(t: Throwable, queriedName: String): Boolean =
        t is DashSdkError.InternalError && t.message == "Name '$queriedName' not found"

    /**
     * A minimal, locally-built DPNS [DataContract] — just enough for the
     * non-null `Document.dataContract` field. Never sent anywhere and never
     * read by the routed callers; avoids a dashj network fetch of the real
     * contract on the SDK path.
     */
    fun minimalDpnsContract(contractId: Identifier): DataContract = DataContract(
        hashMapOf<String, Any?>(
            "\$id" to contractId.toString(),
            "ownerId" to ByteArray(32),
            "protocolVersion" to 1,
            "version" to 1,
            "documents" to hashMapOf<String, Any?>(DOCUMENT_TYPE to hashMapOf<String, Any?>())
        )
    )

    /**
     * Map a `dpns.resolve` payload (`{"identityId": "<base58>"}`) to a
     * synthetic domain [Document], or null if the JSON is malformed.
     *
     * The SDK does not return the document's label, so [label] /
     * [normalizedLabel] are the caller's query values — matching what every
     * routed consumer compares against.
     */
    fun documentFromResolveJson(
        json: String,
        label: String,
        normalizedLabel: String,
        contract: DataContract
    ): Document? {
        val obj = parseOrNull(json)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val identityId = obj.stringOrNull("identityId")?.takeIf { isIdentifier(it) } ?: return null
        return domainDocument(
            label = label,
            normalizedLabel = normalizedLabel,
            parentDomain = DpnsNames.DEFAULT_PARENT_DOMAIN,
            ownerId = identityId,
            identityId = identityId,
            contract = contract
        )
    }

    /**
     * Map a `dpns.search` payload (JSON array) to synthetic domain
     * [Document]s, or null when the payload is malformed.
     *
     * One entry that cannot be read makes the whole payload null: not an object, no `label`, or
     * an `ownerId` or `recordsIdentityId` that is missing or not an identifier. Leaving such an
     * entry out would return a shorter list, and the entry left out may be the very name the
     * caller asked about: a registered name would then read as "no match".
     */
    fun documentsFromSearchJson(json: String, contract: DataContract): List<Document>? {
        val array = parseOrNull(json)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        return array.map { element ->
            val obj = (element as? JsonObject) ?: return null
            val label = obj.stringOrNull("label")?.takeIf { it.isNotBlank() } ?: return null
            val ownerId = obj.stringOrNull("ownerId")?.takeIf { isIdentifier(it) } ?: return null
            val normalizedLabel = obj.stringOrNull("normalizedLabel")
                ?: DpnsNames.normalizeLabel(label)
            // The DPNS v1 contract keeps the resolving identity in
            // records.identity; the FFI surfaces it as recordsIdentityId and
            // for standard registrations it equals the owner.
            val identityId = if (obj.has("recordsIdentityId") && !obj.get("recordsIdentityId").isJsonNull) {
                obj.stringOrNull("recordsIdentityId")?.takeIf { isIdentifier(it) } ?: return null
            } else {
                ownerId
            }
            val parentDomain = obj.stringOrNull("fullName")
                ?.substringAfter('.', missingDelimiterValue = "")
                ?.takeIf { it.isNotEmpty() }
                ?: DpnsNames.DEFAULT_PARENT_DOMAIN
            domainDocument(label, normalizedLabel, parentDomain, ownerId, identityId, contract)
        }
    }

    private fun domainDocument(
        label: String,
        normalizedLabel: String,
        parentDomain: String,
        ownerId: String,
        identityId: String,
        contract: DataContract
    ): Document = Document(
        hashMapOf<String, Any?>(
            "\$id" to SYNTHETIC_DOCUMENT_ID,
            "\$type" to DOCUMENT_TYPE,
            "\$dataContractId" to contract.id.toString(),
            "\$ownerId" to ownerId,
            "\$revision" to 1L,
            "label" to label,
            "normalizedLabel" to normalizedLabel,
            "parentDomainName" to parentDomain,
            "normalizedParentDomainName" to parentDomain,
            "records" to hashMapOf<String, Any?>("identity" to identityId),
            "subdomainRules" to hashMapOf<String, Any?>("allowSubdomains" to false)
        ),
        contract
    )

    /** Whether [text] is an identity id as the SDK writes one (base58, 32 bytes). */
    private fun isIdentifier(text: String): Boolean =
        try {
            Identifier.from(text)
            true
        } catch (e: Exception) {
            false
        }

    private fun parseOrNull(json: String): JsonElement? =
        try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            null
        }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private const val DOCUMENT_TYPE = "domain"

    /**
     * The SDK's DPNS projections do not include the document id and no
     * routed caller reads it, so synthetic documents share a fixed 32-byte
     * placeholder id.
     */
    private val SYNTHETIC_DOCUMENT_ID: ByteArray get() = ByteArray(32)
}

/**
 * The wallet's read-only DPNS username lookups, through the Dash Platform
 * Kotlin SDK. There is no other route: the legacy dashj-platform reads these
 * replaced are gone, and the lookups no longer consult
 * `DashPayConfig.USE_KOTLIN_SDK_DPNS_READS`.
 *
 * ## Contract (load-bearing)
 *
 * - Every public `...OrNull` method returns **null when the answer is
 *   unknown**: the SDK failed to start, the native query failed or ran past
 *   [timeoutMs], or the payload was malformed. Null is never "no such name"
 *   and never "owns no names"; those are a `Resource.success(null)` and an
 *   empty list. A caller must not act on null as if it were absence.
 * - Each SDK round trip runs under [boundedSdkPlatformQuery] with [timeoutMs]
 *   ([SDK_DPNS_READ_TIMEOUT_MS]), which covers the SDK's own failover to
 *   another node.
 *
 * Call sites:
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.getUsername]: username
 *   resolution and existence (availability checks, voting-completion polling)
 *   via `sdk.dpns.resolve`.
 * - [de.schildbach.wallet.service.platform.IdentityRepositoryImpl.searchUsernames]:
 *   the search screens' prefix search via `sdk.dpns.search`, and its
 *   exact-match mode via `sdk.dpns.resolve`.
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.updateDashPayProfile] and
 *   [de.schildbach.wallet.ui.dashpay.PlatformRepo.getOwnedUsernamesOrThrow]:
 *   an identity's names via `sdk.dpns.usernames` ([getDomainDocumentsByOwnerOrNull]).
 * - `PlatformSynchronizationService.updateContactProfiles`: the names of a
 *   list of identities ([getDomainDocumentsForIdentitiesOrNull]).
 *
 * An identity's names are the names that record it (`records.identity == id`), as the legacy
 * reads had it. The SDK's usernames query asks Platform the same way (rs-sdk
 * `get_dpns_usernames_by_identity`), although its FFI comment also mentions documents the identity
 * merely owns. The adapter keeps only the names that record the requested identity, so a document
 * that has changed owner is never handed out as its new owner's name.
 *
 * A call that completes with no payload is unknown. The SDK reports an unregistered name with a
 * "not found" error and an identity without names with `[]`; neither is ever "no payload", so
 * taking that for an absence would let a registered name read as free.
 */
@Singleton
class SdkUsernameQueries internal constructor(
    private val source: SdkDpnsSource,
    private val dpnsContractId: () -> Identifier?,
    private val timeoutMs: Long = SDK_DPNS_READ_TIMEOUT_MS
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkDpnsSource(sdkService),
        // Static wallet-owned registry: no network I/O and no legacy
        // Platform client construction.
        dpnsContractId = { systemContractIds.contractId(SystemContractIds.DPNS) }
    )

    /**
     * The DPNS record for [username], wrapped in a [Resource]: the return
     * shape of `PlatformRepo.getUsername`.
     *
     * @return `Resource.success(document)` when the name resolved,
     *   `Resource.success(null)` when the SDK definitively reported the name
     *   as unregistered, or **null** when the answer is unknown.
     *
     * Blocking by design: the caller is a non-suspend repository method
     * already invoked on background threads.
     */
    fun getUsernameOrNull(username: String): Resource<Document>? = try {
        runBlocking { resolveAsResource(username) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("SDK DPNS resolve failed; the name's registration is unknown", t)
        null
    }

    /**
     * The name-document retrieval step of `IdentityRepository.searchUsernames`
     * (both prefix-search and exact-match modes).
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the answer is unknown.
     */
    suspend fun searchDomainDocumentsOrNull(
        text: String,
        onlyExactUsername: Boolean,
        limit: Int
    ): List<Document>? {
        return try {
            val contract = contractOrNull() ?: return null
            if (onlyExactUsername) {
                exactMatchDocuments(text, contract)
            } else {
                // The budget expiring and the SDK returning no payload are both
                // "unknown" here: a search that matched nothing returns `[]`.
                val json = boundedSdkPlatformQuery("dpns.search", timeoutMs) {
                    source.search(
                        DpnsNames.normalizeLabel(text),
                        if (limit > 0) limit else 0
                    )
                }?.orElse(null) ?: return null
                SdkDpnsMapping.documentsFromSearchJson(json, contract).also {
                    if (it == null) log.warn("SDK DPNS search returned malformed payload")
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK DPNS search failed; the search result is unknown", t)
            null
        }
    }

    /**
     * The DPNS names of [userId] (the profile-refresh username lookup, and the
     * "does this identity already own the name" check before a name is
     * submitted again).
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the answer is unknown.
     */
    suspend fun getDomainDocumentsByOwnerOrNull(userId: String): List<Document>? {
        return try {
            val contract = contractOrNull() ?: return null
            usernamesDocuments(userId, contract)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK DPNS usernames failed; the identity's names are unknown", t)
            null
        }
    }

    /**
     * The DPNS names of every identity in [userIds], for
     * `PlatformSyncService.updateContactProfiles` (the contact list). The
     * SDK's usernames query is per identity, so this loops: one native query
     * per id, on a caller that already runs on a background sync loop.
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the answer is unknown. Any per-id failure fails the
     *   whole batch: partial results would look like deleted usernames to the
     *   caller's reconciliation logic.
     */
    suspend fun getDomainDocumentsForIdentitiesOrNull(userIds: List<Identifier>): List<Document>? {
        if (userIds.isEmpty()) return emptyList()
        return try {
            val contract = contractOrNull() ?: return null
            val documents = ArrayList<Document>()
            for (id in userIds) {
                val mapped = usernamesDocuments(id.toString(), contract) ?: return null
                documents.addAll(mapped)
            }
            documents
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK DPNS usernames failed; the names of the batch are unknown", t)
            null
        }
    }

    /**
     * Recovery reads the SDK's records.identity index and needs a complete answer.
     * Only an explicit empty list proves there is no name. A partial list could trigger
     * another name registration or replace the wallet's primary name.
     */
    internal suspend fun recoveryLabels(identity: Identifier): List<String> {
        val id = identity.toString()
        val json = checkNotNull(boundedSdkPlatformQuery("dpns.usernames", timeoutMs) {
            source.usernames(id, USERNAMES_LIMIT)
        }?.orElse(null)) { "DPNS recovery unavailable" }
        val rows = JsonParser.parseString(json).asJsonArray
        check(rows.size() < USERNAMES_LIMIT) { "DPNS recovery may be incomplete" }
        return rows.map { row ->
            val obj = row.asJsonObject
            val record = obj.get("recordsIdentityId") ?: obj.get("ownerId")
            check(record?.asString == id) { "Unexpected DPNS identity" }
            val label = obj.get("normalizedLabel")
            check(label != null && label.isJsonPrimitive && label.asJsonPrimitive.isString &&
                label.asString.isNotBlank()) { "Invalid DPNS recovery label" }
            label.asString
        }
    }

    /**
     * One `sdk.dpns.usernames` call mapped to synthetic domain documents.
     * An identity without names comes back as `[]` and no payload as null
     * (both an empty list); a timeout or a malformed payload is null
     * (unknown). Every thrown error, including one that says "not found", is
     * a failure and propagates to the caller's catch: the FFI never reports
     * "no names" as an error (`usernames.rs`).
     */
    private suspend fun usernamesDocuments(identityId: String, contract: DataContract): List<Document>? {
        // Bounded per round trip (see boundedSdkPlatformQuery): this is also the
        // per-identity call of the batch, so one hung call cannot stall it
        // without limit.
        val payload = boundedSdkPlatformQuery("dpns.usernames", timeoutMs) {
            source.usernames(identityId, USERNAMES_LIMIT)
        } ?: return null
        // No payload is unknown, not "no names": see the class comment.
        val json = payload.orElse(null) ?: return null
        val documents = SdkDpnsMapping.documentsFromSearchJson(json, contract)
        if (documents == null) {
            log.warn("SDK DPNS usernames returned malformed payload")
            return null
        }
        // Only the names that record this identity are its names. The SDK asks Platform by the
        // recorded identity, so nothing else is expected; a name that records another identity
        // would otherwise be handed out as this one's.
        val requested = Identifier.from(identityId)
        return documents.filter { DomainDocument(it).dashUniqueIdentityId == requested }
    }

    private suspend fun resolveAsResource(username: String): Resource<Document>? {
        val contract = contractOrNull() ?: return null
        val normalized = DpnsNames.normalizeLabel(username)
        val payload = try {
            boundedSdkPlatformQuery("dpns.resolve", timeoutMs) { source.resolve(normalized) }
        } catch (e: Exception) {
            if (SdkDpnsMapping.isUnregisteredName(e, normalized)) {
                // A proved absence: the name is unregistered.
                return Resource.success(null)
            }
            throw e
        } ?: return null // timed out: unknown, like any other failure
        // No payload is unknown, not an unregistered name: see the class comment.
        val json = payload.orElse(null) ?: return null
        val document = SdkDpnsMapping.documentFromResolveJson(json, username, normalized, contract)
        if (document == null) {
            log.warn("SDK DPNS resolve returned malformed payload")
            return null
        }
        return Resource.success(document)
    }

    /** The exact-match mode of the search: one document, none, or null when unknown. */
    private suspend fun exactMatchDocuments(text: String, contract: DataContract): List<Document>? {
        val normalized = DpnsNames.normalizeLabel(text)
        val payload = try {
            boundedSdkPlatformQuery("dpns.resolve", timeoutMs) { source.resolve(normalized) }
        } catch (e: Exception) {
            if (SdkDpnsMapping.isUnregisteredName(e, normalized)) return emptyList()
            throw e
        } ?: return null // timed out: unknown, like a malformed payload
        // No payload is unknown, not an unregistered name: see the class comment.
        val json = payload.orElse(null) ?: return null
        val document = SdkDpnsMapping.documentFromResolveJson(json, text, normalized, contract)
            ?: return null // malformed payload: unknown
        return listOf(document)
    }

    private fun contractOrNull(): DataContract? {
        val id = dpnsContractId()
        if (id == null) {
            log.warn("DPNS contract id unavailable")
            return null
        }
        return SdkDpnsMapping.minimalDpnsContract(id)
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkUsernameQueries::class.java)

        /**
         * Explicit per-identity limit for `sdk.dpns.usernames`: the FFI's
         * `limit = 0` default is 10, while the DAPI document-query cap is 100.
         */
        private const val USERNAMES_LIMIT = 100
    }
}
