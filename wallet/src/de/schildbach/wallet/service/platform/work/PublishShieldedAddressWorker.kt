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

package de.schildbach.wallet.service.platform.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublishOutcome
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublishTarget
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublisher
import de.schildbach.wallet.service.work.BaseWorker
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/** What the worker does with a [ShieldedAddressPublishOutcome]. */
internal enum class PublishWorkDecision { SUCCESS, RETRY, FAILURE }

/**
 * The worker's decision for [outcome] on attempt [runAttemptCount] (0-based):
 * - done, nothing to do, or unsupported (a later launch checks again): success;
 * - [ShieldedAddressPublishOutcome.Retry]: retry with backoff, at most
 *   [PublishShieldedAddressWorker.MAX_ATTEMPTS] attempts, then end as success;
 * - [ShieldedAddressPublishOutcome.InsufficientCredits]: end as success, no retry loop (AC2);
 * - [ShieldedAddressPublishOutcome.WalletWiped]: fail, never retried (the wallet is being wiped).
 *
 * Success here means "this request is over", not "published": WorkManager fails every request
 * appended behind a failed one, so a failure would drop a trigger that arrived during this pass
 * and has not run yet. Only the wipe may drop those: they are for the wallet being wiped. What
 * the pass did is in [PublishShieldedAddressWorker.KEY_OUTCOME].
 */
internal fun publishWorkDecision(outcome: ShieldedAddressPublishOutcome, runAttemptCount: Int): PublishWorkDecision =
    when (outcome) {
        ShieldedAddressPublishOutcome.AlreadyRecorded,
        ShieldedAddressPublishOutcome.AlreadyPublished,
        ShieldedAddressPublishOutcome.Published,
        ShieldedAddressPublishOutcome.NetworkUnsupported,
        is ShieldedAddressPublishOutcome.Skipped -> PublishWorkDecision.SUCCESS
        is ShieldedAddressPublishOutcome.Retry ->
            if (runAttemptCount + 1 < PublishShieldedAddressWorker.MAX_ATTEMPTS) {
                PublishWorkDecision.RETRY
            } else {
                PublishWorkDecision.SUCCESS
            }
        is ShieldedAddressPublishOutcome.InsufficientCredits -> PublishWorkDecision.SUCCESS
        is ShieldedAddressPublishOutcome.WalletWiped -> PublishWorkDecision.FAILURE
    }

/**
 * Background publish of the identity's shielded address on its DashPay profile (MO-1243):
 * one [ShieldedAddressPublisher] pass per run, on a connected network, with exponential
 * backoff between retries. Enqueued by
 * [de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublishScheduler] when a username
 * is confirmed and at each launch, as unique work per wallet, network and identity.
 */
@HiltWorker
class PublishShieldedAddressWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val publisher: ShieldedAddressPublisher
) : BaseWorker(context, parameters) {
    companion object {
        private val log = LoggerFactory.getLogger(PublishShieldedAddressWorker::class.java)

        private const val KEY_NETWORK = "PublishShieldedAddressWorker.NETWORK"
        private const val KEY_WALLET_ID = "PublishShieldedAddressWorker.WALLET_ID"
        private const val KEY_IDENTITY_ID = "PublishShieldedAddressWorker.IDENTITY_ID"

        /** The outcome's class name, in the output data of a finished run (the AC2 seam). */
        const val KEY_OUTCOME = "PublishShieldedAddressWorker.OUTCOME"
        const val KEY_REQUIRED_CREDITS = "PublishShieldedAddressWorker.REQUIRED_CREDITS"
        const val KEY_AVAILABLE_CREDITS = "PublishShieldedAddressWorker.AVAILABLE_CREDITS"

        /** Attempts per enqueue; the next launch enqueues again. */
        const val MAX_ATTEMPTS = 8

        private const val BACKOFF_SECONDS = 60L

        /** On every publish request, so Reset Wallet can cancel them all. */
        private val WORK_TAG: String = PublishShieldedAddressWorker::class.java.name

        /**
         * Cancels every queued or running shielded address publish (Reset Wallet). A run under
         * way is also cancelled and drained by the wipe barrier the publisher holds.
         */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG)
        }

        /**
         * How a trigger joins the unique work of its target: [ExistingWorkPolicy.APPEND_OR_REPLACE].
         * Not KEEP: a pass that is finishing (it read the trigger as not yet eligible and is
         * returning Skipped) would swallow a trigger that arrives before WorkManager records its
         * completion, and the scheduler stops retrying once the enqueue is stored. Appended, the
         * new trigger runs one fresh pass after the current one; a pass is idempotent (recorded
         * or already published means no write), also when the current one ran out of attempts or
         * credits ([publishWorkDecision]). A chain that a wipe failed or cancelled takes the
         * triggers appended to it along, and is replaced by the next trigger.
         */
        internal val ENQUEUE_POLICY = ExistingWorkPolicy.APPEND_OR_REPLACE

        /**
         * Enqueue the publish for [target] ([ENQUEUE_POLICY]). Returns once WorkManager has
         * stored the request; throws when it could not (its database insert failed), so the
         * caller retries.
         */
        suspend fun enqueue(context: Context, target: ShieldedAddressPublishTarget) {
            val work = OneTimeWorkRequestBuilder<PublishShieldedAddressWorker>()
                .setInputData(
                    workDataOf(
                        KEY_NETWORK to target.network,
                        KEY_WALLET_ID to target.walletIdHex,
                        KEY_IDENTITY_ID to target.identityId
                    )
                )
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .addTag(WORK_TAG)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(target.uniqueWorkName, ENQUEUE_POLICY, work)
                .await()
        }
    }

    override suspend fun doWorkWithBaseProgress(): Result {
        val network = inputData.getString(KEY_NETWORK)
        val walletId = inputData.getString(KEY_WALLET_ID)
        val identityId = inputData.getString(KEY_IDENTITY_ID)
        if (network == null || walletId == null || identityId == null) {
            log.error("shielded address publish work without its target; dropped")
            return Result.failure()
        }
        val outcome = publisher.publish(ShieldedAddressPublishTarget(network, walletId, identityId))
        val output = when (outcome) {
            is ShieldedAddressPublishOutcome.InsufficientCredits -> workDataOf(
                KEY_OUTCOME to outcome.javaClass.simpleName,
                KEY_REQUIRED_CREDITS to (outcome.requiredCredits ?: -1L),
                KEY_AVAILABLE_CREDITS to (outcome.availableCredits ?: -1L)
            )
            else -> workDataOf(KEY_OUTCOME to outcome.javaClass.simpleName)
        }
        return when (publishWorkDecision(outcome, runAttemptCount)) {
            PublishWorkDecision.SUCCESS -> Result.success(output)
            PublishWorkDecision.RETRY -> Result.retry()
            PublishWorkDecision.FAILURE -> Result.failure(output)
        }
    }
}
