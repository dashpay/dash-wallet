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
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendServiceImpl
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.InternalTransferService
import de.schildbach.wallet.service.platform.sdk.InternalTransferSupport
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendBalance.CORE
import de.schildbach.wallet.service.platform.sdk.SendBalance.IDENTITY
import de.schildbach.wallet.service.platform.sdk.SendBalance.PLATFORM
import de.schildbach.wallet.service.platform.sdk.SendBalance.SHIELDED
import de.schildbach.wallet.service.platform.sdk.WITHDRAWAL_CORE_FEE_DUFFS
import de.schildbach.wallet.ui.payments.send.ConfirmNote
import de.schildbach.wallet.ui.payments.send.ExternalSendInFlightMarker
import de.schildbach.wallet.ui.payments.send.ExternalSendStatus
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InternalTransferViewModelTest {

    private companion object {
        const val WALLET_A = "wallet-a"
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
        override suspend fun estimateFee(from: SendBalance, to: SendBalance) = fee
        override suspend fun maxSendable(from: SendBalance, to: SendBalance): Dash? = max[from to to]
        var withdrawalFee: Dash? = Dash(190)
        override suspend fun withdrawalCoreFee(): Dash? = withdrawalFee
        override suspend fun transfer(
            from: SendBalance,
            to: SendBalance,
            amount: Dash,
            isMax: Boolean,
            expectedWalletIdHex: String?,
            confirmedWithdrawalCoreFee: Dash?
        ): ExternalSendResult {
            transfers += InternalTransferRequest(from, to, amount, isMax, expectedWalletIdHex, confirmedWithdrawalCoreFee)
            return gate?.await() ?: result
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
    private val rate = MutableStateFlow<ExchangeRate?>(null)
    private val marker = FakeMarker()
    private lateinit var executor: InternalTransferExecutor
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        executor = InternalTransferExecutor(service, marker, CoroutineScope(UnconfinedTestDispatcher()))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildViewModel(savedState: SavedStateHandle = SavedStateHandle()): InternalTransferViewModel {
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns flowOf("USD")
        }
        val rates = mockk<ExchangeRatesProvider> {
            every { observeExchangeRate(any()) } returns rate
        }
        // The page on show, as the fragment reports when it resumes.
        return InternalTransferViewModel(service, executor, walletUIConfig, rates, savedState)
            .also { it.onPageVisible(true) }
    }

    private fun InternalTransferViewModel.type(amount: String) {
        amount.forEach { onKeyInput(it.toString()) }
    }

    private val InternalTransferViewModel.state get() = uiState.value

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
    fun `a Shielded to Core Max confirms the amount minus the Core fee, and sends the Max itself`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        val fee = Dash(1000 + WITHDRAWAL_CORE_FEE_DUFFS)
        service.fee = FeeEstimate(fee, exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))
        service.gate = CompletableDeferred()
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.onMaxClick()
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        // The request records the Core fee rule the sheet was computed under.
        val confirmedFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS)
        assertEquals(InternalTransferRequest(SHIELDED, CORE, oneDash, true, WALLET_A, confirmedFee), confirm.request)
        assertTrue(confirm.coreFeeIncluded)
        val recipient = oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS)
        assertEquals(recipient, confirm.recipientAmount)
        assertEquals(recipient + fee, confirm.total)
        // Unknown while the fee is loading or unknown, as in the External Send.
        assertNull(confirm.copy(fee = null, feeLoading = true).total)
        assertNull(confirm.copy(fee = null, feeLoading = false).total)
        // Protocol 13: nothing carved out, the Core balance receives the whole Max.
        val v13 = confirm.copy(
            request = confirm.request.copy(withdrawalCoreFee = Dash(0)),
            fee = FeeEstimate(Dash(1000), exact = false, withdrawalCoreFee = Dash(0))
        )
        assertEquals(oneDash, v13.recipientAmount)
        assertEquals(oneDash + Dash(1000), v13.total)
        // Unknown version: no recipient figure.
        assertNull(confirm.copy(request = confirm.request.copy(withdrawalCoreFee = null)).recipientAmount)
        assertFalse(confirm.copy(request = confirm.request.copy(withdrawalCoreFee = null)).canConfirm)

        assertTrue(viewModel.submit(confirm.request))
        assertEquals(listOf(InternalTransferRequest(SHIELDED, CORE, oneDash, true, WALLET_A, confirmedFee)), service.transfers)
    }

    @Test
    fun `a typed Shielded to Core amount is received in full, with the fee on top`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = twoDash - Dash(2000)
        val fee = Dash(1000 + WITHDRAWAL_CORE_FEE_DUFFS)
        service.fee = FeeEstimate(fee, exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.type("1")
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(InternalTransferRequest(SHIELDED, CORE, oneDash, false, WALLET_A, Dash(WITHDRAWAL_CORE_FEE_DUFFS)), confirm.request)
        assertFalse(confirm.coreFeeIncluded)
        assertEquals(oneDash, confirm.recipientAmount)
        assertEquals(oneDash + fee, confirm.total)
    }

    @Test
    fun `a failed Shielded to Core Max read is retried while the balance is unchanged`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = null // the protocol version could not be read
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        assertEquals(SHIELDED to CORE, viewModel.state.from to viewModel.state.to)
        assertNull(viewModel.state.maxSendable)

        // The balance does not change; only the retry can recover.
        service.max[SHIELDED to CORE] = oneDash
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertEquals(oneDash, viewModel.state.maxSendable)
    }

    @Test
    fun `a typed Shielded to Core amount is bounded by Max minus the Core fee, a Max by Max itself`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        service.fee = FeeEstimate(Dash(1190), exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        // Typed: the Core fee is withdrawn on top, so the Max figure itself does not fit.
        viewModel.type("1")
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), viewModel.state.limit)
        assertTrue(viewModel.state.insufficientBalance)
        assertFalse(viewModel.state.canContinue)
        // The Max withdraws that figure itself (the fee comes out of it).
        viewModel.onMaxClick()
        assertEquals(oneDash, viewModel.state.limit)
        assertTrue(viewModel.state.canContinue)
        viewModel.onContinue()
        val request = requireNotNull(viewModel.state.confirm).request
        assertTrue(request.isMax)
        // The captured Max is validated against the Max bound.
        assertEquals(request, viewModel.confirmedRequest())
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), viewModel.state.limitFor(isMax = false))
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
    fun `only a Shielded to Core Max has the Core fee included`() {
        for (from in SendBalance.entries) {
            for (to in SendBalance.entries) {
                if (from == to) continue
                val confirm = InternalTransferConfirm(InternalTransferRequest(from, to, oneDash, true, WALLET_A))
                assertEquals("$from → $to", from == SHIELDED && to == CORE, confirm.coreFeeIncluded)
                if (!confirm.coreFeeIncluded) assertEquals(oneDash, confirm.recipientAmount)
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
                    // The confirmed Core fee rule (protocol 14) a withdrawal to Core records.
                    val request = InternalTransferRequest(from, to, oneDash, isMax, WALLET_A, Dash(WITHDRAWAL_CORE_FEE_DUFFS))
                    val confirm = InternalTransferConfirm(request, fee, false)
                    val pair = "$from → $to (max=$isMax)"
                    val expected = if (confirm.coreFeeIncluded) {
                        oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS) + fee.fee
                    } else {
                        oneDash + fee.fee
                    }
                    assertEquals(pair, expected, confirm.total)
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
    fun `a Shielded Max whose fee changed puts the lower Max in the field, and Continue opens a fresh confirm`() {
        val lowered = oneDash - Dash(500L)
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        service.fee = FeeEstimate(Dash(2_191L), exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))
        service.result = ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED, lowered)
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.onMaxClick()
        viewModel.onContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(
            ExternalSendStatus.Done(ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED, lowered)),
            viewModel.state.status
        )

        viewModel.onResultAcknowledged()
        // The field holds the lowered Max, still a Max; no sheet opens and nothing is submitted.
        assertEquals(ExternalSendStatus.Idle, viewModel.state.status)
        assertNull(viewModel.state.confirm)
        assertEquals(lowered, viewModel.state.amount)
        assertTrue(viewModel.state.isMax)
        assertEquals(1, service.transfers.size)

        // Continue opens a fresh confirm sheet for the lowered Max.
        viewModel.onContinue()
        val confirm = requireNotNull(viewModel.state.confirm)
        assertEquals(lowered, confirm.request.amount)
        assertTrue(confirm.request.isMax)
        assertEquals(1, service.transfers.size)

        // A fresh Confirm transfers exactly the lower Max.
        service.result = ExternalSendResult.Sent(null)
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(listOf(oneDash, lowered), service.transfers.map { it.amount })
    }

    @Test
    fun `a lowered Max on a fresh page for another pair, or another wallet, is an ordinary Not sent`() {
        val lowered = oneDash - Dash(500L)
        service.balances.getValue(SHIELDED).value = twoDash
        service.balances.getValue(CORE).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        service.fee = FeeEstimate(Dash(2_191L), exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))
        service.result = ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED, lowered)
        val first = buildViewModel()
        first.onSwap() // Shielded → Core
        first.onMaxClick()
        first.onContinue()
        assertTrue(first.submit(requireNotNull(first.confirmedRequest())))

        // A fresh page on the default Core → Shielded pair.
        val other = buildViewModel()
        assertEquals(CORE to SHIELDED, other.state.from to other.state.to)
        other.onResultAcknowledged()
        assertEquals(ExternalSendStatus.Idle, other.state.status)
        assertNull(other.state.confirm)
        assertNull(other.state.maxAmount)
        assertEquals(1, service.transfers.size)

        // The same pair, but another wallet bound now.
        service.result = ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED, lowered)
        val again = buildViewModel()
        again.onSwap()
        again.onMaxClick()
        again.onContinue()
        assertTrue(again.submit(requireNotNull(again.confirmedRequest())))
        service.walletId = "wallet-b"
        again.onResultAcknowledged()
        assertNull(again.state.confirm)
        assertNull(again.state.maxAmount)
        assertEquals(2, service.transfers.size)
    }

    @Test
    fun `a failed Core fee read is retried with the Max known, until typing the Max fits at protocol 13`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        service.withdrawalFee = null // the version read fails while the Max is read
        val viewModel = buildViewModel()
        viewModel.onSwap() // Shielded → Core
        viewModel.type("1")
        assertEquals(oneDash, viewModel.state.maxSendable)
        assertNull(viewModel.state.withdrawalCoreFee)
        assertTrue(viewModel.state.insufficientBalance)

        // The balance does not change; the retry re-reads the rule (protocol 13).
        service.withdrawalFee = Dash(0L)
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertEquals(Dash(0L), viewModel.state.withdrawalCoreFee)
        assertEquals(oneDash, viewModel.state.limitFor(isMax = false))
        assertFalse(viewModel.state.insufficientBalance)
        assertTrue(viewModel.state.canContinue)
    }

    @Test
    fun `a typed Shielded to Core amount is bounded by the live Core fee rule`() {
        service.balances.getValue(SHIELDED).value = twoDash
        service.max[SHIELDED to CORE] = oneDash
        fun limitAt(fee: Dash?): Dash? {
            service.withdrawalFee = fee
            val viewModel = buildViewModel()
            viewModel.onSwap() // Shielded → Core
            viewModel.type("0.5")
            assertEquals(fee, viewModel.state.withdrawalCoreFee)
            return viewModel.state.limitFor(isMax = false)
        }
        assertEquals(oneDash, limitAt(Dash(0L)))
        assertEquals(oneDash - Dash(190L), limitAt(Dash(190L)))
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), limitAt(null))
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
}
