package de.schildbach.wallet.ui

import android.content.res.Resources
import androidx.work.WorkInfo
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.Status
import de.schildbach.wallet.service.platform.TxMetadataPublishStatus
import de.schildbach.wallet_test.R

internal data class TxMetadataPublishMessage(val title: String, val detail: String, val warning: Boolean = false)

internal fun Resources.txMetadataPublishMessage(status: TxMetadataPublishStatus): TxMetadataPublishMessage =
    when (status) {
        TxMetadataPublishStatus.PENDING -> TxMetadataPublishMessage(
            getString(R.string.tx_metadata_publish_pending), getString(R.string.tx_metadata_publish_pending_detail)
        )
        TxMetadataPublishStatus.RETRY_QUEUED -> TxMetadataPublishMessage(
            getString(R.string.tx_metadata_publish_queued), getString(R.string.tx_metadata_publish_queued_detail)
        )
        TxMetadataPublishStatus.CHECKING -> TxMetadataPublishMessage(
            getString(R.string.tx_metadata_publish_checking), getString(R.string.tx_metadata_publish_checking_detail)
        )
    }

/** The journal takes priority. A pending confirmation must never suggest submitting another create. */
internal fun Resources.txMetadataSaveMessage(
    pending: TxMetadataPublishStatus?, work: Resource<WorkInfo>?, futureFailed: Boolean
): TxMetadataPublishMessage? {
    if (pending != null) return txMetadataPublishMessage(pending)
    if (work?.status == Status.ERROR) return TxMetadataPublishMessage(
        getString(R.string.tx_metadata_save_failed), getString(R.string.tx_metadata_save_failed_detail), true
    )
    if (work?.status == Status.LOADING) {
        val info = work.data
        if (info?.state != WorkInfo.State.ENQUEUED || info.runAttemptCount == 0) return null
    } else if (!futureFailed) return null
    return TxMetadataPublishMessage(
        getString(R.string.tx_metadata_save_retry), getString(R.string.tx_metadata_save_retry_detail), true
    )
}
