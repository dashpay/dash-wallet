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

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import de.schildbach.wallet.transactions.toTxInfo
import de.schildbach.wallet.util.toSha256Hash
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCardRefund
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * Finds the payments that refund a gift card order and titles their history rows.
 *
 * The refund address alone doesn't prove a refund: after the SDK cutover orders share it with each other and
 * with the Receive screen until it is paid (https://github.com/dashpay/dash-wallet/issues/1885). So the amount
 * has to fit too, and a payment that fits two orders, or two payments that fit one, are left alone, also when
 * the second one arrives after a match. A refund the provider names ([GiftCardDao.setNamedRefund]) needs no
 * matching.
 */
class GiftCardRefundReconciler @Inject constructor(
    private val giftCardDao: GiftCardDao,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val sdkTxMetadataSource: SdkTxMetadataSource,
    private val walletData: WalletData,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus
) {
    companion object {
        private val log = LoggerFactory.getLogger(GiftCardRefundReconciler::class.java)

        /** The most a refund falls short of the payment: the network fee it was sent with. */
        const val MAX_REFUND_FEE_DUFFS = 20_000L

        /** How much earlier than its payment a refund can be dated: one may carry a block's time, the other ours. */
        const val TIME_SLACK_MS = 2 * 60 * 60 * 1000L
    }

    /**
     * @property rowsChanged a title was written
     * @property complete false when a payment's addresses couldn't be read, so it has to be checked again
     */
    data class Result(val rowsChanged: Boolean, val complete: Boolean)

    /** Emits when an order is recorded or its refund becomes known. */
    fun observeRefunds(): Flow<List<GiftCardRefund>> = giftCardDao.observeRefunds()

    /**
     * Matches what can be matched, then titles the rows. Idempotent: a settled refund is read, not written.
     *
     * @param refundTitle the title of a refund, by its order's merchant (null when unknown)
     * @param receivedTitle the title given back to a row that turned out not to be the refund
     */
    suspend fun reconcile(refundTitle: (String?) -> String, receivedTitle: String): Result {
        val complete = matchOpenOrders()
        return Result(rowsChanged = titleRows(refundTitle, receivedTitle), complete = complete)
    }

    private suspend fun matchOpenOrders(): Boolean {
        val open = giftCardDao.getOpenRefunds()
        val known = giftCardDao.getKnownRefunds()
        val named = known.filter { it.isNamed }.mapNotNullTo(HashSet()) { it.refundTxId }
        val addresses = HashMap<TxId, List<String>?>()
        // orders a payment that may fit could not be checked for
        val undecided = HashSet<TxId>()
        val matches = LinkedHashSet<Pair<GiftCardRefund, TxId>>()

        for (order in open) {
            val address = order.address ?: continue
            val amountDuffs = order.amountDuffs ?: continue
            // An earlier match still fits, even while its row or its addresses can't be read. Counted again, so
            // that a payment or an order that arrived since can make it ambiguous.
            order.refundTxId?.takeIf { it !in named }?.let { matches += order to it }
            // no row: the payment was never sent, or isn't known yet
            val payment = txDisplayCacheDao.getEntriesByIds(listOf(order.paymentTxId.toString())).firstOrNull()
            if (payment == null || payment.hasErrors) continue
            val received = txDisplayCacheDao.getReceivedBetween(
                minDuffs = (amountDuffs - MAX_REFUND_FEE_DUFFS).coerceAtLeast(1),
                maxDuffs = amountDuffs,
                sinceMs = payment.time - TIME_SLACK_MS
            )
            for (row in received) {
                val txId = TxId.wrap(row.rowId)
                if (txId in named || txId == order.refundTxId) continue
                if (txId !in addresses) addresses[txId] = outputAddresses(txId)
                val paidTo = addresses[txId]
                if (paidTo == null) {
                    // only a store that is open and doesn't hold the payment has answered
                    if (sdkTxMetadataSource.presenceOf(txId) != SdkTxPresence.ABSENT) undecided += order.paymentTxId
                } else if (address in paidTo) {
                    matches += order to txId
                }
            }
        }

        val fits = unambiguousRefunds(matches.toList()).associate { (order, txId) -> order.paymentTxId to txId }
        for (order in open) {
            val refundTxId = fits[order.paymentTxId]
            if (refundTxId == order.refundTxId) continue
            if (refundTxId != null && order.paymentTxId in undecided) continue
            setMatchedRefund(order, refundTxId)
        }
        // a card was delivered after all
        val openIds = open.mapTo(HashSet()) { it.paymentTxId }
        known.filter { !it.isNamed && it.refundTxId != null && it.paymentTxId !in openIds }
            .forEach { setMatchedRefund(it, null) }
        return undecided.isEmpty()
    }

    private suspend fun setMatchedRefund(order: GiftCardRefund, refundTxId: TxId?) {
        if (giftCardDao.setMatchedRefund(order.paymentTxId, refundTxId) == 0) return
        if (refundTxId != null) {
            log.info("{} refunds the gift card order paid by {}", refundTxId, order.paymentTxId)
        } else {
            log.info("{} no longer counts as the refund of the order paid by {}", order.refundTxId, order.paymentTxId)
        }
    }

    /** The addresses [txId] pays, from the SDK store or else the dashj wallet; null when neither can say. */
    private suspend fun outputAddresses(txId: TxId): List<String>? {
        sdkTxMetadataSource.addressesOf(txId)?.let { return it.outputAddresses }
        val tx = walletData.wallet?.getTransaction(txId.toSha256Hash()) ?: return null
        return tx.toTxInfo(walletData.transactionBag, walletData.networkParameters).outputs.mapNotNull { it.address }
    }

    private suspend fun titleRows(refundTitle: (String?) -> String, receivedTitle: String): Boolean {
        if (giftCardDao.getKnownRefunds().isEmpty()) return false
        // read again under the lock, so a pass with an older refund can't write over a newer one's title
        return displayCacheRefreshBus.rowWrites.withLock {
            val refunds = giftCardDao.getKnownRefunds()
            val refundTxIds = refunds.mapNotNullTo(HashSet()) { it.refundTxId }
            var changed = false

            for (refund in refunds) {
                val replaced = refund.labeledTxId?.takeIf { it != refund.refundTxId } ?: continue
                if (replaced !in refundTxIds) {
                    changed = txDisplayCacheDao.updateReceivedTitle(replaced.toString(), receivedTitle) > 0 || changed
                }
                giftCardDao.setRefundLabeled(refund.paymentTxId, null)
            }
            for (refund in refunds) {
                val txId = refund.refundTxId ?: continue
                val merchant = giftCardDao.getCardForTransaction(refund.paymentTxId.bytes).firstOrNull()?.merchantName
                // recorded first: a title written without it could not be taken back
                if (refund.labeledTxId != txId) giftCardDao.setRefundLabeled(refund.paymentTxId, txId)
                changed = txDisplayCacheDao.updateReceivedTitle(txId.toString(), refundTitle(merchant)) > 0 || changed
            }
            changed
        }
    }
}

/** The [matches] whose order fits one payment only and whose payment fits one order only. */
internal fun unambiguousRefunds(matches: List<Pair<GiftCardRefund, TxId>>): List<Pair<GiftCardRefund, TxId>> {
    val perOrder = matches.groupingBy { it.first.paymentTxId }.eachCount()
    val perPayment = matches.groupingBy { it.second }.eachCount()
    return matches.filter { (order, txId) -> perOrder[order.paymentTxId] == 1 && perPayment[txId] == 1 }
}
