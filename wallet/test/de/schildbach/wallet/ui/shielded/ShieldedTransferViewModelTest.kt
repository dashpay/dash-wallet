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

package de.schildbach.wallet.ui.shielded

import android.content.Context
import de.schildbach.wallet.payments.ChainLockedCoinSelector
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.platform.sdk.L1VerificationStatus
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.ShadowSyncPhase
import de.schildbach.wallet.service.platform.sdk.ShadowSyncProgress
import de.schildbach.wallet.service.platform.sdk.ShieldFromWalletOutcome
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.bitcoinj.core.Coin
import org.bitcoinj.wallet.CoinSelector
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.NotificationService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date
import java.util.EnumSet
import org.bitcoinj.core.Address
import org.bitcoinj.params.TestNet3Params

/** A valid testnet address — the executor base58-encodes what the wallet returns. */
private const val UNSHIELD_DESTINATION_BASE58 = "ydW78zVxRgNhANX2qtG4saSCC5ejNQjw2U"

/**
 * Verifies the SdkWriteResult → UI contract of [ShieldedTransferViewModel]:
 * Broadcast → Success, NotBroadcast → NotSent (retryable), Ambiguous →
 * MayHaveGoneThrough (terminal — the UI never offers a retry), plus the
 * amount/balance/sync gating of the Continue button, the chainlocked-only
 * wallet balance wiring and the first-visit timing-sheet logic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldedTransferViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    // READY / gate-open by default so the pre-existing tests exercise their
    // own gates; the pool-readiness and funding-gate tests drive these
    // flows directly (both are observed live, not read once).
    private val poolSyncStatus = MutableStateFlow(ShieldedSyncStatus.READY)
    private val walletShieldingAvailable = MutableStateFlow(true)
    private val spendReconciling = MutableStateFlow(false)
    private val shieldedService = mockk<ShieldedBalanceService> {
        coEvery { ensureShieldedReady() } returns true
        every { observeWalletShieldingAvailable() } returns walletShieldingAvailable
        every { observeShieldedBalance() } returns flowOf(Dash.parse("15.5"))
        every { shieldedSyncStatus } returns poolSyncStatus
        every { shieldedSpendReconciling } returns spendReconciling
    }
    private val unshieldDestination =
        Address.fromBase58(TestNet3Params.get(), UNSHIELD_DESTINATION_BASE58)

    private val walletData = mockk<WalletData> {
        // total balance only feeds the "pending" explainer; the
        // transferable balance comes from the chainlocked-only selection
        every { observeTotalBalance() } returns flowOf(Coin.parseCoin("3.00"))
        every { observeBalance(any(), any()) } returns flowOf(Coin.parseCoin("3.00"))
        // The unshield destination is the UNADVERTISED (engine internal/change)
        // chain — deliberately NOT the receive address the Receive screen shows,
        // which post-cutover would be the same address a payer was handed.
        // Returns a dashj Address, which the executor base58-encodes.
        every { unadvertisedDestinationLive() } returns unshieldDestination
    }
    private val dashPayConfig = mockk<DashPayConfig> {
        coEvery { get(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN) } returns true
        coEvery { set(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN, any()) } returns Unit
    }
    private val blockchainStateProvider = mockk<BlockchainStateProvider> {
        every { observeState() } returns flowOf(blockchainState(synced = true))
    }
    private val walletUIConfig = mockk<WalletUIConfig> {
        every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns flowOf("USD")
    }
    private val exchangeRates = mockk<ExchangeRatesProvider> {
        every { observeExchangeRate(any()) } returns flowOf(null)
    }
    private val shadowVerificationStatus = MutableStateFlow(L1VerificationStatus.UNKNOWN)
    private val shadowProgress = MutableStateFlow(ShadowSyncProgress.IDLE)
    private val l1ShadowSyncService = mockk<L1ShadowSyncService> {
        every { verificationStatus } returns shadowVerificationStatus
        every { progress } returns shadowProgress
    }
    // Pre-cutover by default: a null SDK total leaves the ChainLocked-only
    // walletBalance passing through byte-identical (Bug E overlay is inert).
    private val cutoverUiDataService = mockk<CutoverUiDataService> {
        every { sdkTotalBalance } returns MutableStateFlow<Coin?>(null)
        every { sdkConfirmedBalance } returns MutableStateFlow<Coin?>(null)
        // The EXPLICIT cutover gate (was inferred from sdkTotalBalance != null).
        every { cutoverActive } returns MutableStateFlow(false)
    }

    private fun blockchainState(
        synced: Boolean,
        bestChainHeight: Int = 1_000,
        chainlockHeight: Int = 990,
        // a mid-sync wallet's chain tip is in the past; a synced one is current
        bestChainDate: Date = if (synced) Date() else Date(System.currentTimeMillis() - 2 * 60 * 60 * 1000L),
        percentageSync: Int = if (synced) 100 else 42,
        replaying: Boolean = false,
        impediments: EnumSet<BlockchainState.Impediment> =
            EnumSet.noneOf(BlockchainState.Impediment::class.java)
    ) = BlockchainState(
        bestChainDate,
        bestChainHeight,
        replaying,
        impediments,
        chainlockHeight,
        chainlockHeight,
        percentageSync
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * A real app-scoped [ShieldedTransferExecutor] over the mocks — the
     * ViewModel only mirrors its state, so the submit tests exercise the
     * genuine wiring. Foreground + transfer-screen-visible: the executor
     * announces nothing, the screen state machine is what's under test.
     */
    private fun executor(): ShieldedTransferExecutor =
        ShieldedTransferExecutor(
            shieldedService,
            walletData,
            mockk<NotificationService>(relaxUnitFun = true),
            mockk<Context> { every { getString(any()) } returns "" },
            CoroutineScope(dispatcher)
        ).apply {
            ioDispatcher = dispatcher
            isAppInForeground = { true }
            transferUiVisible = true
            moreScreenIntent = { null }
        }

    private fun viewModel(
        transferExecutor: ShieldedTransferExecutor = executor()
    ): ShieldedTransferViewModel =
        ShieldedTransferViewModel(
            shieldedService,
            walletData,
            dashPayConfig,
            blockchainStateProvider,
            walletUIConfig,
            exchangeRates,
            l1ShadowSyncService,
            cutoverUiDataService,
            transferExecutor
        )

    private fun ShieldedTransferViewModel.typeAmountAndConfirm(amount: String = "1") {
        amount.forEach { onKeyInput(it.toString()) }
        onContinue()
        onConfirm(uiState.value.amount)
    }

    @Test
    fun continueGating_amountAndBalance() = runTest(dispatcher) {
        val vm = viewModel()

        // zero amount — blocked
        assertFalse(vm.uiState.value.canContinue)

        // 1 DASH of a 3 DASH wallet balance — allowed
        vm.onKeyInput("1")
        assertTrue(vm.uiState.value.canContinue)

        // 100 DASH — insufficient funds, blocked, flagged
        vm.onKeyInput("0")
        vm.onKeyInput("0")
        assertTrue(vm.uiState.value.insufficientFunds)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun swapDirection_switchesAvailableBalance() = runTest(dispatcher) {
        val vm = viewModel()
        assertEquals(Dash.parse("3.00"), vm.uiState.value.availableBalance)

        vm.onSwapDirection()
        assertEquals(ShieldedTransferDirection.FromShielded, vm.uiState.value.direction)
        assertEquals(Dash.parse("15.5"), vm.uiState.value.availableBalance)
    }

    @Test
    fun toShielded_usesShieldFromWallet_andMapsToSuccess() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED)
        val vm = viewModel()

        vm.typeAmountAndConfirm()

        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        // "Dash Wallet → Shielded" spends the L1 balance via the asset-lock
        // pipeline — never the credits-based Type 15.
        io.mockk.coVerify { shieldedService.shieldFromWallet(Dash.parse("1")) }
        io.mockk.coVerify(exactly = 0) { shieldedService.shieldFromCredits(any()) }
    }

    @Test
    fun toShielded_lockPendingRetry_mapsToTerminalLockedPendingShield() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.SHIELD_PENDING_RETRY)
        val vm = viewModel()

        vm.typeAmountAndConfirm()

        val state = vm.uiState.value
        assertEquals(ShieldedSubmitState.LockedPendingShield, state.submitState)
        // terminal: the L1 lock is out, so no manual retry is ever offered
        assertFalse(state.canContinue)
        vm.onKeyInput("9")
        assertEquals("1", vm.uiState.value.amountText)
    }

    @Test
    fun notBroadcast_mapsToNotSent_andAllowsRetry() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns
            SdkWriteResult.NotBroadcast("preflight failed")
        val vm = viewModel()

        vm.typeAmountAndConfirm()

        val state = vm.uiState.value
        assertTrue(state.submitState is ShieldedSubmitState.NotSent)
        // NotBroadcast is provably pre-broadcast: retry stays available
        assertTrue(state.canContinue)
    }

    @Test
    fun ambiguous_mapsToTerminalMayHaveGoneThrough() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns
            SdkWriteResult.Ambiguous(RuntimeException("timeout"))
        val vm = viewModel()

        vm.typeAmountAndConfirm()

        val state = vm.uiState.value
        assertEquals(ShieldedSubmitState.MayHaveGoneThrough, state.submitState)
        // terminal: no retry — Continue is blocked and keypad input is ignored
        assertFalse(state.canContinue)
        vm.onKeyInput("9")
        assertEquals("1", vm.uiState.value.amountText)
    }

    // ── App-scoped execution: re-attach, dismissal, no re-submit ────────

    @Test
    fun recreatedViewModel_reattachesToInFlightOp_andCanNeverResubmit() = runTest(dispatcher) {
        val gate = CompletableDeferred<SdkWriteResult<ShieldFromWalletOutcome>>()
        coEvery { shieldedService.shieldFromWallet(any()) } coAnswers { gate.await() }
        val transferExecutor = executor()

        val vm1 = viewModel(transferExecutor)
        vm1.typeAmountAndConfirm()
        assertEquals(ShieldedSubmitState.Proving, vm1.uiState.value.submitState)

        // The screen (and its ViewModel) dies mid-proof; a recreated one
        // re-attaches to the SAME in-flight state — the proving UI shows
        // again instead of a blank submittable form.
        val vm2 = viewModel(transferExecutor)
        assertEquals(ShieldedSubmitState.Proving, vm2.uiState.value.submitState)
        assertTrue(vm2.uiState.value.transferInFlight)
        assertFalse(vm2.uiState.value.canContinue)

        // Even a full user gesture sequence on the recreated screen must
        // not spend again while the op is in flight (funds safety).
        vm2.typeAmountAndConfirm()
        // …nor may a fresh screen entry drop the in-flight op
        vm2.reset()
        assertEquals(ShieldedSubmitState.Proving, vm2.uiState.value.submitState)

        gate.complete(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
        assertEquals(ShieldedSubmitState.Success, vm2.uiState.value.submitState)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(any()) }
    }

    @Test
    fun dismissProving_hidesTheDialogOnly_untilTheOpFinishes() = runTest(dispatcher) {
        val gate = CompletableDeferred<SdkWriteResult<ShieldFromWalletOutcome>>()
        coEvery { shieldedService.shieldFromWallet(any()) } coAnswers { gate.await() }
        val vm = viewModel()

        vm.typeAmountAndConfirm()
        assertEquals(ShieldedSubmitState.Proving, vm.uiState.value.submitState)
        assertFalse(vm.uiState.value.provingDismissed)

        // Dismiss hides the modal; the spend keeps running and the screen
        // stays in the in-flight state (Continue is the in-progress button).
        vm.onDismissProving()
        assertTrue(vm.uiState.value.provingDismissed)
        assertEquals(ShieldedSubmitState.Proving, vm.uiState.value.submitState)
        assertFalse(vm.uiState.value.canContinue)

        // The dismissal is per-operation: it resets once the op finishes.
        gate.complete(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        assertFalse(vm.uiState.value.provingDismissed)
    }

    @Test
    fun dismissProving_isIgnoredWhileNothingIsInFlight() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onDismissProving()
        assertFalse(vm.uiState.value.provingDismissed)
    }

    // The stall watchdog: a wedged spend (uncancellable native frame)
    // surfaces as Stalled after the threshold, and the screen treats it
    // as in-flight — Continue stays locked (a retry could double-submit
    // once the wedge clears), and only a real terminal outcome unlocks.
    @Test
    fun stalled_keepsContinueLocked_untilATerminalResultSupersedes() = runTest(dispatcher) {
        val gate = CompletableDeferred<SdkWriteResult<ShieldFromWalletOutcome>>()
        coEvery { shieldedService.shieldFromWallet(any()) } coAnswers { gate.await() }
        val vm = viewModel()

        vm.typeAmountAndConfirm()
        assertEquals(ShieldedSubmitState.Proving, vm.uiState.value.submitState)

        advanceTimeBy(ShieldedTransferExecutor.STALL_TIMEOUT_MS)
        runCurrent()
        assertEquals(ShieldedSubmitState.Stalled(), vm.uiState.value.submitState)
        // funds safety: amount + gates are all green, only Stalled blocks
        assertFalse(vm.uiState.value.canContinue)

        // dismissing the stalled overlay must not unlock the screen —
        // the state only flips to acknowledged and stays non-resubmittable
        vm.onResultHandled()
        assertEquals(
            ShieldedSubmitState.Stalled(acknowledged = true),
            vm.uiState.value.submitState
        )
        assertFalse(vm.uiState.value.canContinue)

        // the wedged spend finally returns: its real outcome supersedes
        gate.complete(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(any()) }
    }

    // The background status toast must freeze while a modal overlay is up
    // or a submit is in flight (live feedback: the "Verifying your
    // balance…" line kept updating behind the proving dialog).
    @Test
    fun blockedToast_suppressedWhileModalOrInFlight() {
        // FUNDING_PENDING blocked reason present throughout
        val blocked = ShieldedTransferUIState(
            ready = true,
            readyCheckDone = true,
            chainSynced = true,
            shieldedSyncStatus = ShieldedSyncStatus.READY,
            walletShieldingAvailable = false
        )
        assertEquals(ShieldedBlockedReason.FUNDING_PENDING, blocked.blockedReason)

        // idle form → the toast may show
        assertFalse(blocked.blockedToastSuppressed)
        // …and an inline retryable error keeps it visible too
        assertFalse(blocked.copy(submitState = ShieldedSubmitState.NotSent("x")).blockedToastSuppressed)

        // proving — dialog up OR dismissed — suppresses it
        assertTrue(blocked.copy(submitState = ShieldedSubmitState.Proving).blockedToastSuppressed)
        assertTrue(
            blocked.copy(submitState = ShieldedSubmitState.Proving, provingDismissed = true)
                .blockedToastSuppressed
        )

        // any other modal overlay suppresses it as well
        assertTrue(blocked.copy(showConfirm = true).blockedToastSuppressed)
        assertTrue(blocked.copy(showTimingInfo = true).blockedToastSuppressed)
        assertTrue(blocked.copy(submitState = ShieldedSubmitState.Success).blockedToastSuppressed)
        assertTrue(
            blocked.copy(submitState = ShieldedSubmitState.MayHaveGoneThrough).blockedToastSuppressed
        )
        assertTrue(
            blocked.copy(submitState = ShieldedSubmitState.LockedPendingShield).blockedToastSuppressed
        )
    }

    @Test
    fun walletShieldingUnavailable_blocksToShielded_butNotFromShielded() = runTest(dispatcher) {
        walletShieldingAvailable.value = false
        val vm = viewModel()

        vm.onKeyInput("1")
        // The L1 funding gate is closed: Dash Wallet → Shielded is blocked…
        assertFalse(vm.uiState.value.canContinue)

        // …but Shielded → Dash Wallet does not need the gate.
        vm.onSwapDirection()
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun walletShieldingBecomingAvailable_unblocksLive_withoutReentry() = runTest(dispatcher) {
        // Screen opened while the shadow-sync verification is still pending:
        // the funding gate is closed, so the "Verifying your balance…"
        // toast (FUNDING_PENDING) shows and Dash Wallet → Shielded is blocked.
        walletShieldingAvailable.value = false
        val vm = viewModel()

        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.walletShieldingAvailable)
        assertEquals(ShieldedBlockedReason.FUNDING_PENDING, vm.uiState.value.blockedReason)
        assertFalse(vm.uiState.value.canContinue)

        // The harness reaches a fresh parity MATCH while the screen is still
        // open (UIState was already collected once above). The gate must
        // re-open by itself — proving the field is OBSERVED, not a one-shot
        // snapshot read at init (the live bug: it stayed stuck until re-entry).
        walletShieldingAvailable.value = true
        assertTrue(vm.uiState.value.walletShieldingAvailable)
        assertNull(vm.uiState.value.blockedReason)
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun fromShielded_usesWithdrawToCore_withFreshAddress() = runTest(dispatcher) {
        coEvery { shieldedService.withdrawToCore(any(), any()) } returns SdkWriteResult.Broadcast(Unit)
        val vm = viewModel()

        vm.onSwapDirection()
        vm.typeAmountAndConfirm()

        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        io.mockk.coVerify {
            shieldedService.withdrawToCore(UNSHIELD_DESTINATION_BASE58, Dash.parse("1"))
        }
    }

    @Test
    fun freshAddressFailure_isNotSent_notAmbiguous() = runTest(dispatcher) {
        every { walletData.unadvertisedDestinationLive() } throws IllegalStateException("wallet locked")
        val vm = viewModel()

        vm.onSwapDirection()
        vm.typeAmountAndConfirm()

        // pre-broadcast failure must surface as NotSent (retry-safe), never Ambiguous
        assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
    }

    /**
     * The shielded note-selection rejection as the service surfaces it:
     * classified NotBroadcast with the original error (carrying the exact
     * available/required credits) as the cause.
     */
    private fun insufficientShieldedResult(availableCredits: Long, requiredCredits: Long) =
        SdkWriteResult.NotBroadcast(
            "pre-broadcast shielded note-selection failure",
            RuntimeException(
                "shielded withdraw failed: Insufficient shielded balance: " +
                    "available $availableCredits, required $requiredCredits"
            )
        )

    /**
     * thepastaclaw (S1): while a shielded spend reconciles the note store can still count
     * its reserved inputs, so Max from the pool is unavailable (the External Send rule,
     * `sendableShieldedBalance`); once it settles Max fills in the balance again.
     */
    @Test
    fun maxFromShielded_isUnavailableWhileASpendReconciles() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onSwapDirection()
        spendReconciling.value = true

        vm.onMaxClick()
        assertFalse(vm.uiState.value.maxSelected)
        assertEquals("0", vm.uiState.value.amountText)

        spendReconciling.value = false
        vm.onMaxClick()
        assertTrue(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("15.5"), vm.uiState.value.amount)
    }

    /**
     * thepastaclaw (#1724): a Max selected while READY stayed continuable when a reconciliation
     * started afterwards, with [ShieldedTransferUIState.amount] still resolving to the raw pool
     * balance. The active proposal is gated live: not continuable while reconciling (Continue
     * opens no confirm sheet), continuable again once it settles.
     */
    @Test
    fun maxFromShielded_selectedWhileReady_cannotContinueOnceASpendReconciles() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onSwapDirection()
        vm.onMaxClick()
        assertTrue(vm.uiState.value.maxSelected)
        assertTrue(vm.uiState.value.canContinue)

        spendReconciling.value = true
        assertTrue("the selection itself is kept", vm.uiState.value.maxSelected)
        assertFalse(vm.uiState.value.sourceBalanceSendable)
        assertFalse(vm.uiState.value.canContinue)
        vm.onContinue()
        assertFalse("the raw balance is not offered for confirmation", vm.uiState.value.showConfirm)

        spendReconciling.value = false
        assertTrue(vm.uiState.value.canContinue)
        vm.onContinue()
        assertTrue(vm.uiState.value.showConfirm)
    }

    /** The External Send rule: an unknown shielded balance blocks a typed amount from the pool too. */
    @Test
    fun typedAmountFromShielded_cannotContinueWhileASpendReconciles() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onSwapDirection()
        vm.onKeyInput("1")
        assertTrue(vm.uiState.value.canContinue)

        spendReconciling.value = true
        assertFalse(vm.uiState.value.canContinue)

        spendReconciling.value = false
        assertTrue(vm.uiState.value.canContinue)
    }

    /**
     * thepastaclaw (#1724): a confirm sheet opened while the pool was sendable kept an enabled
     * Confirm after a reconciliation started, and [ShieldedTransferViewModel.onConfirm] checked
     * only `canSubmit`. The captured amount is still not re-validated, but nothing is submitted
     * while the shielded inputs are unknown; once the reconciliation settles the same captured
     * amount submits.
     */
    @Test
    fun maxFromShielded_confirmSheetOpenWhenASpendStartsReconciling_doesNotSubmitUntilItSettles() =
        runTest(dispatcher) {
            coEvery { shieldedService.withdrawToCore(any(), any()) } returns SdkWriteResult.Broadcast(Unit)
            val vm = viewModel()
            vm.onSwapDirection()
            vm.onMaxClick()
            vm.onContinue()
            assertTrue(vm.uiState.value.showConfirm)
            val captured = vm.uiState.value.amount

            spendReconciling.value = true
            vm.onConfirm(captured)
            coVerify(exactly = 0) { shieldedService.withdrawToCore(any(), any()) }
            assertEquals(ShieldedSubmitState.Idle, vm.uiState.value.submitState)
            assertFalse("the refused sheet closes back to the editor", vm.uiState.value.showConfirm)
            assertTrue("the Max selection itself is kept", vm.uiState.value.maxSelected)
            vm.onConfirm(captured) // a stale second Confirm with no sheet does nothing
            coVerify(exactly = 0) { shieldedService.withdrawToCore(any(), any()) }

            spendReconciling.value = false
            vm.onContinue()
            assertTrue(vm.uiState.value.showConfirm)
            vm.onConfirm(captured)
            coVerify(exactly = 1) { shieldedService.withdrawToCore(UNSHIELD_DESTINATION_BASE58, Dash.parse("15.5")) }
            assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        }

    @Test
    fun typedAmountFromShielded_confirmSheetOpenWhenASpendStartsReconciling_doesNotSubmit() = runTest(dispatcher) {
        coEvery { shieldedService.withdrawToCore(any(), any()) } returns SdkWriteResult.Broadcast(Unit)
        val vm = viewModel()
        vm.onSwapDirection()
        vm.onKeyInput("1")
        vm.onContinue()
        val captured = vm.uiState.value.amount

        spendReconciling.value = true
        vm.onConfirm(captured)
        coVerify(exactly = 0) { shieldedService.withdrawToCore(any(), any()) }
        assertFalse(vm.uiState.value.showConfirm)

        spendReconciling.value = false
        vm.onContinue()
        vm.onConfirm(captured)
        coVerify(exactly = 1) { shieldedService.withdrawToCore(UNSHIELD_DESTINATION_BASE58, Dash.parse("1")) }
    }

    @Test
    fun toShielded_confirm_isNotGatedByAShieldedReconciliation() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns
            SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED)
        val vm = viewModel()
        vm.onKeyInput("1")
        vm.onContinue()
        spendReconciling.value = true
        vm.onConfirm(vm.uiState.value.amount)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(Dash.parse("1")) }
    }

    @Test
    fun typedAmountToShielded_isNotGatedByAShieldedReconciliation() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onKeyInput("1")
        spendReconciling.value = true
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun maxToShielded_isNotGatedByAShieldedReconciliation() = runTest(dispatcher) {
        val vm = viewModel()
        spendReconciling.value = true
        vm.onMaxClick()
        assertTrue(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxFromShielded_confirm_isMaxSpend_executorRetriesFeeAdjusted() = runTest(dispatcher) {
        // Confirming exactly the available shielded balance (the Max tap)
        // must thread isMaxSpend = true: the fee-deficit failure then gets
        // ONE adjusted retry instead of dead-ending the Max flow.
        coEvery { shieldedService.withdrawToCore(any(), any()) } returnsMany
            listOf(
                // 15.5 DASH = 1_550_000_000_000 credits; fee deficit 275_190_400
                insufficientShieldedResult(1_550_000_000_000L, 1_550_275_190_400L),
                SdkWriteResult.Broadcast(Unit)
            )
        val vm = viewModel()

        vm.onSwapDirection()
        vm.onMaxClick()
        vm.onContinue()
        vm.onConfirm(vm.uiState.value.amount)

        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        // first the full balance, then the deficit-adjusted amount floored
        // to a whole duff (1_549_724_809_600 credits → 1_549_724_809 duffs)
        coVerifyOrder {
            shieldedService.withdrawToCore(any(), Dash.parse("15.5"))
            shieldedService.withdrawToCore(any(), Dash(1_549_724_809L))
        }
        coVerify(exactly = 2) { shieldedService.withdrawToCore(any(), any()) }
    }

    @Test
    fun nonMaxFromShielded_confirm_isNotMaxSpend_noFeeAdjustedRetry() = runTest(dispatcher) {
        coEvery { shieldedService.withdrawToCore(any(), any()) } returns
            insufficientShieldedResult(1_550_000_000_000L, 1_550_275_190_400L)
        val vm = viewModel()

        vm.onSwapDirection()
        vm.typeAmountAndConfirm() // 1 DASH ≠ the 15.5 available balance

        // a typed (non-Max) amount never auto-adjusts: single attempt, NotSent
        assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
        coVerify(exactly = 1) { shieldedService.withdrawToCore(any(), any()) }
    }

    /**
     * The asset-lock coin-selection rejection as the service surfaces it:
     * classified NotBroadcast with the original error (whose `required`
     * figure excludes the L1 fee — no deficit to parse) as the cause.
     */
    private fun assetLockShortResult() = SdkWriteResult.NotBroadcast(
        "pre-broadcast asset-lock coin-selection failure",
        RuntimeException(
            "shielded fund-from-asset-lock failed: asset lock coin selection is short: " +
                "available 58999510 duffs, required 58999510 duffs"
        )
    )

    @Test
    fun maxToShielded_confirm_isMaxSpend_executorRetriesFeeReserved() = runTest(dispatcher) {
        // Confirming exactly the available wallet balance (the Max tap)
        // must thread isMaxSpend = true in the ToShielded direction too:
        // the asset-lock fee shortfall then gets ONE reserve-adjusted
        // retry instead of dead-ending the Max flow.
        coEvery { shieldedService.shieldFromWallet(any()) } returnsMany
            listOf(assetLockShortResult(), SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
        every { walletData.spendableUtxoCount() } returns 4
        val vm = viewModel()

        vm.onMaxClick()
        vm.onContinue()
        vm.onConfirm(vm.uiState.value.amount)

        assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
        // first the full 3.00 DASH balance, then minus the estimated
        // reserve for 4 UTXOs: the fee of (4 × 148 + 300) × 2 = 1784 bytes at
        // 100 duffs per byte, 178_400 duffs → 300_000_000 − 178_400 = 299_821_600
        coVerifyOrder {
            shieldedService.shieldFromWallet(Dash.parse("3.00"))
            shieldedService.shieldFromWallet(Dash(299_821_600L))
        }
        coVerify(exactly = 2) { shieldedService.shieldFromWallet(any()) }
    }

    @Test
    fun nonMaxToShielded_confirm_isNotMaxSpend_noFeeReservedRetry() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns assetLockShortResult()
        val vm = viewModel()

        vm.typeAmountAndConfirm() // 1 DASH ≠ the 3.00 available balance

        // a typed (non-Max) amount never auto-adjusts: single attempt, NotSent
        assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(any()) }
    }

    @Test
    fun maxClick_fiatMode_showsTwoDecimalsAndTypingClearsMaxSelected() = runTest(dispatcher) {
        // MO-1111 review round (HashEngineering): a fiat-mode Max tap must show 2 decimals
        // like the rest of the app, not raw conversion precision (previously "$1.065892"),
        // and typing afterwards must clear maxSelected.
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "100.0099"))
        val vm = viewModel()

        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()

        // 3.00 DASH (the mocked wallet balance) @ $100.0099 = $300.0297 exactly
        assertEquals("300.03", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
        assertFalse(vm.uiState.value.insufficientFunds)

        // "back" actually edits the text ("300.03" -> "300.0"): a genuine edit must clear
        // the Max intent.
        vm.onKeyInput("back")
        assertEquals("300.0", vm.uiState.value.amountText)
        assertFalse(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxClick_fiatMode_rejectedKeypressDoesNotClearMaxSelected() = runTest(dispatcher) {
        // Pre-review round 8: the fiat text is already at the 2-decimal cap right after Max,
        // so the very next digit is rejected by processAmountKeyInput (text unchanged) — that
        // no-op must not clear maxSelected, or the Continue button would falsely disable
        // (amount would re-derive from the rounded text instead of staying pinned to the
        // balance) with no visible change on screen to explain why.
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "100.0099"))
        val vm = viewModel()

        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("300.03", vm.uiState.value.amountText)

        vm.onKeyInput("1")

        // rejected: text unchanged, so the Max intent (and the pinned amount) must survive
        assertEquals("300.03", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
        assertFalse(vm.uiState.value.insufficientFunds)
    }

    @Test
    fun maxClick_thenCurrencyToggle_beforeRateArrives_leavesModeAndMaxIntentUnchanged() = runTest(dispatcher) {
        // thepastaclaw (PR #1654, round at 4f0c7739d): Max in Dash mode, then a currency toggle
        // before the exchange-rate flow has emitted, must not write "0" into amountText while
        // keeping maxSelected set (that let canContinue go true with a zero-looking field once
        // the rate arrived). onCurrencySelected's early return on a missing rate (matching
        // onMaxClick's) already covers this; a delayed-rate flow pins it down.
        val rateFlow = MutableSharedFlow<ExchangeRate?>()
        every { exchangeRates.observeExchangeRate(any()) } returns rateFlow
        val vm = viewModel()

        vm.onMaxClick() // dash mode: no rate needed
        assertEquals("3", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)

        vm.onCurrencySelected(dashMode = false) // rate not emitted yet

        assertTrue(vm.uiState.value.dashMode)
        assertEquals("3", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)

        rateFlow.emit(ExchangeRate("USD", "100.0099"))
        vm.onCurrencySelected(dashMode = false) // retry now that the rate is known

        assertFalse(vm.uiState.value.dashMode)
        assertEquals("300.03", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
    }

    @Test
    fun currencyToggle_dashToFiatAndBack_pinsExactAmountAcrossRounding() = runTest(dispatcher) {
        // A currency toggle must not change what gets spent. The fiat text it writes is rounded
        // to 2 decimals like the rest of the app, so `amount` stays pinned to the exact value
        // that was on screen before the toggle (pinnedAmount) instead of re-parsing the rounded
        // text: 1 DASH at $232.745151/DASH shows "232.75" but must still spend exactly 1 DASH,
        // and toggling back to DASH must show the exact pinned amount, not a re-derived one.
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "232.745151"))
        val vm = viewModel()

        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)

        assertEquals("232.75", vm.uiState.value.amountText)
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)

        vm.onCurrencySelected(dashMode = true)

        assertEquals("1", vm.uiState.value.amountText)
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)
    }

    @Test
    fun currencyToggle_thenTyping_clearsPinnedAmountAndParsesTypedFiatNormally() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "232.745151"))
        val vm = viewModel()

        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)
        assertEquals("232.75", vm.uiState.value.amountText)

        vm.onKeyInput("back") // a genuine edit ("232.75" -> "232.7") must clear the pinned amount

        assertEquals("232.7", vm.uiState.value.amountText)
        assertNull(vm.uiState.value.pinnedAmount)
        val rate = Fiat.parseFiat("USD", "232.745151")
        assertEquals(Fiat.parseFiat("USD", "232.7").toDashAt(rate), vm.uiState.value.amount)
    }

    @Test
    fun currencyToggle_rateUnavailable_leavesModeAndTextUnchanged() = runTest(dispatcher) {
        // No exchange rate known (the default fixture): toggling into fiat must leave the mode
        // and text untouched, matching onMaxClick's early return, instead of landing on "0".
        val vm = viewModel()

        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)

        assertTrue(vm.uiState.value.dashMode)
        assertEquals("1", vm.uiState.value.amountText)
    }

    @Test
    fun currencyToggle_thenSwapDirection_preservesExactPinnedAmount() = runTest(dispatcher) {
        // pinnedAmount must survive a direction swap exactly like a plain typed amountText
        // already does, or the rounded 2-decimal fiat text gets reparsed on the new direction
        // and silently drifts the spent amount (1 DASH at $232.745151 -> "232.75" -> swap ->
        // reparsing "232.75" would land ~1.00002 DASH instead of exactly 1).
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "232.745151"))
        val vm = viewModel()

        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)
        assertEquals("232.75", vm.uiState.value.amountText)

        vm.onSwapDirection()

        assertFalse(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)
    }

    @Test
    fun maxClick_thenCurrencyToggle_thenSwapDirection_pinsExactMaxAmount() = runTest(dispatcher) {
        // maxSelected must not survive a swap (Max of one side's balance must not silently
        // become Max of the other side's), but the amount it resolved to must: a toggle taken
        // while maxSelected was set rounds the fiat text to 2 decimals ("300.03" for 3.00 DASH
        // at $100.0099), so clearing maxSelected on swap without pinning that exact amount would
        // leave the rounded text to be reparsed under the NEW direction's rate/balance context,
        // silently drifting the spent amount (CodeRabbit finding on 8a5369b54).
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "100.0099"))
        val vm = viewModel()

        vm.onMaxClick() // 3.00 DASH wallet balance
        vm.onCurrencySelected(dashMode = false)
        assertEquals("300.03", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.maxSelected)

        vm.onSwapDirection()

        assertFalse(vm.uiState.value.maxSelected)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.pinnedAmount)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
    }

    // ── Round 12 (thepastaclaw, finding 1): the primary field must not lag a live balance
    // change while Max is selected — amountText only ever got written once, by onMaxClick
    // itself, so a balance update after Max left it showing the OLD figure while amount (and
    // the confirm sheet) already tracked the new one. ───────────────────────────────────────

    @Test
    fun maxSelected_toShielded_dashMode_reRendersPrimaryTextOnLiveBalanceIncrease() = runTest(dispatcher) {
        val walletBalanceFlow = MutableStateFlow(Coin.parseCoin("3.00"))
        every { walletData.observeBalance(any(), any()) } returns walletBalanceFlow
        val vm = viewModel()

        vm.onMaxClick()
        assertEquals("3", vm.uiState.value.amountText)

        walletBalanceFlow.value = Coin.parseCoin("4.00")

        assertEquals("4", vm.uiState.value.amountText)
        assertEquals(Dash.parse("4.00"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.maxSelected)

        // a keypress afterwards edits the now-current text normally
        vm.onKeyInput("9")
        assertEquals("49", vm.uiState.value.amountText)
        assertFalse(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxSelected_toShielded_fiatMode_reRendersPrimaryTextOnLiveBalanceIncrease() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "200.00"))
        val walletBalanceFlow = MutableStateFlow(Coin.parseCoin("3.00"))
        every { walletData.observeBalance(any(), any()) } returns walletBalanceFlow
        val vm = viewModel()

        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("600.00", vm.uiState.value.amountText)

        walletBalanceFlow.value = Coin.parseCoin("4.00")

        assertEquals("800.00", vm.uiState.value.amountText)
        assertEquals(Dash.parse("4.00"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.maxSelected)

        // the field is already at the 2-decimal cap, so a digit press is rejected (no-op) and
        // must not clear Max — "back" is what actually edits it
        vm.onKeyInput("back")
        assertEquals("800.0", vm.uiState.value.amountText)
        assertFalse(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxSelected_fromShielded_dashMode_reRendersPrimaryTextOnLiveBalanceIncrease() = runTest(dispatcher) {
        val shieldedBalanceFlow = MutableStateFlow(Dash.parse("3.00"))
        every { shieldedService.observeShieldedBalance() } returns shieldedBalanceFlow
        val vm = viewModel()

        vm.onSwapDirection()
        vm.onMaxClick()
        assertEquals("3", vm.uiState.value.amountText)

        shieldedBalanceFlow.value = Dash.parse("4.00")

        assertEquals("4", vm.uiState.value.amountText)
        assertEquals(Dash.parse("4.00"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.maxSelected)

        vm.onKeyInput("9")
        assertEquals("49", vm.uiState.value.amountText)
        assertFalse(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxSelected_fromShielded_fiatMode_reRendersPrimaryTextOnLiveBalanceIncrease() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "200.00"))
        val shieldedBalanceFlow = MutableStateFlow(Dash.parse("3.00"))
        every { shieldedService.observeShieldedBalance() } returns shieldedBalanceFlow
        val vm = viewModel()

        vm.onSwapDirection()
        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("600.00", vm.uiState.value.amountText)

        shieldedBalanceFlow.value = Dash.parse("4.00")

        assertEquals("800.00", vm.uiState.value.amountText)
        assertEquals(Dash.parse("4.00"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.maxSelected)

        vm.onKeyInput("back")
        assertEquals("800.0", vm.uiState.value.amountText)
        assertFalse(vm.uiState.value.maxSelected)
    }

    @Test
    fun maxSelected_fiatMode_reRendersPrimaryTextOnRateUpdate() = runTest(dispatcher) {
        // Round 12b: a rate tick while Max is selected in fiat mode needs the same refresh as a
        // balance tick — the exchange-rate observer only did copy(rate = ...), so amountText kept
        // showing the OLD rate's fiat text while `amount` (the live Dash balance) and the
        // secondary line were already current (the same mismatch class as finding 1).
        val rateFlow = MutableStateFlow<ExchangeRate?>(ExchangeRate("USD", "100.00"))
        every { exchangeRates.observeExchangeRate(any()) } returns rateFlow
        val vm = viewModel()

        vm.onCurrencySelected(dashMode = false)
        vm.onMaxClick()
        assertEquals("300.00", vm.uiState.value.amountText) // 3.00 DASH @ $100.00

        rateFlow.value = ExchangeRate("USD", "200.00")

        assertEquals("600.00", vm.uiState.value.amountText)
        assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.maxSelected)
    }

    @Test
    fun typedFiatAmountTooLargeToHold_isNoAmount() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "100"))
        val vm = viewModel()
        vm.onCurrencySelected(dashMode = false)
        // More units than a Long holds: it wrapped to 0.00004483 DASH.
        "184467440737.10".forEach { vm.onKeyInput(it.toString()) }
        assertEquals("184467440737.10", vm.uiState.value.amountText)
        assertEquals(Dash.ZERO, vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun typedFiatAmount_isNoAmount_atARateTooLargeToHold() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "184467440737.09551617"))
        val vm = viewModel()
        vm.onCurrencySelected(dashMode = false)
        "0.01".forEach { vm.onKeyInput(it.toString()) } // the rate wrapped to 0.00000001
        assertEquals(Dash.ZERO, vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun pinnedAmount_fiatMode_reRendersPrimaryTextOnRateUpdate() = runTest(dispatcher) {
        val rateFlow = MutableStateFlow<ExchangeRate?>(ExchangeRate("USD", "100.00"))
        every { exchangeRates.observeExchangeRate(any()) } returns rateFlow
        val vm = viewModel()
        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)
        assertEquals("100.00", vm.uiState.value.amountText)

        rateFlow.value = ExchangeRate("USD", "50.00")
        assertEquals("50.00", vm.uiState.value.amountText)
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)
        assertTrue(vm.uiState.value.canContinue)

        rateFlow.value = ExchangeRate("USD", "0") // no usable fiat value
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun pinnedAmount_cannotContinue_whileTheRateIsOfThePreviousCurrency() = runTest(dispatcher) {
        val currency = MutableStateFlow("USD")
        every { walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY) } returns currency
        val eurRate = MutableSharedFlow<ExchangeRate?>()
        every { exchangeRates.observeExchangeRate("USD") } returns flowOf(ExchangeRate("USD", "100.00"))
        every { exchangeRates.observeExchangeRate("EUR") } returns eurRate
        val vm = viewModel()
        vm.onKeyInput("1")
        vm.onCurrencySelected(dashMode = false)
        assertTrue(vm.uiState.value.canContinue)

        currency.value = "EUR" // "100.00" is still the USD number
        assertFalse(vm.uiState.value.canContinue)

        eurRate.emit(ExchangeRate("EUR", "90.00"))
        assertEquals("90.00", vm.uiState.value.amountText)
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun amountWithNoFiatValue_isNotSwitchedToFiat_andBlocksContinueThere() = runTest(dispatcher) {
        // One DASH has a fiat value at the first rate, 3 DASH do not; the others are no usable rate.
        listOf("90000000000", "0", "-30").forEach { unusable ->
            val rateFlow = MutableStateFlow<ExchangeRate?>(ExchangeRate("USD", unusable))
            every { exchangeRates.observeExchangeRate(any()) } returns rateFlow
            val vm = viewModel()
            vm.onMaxClick()
            vm.onCurrencySelected(dashMode = false)
            assertTrue("$unusable", vm.uiState.value.dashMode)
            assertTrue(vm.uiState.value.canContinue)

            rateFlow.value = ExchangeRate("USD", "100.00")
            vm.onCurrencySelected(dashMode = false)
            assertTrue(vm.uiState.value.canContinue)
            rateFlow.value = ExchangeRate("USD", unusable)
            assertFalse("$unusable", vm.uiState.value.canContinue)

            vm.onCurrencySelected(dashMode = true)
            assertEquals(Dash.parse("3.00"), vm.uiState.value.amount)
            assertTrue(vm.uiState.value.canContinue)
        }
    }

    // ── Round 12 (thepastaclaw, finding 3): captured-before-authentication contract exercised
    // through the real ViewModel/executor wiring, not just the pure seam — a Max capture must
    // reach the service as the EXACT captured amount even though the live balance (and the
    // re-rendered primary field) already moved on by the time onConfirm is called. ─────────────

    @Test
    fun maxToShielded_balanceMovesAfterCapture_submitsCapturedAmount_feeOnlyShortfallStillRetriesOnce() =
        runTest(dispatcher) {
            coEvery { shieldedService.shieldFromWallet(any()) } returnsMany
                listOf(assetLockShortResult(), SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
            every { walletData.spendableUtxoCount() } returns 4
            val walletBalanceFlow = MutableStateFlow(Coin.parseCoin("3.00"))
            every { walletData.observeBalance(any(), any()) } returns walletBalanceFlow
            val vm = viewModel()

            vm.onMaxClick()
            val captured = vm.uiState.value.amount // 3.00 DASH, resolved before the balance moves

            // the live balance moves (e.g. during a PIN/biometric wait) — the primary field and
            // `amount` both now track 4.00, but `captured` was already resolved above
            walletBalanceFlow.value = Coin.parseCoin("4.00")
            vm.onContinue()
            vm.onConfirm(captured)

            assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
            coVerifyOrder {
                shieldedService.shieldFromWallet(Dash.parse("3.00"))
                shieldedService.shieldFromWallet(Dash(299_821_600L))
            }
            coVerify(exactly = 2) { shieldedService.shieldFromWallet(any()) }
        }

    // ── Round 12 (thepastaclaw, finding 2): a manually typed amount that happens to equal the
    // available balance is a REGULAR spend (gate decision 4: isMaxSpend == maxSelected only) —
    // a fee shortfall must dead-end in a single attempt, never the Max fee-adjusted retry. ─────

    @Test
    fun typedAmount_equalsWalletBalance_notMaxSpend_feeShortfall_isNotSent_singleAttempt() =
        runTest(dispatcher) {
            coEvery { shieldedService.shieldFromWallet(any()) } returns assetLockShortResult()
            val vm = viewModel()

            vm.typeAmountAndConfirm("3") // exactly the 3.00 DASH wallet balance, no Max tap

            assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
            coVerify(exactly = 1) { shieldedService.shieldFromWallet(any()) }
        }

    @Test
    fun typedAmount_equalsShieldedBalance_notMaxSpend_feeShortfall_isNotSent_singleAttempt() =
        runTest(dispatcher) {
            coEvery { shieldedService.withdrawToCore(any(), any()) } returns
                insufficientShieldedResult(1_550_000_000_000L, 1_550_275_190_400L)
            val vm = viewModel()

            vm.onSwapDirection()
            vm.typeAmountAndConfirm("15.5") // exactly the 15.5 DASH shielded balance, no Max tap

            assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
            coVerify(exactly = 1) { shieldedService.withdrawToCore(any(), any()) }
        }

    // ── Round 13 (thepastaclaw, discussion_r4448120958): onConfirm guarded with canContinue,
    // which re-validates the LIVE editor proposal (amount, insufficientFunds, the fiat-rate gate)
    // AFTER authentication, but submits the CAPTURED amount — the two can diverge for a typed
    // fiat amount when the rate moves mid-wait, and the live revalidation then silently refused
    // an authorized, still-fundable submit. onConfirm now guards with canSubmit (readiness only)
    // and validates confirmedAmount directly. ──────────────────────────────────────────────────

    @Test
    fun confirmedFiatAmount_laterRateMoveMakesTheLiveAmountInsufficient_stillSubmitsTheCapturedAmount() =
        runTest(dispatcher) {
            // 3 DASH available, type $299 at $100/DASH (captures 2.99 DASH), then the rate drops
            // to $99/DASH: the live amount (299 / 99 ≈ 3.0202) is now insufficient against the
            // 3.00 DASH balance, but the 2.99 DASH actually authorized is still well-funded.
            coEvery { shieldedService.shieldFromWallet(any()) } returns
                SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED)
            val rateFlow = MutableStateFlow<ExchangeRate?>(ExchangeRate("USD", "100.00"))
            every { exchangeRates.observeExchangeRate(any()) } returns rateFlow
            val vm = viewModel()

            vm.onCurrencySelected(dashMode = false)
            "299".forEach { vm.onKeyInput(it.toString()) }
            val captured = vm.uiState.value.amount
            assertEquals(Dash.parse("2.99"), captured)
            vm.onContinue()

            rateFlow.value = ExchangeRate("USD", "99.00")
            assertTrue(vm.uiState.value.insufficientFunds)

            vm.onConfirm(captured)

            assertEquals(ShieldedSubmitState.Success, vm.uiState.value.submitState)
            coVerify(exactly = 1) { shieldedService.shieldFromWallet(Dash.parse("2.99")) }
        }

    @Test
    fun onConfirm_poolNotReadyDuringAuthentication_doesNotSubmit() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onKeyInput("1")
        val captured = vm.uiState.value.amount
        vm.onContinue()

        poolSyncStatus.value = ShieldedSyncStatus.SYNCING
        vm.onConfirm(captured)

        coVerify(exactly = 0) { shieldedService.shieldFromWallet(any()) }
        assertFalse("the refused sheet closes back to the editor", vm.uiState.value.showConfirm)
        assertEquals(ShieldedSubmitState.Idle, vm.uiState.value.submitState)
    }

    @Test
    fun onConfirm_fromShielded_poolLeavesReadyWithTheSheetOpen_closesItWithoutSubmitting() = runTest(dispatcher) {
        coEvery { shieldedService.withdrawToCore(any(), any()) } returns SdkWriteResult.Broadcast(Unit)
        val vm = viewModel()
        vm.onSwapDirection()
        vm.onKeyInput("1")
        vm.onContinue()
        assertTrue(vm.uiState.value.showConfirm)
        val captured = vm.uiState.value.amount

        poolSyncStatus.value = ShieldedSyncStatus.SYNCING
        vm.onConfirm(captured)
        coVerify(exactly = 0) { shieldedService.withdrawToCore(any(), any()) }
        assertFalse(vm.uiState.value.showConfirm)

        poolSyncStatus.value = ShieldedSyncStatus.READY
        vm.onContinue()
        vm.onConfirm(captured)
        coVerify(exactly = 1) { shieldedService.withdrawToCore(UNSHIELD_DESTINATION_BASE58, Dash.parse("1")) }
    }

    @Test
    fun onConfirm_whileASubmitIsProving_changesNothing() = runTest(dispatcher) {
        val gate = CompletableDeferred<SdkWriteResult<ShieldFromWalletOutcome>>()
        coEvery { shieldedService.shieldFromWallet(any()) } coAnswers { gate.await() }
        val vm = viewModel()
        vm.typeAmountAndConfirm()
        assertEquals(ShieldedSubmitState.Proving, vm.uiState.value.submitState)

        val before = vm.uiState.value
        vm.onConfirm(Dash.parse("1"))
        assertEquals(before, vm.uiState.value)
        // Not-ready while in flight: still nothing (the in-flight refusal comes first).
        poolSyncStatus.value = ShieldedSyncStatus.SYNCING
        val afterPoolChange = vm.uiState.value
        vm.onConfirm(Dash.parse("1"))
        assertEquals(afterPoolChange, vm.uiState.value)
        assertEquals(ShieldedSubmitState.Proving, vm.uiState.value.submitState)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(any()) }

        gate.complete(SdkWriteResult.Broadcast(ShieldFromWalletOutcome.COMPLETED))
    }

    @Test
    fun onConfirm_capturedAmountAboveADroppedLiveBalance_submitsAndEndsNotSent() = runTest(dispatcher) {
        coEvery { shieldedService.shieldFromWallet(any()) } returns assetLockShortResult()
        val walletBalanceFlow = MutableStateFlow(Coin.parseCoin("3.00"))
        every { walletData.observeBalance(any(), any()) } returns walletBalanceFlow
        val vm = viewModel()

        vm.onKeyInput("2") // 2 DASH, well within the 3.00 DASH balance at capture time
        val captured = vm.uiState.value.amount
        vm.onContinue()

        walletBalanceFlow.value = Coin.parseCoin("1.00") // dropped below captured during auth
        vm.onConfirm(captured)

        assertTrue(vm.uiState.value.submitState is ShieldedSubmitState.NotSent)
        coVerify(exactly = 1) { shieldedService.shieldFromWallet(Dash.parse("2")) }
    }

    // ── AC3: L1 sync gate ───────────────────────────────────────────────

    @Test
    fun chainNotSynced_blocksShieldedToWallet_andWalletToShieldedOnlyWithItsFundingGate() = runTest(dispatcher) {
        every { blockchainStateProvider.observeState() } returns
            flowOf(blockchainState(synced = false))
        val vm = viewModel()

        // Dash Wallet → Shielded follows the funding gate (#1714): open during a catch-up.
        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.chainSynced)
        assertTrue(vm.uiState.value.canContinue)

        // Closed (a restore or rescan, no engine): blocked, with the syncing message.
        walletShieldingAvailable.value = false
        assertFalse(vm.uiState.value.canContinue)
        assertEquals(ShieldedBlockedReason.CHAIN_SYNCING, vm.uiState.value.blockedReason)
        walletShieldingAvailable.value = true

        // Shielded → Dash Wallet keeps the chain requirement.
        vm.onSwapDirection()
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun chainSynced_unblocksContinue() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onKeyInput("1")
        assertTrue(vm.uiState.value.chainSynced)
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun missingBlockchainState_staysConservativelyBlocked() = runTest(dispatcher) {
        every { blockchainStateProvider.observeState() } returns flowOf(null)
        // What the service reports for a state it cannot read: the funding gate closes on an
        // unknown replay state.
        walletShieldingAvailable.value = false
        val vm = viewModel()

        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.chainSynced)
        assertFalse(vm.uiState.value.canContinue)
        vm.onSwapDirection()
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun idleSyncedAfterRestart_passesSyncGate() = runTest(dispatcher) {
        // The realistic post-restart state of an already-synced wallet:
        // WalletApplication.onCreate resets the persisted percentageSync
        // to 0, and only a fresh peer connection (the download tracker's
        // progress/doneDownload) ever sets it back to 100 — but the chain
        // tip itself is current. The gate must not lock this wallet out.
        every { blockchainStateProvider.observeState() } returns flowOf(
            blockchainState(synced = true, percentageSync = 0, bestChainDate = Date())
        )
        val vm = viewModel()

        vm.onKeyInput("1")
        assertTrue(vm.uiState.value.chainSynced)
        assertTrue(vm.uiState.value.canContinue)
    }

    // isChainSyncedForTransfer is the pure gate predicate — pin its edges
    // with an explicit clock.
    @Test
    fun chainSyncGatePredicate_edges() {
        val now = 1_800_000_000_000L
        val fresh = Date(now - 5 * 60 * 1000L) // tip 5 min old
        val stale = Date(now - 2 * 60 * 60 * 1000L) // tip 2 h old

        // canonical isSynced() passes regardless of tip age
        assertTrue(blockchainState(synced = true, bestChainDate = stale).isChainSyncedForTransfer(now))

        // idle-synced after restart: percentage reset to 0, fresh tip → passes
        assertTrue(
            blockchainState(synced = true, percentageSync = 0, bestChainDate = fresh)
                .isChainSyncedForTransfer(now)
        )

        // genuinely mid-sync: stale tip, partial percentage → blocked
        assertFalse(
            blockchainState(synced = false, percentageSync = 42, bestChainDate = stale)
                .isChainSyncedForTransfer(now)
        )

        // fresh tip does NOT excuse replaying or a network impediment
        assertFalse(
            blockchainState(synced = true, percentageSync = 0, bestChainDate = fresh, replaying = true)
                .isChainSyncedForTransfer(now)
        )
        assertFalse(
            blockchainState(
                synced = true,
                percentageSync = 0,
                bestChainDate = fresh,
                impediments = EnumSet.of(BlockchainState.Impediment.NETWORK)
            ).isChainSyncedForTransfer(now)
        )

        // no persisted state / no tip date yet → conservatively blocked
        assertFalse((null as BlockchainState?).isChainSyncedForTransfer(now))
        assertFalse(
            BlockchainState(/* replaying = */ false).isChainSyncedForTransfer(now)
        )
    }

    // ── Shielded-pool readiness gate (live Ambiguous failures happened
    //    while the pool was still SYNCING after app start) ───────────────

    @Test
    fun poolNotReady_blocksBothDirections() = runTest(dispatcher) {
        poolSyncStatus.value = ShieldedSyncStatus.NOT_READY
        val vm = viewModel()

        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.shieldedPoolReady)
        // Dash Wallet → Shielded: the shield transition must not race a stale pool
        assertFalse(vm.uiState.value.canContinue)

        // Shielded → Dash Wallet: spending notes needs up-to-date notes + anchors
        vm.onSwapDirection()
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun poolSyncing_blocksBothDirections() = runTest(dispatcher) {
        poolSyncStatus.value = ShieldedSyncStatus.SYNCING
        val vm = viewModel()

        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.shieldedPoolReady)
        assertFalse(vm.uiState.value.canContinue)

        vm.onSwapDirection()
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun poolBecomingReady_unblocksLive_withoutReentry() = runTest(dispatcher) {
        poolSyncStatus.value = ShieldedSyncStatus.SYNCING
        val vm = viewModel()

        vm.onKeyInput("1")
        assertFalse(vm.uiState.value.canContinue)

        // The first sync pass lands while the screen is open: the gate
        // opens by itself — both directions.
        poolSyncStatus.value = ShieldedSyncStatus.READY
        assertTrue(vm.uiState.value.shieldedPoolReady)
        assertTrue(vm.uiState.value.canContinue)

        vm.onSwapDirection()
        assertTrue(vm.uiState.value.canContinue)
    }

    /**
     * Review, #1714. Dash Wallet → Shielded spends L1 funds, so it follows the funding gate:
     * open during an ordinary catch-up, closed during a restore or rescan. The chain rule on
     * top refused it for all of a catch-up while the service would have made the transfer.
     * Shielded → Dash Wallet keeps the chain rule.
     */
    @Test
    fun anUnsyncedChain_blocksWalletToShielded_onlyWhileItsFundingGateIsClosedToo() {
        val catchingUp = ShieldedTransferUIState(
            ready = true,
            readyCheckDone = true,
            chainSynced = false,
            shieldedSyncStatus = ShieldedSyncStatus.READY,
            walletShieldingAvailable = true,
            direction = ShieldedTransferDirection.ToShielded
        )
        assertTrue("a catch-up does not block it", catchingUp.canSubmit)
        assertNull(catchingUp.blockedReason)

        val replaying = catchingUp.copy(walletShieldingAvailable = false)
        assertFalse(replaying.canSubmit)
        assertEquals("still the syncing message", ShieldedBlockedReason.CHAIN_SYNCING, replaying.blockedReason)

        val fromShielded = catchingUp.copy(direction = ShieldedTransferDirection.FromShielded)
        assertFalse("the reverse direction waits for the chain", fromShielded.canSubmit)
        assertEquals(ShieldedBlockedReason.CHAIN_SYNCING, fromShielded.blockedReason)

        // thepastaclaw on #1721: a stalled catch-up leaves the funding gate open, and a
        // reported sync failure must still block.
        val syncFailed = catchingUp.copy(chainSyncFailed = true)
        assertFalse("a sync failure blocks it, gate open or not", syncFailed.canSubmit)
        assertEquals(ShieldedBlockedReason.CHAIN_SYNCING, syncFailed.blockedReason)
    }

    // blockedReason is the pure priority mapping behind the blocked-state
    // toast (the composable only picks the string per reason) — pin it.
    @Test
    fun blockedReason_toastMapping() {
        val allGreen = ShieldedTransferUIState(
            ready = true,
            readyCheckDone = true,
            chainSynced = true,
            shieldedSyncStatus = ShieldedSyncStatus.READY,
            walletShieldingAvailable = true
        )
        // nothing blocks → no toast
        assertNull(allGreen.blockedReason)

        // before the first readiness check finishes, never flash a toast
        assertNull(allGreen.copy(readyCheckDone = false, ready = false).blockedReason)

        // chain/runtime sync outranks everything, for the direction it blocks
        assertEquals(
            ShieldedBlockedReason.CHAIN_SYNCING,
            allGreen.copy(
                chainSynced = false,
                shieldedSyncStatus = ShieldedSyncStatus.SYNCING,
                walletShieldingAvailable = false
            ).blockedReason
        )
        assertEquals(
            ShieldedBlockedReason.CHAIN_SYNCING,
            allGreen.copy(
                chainSynced = false,
                shieldedSyncStatus = ShieldedSyncStatus.SYNCING,
                direction = ShieldedTransferDirection.FromShielded
            ).blockedReason
        )
        assertEquals(ShieldedBlockedReason.CHAIN_SYNCING, allGreen.copy(ready = false).blockedReason)

        // pool sync outranks the funding gate and hits BOTH directions
        for (status in listOf(ShieldedSyncStatus.NOT_READY, ShieldedSyncStatus.SYNCING)) {
            assertEquals(
                ShieldedBlockedReason.POOL_SYNCING,
                allGreen.copy(shieldedSyncStatus = status, walletShieldingAvailable = false)
                    .blockedReason
            )
            assertEquals(
                ShieldedBlockedReason.POOL_SYNCING,
                allGreen.copy(
                    shieldedSyncStatus = status,
                    direction = ShieldedTransferDirection.FromShielded
                ).blockedReason
            )
        }

        // funding gate: only the ToShielded direction, only once all synced
        assertEquals(
            ShieldedBlockedReason.FUNDING_PENDING,
            allGreen.copy(walletShieldingAvailable = false).blockedReason
        )
        assertNull(
            allGreen.copy(
                walletShieldingAvailable = false,
                direction = ShieldedTransferDirection.FromShielded
            ).blockedReason
        )
    }

    // ── AC4/AC6: chainlocked-only wallet balance ────────────────────────

    @Test
    fun walletBalance_comesFromChainLockedSelection_notTotal() = runTest(dispatcher) {
        val selector = slot<CoinSelector>()
        every { walletData.observeBalance(any(), capture(selector)) } returns
            flowOf(Coin.parseCoin("2.00")) // chainlocked-only < 3.00 total
        val vm = viewModel()

        // display AND validation use the chainlocked-only balance
        assertEquals(Dash.parse("2.00"), vm.uiState.value.walletBalance)
        assertEquals(Dash.parse("2.00"), vm.uiState.value.availableBalance)
        assertTrue(selector.captured is ChainLockedCoinSelector)

        // Max fills the chainlocked-only amount, never the total
        vm.onMaxClick()
        assertEquals("2", vm.uiState.value.amountText)

        // an amount inside the total but above the chainlocked part is rejected
        vm.onKeyInput("back_long")
        "2.5".forEach { vm.onKeyInput(it.toString()) }
        assertTrue(vm.uiState.value.insufficientFunds)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun pendingWalletBalance_isTotalMinusChainlocked_clampedAtZero() {
        val base = ShieldedTransferUIState(
            walletBalance = Dash.parse("2.00"),
            totalWalletBalance = Dash.parse("3.25")
        )
        assertEquals(Dash.parse("1.25"), base.pendingWalletBalance)

        // everything chainlocked → nothing pending
        assertEquals(
            Dash.ZERO,
            base.copy(totalWalletBalance = Dash.parse("2.00")).pendingWalletBalance
        )

        // transient selector-universe disagreement must clamp, not go negative
        assertEquals(
            Dash.ZERO,
            base.copy(totalWalletBalance = Dash.parse("1.00")).pendingWalletBalance
        )
    }

    @Test
    fun pendingWalletBalance_postCutover_isSdkUnconfirmed_notChainlockMath() {
        // Post-cutover the dashj total/chainlocked figures are frozen, so pending
        // comes from the SDK split (cutoverPendingBalance = native total −
        // confirmed), NOT total − walletBalance. walletBalance is the confirmed
        // (shieldable) figure; the unconfirmed remainder shows as pending.
        val state = ShieldedTransferUIState(
            cutoverActive = true,
            walletBalance = Dash.parse("2.00"),      // SDK confirmed (shieldable / Max)
            totalWalletBalance = Dash.parse("99.0"),  // frozen dashj value — must be ignored
            cutoverPendingBalance = Dash.parse("0.75") // SDK unconfirmed
        )
        assertEquals(Dash.parse("0.75"), state.pendingWalletBalance)
        // Max/availableBalance draws from the confirmed figure only.
        assertEquals(Dash.parse("2.00"), state.availableBalance)
    }

    @Test
    fun maxSelected_fiatMode_pinsAmountToBalanceDespiteCoinFiatRoundTripTruncation() {
        // MO-1111 review round: dashj's ExchangeRate (coinToFiat/fiatToCoin) truncates on BOTH
        // legs, so round-tripping a non-round balance Dash -> fiat -> Dash can land a duff short
        // of the original (2.34567891 DASH at $100.0099/DASH round-trips to 234567890 duffs, one
        // short). The old isMaxSpend heuristic worked around this by re-deriving intent from a
        // fiat-value comparison; maxSelected instead pins `amount` straight to availableBalance,
        // so it never depends on amountText round-tripping through fiat at all.
        val rate = Fiat.parseFiat("USD", "100.0099")
        val balance = Dash.parse("2.34567891")

        val afterMaxTap = ShieldedTransferUIState(
            dashMode = false,
            rate = rate,
            shieldedBalance = balance,
            direction = ShieldedTransferDirection.FromShielded,
            amountText = balance.toFiatAt(rate)!!.toDisplayNoCode(),
            maxSelected = true
        )
        assertEquals(balance, afterMaxTap.amount)
        assertFalse(afterMaxTap.insufficientFunds)

        // typing clears the flag (exercised end-to-end via the ViewModel in
        // maxClick_fiatMode_showsTwoDecimalsAndTypingClearsMaxSelected below); here, once
        // cleared, the amount goes back to being parsed from amountText.
        val typedAfter = afterMaxTap.copy(amountText = "1.00", maxSelected = false)
        assertFalse(typedAfter.amount == balance)
    }

    // ── "You will transfer ~" hint — always DASH, both directions (user
    // decision 2026-07-14, superseding the Figma credits denomination) ──

    @Test
    fun transferHint_toShielded_isDash() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onKeyInput("1")
        assertEquals("~ 1.00", vm.uiState.value.transferHintText)
    }

    @Test
    fun transferHint_fromShielded_isDash() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onSwapDirection()
        vm.onKeyInput("1")
        assertEquals("~ 1.00", vm.uiState.value.transferHintText)
    }

    // ── AC2: first-visit timing sheet ───────────────────────────────────

    @Test
    fun firstVisit_autoShowsTimingSheet_andDismissalLatchesTheFlag() = runTest(dispatcher) {
        coEvery { dashPayConfig.get(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN) } returns null
        val vm = viewModel()

        assertTrue(vm.uiState.value.showTimingInfo)

        vm.onTimingInfoDismissed()
        assertFalse(vm.uiState.value.showTimingInfo)
        coVerify { dashPayConfig.set(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN, true) }
    }

    @Test
    fun repeatVisit_doesNotAutoShowTimingSheet_infoIconStillOpensIt() = runTest(dispatcher) {
        coEvery { dashPayConfig.get(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN) } returns true
        val vm = viewModel()

        assertFalse(vm.uiState.value.showTimingInfo)

        // the nav-bar info icon keeps re-opening it manually
        vm.onShowTimingInfo()
        assertTrue(vm.uiState.value.showTimingInfo)
        vm.onTimingInfoDismissed()
        assertFalse(vm.uiState.value.showTimingInfo)
    }

    @Test
    fun timingFlagReadFailure_doesNotAutoShow() = runTest(dispatcher) {
        coEvery { dashPayConfig.get(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN) } throws
            RuntimeException("datastore unavailable")
        val vm = viewModel()

        assertFalse(vm.uiState.value.showTimingInfo)
    }

    // ── Live verification status (funding-gate toast) ───────────────────

    @Test
    fun verificationStatus_flowsFromTheShadowHarnessIntoUiState() = runTest(dispatcher) {
        val vm = viewModel()

        // No harness data → the static fallback copy.
        assertNull(vm.uiState.value.verificationStatus)

        // Scanning with live filter counts.
        shadowVerificationStatus.value = L1VerificationStatus.SCANNING
        shadowProgress.value = ShadowSyncProgress(
            phase = ShadowSyncPhase.FILTERS,
            overallPercent = 79.4,
            headerHeight = 1_511_575, headerTarget = 1_511_575,
            filterHeight = 1_204_511, filterTarget = 1_511_575
        )
        assertEquals(
            ShieldedVerificationStatus.Scanning("1,204,511", "1,511,575", 79),
            vm.uiState.value.verificationStatus
        )

        // Synced, parity being probed → almost done.
        shadowVerificationStatus.value = L1VerificationStatus.PROBING
        assertEquals(ShieldedVerificationStatus.AlmostDone, vm.uiState.value.verificationStatus)

        // Terminal stand-down → failed.
        shadowVerificationStatus.value = L1VerificationStatus.FAILED
        assertEquals(ShieldedVerificationStatus.Failed, vm.uiState.value.verificationStatus)

        // Verified: the gate opens; the toast falls back (and disappears).
        shadowVerificationStatus.value = L1VerificationStatus.VERIFIED
        assertNull(vm.uiState.value.verificationStatus)
    }
}

/**
 * Pure mapping table of [mapVerificationStatus] — the harness state →
 * toast status contract (scanning numbers with digit grouping, almost
 * done, failed, and every fallback-to-static-copy case).
 */
class ShieldedVerificationStatusMappingTest {

    private fun progress(
        phase: ShadowSyncPhase,
        percent: Double = 50.0,
        headerHeight: Long = 0, headerTarget: Long = 0,
        filterHeight: Long = 0, filterTarget: Long = 0
    ) = ShadowSyncProgress(phase, percent, headerHeight, headerTarget, filterHeight, filterTarget)

    private fun map(status: L1VerificationStatus, p: ShadowSyncProgress) =
        mapVerificationStatus(status, p, java.util.Locale.US)

    @Test
    fun scanning_filterPhases_useTheFilterCounts_withGrouping() {
        for (phase in listOf(
            ShadowSyncPhase.FILTER_HEADERS, ShadowSyncPhase.MASTERNODES, ShadowSyncPhase.FILTERS
        )) {
            assertEquals(
                ShieldedVerificationStatus.Scanning("1,204,511", "1,511,575", 79),
                map(
                    L1VerificationStatus.SCANNING,
                    progress(
                        phase, percent = 79.6,
                        headerHeight = 1_511_575, headerTarget = 1_511_575,
                        filterHeight = 1_204_511, filterTarget = 1_511_575
                    )
                )
            )
        }
    }

    @Test
    fun scanning_headerPhase_usesTheHeaderCounts() {
        assertEquals(
            ShieldedVerificationStatus.Scanning("12,345", "1,511,575", 3),
            map(
                L1VerificationStatus.SCANNING,
                progress(
                    ShadowSyncPhase.HEADERS, percent = 3.2,
                    headerHeight = 12_345, headerTarget = 1_511_575
                )
            )
        )
    }

    @Test
    fun scanning_fallsBackToHeaderCounts_whileTheFilterTargetIsUnknown() {
        assertEquals(
            ShieldedVerificationStatus.Scanning("1,511,575", "1,511,575", 60),
            map(
                L1VerificationStatus.SCANNING,
                progress(
                    ShadowSyncPhase.FILTER_HEADERS, percent = 60.0,
                    headerHeight = 1_511_575, headerTarget = 1_511_575
                )
            )
        )
    }

    @Test
    fun scanning_withoutAnyTarget_fallsBackToTheStaticCopy() {
        assertNull(map(L1VerificationStatus.SCANNING, progress(ShadowSyncPhase.CONNECTING)))
        assertNull(map(L1VerificationStatus.SCANNING, ShadowSyncProgress.IDLE))
    }

    @Test
    fun scanning_clampsHeightToTarget_andPercentTo100() {
        assertEquals(
            ShieldedVerificationStatus.Scanning("100", "100", 100),
            map(
                L1VerificationStatus.SCANNING,
                progress(
                    ShadowSyncPhase.FILTERS, percent = 100.9,
                    filterHeight = 105, filterTarget = 100
                )
            )
        )
    }

    @Test
    fun probing_mapsToAlmostDone() {
        assertEquals(
            ShieldedVerificationStatus.AlmostDone,
            map(L1VerificationStatus.PROBING, ShadowSyncProgress.IDLE)
        )
    }

    @Test
    fun failed_mapsToFailed_regardlessOfProgress() {
        assertEquals(
            ShieldedVerificationStatus.Failed,
            map(L1VerificationStatus.FAILED, ShadowSyncProgress.IDLE)
        )
        assertEquals(
            ShieldedVerificationStatus.Failed,
            map(
                L1VerificationStatus.FAILED,
                progress(ShadowSyncPhase.FILTERS, filterHeight = 1, filterTarget = 2)
            )
        )
    }

    @Test
    fun unknownAndVerified_fallBackToTheStaticCopy() {
        assertNull(map(L1VerificationStatus.UNKNOWN, ShadowSyncProgress.IDLE))
        assertNull(map(L1VerificationStatus.VERIFIED, ShadowSyncProgress.IDLE))
    }

    // ── MO-973 report 3: "Insufficient funds" after a SUCCESSFUL transfer ──

    /**
     * The defect: 0.5 DASH moved to the shielded pool from a 1 DASH wallet, the
     * transfer succeeded, and "Insufficient funds" appeared afterwards. The
     * message was the first branch of the hint/error `when` and had no
     * submit-state guard, while [ShieldedTransferUIState.canContinue] greyed the
     * button out with exactly that guard. Once a transfer broadcasts, the spent
     * output leaves the CONFIRMED balance while the change is still unconfirmed,
     * so the live amount-vs-balance comparison flips true for a transfer that
     * already went through.
     */
    @Test
    fun `the insufficient-funds message is not shown after a submit leaves Idle`() {
        // A shortfall that IS real while composing.
        val composing = ShieldedTransferUIState(
            ready = true,
            readyCheckDone = true,
            chainSynced = true,
            shieldedSyncStatus = ShieldedSyncStatus.READY,
            walletShieldingAvailable = true,
            dashMode = true,
            amountText = "0.5",
            walletBalance = Dash(10_000_000L) // 0.1 DASH — less than the 0.5 asked
        )
        assertTrue(composing.insufficientFunds)
        assertTrue(composing.showInsufficientFunds)

        // ...but never once a submit is in flight or terminal.
        for (state in listOf(
            ShieldedSubmitState.Proving,
            ShieldedSubmitState.Success
        )) {
            val submitted = composing.copy(submitState = state)
            assertTrue("raw comparison still true", submitted.insufficientFunds)
            assertFalse("message must be suppressed in $state", submitted.showInsufficientFunds)
        }
    }

    /** NotSent is provably pre-broadcast: the user composes again, so show it. */
    @Test
    fun `a real shortfall is still shown after a NotSent result`() {
        val notSent = ShieldedTransferUIState(
            ready = true,
            readyCheckDone = true,
            chainSynced = true,
            shieldedSyncStatus = ShieldedSyncStatus.READY,
            walletShieldingAvailable = true,
            dashMode = true,
            amountText = "0.5",
            walletBalance = Dash(10_000_000L),
            submitState = ShieldedSubmitState.NotSent("nope")
        )
        assertTrue(notSent.showInsufficientFunds)
    }

}
