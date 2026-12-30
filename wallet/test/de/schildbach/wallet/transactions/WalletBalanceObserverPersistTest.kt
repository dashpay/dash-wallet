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
package de.schildbach.wallet.transactions

import android.app.Application
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Coin
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.WalletUIConfig
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The SDK owns the stored last-known balance; the dashj observer only shows its own. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class WalletBalanceObserverPersistTest {
    private val balance = Coin.valueOf(42_000L)
    private val wallet = mockk<Wallet>(relaxed = true).also {
        every { it.getBalance(any<Wallet.BalanceType>()) } returns balance
    }
    /** A stored launch seed distinct from the live [balance], so a wait for one never returns the other. */
    private val seeded = Coin.valueOf(7_000L)
    private val walletUIConfig = mockk<WalletUIConfig>(relaxed = true) {
        coEvery { get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns seeded.value
    }
    private val config = mockk<Configuration>(relaxed = true)

    @Test
    fun `a dashj balance is shown but never stored`() {
        val observer = WalletBalanceObserver(wallet, walletUIConfig, config)
        runBlocking { withTimeout(5_000) { observer.totalBalance.first { it == seeded } } }
        observer.emitBalances()
        runBlocking { withTimeout(5_000) { observer.totalBalance.first { it == balance } } }

        assertEquals(balance, observer.totalBalance.value)
        coVerify(exactly = 0) { walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, any<Long>()) }
    }

    /** A stored balance that could not be removed on install may be the previous wallet's. */
    @Test
    fun `an untrusted stored balance does not seed the header`() {
        every { config.isStoredBalanceUntrusted } returns true
        val observer = WalletBalanceObserver(wallet, walletUIConfig, config)
        runBlocking { withTimeout(5_000) { while (!observer.isSeeded) kotlinx.coroutines.delay(10) } }

        assertEquals(Coin.ZERO, observer.totalBalance.value)
        coVerify(exactly = 0) { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) }
    }
}
