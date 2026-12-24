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

import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Max on the shielded "Send to address" screen ([ShieldedSendViewModel.onMaxClick]) follows
 * the External Send rule (`sendableShieldedBalance`): the balance is unknown — Max does
 * nothing — while the pool is not READY or a shielded spend is reconciling (the note store
 * can still count that spend's reserved inputs).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldedSendViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val balance = Dash.parse("2.5")
    private val status = MutableStateFlow(ShieldedSyncStatus.READY)
    private val reconciling = MutableStateFlow(false)

    private val shieldedService = mockk<ShieldedBalanceService> {
        coEvery { ensureShieldedReady() } returns true
        every { observeShieldedBalance() } returns flowOf(balance)
        every { shieldedSyncStatus } returns status
        every { shieldedSpendReconciling } returns reconciling
        coEvery { transferShielded(any(), any(), any()) } returns SdkWriteResult.Broadcast(Unit)
    }
    private val walletUIConfig = mockk<WalletUIConfig> {
        every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns flowOf("USD")
    }
    private val exchangeRates = mockk<ExchangeRatesProvider> {
        every { observeExchangeRate(any()) } returns flowOf(null)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = ShieldedSendViewModel(shieldedService, walletUIConfig, exchangeRates).apply {
        ioDispatcher = dispatcher
    }

    private val address = "tdash1qexampleexampleexample"

    private fun ShieldedSendViewModel.typeAmount(text: String) {
        text.forEach { onKeyInput(it.toString()) }
    }

    @Test
    fun max_fillsTheBalance_whenReadyAndSettled() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onMaxClick()
        assertEquals(balance, vm.uiState.value.amount)
    }

    @Test
    fun max_isUnavailable_whileASpendReconciles() = runTest(dispatcher) {
        reconciling.value = true
        val vm = viewModel()
        vm.onMaxClick()
        assertEquals("0", vm.uiState.value.amountText)

        reconciling.value = false
        vm.onMaxClick()
        assertEquals(balance, vm.uiState.value.amount)
    }

    @Test
    fun max_isUnavailable_whileNotReady() = runTest(dispatcher) {
        status.value = ShieldedSyncStatus.SYNCING
        val vm = viewModel()
        vm.onMaxClick()
        assertEquals("0", vm.uiState.value.amountText)
    }

    @Test
    fun maxSelectedWhileReady_cannotContinueOrConfirm_onceASpendReconciles() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAddressChanged(address)
        vm.onMaxClick()
        assertTrue(vm.uiState.value.canContinue)
        vm.onContinue()
        assertTrue(vm.uiState.value.showConfirm)

        // A reconciliation starts with the confirm sheet up: the stale Max must not be submitted,
        // and the sheet closes back to the editor (Continue disabled there).
        reconciling.value = true
        assertEquals(balance, vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
        vm.onConfirm()
        coVerify(exactly = 0) { shieldedService.transferShielded(any(), any(), any()) }
        assertFalse(vm.uiState.value.showConfirm)
        assertEquals(ShieldedSubmitState.Idle, vm.uiState.value.submitState)
        vm.onContinue()
        assertFalse(vm.uiState.value.showConfirm)

        // Settled again: re-opening the sheet submits, once.
        reconciling.value = false
        assertTrue(vm.uiState.value.canContinue)
        vm.onContinue()
        assertTrue(vm.uiState.value.showConfirm)
        vm.onConfirm()
        coVerify(exactly = 1) { shieldedService.transferShielded(address, balance, null) }
    }

    @Test
    fun typedAmount_cannotContinue_whileASpendReconciles() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAddressChanged(address)
        reconciling.value = true
        vm.typeAmount("1")
        assertEquals(Dash.parse("1"), vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
        vm.onContinue()
        assertFalse(vm.uiState.value.showConfirm)

        reconciling.value = false
        assertTrue(vm.uiState.value.canContinue)
    }

    @Test
    fun typedAmount_cannotContinue_whileNotReady() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAddressChanged(address)
        vm.typeAmount("1")
        assertTrue(vm.uiState.value.canContinue)
        status.value = ShieldedSyncStatus.SYNCING
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun typedFiatAmountTooLargeToHold_isNoAmount() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "100"))
        val vm = viewModel()
        vm.onAddressChanged(address)
        vm.onCurrencySelected(dashMode = false)
        vm.typeAmount("184467440737.10") // more units than a Long holds: it wrapped to 0.00004483 DASH
        assertEquals("184467440737.10", vm.uiState.value.amountText)
        assertEquals(Dash.ZERO, vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun typedFiatAmount_isNoAmount_atARateTooLargeToHold() = runTest(dispatcher) {
        every { exchangeRates.observeExchangeRate(any()) } returns flowOf(ExchangeRate("USD", "184467440737.09551617"))
        val vm = viewModel()
        vm.onAddressChanged(address)
        vm.onCurrencySelected(dashMode = false)
        vm.typeAmount("0.01") // the rate wrapped to 0.00000001
        assertEquals(Dash.ZERO, vm.uiState.value.amount)
        assertFalse(vm.uiState.value.canContinue)
    }

    @Test
    fun poolLeavesReady_withTheSheetOpen_confirmClosesItWithoutSubmitting() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onAddressChanged(address)
        vm.typeAmount("1")
        vm.onContinue()
        assertTrue(vm.uiState.value.showConfirm)

        status.value = ShieldedSyncStatus.SYNCING
        vm.onConfirm()
        coVerify(exactly = 0) { shieldedService.transferShielded(any(), any(), any()) }
        assertFalse(vm.uiState.value.showConfirm)
        assertEquals(ShieldedSubmitState.Idle, vm.uiState.value.submitState)
    }
}
