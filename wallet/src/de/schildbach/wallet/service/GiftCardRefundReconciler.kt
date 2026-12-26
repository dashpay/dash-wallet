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

package de.schildbach.wallet.service

import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import org.dash.wallet.common.data.entity.GiftCardRefund
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import javax.inject.Inject

/** Titles the history rows of the payments that refund a gift card order ([GiftCardRefund]). */
class GiftCardRefundReconciler @Inject constructor(
    private val giftCardDao: GiftCardDao,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus
) {
    /** Emits when a refund is recorded. */
    fun observeRefunds(): Flow<List<GiftCardRefund>> = giftCardDao.observeRefunds()

    /** [titleRowsLocked], taking the row-write lock. */
    suspend fun titleRows(refundTitle: (String?) -> String, receivedTitle: String): Boolean =
        displayCacheRefreshBus.rowWrites.withLock { titleRowsLocked(refundTitle, receivedTitle) }

    /**
     * Titles the rows. Idempotent: a row that has its title is not written. Call it with
     * [DisplayCacheRefreshBus.rowWrites] held, so that a pass with an older refund can't write over a newer
     * one's title, and right after a write that renders whole rows from the transaction alone.
     *
     * @param refundTitle the title of a refund, by its order's merchant (null when unknown)
     * @param receivedTitle the title given back to a row that turned out not to be the refund
     * @return whether a title was written
     */
    suspend fun titleRowsLocked(refundTitle: (String?) -> String, receivedTitle: String): Boolean {
        val refunds = giftCardDao.getRefunds()
        val refundTxIds = refunds.mapTo(HashSet()) { it.refundTxId }
        var changed = false

        for (refund in refunds) {
            val replaced = refund.labeledTxId?.takeIf { it != refund.refundTxId && it !in refundTxIds } ?: continue
            changed = txDisplayCacheDao.updateReceivedTitle(replaced.toString(), receivedTitle) > 0 || changed
        }
        for (refund in refunds) {
            val txId = refund.refundTxId
            val merchant = giftCardDao.getCardForTransaction(refund.paymentTxId.bytes).firstOrNull()?.merchantName
            // recorded first: a title written without it could not be taken back
            if (refund.labeledTxId != txId) giftCardDao.setRefundLabeled(refund.paymentTxId, txId)
            changed = txDisplayCacheDao.updateReceivedTitle(txId.toString(), refundTitle(merchant)) > 0 || changed
        }
        return changed
    }
}
