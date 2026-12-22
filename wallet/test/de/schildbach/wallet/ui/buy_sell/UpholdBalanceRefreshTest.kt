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

package de.schildbach.wallet.ui.buy_sell

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.integrations.uphold.api.UpholdClient
import org.dash.wallet.integrations.uphold.api.getDashBalance
import org.dash.wallet.integrations.uphold.api.hasValidCredentials
import org.dash.wallet.integrations.uphold.api.isAuthenticated
import org.dash.wallet.integrations.uphold.api.loadPrefs
import org.dash.wallet.integrations.uphold.ui.UpholdViewModel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal

/**
 * Before UpholdClient's encrypted prefs load, its "logged in?" check only sees
 * that a token is stored. A balance refresh must not send a request for a
 * token that cannot be decrypted: the request goes out without a token, and
 * the 401 that comes back clears whatever token is stored by then, which can
 * be one the user has just linked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpholdBalanceRefreshTest {
    private val extensions = "org.dash.wallet.integrations.uphold.api.UpholdClientExtKt"
    private val upholdClient = mockk<UpholdClient>(relaxed = true)
    private var prefsLoaded = false

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(extensions)
        // Stored, so present before the load; not decryptable, so not after it.
        prefsLoaded = false
        every { upholdClient.isAuthenticated } answers { !prefsLoaded }
        every { upholdClient.hasValidCredentials } returns true
        coEvery { upholdClient.loadPrefs() } answers { prefsLoaded = true }
        coEvery { upholdClient.getDashBalance() } returns BigDecimal.ONE
    }

    @After
    fun tearDown() {
        unmockkStatic(extensions)
        Dispatchers.resetMain()
    }

    @Test
    fun `Buy and Sell does not request the balance for an undecryptable token`() = runTest {
        val config = mockk<Configuration>(relaxed = true)
        every { config.lastUpholdBalance } returns null
        val networkState = mockk<NetworkStateInt>()
        every { networkState.isConnected } returns MutableStateFlow(true)

        BuyAndSellViewModel(
            coinBaseRepository = mockk(relaxed = true),
            config = config,
            coinbaseConfig = mockk(relaxed = true),
            analytics = mockk(relaxed = true),
            upholdClient = upholdClient,
            topperClient = mockk(relaxed = true),
            networkState = networkState,
            exchangeRates = mockk(relaxed = true),
            walletData = mockk(relaxed = true),
            walletUIConfig = mockk(relaxed = true),
            swapProvider = mockk(relaxed = true)
        )

        coVerify(exactly = 0) { upholdClient.getDashBalance() }
    }

    @Test
    fun `the portal does not request the balance for an undecryptable token`() = runTest {
        val config = mockk<Configuration>(relaxed = true)
        every { config.lastUpholdBalance } returns null
        val viewModel = UpholdViewModel(
            upholdClient = upholdClient,
            analytics = mockk(relaxed = true),
            globalConfig = config,
            walletUIConfig = mockk(relaxed = true),
            topperClient = mockk(relaxed = true),
            walletData = mockk(relaxed = true),
            exchangeRatesProvider = mockk(relaxed = true)
        )
        // The fragment calls this on creation when the first state says logged in.
        viewModel.refreshBalance()

        coVerify(exactly = 0) { upholdClient.getDashBalance() }
        assertFalse(viewModel.uiState.value.isUserLoggedIn)
    }

    @Test
    fun `the portal resolves an undecryptable token as logged out`() = runTest {
        val viewModel = portalViewModel()

        assertFalse(viewModel.resolveLogin())
        assertFalse(viewModel.uiState.value.isUserLoggedIn)
    }

    @Test
    fun `a refresh cancelled while the prefs load leaves no refresh showing`() = runTest {
        val viewModel = portalViewModel()
        coEvery { upholdClient.loadPrefs() } coAnswers { awaitCancellation() }

        val refresh = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.refreshBalance() }
        assertTrue(viewModel.uiState.value.isBalanceUpdating)
        refresh.cancelAndJoin()

        assertFalse(viewModel.uiState.value.isBalanceUpdating)
    }

    private fun portalViewModel(): UpholdViewModel {
        val config = mockk<Configuration>(relaxed = true)
        every { config.lastUpholdBalance } returns null
        return UpholdViewModel(
            upholdClient = upholdClient,
            analytics = mockk(relaxed = true),
            globalConfig = config,
            walletUIConfig = mockk(relaxed = true),
            topperClient = mockk(relaxed = true),
            walletData = mockk(relaxed = true),
            exchangeRatesProvider = mockk(relaxed = true)
        )
    }
}
