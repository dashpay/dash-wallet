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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Optional

/**
 * Host-JVM tests for the vote-state read facade: the SDK-JSON →
 * [VoteContenders] mapping and the facade's known / empty / unknown answers.
 * The facade has no flag and no legacy route. No native calls — the native
 * query surface is faked via [SdkVotingSource].
 *
 * Fixture JSON mirrors the shape produced by the SDK's FFI layer
 * (`rs-sdk-ffi/src/contested_resource/queries/vote_state.rs`):
 * `abstain_vote_tally`/`lock_vote_tally` numbers, `winner_info` as
 * `"NoWinner"`/`"Locked"`/`{"type":"WonByIdentity","identity_id":…}` with a
 * `block_info` object, and `contenders` entries of
 * `{"identity_id","vote_count","document"(hex)|null}` plus, decoded from the
 * document by the SDK, `"label"` and `"created_at"`. An empty contest is a
 * null payload (FFI NoData), not empty JSON.
 */
class SdkVotingQueriesTest {

    private val dpnsContractId = "GWRSAVFMjXx8HpQFaNJMqBV7MBgMK4br5UESsB4S31Ec"
    private val identityId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val otherIdentityId = Identifier.from(ByteArray(32) { 2 }).toString()

    // ── SdkVotingMapping ─────────────────────────────────────────────────

    @Test
    fun voteStateJson_activeContest_mapsContendersAndTallies() {
        val json = """
            {
              "abstain_vote_tally": 3,
              "lock_vote_tally": 5,
              "contenders": [
                {"identity_id":"$identityId","vote_count":7,"document":"00ff10",
                 "label":"Alice","created_at":1760140800000},
                {"identity_id":"$otherIdentityId","vote_count":2,"document":null}
              ]
            }
        """.trimIndent()

        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json)

        assertNotNull(contenders)
        assertEquals(3, contenders!!.abstainVoteTally)
        assertEquals(5, contenders.lockVoteTally)
        assertTrue(contenders.winner.isEmpty)
        assertEquals(2, contenders.map.size)

        val first = contenders.map[Identifier.from(identityId)]!!
        assertEquals(7, first.votes)
        // The label as the contender typed it and when the request was made, as the SDK decoded them.
        assertEquals("Alice", first.label)
        assertEquals(1760140800000L, first.createdAt)

        val second = contenders.map[Identifier.from(otherIdentityId)]!!
        assertEquals(2, second.votes)
        // No document on record for this contender: no label and no creation time.
        assertNull(second.label)
        assertNull(second.createdAt)
    }

    @Test
    fun voteStateJson_wonByIdentity_mapsWinner() {
        val json = """
            {
              "abstain_vote_tally": 0,
              "lock_vote_tally": 1,
              "winner_info": {"type":"WonByIdentity","identity_id":"$identityId"},
              "block_info": {"height":12345,"core_height":678,"timestamp":1700000000000},
              "contenders": [
                {"identity_id":"$identityId","vote_count":9,"document":"aa","label":"alice","created_at":1760140800000}
              ]
            }
        """.trimIndent()

        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json)!!

        assertTrue(contenders.winner.isPresent)
        val (winnerInfo, blockInfo) = contenders.winner.get()
        assertTrue(winnerInfo.isWinner(Identifier.from(identityId)))
        assertFalse(winnerInfo.isWinner(Identifier.from(otherIdentityId)))
        assertFalse(winnerInfo.isLocked)
        assertFalse(winnerInfo.noWinner)
        assertEquals(12345, blockInfo.height)
        assertEquals(678L, blockInfo.coreHeight)
        assertEquals(1700000000000L, blockInfo.time)
    }

    @Test
    fun voteStateJson_locked_mapsWinnerInfo() {
        val json = """
            {
              "abstain_vote_tally": 1,
              "lock_vote_tally": 20,
              "winner_info": "Locked",
              "block_info": {"height":1,"core_height":1,"timestamp":1},
              "contenders": [
                {"identity_id":"$identityId","vote_count":4,"document":"bb","label":"alice","created_at":1760140800000}
              ]
            }
        """.trimIndent()

        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json)!!

        assertTrue(contenders.winner.isPresent)
        val winnerInfo = contenders.winner.get().first
        assertTrue(winnerInfo.isLocked)
        assertFalse(winnerInfo.noWinner)
        assertFalse(winnerInfo.isWinner(Identifier.from(identityId)))
        assertEquals(20, contenders.lockVoteTally)
    }

    @Test
    fun voteStateJson_noWinner_mapsWinnerInfo() {
        val json = """
            {
              "winner_info": "NoWinner",
              "block_info": {"height":2,"core_height":2,"timestamp":2},
              "contenders": [
                {"identity_id":"$identityId","vote_count":0,"document":null}
              ]
            }
        """.trimIndent()

        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json)!!

        assertTrue(contenders.winner.isPresent)
        val winnerInfo = contenders.winner.get().first
        assertTrue(winnerInfo.noWinner)
        assertFalse(winnerInfo.isLocked)
        // Missing tallies (result type without them) default to 0.
        assertEquals(0, contenders.abstainVoteTally)
        assertEquals(0, contenders.lockVoteTally)
    }

    @Test
    fun voteStateJson_skipsMalformedContenderEntries() {
        val json = """
            {
              "abstain_vote_tally": 0,
              "lock_vote_tally": 0,
              "contenders": [
                {"identity_id":"$identityId","vote_count":1,"document":"cc","label":"alice","created_at":1760140800000},
                {"vote_count":9,"document":"dd","label":"alice","created_at":1760140800000},
                {"identity_id":"not-a-valid-identifier###","vote_count":9},
                "not-an-object"
              ]
            }
        """.trimIndent()

        val contenders = SdkVotingMapping.contendersFromVoteStateJson(json)!!

        assertEquals(1, contenders.map.size)
        assertNotNull(contenders.map[Identifier.from(identityId)])
    }

    @Test
    fun voteStateJson_malformed_returnsNull() {
        // not an object
        assertNull(SdkVotingMapping.contendersFromVoteStateJson("""["x"]"""))
        // not JSON
        assertNull(SdkVotingMapping.contendersFromVoteStateJson("garbage{"))
        // contenders present but not an array
        assertNull(SdkVotingMapping.contendersFromVoteStateJson("""{"contenders":{"a":1}}"""))
        // unrecognizable winner_info must not be silently dropped — a decided
        // contest must never be misreported as undecided
        assertNull(
            SdkVotingMapping.contendersFromVoteStateJson(
                """{"winner_info":"SomethingNew","contenders":[]}"""
            )
        )
        assertNull(
            SdkVotingMapping.contendersFromVoteStateJson(
                """{"winner_info":{"type":"WonByIdentity"},"contenders":[]}"""
            )
        )
    }

    @Test
    fun indexValuesJson_escapesAndWrapsLabel() {
        assertEquals("""["dash","b0b"]""", SdkVotingQueries.indexValuesJson("b0b"))
        assertEquals("""["dash","a\"b\\c"]""", SdkVotingQueries.indexValuesJson("""a"b\c"""))
    }

    // ── Facade orchestration ─────────────────────────────────────────────

    private class FakeSource(
        var result: () -> String? = { null }
    ) : SdkVotingSource {
        var calls = 0
        var contractId: String? = null
        var documentTypeName: String? = null
        var indexName: String? = null
        var indexValuesJson: String? = null
        var resultType: Int? = null
        var allowInclude: Boolean? = null
        var count: Int? = null

        override suspend fun contestedNames(contractId: String, count: Int): String? {
            calls++
            return result()
        }

        override suspend fun contestedResourceVoteState(
            contractId: String,
            documentTypeName: String,
            indexName: String,
            indexValuesJson: String,
            resultType: Int,
            allowIncludeLockedAndAbstaining: Boolean,
            count: Int
        ): String? {
            calls++
            this.contractId = contractId
            this.documentTypeName = documentTypeName
            this.indexName = indexName
            this.indexValuesJson = indexValuesJson
            this.resultType = resultType
            this.allowInclude = allowIncludeLockedAndAbstaining
            this.count = count
            return result()
        }
    }

    @Test
    fun recoveryRequiresVerifiedIndexAndVoteState() = runBlocking {
        val source = FakeSource { """[{"id":"\\0xf0rd"}]""" }
        val reads = queries(source)
        assertEquals(listOf("0xf0rd"), reads.recoveryContestedNames())
        source.result = { null }
        assertTrue(reads.recoveryContestedNames().isEmpty())
        assertTrue(reads.recoveryContenders("oxford", asker).map.isEmpty())
        assertEquals("""["dash","\\0xf0rd"]""", source.indexValuesJson)
        source.result = { """{"contenders":[{}]}""" }
        assertTrue(runCatching { reads.recoveryContenders("oxford", asker) }.isFailure)
        source.result = { error("unknown quorum") }
        assertTrue(runCatching { reads.recoveryContestedNames() }.isFailure)
        assertTrue(runCatching { reads.recoveryContenders("oxford", asker) }.isFailure)
    }

    private fun contenderId(index: Int) = Identifier.from(ByteArray(32) { index.toByte() })

    /** The identity a recovery read asks about; none of the fixtures' contenders. */
    private val asker = Identifier.from(ByteArray(32) { 0x7f })

    private fun voteState(size: Int, winnerJson: String? = null): String {
        val rows = (1..size).joinToString(",") { index ->
            """{"identity_id":"${contenderId(index)}","vote_count":1}"""
        }
        val outcome = winnerJson?.let { ""","winner_info":$it""" }.orEmpty()
        return """{"contenders":[$rows]$outcome}"""
    }

    @Test
    fun recoveryRejectsAFullActivePageEvenWhenEveryContenderIsValid() {
        val source = FakeSource { voteState(99) }
        val reads = queries(source)
        assertEquals(99, runBlocking { reads.recoveryContenders("alice", asker) }.map.size)
        assertEquals(100, source.count)

        source.result = { voteState(100) }
        assertThrows(IllegalStateException::class.java) { runBlocking { reads.recoveryContenders("alice", asker) } }
        assertEquals(100, source.count)
        // The display path can still show the same 100 distinct, valid rows.
        assertEquals(100, reads.getVoteContendersOrNull("alice")!!.map.size)
        assertEquals(0, source.count)
    }

    /**
     * A full page may be cut short, so it cannot say an identity is NOT a contender. It can say
     * one IS: the identity is right there. Rejecting the page anyway kept an identity that
     * contends for a name with a hundred or more requests from ever being recognised as a
     * contender, so its name retry and its verification link could not complete.
     */
    @Test
    fun aFullActivePage_answersForAnIdentityItHolds_andStaysUnknownForOneItDoesNot() {
        val source = FakeSource { voteState(100) }
        val reads = queries(source)

        val held = contenderId(42)
        val found = runBlocking { reads.recoveryContenders("alice", held) }
        assertEquals(100, found.map.size)
        assertTrue(found.map.containsKey(held))

        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { reads.recoveryContenders("alice", contenderId(101)) }
        }
        assertTrue(failure.message.orEmpty().startsWith(VOTE_STATE_UNAVAILABLE))
    }

    /**
     * The retry screens recognise an unreadable vote state by how its error begins. An SDK error
     * that escaped with its own message ("NetworkError…") was not recognised, and the home tile
     * asked the owner of a registered request for another name.
     */
    @Test
    fun aRecoveryReadTheSdkFails_isReportedAsUnavailable_withTheCauseKept() {
        val reads = queries(FakeSource { throw RuntimeException("NetworkError: unknown quorum") })

        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { reads.recoveryContenders("alice", asker) }
        }

        assertTrue(failure.message, failure.message.orEmpty().startsWith(VOTE_STATE_UNAVAILABLE))
        // The coroutine machinery may hand back a copy of the exception, so compare what it says.
        assertTrue(failure.cause is RuntimeException)
        assertEquals("NetworkError: unknown quorum", failure.cause?.message)
    }

    @Test
    fun aCancelledRecoveryRead_staysACancellation() {
        val reads = queries(FakeSource { throw CancellationException("stopped") })

        assertThrows(CancellationException::class.java) {
            runBlocking { reads.recoveryContenders("alice", asker) }
        }
    }

    @Test
    fun recoveryAcceptsFinalizedContestsAtAndBeyondThePageLimit() = runBlocking {
        val winner = contenderId(101)
        val source = FakeSource { voteState(101, """{"type":"WonByIdentity","identity_id":"$winner"}""") }
        val reads = queries(source)
        val completed = reads.recoveryContenders("alice", asker)
        assertEquals(100, source.count)
        assertEquals(101, completed.map.size)
        assertTrue(completed.map.containsKey(winner))
        assertTrue(completed.winner.get().first.isWinner(winner))

        source.result = { voteState(100, "\"Locked\"") }
        val locked = reads.recoveryContenders("alice", asker)
        assertEquals(100, locked.map.size)
        assertTrue(locked.winner.get().first.isLocked)

        source.result = { voteState(100, "\"NoWinner\"") }
        assertTrue(reads.recoveryContenders("alice", asker).winner.get().first.noWinner)
    }

    @Test
    fun finalizationDoesNotExcuseMalformedOrDuplicateContenders() {
        val row = """{"identity_id":"$identityId"}"""
        for (extra in listOf("{}", row)) {
            val source = FakeSource { """{"winner_info":"Locked","contenders":[$row,$extra]}""" }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { queries(source).recoveryContenders("alice", asker) }
            }
        }
    }

    private fun queries(
        source: SdkVotingSource,
        contractId: Identifier? = Identifier.from(dpnsContractId),
        timeoutMs: Long = SDK_VOTE_STATE_READ_TIMEOUT_MS
    ) = SdkVotingQueries(source, { contractId }, timeoutMs)

    @Test
    fun aDocumentTheSdkDidNotDecode_makesTheVoteStateUnknown() {
        // The contender's request is on record but its label could not be read. Mapping it as
        // "no label" would make the callers treat the contender's poll as finished.
        val undecoded = """{"contenders":[{"identity_id":"$identityId","vote_count":4,"document":"ee"}]}"""
        assertNull(SdkVotingMapping.contendersFromVoteStateJson(undecoded))
        assertNull(queries(FakeSource(result = { undecoded })).getVoteContendersOrNull("alice"))
    }

    @Test
    fun aDocumentWithoutACreationTime_keepsItsLabel() {
        val json = """{"contenders":[{"identity_id":"$identityId","vote_count":4,"document":"ee","label":"Alice"}]}"""
        val contender = SdkVotingMapping.contendersFromVoteStateJson(json)!!.map[Identifier.from(identityId)]!!
        assertEquals("Alice", contender.label)
        assertNull(contender.createdAt)
    }

    @Test
    fun aReadThatRunsPastItsBound_isUnknown_notUncontested() {
        val hanging = object : SdkVotingSource {
            override suspend fun contestedNames(contractId: String, count: Int): String? = awaitCancellation()
            override suspend fun contestedResourceVoteState(
                contractId: String,
                documentTypeName: String,
                indexName: String,
                indexValuesJson: String,
                resultType: Int,
                allowIncludeLockedAndAbstaining: Boolean,
                count: Int
            ): String? = awaitCancellation()
        }
        val reads = queries(hanging, timeoutMs = 50)

        // Null, never the empty result that means "nobody contests this name".
        assertNull(reads.getVoteContendersOrNull("alice"))
        assertThrows(IllegalStateException::class.java) { runBlocking { reads.recoveryContenders("alice", asker) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { reads.recoveryContestedNames() } }
    }

    @Test
    fun theDefaultBound_isTheNoFallbackOne() {
        assertEquals(SDK_IDENTITY_READ_TIMEOUT_MS, SDK_VOTE_STATE_READ_TIMEOUT_MS)
        assertTrue(SDK_VOTE_STATE_READ_TIMEOUT_MS > SDK_PLATFORM_QUERY_TIMEOUT_MS)
    }

    @Test
    fun missingContractId_returnsNull_asUnknown() {
        val source = FakeSource(result = { """{"contenders":[]}""" })
        assertNull(queries(source, contractId = null).getVoteContendersOrNull("alice"))
        assertEquals(0, source.calls)
    }

    @Test
    fun activeContest_mapsResult_andQueriesWithDashjParity() {
        val source = FakeSource(
            result = {
                """{"abstain_vote_tally":0,"lock_vote_tally":2,
                    "contenders":[{"identity_id":"$identityId","vote_count":4,"document":"ee","label":"alice","created_at":1760140800000}]}"""
            }
        )

        val contenders = queries(source).getVoteContendersOrNull("Alice")

        assertNotNull(contenders)
        assertEquals(1, contenders!!.map.size)
        assertEquals(4, contenders.map[Identifier.from(identityId)]!!.votes)
        assertEquals(2, contenders.lockVoteTally)
        // Query parity with dashj Names.getVoteContenders(normalized):
        assertEquals(dpnsContractId, source.contractId)
        assertEquals("domain", source.documentTypeName)
        assertEquals("parentNameAndLabel", source.indexName)
        // DpnsNames.normalizeLabel maps o→0 and i/l→1 after lowercasing.
        assertEquals("""["dash","a11ce"]""", source.indexValuesJson)
        assertEquals(2, source.resultType) // documents + vote tally
        assertEquals(true, source.allowInclude)
        assertEquals(0, source.count)
    }

    @Test
    fun noContenders_nullPayload_returnsEmptyContenders_likeDashj() {
        val source = FakeSource(result = { null })

        val contenders = queries(source).getVoteContendersOrNull("alice")

        assertNotNull(contenders)
        assertTrue(contenders!!.isEmpty())
        assertTrue(contenders.map.isEmpty())
        assertTrue(contenders.winner.isEmpty)
        assertEquals(0, contenders.lockVoteTally)
    }

    @Test
    fun sdkFailure_returnsNull_asUnknown() {
        val failing = FakeSource(result = { throw DashSdkError.NetworkError("no quorum") })
        assertNull(queries(failing).getVoteContendersOrNull("alice"))

        val malformed = FakeSource(result = { "garbage{" })
        assertNull(queries(malformed).getVoteContendersOrNull("alice"))
    }

    @Test
    fun earliestRequestTime_isTheFirstRequestAmongAllContenders() {
        fun contender(index: Int, createdAt: Long?) =
            contenderId(index) to VoteContender(contenderId(index), votes = 0, label = "alice", createdAt = createdAt)

        // The poll started with the first request, whoever made it: a later joiner's own
        // request time is not when voting began.
        val poll = VoteContenders(
            Optional.empty(),
            mapOf(contender(1, 2_000L), contender(2, 1_000L), contender(3, 3_000L)),
            0,
            0
        )
        assertEquals(1_000L, poll.earliestRequestTime())

        // A missing or non-positive time never wins: it would read as the Unix epoch.
        val partlyUnreadable = VoteContenders(
            Optional.empty(),
            mapOf(contender(1, null), contender(2, 0L), contender(3, 3_000L)),
            0,
            0
        )
        assertEquals(3_000L, partlyUnreadable.earliestRequestTime())

        val noUsableTime = VoteContenders(Optional.empty(), mapOf(contender(1, null), contender(2, 0L)), 0, 0)
        assertNull(noUsableTime.earliestRequestTime())
        assertNull(SdkVotingMapping.emptyContenders().earliestRequestTime())
    }
}
