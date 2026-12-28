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

package de.schildbach.wallet.ui.dashpay.work

import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The `username_votes` row written for an accepted vote ([usernameVoteOf]). The columns must
 * read as the rows written before the wallet owned the vote types: the vote counts and the
 * "already voted" checks read them back.
 */
class UsernameVoteRecordTest {

    private val contender = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"

    private fun recordOf(choice: UsernameVoteChoice) = usernameVoteOf(CastVoteResult("a11ce", choice, null))

    @Test
    fun aVoteForAContender_recordsTheContender_asAnApproval() {
        val vote = recordOf(UsernameVoteChoice.TowardsIdentity(contender))

        assertEquals("a11ce", vote.username)
        assertEquals(contender, vote.identity)
        assertEquals(UsernameVote.APPROVE, vote.type)
    }

    @Test
    fun anAbstainAndALock_nameNoContender_asTheOlderRowsDo() {
        val abstain = recordOf(UsernameVoteChoice.Abstain)
        val lock = recordOf(UsernameVoteChoice.Lock)

        assertEquals(UsernameVote.ABSTAIN, abstain.type)
        assertEquals(UsernameVote.LOCK, lock.type)
        // the text "null", not an empty string: what the legacy code stored for these
        assertEquals("null", abstain.identity)
        assertEquals("null", lock.identity)
    }

    // ── Votes Platform reports as already cast ([alreadyCastVotesToRecord]) ──

    private val approval = UsernameVoteChoice.TowardsIdentity(contender)
    private fun alreadyCast(label: String, choice: UsernameVoteChoice) =
        CastVoteResult(label, choice, Exception("Masternode vote is already present")) to VoteFailureVerdict.ALREADY_CAST

    private fun owedFor(
        vararg outcomes: Pair<CastVoteResult, VoteFailureVerdict?>,
        latest: Map<String, UsernameVote> = emptyMap()
    ): List<UsernameVote> = runBlocking {
        alreadyCastVotesToRecord(outcomes.map { it.first }, outcomes.map { it.second }) { latest[it] }
    }

    @Test
    fun anAlreadyCastVote_withNoLocalRecord_isRecorded() {
        // The vote landed while its result came back unconfirmed, or its batch was cancelled
        // before the rows were written: the retry is the first time the wallet learns of it.
        val owed = owedFor(alreadyCast("a11ce", approval))

        assertEquals(1, owed.size)
        assertEquals("a11ce", owed[0].username)
        assertEquals(contender, owed[0].identity)
        assertEquals(UsernameVote.APPROVE, owed[0].type)
    }

    @Test
    fun anAlreadyCastVote_whoseLatestRecordIsTheSameChoice_isNotRecordedAgain() {
        // A second row would use up one of the masternode's five votes that Platform never counted.
        val owed = owedFor(
            alreadyCast("a11ce", approval),
            alreadyCast("b0b", UsernameVoteChoice.Lock),
            latest = mapOf(
                "a11ce" to UsernameVote("a11ce", contender, UsernameVote.APPROVE),
                "b0b" to UsernameVote("b0b", NO_CONTENDER, UsernameVote.LOCK)
            )
        )

        assertTrue(owed.isEmpty())
    }

    @Test
    fun anAlreadyCastVote_whoseLatestRecordIsAnotherChoice_isRecorded() {
        val otherContender = "8pGrGDELhfF1p1Xp5YBqd5gz5bF2nXnmqGUQSDnPeM3E"
        val owed = owedFor(
            alreadyCast("a11ce", approval),
            alreadyCast("b0b", UsernameVoteChoice.Abstain),
            latest = mapOf(
                // an approval, but of another contender
                "a11ce" to UsernameVote("a11ce", otherContender, UsernameVote.APPROVE),
                "b0b" to UsernameVote("b0b", NO_CONTENDER, UsernameVote.LOCK)
            )
        )

        assertEquals(listOf("a11ce" to contender, "b0b" to NO_CONTENDER), owed.map { it.username to it.identity })
        assertEquals(listOf(UsernameVote.APPROVE, UsernameVote.ABSTAIN), owed.map { it.type })
    }

    // One masternode's vote was there already and another's landed now: the retry of a vote the
    // first took and the second failed. Both orders, since the results come one per masternode.
    private val partlyCastBefore = listOf(
        listOf(alreadyCast("a11ce", approval), CastVoteResult("a11ce", approval, null) to null),
        listOf(CastVoteResult("a11ce", approval, null) to null, alreadyCast("a11ce", approval))
    )

    @Test
    fun aVoteOneMasternodeHeldAndAnotherAcceptsNow_isNotANewVote() {
        // Written as a new vote it would be a second row for the vote the first run recorded.
        partlyCastBefore.forEach { outcomes ->
            assertTrue(newVotesToRecord(outcomes.map { it.first }, outcomes.map { it.second }).isEmpty())
        }
    }

    @Test
    fun aVoteOneMasternodeHeldAndAnotherAcceptsNow_isRecordedOnlyWhenTheTableLacksIt() {
        partlyCastBefore.forEach { outcomes ->
            val recorded = owedFor(
                *outcomes.toTypedArray(),
                latest = mapOf("a11ce" to UsernameVote("a11ce", contender, UsernameVote.APPROVE))
            )
            val unrecorded = owedFor(*outcomes.toTypedArray())

            assertTrue("the first run wrote the row", recorded.isEmpty())
            assertEquals(listOf("a11ce" to contender), unrecorded.map { it.username to it.identity })
        }
    }

    @Test
    fun aVoteNoMasternodeHeldBefore_isANewVote_oneRowPerName() {
        val accepted = { label: String, choice: UsernameVoteChoice -> CastVoteResult(label, choice, null) }
        val results = listOf(
            accepted("a11ce", approval),
            accepted("b0b", UsernameVoteChoice.Lock),
            // the second masternode of the same key
            accepted("a11ce", approval),
            CastVoteResult("b0b", UsernameVoteChoice.Lock, Exception("failed"))
        )

        val owed = newVotesToRecord(results, listOf(null, null, null, VoteFailureVerdict.FAILED))

        assertEquals(listOf("a11ce" to UsernameVote.APPROVE, "b0b" to UsernameVote.LOCK), owed.map { it.username to it.type })
        // and nothing more from the already-cast rule
        val reconciled = runBlocking {
            alreadyCastVotesToRecord(results, listOf(null, null, null, VoteFailureVerdict.FAILED)) {
                fail("the table is not read for a batch with no already-cast vote")
                null
            }
        }
        assertTrue(reconciled.isEmpty())
    }

    @Test
    fun aNameWithNoAcceptedVote_isNotANewVote() {
        val outcomes = listOf(
            alreadyCast("a11ce", approval),
            CastVoteResult("b0b", UsernameVoteChoice.Lock, Exception("failed")) to VoteFailureVerdict.FAILED
        )

        assertTrue(newVotesToRecord(outcomes.map { it.first }, outcomes.map { it.second }).isEmpty())
    }

    @Test
    fun twoMasternodesWithTheSameVoteAlreadyCast_oweOneRecord() {
        val owed = owedFor(alreadyCast("a11ce", approval), alreadyCast("a11ce", approval))

        assertEquals(1, owed.size)
    }

    @Test
    fun aVoteThatFailed_owesNoRecord() {
        // Only "already present" proves the vote stands. An unconfirmed result proves nothing.
        val failed = { verdict: VoteFailureVerdict ->
            CastVoteResult("a11ce", approval, Exception("failed")) to verdict
        }

        val owed = owedFor(
            failed(VoteFailureVerdict.OUTCOME_UNCONFIRMED),
            failed(VoteFailureVerdict.VOTE_LIMIT_REACHED),
            failed(VoteFailureVerdict.FAILED)
        )

        assertTrue(owed.isEmpty())
    }
}
