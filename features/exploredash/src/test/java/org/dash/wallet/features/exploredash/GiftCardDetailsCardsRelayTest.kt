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

package org.dash.wallet.features.exploredash

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteFullException
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayRefundChecker
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsViewModel
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardUIState
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.showsError
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.showsTimeoutError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.KStubbing
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doReturnConsecutively
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The gift card sheet for a CardsRelay order: check rate, underpaid and refunded orders, no stored order id. */
@ExperimentalCoroutinesApi
class GiftCardDetailsCardsRelayTest {
    private val txId = "cd".repeat(32)
    private val orderId = "order-1"
    private val scheduler = TestCoroutineScheduler()
    private val viewModels = mutableListOf<GiftCardDetailsViewModel>()
    private lateinit var giftCardDao: GiftCardDao
    private lateinit var metadataProvider: TransactionMetadataProvider
    private lateinit var analytics: AnalyticsService

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        cancelAndAwait(viewModels.map { it.viewModelScope.coroutineContext.job }, scheduler)
        Dispatchers.resetMain()
    }

    private fun signedIn(answers: KStubbing<CardsRelayRepository>.() -> Unit): CardsRelayRepository = mock {
        onBlocking { isUserSignedIn() } doReturn true
        onBlocking { getAccountEmail() } doReturn "user@example.com"
        onBlocking { currentSession() } doReturn 1
        answers()
    }

    private fun viewModel(
        cardsRelayRepository: CardsRelayRepository,
        note: String? = orderId,
        // a provider that becomes known only later (a restored card), else CardsRelay from the start
        lateMetadata: MutableStateFlow<TransactionMetadata?>? = null
    ): GiftCardDetailsViewModel {
        // paid, not delivered yet: no number or link
        val pendingCard = GiftCard.fromHex(txId, merchantName = "Merchant", price = 10.0, note = note)
        giftCardDao = mock<GiftCardDao> {
            on { observeCardForTransaction(any()) } doReturn flowOf(listOf(pendingCard))
            onBlocking { getCardForTransaction(any()) } doReturn listOf(pendingCard)
        }
        val metadata = mock<TransactionMetadata> {
            on { service } doReturn ServiceName.CardsRelay
        }
        val metadataProvider = mock<TransactionMetadataProvider> {
            if (lateMetadata == null) {
                on { observeTransactionMetadata(any<TxId>()) } doReturn emptyFlow()
                onBlocking { getTransactionMetadata(any<TxId>()) } doReturn metadata
            } else {
                on { observeTransactionMetadata(any<TxId>()) } doReturn lateMetadata
                onBlocking { getTransactionMetadata(any<TxId>()) } doAnswer { lateMetadata.value }
            }
        }
        return GiftCardDetailsViewModel(
            mock(),
            CoroutineScope(Dispatchers.Unconfined),
            giftCardDao,
            metadataProvider,
            mock(),
            mock(),
            mock(),
            cardsRelayRepository,
            mock(),
            mock(),
            CardsRelayRefundChecker(giftCardDao, { cardsRelayRepository }, mock())
        ).also { viewModels.add(it) }
    }

    /** Runs the poll ticker until [done]: the lookup itself runs on Dispatchers.IO, in real time. */
    private fun GiftCardDetailsViewModel.awaitState(done: (GiftCardUIState) -> Boolean): GiftCardUIState {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            val state = uiState.value
            if (done(state)) {
                return state
            }
            check(System.currentTimeMillis() < deadline) { "timed out waiting, state: $state" }
            Thread.sleep(10)
        }
    }

    private fun rejected(reason: String, refundTxId: String? = null, refundAmount: String? = null) = listOf(
        GiftCardInfo(
            id = orderId,
            status = GiftCardStatus.REJECTED,
            rejectionReason = reason,
            refundTxId = refundTxId,
            refundCryptoAmount = refundAmount
        )
    )

    @Test
    fun cardsRelay_slowsToEvery15Seconds_after30Seconds_othersAsBefore() {
        val period = { elapsed: kotlin.time.Duration, isCardsRelay: Boolean ->
            GiftCardDetailsViewModel.pollPeriod(elapsed, isCardsRelay)
        }
        assertEquals(0.5.seconds, period(29.seconds, true))
        assertEquals(15.seconds, period(30.seconds, true))
        assertEquals(15.seconds, period(3.seconds * 3600, true))
        // CTX and PiggyCards keep their rate
        assertEquals(0.5.seconds, period(30.seconds, false))
        assertEquals(5.seconds, period(60.seconds, false))
    }

    @Test
    fun underpaid_saysCardsRelayAcceptsOrRefunds_andKeepsChecking() {
        val cardsRelay = signedIn {
            onBlocking { getGiftCard(orderId) } doReturnConsecutively listOf(
                rejected("UNDERPAID"),
                // CardsRelay accepted a payment that was only slightly short
                listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
            )
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        val underpaid = viewModel.awaitState { it.status == GiftCardStatus.REJECTED }
        val error = underpaid.error as CTXSpendException
        assertEquals(R.string.gift_card_order_underpaid, error.resourceString?.resourceId)
        // nothing to report and nothing more to send
        assertTrue(error.isRefund)
        assertFalse(underpaid.pollingStopped)

        val paid = viewModel.awaitState { it.status == GiftCardStatus.PAID }
        assertFalse(paid.pollingStopped)
    }

    @Test
    fun refunded_showsTheTransactionAndAmount_onlyWhenGiven() {
        val cases = listOf(
            rejected("REFUNDED", "3f2a", "0.4999") to
                Pair(R.string.gift_card_refunded_amount_tx, listOf<Any>("0.4999", "3f2a")),
            rejected("REFUNDED", "3f2a") to Pair(R.string.gift_card_refunded_tx, listOf<Any>("3f2a")),
            rejected("REFUNDED", refundAmount = "0.4999") to
                Pair(R.string.gift_card_refunded_amount, listOf<Any>("0.4999")),
            // the refund object can be missing: REFUNDED alone confirms the refund
            rejected("REFUNDED") to Pair(R.string.gift_card_refunded, listOf<Any>())
        )
        cases.forEach { (answer, expected) ->
            val cardsRelay = signedIn { onBlocking { getGiftCard(orderId) } doReturn answer }
            val viewModel = viewModel(cardsRelay)
            viewModel.init(txId)

            val state = viewModel.awaitState { it.status == GiftCardStatus.REJECTED }
            val message = (state.error as CTXSpendException).resourceString
            assertEquals(expected.first, message?.resourceId)
            assertEquals(expected.second, message?.args)
            // REFUNDED is final
            assertTrue(state.pollingStopped)
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun noStoredOrderId_findsTheOrderByItsTransaction_throughThe404sBeforeItIsRecorded() {
        val notFound = CTXSpendException(
            "CardsRelay error 404 GET /gift-cards",
            ServiceName.CardsRelay,
            404,
            """{"code":"NOT_FOUND","message":"Order not found"}"""
        )
        var lookups = 0
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doAnswer {
                // CardsRelay answers 404 until it has recorded the payment
                if (++lookups <= 2) throw notFound
                listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
            }
        }
        val viewModel = viewModel(cardsRelay, note = null)
        viewModel.init(txId)

        val state = viewModel.awaitState { it.status == GiftCardStatus.PAID }

        assertFalse(state.accountRequired)
        assertFalse(state.pollingStopped)
        // named, so a support report about it leaves out what redeems the card
        assertEquals(ServiceName.CardsRelay, (state.error as CTXSpendException).serviceName)
        verifyBlocking(cardsRelay, atLeast(3)) { getGiftCardByTxId(txId) }
        verifyBlocking(cardsRelay, never()) { getGiftCard(any()) }
    }

    @Test
    fun noStoredOrderId_andManyNotFound_saysItMayBeAnotherEmailsOrder_andKeepsAsking() {
        val notFound = CTXSpendException(
            "CardsRelay error 404 GET /gift-cards",
            ServiceName.CardsRelay,
            404,
            """{"code":"NOT_FOUND","message":"Order not found"}"""
        )
        var lookups = 0
        var found = false
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doAnswer {
                lookups++
                if (!found) throw notFound
                listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
            }
        }
        val viewModel = viewModel(cardsRelay, note = null)
        viewModel.init(txId)

        val notice = viewModel.awaitState { it.accountRequired }
        assertEquals(GiftCardDetailsViewModel.TX_NOT_FOUND_READS_TO_SHOW, lookups)
        assertEquals(R.string.gift_card_order_other_account, notice.notice?.resourceId)
        assertFalse(notice.pollingStopped)

        // the user signs in with the right email: the next answer clears the notice
        found = true
        val answered = viewModel.awaitState { it.status == GiftCardStatus.PAID }
        assertFalse(answered.accountRequired)
        assertEquals(null, answered.notice)
    }

    @Test
    fun aClosedOrderStillWatched_showsItsMessage_withoutWaiting() {
        val underpaid = GiftCardUIState(
            status = GiftCardStatus.REJECTED,
            queries = 1,
            pollingStopped = false,
            error = CTXSpendException(
                org.dash.wallet.common.util.ResourceString(R.string.gift_card_order_underpaid),
                null,
                ServiceName.CardsRelay
            )
        )
        assertTrue(showsError(underpaid, 60))
        assertFalse(showsTimeoutError(underpaid, 60))
    }

    @Test
    fun onlyACardsRelayOrder_hasAHelpPage() {
        val viewModel = viewModel(mock())
        val card = GiftCard.fromHex(txId, note = "f5178c6b-d45c-4a79")
        val order = GiftCardUIState(giftCards = listOf(card), serviceName = ServiceName.CardsRelay)
        val page = "https://cardsrelay.com/order-help?orderId="

        assertEquals(page + "f5178c6b-d45c-4a79", viewModel.orderHelpUrl(order))
        // an id can't add anything to the address
        assertEquals(
            page + "a%26email%3Db",
            viewModel.orderHelpUrl(order.copy(giftCards = listOf(card.copyCard(note = "a&email=b"))))
        )
        assertEquals(null, viewModel.orderHelpUrl(order.copy(serviceName = ServiceName.CTXSpend)))
        assertEquals(null, viewModel.orderHelpUrl(order.copy(giftCards = listOf(card.copyCard(note = null)))))
        assertEquals(null, viewModel.orderHelpUrl(order.copy(giftCards = emptyList())))
    }

    @Test
    fun theWaitingMessage_followsCardsRelaysTimer_notTheNumberOfAnswers() {
        val paid = GiftCardUIState(
            status = GiftCardStatus.PAID,
            queries = 40,
            error = CTXSpendException("gift card status paid, not fulfilled")
        )
        assertFalse(showsTimeoutError(paid, 60))
        assertTrue(showsTimeoutError(paid.copy(isTakingLonger = true), 60))
        assertTrue(showsError(paid.copy(isTakingLonger = true), 60))
        // CTX and PiggyCards: still after 60 answers
        assertTrue(showsTimeoutError(paid.copy(queries = 60), 60))
    }

    @Test
    fun aRestoredCard_startsChecking_whenItsProviderBecomesKnown() {
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doReturn listOf(
                GiftCardInfo(id = orderId, status = GiftCardStatus.PAID)
            )
        }
        val lateMetadata = MutableStateFlow<TransactionMetadata?>(null)
        val viewModel = viewModel(cardsRelay, note = null, lateMetadata = lateMetadata)
        viewModel.init(txId)

        // no provider yet, and the card has no order id: nothing to ask
        repeat(10) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            Thread.sleep(10)
        }
        verifyBlocking(cardsRelay, never()) { getGiftCardByTxId(any()) }

        lateMetadata.value = mock { on { service } doReturn ServiceName.CardsRelay }
        val state = viewModel.awaitState { it.status == GiftCardStatus.PAID }
        assertFalse(state.pollingStopped)
    }

    @Test
    fun whileCardsRelayHasNotRecordedThePayment_theWaitingMessageCanShow_andAnOldSignInNoticeGoes() {
        val notFound = CTXSpendException(
            "CardsRelay error 404 GET /gift-cards",
            ServiceName.CardsRelay,
            404,
            """{"code":"NOT_FOUND","message":"Order not found"}"""
        )
        val cardsRelay = mock<CardsRelayRepository> {
            // signed out on the first reads, then signed in
            onBlocking { isUserSignedIn() } doReturnConsecutively listOf(false, false, true)
            onBlocking { getAccountEmail() } doReturn "user@example.com"
            onBlocking { currentSession() } doReturn 1
            onBlocking { getGiftCardByTxId(txId) } doAnswer { throw notFound }
        }
        val viewModel = viewModel(cardsRelay, note = null)
        viewModel.init(txId)

        viewModel.awaitState { it.accountRequired }
        val state = viewModel.awaitState { !it.accountRequired && it.error === notFound }

        assertEquals(null, state.notice)
        assertEquals(null, state.status)
        assertFalse(showsError(state, 60))
        // after 30 seconds of asking the sheet says it is taking longer, though there is no order status yet
        assertTrue(showsTimeoutError(state.copy(isTakingLonger = true), 60))
        assertTrue(showsError(state.copy(isTakingLonger = true), 60))
    }

    @Test
    fun after30Seconds_theSheetSaysItIsTakingLonger_andChecksEvery15Seconds() {
        var lookups = 0
        val cardsRelay = signedIn {
            onBlocking { getGiftCard(orderId) } doAnswer {
                lookups++
                listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
            }
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.clock = { scheduler.currentTime }
        viewModel.init(txId)

        viewModel.awaitState { it.status == GiftCardStatus.PAID }
        assertFalse(viewModel.uiState.value.isTakingLonger)
        val state = viewModel.awaitState { it.isTakingLonger }
        assertTrue(scheduler.currentTime >= 30_000)
        assertTrue(showsTimeoutError(state, 60))

        // from here one check every 15 seconds
        val atFlag = lookups
        val until = scheduler.currentTime + 14_000
        while (scheduler.currentTime < until) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            Thread.sleep(10)
        }
        assertTrue("${lookups - atFlag} checks in 14 s", lookups - atFlag <= 1)
    }

    @Test
    fun aProviderKnownOnlyAfterPollingStarted_stillGetsCardsRelaysTimer() {
        val cardsRelay = signedIn {
            onBlocking { getGiftCard(orderId) } doReturn listOf(
                GiftCardInfo(id = orderId, status = GiftCardStatus.PAID)
            )
        }
        val lateMetadata = MutableStateFlow<TransactionMetadata?>(null)
        // the card has its order id, so polling starts before the provider is known
        val viewModel = viewModel(cardsRelay, lateMetadata = lateMetadata)
        viewModel.clock = { scheduler.currentTime }
        viewModel.init(txId)
        repeat(4) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            Thread.sleep(10)
        }

        lateMetadata.value = mock { on { service } doReturn ServiceName.CardsRelay }

        val state = viewModel.awaitState { it.isTakingLonger }
        assertEquals(ServiceName.CardsRelay, state.serviceName)
    }

    @Test
    fun lookupsThatFailForNow_beforeAnyAnswer_stillLeadToTheWaitingMessage() {
        val unavailable = CTXSpendException(
            "CardsRelay error 503 GET /gift-cards",
            ServiceName.CardsRelay,
            503,
            """{"code":"SERVICE_UNAVAILABLE","message":"x"}"""
        )
        val cardsRelay = signedIn { onBlocking { getGiftCard(orderId) } doAnswer { throw unavailable } }
        val viewModel = viewModel(cardsRelay)
        viewModel.clock = { scheduler.currentTime }
        viewModel.init(txId)

        val state = viewModel.awaitState { it.isTakingLonger }

        assertTrue(state.error === unavailable)
        assertEquals(null, state.status)
        assertFalse(state.pollingStopped)
        assertTrue(showsError(state, 60))
    }

    @Test
    fun aLookupThatFailsForNow_afterTheSignInIsReadAgain_dropsTheOldSignInNotice() {
        val unavailable = CTXSpendException(
            "CardsRelay error 503 GET /gift-cards",
            ServiceName.CardsRelay,
            503,
            """{"code":"SERVICE_UNAVAILABLE","message":"x"}"""
        )
        val cardsRelay = mock<CardsRelayRepository> {
            // signed out on the first reads, then signed in while CardsRelay is down
            onBlocking { isUserSignedIn() } doReturnConsecutively listOf(false, false, true)
            onBlocking { getAccountEmail() } doReturn "user@example.com"
            onBlocking { currentSession() } doReturn 1
            onBlocking { getGiftCard(orderId) } doAnswer { throw unavailable }
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        viewModel.awaitState { it.accountRequired }
        val state = viewModel.awaitState { !it.accountRequired }

        assertEquals(null, state.notice)
        assertSame(unavailable, state.error)
        assertFalse(state.pollingStopped)
        // so the sheet can say it is taking longer, and offer support
        assertTrue(showsTimeoutError(state.copy(isTakingLonger = true), 60))
    }

    @Test
    fun pollingStoppedForAnotherAccount_isNotRestartedByAMetadataChange() {
        val notFound = CTXSpendException(
            "CardsRelay error 404 GET /gift-cards/order-1",
            ServiceName.CardsRelay,
            404,
            """{"code":"NOT_FOUND","message":"Order not found"}"""
        )
        var lookups = 0
        val cardsRelay = signedIn {
            onBlocking { getGiftCard(orderId) } doAnswer {
                lookups++
                throw notFound
            }
        }
        val metadata = MutableStateFlow<TransactionMetadata?>(mock { on { service } doReturn ServiceName.CardsRelay })
        val viewModel = viewModel(cardsRelay, lateMetadata = metadata)
        viewModel.init(txId)

        // the order id is not this email's: polling stops
        val stopped = viewModel.awaitState { it.accountRequired && it.pollingStopped }
        assertEquals(R.string.gift_card_order_other_account, stopped.notice?.resourceId)
        val lookupsWhenStopped = lookups

        // the transaction's metadata changes (a new icon, say), with the provider it had
        metadata.value = mock {
            on { service } doReturn ServiceName.CardsRelay
            on { timestamp } doReturn 1L
        }
        repeat(10) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            Thread.sleep(10)
        }

        assertEquals(lookupsWhenStopped, lookups)
        assertTrue(viewModel.uiState.value.pollingStopped)
    }

    /**
     * A payment restored with its provider only: no card row until the view model saves one. Unless the card
     * was [restoredBefore] the sheet opened.
     */
    private fun viewModelWithNoCard(
        cardsRelayRepository: CardsRelayRepository,
        provider: String = ServiceName.CardsRelay,
        restoredMeanwhile: GiftCard? = null,
        restoredBefore: List<GiftCard> = emptyList(),
        failedSaves: Int = 0,
        uncaught: MutableList<Throwable> = mutableListOf()
    ): GiftCardDetailsViewModel {
        var saves = 0
        val rows = MutableStateFlow(restoredBefore)
        giftCardDao = mock {
            on { observeCardForTransaction(any()) } doReturn rows
            onBlocking { getCardForTransaction(any()) } doAnswer { rows.value }
            onBlocking { insertGiftCards(any()) } doAnswer {
                if (restoredMeanwhile != null) {
                    rows.value = listOf(restoredMeanwhile)
                    throw SQLiteConstraintException()
                }
                rows.value = it.getArgument(0)
            }
        }
        val metadata = mock<TransactionMetadata> { on { service } doReturn provider }
        metadataProvider = mock {
            on { observeTransactionMetadata(any<TxId>()) } doReturn emptyFlow()
            onBlocking { getTransactionMetadata(any<TxId>()) } doReturn metadata
            onBlocking { updateGiftCardMetadata(any()) } doAnswer {
                if (++saves <= failedSaves) throw SQLiteFullException()
                rows.value = rows.value.map { row -> row.updatedWith(it.getArgument(0)) }
            }
        }
        analytics = mock()
        return GiftCardDetailsViewModel(
            mock(),
            // like the app's scope: what a job doesn't catch ends the app
            CoroutineScope(
                SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, e -> uncaught.add(e) }
            ),
            giftCardDao,
            metadataProvider,
            analytics,
            mock(),
            mock(),
            cardsRelayRepository,
            mock(),
            mock(),
            CardsRelayRefundChecker(giftCardDao, { cardsRelayRepository }, mock())
        ).also { viewModels.add(it) }
    }

    private val delivered = listOf(
        GiftCardInfo(
            id = orderId,
            status = GiftCardStatus.FULFILLED,
            cardNumber = "1234",
            cardPin = "99",
            fiatAmount = "9.93",
            percentDiscount = "0.70"
        )
    )

    @Test
    fun noCardRestored_findsTheOrderByItsTransaction_andSavesTheCard() {
        val cardsRelay = signedIn { onBlocking { getGiftCardByTxId(txId) } doReturn delivered }
        val viewModel = viewModelWithNoCard(cardsRelay)
        viewModel.init(txId)

        val card = viewModel.awaitState { it.giftCard?.number != null }.giftCard!!

        assertEquals("1234", card.number)
        assertEquals("99", card.pin)
        assertEquals(orderId, card.note)
        // CardsRelay gives only the 9.93 paid for it: its value is not known
        assertEquals(0.0, card.price, 0.0)
        assertEquals("", card.merchantName)
        assertFalse(viewModel.uiState.value.noSavedCard)
        // it was bought before the restore: not a purchase now
        verify(analytics, never()).logEvent(eq(AnalyticsConstants.DashSpend.SUCCESSFUL_PURCHASE), any())
    }

    @Test
    fun cardRestoredWithoutItsOrderId_getsIt_andTheHelpPage() {
        val restored = GiftCard.fromHex(txId, "Merchant", 10.0)
        val waiting = listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
        // still on its way, delivered, and closed without a card
        for (order in listOf(waiting, delivered, rejected("REFUNDED"))) {
            val cardsRelay = signedIn {
                onBlocking { getGiftCardByTxId(txId) } doReturn order
                onBlocking { getGiftCard(orderId) } doReturn order
            }
            val viewModel = viewModelWithNoCard(cardsRelay, restoredBefore = listOf(restored))
            viewModel.init(txId)

            val state = viewModel.awaitState { it.status == order.first().status && it.giftCard?.note != null }

            assertEquals(orderId, state.giftCard?.note)
            // what the card had stays
            assertEquals("Merchant", state.giftCard?.merchantName)
            assertEquals(10.0, state.giftCard!!.price, 0.0)
            assertEquals(
                "https://cardsrelay.com/order-help?orderId=$orderId",
                viewModel.orderHelpUrl(state.copy(serviceName = ServiceName.CardsRelay))
            )
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun anOrderIdThatCannotBeSaved_isTriedAgain_andDoesNotEndTheApp() {
        val waiting = listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doReturn waiting
            onBlocking { getGiftCard(orderId) } doReturn waiting
        }
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val viewModel = viewModelWithNoCard(
            cardsRelay,
            restoredBefore = listOf(GiftCard.fromHex(txId, "Merchant", 10.0)),
            failedSaves = 1,
            uncaught = uncaught
        )
        viewModel.init(txId)

        val state = viewModel.awaitState { it.status == GiftCardStatus.PAID && it.giftCard?.note != null }
        assertEquals(orderId, state.giftCard?.note)
        verifyBlocking(metadataProvider, atLeast(2)) { updateGiftCardMetadata(any()) }
        assertEquals(emptyList<Throwable>(), uncaught)
    }

    @Test
    fun noCardRestored_andTheOrderHasNoCardYet_savesTheOrderAndKeepsAsking() {
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doReturn listOf(
                GiftCardInfo(id = orderId, status = GiftCardStatus.PAID)
            )
            onBlocking { getGiftCard(orderId) } doReturn delivered
        }
        val viewModel = viewModelWithNoCard(cardsRelay)
        viewModel.init(txId)

        // once saved, the order is asked for by its id
        assertEquals("1234", viewModel.awaitState { it.giftCard?.number != null }.giftCard?.number)
        verifyBlocking(cardsRelay, atLeast(1)) { getGiftCard(orderId) }
    }

    @Test
    fun noCardRestored_andSignedOut_asksToSignIn() {
        val viewModel = viewModelWithNoCard(mock { onBlocking { isUserSignedIn() } doReturn false })
        viewModel.init(txId)

        val state = viewModel.awaitState { it.accountRequired }

        assertEquals(R.string.gift_card_sign_in_to_see_order, state.notice?.resourceId)
        assertTrue(state.noSavedCard)
        verifyBlocking(giftCardDao, never()) { insertGiftCards(any()) }
    }

    @Test
    fun cardRestoredWhileItsOrderIsLookedUp_isKept() {
        // delivered before the backup: the network has its PIN too
        val restored = GiftCard.fromHex(txId, "Merchant", 10.0, number = "1234", pin = "99", note = orderId)
        // the lookup's own answer has no card yet
        val cardsRelay = signedIn {
            onBlocking { getGiftCardByTxId(txId) } doReturn listOf(
                GiftCardInfo(id = orderId, status = GiftCardStatus.PAID)
            )
        }
        val viewModel = viewModelWithNoCard(cardsRelay, restoredMeanwhile = restored)
        viewModel.init(txId)

        val card = viewModel.awaitState { it.giftCard?.number != null }.giftCard!!

        assertEquals(restored, card)
        assertEquals(restored, viewModel.awaitState { it.status == GiftCardStatus.PAID }.giftCard)
    }

    @Test
    fun answerFromAnEndedSession_isDropped_andTheOrderIsAskedForAgain() {
        var asked = 0
        val cardsRelay = signedIn {
            // the session changes between the first question and its answer
            onBlocking { currentSession() } doReturnConsecutively listOf(1, 2)
            onBlocking { getGiftCardByTxId(txId) } doAnswer {
                if (++asked == 1) delivered.map { it.copy(cardNumber = "another session") } else delivered
            }
        }
        val viewModel = viewModelWithNoCard(cardsRelay)
        viewModel.init(txId)

        val card = viewModel.awaitState { it.giftCard?.number != null }.giftCard

        assertEquals("1234", card?.number)
        assertEquals(2, asked)
    }

    @Test
    fun failureFromAnEndedSession_doesNotStopTheAsking() {
        var asked = 0
        val cardsRelay = signedIn {
            onBlocking { currentSession() } doReturnConsecutively listOf(1, 2)
            onBlocking { getGiftCard(orderId) } doAnswer {
                // not found for the email that was signed in before
                if (++asked == 1) throw CTXSpendException("not found", ServiceName.CardsRelay, 404, "{}")
                listOf(GiftCardInfo(id = orderId, status = GiftCardStatus.PAID))
            }
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        val state = viewModel.awaitState { it.status == GiftCardStatus.PAID }
        assertFalse(state.accountRequired)
        assertFalse(state.pollingStopped)
    }

    @Test
    fun noCardRestored_forAnotherProvider_isNotLookedUp() {
        val cardsRelay = signedIn {}
        val viewModel = viewModelWithNoCard(cardsRelay, provider = ServiceName.PiggyCards)
        viewModel.init(txId)
        viewModel.awaitState { it.noSavedCard }
        repeat(10) {
            scheduler.advanceTimeBy(500.milliseconds)
            scheduler.runCurrent()
            Thread.sleep(10)
        }

        verifyBlocking(cardsRelay, never()) { getGiftCardByTxId(any()) }
    }

    private fun openOrder(order: List<GiftCardInfo>) {
        val viewModel = viewModel(signedIn { onBlocking { getGiftCard(orderId) } doReturn order })
        viewModel.init(txId)
        viewModel.awaitState { it.status == order.first().status }
    }

    @Test
    fun namedRefund_isRecorded_ofAWholeOrderAndOfSomeOfItsCards() {
        val whole = rejected("REFUNDED", "3F".repeat(32), "0.4999")
        val partial = listOf(
            GiftCardInfo(
                id = orderId,
                status = GiftCardStatus.FULFILLED,
                partialRefundCards = 1,
                partialRefundStatus = "REFUNDED",
                partialRefundTxId = "3f".repeat(32)
            )
        )
        for (order in listOf(whole, partial)) {
            openOrder(order)
            verifyBlocking(giftCardDao) { recordRefund(TxId.wrap(txId), TxId.wrap("3f".repeat(32))) }
        }
    }

    @Test
    fun namedRefund_withAnUnusableIdIsIgnored() {
        openOrder(rejected("REFUNDED", "3f2a"))
        verifyBlocking(giftCardDao, never()) { recordRefund(any(), any()) }
    }
}
