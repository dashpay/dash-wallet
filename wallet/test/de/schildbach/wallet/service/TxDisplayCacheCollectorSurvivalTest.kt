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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The history service's collectors are launched once per process. One that stops
 * leaves its part of the history stale until the app restarts: after a wallet wipe
 * threw inside the metadata collector, a gift card bought in the same process was
 * never shown as one.
 */
class TxDisplayCacheCollectorSurvivalTest {
    @Test
    fun `an emission that throws does not stop the emissions after it`() = runBlocking {
        val handled = mutableListOf<Int>()
        flowOf(1, 2, 3)
            .onEachSurviving("test") { value ->
                if (value == 2) throw IllegalStateException("Wallet is null")
                handled += value
            }
            .collect()
        assertEquals(listOf(1, 3), handled)
    }

    /** The shape the collectors had before: this is what [onEachSurviving] replaces. */
    @Test
    fun `a terminal catch alone ends the collection at the first throw`() = runBlocking {
        val handled = mutableListOf<Int>()
        flowOf(1, 2, 3)
            .onEach { value ->
                if (value == 2) throw IllegalStateException("Wallet is null")
                handled += value
            }
            .catch { }
            .collect()
        assertEquals(listOf(1), handled)
    }

    @Test
    fun `cancellation is not swallowed`() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                flowOf(1).onEachSurviving("test") { throw CancellationException("stop") }.collect()
            }
        }
    }

    @Test
    fun `changes of an emission that was not applied are reported again with the next one`() {
        val baseline = AppliedBaseline<String, String>()
        baseline.markApplied(mapOf("a" to "memo", "b" to "memo"))

        // The memo of "a" was edited and "b" removed, and decorating the rows failed:
        // markApplied is not reached.
        val edited = mapOf("a" to "edited")
        assertEquals(setOf("a", "b"), baseline.changedSince(edited))

        // The next emission carries the same values for "a" and "b" and one new row.
        val next = edited + ("c" to "memo")
        assertEquals(setOf("a", "b", "c"), baseline.changedSince(next))

        baseline.markApplied(next)
        assertEquals(emptySet<String>(), baseline.changedSince(next))
    }
}
