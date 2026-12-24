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
import de.schildbach.wallet.service.platform.DpnsNames
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.voting.BlockInfo
import org.dashj.platform.dpp.voting.ContestedDocumentVotePollWinnerInfo
import org.dashj.platform.dpp.voting.Epoch
import org.slf4j.LoggerFactory
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

// Both SDK voting queries return a single page without a continuation cursor.
private const val RECOVERY_PAGE_LIMIT = 100

/**
 * How every error for a vote state that could not be read begins. The retry screens look for it
 * in the stored error: nothing was learned about the name, so they retry and never ask the user
 * for a different one.
 */
internal const val VOTE_STATE_UNAVAILABLE = "Vote state unavailable"

/**
 * One contender for a contested name, as the Kotlin SDK reports it.
 *
 * [label] and [createdAt] come from the contender's own domain document, which the SDK decodes:
 * the label as the contender typed it, and when the request was made (`$createdAt`, in
 * milliseconds). [label] is null when Platform holds no document for the contender, which is the
 * case once a poll has finished and only its stored result remains. [createdAt] is null with it,
 * or when the document carries no creation time.
 */
data class VoteContender(
    val identityId: Identifier,
    val votes: Int,
    val label: String?,
    val createdAt: Long?
)

/**
 * The vote state of one contested name: who asked for it, the tallies, and the winner once the
 * poll has finished ([winner] is empty while masternodes are still voting). An uncontested name
 * has no contenders and no winner.
 */
class VoteContenders(
    val winner: Optional<kotlin.Pair<ContestedDocumentVotePollWinnerInfo, BlockInfo>>,
    val map: Map<Identifier, VoteContender>,
    val abstainVoteTally: Int,
    val lockVoteTally: Int
) {
    fun isEmpty() = map.isEmpty()

    /**
     * When the first request for this name was created, which is when its voting period began. It
     * may be another identity's request. Null when no contender's request carries a usable time.
     */
    fun earliestRequestTime(): Long? = map.values
        .mapNotNull { contender -> contender.createdAt }
        .filter { createdAt -> createdAt > 0 }
        .minOrNull()
}

/**
 * Seam over the Kotlin SDK's native contested-resource vote-state query
 * (`sdk.voting.contestedResourceVoteState`), so the mapping/orchestration in
 * [SdkVotingQueries] is host-JVM unit-testable with fake JSON — the native
 * call itself needs `libdash_sdk`.
 */
interface SdkVotingSource {
    suspend fun contestedNames(contractId: String, count: Int): String?

    /**
     * Vote state (contenders + tallies + winner) for one contested resource,
     * as the FFI's JSON object (see [SdkVotingMapping.contendersFromVoteStateJson]),
     * or null when the SDK definitively reported no contenders
     * (`rs-sdk-ffi/src/contested_resource/queries/vote_state.rs` returns
     * NoData when the fetched contender map is empty).
     */
    suspend fun contestedResourceVoteState(
        contractId: String,
        documentTypeName: String,
        indexName: String,
        indexValuesJson: String,
        resultType: Int,
        allowIncludeLockedAndAbstaining: Boolean,
        count: Int
    ): String?
}

/** Production [SdkVotingSource]: boots the SDK on demand and queries `sdk.voting`. */
internal class DashSdkVotingSource(private val service: DashSdkService) : SdkVotingSource {

    private suspend fun sdk(): org.dashfoundation.dashsdk.Sdk {
        service.ensureStarted()
        return checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
    }

    override suspend fun contestedNames(contractId: String, count: Int): String? =
        sdk().voting.contestedResources(contractId, "domain", "parentNameAndLabel", """["dash"]""", "[]", count, true)

    override suspend fun contestedResourceVoteState(
        contractId: String,
        documentTypeName: String,
        indexName: String,
        indexValuesJson: String,
        resultType: Int,
        allowIncludeLockedAndAbstaining: Boolean,
        count: Int
    ): String? = sdk().voting.contestedResourceVoteState(
        contractId = contractId,
        documentTypeName = documentTypeName,
        indexName = indexName,
        indexValuesJson = indexValuesJson,
        resultType = resultType,
        allowIncludeLockedAndAbstaining = allowIncludeLockedAndAbstaining,
        count = count
    )
}

/**
 * Pure JSON → wallet-model mapping for the Kotlin SDK's contested-resource
 * vote-state result.
 *
 * The FFI (`rs-sdk-ffi/src/contested_resource/queries/vote_state.rs`) emits:
 * ```
 * {
 *   "abstain_vote_tally": <u32>, "lock_vote_tally": <u32>,   // resultType has tally
 *   "winner_info": "NoWinner" | "Locked"
 *                | {"type":"WonByIdentity","identity_id":"<base58>"},  // only when decided
 *   "block_info": {"height":H,"core_height":C,"timestamp":T},          // with winner_info
 *   "contenders": [                                          // resultType has documents
 *     {"identity_id":"<base58>","vote_count":N,"document":"<hex>"|null,
 *      "label":"<as typed>","created_at":<ms>}, …
 *   ]
 * }
 * ```
 * With result type 2 each contender carries `document` (its DPP bincode-serialized domain
 * document, hex) and, decoded from it by the SDK, `label` and `created_at` (the document's
 * `$createdAt` in milliseconds). The wallet reads the two decoded fields and never decodes the
 * bytes itself, which would need the legacy library. A finished poll's stored record can have
 * contenders without a document, and then without `label` and `created_at`.
 *
 * Everything here is pure JVM (dashj-platform model classes + Gson): no
 * native calls, no Android, so it is covered by host unit tests.
 */
object SdkVotingMapping {

    /**
     * Map a vote-state payload to [VoteContenders], or null if the JSON is
     * malformed. Ordinary reads skip invalid entries. Recovery requires a
     * complete, untruncated list before it can conclude an identity is absent:
     * with [requireComplete], a full page of an open poll is null, unless it
     * holds [sufficientMember]. Finding that identity in the page answers the
     * question the complete list was wanted for.
     *
     * A contender whose document the SDK sent but did not decode (`document`
     * without `label`) makes the whole result null: its request cannot be
     * read, and the callers take a contender without a label for one whose
     * poll has finished.
     *
     * The winner pair's [BlockInfo] is filled from `block_info` when present;
     * the epoch (not reported by the FFI) is a zero placeholder — no wallet
     * caller reads it (they read only the winner info: `isLocked`,
     * `isWinner`, `noWinner`).
     */
    fun contendersFromVoteStateJson(
        json: String,
        requireComplete: Boolean = false,
        sufficientMember: Identifier? = null
    ): VoteContenders? {
        val root = parseOrNull(json)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null

        val map = LinkedHashMap<Identifier, VoteContender>()
        val contendersElement = root.get("contenders")
        if (contendersElement != null && !contendersElement.isJsonArray) return null
        contendersElement?.asJsonArray?.forEach { element ->
            val obj = (element as? JsonObject) ?: return@forEach
            val identityId = obj.stringOrNull("identity_id") ?: return@forEach
            val identifier = try {
                Identifier.from(identityId)
            } catch (e: Exception) {
                return@forEach
            }
            val votes = obj.intOrNull("vote_count") ?: 0
            val label = obj.stringOrNull("label")
            if (label == null && obj.stringOrNull("document") != null) return null
            map[identifier] = VoteContender(identifier, votes, label, obj.longOrNull("created_at"))
        }

        val winner = winnerFromJson(root) ?: return null
        if (requireComplete) {
            val rows = contendersElement?.asJsonArray?.size() ?: return null
            if (rows != map.size) return null
            // The SDK pages active contests but returns a finalized poll's entire stored record.
            // A full page may be cut short, which leaves "is not a contender" unknown. It
            // cannot make "is a contender" wrong.
            val mayBeCutShort = !winner.isPresent && rows >= RECOVERY_PAGE_LIMIT
            if (mayBeCutShort && (sufficientMember == null || sufficientMember !in map)) return null
        }

        return VoteContenders(
            winner,
            map,
            root.intOrNull("abstain_vote_tally") ?: 0,
            root.intOrNull("lock_vote_tally") ?: 0
        )
    }

    /** A name nobody contests: the SDK's answer when Platform has no contenders on record. */
    fun emptyContenders(): VoteContenders = VoteContenders(Optional.empty(), mapOf(), 0, 0)

    /**
     * `winner_info` → winner pair. Absent = contest still in voting
     * (Optional.empty). Returns null (outer null = malformed, so unknown)
     * when present but unrecognizable, so a decided contest is never
     * misreported as undecided.
     */
    private fun winnerFromJson(
        root: JsonObject
    ): Optional<kotlin.Pair<ContestedDocumentVotePollWinnerInfo, BlockInfo>>? {
        val info = root.get("winner_info") ?: return Optional.empty()

        val winnerInfo = when {
            info.isJsonPrimitive && info.asJsonPrimitive.isString -> when (info.asString) {
                "NoWinner" -> ContestedDocumentVotePollWinnerInfo(
                    org.dashj.platform.sdk.ContestedDocumentVotePollWinnerInfo.Tag.NoWinner,
                    null
                )
                "Locked" -> ContestedDocumentVotePollWinnerInfo(
                    org.dashj.platform.sdk.ContestedDocumentVotePollWinnerInfo.Tag.Locked,
                    null
                )
                else -> return null
            }
            info.isJsonObject -> {
                val obj = info.asJsonObject
                if (obj.stringOrNull("type") != "WonByIdentity") return null
                val identityId = obj.stringOrNull("identity_id") ?: return null
                val identifier = try {
                    Identifier.from(identityId)
                } catch (e: Exception) {
                    return null
                }
                ContestedDocumentVotePollWinnerInfo(
                    org.dashj.platform.sdk.ContestedDocumentVotePollWinnerInfo.Tag.WonByIdentity,
                    identifier
                )
            }
            else -> return null
        }

        val blockInfo = root.get("block_info")?.takeIf { it.isJsonObject }?.asJsonObject
        return Optional.of(
            kotlin.Pair(
                winnerInfo,
                BlockInfo(
                    Epoch(0, ByteArray(0)),
                    blockInfo?.intOrNull("height") ?: 0,
                    blockInfo?.longOrNull("timestamp") ?: 0L,
                    blockInfo?.longOrNull("core_height") ?: 0L
                )
            )
        )
    }

    private fun parseOrNull(json: String): JsonElement? =
        try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            null
        }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
}

/**
 * The wallet's contested-username vote-state reads, through the Dash Platform
 * Kotlin SDK. There is no other route: the legacy dashj-platform read is gone,
 * and these reads do not consult `DashPayConfig.USE_KOTLIN_SDK_DPNS_READS`.
 *
 * ## Contract (the same as [SdkUsernameQueries])
 *
 * - [getVoteContendersOrNull] returns **null when the answer is unknown**: the
 *   SDK failed to start, the native query failed or ran past [timeoutMs], or
 *   the payload was malformed. Null is never "nobody contests this name"; that
 *   is [SdkVotingMapping.emptyContenders].
 * - Each SDK round trip runs under [boundedSdkPlatformQuery] with [timeoutMs]
 *   ([SDK_VOTE_STATE_READ_TIMEOUT_MS]), which covers the SDK's own failover to
 *   another node.
 *
 * Call site: [de.schildbach.wallet.ui.dashpay.PlatformRepo.getVoteContendersOrThrow]
 * and its siblings, which serve `RequestUserNameViewModel.checkUsername`,
 * `PlatformSyncService.updateUsernameRequest(s)WithVotes` /
 * `checkUsernameVotingStatus`, `CreateIdentityService`, and
 * `RestoreIdentityWorker`.
 *
 * The query: DPNS contract, document type `domain`, index
 * `parentNameAndLabel`, index values `["dash", <normalizedLabel>]`,
 * documents+tally, locked/abstaining included.
 */
@Singleton
class SdkVotingQueries internal constructor(
    private val source: SdkVotingSource,
    private val dpnsContractId: () -> Identifier?,
    private val timeoutMs: Long = SDK_VOTE_STATE_READ_TIMEOUT_MS
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkVotingSource(sdkService),
        dpnsContractId = { systemContractIds.contractId(SystemContractIds.DPNS) }
    )

    /**
     * The vote state of [username].
     *
     * @return the mapped [VoteContenders]; [SdkVotingMapping.emptyContenders]
     *   when the SDK definitively reported no contenders (an uncontested name);
     *   or **null** when the answer is unknown.
     *
     * Blocking by design: the caller is a non-suspend repository method
     * already invoked on background threads.
     */
    fun getVoteContendersOrNull(username: String): VoteContenders? = try {
        runBlocking { voteContenders(username) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        log.warn("SDK vote-state query failed; the vote state of the name is unknown", t)
        null
    }

    /**
     * The vote state of [username] for deciding whether [identityId] is one of its contenders.
     *
     * Throws an error that begins with [VOTE_STATE_UNAVAILABLE] whenever that cannot be decided:
     * the read failed in any way (an SDK error is wrapped, so every caller and every retry screen
     * sees the same kind of failure), or the page Platform returned for an open poll is full, may
     * not hold every contender and does not hold [identityId]. This call cannot ask for the rest.
     *
     * A full page that does hold [identityId] is returned: the answer is yes. Its other
     * contenders, and so its earliest request time, may then be partial.
     */
    internal suspend fun recoveryContenders(username: String, identityId: Identifier): VoteContenders {
        val contenders = try {
            voteContenders(username, requireComplete = true, sufficientMember = identityId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("$VOTE_STATE_UNAVAILABLE: ${e.message}", e)
        }
        return checkNotNull(contenders) { "$VOTE_STATE_UNAVAILABLE or incomplete" }
    }

    /** The FFI returns NoData for a proved empty index and currently exposes no page cursor. */
    internal suspend fun recoveryContestedNames(): List<String> {
        val contract = checkNotNull(dpnsContractId()).toString()
        val response = checkNotNull(boundedSdkPlatformQuery("voting.contestedResources", timeoutMs) {
            source.contestedNames(contract, RECOVERY_PAGE_LIMIT)
        }) { "Devnet contested-name lookup timed out" }
        val json = response.orElse(null) ?: return emptyList()
        val rows = JsonParser.parseString(json).asJsonArray
        check(rows.size() < RECOVERY_PAGE_LIMIT) { "Devnet contested-name index may be incomplete" }
        return rows.map {
            val value = it.asJsonObject.get("id").asJsonPrimitive
            check(value.isString && value.asString.isNotBlank()) { "Invalid contested name" }
            value.asString.removePrefix("\\")
        }
    }

    private suspend fun voteContenders(
        username: String,
        requireComplete: Boolean = false,
        sufficientMember: Identifier? = null
    ): VoteContenders? {
        val contractId = dpnsContractId()
        if (contractId == null) {
            log.warn("DPNS contract id unavailable")
            return null
        }
        val normalized = DpnsNames.normalizeLabel(username)
        // Bounded, so a hung native call cannot stall the caller without limit. A
        // timeout returns null here: unknown, like every other failure in this class.
        val payload = boundedSdkPlatformQuery("voting.contestedResourceVoteState", timeoutMs) {
            source.contestedResourceVoteState(
                contractId = contractId.toString(),
                documentTypeName = DOCUMENT_TYPE,
                indexName = INDEX_NAME,
                indexValuesJson = indexValuesJson(normalized),
                resultType = RESULT_TYPE_DOCUMENTS_AND_VOTE_TALLY,
                allowIncludeLockedAndAbstaining = true,
                count = if (requireComplete) RECOVERY_PAGE_LIMIT else 0
            )
        } ?: return null
        // The SDK's own null means "definitively no contenders", untouched by the budget.
        val json = payload.orElse(null) ?: return SdkVotingMapping.emptyContenders()
        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json, requireComplete, sufficientMember)
        if (contenders == null) {
            log.warn("SDK vote-state response is malformed or incomplete")
        }
        return contenders
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkVotingQueries::class.java)

        private const val DOCUMENT_TYPE = "domain"
        private const val INDEX_NAME = "parentNameAndLabel"

        /** rs-sdk-ffi result-type discriminant: documents + vote tally. */
        private const val RESULT_TYPE_DOCUMENTS_AND_VOTE_TALLY = 2

        /**
         * JSON index-values array `["dash", <label>]` for the DPNS
         * `parentNameAndLabel` index, with minimal escaping (labels are
         * already restricted to `[a-zA-Z0-9-]` upstream; escaping keeps this
         * safe even for un-validated input).
         */
        internal fun indexValuesJson(normalizedLabel: String): String {
            // The pinned FFI treats an unescaped 0x prefix as binary, even for DPNS labels.
            val text = if (normalizedLabel.startsWith("0x") || normalizedLabel.startsWith("\\")) {
                "\\$normalizedLabel"
            } else normalizedLabel
            val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
            return "[\"dash\",\"$escaped\"]"
        }
    }
}
