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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        assertEquals(setOf("a", "b"), baseline.startApplying(edited))

        // The next emission carries the same values for "a" and "b" and one new row.
        val next = edited + ("c" to "memo")
        assertEquals(setOf("a", "b", "c"), baseline.startApplying(next))

        baseline.markApplied(next)
        assertEquals(emptySet<String>(), baseline.startApplying(next))
    }

    /** A failed emission may have written some rows: the row of "a" can hold "edited". */
    @Test
    fun `a key that was started on is reported even when its value returns to the applied one`() {
        val baseline = AppliedBaseline<String, String>()
        val original = mapOf("a" to "memo")
        baseline.markApplied(original)

        assertEquals(setOf("a"), baseline.startApplying(mapOf("a" to "edited")))

        // The user puts the memo back before any emission was applied in full.
        assertEquals(setOf("a"), baseline.startApplying(original))
        baseline.markApplied(original)
        assertEquals(emptySet<String>(), baseline.startApplying(original))
    }

    /** The metadata collector as wired: a failed pass is run again on a tick, with nothing new emitted. */
    @Test
    fun `a failed pass is run again on the retry tick without a new input`() = runBlocking {
        val retry = RetryTick(this, delayMillis = 1)
        val input = MutableStateFlow("metadata")
        val baseline = AppliedBaseline<String, String>()
        val applied = CompletableDeferred<Set<String>>()
        var passes = 0
        val collector = combine(input, retry.ticks) { latest, _ -> latest }
            .onEachSurviving("test", onFailure = { retry.schedule() }) { latest ->
                val keys = baseline.startApplying(mapOf("a" to latest))
                if (++passes == 1) throw IllegalStateException("row update failed")
                baseline.markApplied(mapOf("a" to latest))
                applied.complete(keys)
            }
            .launchIn(this)

        assertEquals(setOf("a"), withTimeout(5_000) { applied.await() })
        assertEquals(2, passes)
        collector.cancel()
    }

    @Test
    fun `calls made while a tick is waiting are folded into it`() = runBlocking {
        val retry = RetryTick(this, delayMillis = 50)
        repeat(3) { retry.schedule() }
        withTimeout(5_000) { retry.ticks.first { it == 1 } }
        delay(150)
        assertEquals(1, retry.ticks.value)

        // A pass started by the tick can fail again and ask for the next one.
        retry.schedule()
        withTimeout(5_000) { retry.ticks.first { it == 2 } }
        Unit
    }

    /** The work recovered another way (a filter pick) while the tick was waiting. */
    @Test
    fun `a withdrawn tick never fires, and a later failure can schedule again`() = runBlocking {
        val retry = RetryTick(this, delayMillis = 50)
        retry.schedule()
        retry.cancel()
        delay(150)
        assertEquals(0, retry.ticks.value)

        retry.schedule()
        withTimeout(5_000) { retry.ticks.first { it == 1 } }
        Unit
    }

    @Test
    fun `the failure callback is not called for a cancellation`() {
        var failures = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                flowOf(1)
                    .onEachSurviving("test", onFailure = { failures++ }) { throw CancellationException("stop") }
                    .collect()
            }
        }
        assertEquals(0, failures)
    }
}
