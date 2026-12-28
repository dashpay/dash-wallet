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

package de.schildbach.wallet.ui.payments.internal

import androidx.lifecycle.SavedStateHandle
import de.schildbach.wallet.service.platform.sdk.CORE_MIN_IDENTITY_TOP_UP_DUFFS
import de.schildbach.wallet.service.platform.sdk.CoreTopUpRoute
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendServiceImpl
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.InternalTransferService
import de.schildbach.wallet.service.platform.sdk.InternalTransferSupport
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendBalance.CORE
import de.schildbach.wallet.service.platform.sdk.SendBalance.IDENTITY
import de.schildbach.wallet.service.platform.sdk.SendBalance.IDENTITY_SHIELDED
import de.schildbach.wallet.service.platform.sdk.SendBalance.PLATFORM
import de.schildbach.wallet.service.platform.sdk.SendBalance.SHIELDED
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlanner
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.service.platform.sdk.plannedMoveForTest
import de.schildbach.wallet.service.platform.sdk.shieldedSpendKindFor
import de.schildbach.wallet.service.platform.sdk.useSdkWithdrawalCoreFeeRate
import de.schildbach.wallet.service.platform.sdk.withdrawalCoreFeeCredits
import de.schildbach.wallet.service.platform.sdk.withdrawalCoreFeeDuffs
import de.schildbach.wallet.ui.payments.send.AmountEntryProblem
import de.schildbach.wallet.ui.payments.send.ConfirmNote
import de.schildbach.wallet.ui.payments.send.ExternalSendInFlightMarker
import de.schildbach.wallet.ui.payments.send.ExternalSendStatus
import de.schildbach.wallet.ui.payments.username.PlanKey
import de.schildbach.wallet.ui.payments.username.PlanReading
import de.schildbach.wallet.ui.shielded.toKeypadString
import de.schildbach.wallet_test.R
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.util.readRetryDelayMs
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InternalTransferViewModelTest {

    private companion object {
        const val WALLET_A = "wallet-a"

        /** The fake planner's pool fee: 1 000 duffs. */
        const val POOL_FEE_CREDITS = 1_000_000L
    }

    private val oneDash = Dash.COIN
    private val twoDash = Dash.COIN * 2L

    /** A fake service: every answer is a field the test sets; every transfer is recorded. */
    private class FakeService : InternalTransferService {
        val balances = SendBalance.entries.associateWith { MutableStateFlow<Dash?>(null) }
        val hasIdentity = MutableStateFlow<Boolean?>(true)
        val shielded = MutableStateFlow<Boolean?>(true)
        var fee: FeeEstimate? = null
        val max = mutableMapOf<Pair<SendBalance, SendBalance>, Dash?>()
        var gate: CompletableDeferred<ExternalSendResult>? = null
        var result: ExternalSendResult = ExternalSendResult.Sent(null)
        val transfers = mutableListOf<InternalTransferRequest>()
        var walletId: String? = WALLET_A
        /** When set, every balance observation reads this instead (e.g. a flow that has not emitted yet). */
        var balanceOverride: Flow<Dash?>? = null

        override fun observeBalance(balance: SendBalance): Flow<Dash?> = balanceOverride ?: balances.getValue(balance)
        override fun observeHasIdentity(): Flow<Boolean?> = hasIdentity
        override fun observeShieldedEnabled(): Flow<Boolean?> = shielded
        override fun currentWalletIdOrNull(): String? = walletId
        var feeReads = 0
        override suspend fun estimateFee(from: SendBalance, to: SendBalance): FeeEstimate? {
            feeReads++
            return fee
        }
        override suspend fun maxSendable(from: SendBalance, to: SendBalance): Dash? = max[from to to]

        var topUpRoute: CoreTopUpRoute = CoreTopUpRoute.NEW_LOCK

        /** When set, the next [coreTopUpRoute] reads answer from it (a slow lock lookup). */
        var topUpRouteGate: CompletableDeferred<CoreTopUpRoute>? = null
        var topUpRouteReads = 0
        override suspend fun coreTopUpRoute(): CoreTopUpRoute {
            topUpRouteReads++
            return topUpRouteGate?.await() ?: topUpRoute
        }
        override suspend fun transfer(
            from: SendBalance,
            to: SendBalance,
            amount: Dash,
            isMax: Boolean,
            expectedWalletIdHex: String?,
            plan: ShieldedSpendPlan.Planned?
        ): ExternalSendResult {
            transfers += InternalTransferRequest(from, to, amount, isMax, expectedWalletIdHex, plan)
            return gate?.await() ?: result
        }
    }

    /** One plan the form asked for. */
    private data class Asked(
        val source: ShieldedPaySource,
        val amount: ShieldedSpendAmount,
        val kind: ShieldedSpendKind
    )

    /**
     * A fake planner over the balances of [service]: every plan costs [feeCredits] (and the Core
     * fee to Core), and Max is the whole balance less that, or [maxCredits] when notes limit it.
     */
    private class FakePlanner(private val service: FakeService) : ShieldedSpendPlanner {
        var feeCredits = POOL_FEE_CREDITS
        var maxCredits: Long? = null
        var walletId = WALLET_A
        val asked = mutableListOf<Asked>()
        val plans = mutableListOf<ShieldedSpendPlan.Planned>()

        /** When it returns non-null, that is the answer (or it suspends: a plan being made). */
        var answer: suspend (Asked) -> ShieldedSpendPlan? = { null }

        override suspend fun plan(
            source: ShieldedPaySource,
            amount: ShieldedSpendAmount,
            kind: ShieldedSpendKind
        ): ShieldedSpendPlan {
            val ask = Asked(source, amount, kind).also { asked += it }
            answer(ask)?.let { return it }
            val from = if (source == ShieldedPaySource.SHIELDED) SHIELDED else IDENTITY_SHIELDED
            val balance = service.balances.getValue(from).value ?: return ShieldedSpendPlan.Unavailable
            val coreFee = if (kind == ShieldedSpendKind.Withdrawal) withdrawalCoreFeeCredits() else 0L
            val max = maxCredits ?: (dashToCredits(balance) - feeCredits - coreFee)
            val recipient = when (amount) {
                is ShieldedSpendAmount.Exact -> amount.credits
                ShieldedSpendAmount.SweepAll -> max
            }
            if (recipient > max || max <= 0) return ShieldedSpendPlan.InsufficientFunds
            val to = when (kind) {
                ShieldedSpendKind.Transfer -> SHIELDED
                ShieldedSpendKind.Unshield -> PLATFORM
                ShieldedSpendKind.Withdrawal -> CORE
                ShieldedSpendKind.IdentityTopUp -> IDENTITY
            }
            return plannedMoveForTest(to, recipient, feeCredits, walletId).also { plans += it }
        }
    }

    private class FakeMarker : ExternalSendInFlightMarker {
        var value = false
        override suspend fun isSet(): Boolean = value
        override suspend fun set() {
            value = true
        }
        override suspend fun clear() {
            value = false
        }
    }

    private val service = FakeService()
    private val planner = FakePlanner(service)
    private val rate = MutableStateFlow<ExchangeRate?>(null)
    private val marker = FakeMarker()
    private lateinit var executor: InternalTransferExecutor
    /** The Settings "Advanced mode" switch; most tests cover Advanced mode. */
    private val advancedMode = MutableStateFlow(true)

    /** The selected currency; [MutableSharedFlow], so the same one can be emitted again. */
    private val currency = MutableSharedFlow<String>(replay = 1).apply { tryEmit("USD") }

    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        useSdkWithdrawalCoreFeeRate()
        executor = InternalTransferExecutor(service, marker, CoroutineScope(UnconfinedTestDispatcher()))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildViewModel(savedState: SavedStateHandle = SavedStateHandle()): InternalTransferViewModel {
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns currency
            every { observeAdvancedMode() } returns advancedMode
        }
        val rates = mockk<ExchangeRatesProvider> {
            every { observeExchangeRate(any()) } returns rate
        }
        // The page on show, as the fragment reports when it resumes.
        return InternalTransferViewModel(service, executor, planner, walletUIConfig, rates, savedState)
            .also { it.onPageVisible(true) }
    }

    private fun InternalTransferViewModel.type(amount: String) {
        amount.forEach { onKeyInput(it.toString()) }
    }

    private val InternalTransferViewModel.state get() = uiState.value

    /** The form on [from] → [to], both shielded balances holding 2 DASH. */
    private fun shieldedViewModel(from: SendBalance, to: SendBalance): InternalTransferViewModel {
        service.balances.getValue(SHIELDED).value = twoDash
        service.balances.getValue(IDENTITY_SHIELDED).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.FROM)
        viewModel.onBalancePicked(from)
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(to)
        assertEquals(from to to, viewModel.state.from to viewModel.state.to)
        return viewModel
    }

    /** What a transfer to [to] costs on top of the amount, by the fake planner's fee. */
    private fun costOf(to: SendBalance, poolFeeCredits: Long = POOL_FEE_CREDITS): Dash =
        Dash(poolFeeCredits / 1_000L + if (to == CORE) withdrawalCoreFeeDuffs() else 0L)

    private val shieldedSourcePairs = listOf(SHIELDED, IDENTITY_SHIELDED).flatMap { from ->
        (SendBalance.entries - from).map { to -> from to to }
    }

    // ── pair ─────────────────────────────────────────────────────────────────

    @Test
    fun `default pair follows the flag and identity until the user picks`() {
        val viewModel = buildViewModel()
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        service.shielded.value = false
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
        service.hasIdentity.value = false
        assertEquals(CORE to PLATFORM, viewModel.state.from to viewModel.state.to)

        service.shielded.value = true
        viewModel.onSwap()
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        service.hasIdentity.value = true
        // The user's pair stays.
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
    }

    // ── Basic mode (Advanced mode off): Core <-> Shielded only ──────────────

    @Test
    fun `Basic mode lists Core and the shielded balances only and opens on Core to Shielded`() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        // Identity Shielded is a shielded balance, so Basic mode offers it (MO-1269).
        assertEquals(listOf(CORE, SHIELDED, IDENTITY_SHIELDED), viewModel.state.balances)
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SUPPORTED, viewModel.state.support)

        // With the shielded flag off Basic mode has nothing else to offer: the pair stays, disabled.
        service.shielded.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SHIELDED_OFF, viewModel.state.support)
    }

    @Test
    fun `Basic mode cannot pick Platform or Identity`() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        for (picker in InternalTransferPicker.entries) {
            viewModel.onShowPicker(picker)
            for (balance in listOf(PLATFORM, IDENTITY)) {
                assertFalse(viewModel.state.pickable(picker, balance))
                viewModel.onBalancePicked(balance)
                assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
            }
            viewModel.onDismissPicker()
        }
    }

    @Test
    fun `a Platform pair is not transferable while the mode is unread or off`() {
        val state = InternalTransferUIState(from = CORE, to = PLATFORM, shieldedEnabled = true, hasIdentity = true)
        assertEquals(InternalTransferSupport.ADVANCED_ONLY, state.support)
        assertEquals(InternalTransferSupport.ADVANCED_ONLY, state.copy(advancedMode = false).support)
        assertEquals(InternalTransferSupport.SUPPORTED, state.copy(advancedMode = true).support)
        assertEquals(
            InternalTransferSupport.ADVANCED_ONLY,
            state.copy(from = IDENTITY, to = SHIELDED, advancedMode = false).support
        )
    }

    @Test
    fun `turning Advanced mode off closes an open Platform confirm sheet`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to PLATFORM] = oneDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        viewModel.onMaxClick()
        viewModel.onContinue()
        assertNotNull(viewModel.state.confirm)

        advancedMode.value = false
        assertNull(viewModel.state.confirm)
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
    }

    @Test
    fun `a mode switch during a transfer keeps its pair, and applies once the form is editable`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to PLATFORM] = oneDash
        val gate = CompletableDeferred<ExternalSendResult>()
        service.gate = gate
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        viewModel.onMaxClick()
        viewModel.onContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))

        advancedMode.value = false
        assertEquals(CORE to PLATFORM, viewModel.state.from to viewModel.state.to)

        gate.complete(ExternalSendResult.NotSent(NotSentReason.GENERIC))
        viewModel.onResultAcknowledged()
        assertTrue(viewModel.state.formEditable)
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
    }

    @Test
    fun `a confirm sheet the mode still offers stays open`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onMaxClick()
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)

        advancedMode.value = false
        assertEquals(confirm.request, viewModel.state.confirm?.request)
    }

    @Test
    fun `turning Advanced mode off drops the user's Platform pair for Core to Shielded`() {
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        assertEquals(CORE to PLATFORM, viewModel.state.from to viewModel.state.to)
        assertTrue(viewModel.state.pairChosenByUser)

        advancedMode.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertFalse(viewModel.state.pairChosenByUser)
    }

    @Test
    fun `swap exchanges From and To (AC3)`() {
        val viewModel = buildViewModel()
        viewModel.onSwap()
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        viewModel.onSwap()
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
    }

    @Test
    fun `picking the other side's balance swaps (AC4)`() {
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.FROM)
        viewModel.onBalancePicked(SHIELDED)
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        assertNull(viewModel.state.picker)

        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(SHIELDED)
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)

        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
    }

    @Test
    fun `a pick that leads to an unsupported pair is refused`() {
        service.shielded.value = false
        val viewModel = buildViewModel()
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
        // The shielded feature is off: Shielded is shown but cannot be picked.
        viewModel.onShowPicker(InternalTransferPicker.TO)
        assertFalse(viewModel.state.pickable(InternalTransferPicker.TO, SHIELDED))
        viewModel.onBalancePicked(SHIELDED)
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
    }

    @Test
    fun `Identity is pickable as From with To Shielded, with no Max and a metered fee`() {
        service.balances.getValue(IDENTITY).value = twoDash
        val viewModel = buildViewModel()
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        viewModel.onShowPicker(InternalTransferPicker.FROM)
        assertTrue(viewModel.state.pickable(InternalTransferPicker.FROM, IDENTITY))
        viewModel.onBalancePicked(IDENTITY)
        assertEquals(IDENTITY to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SUPPORTED, viewModel.state.support)
        // As in the External Send: no pre-send Max or fee for an identity source.
        assertNull(viewModel.state.maxSendable)
        viewModel.type("1")
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(InternalTransferRequest(IDENTITY, SHIELDED, oneDash, false, WALLET_A), confirm.request)
        assertFalse(confirm.feeLoading)
        assertNull(confirm.fee)
    }

    @Test
    fun `Core to Platform is pickable, offers Max and confirms with the fee on top`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to PLATFORM] = oneDash
        service.fee = FeeEstimate(Dash(1000), exact = false)
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        assertTrue(viewModel.state.pickable(InternalTransferPicker.TO, PLATFORM))
        viewModel.onBalancePicked(PLATFORM)
        assertEquals(CORE to PLATFORM, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SUPPORTED, viewModel.state.support)

        viewModel.onMaxClick()
        assertTrue(viewModel.state.isMax)
        assertEquals(oneDash, viewModel.state.amount)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(InternalTransferRequest(CORE, PLATFORM, oneDash, true, WALLET_A), confirm.request)
        // The own Platform address receives the amount; the lock fee is paid on top (not exact).
        assertEquals(oneDash + Dash(1000), confirm.total)
        assertFalse(requireNotNull(confirm.fee).exact)
    }

    @Test
    fun `Platform to Core is bounded by Max only, and a failed Max read is retried`() {
        service.balances.getValue(PLATFORM).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.FROM)
        viewModel.onBalancePicked(PLATFORM)
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(CORE)
        assertEquals(PLATFORM to CORE, viewModel.state.from to viewModel.state.to)
        viewModel.type("1")
        assertNull(viewModel.state.maxSendable)
        // The balance would overstate what the withdrawal takes: an unknown Max blocks Continue.
        assertNull(viewModel.state.limit)
        assertFalse(viewModel.state.canContinue)

        // The balance does not change; only the retry can recover.
        service.max[PLATFORM to CORE] = oneDash
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()

        assertEquals(oneDash, viewModel.state.maxSendable)
        assertTrue(viewModel.state.canContinue)
        viewModel.type("5")
        assertTrue(viewModel.state.insufficientBalance)
    }

    @Test
    fun `shielded flag off disables Shielded in the pickers`() {
        service.shielded.value = false
        val viewModel = buildViewModel()
        assertTrue(SHIELDED in viewModel.state.balances)
        assertFalse(viewModel.state.pickable(InternalTransferPicker.TO, SHIELDED))
        assertFalse(viewModel.state.pickable(InternalTransferPicker.FROM, SHIELDED))
        assertTrue(viewModel.state.pickable(InternalTransferPicker.FROM, PLATFORM))
    }

    @Test
    fun `identity is hidden without one, and while unknown`() {
        service.hasIdentity.value = null
        val viewModel = buildViewModel()
        assertFalse(IDENTITY in viewModel.state.balances)
        service.hasIdentity.value = false
        assertFalse(IDENTITY in viewModel.state.balances)
        service.hasIdentity.value = true
        assertTrue(IDENTITY in viewModel.state.balances)
    }

    @Test
    fun `a chosen Identity pair falls back to the default when the identity goes`() {
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        service.hasIdentity.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertFalse(viewModel.state.pairChosenByUser)
    }

    @Test
    fun `a restored Identity pair survives an identity that is not known yet`() {
        val savedState = SavedStateHandle(
            mapOf(
                InternalTransferViewModel.KEY_FROM to IDENTITY.name,
                InternalTransferViewModel.KEY_TO to CORE.name,
                InternalTransferViewModel.KEY_PAIR_CHOSEN to true
            )
        )
        service.hasIdentity.value = null
        service.shielded.value = true // the flag arrives first
        val viewModel = buildViewModel(savedState)
        assertEquals(IDENTITY to CORE, viewModel.state.from to viewModel.state.to)
        assertTrue(viewModel.state.pairChosenByUser)
        assertEquals(true, savedState.get<Boolean>(InternalTransferViewModel.KEY_PAIR_CHOSEN))
        assertEquals(IDENTITY.name, savedState.get<String>(InternalTransferViewModel.KEY_FROM))
        // Unknown blocks Continue but keeps the pair.
        service.balances.getValue(IDENTITY).value = twoDash
        viewModel.type("1")
        assertFalse(viewModel.state.canContinue)

        service.hasIdentity.value = true
        assertEquals(IDENTITY to CORE, viewModel.state.from to viewModel.state.to)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `a restored Identity pair falls back to the default once there is confirmedly no identity`() {
        val savedState = SavedStateHandle(
            mapOf(
                InternalTransferViewModel.KEY_FROM to IDENTITY.name,
                InternalTransferViewModel.KEY_TO to CORE.name,
                InternalTransferViewModel.KEY_PAIR_CHOSEN to true
            )
        )
        service.hasIdentity.value = null
        val viewModel = buildViewModel(savedState)
        service.hasIdentity.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertFalse(viewModel.state.pairChosenByUser)
        assertEquals(false, savedState.get<Boolean>(InternalTransferViewModel.KEY_PAIR_CHOSEN))
    }

    @Test
    fun `a chosen Shielded pair survives an unreadable flag, and falls back when the flag is off`() {
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core, chosen
        service.shielded.value = null
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SHIELDED_OFF, viewModel.state.support)
        service.shielded.value = false
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
        assertFalse(viewModel.state.pairChosenByUser)
    }

    // ── amount ───────────────────────────────────────────────────────────────

    @Test
    fun `Max is the service's max for the pair`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onMaxClick()
        assertEquals(oneDash, viewModel.state.amount)
        assertTrue(viewModel.state.isMax)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `an amount above Max is insufficient and disables Continue (AC7)`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.type("1.5")
        assertTrue(viewModel.state.insufficientBalance)
        assertFalse(viewModel.state.canContinue)
        viewModel.onKeyInput("back")
        assertFalse(viewModel.state.insufficientBalance)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `an unknown balance blocks Continue`() {
        val viewModel = buildViewModel()
        viewModel.type("1")
        assertNull(viewModel.state.balance)
        assertFalse(viewModel.state.canContinue)
    }

    @Test
    fun `an unsupported pair (a chosen Shielded pair with the flag unknown) blocks Continue`() {
        service.balances.getValue(SHIELDED).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core, chosen
        service.shielded.value = null
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SHIELDED_OFF, viewModel.state.support)
        viewModel.type("1")
        assertFalse(viewModel.state.canContinue)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)
    }

    @Test
    fun `changing the pair drops Max but keeps its exact amount`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onMaxClick()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        assertFalse(viewModel.state.isMax)
        assertEquals(oneDash, viewModel.state.amount)
    }

    // ── confirm and transfer ─────────────────────────────────────────────────

    @Test
    fun `Continue builds the confirm for the own To balance with the captured wallet`() {
        service.balances.getValue(CORE).value = twoDash
        service.fee = FeeEstimate(Dash(1000), exact = false)
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(InternalTransferRequest(CORE, SHIELDED, oneDash, false, WALLET_A), confirm.request)
        assertFalse(confirm.feeLoading)
        assertEquals(oneDash + Dash(1000), confirm.total)
        assertEquals(confirm.request, viewModel.confirmedRequest())
    }

    @Test
    fun `a Shielded to Core Max confirms the Max as received, and the Total is amount plus fee`() {
        service.balances.getValue(SHIELDED).value = twoDash
        planner.maxCredits = dashToCredits(oneDash)
        val fee = Dash(1000 + withdrawalCoreFeeDuffs())
        service.gate = CompletableDeferred()
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.onMaxClick()
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        val request = InternalTransferRequest(SHIELDED, CORE, oneDash, true, WALLET_A, planner.plans.last())
        assertEquals(request, confirm.request)
        assertEquals(FeeEstimate(fee, exact = true), confirm.fee)
        // D-60S4-01: the Max is what the own Core balance receives; the fee (pool + Core fee)
        // is on top, so the Total is the whole shielded spend.
        assertEquals(oneDash, confirm.recipientAmount)
        assertEquals(oneDash + fee, confirm.total)
        // Unknown while the fee is loading or unknown, as in the External Send.
        assertNull(confirm.copy(fee = null, feeLoading = true).total)
        assertNull(confirm.copy(fee = null, feeLoading = false).total)

        assertTrue(viewModel.submit(confirm.request))
        assertEquals(listOf(request), service.transfers)
    }

    @Test
    fun `a typed Shielded to Core amount is received in full, with the fee on top`() {
        service.balances.getValue(SHIELDED).value = twoDash
        val fee = Dash(1000 + withdrawalCoreFeeDuffs())
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.type("1")
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(
            InternalTransferRequest(SHIELDED, CORE, oneDash, false, WALLET_A, planner.plans.last()),
            confirm.request
        )
        assertEquals(oneDash, confirm.recipientAmount)
        assertEquals(oneDash + fee, confirm.total)
    }

    @Test
    fun `a typed Shielded to Core amount and a Max share the Max bound`() {
        service.balances.getValue(SHIELDED).value = twoDash
        planner.maxCredits = dashToCredits(oneDash)
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        // The Max is net of the Core fee, so a typed amount may reach it.
        viewModel.type("1")
        assertEquals(oneDash, viewModel.state.limit)
        assertFalse(viewModel.state.insufficientBalance)
        assertTrue(viewModel.state.canContinue)
        val over = buildViewModel()
        over.onSwap()
        over.type("1.00000001")
        assertTrue(over.state.insufficientBalance)
        assertFalse(over.state.canContinue)
        viewModel.onMaxClick()
        assertEquals(oneDash, viewModel.state.limit)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        val request = requireNotNull(viewModel.state.confirm).request
        assertTrue(request.isMax)
        // The captured Max is validated against the same bound.
        assertEquals(request, viewModel.confirmedRequest())
    }

    @Test
    fun `balances are read only while the page is visible`() {
        service.balances.getValue(CORE).value = oneDash
        val viewModel = buildViewModel()
        assertEquals(oneDash, viewModel.state.balance)

        viewModel.onPageVisible(false)
        assertEquals(0, service.balances.getValue(CORE).subscriptionCount.value)
        service.balances.getValue(CORE).value = twoDash
        // Unknown while hidden; re-read when the page shows again.
        assertNull(viewModel.state.balance)

        viewModel.onPageVisible(true)
        assertEquals(1, service.balances.getValue(CORE).subscriptionCount.value)
        assertEquals(twoDash, viewModel.state.balance)
    }

    @Test
    fun `hiding the page drops balance and Max, so Continue waits for the re-read`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        assertTrue(viewModel.state.canContinue)

        viewModel.onPageVisible(false)
        assertNull(viewModel.state.balance)
        assertNull(viewModel.state.maxSendable)
        assertFalse(viewModel.state.canContinue)
        // A Continue tap meanwhile opens nothing, and the typed amount is kept.
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)
        assertEquals("1", viewModel.state.amountText)

        // On show again, nothing is enabled before the first read arrives.
        service.balances.getValue(CORE).value = null
        viewModel.onPageVisible(true)
        assertFalse(viewModel.state.canContinue)
        service.balances.getValue(CORE).value = twoDash
        assertEquals(twoDash, viewModel.state.balance)
        assertEquals(oneDash, viewModel.state.maxSendable)
        assertTrue(viewModel.state.canContinue)
        assertEquals(oneDash, viewModel.state.amount)
    }

    @Test
    fun `a chosen Max survives the page being hidden and is bounded by the re-read Max`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onMaxClick()
        assertTrue(viewModel.state.isMax)

        viewModel.onPageVisible(false)
        assertTrue(viewModel.state.isMax)
        assertEquals(oneDash, viewModel.state.amount)
        assertFalse(viewModel.state.canContinue)

        viewModel.onPageVisible(true)
        assertTrue(viewModel.state.isMax)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `an open confirm sheet keeps balance and Max while authentication pauses the page`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())

        // A biometric or device-credential prompt pauses the page; the captured request is
        // submitted as soon as it returns, before any re-read.
        viewModel.onPageVisible(false)
        assertEquals(twoDash, viewModel.state.balance)
        assertEquals(twoDash, viewModel.state.maxSendable)
        assertTrue(viewModel.submit(request))
        assertEquals(listOf(request), service.transfers)
    }

    @Test
    fun `a sheet dismissed after authentication, before the re-read, drops the retained balance and Max`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        assertNotNull(viewModel.state.confirm)

        // Authentication pauses the page with the sheet open; the page shows again but the
        // re-read has not answered yet.
        viewModel.onPageVisible(false)
        val pending = MutableSharedFlow<Dash?>()
        service.balanceOverride = pending
        viewModel.onPageVisible(true)
        assertEquals(twoDash, viewModel.state.balance)

        // Cancelled: the retained values go, so Continue and Max wait for the re-read.
        viewModel.onDismissConfirm()
        assertNull(viewModel.state.confirm)
        assertNull(viewModel.state.balance)
        assertNull(viewModel.state.maxSendable)
        assertFalse(viewModel.state.canContinue)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)
        viewModel.onMaxClick()
        assertFalse(viewModel.state.isMax)
        // The typed amount is kept.
        assertEquals("1", viewModel.state.amountText)

        // The re-read arrives: enabled again.
        runBlocking { pending.emit(twoDash) }
        assertEquals(twoDash, viewModel.state.balance)
        assertEquals(twoDash, viewModel.state.maxSendable)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `a sheet dismissed after the re-read keeps the fresh balance and Max`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()

        viewModel.onPageVisible(false)
        service.balances.getValue(CORE).value = oneDash
        service.max[CORE to SHIELDED] = oneDash
        viewModel.onPageVisible(true)
        assertEquals(oneDash, viewModel.state.balance)

        viewModel.onDismissConfirm()
        assertEquals(oneDash, viewModel.state.balance)
        assertEquals(oneDash, viewModel.state.maxSendable)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `a sheet closed by a refused re-validation drops the retained balance and Max`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())

        viewModel.onPageVisible(false)
        // Another wallet bound meanwhile: the captured request no longer validates.
        service.walletId = "wallet-b"
        assertFalse(viewModel.submit(request))
        assertNull(viewModel.state.confirm)
        assertTrue(viewModel.state.confirmRefused)
        assertNull(viewModel.state.balance)
        assertNull(viewModel.state.maxSendable)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `a hidden page reads no balance, even after the pair changes`() {
        service.balances.getValue(CORE).value = oneDash
        service.balances.getValue(SHIELDED).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onPageVisible(false)
        viewModel.onSwap()
        assertTrue(service.balances.values.all { it.subscriptionCount.value == 0 })
        assertNull(viewModel.state.balance)
        viewModel.onPageVisible(true)
        assertEquals(twoDash, viewModel.state.balance)
    }

    @Test
    fun `every pair's Max is received in full, Shielded to Core included`() {
        for (from in SendBalance.entries) {
            for (to in SendBalance.entries) {
                if (from == to) continue
                val confirm = InternalTransferConfirm(InternalTransferRequest(from, to, oneDash, true, WALLET_A))
                assertEquals("$from → $to", oneDash, confirm.recipientAmount)
            }
        }
    }

    @Test
    fun `every pair's Total is amount plus fee, once the fee is known`() {
        val fee = FeeEstimate(Dash(100_000), exact = false)
        for (from in SendBalance.entries) {
            for (to in SendBalance.entries) {
                if (from == to) continue
                for (isMax in listOf(false, true)) {
                    val confirm = InternalTransferConfirm(InternalTransferRequest(from, to, oneDash, isMax, WALLET_A), fee, false)
                    val pair = "$from → $to (max=$isMax)"
                    assertEquals(pair, oneDash + fee.fee, confirm.total)
                    // No Total while the fee is loading or unknown.
                    assertNull(pair, confirm.copy(fee = null, feeLoading = false).total)
                }
            }
        }
        // Platform → Platform / Shielded / Identity and Identity → Platform / Core: the fee is
        // paid on top of the amount (the sheet passes feeIncluded = false, so with an inexact fee
        // the Total shows "~").
        val req = { from: SendBalance, to: SendBalance -> InternalTransferRequest(from, to, oneDash, false, WALLET_A) }
        for ((from, to) in listOf(
            PLATFORM to CORE,
            PLATFORM to SHIELDED,
            PLATFORM to IDENTITY,
            IDENTITY to CORE,
            IDENTITY to PLATFORM
        )) {
            assertEquals("$from → $to", oneDash + fee.fee, InternalTransferConfirm(req(from, to), fee, false).total)
        }
    }

    @Test
    fun `submit runs exactly the confirmed request and mirrors the executor`() {
        service.balances.getValue(CORE).value = twoDash
        service.gate = CompletableDeferred()
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        assertEquals(ExternalSendStatus.Sending(shieldedLeg = true), viewModel.state.status)
        assertFalse(viewModel.state.formEditable)
        assertNull(viewModel.state.confirm)

        viewModel.onHideSending()
        assertTrue(viewModel.state.sendingHidden)

        service.gate?.complete(ExternalSendResult.Sent(null))
        assertEquals(ExternalSendStatus.Done(ExternalSendResult.Sent(null)), viewModel.state.status)
        assertFalse(viewModel.state.sendingHidden)
        assertEquals(listOf(request), service.transfers)

        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendStatus.Idle, viewModel.state.status)
        assertEquals("0", viewModel.state.amountText)
        assertFalse(marker.value)
    }

    @Test
    fun `a dismissed confirm is never submitted`() {
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        viewModel.onDismissConfirm()
        assertFalse(viewModel.submit(request))
        assertTrue(service.transfers.isEmpty())
    }

    // ── lock screen ──────────────────────────────────────────────────────────

    @Test
    fun `the picker stays open under the lock screen`() {
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.FROM)
        viewModel.onLockScreen()
        // Drawn in the page, which the lock screen covers: it shows again as it was.
        assertEquals(InternalTransferPicker.FROM, viewModel.state.picker)
        assertTrue(viewModel.state.lockScreenShown)

        viewModel.onLockScreenDismissed()
        assertFalse(viewModel.state.lockScreenShown)
        assertEquals(InternalTransferPicker.FROM, viewModel.state.picker)
    }

    @Test
    fun `the confirm stays open under the lock screen and transfers nothing by itself`() {
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)

        viewModel.onLockScreen()
        // Drawn in the page, which the lock screen covers: it shows again as it was. The lock
        // dismisses an authentication in progress, so nothing is submitted.
        assertEquals(confirm, viewModel.state.confirm)
        assertEquals(oneDash, viewModel.state.amount)
        assertTrue(service.transfers.isEmpty())

        viewModel.onLockScreenDismissed()
        assertFalse(viewModel.state.lockScreenShown)
        assertEquals(confirm, viewModel.state.confirm)
        assertEquals(confirm.request, viewModel.confirmedRequest())
    }

    @Test
    fun `the lock screen leaves a running transfer and its overlay as they are`() {
        service.balances.getValue(CORE).value = twoDash
        service.gate = CompletableDeferred()
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))

        viewModel.onLockScreen()
        // The overlay is drawn in the page, under the lock screen: not hidden.
        assertFalse(viewModel.state.sendingHidden)
        assertTrue(viewModel.state.lockScreenShown)
        assertEquals(ExternalSendStatus.Sending(shieldedLeg = true), viewModel.state.status)

        viewModel.onLockScreenDismissed()
        assertFalse(viewModel.state.lockScreenShown)
        assertFalse(viewModel.state.sendingHidden)

        viewModel.onLockScreen()

        // The outcome arrives while locked: kept, but withheld until the unlock.
        service.gate?.complete(ExternalSendResult.Sent(null))
        assertEquals(ExternalSendStatus.Done(ExternalSendResult.Sent(null)), viewModel.state.status)
        assertTrue(viewModel.state.lockScreenShown)
        assertEquals(listOf(request), service.transfers)
    }

    @Test
    fun `the lock screen withholds the outcome without acknowledging it`() {
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        viewModel.submit(requireNotNull(viewModel.confirmedRequest()))
        val done = ExternalSendStatus.Done(ExternalSendResult.Sent(null))
        assertEquals(done, viewModel.state.status)

        viewModel.onLockScreen()
        assertTrue(viewModel.state.lockScreenShown)
        assertEquals(done, viewModel.state.status)
        assertTrue(executor.state.value is InternalTransferExecution.Finished)

        viewModel.onLockScreenDismissed()
        assertFalse(viewModel.state.lockScreenShown)
        assertEquals(done, viewModel.state.status)

        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendStatus.Idle, viewModel.state.status)
        assertEquals("0", viewModel.state.amountText)
    }

    @Test
    fun `an unlock without a lock changes nothing`() {
        val viewModel = buildViewModel()
        val before = viewModel.state
        viewModel.onLockScreenDismissed()
        assertEquals(before, viewModel.state)
    }

    @Test
    fun `Not sent keeps the amount for a retry (AC14)`() {
        service.balances.getValue(CORE).value = twoDash
        service.result = ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS)
        val viewModel = buildViewModel()
        viewModel.type("1")
        viewModel.onContinue()
        viewModel.submit(requireNotNull(viewModel.confirmedRequest()))
        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendStatus.Idle, viewModel.state.status)
        assertEquals(oneDash, viewModel.state.amount)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `pair and amount survive process death`() {
        service.balances.getValue(SHIELDED).value = twoDash
        val savedState = SavedStateHandle()
        val first = buildViewModel(savedState)
        first.onSwap()
        first.type("1.5")
        val restored = buildViewModel(savedState)
        assertEquals(SHIELDED to CORE, restored.state.from to restored.state.to)
        assertEquals("1.5", restored.state.amountText)
        assertTrue(restored.state.pairChosenByUser)
    }

    @Test
    fun `confirm notes reuse the External Send notes`() {
        assertEquals(
            listOf(
                ConfirmNote(R.string.external_send_shielded_not_instant, R.drawable.ic_system_message_info),
                ConfirmNote(R.string.external_send_shielded_public_to_core, R.drawable.ic_system_message_public)
            ),
            internalConfirmNotes(SHIELDED, CORE)
        )
        assertEquals(
            listOf(ConfirmNote(R.string.internal_transfer_withdrawal_not_instant, R.drawable.ic_system_message_info)),
            internalConfirmNotes(IDENTITY, CORE)
        )
        assertEquals(emptyList<ConfirmNote>(), internalConfirmNotes(CORE, SHIELDED))
        // Out of Identity Shielded into a public balance: the Shielded notes; between the two
        // shielded balances it stays private: none.
        assertEquals(internalConfirmNotes(SHIELDED, CORE), internalConfirmNotes(IDENTITY_SHIELDED, CORE))
        assertEquals(internalConfirmNotes(SHIELDED, PLATFORM), internalConfirmNotes(IDENTITY_SHIELDED, PLATFORM))
        assertEquals(internalConfirmNotes(SHIELDED, IDENTITY), internalConfirmNotes(IDENTITY_SHIELDED, IDENTITY))
        assertEquals(emptyList<ConfirmNote>(), internalConfirmNotes(IDENTITY_SHIELDED, SHIELDED))
        assertEquals(emptyList<ConfirmNote>(), internalConfirmNotes(SHIELDED, IDENTITY_SHIELDED))
    }

    // ── Identity Shielded (MO-1269) ──────────────────────────────────────────

    @Test
    fun `Identity Shielded is offered as From and To for a user with an identity, and transfers`() {
        val viewModel = buildViewModel()
        assertTrue(IDENTITY_SHIELDED in viewModel.state.balances)
        for (picker in InternalTransferPicker.entries) assertTrue(viewModel.state.pickable(picker, IDENTITY_SHIELDED))

        viewModel.onShowPicker(InternalTransferPicker.FROM)
        viewModel.onBalancePicked(IDENTITY_SHIELDED)
        assertEquals(IDENTITY_SHIELDED to SHIELDED, viewModel.state.from to viewModel.state.to)
        // Its balance is unknown until the service reads it: never zero, and Continue waits.
        viewModel.type("1")
        assertNull(viewModel.state.balance)
        assertFalse(viewModel.state.canContinue)
        service.balances.getValue(IDENTITY_SHIELDED).value = twoDash
        assertEquals(twoDash, viewModel.state.balance)
        assertTrue(viewModel.state.canContinue)

        viewModel.onContinue()
        val request = checkNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        assertEquals(
            InternalTransferRequest(IDENTITY_SHIELDED, SHIELDED, oneDash, false, WALLET_A, planner.plans.last()),
            service.transfers.single()
        )

        // As To: the swap makes it Shielded → Identity Shielded.
        viewModel.onResultAcknowledged()
        viewModel.onSwap()
        assertEquals(SHIELDED to IDENTITY_SHIELDED, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SUPPORTED, viewModel.state.support)
    }

    @Test
    fun `without an identity, or with the shielded flag off, Identity Shielded is not offered`() {
        service.hasIdentity.value = false
        val viewModel = buildViewModel()
        assertFalse(IDENTITY_SHIELDED in viewModel.state.balances)
        service.hasIdentity.value = null
        assertFalse(IDENTITY_SHIELDED in viewModel.state.balances)

        service.hasIdentity.value = true
        service.shielded.value = false
        // Listed (as Shielded is) but disabled: no pair with it is supported.
        assertTrue(IDENTITY_SHIELDED in viewModel.state.balances)
        for (picker in InternalTransferPicker.entries) assertFalse(viewModel.state.pickable(picker, IDENTITY_SHIELDED))
    }

    @Test
    fun `a chosen Identity Shielded pair falls back to the default once the identity is confirmed gone`() {
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY_SHIELDED)
        assertEquals(CORE to IDENTITY_SHIELDED, viewModel.state.from to viewModel.state.to)
        // Unknown keeps the pair (Continue stays disabled).
        service.hasIdentity.value = null
        assertEquals(CORE to IDENTITY_SHIELDED, viewModel.state.from to viewModel.state.to)
        service.hasIdentity.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
    }

    // ── out of a shielded balance: the exact fee, Max and plan ───────────────

    private fun InternalTransferViewModel.waitForNextPlan() {
        mainDispatcher.scheduler.advanceTimeBy(readRetryDelayMs(0) + 1)
        mainDispatcher.scheduler.runCurrent()
    }

    @Test
    fun `every route out of a shielded balance shows its plan's exact fee and Max, and sends that plan`() {
        for ((from, to) in shieldedSourcePairs) {
            for (isMax in listOf(false, true)) {
                val pair = "$from → $to (max=$isMax)"
                service.transfers.clear()
                val viewModel = shieldedViewModel(from, to)
                val max = twoDash - costOf(to)
                assertEquals(pair, max, viewModel.state.maxAvailable)
                if (isMax) viewModel.onMaxClick() else viewModel.type("1")
                val amount = if (isMax) max else oneDash
                assertEquals(pair, amount, viewModel.state.amount)
                assertTrue(pair, viewModel.state.canContinue)

                viewModel.onContinue()
                val confirm = requireNotNull(viewModel.state.confirm)
                // Known when the sheet opens: exact, never "~" or loading.
                assertEquals(pair, FeeEstimate(costOf(to), exact = true), confirm.fee)
                assertFalse(pair, confirm.feeLoading)
                assertEquals(pair, amount, confirm.recipientAmount)
                assertEquals(pair, amount + costOf(to), confirm.total)
                val plan = requireNotNull(confirm.request.plan)
                assertSame(pair, viewModel.state.currentPlan, plan)
                assertEquals(pair, shieldedSpendKindFor(to), plan.sdkPlan.kind)
                assertEquals(pair, dashToCredits(amount + costOf(to)), plan.totalDebitedCredits)

                assertTrue(pair, viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
                assertEquals(pair, amount, service.transfers.single().amount)
                assertSame(pair, plan, service.transfers.single().plan)
                viewModel.onResultAcknowledged()
            }
        }
        assertEquals("no estimate is asked for", 0, service.feeReads)
    }

    @Test
    fun `a plan that changed sends nothing more, and the new one needs its own confirmation`() {
        for ((from, to) in shieldedSourcePairs) {
            for (isMax in listOf(false, true)) {
                val pair = "$from → $to (max=$isMax)"
                service.transfers.clear()
                planner.feeCredits = POOL_FEE_CREDITS
                service.result = ExternalSendResult.NotSent(NotSentReason.BALANCE_CHANGED)
                val viewModel = shieldedViewModel(from, to)
                if (isMax) viewModel.onMaxClick() else viewModel.type("1")
                viewModel.onContinue()
                val first = requireNotNull(viewModel.confirmedRequest())
                // The notes changed with the balance (so the form's key) the same: a dearer plan.
                planner.feeCredits = 3 * POOL_FEE_CREDITS
                assertTrue(pair, viewModel.submit(first))
                assertEquals(pair, listOf(first), service.transfers)
                assertEquals(pair, ExternalSendStatus.Done(service.result), viewModel.state.status)

                viewModel.onResultAcknowledged()
                assertEquals(pair, ExternalSendStatus.Idle, viewModel.state.status)
                assertNull(pair, viewModel.state.confirm)
                assertEquals("$pair: nothing sent by itself", 1, service.transfers.size)
                // Back on the form with the new plan: a Max follows it, a typed amount stays.
                val amount = if (isMax) twoDash - costOf(to, planner.feeCredits) else oneDash
                assertEquals(pair, isMax, viewModel.state.isMax)
                assertEquals(pair, amount, viewModel.state.amount)
                assertEquals(pair, amount.toKeypadString(), viewModel.state.amountText)

                service.result = ExternalSendResult.Sent(null)
                viewModel.onContinue()
                val newFee = FeeEstimate(costOf(to, planner.feeCredits), exact = true)
                assertEquals(pair, newFee, viewModel.state.confirm?.fee)
                val second = requireNotNull(viewModel.confirmedRequest())
                assertTrue(pair, viewModel.submit(second))
                assertEquals(pair, listOf(first, second), service.transfers)
                assertEquals(pair, planner.feeCredits, second.plan?.feeCredits)
                viewModel.onResultAcknowledged()
            }
        }
    }

    @Test
    fun `with more notes than one transfer can spend, Max is what it can, and more is insufficient`() {
        // 2 DASH in many notes: the largest legal sweep delivers 0.6.
        planner.maxCredits = 60_000_000_000L
        for ((from, to) in shieldedSourcePairs) {
            // The SDK refuses a typed amount above it as too many notes.
            planner.answer = { ask ->
                val exact = ask.amount as? ShieldedSpendAmount.Exact
                if (exact != null && exact.credits > 60_000_000_000L) ShieldedSpendPlan.TooManyNotes else null
            }
            val viewModel = shieldedViewModel(from, to)
            assertEquals(Dash(60_000_000L), viewModel.state.maxAvailable)
            viewModel.type("1")
            assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.state.amountProblem)
            assertFalse(viewModel.state.canContinue)
            viewModel.onContinue()
            assertNull(viewModel.state.confirm)

            viewModel.onMaxClick()
            assertEquals(Dash(60_000_000L), viewModel.state.amount)
            assertTrue(viewModel.state.canContinue)
            viewModel.onContinue()
            val confirm = requireNotNull(viewModel.state.confirm)
            assertEquals(60_000_000_000L, confirm.request.plan?.recipientCredits)
            assertEquals(Dash(60_000_000L) + costOf(to), confirm.total)
        }
    }

    @Test
    fun `an unavailable or failed plan blocks Continue and Max, and is asked again until it is known`() {
        for (unknown in listOf(ShieldedSpendPlan.Unavailable, ShieldedSpendPlan.Failed, ShieldedSpendPlan.TooManyNotes)) {
            for ((from, to) in shieldedSourcePairs) {
                val pair = "$from → $to ($unknown)"
                planner.answer = { unknown }
                val viewModel = shieldedViewModel(from, to)
                assertNull(pair, viewModel.state.maxAvailable)
                assertTrue(pair, viewModel.state.feeUnavailable)
                viewModel.onMaxClick()
                assertFalse(pair, viewModel.state.isMax)
                viewModel.type("1")
                assertTrue(pair, viewModel.state.feeUnavailable)
                assertFalse(pair, viewModel.state.canContinue)
                viewModel.onContinue()
                assertNull(pair, viewModel.state.confirm)

                // The same balance and amount: only asking again can recover.
                planner.answer = { null }
                viewModel.waitForNextPlan()
                assertFalse(pair, viewModel.state.feeUnavailable)
                assertEquals(pair, twoDash - costOf(to), viewModel.state.maxAvailable)
                assertTrue(pair, viewModel.state.canContinue)
            }
        }
    }

    @Test
    fun `Continue waits for the plan of the amount on show, never the one of an earlier amount`() {
        val viewModel = shieldedViewModel(SHIELDED, PLATFORM)
        viewModel.type("1")
        assertTrue(viewModel.state.canContinue)
        val making = CompletableDeferred<ShieldedSpendPlan?>()
        planner.answer = { ask -> if (ask.amount is ShieldedSpendAmount.Exact) making.await() else null }
        viewModel.type(".5")
        assertNull(viewModel.state.currentPlan)
        assertFalse(viewModel.state.canContinue)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)

        making.complete(null)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        assertEquals(150_000_000_000L, viewModel.state.confirm?.request?.plan?.recipientCredits)
    }

    @Test
    fun `a pair change plans the new kind, and the old plan is not used for it`() {
        val viewModel = shieldedViewModel(SHIELDED, PLATFORM)
        viewModel.type("1")
        planner.asked.clear()
        planner.answer = { ShieldedSpendPlan.Unavailable }
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        assertFalse(viewModel.state.canContinue)
        assertEquals(setOf(ShieldedSpendKind.IdentityTopUp), planner.asked.map { it.kind }.toSet())
        assertEquals(setOf(ShieldedPaySource.SHIELDED), planner.asked.map { it.source }.toSet())
    }

    @Test
    fun `an amount its fee does not fit is insufficient, though the balance covers it`() {
        val viewModel = shieldedViewModel(SHIELDED, IDENTITY)
        viewModel.type("2")
        assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.state.amountProblem)
        assertFalse(viewModel.state.canContinue)
    }

    @Test
    fun `a plan the balance no longer covers is refused at Confirm, one it covers is sent as confirmed`() {
        val viewModel = shieldedViewModel(SHIELDED, PLATFORM)
        viewModel.type("1")
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        // Covers the amount but not the plan's fee.
        service.balances.getValue(SHIELDED).value = oneDash
        assertFalse(viewModel.submit(request))
        assertNull(viewModel.state.confirm)
        assertTrue(viewModel.state.confirmRefused)
        assertTrue(service.transfers.isEmpty())

        service.balances.getValue(SHIELDED).value = twoDash
        viewModel.onContinue()
        val next = requireNotNull(viewModel.confirmedRequest())
        // The live plan moves on with the balance; what was confirmed is what is sent (the SDK
        // refuses it if its notes are gone).
        planner.feeCredits = 2 * POOL_FEE_CREDITS
        service.balances.getValue(SHIELDED).value = oneDash + Dash(500_000)
        assertTrue(viewModel.submit(next))
        assertSame(next.plan, service.transfers.single().plan)
    }

    @Test
    fun `a plan made on another wallet than the bound one is refused, and planned again`() {
        planner.walletId = "wallet-b"
        val viewModel = shieldedViewModel(SHIELDED, CORE)
        viewModel.type("1")
        viewModel.onContinue()
        assertEquals("wallet-b", viewModel.state.confirm?.request?.expectedWalletIdHex)
        planner.walletId = WALLET_A
        assertNull(viewModel.confirmedRequest())
        assertTrue(viewModel.state.confirmRefused)
        viewModel.onContinue()
        assertEquals(WALLET_A, viewModel.confirmedRequest()?.expectedWalletIdHex)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `a Max follows its plan as the balance changes, and a key edits the amount on show`() {
        val viewModel = shieldedViewModel(IDENTITY_SHIELDED, SHIELDED)
        viewModel.onMaxClick()
        service.balances.getValue(IDENTITY_SHIELDED).value = oneDash
        assertTrue(viewModel.state.isMax)
        assertEquals(oneDash - costOf(SHIELDED), viewModel.state.amount)
        assertEquals("0.99999", viewModel.state.amountText)
        assertTrue(viewModel.state.canContinue)

        // A key that changes nothing keeps the Max; one that does edits its digits.
        viewModel.onKeyInput(".")
        assertTrue(viewModel.state.isMax)
        viewModel.onKeyInput("back")
        assertFalse(viewModel.state.isMax)
        assertEquals("0.9999", viewModel.state.amountText)
        assertEquals(Dash(99_990_000L), viewModel.state.amount)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `a Max of a shielded balance that went away is no amount of the default pair`() {
        service.balances.getValue(CORE).value = twoDash
        val viewModel = shieldedViewModel(IDENTITY_SHIELDED, SHIELDED)
        viewModel.onMaxClick()
        service.hasIdentity.value = false
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)
        assertFalse(viewModel.state.isMax)
        assertEquals("0", viewModel.state.amountText)
        assertEquals(Dash.ZERO, viewModel.state.amount)
    }

    @Test
    fun `a pair not out of a shielded balance plans nothing`() {
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onMaxClick()
        assertFalse(viewModel.state.isPlanned)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm?.request?.plan)
        assertTrue(planner.asked.isEmpty())
    }

    // ── rate changes ─────────────────────────────────────────────────────────

    /** 2 DASH on Core, 100 fiat typed at 100 USD/DASH (1 DASH), then Continue. */
    private fun confirmOneDashTypedInFiat(): InternalTransferViewModel {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("100")
        assertEquals(oneDash, viewModel.state.amount)
        viewModel.onContinue()
        assertEquals(oneDash, requireNotNull(viewModel.state.confirm).request.amount)
        return viewModel
    }

    @Test
    fun `a rate change while the confirm is open still submits the captured request`() {
        val viewModel = confirmOneDashTypedInFiat()
        // The typed fiat is now 2.5 DASH: the live form no longer fits, the captured 1 DASH does.
        rate.value = ExchangeRate("USD", "40")
        assertFalse(viewModel.state.canContinue)

        val request = requireNotNull(viewModel.confirmedRequest())
        assertEquals(oneDash, request.amount)
        assertTrue(viewModel.submit(request))
        assertEquals(listOf(request), service.transfers)
        assertFalse(viewModel.state.confirmRefused)
    }

    @Test
    fun `Confirm is refused explicitly when the balance no longer covers the captured request`() {
        val viewModel = confirmOneDashTypedInFiat()
        rate.value = ExchangeRate("USD", "40")
        service.balances.getValue(CORE).value = Dash(50_000_000)

        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.state.confirm)
        assertTrue(viewModel.state.confirmRefused)
        assertTrue(service.transfers.isEmpty())

        // Editing the amount clears the refusal.
        viewModel.onKeyInput("back")
        assertFalse(viewModel.state.confirmRefused)
    }

    @Test
    fun `a balance drop during authentication refuses the submit explicitly`() {
        val viewModel = confirmOneDashTypedInFiat()
        val request = requireNotNull(viewModel.confirmedRequest())
        service.balances.getValue(CORE).value = Dash(50_000_000)

        assertFalse(viewModel.submit(request))
        assertNull(viewModel.state.confirm)
        assertTrue(viewModel.state.confirmRefused)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `Max in fiat mode is re-rendered at a new rate`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        service.max[CORE to SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.onMaxClick()
        assertEquals("100.00", viewModel.state.amountText)

        rate.value = ExchangeRate("USD", "50")
        assertEquals("50.00", viewModel.state.amountText)
        assertEquals(oneDash, viewModel.state.amount)
        assertTrue(viewModel.state.isMax)
    }

    @Test
    fun `a typed fiat amount keeps its text and follows the rate in Dash`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("100")

        rate.value = ExchangeRate("USD", "50")
        assertEquals("100", viewModel.state.amountText)
        assertEquals(twoDash, viewModel.state.amount)
    }

    @Test
    fun `a typed fiat amount too large to hold is no amount`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("184467440737.10") // more units than a Long holds: it wrapped to 0.00004483 DASH
        assertEquals("184467440737.10", viewModel.state.amountText)
        assertEquals(Dash.ZERO, viewModel.state.amount)
        assertFalse(viewModel.state.canContinue)
    }

    @Test
    fun `a currency change hides the pinned or Max amount until a rate in the new currency`() {
        service.balances.getValue(CORE).value = Dash.COIN * 3L
        service.max[CORE to SHIELDED] = twoDash
        fun copyOf(saved: SavedStateHandle) = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        for (max in listOf(false, true)) {
            currency.tryEmit("USD")
            rate.value = ExchangeRate("USD", "100")
            val saved = SavedStateHandle()
            val viewModel = buildViewModel(saved)
            if (max) viewModel.onMaxClick() else viewModel.type("2")
            viewModel.onCurrencySelected(dashMode = false)
            // The same currency again, and its rate lost: the number still stands.
            currency.tryEmit("USD")
            rate.value = null
            assertEquals("200.00", viewModel.state.amountText)
            assertTrue(viewModel.state.canContinue)
            // As does a restored one: its currency is read for the first time.
            with(buildViewModel(copyOf(saved)).state) {
                assertEquals("200.00", amountText)
                assertTrue(canContinue)
            }

            // The new currency's flow first emits the old currency's rate, then none.
            rate.value = ExchangeRate("USD", "100")
            currency.tryEmit("EUR")
            val atLateRate = viewModel.state
            rate.value = null
            assertFalse(viewModel.state.canContinue)
            assertEquals("0", viewModel.state.amountText)
            assertEquals(twoDash, viewModel.state.amount)
            assertNull(atLateRate.rate)
            assertEquals("0", atLateRate.amountText)
            assertFalse(buildViewModel(copyOf(saved)).state.canContinue)

            rate.value = ExchangeRate("EUR", "50")
            assertEquals("100.00", viewModel.state.amountText)
            assertEquals(twoDash, viewModel.state.amount)
            assertEquals(max, viewModel.state.isMax)
            assertTrue(viewModel.state.canContinue)

            // Back to DASH works without a rate too.
            currency.tryEmit("GBP")
            viewModel.onCurrencySelected(dashMode = true)
            assertEquals("2", viewModel.state.amountText)
            assertTrue(viewModel.state.canContinue)
        }
    }

    @Test
    fun `a typed fiat amount is no amount until a rate in the new currency`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("50")
        currency.tryEmit("EUR") // its flow still has the USD rate
        assertEquals("50", viewModel.state.amountText)
        assertEquals(Dash.ZERO, viewModel.state.amount)
        assertFalse(viewModel.state.canContinue)
        rate.value = ExchangeRate("EUR", "50")
        assertEquals(oneDash, viewModel.state.amount)
    }

    @Test
    fun `a typed fiat amount is no amount at a rate too large to hold`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("0.01")
        assertTrue(viewModel.state.amount.isPositive)
        rate.value = ExchangeRate("USD", "184467440737.09551617") // it wrapped to 0.00000001
        assertEquals(Dash.ZERO, viewModel.state.amount)
        assertFalse(viewModel.state.canContinue)
    }

    /** One DASH has a fiat value at the first rate, 2 DASH do not; the others are no usable rate. */
    private val ratesWithNoFiatValue = listOf("90000000000", "0", "-30").map { ExchangeRate("USD", it) }

    @Test
    fun `an amount with no fiat value is not switched to fiat`() {
        service.balances.getValue(CORE).value = Dash.COIN * 3L
        ratesWithNoFiatValue.forEach { unusable ->
            rate.value = unusable
            val viewModel = buildViewModel()
            viewModel.type("2")
            assertNull(viewModel.state.secondaryAmountText)

            viewModel.onCurrencySelected(dashMode = false)
            assertTrue("$unusable", viewModel.state.dashMode)
            assertEquals("2", viewModel.state.amountText)
            assertTrue(viewModel.state.canContinue)
        }
    }

    @Test
    fun `a rate with no fiat value for the pinned or Max amount blocks Continue in fiat`() {
        service.balances.getValue(CORE).value = Dash.COIN * 3L
        service.max[CORE to SHIELDED] = twoDash
        for (max in listOf(false, true)) {
            ratesWithNoFiatValue.forEach { unusable ->
                rate.value = ExchangeRate("USD", "100")
                val viewModel = buildViewModel()
                if (max) viewModel.onMaxClick() else viewModel.type("2")
                viewModel.onCurrencySelected(dashMode = false)
                assertEquals("200.00", viewModel.state.amountText)
                assertTrue(viewModel.state.canContinue)

                rate.value = unusable
                assertFalse("$unusable max=$max", viewModel.state.canContinue)
                rate.value = null // it still shows no amount
                assertFalse(viewModel.state.canContinue)

                viewModel.onCurrencySelected(dashMode = true)
                assertEquals("2", viewModel.state.amountText)
                assertEquals(twoDash, viewModel.state.amount)
                assertTrue(viewModel.state.canContinue)
            }
        }
    }

    @Test
    fun `without a rate a pinned amount continues while its number stands, a Max tapped then does not`() {
        rate.value = ExchangeRate("USD", "100")
        service.balances.getValue(CORE).value = Dash.COIN * 3L
        service.max[CORE to SHIELDED] = twoDash
        val viewModel = buildViewModel()
        viewModel.type("2")
        viewModel.onCurrencySelected(dashMode = false)
        rate.value = null
        assertEquals("200.00", viewModel.state.amountText)
        assertTrue(viewModel.state.canContinue)

        viewModel.onMaxClick()
        assertEquals("0", viewModel.state.amountText)
        assertFalse(viewModel.state.canContinue)
    }

    // ── amount entry: insufficient funds and the pair minimums ───────────────

    /**
     * The form for [from] → [to] with [amount] entered, a 2 DASH From balance and a 1 DASH Max; out
     * of a shielded balance both come with their plans.
     */
    private fun amountState(from: SendBalance, to: SendBalance, amount: Dash, isMax: Boolean = false) =
        InternalTransferUIState(
            from = from,
            to = to,
            shieldedEnabled = true,
            hasIdentity = true,
            advancedMode = true,
            amountText = amount.toKeypadString(),
            maxAmount = if (isMax) amount else null,
            balance = twoDash,
            maxSendable = if (isMax) amount else oneDash
        ).let { state ->
            if (!state.isPlanned) return@let state
            fun reading(key: PlanKey?, delivers: Dash) = key?.let {
                PlanReading(it, plannedMoveForTest(to, dashToCredits(delivers), walletIdHex = WALLET_A))
            }
            state.copy(
                amountPlan = reading(state.amountPlanKey, amount),
                maxPlan = reading(state.maxPlanKey, if (isMax) amount else oneDash)
            )
        }

    private fun assertBelowMinimum(state: InternalTransferUIState, minimum: Long) {
        assertEquals(InternalTransferSupport.SUPPORTED, state.support)
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(minimum)), state.amountProblem)
        assertFalse(state.canContinue)
    }

    private fun assertAllowed(state: InternalTransferUIState) {
        assertNull(state.amountProblem)
        assertTrue(state.canContinue)
    }

    @Test
    fun `to Platform below the Platform minimum output is blocked and says why, from Core and Identity`() {
        for (from in listOf(CORE, IDENTITY)) {
            assertBelowMinimum(amountState(from, PLATFORM, Dash(400)), 500)
            assertBelowMinimum(amountState(from, PLATFORM, Dash(499)), 500)
            assertAllowed(amountState(from, PLATFORM, Dash(500)))
        }
        // The unshield has no output minimum.
        assertAllowed(amountState(SHIELDED, PLATFORM, Dash(1)))
    }

    @Test
    fun `to Core below the withdrawal minimum is blocked and says why, from Shielded Platform and Identity`() {
        for (from in listOf(SHIELDED, PLATFORM, IDENTITY)) {
            assertBelowMinimum(amountState(from, CORE, Dash(999)), 1_000)
            assertAllowed(amountState(from, CORE, Dash(1_000)))
        }
        // A Shielded to Core Max is what the recipient receives (the Core fee is withdrawn on
        // top, as for a typed amount): the same 1 000-duff minimum.
        assertBelowMinimum(amountState(SHIELDED, CORE, Dash(999), isMax = true), 1_000)
        assertAllowed(amountState(SHIELDED, CORE, Dash(1_000), isMax = true))
    }

    @Test
    fun `Platform to Identity below the identity funding minimum is blocked, other pairs have no minimum`() {
        assertBelowMinimum(amountState(PLATFORM, IDENTITY, Dash(199)), 200)
        assertAllowed(amountState(PLATFORM, IDENTITY, Dash(200)))
        assertAllowed(amountState(CORE, SHIELDED, Dash(1)))
        assertAllowed(amountState(SHIELDED, IDENTITY, Dash(1)))
    }

    @Test
    fun `a zero amount shows no problem`() {
        val state = amountState(CORE, PLATFORM, Dash.ZERO)
        assertNull(state.amountProblem)
        assertFalse(state.canContinue)
    }

    @Test
    fun `an amount above the balance is insufficient even while the Max that bounds the pair is unknown`() {
        // QA: 9.5 DASH typed against 2.7112818; Platform to Core with its Max not read.
        for (to in listOf(CORE, IDENTITY)) {
            val state = amountState(PLATFORM, to, Dash(950_000_000L)).copy(balance = Dash(271_128_180L), maxSendable = null)
            assertNull(state.limit)
            assertTrue(state.insufficientBalance)
            assertEquals(AmountEntryProblem.InsufficientFunds, state.amountProblem)
            assertFalse(state.canContinue)
            val under = state.copy(amountText = "1")
            assertFalse(under.insufficientBalance)
            assertNull(under.amountProblem)
            assertFalse("unknown Max still blocks", under.canContinue)
        }
    }

    @Test
    fun `insufficient funds is reported before the minimum`() {
        val state = amountState(IDENTITY, PLATFORM, Dash(400)).copy(balance = Dash(300), maxSendable = null)
        assertEquals(AmountEntryProblem.InsufficientFunds, state.amountProblem)
        assertFalse(state.canContinue)
    }

    @Test
    fun `a typed amount below the Platform minimum never opens the confirm sheet`() {
        service.balances.getValue(CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        assertEquals(CORE to PLATFORM, viewModel.state.from to viewModel.state.to)
        viewModel.type("0.000004")
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(500)), viewModel.state.amountProblem)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)

        viewModel.onKeyInput("back_long")
        viewModel.type("0.000005")
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        assertEquals(Dash(500), viewModel.state.confirm?.request?.amount)
    }

    // ── amount entry: the Core identity top-up minimum (a new lock only) ─────

    /** Core → Identity on show, 1 DASH on Core. */
    private fun coreToIdentityViewModel(): InternalTransferViewModel {
        service.balances.getValue(CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        assertEquals(CORE to IDENTITY, viewModel.state.from to viewModel.state.to)
        assertEquals(InternalTransferSupport.SUPPORTED, viewModel.state.support)
        return viewModel
    }

    @Test
    fun `Core to Identity, a fresh top-up below the top-up minimum is blocked and says why`() {
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        val viewModel = coreToIdentityViewModel()
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.state.coreTopUpRoute)
        viewModel.type("0.00050499")
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), viewModel.state.amountProblem)
        assertFalse(viewModel.state.canContinue)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)

        viewModel.onKeyInput("back_long")
        viewModel.type("0.000505")
        assertNull(viewModel.state.amountProblem)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        assertEquals(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS), viewModel.state.confirm?.request?.amount)
    }

    @Test
    fun `Core to Identity with a resumable lock is not held to the top-up minimum`() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.state.amountProblem)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `Core to Identity with an unknown route is not blocked, the transfer decides`() {
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.state.amountProblem)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `while the route is unread a below-minimum amount is not blocked, and a late answer for an earlier pair is dropped`() {
        val gate = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGate = gate
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        // Unread is unknown: no minimum, the transfer decides (a hung read never blocks silently).
        assertNull(viewModel.state.coreTopUpRoute)
        assertNull(viewModel.state.amountProblem)
        assertTrue(viewModel.state.canContinue)

        // The pair changes before the answer lands: the answer is dropped.
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        gate.complete(CoreTopUpRoute.NEW_LOCK)
        assertNull(viewModel.state.coreTopUpRoute)
        assertNull(viewModel.state.amountProblem)

        // Back to Core → Identity: read again, for this pair.
        service.topUpRouteGate = null
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(IDENTITY)
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.state.coreTopUpRoute)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `the route is read again when the page shows and after an outcome`() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        val viewModel = coreToIdentityViewModel()
        val reads = service.topUpRouteReads
        viewModel.onPageVisible(false)
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        viewModel.onPageVisible(true)
        assertEquals(reads + 1, service.topUpRouteReads)
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.state.coreTopUpRoute)

        // An earlier lock was completed instead of this transfer: the route is read again.
        viewModel.type("0.001")
        service.result = ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        viewModel.onResultAcknowledged()
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.state.coreTopUpRoute)
    }

    @Test
    fun `the top-up minimum applies only to Core to Identity`() {
        for (from in listOf(PLATFORM, SHIELDED)) {
            val state = amountState(from, IDENTITY, Dash(10_000)).copy(coreTopUpRoute = CoreTopUpRoute.NEW_LOCK)
            assertNull(state.amountProblem)
            assertTrue(state.canContinue)
        }
        val state = amountState(CORE, PLATFORM, Dash(10_000)).copy(coreTopUpRoute = CoreTopUpRoute.NEW_LOCK)
        assertNull(state.amountProblem)
        assertTrue(state.canContinue)
    }

    // ── Continue never waits; it re-reads the Core top-up route ──────────────

    /** Core → Identity with a sub-minimum amount typed, the route reads held open. */
    private fun pendingCoreTopUp(): Pair<InternalTransferViewModel, CompletableDeferred<CoreTopUpRoute>> {
        val gate = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGate = gate
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.state.coreTopUpRoute)
        assertTrue(viewModel.state.canContinue)
        return viewModel to gate
    }

    @Test
    fun `Continue opens the sheet at once with the route unread or unknown`() {
        val (unread, _) = pendingCoreTopUp()
        unread.onContinue()
        assertEquals(Dash(10_000), unread.state.confirm?.request?.amount)

        service.topUpRouteGate = null
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val unknown = coreToIdentityViewModel()
        unknown.type("0.0001")
        unknown.onContinue()
        assertEquals(Dash(10_000), unknown.state.confirm?.request?.amount)
    }

    @Test
    fun `Continue reads the route again, so a cached UNKNOWN is refreshed`() {
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val viewModel = coreToIdentityViewModel()
        assertEquals(CoreTopUpRoute.UNKNOWN, viewModel.state.coreTopUpRoute)
        val reads = service.topUpRouteReads
        viewModel.type("0.0001")
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        viewModel.onContinue()
        assertEquals(reads + 1, service.topUpRouteReads)
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.state.coreTopUpRoute)
        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.state.confirm)
        assertFalse(viewModel.state.confirmRefused)
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), viewModel.state.amountProblem)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `Continue only reads the route for Core to Identity`() {
        service.balances.getValue(CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.onShowPicker(InternalTransferPicker.TO)
        viewModel.onBalancePicked(PLATFORM)
        val reads = service.topUpRouteReads
        viewModel.type("0.001")
        viewModel.onContinue()
        assertNotNull(viewModel.state.confirm)
        assertEquals(reads, service.topUpRouteReads)
    }

    @Test
    fun `a new lock landing while the sheet is open closes it on Confirm, never a dead Confirm`() {
        val (viewModel, _) = pendingCoreTopUp()
        val fresh = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGate = fresh
        viewModel.onContinue()
        assertNotNull(viewModel.state.confirm)
        fresh.complete(CoreTopUpRoute.NEW_LOCK)
        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.state.confirm)
        // Not "confirm refused": the page says why.
        assertFalse(viewModel.state.confirmRefused)
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), viewModel.state.amountProblem)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `a new lock landing during authentication refuses the submit and closes the sheet`() {
        val (viewModel, _) = pendingCoreTopUp()
        val fresh = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGate = fresh
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        fresh.complete(CoreTopUpRoute.NEW_LOCK)
        assertFalse(viewModel.submit(request))
        assertNull(viewModel.state.confirm)
        assertFalse(viewModel.state.confirmRefused)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `Confirm while the fresh read is in flight proceeds, the send-time check is the backstop`() {
        val (viewModel, _) = pendingCoreTopUp()
        service.topUpRouteGate = CompletableDeferred()
        viewModel.onContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        assertEquals(listOf(request), service.transfers)
    }

    @Test
    fun `editing the amount then Continue always opens the sheet, and nothing opens without a tap`() {
        val (viewModel, gate) = pendingCoreTopUp()
        viewModel.onContinue()
        viewModel.onDismissConfirm()
        viewModel.type("1")
        gate.complete(CoreTopUpRoute.RESUMES_LOCK)
        assertNull(viewModel.state.confirm)
        viewModel.onKeyInput("back")
        assertNull(viewModel.state.confirm)
        viewModel.type("2")
        viewModel.onContinue()
        assertEquals(Dash(12_000), viewModel.state.confirm?.request?.amount)
    }

    // ── the send-time top-up minimum refusal: back to the amount ─────────────

    @Test
    fun `the send-time top-up minimum refusal returns to the form with BelowMinimum, not a Not sent outcome`() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        service.result = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        viewModel.onContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(1, service.transfers.size)

        with(viewModel.state) {
            assertEquals(ExternalSendStatus.Idle, status)
            assertNull(confirm)
            assertFalse(confirmRefused)
            assertEquals(CoreTopUpRoute.NEW_LOCK, coreTopUpRoute)
            assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), amountProblem)
            assertFalse(canContinue)
            assertEquals(Dash(10_000), amount)
        }
        assertEquals(InternalTransferExecution.Idle, executor.state.value)
        viewModel.onContinue()
        assertNull(viewModel.state.confirm)
        assertEquals(1, service.transfers.size)
    }

    @Test
    fun `other Not sent reasons keep their outcome`() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        service.result = ExternalSendResult.NotSent(NotSentReason.GENERIC)
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        viewModel.onContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(ExternalSendStatus.Done(ExternalSendResult.NotSent(NotSentReason.GENERIC)), viewModel.state.status)
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.state.coreTopUpRoute)
    }

    @Test
    fun `hiding the page with the sheet open keeps its route read, so Confirm still sees a new lock`() {
        val gate = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGate = gate
        val viewModel = coreToIdentityViewModel()
        viewModel.type("0.0001")
        viewModel.onContinue()
        assertNotNull(viewModel.state.confirm)
        // Authentication pauses the page.
        viewModel.onPageVisible(false)
        gate.complete(CoreTopUpRoute.NEW_LOCK)
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.state.coreTopUpRoute)
        viewModel.onPageVisible(true)
        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.state.confirm)
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), viewModel.state.amountProblem)
        assertTrue(service.transfers.isEmpty())
    }

    @Test
    fun `the top-up minimum refusal of another pair is an ordinary Not sent outcome, never acknowledged silently`() {
        // The refused Core to Identity transfer finished while the form showed another pair.
        service.result = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        assertTrue(executor.submit(InternalTransferRequest(CORE, IDENTITY, Dash(10_000), false, WALLET_A)))
        val viewModel = buildViewModel()
        assertEquals(CORE to SHIELDED, viewModel.state.from to viewModel.state.to)

        val notSent = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        assertEquals(ExternalSendStatus.Done(notSent), viewModel.state.status)
        assertTrue(executor.state.value is InternalTransferExecution.Finished)
        assertNull(viewModel.state.coreTopUpRoute)
        viewModel.onResultAcknowledged()
        assertEquals(InternalTransferExecution.Idle, executor.state.value)
        assertEquals(ExternalSendStatus.Idle, viewModel.state.status)
    }
}
