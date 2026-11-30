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

import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import io.mockk.coEvery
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
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.junit.After
import org.junit.Assert.assertEquals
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

    private fun viewModel() = ShieldedSendViewModel(shieldedService, walletUIConfig, exchangeRates)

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
}
