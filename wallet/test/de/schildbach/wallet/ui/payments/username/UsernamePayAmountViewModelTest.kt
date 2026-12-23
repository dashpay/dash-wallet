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

package de.schildbach.wallet.ui.payments.username

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlanner
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.util.readRetryDelayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UsernamePayAmountViewModelTest {
    @get:Rule
    val mainRule = MainCoroutineRule(UnconfinedTestDispatcher())

    private val shielded = MutableStateFlow<Dash?>(Dash(10_000_000)) // 0.1 DASH
    private val identity = MutableStateFlow<IdentityShieldedBalance>(IdentityShieldedBalance.Known(Dash(20_000_000)))
    private val hasUsername = MutableStateFlow<Boolean?>(true)
    private val rate = MutableStateFlow<ExchangeRate?>(null)
    private val currency = MutableStateFlow("USD")

    /** What the USD rate query answers; a never-answering flow models a query still running. */
    private var usdRate: Flow<ExchangeRate?> = rate

    /** The EUR rate, which answers only once set (a currency change's rate query still running). */
    private val eurRate = kotlinx.coroutines.flow.MutableSharedFlow<ExchangeRate?>(replay = 1)

    private val reads = object : UsernamePayAmountReads {
        override fun observeShieldedBalance(): Flow<Dash?> = shielded
        override fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance> = identity
        override fun observeHasUsername(): Flow<Boolean?> = hasUsername
    }

    /** A flat fee per payment, in credits (1 000 duffs = 0.00001 DASH). */
    private val feeCredits = 1_000_000L

    /** Plans as the SDK would: the fee on top of an exact amount; Max as [maxRecipientCredits]. */
    private inner class FakePlanner : ShieldedSpendPlanner {
        val calls = mutableListOf<Pair<ShieldedPaySource, ShieldedSpendAmount>>()
        var maxRecipientCredits = 9_000_000_000L
        var gate: CompletableDeferred<Unit>? = null

        /** When set, what a Max plan answers instead of a plan. */
        var maxAnswer: ShieldedSpendPlan? = null

        override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan {
            calls += source to amount
            gate?.await()
            if (amount == ShieldedSpendAmount.SweepAll) maxAnswer?.let { return it }
            return when (amount) {
                is ShieldedSpendAmount.Exact ->
                    plannedForTest(feeCredits, amount.credits, amount.credits + feeCredits)
                ShieldedSpendAmount.SweepAll ->
                    plannedForTest(feeCredits, maxRecipientCredits, maxRecipientCredits + feeCredits)
            }
        }
    }

    private fun viewModel(
        planner: ShieldedSpendPlanner = FakePlanner(),
        displayName: String? = "Bob Lee",
        savedState: SavedStateHandle = savedStateFor(displayName)
    ): UsernamePayAmountViewModel {
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns currency
            every { observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns flowOf(false)
        }
        val rates = mockk<ExchangeRatesProvider> {
            every { observeExchangeRate("USD") } answers { usdRate }
            every { observeExchangeRate("EUR") } returns eurRate
        }
        return UsernamePayAmountViewModel(reads, planner, walletUIConfig, rates, savedState)
    }

    private fun savedStateFor(displayName: String? = "Bob Lee") = SavedStateHandle(
        mapOf(
            ShieldedPayRecipient.ARG_USERNAME to "bob",
            ShieldedPayRecipient.ARG_IDENTITY_ID to "identity",
            ShieldedPayRecipient.ARG_DISPLAY_NAME to displayName
        )
    )

    private fun UsernamePayAmountViewModel.type(text: String) = text.forEach { onKeyInput(it.toString()) }

    private val UsernamePayAmountViewModel.state get() = uiState.value

    // ── Sources ─────────────────────────────────────────────────────────────

    @Test
    fun withAUsername_bothSourcesShowTheirBalances_andShieldedIsTheDefault() = runTest {
        val vm = viewModel()
        assertEquals(listOf(ShieldedPaySource.SHIELDED, ShieldedPaySource.IDENTITY_SHIELDED), vm.state.sources)
        assertEquals(ShieldedPaySource.SHIELDED, vm.state.source)
        assertEquals(SourceBalance.Known(Dash(10_000_000)), vm.state.balanceOf(ShieldedPaySource.SHIELDED))
        assertEquals(SourceBalance.Known(Dash(20_000_000)), vm.state.balanceOf(ShieldedPaySource.IDENTITY_SHIELDED))

        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, vm.state.source)
        assertEquals(SourceBalance.Known(Dash(20_000_000)), vm.state.balance)
    }

    @Test
    fun withoutAUsername_onlyShielded_andIdentityShieldedCannotBePicked() = runTest {
        hasUsername.value = false
        val vm = viewModel()
        assertEquals(listOf(ShieldedPaySource.SHIELDED), vm.state.sources)
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        assertEquals(ShieldedPaySource.SHIELDED, vm.state.source)
    }

    @Test
    fun losingTheUsername_movesBackToShielded() = runTest {
        val vm = viewModel()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        hasUsername.value = false
        assertEquals(ShieldedPaySource.SHIELDED, vm.state.source)
        assertEquals(listOf(ShieldedPaySource.SHIELDED), vm.state.sources)
    }

    @Test
    fun anUnreadableUsername_isUnknown_keepsTheSource_blocked_andComesBackWhenReadable() = runTest {
        val vm = viewModel()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        vm.type("0.01")
        assertTrue(vm.state.canContinue)

        hasUsername.value = null // the read failing: unknown, not "no username"
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, vm.state.source)
        assertEquals(SourceBalance.Unavailable, vm.state.balance)
        assertFalse(vm.state.canContinue)

        hasUsername.value = true
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun theRepository_retriesAFailedUsernameRead_asUnknown() = runTest {
        var reads = 0
        val identityConfig = mockk<de.schildbach.wallet.database.entity.BlockchainIdentityConfig> {
            every { observePreservingErrors() } returns kotlinx.coroutines.flow.flow {
                reads++
                if (reads == 1) throw java.io.IOException("store")
                emit(mockk<de.schildbach.wallet.database.entity.BlockchainIdentityData> { every { hasUsername } returns true })
            }
        }
        val repository = UsernamePayAmountRepository(mockk(), mockk(), identityConfig)
        val values = mutableListOf<Boolean?>()
        val job = launch { repository.observeHasUsername().collect { values += it } }
        advanceUntilIdle()
        job.cancel()
        assertEquals(listOf(null, true), values)
    }

    // ── Balances ────────────────────────────────────────────────────────────

    @Test
    fun anUnknownBalance_isNotZero_andBlocksContinueWithItsReason() = runTest {
        shielded.value = null
        identity.value = IdentityShieldedBalance.Unknown
        val vm = viewModel()
        assertEquals(SourceBalance.Unavailable, vm.state.balance)
        assertEquals(SourceBalance.Unavailable, vm.state.balanceOf(ShieldedPaySource.IDENTITY_SHIELDED))
        assertFalse(vm.state.offersMax)
        vm.type("0.01")
        assertEquals(UsernamePayProblem.BalanceUnavailable, vm.state.problem)
        assertFalse(vm.state.canContinue)
    }

    @Test
    fun theRepository_offersIdentityShielded_onlySettled_andReadsItAgainAfterASpend() = runTest {
        val status = MutableStateFlow(ShieldedSyncStatus.READY)
        val reconciling = MutableStateFlow(true) // restored after a restart, or a spend running
        var stored = Dash(20_000_000)
        val service = mockk<ShieldedBalanceService> {
            every { shieldedSyncStatus } returns status
            every { shieldedSpendReconciling } returns reconciling
            // The value read when it is observed: a busy read keeps the last one.
            every { observeIdentityShieldedBalance() } answers { flowOf(IdentityShieldedBalance.Known(stored)) }
        }
        val values = mutableListOf<IdentityShieldedBalance>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            UsernamePayAmountRepository(mockk(), service, mockk()).observeIdentityShieldedBalance().collect { values += it }
        }
        assertEquals(listOf<IdentityShieldedBalance>(IdentityShieldedBalance.Unknown), values)

        reconciling.value = false
        assertEquals(IdentityShieldedBalance.Known(Dash(20_000_000)), values.last())

        reconciling.value = true // a spend starts: the amount read before it is not offered
        assertEquals(IdentityShieldedBalance.Unknown, values.last())
        stored = Dash(5_000_000)
        reconciling.value = false
        assertEquals(IdentityShieldedBalance.Known(Dash(5_000_000)), values.last())

        status.value = ShieldedSyncStatus.NOT_READY
        assertEquals(IdentityShieldedBalance.Unknown, values.last())
        job.cancel()
    }

    // ── Amount ──────────────────────────────────────────────────────────────

    @Test
    fun theAmount_isParsedExactly_toEightDecimals_andPlannedInCredits() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.type("0.012345678") // the ninth decimal is refused
        assertEquals("0.01234567", vm.state.amountText)
        assertEquals(Dash(1_234_567), vm.state.amount)
        assertEquals(ShieldedPaySource.SHIELDED to ShieldedSpendAmount.Exact(1_234_567_000L), planner.calls.last())
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun anAmountEqualToTheFee_isRefused_andOneAboveIsAccepted() = runTest {
        val vm = viewModel()
        vm.type("0.00001") // 1 000 duffs = the fee
        assertEquals(UsernamePayProblem.NotAboveFee(Dash(1_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)

        vm.onKeyInput("back")
        vm.type("2") // 0.00002
        assertNull(vm.state.problem)
        assertTrue(vm.state.canContinue)
        assertEquals(Dash(1_000), vm.state.plannedFee)
    }

    @Test
    fun anAmountAboveTheBalance_isInsufficient_withoutPlanning() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.type("0.2")
        assertEquals(UsernamePayProblem.InsufficientFunds, vm.state.problem)
        assertFalse(vm.state.canContinue)
        assertTrue(planner.calls.none { it.second is ShieldedSpendAmount.Exact })
    }

    @Test
    fun theWholeBalance_isInsufficient_onceItsFeeIsAdded() = runTest {
        val vm = viewModel()
        vm.type("0.1")
        assertEquals(UsernamePayProblem.InsufficientFunds, vm.state.problem)
        assertFalse(vm.state.canContinue)
    }

    // ── Max ─────────────────────────────────────────────────────────────────

    @Test
    fun max_isThePlansAmount_notTheBalanceMinusOneFee() = runTest {
        val planner = FakePlanner()
        // Several notes: the sweep pays more than one fee, so Max is below balance - fee.
        planner.maxRecipientCredits = 9_500_000_000L
        val vm = viewModel(planner)
        assertTrue(vm.state.offersMax)

        vm.onMaxClick()
        assertTrue(vm.state.isMax)
        assertEquals(Dash(9_500_000), vm.state.amount)
        assertEquals("0.095", vm.state.amountText)
        assertTrue(vm.state.canContinue)

        // Editing the Max edits the amount shown; it is typed from then on.
        vm.onKeyInput("1")
        assertFalse(vm.state.isMax)
        assertEquals("0.0951", vm.state.amountText)
    }

    @Test
    fun max_followsANewBalance() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.onMaxClick()
        planner.maxRecipientCredits = 4_000_000_000L
        shielded.value = Dash(5_000_000)
        assertEquals(Dash(4_000_000), vm.state.amount)
        assertEquals("0.04", vm.state.amountText)
    }

    @Test
    fun aFailedMax_staysOffered_andTappingItPlansAgain_withTheFailureShownMeanwhile() = runTest {
        val planner = FakePlanner()
        planner.maxAnswer = ShieldedSpendPlan.Failed
        val vm = viewModel(planner)
        // Same balance throughout: only the tap can plan Max again.
        assertTrue(vm.state.offersMax)

        vm.onMaxClick()
        assertTrue(vm.state.isMax)
        assertEquals(2, planner.calls.count { it.second == ShieldedSpendAmount.SweepAll })
        assertEquals(UsernamePayProblem.FeeFailed, vm.state.problem) // a Max with no amount says why
        assertFalse(vm.state.canContinue)

        planner.maxAnswer = null
        vm.onMaxClick()
        assertEquals(3, planner.calls.count { it.second == ShieldedSpendAmount.SweepAll })
        assertEquals(Dash(9_000_000), vm.state.amount)
        assertEquals("0.09", vm.state.amountText)
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun aFailedMax_isPlannedAgain_whenTheSourceIsPickedAgain() = runTest {
        val planner = FakePlanner()
        planner.maxAnswer = ShieldedSpendPlan.Failed
        val vm = viewModel(planner)
        planner.maxAnswer = null

        vm.onSourceSelected(ShieldedPaySource.SHIELDED)

        assertEquals(2, planner.calls.count { it.second == ShieldedSpendAmount.SweepAll })
        assertTrue(vm.state.currentMaxPlan is ShieldedSpendPlan.Planned)
        // A plan that did not fail is not asked again.
        vm.onSourceSelected(ShieldedPaySource.SHIELDED)
        assertEquals(2, planner.calls.count { it.second == ShieldedSpendAmount.SweepAll })
    }

    @Test
    fun aMaxWithNothingToSend_saysSo() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.onMaxClick()
        planner.maxAnswer = ShieldedSpendPlan.InsufficientFunds
        shielded.value = Dash(10_000_001) // a new balance plans Max again
        assertTrue(vm.state.isMax)
        assertEquals(UsernamePayProblem.InsufficientFunds, vm.state.problem)
        assertFalse(vm.state.offersMax)
    }

    @Test
    fun aKeyThatChangesNothing_keepsTheMax_exactly() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val planner = FakePlanner()
        planner.maxRecipientCredits = 9_123_456_000L // 0.09123456 DASH = $2.7370368
        val vm = viewModel(planner)
        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("2.74", vm.state.amountText)

        vm.type("5") // a third fiat decimal is refused
        vm.type(".") // and so is a second separator
        assertTrue(vm.state.isMax)
        assertEquals("2.74", vm.state.amountText)
        assertEquals(Dash(9_123_456), vm.state.amount)
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun editingAMax_whileItIsPlannedAgain_editsTheAmountOnShow() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.onMaxClick()
        assertEquals("0.09", vm.state.amountText)

        planner.gate = CompletableDeferred()
        shielded.value = Dash(10_000_001) // Max is planned again
        assertEquals("0.09", vm.state.amountText)
        assertFalse(vm.state.canContinue)

        vm.type("5")
        assertFalse(vm.state.isMax)
        assertEquals("0.095", vm.state.amountText)
        assertEquals(Dash(9_500_000), vm.state.amount)

        // The Max plan that answers late does not replace the typed amount.
        planner.gate?.complete(Unit)
        assertEquals("0.095", vm.state.amountText)
        assertEquals(9_500_000_000L, (vm.state.currentPlan as ShieldedSpendPlan.Planned).recipientCredits)
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun aMaxOfASourceThatIsGone_isNotPaidFromTheOtherOne() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertTrue(vm.state.canContinue)

        hasUsername.value = false
        assertEquals(ShieldedPaySource.SHIELDED, vm.state.source)
        assertFalse(vm.state.isMax)
        assertEquals("0", vm.state.amountText)
        assertEquals(Dash.ZERO, vm.state.amount)
        assertFalse(vm.state.canContinue)
    }

    @Test
    fun aMaxWithNoFiatValueThatFits_cannotContinueInFiat() = runTest {
        rate.value = ExchangeRate("USD", "90000000000") // one DASH fits, two do not
        shielded.value = Dash(300_000_000)
        val planner = FakePlanner()
        planner.maxRecipientCredits = 200_000_000_000L
        val vm = viewModel(planner)
        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("0", vm.state.amountText) // not the 2 DASH a Max would send
        assertFalse(vm.state.canContinue)

        vm.onCurrencySelected(dashMode = true)
        assertEquals("2", vm.state.amountText)
        assertTrue(vm.state.canContinue)
    }

    // ── Stale plans ─────────────────────────────────────────────────────────

    @Test
    fun aSourceOrBalanceChange_dropsThePlan_untilTheNewOneArrives() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.type("0.01")
        assertTrue(vm.state.canContinue)

        planner.gate = CompletableDeferred()
        shielded.value = Dash(10_000_001)
        assertNull(vm.state.currentPlan)
        assertFalse(vm.state.canContinue)
        planner.gate?.complete(Unit)
        assertTrue(vm.state.canContinue)

        planner.gate = CompletableDeferred()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        assertNull(vm.state.currentPlan)
        assertFalse(vm.state.canContinue)
        planner.gate?.complete(Unit)
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED to ShieldedSpendAmount.Exact(1_000_000_000L), planner.calls.last())
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun aPlanForAnOldAmount_isNeverUsed() = runTest {
        val planner = FakePlanner()
        val vm = viewModel(planner)
        planner.gate = CompletableDeferred()
        vm.type("0.01")
        vm.type("5") // 0.015 while 0.01 is still being planned
        planner.gate?.complete(Unit)
        val plan = vm.state.currentPlan as ShieldedSpendPlan.Planned
        assertEquals(1_500_000_000L, plan.recipientCredits)
    }

    @Test
    fun aFailedPlan_isNotAFee() = runTest {
        val vm = viewModel(
            object : ShieldedSpendPlanner {
                override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan =
                    throw IllegalStateException("boom")
            }
        )
        vm.type("0.01")
        assertEquals(UsernamePayProblem.FeeFailed, vm.state.problem)
        assertFalse(vm.state.canContinue)
        // Max offers no amount, only a new attempt (aFailedMax_staysOffered_…).
        assertTrue(vm.state.offersMax)
        assertNull((vm.state.currentMaxPlan as? ShieldedSpendPlan.Planned))
    }

    // ── Nothing to plan from (the runtime or the account is not ready) ──────

    @Test
    fun whenThePlannerIsUnavailable_continueAndMaxAreDisabled_withTheReason() = runTest {
        val vm = viewModel(
            object : ShieldedSpendPlanner {
                override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan =
                    ShieldedSpendPlan.Unavailable
            }
        )
        assertFalse(vm.state.offersMax)
        assertEquals(UsernamePayProblem.FeeUnavailable, vm.state.problem)
        vm.onMaxClick()
        assertFalse(vm.state.isMax)

        vm.type("0.01")
        assertEquals(UsernamePayProblem.FeeUnavailable, vm.state.problem)
        assertFalse(vm.state.canContinue)
        // It is asked again for as long as the screen is open: runTest would wait for that forever.
        vm.viewModelScope.cancel()
    }

    @Test
    fun anAccountReadyAgain_withTheSameBalance_isPlannedAgain() = runTest {
        var ready = true
        val planned = FakePlanner()
        val planner = object : ShieldedSpendPlanner {
            override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan =
                if (ready) planned.plan(source, amount) else ShieldedSpendPlan.Unavailable
        }
        val vm = viewModel(planner)
        // The SDK manager is replaced: its balance still reads the same, but nothing can be planned.
        ready = false
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        vm.type("0.01")
        assertEquals(UsernamePayProblem.FeeUnavailable, vm.state.problem)
        assertFalse(vm.state.offersMax)
        assertFalse(vm.state.canContinue)

        // The account is proved again: no new balance, amount or source tells the screen so.
        ready = true
        advanceTimeBy(readRetryDelayMs(0))
        runCurrent()
        assertNull(vm.state.problem)
        assertTrue(vm.state.offersMax)
        assertTrue(vm.state.canContinue)
        val asked = planned.calls.size
        advanceUntilIdle()
        assertEquals("a plan made is not asked again", asked, planned.calls.size)
    }

    // ── Fiat ────────────────────────────────────────────────────────────────

    @Test
    fun aFiatAmountNoLongHolds_isNoAmount_notACrash() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.onCurrencySelected(dashMode = false)
        vm.type("10000000000000") // more Dash than a Long of duffs at $30
        assertEquals(Dash.ZERO, vm.state.amount)
        assertFalse(vm.state.canContinue)
        vm.type("000000000") // more than a Long of fiat units
        assertEquals(Dash.ZERO, vm.state.amount)
        assertFalse(vm.state.canContinue)
    }

    @Test
    fun aPinnedAmount_isReRenderedInFiat_atANewRate() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.type("0.01")
        vm.onCurrencySelected(dashMode = false)
        assertEquals("0.30", vm.state.amountText)
        rate.value = ExchangeRate("USD", "40")
        assertEquals(Dash(1_000_000), vm.state.amount)
        assertEquals("0.40", vm.state.amountText)
    }

    @Test
    fun aDashAmountWithNoFiatValueThatFits_showsNoFiat_andStaysInDash() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.type("4000000000") // $120 billion: more fiat units than a Long holds
        assertNull(vm.state.secondaryAmountText)
        vm.onCurrencySelected(dashMode = false)
        assertTrue(vm.state.dashMode)
    }

    @Test
    fun aCurrencyChange_publishesTheCodeOnlyWithItsOwnRate() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.onCurrencySelected(dashMode = false)
        vm.type("0.3") // typed in fiat: $0.30 = 0.01 DASH
        assertEquals(Dash(1_000_000), vm.state.amount)

        currency.value = "EUR" // its rate is not known yet
        assertEquals("USD", vm.state.fiatCode)
        assertEquals(Dash(1_000_000), vm.state.amount)

        eurRate.emit(ExchangeRate("EUR", "20"))
        assertEquals("EUR", vm.state.fiatCode)
        assertEquals(Dash(1_500_000), vm.state.amount) // €0.30 at €20
    }

    @Test
    fun anUnusableRate_isNoRate_andDashEntryGoesOn() = runTest {
        listOf(null, "abc", "0", "-30").forEach { unusable ->
            rate.value = ExchangeRate("USD", unusable)
            val vm = viewModel()
            vm.type("0.01")
            assertNull(vm.state.rate)
            assertNull(vm.state.secondaryAmountText)
            assertFalse(vm.state.currencyPickerEnabled)
            assertTrue("rate $unusable", vm.state.canContinue)
        }
    }

    @Test
    fun aFailedRateRead_isNoRate_andIsRetried() = runTest {
        var rateReads = 0
        usdRate = kotlinx.coroutines.flow.flow {
            if (rateReads++ == 0) throw java.io.IOException("store")
            emit(ExchangeRate("USD", "30"))
        }
        val vm = viewModel()
        vm.type("0.01")
        assertNull(vm.state.rate)
        assertTrue(vm.state.canContinue)

        advanceTimeBy(readRetryDelayMs(0))
        runCurrent()
        assertEquals("0.30", vm.state.secondaryAmountText)
    }

    // ── Process death ───────────────────────────────────────────────────────

    @Test
    fun theDraft_survivesProcessDeath_andIsPlannedAgain() = runTest {
        val savedState = savedStateFor()
        val first = viewModel(savedState = savedState)
        first.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        first.type("0.012")

        // A new process: only the SavedStateHandle survives, and the username is not read yet.
        hasUsername.value = null
        val planner = FakePlanner()
        val restored = viewModel(planner, savedState = savedState)
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, restored.state.source)
        assertEquals("0.012", restored.state.amountText)
        assertFalse(restored.state.canContinue)

        hasUsername.value = true
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED to ShieldedSpendAmount.Exact(1_200_000_000L), planner.calls.last())
        assertTrue(restored.state.canContinue)
    }

    @Test
    fun aRestoredMax_isPlannedAgain() = runTest {
        val savedState = savedStateFor()
        viewModel(savedState = savedState).onMaxClick()
        val planner = FakePlanner()
        planner.maxRecipientCredits = 3_000_000_000L
        val restored = viewModel(planner, savedState = savedState)
        assertTrue(restored.state.isMax)
        assertEquals(Dash(3_000_000), restored.state.amount)
        assertEquals("0.03", restored.state.amountText)
    }

    @Test
    fun aRestoredFiatDraft_keepsItsCurrency_andWaitsForTheRateBeforeContinuing() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val savedState = savedStateFor()
        val first = viewModel(savedState = savedState)
        first.type("0.01")
        first.onCurrencySelected(dashMode = false)
        assertEquals("0.30", first.state.amountText)

        // A new process whose rate query has not answered yet.
        usdRate = kotlinx.coroutines.flow.flow { kotlinx.coroutines.awaitCancellation() }
        val restored = viewModel(savedState = savedState)
        assertFalse(restored.state.dashMode)
        assertEquals("USD", restored.state.fiatCode) // the number is shown as dollars, never as DASH
        assertEquals("0.30", restored.state.amountText)
        assertEquals(Dash(1_000_000), restored.state.amount) // the pinned amount is what is paid
        assertFalse(restored.state.canContinue)
    }

    @Test
    fun aRestoredFiatDraftWithoutARate_canStillSwitchBackToDash_andContinue() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val savedState = savedStateFor()
        val first = viewModel(savedState = savedState)
        first.type("0.01")
        first.onCurrencySelected(dashMode = false)

        // A new process whose rate query has not answered yet.
        usdRate = kotlinx.coroutines.flow.flow { kotlinx.coroutines.awaitCancellation() }
        val restored = viewModel(savedState = savedState)
        assertFalse(restored.state.canContinue)
        assertTrue("DASH stays selectable without a rate", restored.state.currencyPickerEnabled)

        restored.onCurrencySelected(dashMode = true)
        assertTrue(restored.state.dashMode)
        assertEquals("0.01", restored.state.amountText)
        assertEquals(Dash(1_000_000), restored.state.amount)
        assertTrue(restored.state.canContinue)
        // In DASH without a rate there is nothing to switch to.
        assertFalse(restored.state.currencyPickerEnabled)
    }

    @Test
    fun aRestoredFiatDraft_paysOnlyOnceTheRateIsBack() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val savedState = savedStateFor()
        val first = viewModel(savedState = savedState)
        first.onCurrencySelected(dashMode = false)
        first.type("0.3") // typed in fiat

        val pending = MutableStateFlow<ExchangeRate?>(null)
        usdRate = pending.filterNotNull()
        val restored = viewModel(savedState = savedState)
        assertEquals("USD", restored.state.fiatCode)
        assertEquals(Dash.ZERO, restored.state.amount)
        assertFalse(restored.state.canContinue)

        pending.value = ExchangeRate("USD", "30")
        assertEquals(Dash(1_000_000), restored.state.amount)
        assertTrue(restored.state.canContinue)
    }

    @Test
    fun aFiatDraftWithoutItsCurrency_comesBackInDash() {
        val saved = SavedStateHandle(
            mapOf(
                UsernamePayAmountViewModel.KEY_AMOUNT to "30.00",
                UsernamePayAmountViewModel.KEY_DASH_MODE to false,
                UsernamePayAmountViewModel.KEY_PINNED_DUFFS to 100_000_000L
            )
        )
        val restored = UsernamePayAmountViewModel.restoredState(UsernamePayAmountUIState(), saved)
        assertTrue(restored.dashMode)
        assertEquals("1", restored.amountText)
        assertEquals(Dash(100_000_000), restored.amount)

        saved[UsernamePayAmountViewModel.KEY_PINNED_DUFFS] = null
        val typed = UsernamePayAmountViewModel.restoredState(UsernamePayAmountUIState(), saved)
        assertTrue(typed.dashMode)
        assertEquals(Dash.ZERO, typed.amount)
    }

    // ── To ──────────────────────────────────────────────────────────────────

    @Test
    fun theTo_label_comesFromTheRecipient() = runTest {
        assertEquals(RecipientLabel("bob", "Bob Lee"), viewModel().state.recipientLabel)
        assertEquals(RecipientLabel("bob", null), viewModel(displayName = null).state.recipientLabel)
        assertEquals(RecipientLabel("bob", null), viewModel(displayName = "Bob").state.recipientLabel)
    }
}
