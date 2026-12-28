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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package de.schildbach.wallet.ui.dashpay.work

import android.app.Application
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import de.schildbach.wallet.database.dao.UsernameVoteDao
import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.PlatformBroadcastService
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import de.schildbach.wallet.service.work.BaseWorker
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dash.wallet.common.services.analytics.AnalyticsService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class VoteFailureOutputTest {
    @Test
    fun `terminal error survives worker serialization and operation conversion`() {
        val reason = "Masternode already voted 5 times, they can only vote 5 times"
        val output = failedOutput(Exception("Protocol error", Exception(reason)))
        assertEquals("Protocol error | $reason", BaseWorker.extractError(output))
        assertArrayEquals(arrayOf("a1ice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS))
        assertArrayEquals(arrayOf("Alice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS))
        assertArrayEquals(
            arrayOf("Abstain"),
            output.getStringArray(BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES)
        )
        assertTrue(output.getBoolean(BroadcastUsernameVotesWorker.KEY_QUICK_VOTING, false))

        val info = mockk<WorkInfo> {
            every { state } returns WorkInfo.State.FAILED
            every { outputData } returns output
        }
        val resource = BroadcastUsernameVotesOperation.convertState(info)
        assertEquals(Status.ERROR, resource.status)
        assertEquals("Protocol error | $reason", resource.message)
        assertSame(info, resource.data)
    }

    @Test
    fun `large SDK error is bounded before Data serialization`() {
        val reason = "Transport error: " + "x".repeat(20_000)
        assertEquals(reason.take(1024), BaseWorker.extractError(failedOutput(Exception(reason))))
    }

    @Test
    fun `message-less error has a nonempty fallback`() {
        assertEquals("Unknown error - IllegalStateException", BaseWorker.extractError(failedOutput(IllegalStateException())))
    }

    @Test
    fun `fresh and already-cast votes preserve submitted names and choices in order`() {
        val result = runWorker(listOf(
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
            CastVoteResult("bob", UsernameVoteChoice.Lock, null),
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
            CastVoteResult("bob", UsernameVoteChoice.Lock, null)
        ), arrayOf("a1ice", "bob"), arrayOf("Alice", "Bob"),
            arrayOf("Abstain", "Lock"))
        assertTrue(result is ListenableWorker.Result.Success)
        val output = (result as ListenableWorker.Result.Success).outputData
        assertArrayEquals(arrayOf("a1ice", "bob"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS))
        assertArrayEquals(arrayOf("Alice", "Bob"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS))
        assertArrayEquals(arrayOf("Abstain", "Lock"),
            output.getStringArray(BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES))
    }

    @Test
    fun `already-cast and terminal failure reports terminal reason in either order`() {
        val reason = "Masternode can only vote 5 times"
        val results = listOf(
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception(reason))
        )
        listOf(results, results.reversed()).forEach { batch ->
            val result = runWorker(batch)
            assertTrue(result is ListenableWorker.Result.Failure)
            val output = (result as ListenableWorker.Result.Failure).outputData
            val info = mockk<WorkInfo> {
                every { state } returns WorkInfo.State.FAILED
                every { outputData } returns output
            }
            val resource = BroadcastUsernameVotesOperation.convertState(info)
            assertEquals(Status.ERROR, resource.status)
            assertEquals(reason, resource.message)
        }
    }

    @Test
    fun `a fresh success does not bury a terminal failure in the same batch`() {
        // The batch the old middle branch missed: it only fired on successCount == 0, so
        // one landed vote was enough to send a vote-limit failure down the success path.
        // convertState then reported Resource.success, UsernameRequestsFragment showed
        // the success indicator and dropped its observer, and the error reached only the
        // log. A quick-vote where Alice lands and Bob is out of votes must still tell the
        // user about Bob.
        val reason = "Masternode with id: Cmb already voted 5 times and is trying to " +
            "vote again, they can only vote 5 times"
        val result = runWorker(listOf(
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception(reason)),
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null)
        ))
        assertTrue(result is ListenableWorker.Result.Failure)
        val output = (result as ListenableWorker.Result.Failure).outputData

        // The terminal reason reaches observers, not just logcat.
        val info = mockk<WorkInfo> {
            every { state } returns WorkInfo.State.FAILED
            every { outputData } returns output
        }
        val resource = BroadcastUsernameVotesOperation.convertState(info)
        assertEquals(Status.ERROR, resource.status)
        assertEquals(reason, resource.message)

        // ...and the votes that DID land are still described in the output, so the UI can
        // name what it is reporting on. The rows themselves were persisted before this
        // branch ran and are unaffected by the Result type.
        assertArrayEquals(arrayOf("a1ice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS))
        assertArrayEquals(arrayOf("Alice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS))
        assertArrayEquals(
            arrayOf("Abstain"),
            output.getStringArray(BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES)
        )
    }

    @Test
    fun `a batch with no terminal failure is still a success`() {
        // The complement of the test above: already-cast results are not terminal, so a
        // mix of landed and already-cast votes must NOT be downgraded to a failure.
        val result = runWorker(listOf(
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
            CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null)
        ))
        assertTrue(result is ListenableWorker.Result.Success)
    }

    @Test
    fun `an unconfirmed vote is a failure even when its diagnostic says already present`() {
        // The SDK could not confirm the vote and its message is only a diagnostic. Read by its
        // text it would be "already cast": the work would succeed, the screen would show the
        // vote as submitted and stop watching it.
        val unconfirmed = DashSdkError.StateTransitionResultUnconfirmed("Masternode vote is already present")
        val result = runWorker(listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, unconfirmed)))

        assertTrue(result is ListenableWorker.Result.Failure)
    }

    @Test
    fun `all already-cast votes still reconcile as success`() {
        val result = runWorker(listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present"))))
        assertTrue(result is ListenableWorker.Result.Success)
    }

    @Test
    fun `an empty broadcast result for a real submission is a failure, not a silent success`() {
        // broadcastUsernameVotes returns one entry per vote it attempted, so it returns EMPTY
        // for a non-empty submission when no proTxHash matched the voting key. Nothing was
        // broadcast and nothing was confirmed already cast.
        //
        // This only became user-visible once KEY_VOTE_CHOICES started carrying the
        // SUBMITTED choices: it used to be derived from the (empty) results, and
        // showVoteIndicator returns early on an empty list, so the old output happened
        // not to claim success. Now the claim would be explicit.
        val result = runWorker(emptyList())
        assertTrue(result is ListenableWorker.Result.Failure)
        val output = (result as ListenableWorker.Result.Failure).outputData

        val info = mockk<WorkInfo> {
            every { state } returns WorkInfo.State.FAILED
            every { outputData } returns output
        }
        val resource = BroadcastUsernameVotesOperation.convertState(info)
        assertEquals(Status.ERROR, resource.status)
        assertEquals("No masternode was able to broadcast a vote", resource.message)

        // The submitted batch is still described, so the UI can name what failed.
        assertArrayEquals(arrayOf("a1ice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS))
        assertArrayEquals(arrayOf("Alice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS))
    }

    @Test
    fun `analytics records a logical failure as a failure, not a success`() {
        // VOTE_SUCCESS used to fire unconditionally before the result was known, which
        // was harmless only while every non-exception outcome WAS a success. Now that an
        // empty broadcast or a terminal error returns Result.failure, Firebase would have
        // recorded a success for a vote the user saw an error for - and no failure at all,
        // since VOTE_ERROR only fired from the outer catch.
        val analytics = mockk<AnalyticsService>(relaxed = true)
        val result = runWorker(emptyList(), analytics = analytics)

        assertTrue(result is ListenableWorker.Result.Failure)
        verify(exactly = 1) { analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_ERROR, any()) }
        verify(exactly = 0) { analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_SUCCESS, any()) }
    }

    @Test
    fun `analytics still records a success as a success`() {
        // The complement: moving the event must not cost a genuine success its telemetry.
        val analytics = mockk<AnalyticsService>(relaxed = true)
        val result = runWorker(
            listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null)),
            analytics = analytics
        )

        assertTrue(result is ListenableWorker.Result.Success)
        verify(exactly = 1) { analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_SUCCESS, any()) }
        verify(exactly = 0) { analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_ERROR, any()) }
    }

    @Test
    fun `a thrown failure still carries the labels the fragment needs to render it`() {
        // The outer catch used to omit KEY_LABELS while every other path supplied it.
        // UsernameRequestsFragment reads KEY_LABELS for every outcome and dereferences it
        // in the ERROR branch, so a throw inside the try produced a failure the fragment
        // could not render: it threw on the null and logged "error processing vote
        // information" - the very symptom this PR exists to fix, one layer further out.
        val result = runWorker(emptyList(), thrown = IllegalStateException("bad masternode key"))
        assertTrue(result is ListenableWorker.Result.Failure)
        val output = (result as ListenableWorker.Result.Failure).outputData

        assertArrayEquals(arrayOf("Alice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS))
        assertArrayEquals(arrayOf("a1ice"), output.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS))
        assertArrayEquals(
            arrayOf("Abstain"),
            output.getStringArray(BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES)
        )

        val info = mockk<WorkInfo> {
            every { state } returns WorkInfo.State.FAILED
            every { outputData } returns output
        }
        assertEquals(Status.ERROR, BroadcastUsernameVotesOperation.convertState(info).status)
    }

    @Test
    fun `an already-cast vote with no local record is written to the vote table`() {
        // The unconfirmed-then-retried vote: it landed on the first attempt, nothing was
        // recorded, and this run is told "already present".
        val voteDao = mockk<UsernameVoteDao>(relaxed = true) {
            coEvery { getVotes("a1ice") } returns emptyList()
        }
        val result = runWorker(
            listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present"))),
            voteDao = voteDao
        )

        assertTrue(result is ListenableWorker.Result.Success)
        coVerify(exactly = 1) {
            voteDao.insert(match { it.username == "a1ice" && it.type == UsernameVote.ABSTAIN && it.identity == "null" })
        }
    }

    @Test
    fun `an already-cast vote the table already records is not written again`() {
        val voteDao = mockk<UsernameVoteDao>(relaxed = true) {
            coEvery { getVotes("a1ice") } returns listOf(
                UsernameVote("a1ice", "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk", UsernameVote.APPROVE),
                UsernameVote("a1ice", "null", UsernameVote.ABSTAIN)
            )
        }
        val result = runWorker(
            listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present"))),
            voteDao = voteDao
        )

        assertTrue(result is ListenableWorker.Result.Success)
        coVerify(exactly = 0) { voteDao.insert(any()) }
    }

    @Test
    fun `the retry of a vote one masternode took and another failed writes no second row`() {
        // First run: one masternode accepted, the other failed, one row was written. Now the
        // first answers "already present" and the second accepts.
        val voteDao = mockk<UsernameVoteDao>(relaxed = true) {
            coEvery { getVotes("a1ice") } returns listOf(UsernameVote("a1ice", "null", UsernameVote.ABSTAIN))
        }
        val result = runWorker(
            listOf(
                CastVoteResult("a1ice", UsernameVoteChoice.Abstain, Exception("vote is already present")),
                CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null)
            ),
            voteDao = voteDao
        )

        assertTrue(result is ListenableWorker.Result.Success)
        coVerify(exactly = 0) { voteDao.insert(any()) }
    }

    @Test
    fun `a vote every masternode accepts is written once`() {
        val voteDao = mockk<UsernameVoteDao>(relaxed = true)
        runWorker(
            listOf(
                CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null),
                CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null)
            ),
            voteDao = voteDao
        )

        coVerify(exactly = 1) { voteDao.insert(match { it.username == "a1ice" && it.type == UsernameVote.ABSTAIN }) }
    }

    @Test
    fun `an unconfirmed vote writes no record`() {
        val voteDao = mockk<UsernameVoteDao>(relaxed = true)
        val unconfirmed = DashSdkError.StateTransitionResultUnconfirmed("vote is already present")
        runWorker(
            listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, unconfirmed)),
            voteDao = voteDao
        )

        coVerify(exactly = 0) { voteDao.insert(any()) }
    }

    @Test
    fun `a second batch casts nothing until the first has written its rows`() = runBlocking {
        // Two submissions naming the same poll are two works. Interleaved, the second could
        // read the vote table before the first has recorded what it cast.
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val voteDao = mockk<UsernameVoteDao>(relaxed = true) {
            coEvery { insert(any()) } coAnswers {
                events.add("row")
                Unit
            }
        }
        val firstIsCasting = CompletableDeferred<Unit>()
        val firstMayFinish = CompletableDeferred<Unit>()
        val secondIsCasting = CompletableDeferred<Unit>()
        val firstBroadcaster = mockk<PlatformBroadcastService> {
            coEvery { broadcastUsernameVotes(any(), any(), any()) } coAnswers {
                events.add("first casts")
                firstIsCasting.complete(Unit)
                firstMayFinish.await()
                listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, null))
            }
        }
        val secondBroadcaster = mockk<PlatformBroadcastService> {
            coEvery { broadcastUsernameVotes(any(), any(), any()) } coAnswers {
                events.add("second casts")
                secondIsCasting.complete(Unit)
                listOf(CastVoteResult("a1ice", UsernameVoteChoice.Lock, null))
            }
        }

        val first = async(Dispatchers.Default) { newWorker(firstBroadcaster, voteDao).doWorkWithBaseProgress() }
        firstIsCasting.await()
        val second = async(Dispatchers.Default) { newWorker(secondBroadcaster, voteDao).doWorkWithBaseProgress() }
        val castWhileTheFirstWasRunning = withTimeoutOrNull(500) { secondIsCasting.await() } != null
        firstMayFinish.complete(Unit)
        first.await()
        second.await()

        assertFalse(castWhileTheFirstWasRunning)
        assertEquals(listOf("first casts", "row", "second casts", "row"), events.toList())
    }

    private fun newWorker(
        broadcaster: PlatformBroadcastService,
        voteDao: UsernameVoteDao,
        input: Data = workDataOf(
            BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS to arrayOf("a1ice"),
            BroadcastUsernameVotesWorker.KEY_LABELS to arrayOf("Alice"),
            BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES to arrayOf("Abstain"),
            BroadcastUsernameVotesWorker.KEY_MASTERNODE_KEYS to emptyArray<String>(),
            BroadcastUsernameVotesWorker.KEY_QUICK_VOTING to true
        ),
        analytics: AnalyticsService = mockk(relaxed = true)
    ): BroadcastUsernameVotesWorker {
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns input
        }
        return BroadcastUsernameVotesWorker(
            RuntimeEnvironment.getApplication(), parameters, analytics, broadcaster,
            mockk(relaxed = true), mockk(relaxed = true), voteDao
        )
    }

    private fun failedOutput(error: Exception): Data {
        val result = runWorker(listOf(CastVoteResult("a1ice", UsernameVoteChoice.Abstain, error)))
        assertTrue(result is ListenableWorker.Result.Failure)
        val output = (result as ListenableWorker.Result.Failure).outputData
        return Data.fromByteArray(output.toByteArray())
    }

    private fun runWorker(
        results: List<CastVoteResult>,
        names: Array<String> = arrayOf("a1ice"),
        labels: Array<String> = arrayOf("Alice"),
        choices: Array<String> = arrayOf("Abstain"),
        analytics: AnalyticsService = mockk(relaxed = true),
        thrown: Exception? = null,
        voteDao: UsernameVoteDao = mockk(relaxed = true)
    ): ListenableWorker.Result = runBlocking {
        val input = workDataOf(
            BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS to names,
            BroadcastUsernameVotesWorker.KEY_LABELS to labels,
            BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES to choices,
            BroadcastUsernameVotesWorker.KEY_MASTERNODE_KEYS to emptyArray<String>(),
            BroadcastUsernameVotesWorker.KEY_QUICK_VOTING to true
        )
        val broadcaster = mockk<PlatformBroadcastService>()
        if (thrown == null) {
            coEvery { broadcaster.broadcastUsernameVotes(any(), any(), any()) } returns
                results
        } else {
            coEvery { broadcaster.broadcastUsernameVotes(any(), any(), any()) } throws thrown
        }
        newWorker(broadcaster, voteDao, input, analytics).doWorkWithBaseProgress()
    }
}
