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
        assertNull(contenders.outcome)
        assertFalse(contenders.isFinished)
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

        assertTrue(contenders.isFinished)
        assertEquals(VoteOutcome.WonBy(Identifier.from(identityId)), contenders.outcome)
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

        assertTrue(contenders.isFinished)
        assertEquals(VoteOutcome.Locked, contenders.outcome)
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

        assertTrue(contenders.isFinished)
        assertEquals(VoteOutcome.NoWinner, contenders.outcome)
        // Missing tallies (result type without them) default to 0.
        assertEquals(0, contenders.abstainVoteTally)
        assertEquals(0, contenders.lockVoteTally)
    }

    @Test
    fun voteStateJson_everyWinnerInfoShape_mapsToItsOutcome() {
        val outcomes = mapOf(
            "\"NoWinner\"" to VoteOutcome.NoWinner,
            "\"Locked\"" to VoteOutcome.Locked,
            """{"type":"WonByIdentity","identity_id":"$identityId"}""" to
                VoteOutcome.WonBy(Identifier.from(identityId))
        )
        for ((winnerInfo, outcome) in outcomes) {
            val contenders = SdkVotingMapping.contendersFromVoteStateJson(voteState(1, winnerInfo))
            assertNotNull(winnerInfo, contenders)
            assertEquals(winnerInfo, outcome, contenders?.outcome)
        }

        // Absent: masternodes are still voting.
        val open = SdkVotingMapping.contendersFromVoteStateJson(voteState(1))
        assertNotNull(open)
        assertNull(open?.outcome)

        // Not recognised: the whole answer is unknown, never a poll that is still open.
        val unrecognised = listOf(
            "null",
            "7",
            "\"SomethingNew\"",
            """{"type":"SomethingNew","identity_id":"$identityId"}""",
            """{"type":"WonByIdentity"}""",
            """{"type":"WonByIdentity","identity_id":"not-an-identity-id"}"""
        )
        for (winnerInfo in unrecognised) {
            assertNull(winnerInfo, SdkVotingMapping.contendersFromVoteStateJson(voteState(1, winnerInfo)))
        }
    }

    @Test
    fun isWonBy_isTrueOnlyForTheWinningIdentity() {
        val winner = Identifier.from(identityId)

        assertTrue(VoteOutcome.WonBy(winner).isWonBy(Identifier.from(identityId)))
        assertFalse(VoteOutcome.WonBy(winner).isWonBy(Identifier.from(otherIdentityId)))
        assertFalse(VoteOutcome.Locked.isWonBy(winner))
        assertFalse(VoteOutcome.NoWinner.isWonBy(winner))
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

        /**
         * The polls a node holds, as (end date, poll JSON) groups in end-date order. A request is
         * answered as a node answers it: the groups in the asked range, cut once the limit is
         * used up, even in the middle of a group. An end date with no poll uses one unit of the
         * limit and returns no group, as the node's end-date index does. [pageCap] lowers the
         * limit the node applies.
         */
        var polls: List<Pair<Long, List<String>>> = emptyList()
        var pageCap: Int = Int.MAX_VALUE

        /** When set, every request gets this answer instead. */
        var pollAnswer: (() -> String?)? = null
        val pollRequests = mutableListOf<PollRequest>()

        override suspend fun votePollsByEndDate(
            startTimeMs: Long,
            startTimeIncluded: Boolean,
            endTimeMs: Long,
            limit: Int
        ): String? {
            pollRequests += PollRequest(startTimeMs, startTimeIncluded, endTimeMs, limit)
            pollAnswer?.let { return it() }
            var left = minOf(limit, pageCap)
            val groups = mutableListOf<String>()
            for ((timestamp, group) in polls) {
                val afterStart = if (startTimeIncluded) timestamp >= startTimeMs else timestamp > startTimeMs
                if (!afterStart || timestamp > endTimeMs || left == 0) continue
                if (group.isEmpty()) {
                    left -= 1
                    continue
                }
                val taken = group.take(left)
                left -= taken.size
                groups += group(timestamp, *taken.toTypedArray())
            }
            return if (groups.isEmpty()) null else page(*groups.toTypedArray())
        }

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
        assertEquals(VoteOutcome.WonBy(winner), completed.outcome)

        source.result = { voteState(100, "\"Locked\"") }
        val locked = reads.recoveryContenders("alice", asker)
        assertEquals(100, locked.map.size)
        assertEquals(VoteOutcome.Locked, locked.outcome)

        source.result = { voteState(100, "\"NoWinner\"") }
        assertEquals(VoteOutcome.NoWinner, reads.recoveryContenders("alice", asker).outcome)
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
            override suspend fun votePollsByEndDate(
                startTimeMs: Long,
                startTimeIncluded: Boolean,
                endTimeMs: Long,
                limit: Int
            ): String? = awaitCancellation()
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
        // Null, never the empty list that means "no poll is open".
        assertNull(runBlocking { reads.openVotePollsOrNull(PERIOD, NOW) })
    }

    // ── Open vote polls ──────────────────────────────────────────────────

    private fun dpnsPoll(label: String, parent: String = "dash", contract: String = dpnsContractId) =
        """{"${'$'}type":"contestedDocumentResourceVotePoll","contractId":"$contract",""" +
            """"documentTypeName":"domain","indexName":"parentNameAndLabel","indexValues":["$parent","$label"]}"""

    @Test
    fun votePollGroups_keepOnlyDpnsUsernameContests() {
        val yesNo = """{"${'$'}type":"yesNoVotePoll","purpose":{"${'$'}type":"decisionProposal","documentId":"x"}}"""
        val groups = SdkVotingMapping.votePollGroupsFromJson(
            page(
                group(NOW + 10, dpnsPoll("a11ce"), yesNo, dpnsPoll("b0b", contract = otherIdentityId)),
                group(NOW + 20, dpnsPoll("0xf0rd"), dpnsPoll("sub", parent = "other"))
            ),
            dpnsContractId
        )!!

        assertEquals(listOf(NOW + 10, NOW + 20), groups.map { it.timestamp })
        // Every poll counts towards the page size, whatever its kind.
        assertEquals(listOf(3, 2), groups.map { it.pollCount })
        // A label starting with 0x arrives as stored: this payload is the poll's own JSON and
        // does not carry the \0x escape of the contested-resources answer.
        assertEquals(listOf(listOf("a11ce"), listOf("0xf0rd")), groups.map { it.dpnsLabels })
    }

    @Test
    fun votePollGroups_malformedIsUnknown_neverAShorterList() {
        val badLabel = """{"${'$'}type":"contestedDocumentResourceVotePoll","contractId":"$dpnsContractId",""" +
            """"documentTypeName":"domain","indexName":"parentNameAndLabel","indexValues":["dash"]}"""
        for (json in listOf(
            "garbage{",
            """{"timestamp":1,"vote_polls":[]}""", // not an array of groups
            """[{"vote_polls":[]}]""", // no end date
            """[{"timestamp":1}]""", // no polls member
            """[{"timestamp":1,"vote_polls":[7]}]""", // a poll that is not an object
            page(group(1, badLabel)) // a DPNS contest whose label cannot be read
        )) {
            assertNull(json, SdkVotingMapping.votePollGroupsFromJson(json, dpnsContractId))
        }
    }

    @Test
    fun openPolls_noPayload_isAnEmptyList_andAsksForTheVotingPeriodWindow() = runBlocking {
        val source = FakeSource()

        assertEquals(OpenVotePolls(emptyList(), complete = true), queries(source).openVotePollsOrNull(PERIOD, NOW))
        assertEquals(listOf(PollRequest(NOW, true, NOW + PERIOD, 100)), source.pollRequests)
    }

    @Test
    fun openPolls_areReadUntilAnEmptyPage_followingTheEndDates() = runBlocking {
        val source = FakeSource().apply {
            polls = listOf(NOW + 10 to listOf(dpnsPoll("a11ce")), NOW + 20 to listOf(dpnsPoll("b0b")))
        }

        assertEquals(
            OpenVotePolls(listOf("a11ce", "b0b"), complete = true),
            queries(source).openVotePollsOrNull(PERIOD, NOW)
        )
        // From the start of the window, then from the last end date reached (it may have been
        // cut short), then past it once it was read whole. Only the empty page ends the list.
        assertEquals(
            listOf(NOW to true, NOW + 20 to true, NOW + 20 to false),
            source.pollRequests.map { it.startTimeMs to it.startTimeIncluded }
        )
    }

    @Test
    fun openPolls_aPageShorterThanTheLimit_isNotTheEndOfTheList() = runBlocking {
        // Platform's limit also counts end dates that hold no poll, so a page can come back with
        // fewer polls than asked for while more follow. Here every page holds at most two.
        val source = FakeSource().apply {
            pageCap = 2
            polls = listOf(
                NOW + 10 to listOf(dpnsPoll("one")),
                NOW + 20 to listOf(dpnsPoll("two")),
                NOW + 30 to listOf(dpnsPoll("three")),
                NOW + 40 to listOf(dpnsPoll("four")),
                NOW + 50 to listOf(dpnsPoll("five"))
            )
        }

        assertEquals(
            OpenVotePolls(listOf("one", "two", "three", "four", "five"), complete = true),
            queries(source).openVotePollsOrNull(PERIOD, NOW)
        )
    }

    @Test
    fun openPolls_emptyEndDatesThatUseUpThePage_doNotEndTheList() = runBlocking {
        // 99 end dates with no poll come first. They use up 99 of the 100 the node allows, so
        // the first page holds one poll although two more follow.
        val source = FakeSource().apply {
            polls = List(99) { (NOW + 1 + it) to emptyList<String>() } + listOf(
                NOW + 200 to listOf(dpnsPoll("first")),
                NOW + 300 to listOf(dpnsPoll("second")),
                NOW + 400 to listOf(dpnsPoll("third"))
            )
        }

        assertEquals(
            OpenVotePolls(listOf("first", "second", "third"), complete = true),
            queries(source).openVotePollsOrNull(PERIOD, NOW)
        )
    }

    @Test
    fun openPolls_anEndDateCutByTheLimit_isReadAgainFromItsStart_withoutDuplicates() = runBlocking {
        // 100 polls fit a page: 99 end at +10, so the page stops inside the +20 group of two.
        val source = FakeSource().apply {
            polls = listOf(
                NOW + 10 to List(99) { dpnsPoll("name$it") },
                NOW + 20 to listOf(dpnsPoll("cut-short-1"), dpnsPoll("cut-short-2"))
            )
        }

        val polls = queries(source).openVotePollsOrNull(PERIOD, NOW)!!

        assertTrue(polls.complete)
        assertEquals(101, polls.names.size)
        assertEquals(listOf("cut-short-1", "cut-short-2"), polls.names.takeLast(2))
    }

    @Test
    fun openPolls_endingExactlyAtTheEndOfTheWindow_areIncluded_andNothingIsAskedPastIt() = runBlocking {
        val source = FakeSource().apply { polls = listOf(NOW + PERIOD to listOf(dpnsPoll("last"))) }

        assertEquals(OpenVotePolls(listOf("last"), complete = true), queries(source).openVotePollsOrNull(PERIOD, NOW))
        // A range that starts past its own end is refused by the node, so it is never asked.
        assertEquals(
            listOf(NOW to true, NOW + PERIOD to true),
            source.pollRequests.map { it.startTimeMs to it.startTimeIncluded }
        )
    }

    @Test
    fun openPolls_oneEndDateFillingAPage_isIncomplete_andTheLaterEndDatesAreStillListed() = runBlocking {
        // 150 polls end at the same moment. The node gives 100 of them and cannot be asked for
        // the other 50. That lasts as long as the polls do, so it must not stop the listing: the
        // 100 are kept, the polls ending later are still read, and the result says it is partial.
        val source = FakeSource().apply {
            polls = listOf(
                NOW + 10 to List(150) { dpnsPoll("crowd$it") },
                NOW + 20 to listOf(dpnsPoll("later"))
            )
        }

        val polls = queries(source).openVotePollsOrNull(PERIOD, NOW)!!

        assertFalse(polls.complete)
        assertEquals(List(100) { "crowd$it" } + "later", polls.names)
        // The full end date is asked for once, then the listing goes on past it.
        assertEquals(
            listOf(NOW to true, NOW + 10 to false, NOW + 20 to true, NOW + 20 to false),
            source.pollRequests.map { it.startTimeMs to it.startTimeIncluded }
        )
    }

    @Test
    fun openPolls_aFullEndDateReachedMidPage_isIncompleteToo() = runBlocking {
        // The first page ends inside the crowded end date, so that date is read again from its
        // start and then fills a page on its own.
        val source = FakeSource().apply {
            polls = listOf(
                NOW + 5 to List(30) { dpnsPoll("early$it") },
                NOW + 10 to List(150) { dpnsPoll("crowd$it") }
            )
        }

        val polls = queries(source).openVotePollsOrNull(PERIOD, NOW)!!

        assertFalse(polls.complete)
        assertEquals(List(30) { "early$it" } + List(100) { "crowd$it" }, polls.names)
    }

    @Test
    fun openPolls_aFullEndDateAtTheEndOfTheWindow_isIncomplete_andNothingIsAskedPastIt() = runBlocking {
        val source = FakeSource().apply { polls = listOf(NOW + PERIOD to List(100) { dpnsPoll("crowd$it") }) }

        val polls = queries(source).openVotePollsOrNull(PERIOD, NOW)!!

        assertFalse(polls.complete)
        assertEquals(100, polls.names.size)
        assertEquals(1, source.pollRequests.size)
    }

    @Test
    fun openPolls_failureOrMalformedPage_isUnknown() = runBlocking {
        val malformed = FakeSource().apply { pollAnswer = { "garbage{" } }
        assertNull(queries(malformed).openVotePollsOrNull(PERIOD, NOW))

        val failing = FakeSource().apply { pollAnswer = { throw DashSdkError.NetworkError("no quorum") } }
        assertNull(queries(failing).openVotePollsOrNull(PERIOD, NOW))

        // A later page that fails makes the whole list unknown, not a shorter list.
        var requests = 0
        val failsLater = FakeSource().apply {
            pollAnswer = {
                requests++
                if (requests == 1) page(group(NOW + 10, dpnsPoll("a11ce"))) else throw DashSdkError.NetworkError("no quorum")
            }
        }
        assertNull(queries(failsLater).openVotePollsOrNull(PERIOD, NOW))

        assertNull(queries(FakeSource(), contractId = null).openVotePollsOrNull(PERIOD, NOW))
    }

    /** One `votePollsByEndDate` request, as the adapter sent it. */
    private data class PollRequest(
        val startTimeMs: Long,
        val startTimeIncluded: Boolean,
        val endTimeMs: Long,
        val limit: Int
    )

    private companion object {
        const val NOW = 1_760_000_000_000L
        const val PERIOD = 90 * 60_000L

        fun group(timestamp: Long, vararg polls: String) =
            """{"timestamp":$timestamp,"vote_polls":[${polls.joinToString(",")}]}"""

        fun page(vararg groups: String) = groups.joinToString(",", "[", "]")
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
        assertNull(contenders.outcome)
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
            outcome = null,
            mapOf(contender(1, 2_000L), contender(2, 1_000L), contender(3, 3_000L)),
            0,
            0
        )
        assertEquals(1_000L, poll.earliestRequestTime())

        // A missing or non-positive time never wins: it would read as the Unix epoch.
        val partlyUnreadable = VoteContenders(
            outcome = null,
            mapOf(contender(1, null), contender(2, 0L), contender(3, 3_000L)),
            0,
            0
        )
        assertEquals(3_000L, partlyUnreadable.earliestRequestTime())

        val noUsableTime = VoteContenders(outcome = null, mapOf(contender(1, null), contender(2, 0L)), 0, 0)
        assertNull(noUsableTime.earliestRequestTime())
        assertNull(SdkVotingMapping.emptyContenders().earliestRequestTime())
    }
}
