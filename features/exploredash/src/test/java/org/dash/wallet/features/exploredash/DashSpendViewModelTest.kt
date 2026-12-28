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

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.common.services.SendPaymentService
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.UnresolvedPaymentsProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderDao
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.GiftCardResponse
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.data.dashspend.model.UpdatedMerchantDetails
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.features.exploredash.data.explore.MerchantDao
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CTXSpendRepository
import org.dash.wallet.features.exploredash.repository.DashSpendRepository
import org.dash.wallet.features.exploredash.repository.DashSpendRepositoryFactory
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsViewModel
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.mockito.kotlin.*

/**
 * Covers the provider row that [DashSpendViewModel.updateMerchantDetails] refreshes.
 *
 * The purchase screen reads Fixed or Flexible from that row, so a cached type left over from the
 * explore dataset shows a range card as a pair of fixed denominations. The row is matched by
 * provider name rather than by position, which matters whenever the selected provider is not the
 * first one on the merchant.
 */
@FlowPreview
@ExperimentalCoroutinesApi
class DashSpendViewModelTest {
    @get:Rule var rule: TestRule = InstantTaskExecutorRule()
    @get:Rule var mainCoroutineRule = MainCoroutineRule()

    private val merchantId = "merchant-home-depot"

    // The explore dataset has this merchant selling fixed cards through both providers
    private val cachedCtxRow = GiftCardProvider(
        id = 1,
        merchantId = merchantId,
        provider = GiftCardProviderType.CTX.name,
        redeemType = "barcode",
        savingsPercentage = 250,
        active = true,
        denominationsType = "fixed",
        sourceId = "ctx-source"
    )
    private val cachedPiggyCardsRow = cachedCtxRow.copy(
        id = 2,
        provider = GiftCardProviderType.PiggyCards.name,
        savingsPercentage = 100,
        sourceId = "piggycards-source"
    )

    private val cachedCardsRelayRow = cachedCtxRow.copy(
        id = 3,
        provider = GiftCardProviderType.CardsRelay.name,
        sourceId = "cardsrelay-source"
    )

    // ...while PiggyCards' API currently sells a $3 to $2,000 range
    private val liveRangeCard = UpdatedMerchantDetails(
        id = "piggycards-source",
        denominations = listOf(3.0, 2000.0),
        denominationsType = "min-max",
        savingsPercentage = 175,
        redeemType = "barcode",
        enabled = true
    )

    private fun merchant() = Merchant(
        plusCode = "",
        addDate = "2021-09-08 11:22",
        updateDate = "2021-09-08 12:22",
        deeplink = "",
        paymentMethod = "gift card"
    ).apply {
        id = 1
        this.merchantId = this@DashSpendViewModelTest.merchantId
        name = "Home Depot"
        active = true
        sourceId = "piggycards-source"
        // CTX first, so a provider matched by position would pick the wrong row
        giftCardProviders = listOf(cachedCtxRow, cachedPiggyCardsRow)
    }

    private fun viewModel(
        piggyCardsRepository: DashSpendRepository,
        ctxRepository: DashSpendRepository = mock(),
        cardsRelayRepository: DashSpendRepository = mock(),
        providers: List<GiftCardProvider> = listOf(cachedCtxRow, cachedPiggyCardsRow),
        balance: Dash = Dash.ZERO,
        sendPaymentService: SendPaymentService = mock(),
        blockchainState: Flow<BlockchainState?> = emptyFlow(),
        usdRate: org.dash.wallet.common.data.entity.ExchangeRate? = null,
        giftCardDao: GiftCardDao = mock()
    ): DashSpendViewModel {
        val providerDao = mock<GiftCardProviderDao> {
            onBlocking {
                getProviderByMerchantId(eq(merchantId), eq(GiftCardProviderType.PiggyCards.name))
            } doReturn cachedPiggyCardsRow
            onBlocking {
                getProviderByMerchantId(eq(merchantId), eq(GiftCardProviderType.CardsRelay.name))
            } doReturn cachedCardsRelayRow
            onBlocking { getProvidersByMerchantId(eq(merchantId)) } doReturn providers
        }
        // Mockito answers null for an unstubbed Flow; a test that does not follow the engine's
        // readiness gets one that never moves.
        @Suppress("SENSELESS_COMPARISON")
        if (sendPaymentService.observeMaxSendableReadable() == null) {
            whenever(sendPaymentService.observeMaxSendableReadable()).thenReturn(emptyFlow())
        }
        val repositoryFactory = mock<DashSpendRepositoryFactory> {
            on { create(eq(GiftCardProviderType.CTX)) } doReturn ctxRepository
            on { create(eq(GiftCardProviderType.PiggyCards)) } doReturn piggyCardsRepository
            on { create(eq(GiftCardProviderType.CardsRelay)) } doReturn cardsRelayRepository
        }

        return DashSpendViewModel(
            mock<WalletDataProvider> { on { observeTotalBalance() } doReturn flowOf(balance) },
            mock<ExchangeRatesProvider> {
                on { observeExchangeRate(any()) } doReturn (usdRate?.let { flowOf(it) } ?: emptyFlow())
            },
            mock<Configuration>(),
            sendPaymentService,
            repositoryFactory,
            mock<TransactionMetadataProvider>(),
            giftCardDao,
            providerDao,
            mock<NetworkStateInt> { on { isConnected } doReturn MutableStateFlow(true) },
            mock<AnalyticsService>(),
            SavedStateHandle(),
            mock<MerchantDao>(),
            mock<CTXSpendConfig>(),
            mock<BlockchainStateProvider> {
                on { observeState() } doReturn blockchainState
                on { observeFirstSyncDone() } doReturn emptyFlow()
            },
            // nothing outstanding: these tests are about merchant details, and the view model
            // refuses to start a purchase until this says so explicitly
            mock<UnresolvedPaymentsProvider> {
                on { observeUnresolvedGiftCardPurchase() } doReturn flowOf(false)
            }
        )
    }

    @Test
    fun theCeiling_isTheEnginesMax_whenItIsKnown() {
        // 1 DASH, of which the payment engine can pay at most 0.9: the rest is the fee and
        // coins a payment cannot spend. A card is compared with the 0.9, not the 1.
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn Dash.valueOf(90_000_000L)
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(mock(), balance = Dash.valueOf(100_000_000L), sendPaymentService = service)

        // One snapshot: the reserve and the balance it was read against.
        assertEquals(
            DashSpendViewModel.PurchaseFunds(
                Dash.valueOf(100_000_000L),
                Dash.valueOf(10_000_000L),
                readAgainstMax = true
            ),
            viewModel.purchaseFunds.value
        )
        assertEquals(Dash.valueOf(90_000_000L), viewModel.purchaseFunds.value.ceiling)
    }

    @Test
    fun theCart_isCheckedAgainstTheCeilingReadAtConfirmation() = runBlocking {
        // 1 DASH at $100, of which the engine can pay 0.5: a $40 cart fits, a $60 one does not,
        // whatever the amount screen showed before the Max fell.
        var max = Dash.valueOf(100_000_000L)
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doAnswer { max }
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(
            mock(),
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.setGiftCardMerchant(merchant())
        max = Dash.valueOf(50_000_000L)

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "40"), 1)
        assertEquals(DashSpendViewModel.CartCheck.FITS, viewModel.checkCartAgainstCeiling())
        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "60"), 1)
        assertEquals(DashSpendViewModel.CartCheck.TOO_BIG, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCart_isPricedAtEachDenominationsOwnDiscount() = runBlocking {
        // $50 payable; the $54 card is 2% off ($52.92) though another card is 10% off. Priced at
        // the merchant's best discount ($48.60) it would pass; at its own it does not.
        val piggyCards = mock<DashSpendRepository> {
            on { getGiftCardDiscount(any(), eq(54.0)) } doReturn 0.02
        }
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn Dash.valueOf(50_000_000L)
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(
            piggyCards,
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards
        viewModel.setGiftCardMerchant(merchant().apply { savingsPercentage = 1000 })

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "54"), 1)
        assertEquals(DashSpendViewModel.CartCheck.TOO_BIG, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCart_isPricedInDecimal_asTheConfirmationShowsIt() = runBlocking {
        // A $100 card at 2.47% off is $97.53. In doubles 1 - 0.0247 is 0.9753000000000001, which
        // rounded up is $97.54: a ceiling of exactly $97.53 must still take the card.
        val piggyCards = mock<DashSpendRepository> {
            on { getGiftCardDiscount(any(), eq(100.0)) } doReturn 0.0247
        }
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn Dash.valueOf(97_530_000L)
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(
            piggyCards,
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "100"), 1)
        assertEquals(DashSpendViewModel.CartCheck.FITS, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCart_isPricedAtTheDiscountWithoutItsDoubleError() = runBlocking {
        // PiggyCards' 4.3% less its 1.5% fee is (4.3 - 1.5) / 100 = 0.027999999999999997 as a
        // double: taken as is, a $100 card rounds up to $97.21. A $97.20 ceiling must take it.
        val piggyCards = mock<DashSpendRepository> {
            on { getGiftCardDiscount(any(), eq(100.0)) } doReturn (4.3 - 1.5) / 100
        }
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn Dash.valueOf(97_200_000L)
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(
            piggyCards,
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "100"), 1)
        assertEquals(DashSpendViewModel.CartCheck.FITS, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCartPrice_isTheDecimalPrice_theConfirmationShowsAndCheckoutChecks() {
        // As doubles, 500 * (1 - 0.0247) rounds up to $487.66; checkout must not charge a cent
        // the confirmation did not show, nor show one it does not charge.
        val repository = mock<DashSpendRepository> {
            on { getGiftCardDiscount(any(), eq(500.0)) } doReturn 0.0247
            on { getGiftCardDiscount(any(), eq(25.0)) } doReturn (4.3 - 1.5) / 100
        }
        val viewModel = viewModel(repository)
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "500"), 1)
        assertEquals(java.math.BigDecimal("487.65"), viewModel.cartPrice())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "25"), 3)
        assertEquals(java.math.BigDecimal("72.90"), viewModel.cartPrice())
    }

    @Test
    fun aCardsRelayPrice_followsTheAmountsOwnSaving_premiumIncluded() {
        // Mock Premium: a $10 card at -920 bps costs $10.92; Mock Range Card: $5 in the 71 bps
        // band costs $4.96, to the nearest cent as CardsRelay quotes it
        val cardsRelayRow = cachedCtxRow.copy(
            id = 3,
            provider = GiftCardProviderType.CardsRelay.name,
            savingsPercentage = -920,
            sourceId = "cardsrelay-source"
        )
        val cardsRelay = mock<DashSpendRepository> {
            on { getGiftCardDiscount(eq("cardsrelay-source"), eq(10.0)) } doReturn -0.092
            on { getGiftCardDiscount(eq("cardsrelay-source"), eq(5.0)) } doReturn 0.0071
        }
        val viewModel = viewModel(mock(), cardsRelayRepository = cardsRelay)
        viewModel.selectedProvider = GiftCardProviderType.CardsRelay
        viewModel.setGiftCardMerchant(merchant().apply { giftCardProviders = listOf(cachedCtxRow, cardsRelayRow) })

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "10"), 1)
        assertEquals(java.math.BigDecimal("10.92"), viewModel.cartPrice())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "5"), 1)
        assertEquals(java.math.BigDecimal("4.96"), viewModel.cartPrice())
    }

    @Test
    fun aCardsRelayOrder_waitsForThisMerchantsLiveDetails(): Unit = runBlocking {
        var live: UpdatedMerchantDetails? = UpdatedMerchantDetails(
            id = "cardsrelay-source",
            denominations = listOf(10.0, 25.0),
            denominationsType = "fixed",
            savingsPercentage = 70,
            redeemType = "number",
            enabled = true,
            quantity = mapOf(10.0 to 3, 25.0 to 2)
        )
        val cardsRelay = mock<DashSpendRepository> {
            onBlocking { getMerchant(eq("cardsrelay-source")) } doAnswer {
                live ?: throw RuntimeException("offline")
            }
            onBlocking { orderGiftcard(any(), any(), any(), any()) } doReturn emptyList()
        }
        val viewModel = viewModel(mock(), cardsRelayRepository = cardsRelay)
        viewModel.selectedProvider = GiftCardProviderType.CardsRelay
        val merchant = merchant().apply { giftCardProviders = listOf(cachedCardsRelayRow) }
        suspend fun refused() = runCatching { viewModel.purchaseGiftCard() }.exceptionOrNull() is CTXSpendException

        // A confirmation restored after a rotation: the cart and the merchant are kept, while the
        // screen's new read of the live details is still pending
        viewModel.setGiftCardMerchant(merchant)
        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "10"), 1)
        assertTrue(refused())
        // what the confirmation reads when a payment ends, to close rather than offer Confirm again
        assertFalse(viewModel.canOrderFromHeldDetails())

        assertTrue(viewModel.refreshedMerchantDetails(merchant) != null)
        assertTrue(viewModel.canOrderFromHeldDetails())
        viewModel.purchaseGiftCard()
        verify(cardsRelay, times(1)).orderGiftcard(any(), any(), any(), any())

        // a later read that fails, or finds the merchant disabled, takes it back
        live = null
        assertEquals(null, viewModel.refreshedMerchantDetails(merchant))
        assertTrue(refused())
        assertFalse(viewModel.canOrderFromHeldDetails())
        live = UpdatedMerchantDetails(
            id = "cardsrelay-source",
            denominations = listOf(10.0),
            denominationsType = "fixed",
            enabled = false
        )
        viewModel.refreshedMerchantDetails(merchant)
        assertTrue(refused())
        assertFalse(viewModel.canOrderFromHeldDetails())
        verify(cardsRelay, times(1)).orderGiftcard(any(), any(), any(), any())
    }

    @Test
    fun refreshedMerchantDetails_isNull_whenTheLiveDetailsCannotBeRead() = runBlocking {
        // CardsRelay refuses to sell from cached data; the others keep the cached merchant
        val piggyCards = mock<DashSpendRepository> {
            onBlocking { getMerchant(any()) } doThrow RuntimeException("offline")
        }
        val viewModel = viewModel(piggyCards)
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards
        val merchant = merchant()

        assertEquals(null, viewModel.refreshedMerchantDetails(merchant))
        assertEquals(merchant, viewModel.updateMerchantDetails(merchant))
        // a confirmation for them is kept when a payment ends, as before
        viewModel.setGiftCardMerchant(merchant)
        assertTrue(viewModel.canOrderFromHeldDetails())
    }

    @Test
    fun theCart_isNotChecked_whenTheEngineBuildsThePayment_andItsMaxIsUnknown() = runBlocking {
        // During a DashPay rewind the shown total is held and the Max cannot be read: the held
        // total less the fee reserve is not what the engine can spend, so no order is placed.
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn null
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
            onBlocking { paysWithinMaxSendable() } doReturn true
        }
        val viewModel = viewModel(
            mock(),
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "10"), 1)
        assertEquals(DashSpendViewModel.CartCheck.UNKNOWN, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCart_isCheckedAgainstTheFeeReserve_beforeTheEngineBuildsThePayment() = runBlocking {
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn null
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
            onBlocking { paysWithinMaxSendable() } doReturn false
        }
        val viewModel = viewModel(
            mock(),
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "10"), 1)
        assertEquals(DashSpendViewModel.CartCheck.FITS, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun theCart_isNotChecked_againstTheLastSnapshot_whenTheReadAtConfirmationFails() = runBlocking {
        var fail = false
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doAnswer {
                if (fail) throw IllegalStateException("engine unavailable") else Dash.valueOf(100_000_000L)
            }
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(
            mock(),
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            usdRate = org.dash.wallet.common.data.entity.ExchangeRate("USD", "100")
        )
        viewModel.setGiftCardMerchant(merchant())
        fail = true

        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "10"), 1)
        assertEquals(DashSpendViewModel.CartCheck.UNKNOWN, viewModel.checkCartAgainstCeiling())
    }

    @Test
    fun aRestoredMerchant_keepsTheProviderRowItsRefreshResolved_soCheckoutFindsTheDiscount() = runBlocking {
        // Restored from Room, the merchant has no provider rows (@Ignore). The refresh resolves
        // the row through the DAO; without it checkout would price the card at face value.
        val piggyCards = mock<DashSpendRepository> {
            onBlocking { getMerchant(eq("piggycards-source")) } doReturn liveRangeCard
            on { getGiftCardDiscount(eq("piggycards-source"), any()) } doReturn 0.05
        }
        val viewModel = viewModel(piggyCards)
        viewModel.selectedProvider = GiftCardProviderType.PiggyCards

        val updated = viewModel.updateMerchantDetails(merchant().apply { giftCardProviders = emptyList() })
        viewModel.setGiftCardMerchant(updated)

        assertEquals(175, updated.giftCardProviders.single().savingsPercentage)
        assertEquals(0.05, viewModel.getGiftCardDiscount(100.0), 0.0)
    }

    @Test
    fun theCeiling_followsTheEnginesMax_whenTheSyncStateMoves_andTheBalanceDoesNot() {
        // Mid-replay the engine's Max is partial; the total is held, so it never changes.
        var max = Dash.ZERO
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doAnswer { max }
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        fun state(replaying: Boolean, height: Int) = org.dash.wallet.common.data.entity.BlockchainState(
            null,
            height,
            replaying,
            mutableSetOf(),
            0,
            0,
            100
        )
        val states = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(state(true, 10))
        val viewModel = viewModel(
            mock(),
            balance = Dash.valueOf(100_000_000L),
            sendPaymentService = service,
            blockchainState = states
        )
        assertEquals(Dash.valueOf(100_000_000L), viewModel.purchaseFunds.value.feeReserve)

        max = Dash.valueOf(99_980_000L)
        states.value = state(false, 10)

        assertEquals(Dash.valueOf(20_000L), viewModel.purchaseFunds.value.feeReserve)
    }

    @Test
    fun theCeiling_followsTheEnginesMax_whenItBecomesReadable_withNoSyncStateChange() {
        // A reconnect at the same tip: the Room state does not move, only the engine's gate opens.
        var max: Dash? = null
        val readable = MutableStateFlow(false)
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doAnswer { max }
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
            on { observeMaxSendableReadable() } doReturn readable
        }
        val viewModel = viewModel(mock(), balance = Dash.valueOf(100_000_000L), sendPaymentService = service)
        assertEquals(Dash.valueOf(22_600L), viewModel.purchaseFunds.value.feeReserve)

        max = Dash.valueOf(90_000_000L)
        readable.value = true

        assertEquals(Dash.valueOf(10_000_000L), viewModel.purchaseFunds.value.feeReserve)
    }

    @Test
    fun theCeiling_holdsBackTheFeeReserve_whenTheEnginesMaxIsUnknown() {
        val service = mock<SendPaymentService> {
            onBlocking { maxSendable() } doReturn null
            onBlocking { sendFeeReserve() } doReturn Dash.valueOf(22_600L)
        }
        val viewModel = viewModel(mock(), balance = Dash.valueOf(100_000_000L), sendPaymentService = service)

        assertEquals(Dash.valueOf(22_600L), viewModel.purchaseFunds.value.feeReserve)
    }

    @Test
    fun updateMerchantDetails_selectedProviderIsNotFirst_refreshesThatRowFromLiveData() {
        runBlocking {
            val piggyCards = mock<DashSpendRepository> {
                onBlocking { getMerchant(eq("piggycards-source")) } doReturn liveRangeCard
            }
            val viewModel = viewModel(piggyCards)
            viewModel.selectedProvider = GiftCardProviderType.PiggyCards

            val updated = viewModel.updateMerchantDetails(merchant())

            val refreshed = updated.giftCardProviders.first {
                it.provider == GiftCardProviderType.PiggyCards.name
            }
            assertEquals("min-max", refreshed.denominationsType)
            assertEquals(175, refreshed.savingsPercentage)
            assertEquals(true, refreshed.active)

            val untouched = updated.giftCardProviders.first { it.provider == GiftCardProviderType.CTX.name }
            assertEquals(cachedCtxRow, untouched)

            // The purchase screen reads the range and the mode from the merchant itself
            assertFalse(updated.fixedDenomination)
            assertEquals("min-max", updated.denominationsType)
            assertEquals(3.0, updated.minCardPurchase!!, 0.0)
            assertEquals(2000.0, updated.maxCardPurchase!!, 0.0)
        }
    }

    @Test
    fun updateMerchantDetailsForAllProviders_liveTypeReplacesTheCachedOne() {
        // Regression test: the list and details subtitles read denominationsType from the
        // provider row this refresh writes. It used to carry only savings and availability, so a
        // merchant that had switched between fixed cards and a range still showed the explore
        // dataset's stale type while the purchase screen showed the live one.
        runBlocking {
            val ctx = mock<DashSpendRepository> {
                onBlocking { isUserSignedIn() } doReturn true
                onBlocking { getMerchant(eq("ctx-source")) } doReturn liveRangeCard.copy(id = "ctx-source")
            }
            // Not signed in, so this provider has no live data and must keep what it cached
            val piggyCards = mock<DashSpendRepository> {
                onBlocking { isUserSignedIn() } doReturn false
            }
            val viewModel = viewModel(piggyCards, ctxRepository = ctx)

            val updated = viewModel.updateMerchantDetailsForAllProviders(merchant())

            val refreshed = updated.giftCardProviders.first { it.provider == GiftCardProviderType.CTX.name }
            assertEquals("min-max", refreshed.denominationsType)
            assertEquals(175, refreshed.savingsPercentage)
            assertEquals(true, refreshed.active)

            val untouched = updated.giftCardProviders.first {
                it.provider == GiftCardProviderType.PiggyCards.name
            }
            assertEquals(cachedPiggyCardsRow, untouched)
        }
    }

    @Test
    fun aNewCode_isSentToTheEmailTheSignInStartedWith(): Unit = runBlocking {
        val cardsRelay = mock<DashSpendRepository> {
            on { userEmail } doReturn flowOf("user@example.com")
            onBlocking { login(any()) } doReturn true
        }
        val viewModel = viewModel(mock(), cardsRelayRepository = cardsRelay)

        assertTrue(viewModel.resendCode(GiftCardProviderType.CardsRelay))
        verify(cardsRelay).login("user@example.com")
    }

    @Test
    fun noNewCode_isRequestedWithoutAnEmail(): Unit = runBlocking {
        val cardsRelay = mock<DashSpendRepository> {
            on { userEmail } doReturn flowOf(null)
        }
        val viewModel = viewModel(mock(), cardsRelayRepository = cardsRelay)

        assertFalse(viewModel.resendCode(GiftCardProviderType.CardsRelay))
        verify(cardsRelay, never()).login(any())
    }

    @Test
    fun ctxCheckout_keepsTheChallengeForTheReopenedCard() {
        runBlocking {
            val txId = "00".repeat(32)
            val link = "https://spend.ctx.com/gift-cards/order-1/redeem"
            val api = mock<CTXSpendApi> {
                onBlocking { purchaseGiftCard(any()) } doReturn GiftCardResponse(
                    id = "order-1",
                    status = "unpaid",
                    redeemUrl = link,
                    redeemUrlChallenge = "A1B2C3",
                    fiatAmount = "23.75"
                )
            }
            val repository = CTXSpendRepository(api, mock(), mock())
            val giftCardDao = mock<GiftCardDao>()

            val ordered = repository.orderGiftcard("DASH", "USD", GiftCardShoppingCart(25.0, 1), "ctx-source")
            viewModel(mock(), giftCardDao = giftCardDao).saveGiftCardDummy(txId, ordered)

            val saved = argumentCaptor<List<GiftCard>>()
            verify(giftCardDao).insertGiftCards(saved.capture())
            whenever(giftCardDao.observeCardForTransaction(any())).thenReturn(flowOf(saved.firstValue))
            val metadataProvider = mock<TransactionMetadataProvider> {
                on { observeTransactionMetadata(any<TxId>()) } doReturn emptyFlow()
            }
            val reopened = GiftCardDetailsViewModel(
                mock(),
                mock(),
                giftCardDao,
                metadataProvider,
                mock(),
                repository,
                mock(),
                mock(),
                mock(),
                mock(),
                mock()
            )
            reopened.init(txId)

            val card = reopened.uiState.value.giftCards.single()
            assertEquals(link, card.merchantUrl)
            assertEquals("A1B2C3", card.redeemUrlChallenge)
            // the card's value, not the discounted amount paid
            assertEquals(25.0, card.price, 0.0)
            // A saved link stops polling, so nothing else would deliver the challenge later.
            verify(api, never()).getGiftCardByOrderId(any())
            verify(api, never()).getGiftCardByTxId(any())
            // its card observer reads the provider on Dispatchers.IO: let that finish before the rule resets Main
            cancelAndAwait(listOf(reopened.viewModelScope.coroutineContext.job))
        }
    }

    @Test
    fun aCardsRelayReport_leavesOutTheCardNumberPinAndLink_butKeepsTheOrderAndErrorCode() {
        val card = GiftCardInfo(
            id = "order-1",
            status = GiftCardStatus.FULFILLED,
            cardNumber = "TEST-6A3A-36D8-F87E",
            cardPin = "8107",
            redeemUrl = "https://example.com/redeem/secret",
            fiatAmount = "10.00",
            rejectionReason = null
        )
        val viewModel = viewModel(mock())
        val cardsRelay = CTXSpendException(
            "CardsRelay error 403 POST /gift-cards",
            ServiceName.CardsRelay,
            403,
            """{"code":"ORDER_REFUSED","message":"x"}"""
        ).apply { giftCardResponse = card }

        val report = viewModel.createReportEmail(cardsRelay)

        assertFalse(report.contains("TEST-6A3A-36D8-F87E"))
        assertFalse(report.contains("8107"))
        assertFalse(report.contains("redeem/secret"))
        assertTrue(report.contains("id: order-1"))
        assertTrue(report.contains("fiatAmount: 10.00"))
        assertTrue(report.contains("error code: ORDER_REFUSED"))

        // other providers' reports are unchanged
        val piggyCards = CTXSpendException("PiggyCards error", ServiceName.PiggyCards, 500, null)
            .apply { giftCardResponse = card }
        assertTrue(viewModel.createReportEmail(piggyCards).contains("cardNumber: TEST-6A3A-36D8-F87E"))
    }

    @Test
    fun aCardsRelayReport_goesToCardsRelay_andToDash() {
        val viewModel = viewModel(mock())

        assertEquals(
            listOf("dash@support.cardsrelay.com", "support@dash.org"),
            viewModel.getSupportEmail(true, ServiceName.CardsRelay).toList()
        )
        // a problem that is not the provider's stays with Dash
        assertEquals(listOf("support@dash.org"), viewModel.getSupportEmail(false, ServiceName.CardsRelay).toList())
    }

    @Test
    fun setGiftCardMerchant_publishesARefreshThatOnlyChangesTheLimits() {
        val viewModel = viewModel(mock())
        viewModel.setGiftCardMerchant(merchant())

        viewModel.setGiftCardMerchant(
            merchant().apply {
                minCardPurchase = 3.0
                maxCardPurchase = 2000.0
            }
        )

        assertEquals(3.0, viewModel.giftCardMerchant.value?.minCardPurchase)
        assertEquals(2000.0, viewModel.giftCardMerchant.value?.maxCardPurchase)
    }

    @Test
    fun aReportOnASavedOrder_takesTheMerchantAndAmountsFromItsCards() {
        val txId = "ab".repeat(32)
        val cards = listOf(25.0, 25.0, 50.0).mapIndexed { index, price ->
            GiftCard.fromHex(txId, merchantName = "Brinker", price = price, note = "order-1", index = index)
        }
        val viewModel = viewModel(mock())
        assertTrue(viewModel.createReportEmail(null).contains("No merchant selected"))

        // another merchant left selected on the purchase screen is not the order's
        viewModel.setGiftCardMerchant(merchant())
        viewModel.setGiftCardOrderInfo(FiatValue.parseFiat("USD", "40"), 1)
        val report = viewModel.createReportEmail(null, cards)

        assertTrue(report.contains("name: Brinker"))
        assertTrue(report.contains("amount(s) entered: 25.0, 50.0"))
        assertTrue(report.contains("quantity: 2, 1"))
        assertTrue(report.contains("order: order-1"))
        assertFalse(report.contains("Home Depot"))
    }

    @Test
    fun aReportOnARestoredOrder_doesNotGiveAnUnknownAmountAsZero() {
        val card = GiftCard.fromHex("ab".repeat(32), merchantName = "Brinker", note = "order-1")

        val report = viewModel(mock()).createReportEmail(null, listOf(card))

        assertTrue(report.contains("amount(s) entered: N/A"))
        assertTrue(report.contains("quantity: 1"))
    }
}
