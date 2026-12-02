/*
 * Copyright 2024 Dash Core Group.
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

package de.schildbach.wallet.service

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.util.toTxId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bitcoinj.core.Transaction
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-time copy of the exchange rates the held dashj wallet carries on its
 * transactions into the `transaction_metadata` table.
 *
 * The metadata table is where the history reads a transaction's historical rate
 * from. A rate reached it only as a side effect of the dashj engine handling the
 * transaction ([WalletTransactionMetadataProvider.syncTransaction]). That engine
 * is held after the cutover, so a rate it never copied would stay in the dashj
 * wallet file alone.
 *
 * The copy is local: it writes the rate columns and queues nothing for Platform
 * ([WalletTransactionMetadataProvider.copyRateIfMissing]). These are past
 * transactions, and uploading them is the user's "Past" save, which reads the
 * table this pass fills. That save skips every transaction older than the last
 * one, so a pass that has rates to copy clears
 * [DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE]: the next Past save looks
 * at the whole history again and uploads what differs from Platform.
 *
 * The pass runs once per install: on the launch that commits the cutover, or,
 * for an install that cut over in an earlier version, on its first launch with
 * this code. It is requested on every launch ([runOnceAsync]) and does nothing
 * once [DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA] is set. It needs no
 * cutover check of its own: before the cutover the dashj engine does the same
 * copy per transaction, and a fresh or restored wallet's dashj side holds no
 * transactions.
 *
 * Only a missing rate is written. A rate the table already has is left as it is,
 * also when the dashj transaction carries a different one.
 */
@Singleton
class DashjRateMigration @Inject constructor(
    private val walletData: WalletData,
    private val transactionMetadataDao: TransactionMetadataDao,
    private val metadataProvider: WalletTransactionMetadataProvider,
    private val dashPayConfig: DashPayConfig,
    private val scope: CoroutineScope
) {
    /** Single flight: a second request while a pass runs waits, then finds the latch set. */
    private val running = Mutex()

    /** The requested pass, if one is under way. Guarded by this. */
    private var job: Job? = null

    /** Latched by [stopForWalletWipe] until [resumeAfterWalletWipe]: no pass starts or continues. */
    @Volatile
    private var wipeStopped = false

    /** Request the pass. Returns at once; never throws. One at a time; refused during a wallet wipe. */
    fun runOnceAsync() {
        synchronized(this) {
            if (wipeStopped || job?.isActive == true) return
            job = scope.launch {
                try {
                    runOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("copy of dashj exchange rates to the metadata table failed; retried next launch", e)
                }
            }
        }
    }

    /**
     * Request the pass and wait until it has ended, whichever way: done, failed,
     * refused or cancelled. For a "Past" save, which must not scan before the
     * rates are in the table. The pass stays this class's own job, so a wallet
     * wipe still cancels and joins it. The caller reads
     * [DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA] afterwards for the outcome.
     */
    suspend fun runOnceAndAwait() {
        runOnceAsync()
        synchronized(this) { job }?.join()
    }

    /**
     * Reset Wallet: cancel the pass and wait until it has stopped, before the
     * tables and configs of this wallet are cleared. A pass left running would
     * write a row of the wiped wallet into the cleared table, or set the
     * done-flag in the cleared config.
     */
    suspend fun stopForWalletWipe() {
        val running = synchronized(this) {
            wipeStopped = true
            job.also { job = null }
        }
        running?.cancelAndJoin()
    }

    /** The wipe finished: the next wallet's launch may request the pass again. */
    fun resumeAfterWalletWipe() {
        wipeStopped = false
    }

    /**
     * Run the pass unless it has run. Returns the number of rates copied, or null
     * when nothing was attempted (already done, or no wallet loaded yet). The
     * latch is set only when every missing rate was written, so a failed
     * transaction is retried on the next launch; one already copied is skipped
     * then, since the table has its rate.
     */
    internal suspend fun runOnce(): Int? = running.withLock {
        if (wipeStopped) return null
        // An unreadable store throws: no pass this launch, none recorded as done.
        if (dashPayConfig.getPreservingErrors(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA) == true) return null
        val wallet = walletData.wallet ?: return null
        val rated = wallet.getTransactions(true).filter { it.exchangeRate != null }
        val stored = HashSet<String>()
        for (chunk in rated.map { it.txId.toTxId() }.chunked(500)) {
            transactionMetadataDao.loadHistoricalRates(chunk).mapTo(stored) { it.txId.toString() }
        }
        val missing = txsMissingStoredRate(rated, stored)
        // Before the first rate is written, so a process death mid-pass cannot leave
        // copied rates behind the mark; and again after the last one, for a Past
        // save that ran during the pass and set the mark past them.
        if (missing.isNotEmpty()) reopenPastSave()
        var failed = 0
        for (tx in missing) {
            // A cancelled pass (wallet wipe) stops between transactions too.
            currentCoroutineContext().ensureActive()
            try {
                // Fills in the rate of a row that has none, or creates the row.
                // Nothing else of the row is touched and nothing is queued.
                metadataProvider.copyRateIfMissing(tx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                log.warn("could not copy the exchange rate of tx {}", tx.txId, e)
            }
        }
        if (missing.isNotEmpty()) reopenPastSave()
        if (failed == 0) dashPayConfig.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, true)
        log.info(
            "dashj exchange rates: {} transaction(s) carry one, {} were missing from the metadata table, " +
                "{} copied, {} failed{}",
            rated.size, missing.size, missing.size - failed, failed,
            if (failed == 0) "" else " (retried next launch)"
        )
        missing.size - failed
    }

    /** Make every transaction eligible for the next "Past" save again; see the class doc. */
    private suspend fun reopenPastSave() {
        dashPayConfig.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, 0L)
    }

    companion object {
        private val log = LoggerFactory.getLogger(DashjRateMigration::class.java)
    }
}

/**
 * The [rated] dashj transactions whose rate the metadata table does not hold
 * yet ([storedTxIds]: the ids, as [org.bitcoinj.core.Sha256Hash.toString] prints
 * them, of the rows that have one). Pure.
 */
internal fun txsMissingStoredRate(rated: List<Transaction>, storedTxIds: Set<String>): List<Transaction> =
    rated.filter { it.txId.toString() !in storedTxIds }
