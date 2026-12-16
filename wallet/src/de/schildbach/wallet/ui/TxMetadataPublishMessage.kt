package de.schildbach.wallet.ui

import android.content.res.Resources
import de.schildbach.wallet.service.platform.TxMetadataPublishStatus
import de.schildbach.wallet_test.R

internal data class TxMetadataPublishMessage(val title: String, val detail: String)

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
