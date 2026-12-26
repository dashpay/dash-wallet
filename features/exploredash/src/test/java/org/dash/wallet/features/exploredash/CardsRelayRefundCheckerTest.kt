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

package org.dash.wallet.features.exploredash

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.data.explore.PaidGiftCardOrder
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayRefundChecker
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.junit.Test
import java.io.IOException

/** Refunds of CardsRelay orders are recorded without their details being open (MO-1190). */
@ExperimentalCoroutinesApi
class CardsRelayRefundCheckerTest {
    private val payment = TxId.wrap("a1".repeat(32))
    private val otherPayment = TxId.wrap("a2".repeat(32))
    private val refund = TxId.wrap("b1".repeat(32))

    private val orders = MutableStateFlow(listOf(PaidGiftCardOrder(payment, "order-1")))
    private val dao = mockk<GiftCardDao>(relaxed = true) {
        every { observePaidOrders(ServiceName.CardsRelay, any()) } returns orders
    }
    private var session = 1
    private val repository = mockk<CardsRelayRepository> {
        coEvery { isUserSignedIn() } returns true
        coEvery { currentSession() } answers { session }
    }

    private fun TestScope.checker() = CardsRelayRefundChecker(dao, { repository }, backgroundScope)

    private fun TestScope.nextCheck() {
        advanceTimeBy(CardsRelayRefundChecker.CHECK_PERIOD)
        runCurrent()
    }

    private fun answer(vararg answers: GiftCardInfo) =
        coEvery { repository.getGiftCard("order-1") } returnsMany answers.map { listOf(it) }

    private fun delivered(partialRefundCards: Int? = null, partialRefundTxId: String? = null) = GiftCardInfo(
        id = "order-1",
        status = GiftCardStatus.FULFILLED,
        cardNumber = "1234",
        partialRefundCards = partialRefundCards,
        partialRefundTxId = partialRefundTxId
    )

    private fun refunded() = GiftCardInfo(
        id = "order-1",
        status = GiftCardStatus.REJECTED,
        rejectionReason = "REFUNDED",
        refundTxId = "$refund"
    )

    @Test
    fun aRefundSentAfterTheCardWasDelivered_isRecorded_thenNoLongerAskedFor() = runTest {
        answer(delivered(partialRefundCards = 1), delivered(partialRefundCards = 1, partialRefundTxId = "$refund"))
        checker().start()
        runCurrent()
        coVerify(exactly = 0) { dao.recordRefund(any(), any()) }

        nextCheck()
        coVerify(exactly = 1) { dao.recordRefund(payment, refund) }

        nextCheck()
        coVerify(exactly = 2) { repository.getGiftCard("order-1") }
    }

    @Test
    fun aDeliveredOrderWithNoRefund_isAskedForOnce() = runTest {
        answer(delivered())
        checker().start()
        runCurrent()
        nextCheck()
        coVerify(exactly = 1) { repository.getGiftCard("order-1") }
    }

    @Test
    fun aRefundTheOpenDetailsCouldNotSave_isRetried() = runTest {
        answer(delivered(), refunded())
        coEvery { dao.recordRefund(any(), any()) } throws IllegalStateException("database locked") andThen Unit
        val checker = checker()
        checker.start()
        runCurrent()

        checker.record(payment, refunded(), checker.nextQuestion())
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun aRefundOfAnOlderOrder_isRetriedToo_withoutAsking() = runTest {
        orders.value = emptyList()
        coEvery { repository.isUserSignedIn() } returns false
        coEvery { dao.recordRefund(any(), any()) } throws IllegalStateException("database locked") andThen Unit
        val checker = checker()
        checker.start()
        runCurrent()

        checker.record(payment, refunded(), checker.nextQuestion())
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }
        coVerify(exactly = 0) { repository.getGiftCard(any()) }
    }

    @Test
    fun anAnswerOvertakenByALaterOne_doesNotReplaceItsRefund_andTheOrderIsAskedForAgain() = runTest {
        val corrected = TxId.wrap("b2".repeat(32))
        val slow = CompletableDeferred<Unit>()
        var asked = 0
        coEvery { repository.getGiftCard("order-1") } coAnswers {
            if (++asked == 1) {
                slow.await()
                listOf(refunded())
            } else {
                listOf(refunded().copy(refundTxId = "$corrected"))
            }
        }
        val checker = checker()
        checker.start()
        runCurrent()

        checker.record(payment, refunded().copy(refundTxId = "$corrected"), checker.nextQuestion())
        slow.complete(Unit)
        runCurrent()
        coVerify(exactly = 0) { dao.recordRefund(payment, refund) }

        nextCheck()
        coVerify(exactly = 2) { dao.recordRefund(payment, corrected) }
    }

    @Test
    fun aRefundTheCheckCouldNotSave_isRetriedAtOnce_thenSoon() = runTest {
        val locked = IllegalStateException("database locked")
        answer(refunded())
        coEvery { dao.recordRefund(any(), any()) } throws locked andThenThrows locked andThen Unit
        checker().start()
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }

        advanceTimeBy(CardsRelayRefundChecker.SAVE_RETRY_PERIOD)
        runCurrent()
        coVerify(exactly = 3) { dao.recordRefund(payment, refund) }

        nextCheck()
        coVerify(exactly = 3) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun aLaterAnswerWithNoRefund_cancelsTheOneStillToBeSaved() = runTest {
        answer(refunded())
        coEvery { dao.recordRefund(any(), any()) } throws IllegalStateException("database locked")
        val checker = checker()
        checker.start()
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }

        checker.record(payment, delivered(), checker.nextQuestion())
        nextCheck()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun anAnswerThatArrivesAfterASignOut_isDropped_andTheNextSessionAsksAgain() = runTest {
        val slow = CompletableDeferred<Unit>()
        coEvery { repository.getGiftCard("order-1") } coAnswers {
            slow.await()
            listOf(refunded())
        }
        checker().start()
        runCurrent()

        session++
        slow.complete(Unit)
        runCurrent()
        coVerify(exactly = 0) { dao.recordRefund(any(), any()) }

        nextCheck()
        coVerify(exactly = 1) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun aRefundStillToBeSavedAtASignOut_isDropped_andTheNextSessionAsksAgain() = runTest {
        val locked = IllegalStateException("database locked")
        answer(refunded())
        coEvery { dao.recordRefund(any(), any()) } throws locked andThenThrows locked andThen Unit
        checker().start()
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }

        session++
        coEvery { repository.isUserSignedIn() } returns false
        advanceTimeBy(CardsRelayRefundChecker.SAVE_RETRY_PERIOD)
        runCurrent()
        coVerify(exactly = 2) { dao.recordRefund(payment, refund) }

        coEvery { repository.isUserSignedIn() } returns true
        nextCheck()
        coVerify(exactly = 2) { repository.getGiftCard("order-1") }
        coVerify(exactly = 3) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun anOrderOfAnotherEmail_doesNotKeepTheNextOneFromBeingChecked() = runTest {
        orders.value = listOf(PaidGiftCardOrder(otherPayment, null), PaidGiftCardOrder(payment, "order-1"))
        coEvery { repository.getGiftCardByTxId("$otherPayment") } throws
            CTXSpendException("not found", ServiceName.CardsRelay, 404, "{}")
        answer(refunded())
        checker().start()
        runCurrent()
        coVerify(exactly = 1) { dao.recordRefund(payment, refund) }
    }

    @Test
    fun noConnection_stopsTheCheck_andTheNextOneAsksAgain() = runTest {
        orders.value = listOf(PaidGiftCardOrder(payment, "order-1"), PaidGiftCardOrder(otherPayment, "order-2"))
        coEvery { repository.getGiftCard("order-1") } throws IOException("offline") andThen listOf(refunded())
        coEvery { repository.getGiftCard("order-2") } returns listOf(delivered())
        checker().start()
        runCurrent()
        coVerify(exactly = 0) { repository.getGiftCard("order-2") }

        nextCheck()
        coVerify(exactly = 1) { dao.recordRefund(payment, refund) }
        coVerify(exactly = 1) { repository.getGiftCard("order-2") }
    }

    @Test
    fun signedOut_nothingIsAsked_untilSignedInAgain() = runTest {
        coEvery { repository.isUserSignedIn() } returnsMany listOf(false, true)
        answer(refunded())
        checker().start()
        runCurrent()
        coVerify(exactly = 0) { repository.getGiftCard(any()) }

        nextCheck()
        coVerify(exactly = 1) { dao.recordRefund(payment, refund) }
    }
}
