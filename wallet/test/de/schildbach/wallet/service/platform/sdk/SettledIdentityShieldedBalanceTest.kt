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

package de.schildbach.wallet.service.platform.sdk

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.junit.Assert.assertEquals
import org.junit.Test

/** [observeSettledIdentityShieldedBalance]: an amount read before a spend is never shown after it. */
class SettledIdentityShieldedBalanceTest {
    private val unknown = IdentityShieldedBalance.Unknown
    private val before = IdentityShieldedBalance.Known(Dash(500))
    private val after = IdentityShieldedBalance.Known(Dash(200))
    private val status = MutableStateFlow(ShieldedSyncStatus.READY)
    private val reconciling = MutableStateFlow(false)

    /** The answers of the service's reads; none arrives while a read is busy. */
    private val reads = MutableSharedFlow<IdentityShieldedBalance>()
    private var subscriptions = 0
    private val service = mockk<ShieldedBalanceService> {
        every { shieldedSyncStatus } returns status
        every { shieldedSpendReconciling } returns reconciling
        every { observeIdentityShieldedBalance() } answers {
            subscriptions++
            reads.onStart { emit(unknown) }
        }
    }

    private fun collecting(test: suspend (List<IdentityShieldedBalance>) -> Unit) = runBlocking {
        val values = mutableListOf<IdentityShieldedBalance>()
        val job = launch(Dispatchers.Unconfined) {
            service.observeSettledIdentityShieldedBalance().collect { values += it }
        }
        test(values)
        job.cancel()
    }

    @Test
    fun `after a spend settles the amount is unknown until a new read answers`() = collecting { values ->
        reads.emit(before)
        assertEquals(before, values.last())

        reconciling.value = true
        assertEquals(unknown, values.last())
        reads.emit(before)
        assertEquals("a read during the spend is not used", unknown, values.last())

        val settledFrom = values.size
        reconciling.value = false // the new read is busy
        assertEquals(setOf(unknown), values.drop(settledFrom).toSet())
        reads.emit(after)
        assertEquals(listOf(unknown, after), values.drop(settledFrom))
    }

    @Test
    fun `it is unknown and not read while not settled`() {
        reconciling.value = true
        collecting { values ->
            assertEquals(listOf(unknown), values)
            for (notReady in ShieldedSyncStatus.values().toList() - ShieldedSyncStatus.READY) {
                status.value = notReady
                reconciling.value = false
                reconciling.value = true
            }
            assertEquals(setOf(unknown), values.toSet())
            assertEquals(0, subscriptions)
        }
    }

    @Test
    fun `it is observed once while it stays settled, and once more after each settlement`() = collecting { values ->
        reads.emit(before)
        // Passes that find nothing new, then one that does: no unknown in between.
        reads.emit(before)
        reads.emit(after)
        assertEquals(1, subscriptions)
        assertEquals(listOf(unknown, before, before, after), values)

        reconciling.value = true
        status.value = ShieldedSyncStatus.SYNCING // still not settled
        status.value = ShieldedSyncStatus.READY
        reconciling.value = false
        assertEquals(2, subscriptions)
    }
}
