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

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsViewModel
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardUIState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doReturnConsecutively
import org.mockito.kotlin.mock
import kotlin.time.Duration.Companion.milliseconds

/**
 * A CardsRelay order that only the right account can look up is not shown as on its way: the state says
 * so ([GiftCardUIState.accountRequired]). Signed out, the poll keeps checking, so a sign-in that could not
 * be read for a moment does not stop the lookup.
 */
@ExperimentalCoroutinesApi
class GiftCardDetailsAccountRequiredTest {
    private val txId = "ab".repeat(32)
    private val scheduler = TestCoroutineScheduler()
    private val viewModels = mutableListOf<GiftCardDetailsViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        // a view model still polling would resume its IO lookup on Main after resetMain, in a later test
        cancelAndAwait(viewModels.map { it.viewModelScope.coroutineContext.job }, scheduler)
        Dispatchers.resetMain()
    }

    private fun viewModel(cardsRelayRepository: CardsRelayRepository): GiftCardDetailsViewModel {
        // paid, not delivered yet: no number or link, so the screen polls for it
        val pendingCard = GiftCard.fromHex(txId, merchantName = "Merchant", price = 25.0, note = "order-1")
        val giftCardDao = mock<GiftCardDao> {
            on { observeCardForTransaction(any()) } doReturn flowOf(listOf(pendingCard))
            onBlocking { getCardForTransaction(any()) } doReturn listOf(pendingCard)
        }
        val metadata = mock<TransactionMetadata> {
            on { service } doReturn ServiceName.CardsRelay
        }
        val metadataProvider = mock<TransactionMetadataProvider> {
            on { observeTransactionMetadata(any<TxId>()) } doReturn emptyFlow()
            onBlocking { getTransactionMetadata(any<TxId>()) } doReturn metadata
        }
        return GiftCardDetailsViewModel(
            mock(),
            mock(),
            giftCardDao,
            metadataProvider,
            mock(),
            mock(),
            mock(),
            cardsRelayRepository,
            mock(),
            mock(),
            mock()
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

    @Test
    fun signedOut_marksTheAccountRequired() {
        val cardsRelay = mock<CardsRelayRepository> {
            onBlocking { isUserSignedIn() } doReturn false
            onBlocking { getAccountEmail() } doReturn null
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        val state = viewModel.awaitState { it.error != null }

        assertTrue(state.accountRequired)
        assertEquals(R.string.gift_card_sign_in_to_see_order, state.notice?.resourceId)
        // nothing was looked up, so there is no status to time out on
        assertEquals(null, state.status)
        assertEquals(0, state.queries)
    }

    @Test
    fun orderOfAnotherAccount_marksTheAccountRequired() {
        val notFound = CTXSpendException(
            "CardsRelay error 404 GET /gift-cards",
            ServiceName.CardsRelay,
            404,
            """{"code":"NOT_FOUND","message":"Order not found"}"""
        )
        val cardsRelay = mock<CardsRelayRepository> {
            onBlocking { isUserSignedIn() } doReturn true
            onBlocking { getAccountEmail() } doReturn "someone@example.com"
            onBlocking { getGiftCard(any()) } doAnswer { throw notFound }
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        val state = viewModel.awaitState { it.error != null }

        assertTrue(state.accountRequired)
        assertEquals(R.string.gift_card_order_other_account, state.notice?.resourceId)
        assertEquals(null, state.status)
        assertEquals(0, state.queries)
    }

    @Test
    fun oneSignInReadThatFindsNone_isNotShownAsASignOut() {
        val cardsRelay = mock<CardsRelayRepository> {
            // the first read finds no sign-in (e.g. the encrypted store was unreadable), the next ones do
            onBlocking { isUserSignedIn() } doReturnConsecutively listOf(false, true)
            onBlocking { getAccountEmail() } doReturn "user@example.com"
            onBlocking { getGiftCard(any()) } doReturn listOf(
                GiftCardInfo(id = "order-1", status = GiftCardStatus.PAID)
            )
        }
        val viewModel = viewModel(cardsRelay)
        val states = mutableListOf<GiftCardUIState>()
        viewModel.init(txId)

        val state = viewModel.awaitState {
            states.add(it)
            it.status == GiftCardStatus.PAID
        }

        assertTrue(states.none { it.accountRequired || it.notice != null })
        assertFalse(state.accountRequired)
        assertNull(state.notice)
        assertEquals(1, state.queries)
    }

    @Test
    fun aSignInReadLater_looksTheOrderUpAndClearsTheNotice() {
        val cardsRelay = mock<CardsRelayRepository> {
            onBlocking { isUserSignedIn() } doReturnConsecutively listOf(false, false, true)
            onBlocking { getAccountEmail() } doReturn "user@example.com"
            onBlocking { getGiftCard(any()) } doReturn listOf(
                GiftCardInfo(id = "order-1", status = GiftCardStatus.PAID)
            )
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        viewModel.awaitState { it.accountRequired }
        val state = viewModel.awaitState { it.status == GiftCardStatus.PAID }

        assertFalse(state.accountRequired)
        assertNull(state.notice)
        assertEquals(1, state.queries)
    }

    @Test
    fun aLookupThatGivesUp_clearsTheSignInNotice() {
        val cardsRelay = mock<CardsRelayRepository> {
            onBlocking { isUserSignedIn() } doReturnConsecutively listOf(false, false, true)
            onBlocking { getAccountEmail() } doReturn "user@example.com"
            // not a CardsRelay error: the lookup retries, then stops polling
            onBlocking { getGiftCard(any()) } doAnswer { throw IllegalStateException("connection reset") }
        }
        val viewModel = viewModel(cardsRelay)
        viewModel.init(txId)

        viewModel.awaitState { it.accountRequired }
        val state = viewModel.awaitState { it.error is IllegalStateException }

        assertFalse(state.accountRequired)
        assertNull(state.notice)
    }
}
