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
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.FIXTURE_WALLET_ID_HEX
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlanner
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import de.schildbach.wallet.security.onBiometricErrorChoice
import de.schildbach.wallet.ui.payments.send.ExternalSendInFlightMarker
import de.schildbach.wallet.ui.shielded.toDisplayString
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.coroutines.resume
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind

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

        override suspend fun reviewRecipient(
            source: ShieldedPaySource,
            username: String,
            contactIdBase58: String?
        ): ContactTipReview? {
            reviews += username to contactIdBase58
            reviewSources += source
            reviewGate?.await()
            return review()
        }
    }

    // ── Confirm fakes (MO-1247) ─────────────────────────────────────────────

    /** The recipient's identity id (base58 of 32 bytes of 1, the fake review's recipient). */
    private val recipientId: String = org.bitcoinj.core.Base58.encode(ByteArray(32) { 1 })

    private fun tipReview(
        identity: ByteArray = ByteArray(32) { 1 },
        change: ShieldedTipRecipientChange = ShieldedTipRecipientChange.New,
        unresolved: Boolean = false,
        walletIdHex: String = FIXTURE_WALLET_ID_HEX,
        // The source the review was asked from, unless a test answers for another one.
        source: ShieldedPaySource = reviewSources.lastOrNull() ?: ShieldedPaySource.SHIELDED
    ) = ContactTipReview(
        walletIdHex,
        ShieldedTipReview(ShieldedTipRecipient(identity, ByteArray(43) { 2 }), change, unresolved),
        source
    )

    /** Every review asked for: username, contact id. */
    private val reviews = mutableListOf<Pair<String, String?>>()

    /** The source of every review asked for. */
    private val reviewSources = mutableListOf<ShieldedPaySource>()
    private var reviewGate: CompletableDeferred<Unit>? = null

    /** The review's answer; throws to refuse. */
    private var review: () -> ContactTipReview? = { tipReview() }

    /** Every request the executor handed to the send. */
    private val sends = mutableListOf<ShieldedTipSendRequest>()
    private var sendGate: CompletableDeferred<Unit>? = null
    private var sendResult: ShieldedTipSendResult = ShieldedTipSendResult.Sent

    /** The durable in-flight marker, as a previous process may have left it. */
    private val marker = FakeInFlightMarker()

    private val executor by lazy {
        UsernamePayExecutor(
            send = { request ->
                sends += request
                sendGate?.await()
                sendResult
            },
            marker = marker,
            applicationScope = CoroutineScope(Dispatchers.Main)
        )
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

        /** When set, what an exact amount's plan answers instead of a plan. */
        var exactAnswer: ShieldedSpendPlan? = null

        override suspend fun plan(
            source: ShieldedPaySource,
            amount: ShieldedSpendAmount,
            kind: ShieldedSpendKind
        ): ShieldedSpendPlan {
            assertEquals(ShieldedSpendKind.Transfer, kind)
            calls += source to amount
            gate?.await()
            if (amount == ShieldedSpendAmount.SweepAll) maxAnswer?.let { return it }
            if (amount is ShieldedSpendAmount.Exact) exactAnswer?.let { return it }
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
        return UsernamePayAmountViewModel(reads, planner, walletUIConfig, rates, savedState, executor)
    }

    private fun savedStateFor(displayName: String? = "Bob Lee") = SavedStateHandle(
        mapOf(
            ShieldedPayRecipient.ARG_USERNAME to "bob",
            ShieldedPayRecipient.ARG_IDENTITY_ID to recipientId,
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
    fun aMaxNotAboveTheFee_saysTheBalanceIsTooSmall_typingTheSameAmountSaysTheAmountIs() = runTest {
        val planner = FakePlanner()
        planner.maxRecipientCredits = feeCredits
        val vm = viewModel(planner)
        vm.onMaxClick()
        assertEquals(Dash(1_000), vm.state.amount)
        assertEquals(UsernamePayProblem.BalanceTooSmall(Dash(1_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)

        repeat(vm.state.amountText.length) { vm.onKeyInput("back") }
        vm.type("0.00001")
        assertFalse(vm.state.isMax)
        assertEquals(UsernamePayProblem.NotAboveFee(Dash(1_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)
    }

    @Test
    fun aMaxOfLessThanADuff_saysTheBalanceIsTooSmall() = runTest {
        val planner = FakePlanner()
        planner.maxRecipientCredits = 999
        val vm = viewModel(planner)
        assertNull(vm.state.problem) // nothing chosen yet
        vm.onMaxClick()
        assertEquals(Dash.ZERO, vm.state.amount)
        assertEquals(UsernamePayProblem.BalanceTooSmall(Dash(1_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)
    }

    @Test
    fun anAmountOfTooManyNotes_namesTheMax_onceItIsPlanned() = runTest {
        val planner = FakePlanner()
        planner.exactAnswer = ShieldedSpendPlan.TooManyNotes
        planner.maxAnswer = ShieldedSpendPlan.Failed
        val vm = viewModel(planner)
        vm.type("0.08")
        // No Max to name: as any plan that failed.
        assertEquals(UsernamePayProblem.FeeFailed, vm.state.problem)
        assertFalse(vm.state.canContinue)

        planner.maxAnswer = null
        planner.maxRecipientCredits = 6_000_000_000L
        shielded.value = Dash(10_000_001) // a new balance plans both again
        assertEquals(UsernamePayProblem.TooManyNotes(Dash(6_000_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)

        // The Max it names is the one the Max button sends.
        vm.onMaxClick()
        assertEquals(Dash(6_000_000), vm.state.amount)
        assertTrue(vm.state.canContinue)
    }

    @Test
    fun anAmountOfTooManyNotes_withAMaxBelowTheFee_saysTheBalanceIsTooSmall() = runTest {
        val planner = FakePlanner()
        planner.exactAnswer = ShieldedSpendPlan.TooManyNotes
        planner.maxRecipientCredits = feeCredits
        val vm = viewModel(planner)
        vm.type("0.08")
        assertEquals(UsernamePayProblem.BalanceTooSmall(Dash(1_000)), vm.state.problem)
        assertFalse(vm.state.canContinue)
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
                override suspend fun plan(
                    source: ShieldedPaySource,
                    amount: ShieldedSpendAmount,
                    kind: ShieldedSpendKind
                ): ShieldedSpendPlan =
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
                override suspend fun plan(
                    source: ShieldedPaySource,
                    amount: ShieldedSpendAmount,
                    kind: ShieldedSpendKind
                ): ShieldedSpendPlan =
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
            override suspend fun plan(
                source: ShieldedPaySource,
                amount: ShieldedSpendAmount,
                kind: ShieldedSpendKind
            ): ShieldedSpendPlan =
                if (ready) planned.plan(source, amount, kind) else ShieldedSpendPlan.Unavailable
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

    // ── Confirm (MO-1247) ───────────────────────────────────────────────────

    /** A view model with 0.01 DASH typed, whose confirm sheet is open. */
    private fun confirming(type: String = "0.01"): UsernamePayAmountViewModel {
        val vm = viewModel()
        vm.type(type)
        assertTrue(vm.state.canContinue)
        vm.onContinue()
        return vm
    }

    @Test
    fun continue_opensTheConfirmOnThePlan_withTheExactAmountFeeAndTotal_inFull() = runTest {
        val vm = viewModel()
        vm.type("0.01234567")
        assertTrue(vm.state.canContinue)
        vm.onContinue()

        val confirm = checkNotNull(vm.state.confirm)
        assertSame("exactly the plan approved here", vm.state.currentPlan, confirm.plan)
        assertEquals(Dash(1_234_567), confirm.amount)
        assertEquals("0.01234567", confirm.amount.toDisplayString())
        assertEquals(Dash(1_000), confirm.fee) // 1 000 000 credits
        assertEquals(Dash(1_235_567), confirm.total)
        assertEquals(listOf("bob" to null), reviews)
        assertTrue(confirm.review is UsernamePayReview.Ready)
        assertTrue(confirm.canConfirm)
        assertFalse("no second sheet while one is open", vm.state.canContinue)
    }

    @Test
    fun theConfirm_usesTheAmountScreensRate() = runTest {
        rate.value = ExchangeRate("USD", "30")
        val vm = viewModel()
        vm.type("0.01")
        vm.onContinue()
        assertEquals(vm.state.rate, vm.state.confirm?.rate)
        assertEquals("USD", vm.state.confirm?.fiatCode)
    }

    @Test
    fun confirmIsDisabled_whileTheReviewRuns_andWhenItCannotBeMade() = runTest {
        reviewGate = CompletableDeferred()
        val vm = confirming()
        assertEquals(UsernamePayReview.Checking, vm.state.confirm?.review)
        assertNull(vm.confirmedRequest())
        reviewGate?.complete(Unit)
        assertTrue(vm.state.confirm?.canConfirm == true)

        vm.onDismissConfirm()
        review = { null } // the runtime is not ready
        vm.onContinue()
        assertEquals(UsernamePayReview.Blocked(UsernamePayBlockedReason.NOT_READY), vm.state.confirm?.review)
        assertNull(vm.confirmedRequest())

        vm.onDismissConfirm()
        review = { throw java.util.concurrent.TimeoutException() }
        vm.onContinue()
        assertEquals(UsernamePayReview.Blocked(UsernamePayBlockedReason.CHECK_FAILED), vm.state.confirm?.review)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun eachReviewRefusal_blocksConfirm_withItsReason() = runTest {
        val cases = listOf(
            { throw DashSdkError.PlatformWallet.ShieldedTipNameNotFound("x") } to UsernamePayBlockedReason.NAME_NOT_FOUND,
            { throw DashSdkError.PlatformWallet.ShieldedTipNoShieldedAddress("x") } to
                UsernamePayBlockedReason.NO_SHIELDED_ADDRESS,
            { throw DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("x") } to UsernamePayBlockedReason.RECIPIENT_MOVED,
            { tipReview(identity = ByteArray(32) { 9 }) } to UsernamePayBlockedReason.RECIPIENT_MOVED,
            { tipReview(unresolved = true) } to UsernamePayBlockedReason.EARLIER_PAYMENT_PENDING,
            { tipReview(walletIdHex = "cd".repeat(32)) } to UsernamePayBlockedReason.WALLET_CHANGED,
            // A review made from another source than the payment's is not this payment's review.
            { tipReview(source = ShieldedPaySource.IDENTITY_SHIELDED) } to UsernamePayBlockedReason.CHECK_FAILED
        )
        val vm = viewModel()
        vm.type("0.01")
        for ((answer, reason) in cases) {
            review = answer
            vm.onContinue()
            assertEquals(UsernamePayReview.Blocked(reason), vm.state.confirm?.review)
            assertNull(vm.confirmedRequest())
            vm.onDismissConfirm()
        }
        assertTrue(sends.isEmpty())
    }

    @Test
    fun aChangedAddress_warnsOnTheConfirm_butCanBeConfirmed() = runTest {
        review = { tipReview(change = ShieldedTipRecipientChange.Changed(ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 5 }))) }
        val vm = confirming()
        val confirm = vm.state.confirm!!
        assertEquals(UsernamePayReviewWarning.RECIPIENT_CHANGED, (confirm.review as UsernamePayReview.Ready).warning)
        assertTrue(confirm.canConfirm)
        assertEquals(
            listOf(de.schildbach.wallet_test.R.string.username_pay_confirm_private_sender),
            usernamePayConfirmNotes(confirm).map { it.text }
        )
        val warning = usernamePayConfirmWarning(confirm)
        assertEquals(de.schildbach.wallet_test.R.string.username_pay_confirm_recipient_changed, warning?.text)
        assertEquals(listOf("bob"), warning?.args)
    }

    @Test
    fun aMaybePaidTip_warnsOnTheConfirm_withItsOwnText_andConfirmIsTheAcknowledgement() = runTest {
        val earlier = ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 2 })
        review = { tipReview(change = ShieldedTipRecipientChange.MaybePaid(earlier)) }
        val vm = confirming()
        val confirm = vm.state.confirm!!
        assertEquals(UsernamePayReviewWarning.MAYBE_PAID, (confirm.review as UsernamePayReview.Ready).warning)
        assertTrue(confirm.canConfirm)
        assertEquals(
            listOf(de.schildbach.wallet_test.R.string.username_pay_confirm_private_sender),
            usernamePayConfirmNotes(confirm).map { it.text }
        )
        assertEquals(de.schildbach.wallet_test.R.string.username_pay_confirm_maybe_paid, usernamePayConfirmWarning(confirm)?.text)
        // Nothing is sent until the user confirms with the warning on show.
        assertTrue(sends.isEmpty())
    }

    @Test
    fun everyChangeKind_hasItsWarning() {
        val other = ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 5 })
        assertNull(usernamePayReviewWarningOf(ShieldedTipRecipientChange.New))
        assertNull(usernamePayReviewWarningOf(ShieldedTipRecipientChange.Unchanged))
        assertEquals(
            UsernamePayReviewWarning.RECIPIENT_CHANGED,
            usernamePayReviewWarningOf(ShieldedTipRecipientChange.Changed(other))
        )
        assertEquals(
            UsernamePayReviewWarning.MAYBE_PAID,
            usernamePayReviewWarningOf(ShieldedTipRecipientChange.MaybePaid(other))
        )
    }

    @Test
    fun theConfirm_reviewsFromTheChosenSource() = runTest {
        val vm = viewModel()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        vm.type("0.01")
        vm.onContinue()
        assertEquals(listOf(ShieldedPaySource.IDENTITY_SHIELDED), reviewSources)
        assertTrue(vm.state.confirm?.review is UsernamePayReview.Ready)
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, vm.confirmedRequest()?.review?.source)
    }

    @Test
    fun theConfirm_alwaysSaysTheRecipientWontSeeTheSender() = runTest {
        val vm = confirming()
        val note = usernamePayConfirmNotes(vm.state.confirm!!).single()
        assertEquals(de.schildbach.wallet_test.R.string.username_pay_confirm_private_sender, note.text)
        assertEquals(listOf("bob"), note.args)
    }

    @Test
    fun confirm_sendsExactlyTheConfirmedPlanRecipientAndSource() = runTest {
        val vm = viewModel()
        vm.onSourceSelected(ShieldedPaySource.IDENTITY_SHIELDED)
        vm.type("0.01")
        vm.onContinue()
        val confirm = vm.state.confirm!!

        val request = vm.confirmedRequest()!!
        assertTrue(vm.submit(request))
        vm.onAuthorizationEnded(request)

        val sent = sends.single()
        assertSame(request, sent)
        assertSame(confirm.plan, sent.plan)
        assertSame((confirm.review as UsernamePayReview.Ready).review, sent.review)
        assertEquals(ShieldedPaySource.IDENTITY_SHIELDED, sent.source)
        assertEquals("bob", sent.username)
        assertNull(sent.contactIdentityIdBase58)
        assertNull("the sheet closes once the send is accepted", vm.state.confirm)
        assertTrue(vm.state.status is UsernamePayStatus.Done)
    }

    /**
     * The biometric error dialog's answer as [de.schildbach.wallet.security.SecurityFunctions]
     * completes the authentication: through [onBiometricErrorChoice], resumed as its suspend
     * `authenticate` is.
     */
    private suspend fun biometricErrorDismissed(usePin: Boolean?, pin: String? = null): String? =
        suspendCancellableCoroutine { continuation ->
            onBiometricErrorChoice(usePin, askPin = { onPin -> onPin(pin) }) { continuation.resume(it) }
        }

    @Test
    fun cancellingTheAuthentication_sendsNothing_andConfirmCanBeTappedAgain() = runTest {
        for (dismissal in listOf(false, null)) {
            val vm = confirming()
            val request = vm.confirmedRequest()!!
            assertFalse(vm.state.confirm!!.canConfirm)

            // The biometric error dialog dismissed (Dismiss, or Back/outside): authenticate
            // completes with null, and the sheet is released.
            assertFalse(vm.authorizeAndSubmit(request) { biometricErrorDismissed(dismissal) })

            assertTrue(sends.isEmpty())
            assertEquals(UsernamePayStatus.Idle, vm.state.status)
            assertTrue(vm.state.confirm!!.canConfirm)
        }
    }

    @Test
    fun switchingToThePin_afterABiometricError_sends() = runTest {
        val vm = confirming()
        val request = vm.confirmedRequest()!!
        assertTrue(vm.authorizeAndSubmit(request) { biometricErrorDismissed(true, pin = "1234") })
        assertSame(request, sends.single())
    }

    @Test
    fun anAuthorizationCancelledWithTheScreen_releasesTheSheet() = runTest {
        val vm = confirming()
        val request = vm.confirmedRequest()!!
        val job = launch { vm.authorizeAndSubmit(request) { CompletableDeferred<String?>().await() } }
        advanceUntilIdle()
        assertFalse(vm.state.confirm!!.canConfirm)
        job.cancel()
        advanceUntilIdle()
        assertTrue(vm.state.confirm!!.canConfirm)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun anOutcomeTheUserNeverSaw_beforeARestart_isShown_andBlocksPayingAgain() = runTest {
        marker.set = true // a previous process submitted a payment and died before its outcome was acknowledged
        val vm = viewModel()
        vm.type("0.01")

        val status = vm.state.status as UsernamePayStatus.Done
        assertTrue(status.afterRestart)
        assertEquals(ShieldedTipSendResult.MayHaveGoneThrough, status.result)
        assertEquals(
            de.schildbach.wallet_test.R.string.external_send_ambiguous_after_restart_message,
            usernamePayResultContentOf(status.result, status.afterRestart).message
        )
        assertFalse(vm.state.canContinue)
        vm.onContinue()
        assertNull(vm.state.confirm)

        vm.onResultAcknowledged()
        assertFalse("acknowledged: the marker is cleared", marker.set)
        assertEquals(UsernamePayExecution.Idle, executor.state.value)
        assertTrue(vm.state.finished)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun theMarker_isKeptThroughASentOutcome_untilItIsAcknowledged() = runTest {
        val vm = confirming()
        assertTrue(vm.submit(vm.confirmedRequest()!!))
        assertTrue("a process death now must warn on the next start", marker.set)
        vm.onResultAcknowledged()
        assertFalse(marker.set)
    }

    @Test
    fun aDoubleTap_sendsOnce() = runTest {
        sendGate = CompletableDeferred()
        val vm = confirming()
        val first = vm.confirmedRequest()
        assertNotNull(first)
        assertNull("the second tap gets nothing", vm.confirmedRequest())
        assertTrue(vm.submit(first!!))
        assertFalse("the same request twice", vm.submit(first))
        assertTrue(vm.state.status is UsernamePayStatus.Sending)
        sendGate?.complete(Unit)
        assertEquals(1, sends.size)
    }

    @Test
    fun aSecondPayment_whileOneIsSending_isRefused() = runTest {
        sendGate = CompletableDeferred()
        val vm = confirming()
        assertTrue(vm.submit(vm.confirmedRequest()!!))

        // Another amount screen (or this one) cannot open or send a second payment meanwhile.
        val other = viewModel()
        other.type("0.02")
        assertTrue(other.state.status is UsernamePayStatus.Sending)
        assertFalse(other.state.canContinue)
        other.onContinue()
        assertNull(other.state.confirm)
        sendGate?.complete(Unit)
        assertEquals(1, sends.size)
    }

    @Test
    fun aPendingRefusal_isNotSent_andNotRetried() = runTest {
        sendResult = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PENDING)
        val vm = confirming()
        assertTrue(vm.submit(vm.confirmedRequest()!!))
        val done = vm.state.status as UsernamePayStatus.Done
        assertEquals(sendResult, done.result)
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_earlier_payment_pending,
            usernamePayResultContentOf(done.result).message
        )
        vm.onResultAcknowledged()
        assertEquals(UsernamePayStatus.Idle, vm.state.status)
        assertFalse("back to the amount, not the end", vm.state.finished)
        assertEquals(1, sends.size)
    }

    @Test
    fun eachNotSentReason_hasItsOwnMessage() {
        val messages = ShieldedTipNotSentReason.entries.associateWith { notSentMessageOf(it) }
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_name_not_found,
            messages[ShieldedTipNotSentReason.NAME_NOT_FOUND]
        )
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_no_shielded_address,
            messages[ShieldedTipNotSentReason.NO_SHIELDED_ADDRESS]
        )
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_recipient_changed,
            messages[ShieldedTipNotSentReason.RECIPIENT_CHANGED]
        )
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_recipient_moved,
            messages[ShieldedTipNotSentReason.RECIPIENT_MOVED]
        )
        assertEquals(
            de.schildbach.wallet_test.R.string.username_pay_plan_changed,
            messages[ShieldedTipNotSentReason.PLAN_CHANGED]
        )
        // Every Not sent offers to edit, never to retry.
        ShieldedTipNotSentReason.entries.forEach {
            assertEquals(
                de.schildbach.wallet_test.R.string.external_send_edit,
                usernamePayResultContentOf(ShieldedTipSendResult.NotSent(it)).button
            )
        }
    }

    @Test
    fun aChangedPlan_returnsToTheAmount_andPlansItAgain_withoutResending() = runTest {
        sendResult = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PLAN_CHANGED)
        val planner = FakePlanner()
        val vm = viewModel(planner)
        vm.type("0.01")
        vm.onContinue()
        val confirmedPlan = vm.state.confirm!!.plan
        assertTrue(vm.submit(vm.confirmedRequest()!!))
        val plansBefore = planner.calls.count { it.second is ShieldedSpendAmount.Exact }

        vm.onResultAcknowledged()

        assertEquals(UsernamePayStatus.Idle, vm.state.status)
        assertNull(vm.state.confirm)
        assertFalse(vm.state.finished)
        assertEquals("planned again", plansBefore + 1, planner.calls.count { it.second is ShieldedSpendAmount.Exact })
        assertTrue(vm.state.currentPlan is ShieldedSpendPlan.Planned)
        assertTrue("a new plan, not the confirmed one", vm.state.currentPlan !== confirmedPlan)
        assertEquals("nothing resent", 1, sends.size)
        // The user reviews the new figures on a new confirm.
        vm.onContinue()
        assertSame(vm.state.currentPlan, vm.state.confirm?.plan)
    }

    @Test
    fun plansMadeAgain_neverChangeTheOpenConfirm() = runTest {
        val planned = FakePlanner()
        var ready = true
        val planner = object : ShieldedSpendPlanner {
            override suspend fun plan(
                source: ShieldedPaySource,
                amount: ShieldedSpendAmount,
                kind: ShieldedSpendKind
            ): ShieldedSpendPlan =
                if (ready) planned.plan(source, amount, kind) else ShieldedSpendPlan.Unavailable
        }
        val vm = viewModel(planner)
        vm.type("0.01")
        vm.onContinue()
        val confirm = vm.state.confirm!!

        // The balance moves while the sheet is open: planned again, at first with nothing to plan from.
        ready = false
        shielded.value = Dash(9_000_000)
        assertEquals(ShieldedSpendPlan.Unavailable, vm.state.currentPlan)
        assertSame(confirm, vm.state.confirm)
        ready = true
        advanceTimeBy(readRetryDelayMs(0) + 1)
        assertTrue(vm.state.currentPlan is ShieldedSpendPlan.Planned)
        assertTrue("another plan than the confirmed one", vm.state.currentPlan !== confirm.plan)
        assertSame(confirm, vm.state.confirm)

        assertTrue(vm.submit(vm.confirmedRequest()!!))
        assertSame("what was shown is what is sent", confirm.plan, sends.single().plan)
    }

    @Test
    fun anUnconfirmedOutcome_isTerminal_andNeverRetried() = runTest {
        sendResult = ShieldedTipSendResult.MayHaveGoneThrough
        val vm = confirming()
        assertTrue(vm.submit(vm.confirmedRequest()!!))
        val content = usernamePayResultContentOf((vm.state.status as UsernamePayStatus.Done).result)
        assertEquals(de.schildbach.wallet_test.R.string.external_send_ambiguous_title, content.title)
        assertEquals(de.schildbach.wallet_test.R.string.external_send_close, content.button)

        vm.onResultAcknowledged()
        assertTrue(vm.state.finished)
        assertFalse(vm.state.canContinue)
        vm.onContinue()
        assertNull(vm.state.confirm)
        assertEquals(1, sends.size)
    }

    @Test
    fun aSentPayment_endsTheFlow() = runTest {
        val vm = confirming()
        assertTrue(vm.submit(vm.confirmedRequest()!!))
        assertEquals(ShieldedTipSendResult.Sent, (vm.state.status as UsernamePayStatus.Done).result)
        vm.onResultAcknowledged()
        assertTrue(vm.state.finished)
        assertEquals(UsernamePayExecution.Idle, executor.state.value)
    }

    // ── A payment to another recipient than this screen's ────────────────────

    /** The amount screen of "alice", another identity than "bob"'s, with 0.02 DASH typed. */
    private fun aliceScreen(): UsernamePayAmountViewModel {
        val vm = viewModel(
            savedState = SavedStateHandle(
                mapOf(
                    ShieldedPayRecipient.ARG_USERNAME to "alice",
                    ShieldedPayRecipient.ARG_IDENTITY_ID to org.bitcoinj.core.Base58.encode(ByteArray(32) { 3 })
                )
            )
        )
        vm.type("0.02")
        return vm
    }

    private fun contentOn(vm: UsernamePayAmountViewModel): de.schildbach.wallet.ui.payments.send.ResultContent {
        val done = vm.state.status as UsernamePayStatus.Done
        return usernamePayResultContentOf(done.result, done.afterRestart, vm.state.otherRecipientUsername)
    }

    @Test
    fun anotherRecipientsPayment_isNamedOnThisScreen_andClosingItKeepsThisDraft() = runTest {
        val outcomes = listOf(
            ShieldedTipSendResult.Sent,
            ShieldedTipSendResult.MayHaveGoneThrough,
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
        )
        for (outcome in outcomes) {
            sends.clear()
            sendResult = outcome
            val gate = CompletableDeferred<Unit>().also { sendGate = it }
            val bob = confirming()
            assertTrue(bob.submit(bob.confirmedRequest()!!))
            val alice = aliceScreen()
            // Still one payment at a time, and it says whose it is.
            assertTrue(alice.state.status is UsernamePayStatus.Sending)
            assertEquals("bob", alice.state.otherRecipientUsername)
            assertFalse(alice.state.canContinue)

            gate.complete(Unit)
            val content = contentOn(alice)
            assertEquals("bob", content.recipient)
            assertEquals(usernamePayResultContentOf(outcome).title, content.title)
            assertEquals(de.schildbach.wallet_test.R.string.external_send_close, content.button)

            alice.onResultAcknowledged()
            assertEquals(UsernamePayExecution.Idle, executor.state.value)
            assertFalse("$outcome: bob's payment never ends alice's flow", alice.state.finished)
            assertEquals("0.02", alice.state.amountText)
            assertTrue(alice.state.canContinue)
            assertNull(alice.state.otherRecipientUsername)
            assertEquals(1, sends.size)
        }
    }

    @Test
    fun anotherRecipientsSuccess_namesThatRecipient_opensOnce_andKeepsThisDraft() = runTest {
        val bob = confirming()
        val alice = aliceScreen()
        assertTrue(bob.submit(bob.confirmedRequest()!!))

        val success = alice.state.openSuccess!!
        assertEquals("bob", success.username)
        assertEquals("Bob Lee", success.displayName)
        assertEquals(recipientId, success.recipientIdentityId)
        assertEquals(1_000_000L, success.amountDuffs)
        assertTrue(alice.takeSuccess(success))

        // As the fragment does right after opening the result screen.
        alice.onResultAcknowledged()
        assertNull(alice.state.openSuccess)
        assertNull(alice.openSuccess.value)
        assertFalse("opened once", alice.takeSuccess(success))
        assertFalse(alice.state.finished)
        assertEquals("0.02", alice.state.amountText)
        assertTrue(alice.state.canContinue)

        // Bob's own screen below never opens it again: his flow is over.
        assertNull(bob.state.openSuccess)
        assertTrue(bob.state.finished)
    }

    @Test
    fun aPaymentAcknowledgedOnAnotherRecipientsScreen_stillEndsItsOwnFlow() = runTest {
        // Bob's screen stays below alice's on the back stack: its paid draft is not offered again.
        val bob = confirming()
        val alice = aliceScreen()
        assertTrue(bob.submit(bob.confirmedRequest()!!))
        alice.onResultAcknowledged()
        assertTrue(bob.state.finished)
        assertFalse(alice.state.finished)
    }

    @Test
    fun aNotSentPaymentAcknowledgedOnAnotherRecipientsScreen_canStillBeEditedOnItsOwn() = runTest {
        sendResult = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
        val bob = confirming()
        val alice = aliceScreen()
        assertTrue(bob.submit(bob.confirmedRequest()!!))
        alice.onResultAcknowledged()
        assertFalse(bob.state.finished)
        assertTrue(bob.state.canContinue)
    }

    @Test
    fun theSameRecipientOpenedAgain_showsItsOwnPayment_byIdentityNotByName() = runTest {
        sendGate = CompletableDeferred()
        val bob = confirming()
        assertTrue(bob.submit(bob.confirmedRequest()!!))
        val again = viewModel(displayName = "Robert")
        assertNull(again.state.otherRecipientUsername)
        sendGate?.complete(Unit)
        assertNull(contentOn(again).recipient)
        again.onResultAcknowledged()
        assertTrue(again.state.finished)
    }

    @Test
    fun aSubmitForAClosedSheet_sendsNothing() = runTest {
        val vm = confirming()
        val request = vm.confirmedRequest()!!
        vm.onAuthorizationEnded(request)
        vm.onDismissConfirm()
        assertFalse(vm.submit(request))
        assertTrue(sends.isEmpty())
    }
}

/** An in-memory [ExternalSendInFlightMarker]; [failReads] models an unreadable store. */
internal class FakeInFlightMarker : ExternalSendInFlightMarker {
    var set = false
    var failReads = false
    var failWrites = false
    val writes = mutableListOf<Boolean>()

    override suspend fun isSet(): Boolean {
        if (failReads) throw java.io.IOException("store")
        return set
    }

    override suspend fun set() {
        if (failWrites) throw java.io.IOException("store")
        set = true
        writes += true
    }

    override suspend fun clear() {
        set = false
        writes += false
    }
}
