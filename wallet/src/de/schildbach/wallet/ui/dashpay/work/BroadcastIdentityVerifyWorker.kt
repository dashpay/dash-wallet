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
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.verifyWorkStillCurrent
import de.schildbach.wallet.service.platform.uniqueIdStringOrNull
import org.slf4j.LoggerFactory
import de.schildbach.wallet.service.platform.PlatformBroadcastService
import de.schildbach.wallet.service.platform.sdk.PublishedVerificationLink
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.work.BaseWorker
import kotlinx.coroutines.CancellationException
import org.bitcoinj.crypto.KeyCrypterException
import org.bouncycastle.crypto.params.KeyParameter
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.analytics.AnalyticsService

@HiltWorker
class BroadcastIdentityVerifyWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    val analytics: AnalyticsService,
    val platformBroadcastService: PlatformBroadcastService,
    val walletDataProvider: WalletData,
    val identityRepository: IdentityRepository,
    val identityConfig: BlockchainIdentityConfig
) : BaseWorker(context, parameters) {
    private val log = LoggerFactory.getLogger(BroadcastIdentityVerifyWorker::class.java)


    companion object {
        const val KEY_PASSWORD = "BroadcastIdentityVerifyWorker.PASSWORD"
        const val KEY_USERNAME = "BroadcastIdentityVerifyWorker.USERNAME"
        const val KEY_URL = "BroadcastIdentityVerifyWorker.URL"
    }

    override suspend fun doWorkWithBaseProgress(): Result {
        val password = inputData.getString(KEY_PASSWORD)
                ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_PASSWORD parameter"))
        val username = inputData.getString(KEY_USERNAME)
                ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_USERNAME parameter"))
        val url = inputData.getString(KEY_URL)
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "missing KEY_URL parameter"))

        val encryptionKey: KeyParameter
        try {
            encryptionKey = walletDataProvider.wallet!!.keyCrypter!!.deriveKey(password)
        } catch (ex: KeyCrypterException) {
            analytics.logError(ex, "Identity Verify: failed to derive encryption key")
            val msg = formatExceptionMessage("derive encryption key", ex)
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to msg))
        }

        // Not loaded yet (recovery still running): nothing was submitted. A registration's
        // obligation stays pending, and the verification-link reconcile publishes it later
        // (VerifyLinkReconciler); no retry budget to run out.
        val identity = identityRepository.blockchainIdentity
        if (identity?.identity == null) {
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "the identity is not loaded yet; nothing published"))
        }

        // Only the link the pending obligation still carries: it may have been replaced by a newer
        // link, or settled, since this work was enqueued. Unreadable: retried by the reconcile.
        val current = try {
            verifyWorkStillCurrent(identityConfig.verifyObligation(), username, url)
        } catch (e: Exception) {
            log.warn("verification-link obligation unreadable; not publishing", e)
            false
        }
        if (!current) {
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "the verification link is no longer pending; nothing published"))
        }

        return try {
            val outcome = verifyPublicationOutcome(
                platformBroadcastService.broadcastIdentityVerify(username, url, encryptionKey)
            )
            val published = outcome.published
            if (outcome.mayHaveBeenSubmitted) {
                outcome.cause?.let { analytics.logError(it, "Identity Verify: the document may have been broadcast") }
                log.error("the verification link may have been published: {}", outcome.errorMessage, outcome.cause)
                markUncertain(identity.uniqueIdStringOrNull(), username)
            } else if (published == null) {
                log.warn("verification link not published: {}", outcome.errorMessage, outcome.cause)
            }
            if (published != null) {
                Result.success(workDataOf(KEY_USERNAME to published.normalizedLabel, KEY_URL to published.url))
            } else {
                // Not submitted: the obligation stays pending, and the reconcile publishes it
                // on a later pass.
                Result.failure(workDataOf(KEY_ERROR_MESSAGE to outcome.errorMessage))
            }
        } catch (ex: CancellationException) {
            // Stopped mid-publication. The reconcile recorded this attempt before enqueuing the
            // work, so it publishes again only once the attempt has settled and a lookup proves
            // the document absent.
            throw ex
        } catch (ex: Exception) {
            analytics.logError(ex, "Identity Verify: failed to broadcast identity verify document")
            // Fail safe: an outcome is returned, so anything thrown here is unexpected and may
            // have happened after the document was submitted.
            markUncertain(identity.uniqueIdStringOrNull(), username)
            Result.failure(workDataOf(
                    KEY_ERROR_MESSAGE to formatExceptionMessage("broadcast identity verify", ex)))
        }
    }

    /**
     * Records on the obligation that the publication for [username] may have been submitted, so
     * the reconcile publishes again only once a lookup proves the document absent. Best effort:
     * the attempt time the reconcile recorded already holds the next publication back.
     */
    private suspend fun markUncertain(identityId: String?, username: String) {
        try {
            identityId?.let { identityConfig.markVerifyUncertain(it, username, System.currentTimeMillis()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not record the uncertain verification-link publication", e)
        }
    }
}

/**
 * What [BroadcastIdentityVerifyWorker] does with one publication attempt.
 *
 * [published] is set only when the document is on Platform. [mayHaveBeenSubmitted] is true only
 * when the attempt failed after it could have been sent: the worker then records the obligation
 * as uncertain. An attempt that submitted nothing is neither, and leaves the obligation pending.
 */
internal data class VerifyPublicationOutcome(
    val published: PublishedVerificationLink?,
    val mayHaveBeenSubmitted: Boolean,
    val errorMessage: String?,
    val cause: Throwable? = null
)

/** The most of an error message the worker puts in its output: WorkManager caps the output at 10 KB. */
internal const val VERIFY_ERROR_MESSAGE_MAX = 1024

/** Maps the write's three outcomes to what the worker reports and records; see [VerifyPublicationOutcome]. */
internal fun verifyPublicationOutcome(result: SdkWriteResult<PublishedVerificationLink>): VerifyPublicationOutcome =
    when (result) {
        is SdkWriteResult.Broadcast -> VerifyPublicationOutcome(
            published = result.value,
            mayHaveBeenSubmitted = false,
            errorMessage = null
        )
        is SdkWriteResult.NotBroadcast -> VerifyPublicationOutcome(
            published = null,
            mayHaveBeenSubmitted = false,
            errorMessage = "nothing published: ${result.reason}".take(VERIFY_ERROR_MESSAGE_MAX),
            cause = result.cause
        )
        is SdkWriteResult.Ambiguous -> VerifyPublicationOutcome(
            published = null,
            mayHaveBeenSubmitted = true,
            errorMessage = (result.cause.message ?: "Unknown error - ${result.cause.javaClass.simpleName}")
                .take(VERIFY_ERROR_MESSAGE_MAX),
            cause = result.cause
        )
    }
