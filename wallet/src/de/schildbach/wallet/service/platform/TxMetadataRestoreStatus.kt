package de.schildbach.wallet.service.platform

/** Counts for one restore attempt. Never expose document contents, IDs or SDK errors to the UI. */
data class TxMetadataRestoreStatus(
    val phase: Phase = Phase.IDLE,
    val result: Result? = null,
    val pages: Int = 0,
    val fetched: Int = 0,
    val checked: Int = 0,
    val skipped: Int = 0,
    val pending: Int = 0,
    val applied: Int = 0
) {
    enum class Phase { IDLE, PREPARING, FETCHING, DECRYPTING, IMPORTING, FINALIZING }
    enum class Result { COMPLETE, INCOMPLETE, FAILED, CANCELLED }
}
