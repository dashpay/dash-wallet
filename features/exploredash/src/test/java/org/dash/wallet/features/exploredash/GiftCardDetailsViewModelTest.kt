/*
 * Copyright (c) 2026. Dash Core Group.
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

import androidx.lifecycle.viewModelScope
import com.google.zxing.BarcodeFormat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.repository.PiggyCardsRepository
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsViewModel
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** How the details sheet's view model treats an order CTX has closed without a card. */
@ExperimentalCoroutinesApi
class GiftCardDetailsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val txId = "00".repeat(32)
    private val orderId = "order-1"

    // No number and no link yet, so the sheet polls the provider for this card
    private val pendingCard = GiftCard.fromHex(txId, merchantName = "Brinker", price = 5.0, note = orderId)

    private val giftCardDao = mockk<GiftCardDao> {
        every { observeCardForTransaction(any()) } returns flowOf(listOf(pendingCard))
        coEvery { getCardForTransaction(any()) } returns listOf(pendingCard)
    }
    private val metadata = mockk<TransactionMetadata> {
        every { service } returns ServiceName.CTXSpend
    }
    private val metadataProvider = mockk<TransactionMetadataProvider> {
        every { observeTransactionMetadata(any<TxId>()) } returns emptyFlow()
        coEvery { getTransactionMetadata(any<TxId>()) } returns metadata
    }
    private val ctxRepository = mockk<CTXSpendRepository> {
        coEvery { getCTXSpendEmail() } returns "buyer@example.com"
        coEvery { isUserSignedIn() } returns true
    }

    private val piggyCardsRepository = mockk<PiggyCardsRepository>(relaxed = true)
    private val cardsRelayRepository = mockk<CardsRelayRepository>(relaxed = true)

    private val analyticsService = mockk<AnalyticsService>(relaxed = true)

    // No purchase was timed: a delivered card logs no purchase time
    private val ctxSpendConfig = mockk<CTXSpendConfig>(relaxed = true) {
        coEvery { get(CTXSpendConfig.PREFS_LAST_PURCHASE_START) } returns null
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    private val viewModels = mutableListOf<GiftCardDetailsViewModel>()

    @After
    fun tearDown() {
        // A view model that is still polling would answer into the next test
        cancelAndAwait(viewModels.map { it.viewModelScope.coroutineContext.job }, dispatcher.scheduler)
        Dispatchers.resetMain()
    }

    private fun viewModel(applicationScope: CoroutineScope = mockk(relaxed = true)) = GiftCardDetailsViewModel(
        mockk(relaxed = true),
        applicationScope,
        giftCardDao,
        metadataProvider,
        analyticsService,
        ctxRepository,
        piggyCardsRepository,
        cardsRelayRepository,
        mockk(relaxed = true),
        ctxSpendConfig,
        mockk(relaxed = true)
    ).also { viewModels.add(it) }

    private fun answerWith(status: GiftCardStatus) {
        coEvery { ctxRepository.getGiftCard(orderId) } returns listOf(
            GiftCardInfo(orderId, merchantName = "Brinker", status = status, paymentId = "payment-1")
        )
    }

    /**
     * The ticker waits in virtual time, but a poll reads the provider on an IO thread and resumes in
     * real time. Stepping both together means a poll that resumes late still has its next delay
     * reached, so a ticker that is still running always polls again within a few steps.
     */
    private fun TestScope.step(times: Int = 1) = repeat(times) {
        advanceTimeBy(100)
        runCurrent()
        Thread.sleep(10)
        runCurrent()
    }

    private fun TestScope.awaitState(viewModel: GiftCardDetailsViewModel, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            step()
        }
        assertTrue("state was ${viewModel.uiState.value}", done())
    }

    private fun TestScope.firstAnswer(status: GiftCardStatus): GiftCardDetailsViewModel {
        answerWith(status)
        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == status }
        return viewModel
    }

    private fun TestScope.assertOrderEnded(viewModel: GiftCardDetailsViewModel, messageId: Int) {
        val state = viewModel.uiState.value
        val error = state.error as CTXSpendException

        // Shown on the first answer, not after the wait limit that an unpaid order has
        assertEquals(1, state.queries)
        assertTrue(state.hasOrderEnded)
        assertTrue(state.pollingStopped)
        assertEquals(messageId, error.resourceString?.resourceId)
        // The message sends the buyer to CTX Support, so the report has to reach CTX
        assertEquals(ServiceName.CTXSpend, error.serviceName)

        // Sixteen more poll periods pass without another read
        step(80)
        assertEquals(1, viewModel.uiState.value.queries)
        coVerify(exactly = 1) { ctxRepository.getGiftCard(orderId) }
    }

    @Test
    fun anExpiredOrder_endsWithItsOwnMessage_andStopsPolling() = runTest(dispatcher) {
        val viewModel = firstAnswer(GiftCardStatus.EXPIRED)

        assertOrderEnded(viewModel, R.string.gift_card_expired)
    }

    @Test
    fun anExpiredOrder_staysEnded_whenTheSheetIsCreatedAgain() = runTest(dispatcher) {
        val viewModel = firstAnswer(GiftCardStatus.EXPIRED)

        // A rotation creates the sheet's view again, which calls init on the same view model
        viewModel.init(txId)
        step(40)

        assertTrue(viewModel.uiState.value.pollingStopped)
        assertOrderEnded(viewModel, R.string.gift_card_expired)
    }

    @Test
    fun anExpiredOrder_staysEnded_whenItsRowChangesWithoutCardDetails() = runTest(dispatcher) {
        val rows = MutableStateFlow(listOf(pendingCard))
        every { giftCardDao.observeCardForTransaction(any()) } returns rows
        val viewModel = firstAnswer(GiftCardStatus.EXPIRED)

        // A restore fills in the merchant name; the card still has no number or link
        rows.value = listOf(GiftCard.fromHex(txId, merchantName = "Brinker International", price = 5.0, note = orderId))
        step(40)

        assertTrue(viewModel.uiState.value.pollingStopped)
        assertOrderEnded(viewModel, R.string.gift_card_expired)
    }

    @Test
    fun aRejectedOrder_endsWithItsOwnMessage_andStopsPolling() = runTest(dispatcher) {
        val viewModel = firstAnswer(GiftCardStatus.REJECTED)

        assertOrderEnded(viewModel, R.string.gift_card_rejected)
    }

    @Test
    fun anOrderStillUnpaid_keepsPolling_andHasNotEnded() = runTest(dispatcher) {
        val viewModel = firstAnswer(GiftCardStatus.UNPAID)

        assertEquals(false, viewModel.uiState.value.hasOrderEnded)
        assertEquals(false, viewModel.uiState.value.pollingStopped)

        awaitState(viewModel) { viewModel.uiState.value.queries >= 3 }
    }

    @Test
    fun aRestoredCtxCard_withoutAnOrderId_isAskedForByTransactionId() = runTest(dispatcher) {
        // Restoring a wallet brings the card back without its order id
        val restoredCard = GiftCard.fromHex(txId, merchantName = "Brinker", price = 5.0)
        every { giftCardDao.observeCardForTransaction(any()) } returns flowOf(listOf(restoredCard))
        coEvery { giftCardDao.getCardForTransaction(any()) } returns listOf(restoredCard)
        coEvery { ctxRepository.getGiftCardByTxId(any()) } returns listOf(
            GiftCardInfo(orderId, merchantName = "Brinker", status = GiftCardStatus.EXPIRED, paymentId = "payment-1")
        )

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.EXPIRED }

        assertTrue(viewModel.uiState.value.hasOrderEnded)
        coVerify(exactly = 0) { ctxRepository.getGiftCard(any()) }
    }

    @Test
    fun aCtxPayment_restoredWithoutItsCard_isLookedUp_andItsCardSaved() = runTest(dispatcher) {
        val rows = MutableStateFlow<List<GiftCard>>(emptyList())
        every { giftCardDao.observeCardForTransaction(any()) } returns rows
        coEvery { giftCardDao.getCardForTransaction(any()) } answers { rows.value }
        coEvery { giftCardDao.insertGiftCards(any()) } answers { rows.value = firstArg() }
        coEvery { metadataProvider.updateGiftCardMetadata(any()) } answers {
            rows.value = rows.value.map { it.updatedWith(firstArg()) }
        }
        coEvery { metadataProvider.updateGiftCardBarcode(any<TxId>(), any(), any(), any()) } returns Unit
        coEvery { ctxRepository.getGiftCardByTxId(any()) } returns listOf(
            deliveredInfo("1111").copy(merchantName = "Brinker", fiatAmount = "4.75", cardFiatAmount = "5.00")
        )

        val viewModel = viewModel(applicationScope = CoroutineScope(dispatcher))
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        // its value, not the 4.75 paid for it
        val expected = GiftCard.fromHex(txId, "Brinker", 5.0, number = "1111", pin = "9", note = orderId)
        assertEquals(expected, rows.value.single())
        assertEquals("1111", viewModel.uiState.value.giftCard?.number)
        assertTrue(viewModel.uiState.value.pollingStopped)
        coVerify { metadataProvider.updateGiftCardBarcode(any<TxId>(), 0, "1111", any()) }
        // it was bought before the restore: not a purchase now
        verify(exactly = 0) { analyticsService.logEvent(AnalyticsConstants.DashSpend.SUCCESSFUL_PURCHASE, any()) }
    }

    @Test
    fun aDelivery_namesTheMerchant_ofACardRestoredWithoutIt() = runTest(dispatcher) {
        val restoredCard = GiftCard.fromHex(txId, note = orderId)
        every { giftCardDao.observeCardForTransaction(any()) } returns flowOf(listOf(restoredCard))
        coEvery { giftCardDao.getCardForTransaction(any()) } returns listOf(restoredCard)
        coEvery { metadataProvider.updateGiftCardBarcode(any<TxId>(), any(), any(), any()) } returns Unit
        val numberCard = deliveredInfo("1111").copy(merchantName = "Brinker")
        val linkCard = numberCard.copy(cardNumber = null, cardPin = null, redeemUrl = "https://redeem")

        listOf(numberCard, linkCard).forEach { delivered ->
            coEvery { ctxRepository.getGiftCard(orderId) } returns listOf(delivered)
            val saved = mutableListOf<GiftCard>()
            coEvery { metadataProvider.updateGiftCardMetadata(capture(saved)) } returns Unit

            val viewModel = viewModel(applicationScope = CoroutineScope(dispatcher))
            viewModel.init(txId)
            awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

            assertEquals("Brinker", saved.single().merchantName)
        }
        // it was bought before the restore: not a purchase now
        verify(exactly = 0) { analyticsService.logEvent(AnalyticsConstants.DashSpend.SUCCESSFUL_PURCHASE, any()) }
    }

    @Test
    fun aDelivery_savesOnlyWhatTheProviderGave_soTheScreensOlderCopyIsNotWrittenBack() = runTest(dispatcher) {
        coEvery { ctxRepository.getGiftCard(orderId) } returns listOf(deliveredInfo("1111"))
        val saved = mutableListOf<GiftCard>()
        coEvery { metadataProvider.updateGiftCardMetadata(capture(saved)) } returns Unit
        coEvery { metadataProvider.updateGiftCardBarcode(any<TxId>(), any(), any(), any()) } returns Unit

        val viewModel = viewModel(applicationScope = CoroutineScope(dispatcher))
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        assertEquals(GiftCard.fromHex(txId, number = "1111", pin = "9"), saved.first())
    }

    @Test
    fun aRestoredCard_ofAnotherProvider_withoutAnOrderId_isNotPolled() = runTest(dispatcher) {
        val restoredCard = GiftCard.fromHex(txId, merchantName = "Brinker", price = 5.0)
        every { giftCardDao.observeCardForTransaction(any()) } returns flowOf(listOf(restoredCard))
        every { metadata.service } returns ServiceName.PiggyCards

        val viewModel = viewModel()
        viewModel.init(txId)
        step(40)

        assertEquals(0, viewModel.uiState.value.queries)
        assertEquals(null, viewModel.uiState.value.status)
        assertEquals(null, viewModel.uiState.value.error)
        coVerify(exactly = 0) { piggyCardsRepository.getGiftCard(any()) }
        coVerify(exactly = 0) { piggyCardsRepository.getGiftCardByTxId(any()) }
        coVerify(exactly = 0) { ctxRepository.getGiftCard(any()) }
        coVerify(exactly = 0) { ctxRepository.getGiftCardByTxId(any()) }
    }

    /** A delivered PiggyCards card that is alone, as a restore leaves the first card of an order. */
    private fun restoredFirstCard(): MutableStateFlow<List<GiftCard>> {
        val rows = MutableStateFlow(
            listOf(GiftCard.fromHex(txId, merchantName = "Brinker", price = 5.0, number = "1111", note = orderId))
        )
        every { metadata.service } returns ServiceName.PiggyCards
        every { giftCardDao.observeCardForTransaction(any()) } returns rows
        coEvery { giftCardDao.getCardForTransaction(any()) } answers { rows.value }
        coEvery { giftCardDao.insertGiftCards(any()) } answers { rows.value = rows.value + firstArg<List<GiftCard>>() }
        coEvery { metadataProvider.updateGiftCardBarcode(any<TxId>(), any(), any(), any()) } returns Unit
        coEvery { piggyCardsRepository.isUserSignedIn() } returns true
        return rows
    }

    private fun deliveredInfo(number: String) =
        GiftCardInfo(orderId, status = GiftCardStatus.FULFILLED, cardNumber = number, cardPin = "9")

    @Test
    fun aDeliveredCardRestoredAlone_getsTheOtherCardsOfItsOrder() = runTest(dispatcher) {
        val rows = restoredFirstCard()
        coEvery { piggyCardsRepository.getGiftCard(orderId) } returns
            listOf(deliveredInfo("1111"), deliveredInfo("2222"))

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.giftCards.size == 2 }
        step(40)

        val (first, second) = rows.value
        assertEquals("1111", first.number)
        assertEquals(1, second.index)
        assertEquals("2222", second.number)
        assertEquals("9", second.pin)
        assertEquals("Brinker", second.merchantName)
        assertEquals(orderId, second.note)
        // an order can mix values, and the answer has none
        assertEquals(0.0, second.price, 0.0)
        // asked once, and not counted as a purchase
        coVerify(exactly = 1) { piggyCardsRepository.getGiftCard(orderId) }
        verify(exactly = 0) { analyticsService.logEvent(any(), any()) }
    }

    @Test
    fun theOtherCardsOfAnOrder_areSavedWithTheirBarcodes_inOneStep() = runTest(dispatcher) {
        restoredFirstCard()
        val saved = mutableListOf<List<GiftCard>>()
        // the app is closed right after the rows are saved: they are not asked for again
        coEvery { giftCardDao.insertGiftCards(capture(saved)) } returns Unit
        coEvery { piggyCardsRepository.getGiftCard(orderId) } returns listOf(
            deliveredInfo("1111"),
            deliveredInfo("2222").copy(
                barcodeUrl = null,
                barcodeContent = "990022",
                barcodeFormat = BarcodeFormat.QR_CODE
            )
        )

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { saved.isNotEmpty() }

        val card = saved.single().single()
        assertEquals("2222", card.number)
        assertEquals("990022", card.barcodeValue)
        assertEquals(BarcodeFormat.QR_CODE, card.barcodeFormat)
    }

    @Test
    fun aWaitingOrder_restoredWithItsFirstCard_savesEachDeliveredCardInItsOwnRow() = runTest(dispatcher) {
        val rows = restoredFirstCard()
        rows.value = listOf(pendingCard)
        coEvery { piggyCardsRepository.getAccountEmail() } returns "buyer@example.com"
        coEvery { piggyCardsRepository.getGiftCard(orderId) } returns
            listOf("1111", "2222", "3333").map { deliveredInfo(it).copy(barcodeUrl = null) }
        coEvery { giftCardDao.insertGiftCards(any()) } answers {
            rows.value = rows.value + firstArg<List<GiftCard>>()
            // the sheet has the new rows before the delivered cards are matched to them
            dispatcher.scheduler.runCurrent()
        }
        coEvery { metadataProvider.updateGiftCardMetadata(any()) } answers {
            val update = firstArg<GiftCard>()
            rows.value = rows.value.map { if (it.index == update.index) it.updatedWith(update) else it }
        }

        val viewModel = viewModel(applicationScope = CoroutineScope(dispatcher))
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        assertEquals(listOf(0 to "1111", 1 to "2222", 2 to "3333"), rows.value.map { it.index to it.number })
        assertEquals(rows.value, viewModel.uiState.value.giftCards)
    }

    /** Whether the delivery of the waiting PiggyCards [card] is counted as a purchase. */
    private fun TestScope.countsAsPurchase(card: GiftCard): Boolean {
        val rows = restoredFirstCard()
        rows.value = listOf(card)
        coEvery { piggyCardsRepository.getAccountEmail() } returns "buyer@example.com"
        coEvery { piggyCardsRepository.getGiftCard(orderId) } returns listOf(deliveredInfo("1111"))
        coEvery { metadataProvider.updateGiftCardMetadata(any()) } answers {
            rows.value = rows.value.map { it.updatedWith(firstArg()) }
        }

        // saving a card needs a scope that runs
        val viewModel = viewModel(applicationScope = CoroutineScope(dispatcher))
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        val counted = mutableListOf<String>()
        verify(atLeast = 0) { analyticsService.logEvent(capture(counted), any()) }
        return AnalyticsConstants.DashSpend.SUCCESSFUL_PURCHASE in counted
    }

    @Test
    fun aPurchaseIsCounted_whenItsCardArrives() = runTest(dispatcher) {
        assertTrue(countsAsPurchase(pendingCard))
    }

    @Test
    fun aRecoveredOrder_isNotCountedAsAPurchase_afterTheSheetIsReopened() = runTest(dispatcher) {
        // a new view model finds the row that the lookup saved: it has no merchant and no price
        assertEquals(false, countsAsPurchase(GiftCard.fromHex(txId, note = orderId)))
    }

    @Test
    fun aRecoveredCtxOrder_isNotCountedAsAPurchase_afterTheSheetIsReopened() = runTest(dispatcher) {
        // CTX names the merchant; the price is left out until the card is delivered
        val recovered = GiftCard.fromHex(txId, merchantName = "Brinker", note = orderId)
        assertEquals(false, countsAsPurchase(recovered))
    }

    @Test
    fun aDeliveredCard_whoseOrderCannotBeChecked_isShownWithoutAnError() = runTest(dispatcher) {
        val rows = restoredFirstCard()
        coEvery { piggyCardsRepository.getGiftCard(orderId) } throws IOException("no route to host")

        val viewModel = viewModel()
        viewModel.init(txId)
        step(40)

        assertEquals(null, viewModel.uiState.value.error)
        assertEquals("1111", viewModel.uiState.value.giftCard?.number)
        assertEquals(1, rows.value.size)
        coVerify(exactly = 1) { piggyCardsRepository.getGiftCard(orderId) }
    }

    @Test
    fun withoutACtxLogin_pollingStopsWithTheLoginMessage_beforeAnyOrderStatus() = runTest(dispatcher) {
        coEvery { ctxRepository.isUserSignedIn() } returns false

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.pollingStopped }

        val state = viewModel.uiState.value
        assertEquals(null, state.status)
        assertEquals(
            R.string.log_in_to_ctxspend_account,
            (state.error as CTXSpendException).resourceString?.resourceId
        )
        coVerify(exactly = 0) { ctxRepository.getGiftCard(any()) }
    }

    @Test
    fun whenCtxCannotBeReached_pollingStopsWithTheFailure_afterItsRetries() = runTest(dispatcher) {
        val failure = IOException("no route to host")
        coEvery { ctxRepository.getGiftCard(orderId) } throws failure

        val viewModel = viewModel()
        viewModel.init(txId)
        // the stop and its error are published one after the other, so wait for both
        awaitState(viewModel) { viewModel.uiState.value.pollingStopped && viewModel.uiState.value.error != null }

        assertEquals(null, viewModel.uiState.value.status)
        assertEquals(failure, viewModel.uiState.value.error)
        // the first try and its three retries
        coVerify(exactly = 4) { ctxRepository.getGiftCard(orderId) }
    }

    @Test
    fun aCardThatArrivesAfterPollingStopped_clearsTheErrorThatStoppedIt() = runTest(dispatcher) {
        // The card's details can arrive from the network while the sheet is open
        val cards = MutableStateFlow(listOf(pendingCard))
        every { giftCardDao.observeCardForTransaction(any()) } returns cards
        coEvery { ctxRepository.isUserSignedIn() } returns false

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.pollingStopped }
        assertTrue(viewModel.uiState.value.error != null)

        cards.value = listOf(pendingCard.copyCard(number = "6016237254460026236"))
        awaitState(viewModel) { viewModel.uiState.value.giftCard?.number != null }

        assertEquals(null, viewModel.uiState.value.error)
    }

    @Test
    fun aCardsRelayOrderWithCardsRefunded_showsTheRefundNotice() = runTest(dispatcher) {
        every { metadata.service } returns ServiceName.CardsRelay
        coEvery { cardsRelayRepository.getAccountEmail() } returns "buyer@example.com"
        coEvery { cardsRelayRepository.isUserSignedIn() } returns true
        // One card of the order could not be issued; the one that was has no number yet
        coEvery { cardsRelayRepository.getGiftCard(orderId) } returns listOf(
            GiftCardInfo(
                orderId,
                status = GiftCardStatus.FULFILLED,
                cardNumber = null,
                partialRefundCards = 1,
                partialRefundStatus = "REFUND_PENDING"
            )
        )

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        val notice = viewModel.uiState.value.notice
        assertNotNull(notice)
        assertEquals(R.string.gift_card_partial_refund_pending, notice?.resourceId)
    }

    @Test
    fun aDeliveredCardsRelayCard_isLoggedWithTheSavedMerchantName() = runTest(dispatcher) {
        every { metadata.service } returns ServiceName.CardsRelay
        coEvery { cardsRelayRepository.getAccountEmail() } returns "buyer@example.com"
        coEvery { cardsRelayRepository.isUserSignedIn() } returns true
        // a purchase was timed, and CardsRelay's answer has no merchant name
        coEvery { ctxSpendConfig.get(CTXSpendConfig.PREFS_LAST_PURCHASE_START) } returns 1L
        coEvery { cardsRelayRepository.getGiftCard(orderId) } returns listOf(
            GiftCardInfo(orderId, status = GiftCardStatus.FULFILLED)
        )

        val viewModel = viewModel()
        viewModel.init(txId)
        awaitState(viewModel) { viewModel.uiState.value.status == GiftCardStatus.FULFILLED }

        verify {
            analyticsService.logEvent(
                AnalyticsConstants.Process.PROCESS_GIFT_CARD_PURCHASE,
                match { it[AnalyticsConstants.Parameter.ARG2] == "Brinker" }
            )
        }
    }
}
