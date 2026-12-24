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

package de.schildbach.wallet.service

import dagger.Lazy
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.dash.wallet.integrations.coinbase.repository.CoinBaseRepository
import org.dash.wallet.integrations.coinbase.utils.CoinbaseConfig
import org.dash.wallet.integrations.uphold.api.UpholdClient
import org.dash.wallet.integrations.uphold.api.isAuthenticated
import org.dash.wallet.integrations.uphold.api.loadPrefs
import org.dash.wallet.integrations.uphold.utils.UpholdConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Before UpholdClient's encrypted prefs load, its "logged in?" check only sees
 * that a token is stored. The deposit-address list must load them first, so
 * that a token which cannot be decrypted does not show Uphold as connected.
 */
class ExchangeIntegrationListProviderUpholdTest {
    private val extensions = "org.dash.wallet.integrations.uphold.api.UpholdClientExtKt"

    @Before
    fun setUp() {
        mockkStatic(extensions)
    }

    @After
    fun tearDown() {
        unmockkStatic(extensions)
    }

    @Test
    fun `an undecryptable Uphold token does not show Uphold as connected`() = runTest {
        val upholdClient = mockk<UpholdClient>()
        // Stored, so present before the load; not decryptable, so not after it.
        var prefsLoaded = false
        every { upholdClient.isAuthenticated } answers { !prefsLoaded }
        coEvery { upholdClient.loadPrefs() } answers { prefsLoaded = true }

        val upholdConfig = mockk<UpholdConfig>()
        coEvery { upholdConfig.getCurrencyAddress(any()) } returns null
        val coinbaseConfig = mockk<CoinbaseConfig>()
        coEvery { coinbaseConfig.getCurrencyAddress(any()) } returns null
        val coinBaseRepository = mockk<CoinBaseRepository>()
        every { coinBaseRepository.isAuthenticated } returns false

        val provider = ExchangeIntegrationListProvider(
            coinBaseRepository,
            coinbaseConfig,
            upholdConfig,
            Lazy { upholdClient }
        )

        val uphold = provider.getDepositAddresses("DASH").filter { it.id == "uphold" }

        assertEquals(1, uphold.size)
        assertFalse(uphold.single().isConnected)
    }

    @Test
    fun `a cached address does not show Uphold as connected without a usable token`() = runTest {
        val upholdClient = mockk<UpholdClient>()
        // A 401 removed the token, but the address cached before it is still there.
        every { upholdClient.isAuthenticated } returns false
        coEvery { upholdClient.loadPrefs() } returns Unit

        val upholdConfig = mockk<UpholdConfig>()
        coEvery { upholdConfig.getCurrencyAddress(any()) } returns "XcachedAddress"
        val coinbaseConfig = mockk<CoinbaseConfig>()
        coEvery { coinbaseConfig.getCurrencyAddress(any()) } returns null
        val coinBaseRepository = mockk<CoinBaseRepository>()
        every { coinBaseRepository.isAuthenticated } returns false

        val provider = ExchangeIntegrationListProvider(
            coinBaseRepository,
            coinbaseConfig,
            upholdConfig,
            Lazy { upholdClient }
        )

        val uphold = provider.getDepositAddresses("DASH").filter { it.id == "uphold" }

        assertEquals(1, uphold.size)
        assertFalse(uphold.single().isConnected)
        assertNull(uphold.single().address)
    }
}
