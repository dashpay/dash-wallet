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
import de.schildbach.wallet.service.platform.SystemContractIds
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.contract.DataContract
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.Names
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
     * synthetic domain [Document], or null if the JSON is malformed
     * (caller falls back to dashj).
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
        val identityId = obj.stringOrNull("identityId") ?: return null
        return domainDocument(
            label = label,
            normalizedLabel = normalizedLabel,
            parentDomain = Names.DEFAULT_PARENT_DOMAIN,
            ownerId = identityId,
            identityId = identityId,
            contract = contract
        )
    }

    /**
     * Map a `dpns.search` payload (JSON array) to synthetic domain
     * [Document]s. Returns null if the payload is not a JSON array
     * (caller falls back to dashj); entries missing required fields are
     * skipped defensively.
     */
    fun documentsFromSearchJson(json: String, contract: DataContract): List<Document>? {
        val array = parseOrNull(json)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        return array.mapNotNull { element ->
            val obj = (element as? JsonObject) ?: return@mapNotNull null
            val label = obj.stringOrNull("label") ?: return@mapNotNull null
            val ownerId = obj.stringOrNull("ownerId") ?: return@mapNotNull null
            val normalizedLabel = obj.stringOrNull("normalizedLabel")
                ?: Names.normalizeString(label)
            // The DPNS v1 contract keeps the resolving identity in
            // records.identity; the FFI surfaces it as recordsIdentityId and
            // for standard registrations it equals the owner.
            val identityId = obj.stringOrNull("recordsIdentityId") ?: ownerId
            val parentDomain = obj.stringOrNull("fullName")
                ?.substringAfter('.', missingDelimiterValue = "")
                ?.takeIf { it.isNotEmpty() }
                ?: Names.DEFAULT_PARENT_DOMAIN
            domainDocument(label, normalizedLabel, parentDomain, ownerId, identityId, contract)
        }
    }

    /**
     * The names in a `dpns.search` payload (JSON array) as [ResolvedUsername]s, or null when the
     * payload is malformed: not an array, or ANY entry that is not an object with a `label`, a
     * `normalizedLabel` and a 32-byte base58 `ownerId` (and, when present, `recordsIdentityId`).
     * One bad entry fails the whole payload — skipping it could turn a name that exists into
     * "no results" / "not found". The caller fails closed on null.
     */
    fun resolvedUsernamesFromSearchJson(json: String): List<ResolvedUsername>? {
        val array = parseOrNull(json)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val names = ArrayList<ResolvedUsername>(array.size())
        for (element in array) {
            val obj = (element as? JsonObject) ?: return null
            val label = obj.stringOrNull("label")?.takeIf { it.isNotEmpty() } ?: return null
            val normalizedLabel = obj.stringOrNull("normalizedLabel")?.takeIf { it.isNotEmpty() } ?: return null
            val ownerId = obj.stringOrNull("ownerId")?.takeIf { decodeIdentityId(it) != null } ?: return null
            val identityId = if (obj.has("recordsIdentityId")) {
                obj.stringOrNull("recordsIdentityId")?.takeIf { decodeIdentityId(it) != null } ?: return null
            } else {
                ownerId
            }
            names += ResolvedUsername(label, normalizedLabel, identityId)
        }
        return names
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
 * Phase 3c facade: routes the wallet's read-only DPNS username lookups to
 * the Dash Platform Kotlin SDK behind the runtime flag
 * [DashPayConfig.USE_KOTLIN_SDK_DPNS_READS] (default OFF).
 *
 * ## Contract (load-bearing)
 *
 * - Every public method returns **null when the SDK path must not be used**
 *   — flag off, SDK bootstrap failure, native query failure, or malformed
 *   payload — and the call site then runs its existing dashj-platform code
 *   unchanged. The SDK path can therefore never cause user-visible breakage.
 * - Flag off (the default) leaves the dashj path byte-for-byte intact; the
 *   only addition is a local DataStore flag read per lookup.
 * - Flag toggles take effect on the next lookup (the flag is re-read every
 *   call; no restart needed) — including toggling OFF as an instant fallback.
 *
 * Routed call sites (the wallet's production DPNS reads):
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.getUsername] — username
 *   resolution / existence (username availability checks, voting-completion
 *   polling) via `sdk.dpns.resolve`.
 * - [de.schildbach.wallet.service.platform.IdentityRepositoryImpl.searchUsernames]
 *   — the username search screens' prefix search via `sdk.dpns.search`, and
 *   its exact-match mode via `sdk.dpns.resolve`.
 *
 * Routed by Phase 3d under the same flag: `getVoteContenders` (contested-name
 * vote state, [SdkVotingQueries]) and profile document queries
 * ([SdkProfileQueries]).
 *
 * Routed by Phase 3e under the same flag (domain documents by owner, via
 * `sdk.dpns.usernames`):
 * - [de.schildbach.wallet.ui.dashpay.PlatformRepo.updateDashPayProfile] —
 *   `names.getByOwnerId(userId)` → [getDomainDocumentsByOwnerOrNull];
 * - [de.schildbach.wallet.service.platform.PlatformSynchronizationService.updateContactProfiles]
 *   — `names.getList(ids)` → [getDomainDocumentsForIdentitiesOrNull].
 *
 * dashj parity note for those two: dashj resolves by
 * `records.identity == id` (`Names.getByOwnerId` → `resolveByRecord`;
 * `Names.getList` → `getListHelper` `whereIn(records.identity)`, verified
 * against dashj-platform 4.0.0-RC2 bytecode), while the SDK's usernames op
 * also matches documents the identity merely *owns*. For standard
 * registrations (owner == records.identity) the results are identical; the
 * superset only adds names the routed callers would associate with the same
 * identity anyway.
 */
@Singleton
class SdkUsernameQueries internal constructor(
    private val source: SdkDpnsSource,
    private val dashPayConfig: DashPayConfig,
    private val dpnsContractId: () -> Identifier?
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        dashPayConfig: DashPayConfig,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkDpnsSource(sdkService),
        dashPayConfig = dashPayConfig,
        // Static wallet-owned registry: no network I/O and no legacy
        // Platform client construction.
        dpnsContractId = { systemContractIds.contractId(SystemContractIds.DPNS) }
    )

    /**
     * SDK-path replacement for `platform.names.get(normalized)` wrapped in a
     * [Resource] — the exact return shape of `PlatformRepo.getUsername`.
     *
     * @return `Resource.success(document)` when the name resolved,
     *   `Resource.success(null)` when the SDK definitively reported the name
     *   as unregistered, or **null** when the caller must fall back to dashj.
     *
     * Blocking by design: the caller is a non-suspend repository method
     * already invoked on background threads, where the dashj path performs
     * blocking network I/O of its own.
     */
    fun getUsernameOrNull(username: String): Resource<Document>? = try {
        runBlocking { resolveAsResource(username) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("SDK DPNS resolve failed; falling back to dashj for getUsername", t)
        null
    }

    /**
     * SDK-path replacement for the name-document retrieval step of
     * `IdentityRepository.searchUsernames` (both prefix-search and
     * exact-match modes). The rest of that pipeline — profile fetch, contact
     * matching, contested-name filtering — is unchanged and still dashj.
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the caller must fall back to dashj.
     */
    suspend fun searchDomainDocumentsOrNull(
        text: String,
        onlyExactUsername: Boolean,
        limit: Int
    ): List<Document>? {
        if (!isEnabled()) return null
        return try {
            val contract = contractOrNull() ?: return null
            if (onlyExactUsername) {
                exactMatchDocuments(text, contract)
            } else {
                // Both the budget expiring and the SDK's own null already mean
                // "fall back to dashj" here, so the bound needs no extra branch.
                val json = boundedSdkPlatformQuery("dpns.search") {
                    source.search(
                        Names.normalizeString(text),
                        if (limit > 0) limit else 0
                    )
                }?.orElse(null) ?: return null
                SdkDpnsMapping.documentsFromSearchJson(json, contract).also {
                    if (it == null) log.warn("SDK DPNS search returned malformed payload; falling back to dashj")
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Class names only: an SDK message may carry the name searched for.
            log.warn("SDK DPNS search failed ({}); falling back to dashj for searchUsernames", safeErrorSummary(t))
            null
        }
    }

    /**
     * SDK-path replacement for `platform.names.getByOwnerId(userId)` in
     * `PlatformRepo.updateDashPayProfile` (the profile-refresh username
     * lookup).
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the caller must fall back to dashj.
     */
    suspend fun getDomainDocumentsByOwnerOrNull(userId: String): List<Document>? {
        if (!isEnabled()) return null
        return try {
            val contract = contractOrNull() ?: return null
            usernamesDocuments(userId, contract)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK DPNS usernames failed; falling back to dashj for names.getByOwnerId", t)
            null
        }
    }

    /**
     * SDK-path replacement for `platform.names.getList(userIds)` in
     * `PlatformSyncService.updateContactProfiles` (batch domain documents for
     * the contact list). dashj batches one `whereIn(records.identity)` query
     * per 100 ids; the SDK's usernames op is per-identity, so this loops —
     * one native query per id, acceptable for a flag-gated path whose caller
     * already runs on a background sync loop.
     *
     * @return the (possibly empty) synthetic domain-document list, or
     *   **null** when the caller must fall back to dashj (any per-id failure
     *   fails the whole batch — partial results would look like deleted
     *   usernames to the caller's reconciliation logic).
     */
    suspend fun getDomainDocumentsForIdentitiesOrNull(userIds: List<Identifier>): List<Document>? {
        if (!isEnabled()) return null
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
            log.warn("SDK DPNS usernames failed; falling back to dashj for names.getList", t)
            null
        }
    }

    /**
     * One `sdk.dpns.usernames` call mapped to synthetic domain documents.
     * An identity without names comes back as `[]` and no payload as null
     * (both an empty list, dashj parity); malformed payload = null (caller
     * falls back to dashj). Every thrown error, including one that says "not
     * found", is a failure and propagates to the caller's catch: the FFI
     * never reports "no names" as an error (`usernames.rs`).
     */
    /**
     * Recovery uses the SDK's records.identity index even with optional DPNS reads off.
     * Only an explicit empty list proves there is no name. A partial list could trigger
     * another name registration or replace the wallet's primary name.
     */
    internal suspend fun recoveryLabels(identity: Identifier): List<String> {
        val id = identity.toString()
        val json = checkNotNull(boundedSdkPlatformQuery("dpns.usernames") {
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

    private suspend fun usernamesDocuments(identityId: String, contract: DataContract): List<Document>? {
        // Bounded per round trip (see boundedSdkPlatformQuery): this is also the
        // per-identity call of the getList batch, so a single TLS-broken node
        // costs seconds and drops the whole batch to dashj instead of stalling
        // it for ~1.8 min per contact.
        val payload = boundedSdkPlatformQuery("dpns.usernames") {
            source.usernames(identityId, USERNAMES_LIMIT)
        } ?: return null
        val json = payload.orElse(null) ?: return emptyList()
        return SdkDpnsMapping.documentsFromSearchJson(json, contract).also {
            if (it == null) {
                log.warn("SDK DPNS usernames returned malformed payload; falling back to dashj")
            }
        }
    }

    private suspend fun resolveAsResource(username: String): Resource<Document>? {
        if (!isEnabled()) return null
        val contract = contractOrNull() ?: return null
        val normalized = Names.normalizeString(username)
        val payload = try {
            boundedSdkPlatformQuery("dpns.resolve") { source.resolve(normalized) }
        } catch (e: Exception) {
            if (SdkDpnsMapping.isUnregisteredName(e, normalized)) {
                // dashj parity: names.get returns null for unregistered names.
                return Resource.success(null)
            }
            throw e
        } ?: return null // timed out → dashj fallback, same as any other failure
        val json = payload.orElse(null) ?: return Resource.success(null)
        val document = SdkDpnsMapping.documentFromResolveJson(json, username, normalized, contract)
        if (document == null) {
            log.warn("SDK DPNS resolve returned malformed payload; falling back to dashj")
            return null
        }
        return Resource.success(document)
    }

    /** dashj parity for `names.get(text, domain)`: one document, or none. */
    private suspend fun exactMatchDocuments(text: String, contract: DataContract): List<Document>? {
        val normalized = Names.normalizeString(text)
        val payload = try {
            boundedSdkPlatformQuery("dpns.resolve") { source.resolve(normalized) }
        } catch (e: Exception) {
            if (SdkDpnsMapping.isUnregisteredName(e, normalized)) return emptyList()
            throw e
        } ?: return null // timed out → dashj fallback, same as a malformed payload
        val json = payload.orElse(null) ?: return emptyList()
        val document = SdkDpnsMapping.documentFromResolveJson(json, text, normalized, contract)
            ?: return null // malformed payload → dashj fallback
        return listOf(document)
    }

    /**
     * The runtime flag, re-read from DataStore on every lookup so toggling
     * (either direction) is instant. Default and error value: false.
     */
    /**
     * DPNS names starting with [prefix] (compared as DPNS compares them, [Names.normalizeString]),
     * read through the SDK alone, for Send to username (MO-1245). Unlike the reads above it has
     * no flag and no dashj fallback: it throws on every failure (SDK down, timeout, malformed or
     * missing payload), so a failed search is never "no results".
     */
    suspend fun searchUsernames(prefix: String, limit: Int): List<ResolvedUsername> {
        val normalized = Names.normalizeString(prefix.trim())
        if (normalized.isEmpty()) return emptyList()
        val payload = boundedSdkPlatformQuery("dpns.search") { source.search(normalized, limit) }
            ?: throw IllegalStateException("username search timed out")
        val json = payload.orElse(null) ?: throw IllegalStateException("username search returned no payload")
        return SdkDpnsMapping.resolvedUsernamesFromSearchJson(json)
            ?: throw IllegalStateException("malformed username search payload")
    }

    /**
     * The identity [username] resolves to now, read through the SDK alone (MO-1245): the search
     * result whose normalized label equals [username]'s. Null when Platform has no such name (the
     * search answered and holds no exact match); throws on every failure ([searchUsernames]), so
     * a failed lookup is never "not found". No error message is read to tell them apart.
     */
    suspend fun resolveUsername(username: String): ResolvedUsername? {
        val normalized = Names.normalizeString(username.trim())
        if (normalized.isEmpty()) return null
        return searchUsernames(normalized, RESOLVE_SEARCH_LIMIT).firstOrNull { it.normalizedLabel == normalized }
    }

    private suspend fun isEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_DPNS_READS; keeping dashj path", e)
        false
    }

    private fun contractOrNull(): DataContract? {
        val id = dpnsContractId()
        if (id == null) {
            log.warn("DPNS contract id unavailable; falling back to dashj")
            return null
        }
        return SdkDpnsMapping.minimalDpnsContract(id)
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkUsernameQueries::class.java)

        /**
         * Explicit per-identity limit for `sdk.dpns.usernames` — the FFI's
         * `limit = 0` default is 10, while dashj's `resolveByRecord` /
         * `getListHelper` run with the DAPI document-query cap of 100.
         */
        private const val USERNAMES_LIMIT = 100

        /**
         * Names the exact-match lookup reads: the search is by prefix and ordered by normalized
         * label, so the exact name (the shortest) comes first; the margin covers labels that
         * normalize alike.
         */
        private const val RESOLVE_SEARCH_LIMIT = 10
    }
}

/**
 * A DPNS name as the SDK's search returns it: its [label], the [normalizedLabel] Platform indexes
 * it under, and the [identityId] (base58) it resolves to.
 */
data class ResolvedUsername(val label: String, val normalizedLabel: String, val identityId: String)
