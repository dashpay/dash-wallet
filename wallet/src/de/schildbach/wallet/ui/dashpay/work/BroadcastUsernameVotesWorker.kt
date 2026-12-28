/*
 * Copyright 2024 Dash Core Group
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

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.dao.UsernameVoteDao
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.service.platform.PlatformBroadcastService
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import de.schildbach.wallet.service.platform.sdk.isSubmissionOutcomeUnconfirmed
import de.schildbach.wallet.service.work.BaseWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bitcoinj.core.DumpedPrivateKey
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.slf4j.LoggerFactory

@HiltWorker
class BroadcastUsernameVotesWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val analytics: AnalyticsService,
    private val platformBroadcastService: PlatformBroadcastService,
    private val platformSyncService: PlatformSyncService,
    private val usernameRequestDao: UsernameRequestDao,
    private val usernameVoteDao: UsernameVoteDao
) : BaseWorker(context, parameters) {
    companion object {
        private val log = LoggerFactory.getLogger(BroadcastUsernameVotesWorker::class.java)

        const val KEY_NORMALIZED_LABELS = "BroadcastUsernameVotesWorker.NORMALIZED_LABELS"
        const val KEY_LABELS = "BroadcastUsernameVotesWorker.LABELS"
        const val KEY_VOTE_CHOICES = "BroadcastUsernameVotesWorker.VOTE_CHOICES"
        const val KEY_MASTERNODE_KEYS = "BroadcastUsernameVotesWorker.MASTERNODE_KEYS"
        const val KEY_QUICK_VOTING = "BroadcastUsernameVotesWorker.QUICK_VOTING"

        /**
         * Lets one batch of votes run at a time in this process, from its first cast to its
         * last row in `username_votes`.
         *
         * Every submission is a work of its own (a new id each time), so two batches that
         * name the same poll can be running together. A batch writes its rows after its last
         * cast, and for an already-cast vote it reads the table before it writes. Interleaved
         * with another batch that would
         * - record a choice Platform has since replaced as the newest one, and
         * - write the same vote twice, once from each batch, which spends one of the five
         *   votes the list counts.
         *
         * Only this worker casts votes and writes these rows.
         */
        private val oneBatchAtATime = Mutex()
    }

    override suspend fun doWorkWithBaseProgress(): Result {
        val normalizedLabels = inputData.getStringArray(KEY_NORMALIZED_LABELS)
                ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_USERNAMES parameter"))
        val labels = inputData.getStringArray(KEY_LABELS)
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_USERNAMES parameter"))
        val voteChoices = inputData.getStringArray(KEY_VOTE_CHOICES)
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_VOTE_CHOICES parameter"))
        val masternodeKeys = inputData.getStringArray(KEY_MASTERNODE_KEYS)
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_MASTERNODE_KEYS parameter"))
        val isQuickVoting = inputData.getBoolean(KEY_QUICK_VOTING, false)

        return oneBatchAtATime.withLock {
            castAndRecord(normalizedLabels, labels, voteChoices, masternodeKeys, isQuickVoting)
        }
    }

    /** Casts the batch and writes its rows. Called by one batch at a time: see [oneBatchAtATime]. */
    private suspend fun castAndRecord(
        normalizedLabels: Array<String>,
        labels: Array<String>,
        voteChoices: Array<String>,
        masternodeKeys: Array<String>,
        isQuickVoting: Boolean
    ): Result {
        return try {
            val labelMap = hashMapOf<String, String>()
            normalizedLabels.forEachIndexed { i, normalizedLabel ->  labelMap[normalizedLabel] = labels[i] }
            log.info("executing BroadcastUsernameVotesWorker({}, {})", normalizedLabels, voteChoices)
            log.info("voting BroadcastUsernameVotesWorker({}, {})", normalizedLabels, voteChoices)

            // The voting key signs each vote inside the SDK; the wallet's own keys are not
            // involved, so this work carries no wallet password.
            val votingResults = platformBroadcastService.broadcastUsernameVotes(
                normalizedLabels.toList(),
                voteChoices.map { UsernameVoteChoice.decode(it) },
                masternodeKeys.map { DumpedPrivateKey.fromBase58(Constants.NETWORK_PARAMETERS, it).key.privKeyBytes }
            )
            log.info("voted BroadcastUsernameVotesWorker({}, {})", normalizedLabels, voteChoices)
            // this will update the DB and trigger observers
            // this is taking too long...
            //platformSyncService.updateUsernameRequestsWithVotes()

            // update local database
            // NB: the VOTE_SUCCESS event is NOT logged here. It used to fire
            // unconditionally at this point, which predated this branch having any
            // logical failure path at all — every non-exception outcome was a success.
            // Now that an empty broadcast or a terminal error returns Result.failure,
            // firing it here would tell Firebase "success" for a vote the user was shown
            // an error for. Both events are emitted below, beside the Result they match.
            // Failed votes still need their submitted name and position.
            val arrayOfnames = normalizedLabels.copyOf()
            // A broadcast error is not automatically a lost vote: "vote is already
            // present" means this masternode ALREADY voted this poll, so the end state
            // the user asked for is already true. Only terminal verdicts count against
            // the broadcast. See [voteFailureVerdict].
            val verdicts = votingResults.map { result ->
                result.error?.let { voteFailureVerdict(it) }
            }
            // One row per name and vote. The rows that need no look at the table go first,
            // so a failure to read it cannot lose them.
            newVotesToRecord(votingResults, verdicts).forEach { updateUsernameVotes(it) }
            alreadyCastVotesToRecord(votingResults, verdicts) { usernameVoteDao.getVotes(it).lastOrNull() }
                .forEach { updateUsernameVotes(it) }
            val errorCount = verdicts.count { it?.isTerminal == true }
            val successCount = votingResults.count { it.accepted }
            val terminalError = votingResults.withIndex()
                .firstOrNull { verdicts[it.index]?.isTerminal == true }?.value?.error
            val alreadyCastCount = verdicts.count { it == VoteFailureVerdict.ALREADY_CAST }
            if (alreadyCastCount != 0) {
                log.info(
                    "{} of {} votes were already cast by this masternode; reconciling as success",
                    alreadyCastCount,
                    votingResults.size
                )
            }
            // `broadcastUsernameVotes` returns one entry per (masternode x name) it
            // attempted, so it hands back an EMPTY list for a non-empty submission
            // whenever no proTxHash matched the voting key. Nothing was broadcast and
            // nothing was confirmed already cast, so that is a failure — not a silent
            // success.
            //
            // It only became user-visible with the label fix above: KEY_VOTE_CHOICES
            // used to be derived from votingResults and so came out empty, and
            // `UsernameRequestsFragment.showVoteIndicator` returns early on an empty
            // list. Now it carries the SUBMITTED choices, so the fragment would show
            // "vote submitted" and drop its observer for a vote that never left the
            // device.
            val nothingBroadcast = votingResults.isEmpty() && normalizedLabels.isNotEmpty()

            // Any terminal failure is reported even when other votes in the batch
            // landed: `errorCount > 0` is exactly `terminalError != null`. The older
            // `successCount == 0` branch let a batch of one fresh success plus one
            // vote-limit failure return an unqualified `Result.success` — convertState
            // mapped that to `Resource.success`, the fragment showed the success
            // indicator and removed its observer, and the error reached only the log.
            // Votes that DID land are unaffected either way: `updateUsernameVotes` has
            // already written them, and the batch's names and choices still ride along.
            val failureReason: String? = when {
                nothingBroadcast -> "No masternode was able to broadcast a vote"
                terminalError != null ->
                    // Keep SDK metadata from consuming WorkManager's 10 KB output budget.
                    voteFailureText(terminalError)
                        .ifBlank { "Unknown error - ${terminalError.javaClass.simpleName}" }
                        .take(1024)
                else -> null
            }

            if (failureReason == null) {
                // Every vote either landed or was already cast.
                log.info("all votes succeeded: total submitted {}", votingResults.size)
                analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_SUCCESS, mapOf())
                Result.success(
                    workDataOf(
                        KEY_NORMALIZED_LABELS to arrayOfnames,
                        KEY_LABELS to labels,
                        KEY_VOTE_CHOICES to voteChoices,
                        KEY_QUICK_VOTING to isQuickVoting
                    )
                )
            } else {
                if (nothingBroadcast) {
                    log.error("no vote was broadcast for {} submitted name(s)", normalizedLabels.size)
                } else {
                    log.error(
                        "{} of {} votes succeeded; {} terminal failure(s) reported to observers",
                        successCount,
                        votingResults.size,
                        errorCount
                    )
                }
                // errors that can be returned
                    // Dapi client error: Transport(Status { code: InvalidArgument, message: "Masternode vote is already present for masternode EbitFAjpGsuf7qKPpsQMZw2ZKZ8rs2S1PdqKvYA8J2Ux voting for ContestedDocumentResourceVotePoll(ContestedDocumentResourceVotePoll { contract_id: GWRSAVFMjXx8HpQFaNJMqBV7MBgMK4br5UESsB4S31Ec, document_type_name: domain, index_name: parentNameAndLabel, index_values: [string dash, string test-1101] })", metadata: MetadataMap { headers: {"drive-error-data-bin": "oW9zZXJpYWxpemVkRXJyb3KYbwIYKxjKDQkQABgqGO0YuRh/GLMDGOkYexgdGLEVGIMYvhhiGLMY2xiLGGEYRxj/GKgYSxiYGDAYnxjOGHEAGOYYaBjGGFkYrxhmGK4Y4RjnGCwYGBhtGN4YexhbGH4KGB0YcRgqCRjEDRhXGCEY9hgiGL8YUxjFGDEYVQYYZBhvGG0YYRhpGG4SGHAYYRhyGGUYbhh0GE4YYRhtGGUYQRhuGGQYTBhhGGIYZRhsAhIEGGQYYRhzGGgSCRh0GGUYcxh0GC0YMRgxGDAYMQ==", "code": "40304", "grpc-accept-encoding": "identity", "grpc-encoding": "identity", "content-type": "application/grpc+proto", "date": "Mon, 28 Oct 2024 22:27:37 GMT", "x-envoy-upstream-service-time": "55", "server": "envoy"} }, source: None }, Address { ban_count: 0, banned_until: None, uri: https://52.89.154.48:1443/ })
                    // Dapi client error: Transport(Status { code: InvalidArgument, message: "Masternode with id: CmbJumQ1ALJXHYFpUdCCnvbfgvXKSajErNXGhv3H4GN1 already voted 5 times and is trying to vote again, they can only vote 5 times"
                logVoteFailures(votingResults, verdicts)
                // Matches the outer catch, so a logical failure and a thrown one are
                // counted the same way rather than the former passing as a success.
                analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_ERROR, mapOf())
                Result.failure(
                    workDataOf(
                        KEY_ERROR_MESSAGE to failureReason,
                        KEY_NORMALIZED_LABELS to arrayOfnames,
                        KEY_LABELS to labelsFor(arrayOfnames, labelMap),
                        KEY_VOTE_CHOICES to voteChoices,
                        KEY_QUICK_VOTING to isQuickVoting
                    )
                )
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            analytics.logEvent(AnalyticsConstants.UsernameVoting.VOTE_ERROR, mapOf())
            analytics.logError(ex, "Username Voting: failed to broadcast votes")
            Result.failure(
                workDataOf(
                    KEY_ERROR_MESSAGE to formatExceptionMessage("broadcast username vote", ex),
                    KEY_NORMALIZED_LABELS to normalizedLabels,
                    // KEY_LABELS belongs here too: UsernameRequestsFragment reads it for
                    // EVERY outcome, and its ERROR branch dereferences it. Omitting it
                    // meant a throw inside the try (bad masternode key, say) produced a
                    // failure the fragment could not render — it threw on the null and
                    // logged "error processing vote information", swallowing the real
                    // reason. That is the same symptom this PR exists to fix, one layer out.
                    KEY_LABELS to labels,
                    KEY_VOTE_CHOICES to voteChoices,
                    KEY_QUICK_VOTING to isQuickVoting
                )
            )
        } finally {
            log.info("finished BroadcastUsernameVotesWorker({}, {})", normalizedLabels, voteChoices)
        }
    }

    /**
     * Logs each failed vote at the severity its verdict deserves — an already-cast vote
     * is an expected reconcile, not an error worth a stack trace.
     */
    private fun logVoteFailures(
        votingResults: List<CastVoteResult>,
        verdicts: List<VoteFailureVerdict?>
    ) {
        votingResults.forEachIndexed { i, result ->
            result.error?.let { e ->
                if (verdicts[i] == VoteFailureVerdict.ALREADY_CAST) {
                    log.info("vote already cast, nothing to send: {}: {}", result.choice, e.message)
                } else {
                    log.error("error with vote: {}", result.choice, e)
                }
            }
        }
    }

    private suspend fun updateUsernameVotes(
        vote: UsernameVote
    ) {
        // usernameRequestDao.removeApproval(request.username)
        // usernameRequestDao.update(request.copy(votes = request.votes + keyCount, isApproved = true))
        usernameVoteDao.insert(vote)
    }
}

/**
 * The local record of one accepted vote.
 *
 * `identity` is the contender voted for. For an abstain or a lock, which name no contender, it is
 * the text "null": that is what the rows written before this type existed hold, and readers of
 * the table see one value for it.
 *
 * Pure — host-testable.
 */
internal fun usernameVoteOf(result: CastVoteResult): UsernameVote = when (val choice = result.choice) {
    is UsernameVoteChoice.TowardsIdentity -> UsernameVote(result.normalizedLabel, choice.identityId, UsernameVote.APPROVE)
    UsernameVoteChoice.Abstain -> UsernameVote(result.normalizedLabel, NO_CONTENDER, UsernameVote.ABSTAIN)
    UsernameVoteChoice.Lock -> UsernameVote(result.normalizedLabel, NO_CONTENDER, UsernameVote.LOCK)
}

/** What [UsernameVote.identity] holds for a vote that names no contender; see [usernameVoteOf]. */
internal const val NO_CONTENDER = "null"

/**
 * The local records owed for names whose vote was new to every masternode that answered: at least
 * one masternode accepted it and none reported it as already cast. One per name.
 *
 * A name with an accepted vote AND an already-cast one is not new: some masternode held that
 * choice before this batch, so the vote may have its row already. [alreadyCastVotesToRecord]
 * decides for it.
 *
 * @param verdicts the verdict of each entry of [results], by position; null for an accepted vote.
 */
internal fun newVotesToRecord(
    results: List<CastVoteResult>,
    verdicts: List<VoteFailureVerdict?>
): List<UsernameVote> {
    val alreadyCastLabels = alreadyCastLabels(results, verdicts)
    val owed = linkedMapOf<String, UsernameVote>()
    results.filter { it.accepted && it.normalizedLabel !in alreadyCastLabels }
        .forEach { owed[it.normalizedLabel] = usernameVoteOf(it) }
    return owed.values.toList()
}

/**
 * The local records owed for names with a vote Platform reports as already cast, one per name at
 * most.
 *
 * Platform answers "already present" only when the masternode's current vote on the poll is the
 * choice just submitted. So the vote stands on Platform, and the table must say so: a vote that
 * landed while its result came back unconfirmed, or in a batch that was cancelled before its
 * rows were written, is first seen here, on the retry. Without the row the name shows as not
 * voted on and one of the masternode's five votes goes uncounted.
 *
 * No record is owed for a name whose latest record ([latestRecorded]) already holds the same
 * choice: the vote was recorded when it was first cast, and a second row would count it twice.
 * That holds when another masternode accepted the vote in this batch too. A vote one masternode
 * took and another failed has its row from that run; on the retry the first answers "already
 * present" and the second accepts, and it is still the one vote.
 *
 * @param verdicts the verdict of each entry of [results], by position; null for an accepted vote.
 * @param latestRecorded the newest `username_votes` row of a normalized label, or null.
 */
internal suspend fun alreadyCastVotesToRecord(
    results: List<CastVoteResult>,
    verdicts: List<VoteFailureVerdict?>,
    latestRecorded: suspend (normalizedLabel: String) -> UsernameVote?
): List<UsernameVote> {
    val owed = linkedMapOf<String, UsernameVote>()
    val decided = hashSetOf<String>()
    results.forEachIndexed { i, result ->
        val label = result.normalizedLabel
        if (verdicts[i] != VoteFailureVerdict.ALREADY_CAST || !decided.add(label)) {
            return@forEachIndexed
        }
        val vote = usernameVoteOf(result)
        val latest = latestRecorded(label)
        if (latest == null || latest.type != vote.type || latest.identity != vote.identity) {
            owed[label] = vote
        }
    }
    return owed.values.toList()
}

/** The names with at least one vote Platform reports as already cast. */
private fun alreadyCastLabels(results: List<CastVoteResult>, verdicts: List<VoteFailureVerdict?>): Set<String> =
    results.indices.filter { verdicts[it] == VoteFailureVerdict.ALREADY_CAST }
        .map { results[it].normalizedLabel }.toSet()

/**
 * Display labels for [names], positionally aligned with them.
 *
 * `androidx.work.Data` accepts `String[]` and rejects BOTH a `List` and an
 * `Array<String?>` — passing either throws `IllegalArgumentException: has invalid type`
 * from `Data.Builder.put`, which is exactly how the worker's failure paths used to blow
 * up before they could report the real vote error. So this hands back a non-null
 * `Array<String>`.
 *
 * A name with no entry in [labelMap] falls back to the normalized name itself rather
 * than being filtered out: `UsernameRequestsFragment` reads KEY_LABELS and
 * KEY_NORMALIZED_LABELS as parallel arrays, so dropping an element would desync them,
 * and the normalized name is still a truthful thing to show the user.
 *
 * Pure — host-testable.
 */
internal fun labelsFor(names: Array<String>, labelMap: Map<String, String>): Array<String> =
    names.map { labelMap[it] ?: it }.toTypedArray()

/**
 * Literal fragments of the Drive/DAPI vote errors [classifyVoteFailure] keys on.
 *
 * These are matched against message TEXT only for a failure that carries no consensus
 * error to switch on ([voteFailureVerdict] reads that first). The full observed messages
 * are pinned in `VoteFailureClassificationTest`, so an SDK reword fails that test loudly
 * rather than silently reclassifying an already-cast vote as fatal (or, worse, a spent
 * vote budget as success).
 */
internal const val ALREADY_CAST_MARKER = "vote is already present"
internal const val VOTE_LIMIT_MARKER = "can only vote"

/**
 * What a single vote's broadcast failure actually means.
 */
internal enum class VoteFailureVerdict(val isTerminal: Boolean) {
    /**
     * "Masternode vote is already present for masternode <id> voting for
     * ContestedDocumentResourceVotePoll(...)".
     *
     * This masternode has already voted this poll: the end state the user asked for is
     * ALREADY TRUE. Reconciles as success — not an error. The vote is recorded locally if
     * it is not yet: see [alreadyCastVotesToRecord].
     */
    ALREADY_CAST(isTerminal = false),

    /**
     * "Masternode with id: <id> already voted 5 times and is trying to vote again, they
     * can only vote 5 times".
     *
     * The per-masternode vote budget for this poll is spent and this vote will never
     * land. Genuinely terminal, and deliberately NOT collapsed into [ALREADY_CAST].
     */
    VOTE_LIMIT_REACHED(isTerminal = true),

    /**
     * The SDK reports that the vote may have been executed and that it could not confirm the
     * result. Its message is a diagnostic and proves nothing, so neither "already cast" nor
     * "limit reached" is read from it: see [voteFailureVerdict]. Reported as a failure. Casting
     * the same vote again is safe: if it did land, Platform answers "already present".
     */
    OUTCOME_UNCONFIRMED(isTerminal = true),

    /** Anything else — treat as a real failure. */
    FAILED(isTerminal = true)
}

/**
 * Verdict for one failed vote.
 *
 * What the error IS is read before what it says, in this order:
 * 1. A typed "result unconfirmed" outcome ([isSubmissionOutcomeUnconfirmed]). It carries whatever
 *    a node or the SDK said along the way, and a diagnostic that happens to contain "vote is
 *    already present" must not turn an unproven vote into a success.
 * 2. The consensus error Platform rejected the vote with, when the SDK reports one
 *    ([consensusCodeOf]): its code decides ([classifyVoteRejection]) and the wording is not read.
 * 3. The message ([classifyVoteFailure]), only for a failure that carries no consensus error.
 */
internal fun voteFailureVerdict(error: Throwable): VoteFailureVerdict {
    if (isSubmissionOutcomeUnconfirmed(error)) {
        return VoteFailureVerdict.OUTCOME_UNCONFIRMED
    }
    val consensusCode = consensusCodeOf(error)
    return if (consensusCode != null) {
        classifyVoteRejection(consensusCode)
    } else {
        classifyVoteFailure(voteFailureText(error))
    }
}

/**
 * rs-dpp's codes for the two vote rejections the worker tells apart
 * (`packages/rs-dpp/src/errors/consensus/codes.rs`): `MasternodeVotedTooManyTimesError` and
 * `MasternodeVoteAlreadyPresentError`.
 */
internal const val CONSENSUS_VOTED_TOO_MANY_TIMES = 40303
internal const val CONSENSUS_VOTE_ALREADY_PRESENT = 40304

/**
 * Verdict for a vote Platform rejected with consensus error [consensusCode]. Any rejection other
 * than the two known ones is a failure, whatever its message says.
 */
internal fun classifyVoteRejection(consensusCode: Int): VoteFailureVerdict = when (consensusCode) {
    CONSENSUS_VOTE_ALREADY_PRESENT -> VoteFailureVerdict.ALREADY_CAST
    CONSENSUS_VOTED_TOO_MANY_TIMES -> VoteFailureVerdict.VOTE_LIMIT_REACHED
    else -> VoteFailureVerdict.FAILED
}

/**
 * The code of the consensus error behind [error], from the first SDK error in its cause chain
 * that reports one; null when none does. Cycle-safe.
 */
internal fun consensusCodeOf(error: Throwable): Int? {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        (current as? DashSdkError)?.consensusError?.let { return it.code }
        current = current.cause
    }
    return null
}

/**
 * Verdict for one failed vote, derived from the engine's message text.
 *
 * Pure and top-level so it is host-JVM testable without WorkManager or the SDK — the
 * same shape as `isOwnContestedCandidate` / `contestedNameCandidates` in
 * `RestoreIdentityWorker`.
 *
 * ORDER MATTERS: the vote-limit message also contains the words "already voted", so the
 * limit marker is tested FIRST. Reversing these two branches would report a spent vote
 * budget as a successful vote.
 */
internal fun classifyVoteFailure(reason: String?): VoteFailureVerdict {
    val text = reason?.lowercase() ?: return VoteFailureVerdict.FAILED
    return when {
        text.contains(VOTE_LIMIT_MARKER) -> VoteFailureVerdict.VOTE_LIMIT_REACHED
        text.contains(ALREADY_CAST_MARKER) -> VoteFailureVerdict.ALREADY_CAST
        else -> VoteFailureVerdict.FAILED
    }
}

/**
 * Flattens a throwable's whole cause chain into one string for [classifyVoteFailure].
 *
 * The marker text arrives WRAPPED: the field failure was `java.lang.Exception:
 * Attempted to unwrap a Failure: Protocol error: Masternode vote is already present
 * ...`, and a future SDK may push it a cause deeper still. Cycle-safe.
 */
internal fun voteFailureText(error: Throwable?): String {
    val seen = mutableSetOf<Throwable>()
    val parts = mutableListOf<String>()
    var current = error
    while (current != null && seen.add(current)) {
        current.message?.let { parts.add(it) }
        current = current.cause
    }
    return parts.joinToString(" | ")
}
