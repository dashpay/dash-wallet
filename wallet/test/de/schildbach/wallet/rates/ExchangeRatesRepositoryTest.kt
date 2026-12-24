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

package de.schildbach.wallet.rates

import de.schildbach.wallet.database.dao.ExchangeRatesDao
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.data.entity.ExchangeRate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** A stored rate that is not usable is no rate for every reader of the provider. */
class ExchangeRatesRepositoryTest {

    private val dao = mockk<ExchangeRatesDao>()

    private lateinit var repository: ExchangeRatesRepository

    @Before
    fun setUp() {
        // The download clients need a running app.
        mockkStatic(DashRetailClient::class, DashRatesSecondFallback::class)
        every { DashRetailClient.getInstance() } returns mockk()
        every { DashRatesSecondFallback.getInstance() } returns mockk()
        repository = ExchangeRatesRepository(dao, mockk(relaxed = true))
        // Rates just refreshed: observing them starts no download.
        ExchangeRatesRepository::class.java.getDeclaredField("lastUpdated").run {
            isAccessible = true
            setLong(repository, System.currentTimeMillis())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(DashRetailClient::class, DashRatesSecondFallback::class)
    }

    private fun store(rate: String) {
        coEvery { dao.getExchangeRateForCurrency("USD") } returns ExchangeRate("USD", rate)
        every { dao.observeRate("USD") } returns flowOf(ExchangeRate("USD", rate))
    }

    @Test
    fun aUsableRate_isReturnedAsStored() = runTest {
        store("30.123456789")
        assertEquals("30.123456789", repository.getExchangeRate("USD")?.rate)
        assertEquals("30.123456789", repository.observeExchangeRate("USD").first()?.rate)
    }

    @Test
    fun aRateThatDoesNotFit_orIsNotPositive_isNoRate() = runTest {
        listOf("184467440737.09551617", "92233720368.54775808", "0", "-30", "abc").forEach { rate ->
            store(rate)
            assertNull(rate, repository.getExchangeRate("USD"))
            assertNull(rate, repository.observeExchangeRate("USD").first())
        }
    }
}
