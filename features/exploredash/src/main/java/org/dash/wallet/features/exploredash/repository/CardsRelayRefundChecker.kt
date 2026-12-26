/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.features.exploredash.repository

import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.dashspend.model.namedRefund
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.data.explore.PaidGiftCardOrder
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Records the refunds of CardsRelay orders whether or not their details are open: a refund can be sent after
 * the card was delivered, or while the app is closed. Each recent order is asked for until its refund is
 * recorded or none is to come; which orders that holds for is kept for this process only, so each launch asks
 * again and no refund depends on a check that was interrupted.
 */
@Singleton
class CardsRelayRefundChecker @Inject constructor(
    private val giftCardDao: GiftCardDao,
    // Lazy: not built at app start, nor for a wallet without an order
    private val lazyRepository: Lazy<CardsRelayRepository>,
    private val scope: CoroutineScope
) {
    companion object {
        private val log = LoggerFactory.getLogger(CardsRelayRefundChecker::class.java)

        /** Older orders are left alone. */
        internal val ORDER_AGE = 30.days
        internal val CHECK_PERIOD = 15.minutes

        /** After a refund that could not be saved. */
        internal val SAVE_RETRY_PERIOD = 1.minutes
    }

    /** When CardsRelay was asked, and in which signed-in session. */
    class Question internal constructor(internal val number: Long, internal val session: Int)

    private class UnsavedRefund(val refundTxId: TxId, val session: Int)

    /** Orders with nothing left to ask, by the transaction that paid them. */
    private val done = ConcurrentHashMap.newKeySet<TxId>()

    /** Refunds that could not be saved, by payment: saved later without asking again, however old the order is. */
    private val unsaved = ConcurrentHashMap<TxId, UnsavedRefund>()
    private val saveFailed = Channel<Unit>(Channel.CONFLATED)

    // The open details and the check can ask for the same order at once. The answer to the later question wins
    private val recording = Mutex()
    private val questions = AtomicLong()
    private val lastRecorded = HashMap<TxId, Long>()
    private var job: Job? = null
    private val repository get() = lazyRepository.get()

    /** Starts the checks, once per process. */
    @Synchronized
    fun start() {
        if (job != null) return
        val since = System.currentTimeMillis() - ORDER_AGE.inWholeMilliseconds
        job = scope.launch {
            giftCardDao.observePaidOrders(ServiceName.CardsRelay, since)
                .distinctUntilChanged()
                .retryWhen { e, _ ->
                    log.error("CardsRelay orders could not be read", e)
                    delay(SAVE_RETRY_PERIOD)
                    true
                }
                .collectLatest { orders ->
                    // a wallet reset clears the recorded refunds with the orders
                    done.retainAll(orders.mapTo(HashSet()) { it.txId })
                    while (true) {
                        saveUnsaved()
                        checkOrders(orders)
                        val period = if (unsaved.isEmpty()) CHECK_PERIOD else SAVE_RETRY_PERIOD
                        withTimeoutOrNull(period) { saveFailed.receive() }
                    }
                }
        }
    }

    /** Take it before asking CardsRelay for an order, for [record]. */
    suspend fun nextQuestion(): Question {
        val session = repository.currentSession()
        return Question(questions.incrementAndGet(), session)
    }

    /**
     * Keeps the refund [order] names, CardsRelay's answer to [question] about the order paid by [txId]. One
     * that can't be saved is retried. An answer that arrives after its session ended is dropped.
     */
    suspend fun record(txId: TxId, order: GiftCardInfo, question: Question) {
        val failed = recording.withLock {
            if (question.session != repository.currentSession()) return
            if (question.number < (lastRecorded[txId] ?: 0L)) {
                // asked before the answer already recorded: neither is known to be the newer, so ask again
                done.remove(txId)
                return
            }
            lastRecorded[txId] = question.number
            val refundTxId = order.namedRefund()
            if (refundTxId != null) {
                !save(txId, refundTxId, question.session)
            } else {
                // an earlier refund still to be saved is no longer CardsRelay's answer
                unsaved.remove(txId)
                if (order.canStillBeRefunded()) done.remove(txId) else done.add(txId)
                false
            }
        }
        if (failed) saveFailed.trySend(Unit)
    }

    /** @return whether it was saved; if not, it is kept in [unsaved] */
    private suspend fun save(txId: TxId, refundTxId: TxId, session: Int): Boolean = try {
        giftCardDao.recordRefund(txId, refundTxId)
        unsaved.remove(txId)
        done.add(txId)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not record the refund of the order paid by {}", txId, e)
        unsaved[txId] = UnsavedRefund(refundTxId, session)
        // nothing to ask: the refund is known
        done.add(txId)
        false
    }

    private suspend fun saveUnsaved() {
        for (txId in unsaved.keys.toList()) {
            recording.withLock {
                val refund = unsaved[txId] ?: return@withLock
                if (refund.session == repository.currentSession()) {
                    save(txId, refund.refundTxId, refund.session)
                } else {
                    // the session it was asked in has ended: the next one asks for itself
                    unsaved.remove(txId)
                    done.remove(txId)
                }
            }
        }
    }

    private suspend fun checkOrders(orders: List<PaidGiftCardOrder>) {
        val open = orders.filter { it.txId !in done }
        try {
            if (open.isEmpty() || !repository.isUserSignedIn()) return
            for (order in open) {
                val question = nextQuestion()
                lookUp(order)?.let { record(order.txId, it, question) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // no connection, a session that ended, too many requests: the next check asks again
            log.warn("CardsRelay refund check stopped: {}", e.message)
        }
    }

    /**
     * Null when only this order can't be read (it belongs to another email, or isn't known yet). Throws when
     * asking for the others would fail too.
     */
    private suspend fun lookUp(order: PaidGiftCardOrder): GiftCardInfo? = try {
        val cards = order.orderId?.let { repository.getGiftCard(it) }
            ?: repository.getGiftCardByTxId(order.txId.toString())
        cards.firstOrNull()
    } catch (e: CancellationException) {
        throw e
    } catch (e: CTXSpendException) {
        val code = e.errorCode
        if (code == null || code == 401 || code == 429 || code >= 500) throw e
        null
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        log.warn("CardsRelay's answer for the order paid by {} could not be read", order.txId, e)
        null
    }

    /** For an order that names no refund yet. */
    private fun GiftCardInfo.canStillBeRefunded(): Boolean = when (status) {
        GiftCardStatus.FULFILLED -> (partialRefundCards ?: 0) > 0
        GiftCardStatus.REJECTED ->
            rejectionReason == CardsRelayConstants.REASON_REFUNDED ||
                rejectionReason in CardsRelayConstants.REFUND_TO_COME
        else -> true
    }
}
