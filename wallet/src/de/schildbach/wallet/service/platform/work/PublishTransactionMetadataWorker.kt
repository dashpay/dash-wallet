/*
 * Copyright 2025 Dash Core Group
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
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.schildbach.wallet.service.platform.sdk.TxMetadataAwaitingConfirmation
import de.schildbach.wallet.service.platform.sdk.TxMetadataCreateRetry
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.service.platform.TxMetadataSaveInfo
import de.schildbach.wallet.service.work.BaseWorker
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig.Companion.TRANSACTION_METADATA_LAST_PAST_SAVE
import de.schildbach.wallet.util.WalletWipeState
import kotlinx.coroutines.CancellationException
import org.bitcoinj.core.InsufficientMoneyException
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.slf4j.LoggerFactory

@HiltWorker
class PublishTransactionMetadataWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val analytics: AnalyticsService,
    // Use the same singleton and publish mutex as the ticker and the confirmation UI.
    private val platformSyncService: PlatformSyncService,
    private val walletDataProvider: WalletData,
    private val dashPayConfig: DashPayConfig,
    private val saveQueue: TransactionMetadataSaveQueue
) : BaseWorker(context, parameters) {
    companion object {
        private val log = LoggerFactory.getLogger(PublishTransactionMetadataWorker::class.java)
        internal fun failureMessage(ex: Exception) = "Transaction metadata upload failed (" + ex.javaClass.simpleName + ")"

        private const val WALLET_RESET = "wallet reset in progress"

        /**
         * Publishes, then records the save — neither once a wallet reset is
         * under way. Reset Wallet cancels publish work as it starts, but a
         * worker can already be past its last cancellation point, and work
         * WorkManager persisted can start again in a process that is about to
         * resume an interrupted wipe.
         *
         * @return what was published, or null when a reset stopped it
         */
        internal suspend fun publishUnlessWalletReset(
            walletResetInProgress: () -> Boolean,
            publish: suspend () -> TxMetadataSaveInfo,
            recordSave: suspend () -> Unit
        ): TxMetadataSaveInfo? {
            if (walletResetInProgress()) {
                return null
            }
            val saveInfo = publish()
            if (saveInfo.itemsSaved == saveInfo.itemsToSave) {
                if (walletResetInProgress()) {
                    return null
                }
                recordSave()
            }
            return saveInfo
        }
    }

    // Any wipe marker short of a confirmed absence counts, an unverified one included.
    private fun walletResetInProgress() = saveQueue.isPaused ||
        WalletWipeState.inspect(applicationContext.filesDir, applicationContext.noBackupFilesDir) !=
        WalletWipeState.State.NONE

    override suspend fun doWorkWithBaseProgress(): Result {

        return try {
            walletDataProvider.wallet?.let { org.bitcoinj.core.Context.propagate(it.context) }
            val now = System.currentTimeMillis()
            setProgress(0)
            val saveInfo = publishUnlessWalletReset(
                ::walletResetInProgress,
                publish = {
                    // checked again before each document: the SDK publishes
                    // them one by one and cannot be cancelled part way
                    platformSyncService.publishPastTxMetadata(::walletResetInProgress) { progress ->
                        setProgress(progress)
                    }
                },
                recordSave = { dashPayConfig.set(TRANSACTION_METADATA_LAST_PAST_SAVE, now) }
            )
            if (saveInfo == null) {
                log.info("publish txmetadata skipped: $WALLET_RESET")
                Result.failure(workDataOf(KEY_EXCEPTION to WALLET_RESET))
            } else if (saveInfo.itemsSaved == saveInfo.itemsToSave) {
                log.info("publish txmetadata successful: $saveInfo")
                Result.success(
                    workDataOf(
                        //KEY_IDENTITY to identity,
                    )
                )
            } else {
                log.info("publish txmetadata failure: $saveInfo")
                Result.failure(
                    workDataOf(
                        KEY_EXCEPTION to "only saved ${saveInfo.itemsSaved} of ${saveInfo.itemsToSave}",
                    )
                )
            }
        } catch (ex: TxMetadataAwaitingConfirmation) {
            log.info("txMetadata awaiting confirmation, retrying journal lookup")
            Result.retry()
        } catch (ex: TxMetadataCreateRetry) {
            log.info("txMetadata create failed before broadcast; retaining queued changes for retry")
            Result.retry()
        } catch (ex: CancellationException) {
            // cancelled, e.g. by Reset Wallet — not a failure to report
            throw ex
        } catch (ex: Exception) {
            // WorkManager persists its output. Neither it nor Crashlytics should receive raw input or causes.
            val failure = failureMessage(ex)
            analytics.logError(IllegalStateException(failure))
            val args = when (ex) {
                is InsufficientMoneyException -> arrayOf(ex.missing.toString())
                else -> arrayOf()
            }
            Result.failure(
                workDataOf(
                    KEY_EXCEPTION to ex.javaClass.simpleName,
                    KEY_ERROR_MESSAGE to failure,
                    KEY_EXCEPTION_ARGS to args
                )
            )
        }
    }
}