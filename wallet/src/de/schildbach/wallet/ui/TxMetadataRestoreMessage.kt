package de.schildbach.wallet.ui

import android.content.res.Resources
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Phase
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Result
import de.schildbach.wallet_test.R

internal data class TxMetadataRestoreMessage(
    val title: String,
    val detail: String,
    val warning: Boolean,
    val fraction: Float?
)

/** Shared by Transaction metadata settings and Network Monitor. Totals refer to documents, not items. */
internal fun Resources.txMetadataRestoreMessage(status: TxMetadataRestoreStatus): TxMetadataRestoreMessage? =
    with(status) {
        if (phase == Phase.IDLE) return null
        val title = when (result) {
            null -> R.string.tx_metadata_restoring
            Result.COMPLETE -> R.string.tx_metadata_restore_complete
            Result.INCOMPLETE -> R.string.tx_metadata_restore_incomplete
            Result.FAILED -> R.string.tx_metadata_restore_failed
            Result.CANCELLED -> R.string.tx_metadata_restore_cancelled
        }
        val detail = when (result) {
            Result.FAILED -> when (phase) {
                Phase.FETCHING -> getString(R.string.tx_metadata_restore_failed_page, pages + 1, fetched)
                Phase.DECRYPTING -> getString(R.string.tx_metadata_restore_failed_read)
                Phase.IMPORTING -> getString(R.string.tx_metadata_restore_failed_import, applied, pending)
                else -> getString(R.string.tx_metadata_restore_failed_other)
            }
            Result.INCOMPLETE -> getString(R.string.tx_metadata_restore_skipped, fetched, applied, skipped)
            Result.COMPLETE, Result.CANCELLED -> getString(R.string.tx_metadata_restore_totals, fetched, applied)
            null -> when (phase) {
                Phase.FETCHING -> getString(R.string.tx_metadata_restore_fetching, pages + 1, fetched)
                Phase.DECRYPTING -> getString(R.string.tx_metadata_restore_decrypting, checked, fetched)
                Phase.IMPORTING -> getString(R.string.tx_metadata_restore_importing, applied, pending)
                Phase.FINALIZING -> getString(R.string.tx_metadata_restore_finalizing)
                else -> getString(R.string.tx_metadata_restore_preparing)
            }
        }
        val fraction = when {
            result != null -> null
            phase == Phase.DECRYPTING && fetched > 0 -> checked.toFloat() / fetched
            phase == Phase.IMPORTING && pending > 0 -> applied.toFloat() / pending
            else -> null
        }
        TxMetadataRestoreMessage(getString(title), detail, result == Result.FAILED || result == Result.INCOMPLETE, fraction)
    }
