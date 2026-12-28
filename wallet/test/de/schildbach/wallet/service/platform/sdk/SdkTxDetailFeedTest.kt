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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.keywallet.DecodedTransaction
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [sdkTxDetailFeed]: the result and history sheets follow the SDK detail of a transaction after
 * the cutover. A send's sheet can open before the SDK has recorded the send, so the feed must
 * fill in when the row lands (a signal or a poll), never stay blank, and update in place.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SdkTxDetailFeedTest {

    private fun detail(status: L1TxUiStatus = L1TxUiStatus.PENDING) = SdkTxDetail(
        txIdDisplayHex = "ab".repeat(32),
        netAmountDuffs = -100_226L,
        feeDuffs = 226L,
        timestampMs = 1_700_000_000_000L,
        status = status,
        direction = L1TxUiDirection.OUTGOING,
        inputAddresses = emptyList(),
        outputAddresses = listOf("yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"),
        hasOpReturn = false
    )

    @Test
    fun `a detail the store already holds is emitted at once`() = runTest {
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch { sdkTxDetailFeed(load = { detail() }, refreshSignals = emptyFlow()).collect { shown += it } }
        runCurrent()

        assertEquals(listOf(detail()), shown)
        job.cancel()
    }

    @Test
    fun `an absent row is polled with backoff until it lands`() = runTest {
        var reads = 0
        var stored: SdkTxDetail? = null
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(
                load = { reads++; stored },
                refreshSignals = emptyFlow(),
                firstPoll = 1.seconds,
                maxPoll = 4.seconds
            ).collect { shown += it }
        }
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(1_001) // 1 s
        assertEquals(2, reads)
        advanceTimeBy(2_000) // then 2 s
        assertEquals(3, reads)
        advanceTimeBy(4_000) // then 4 s, the cap
        assertEquals(4, reads)
        advanceTimeBy(4_000) // stays at the cap
        assertEquals(5, reads)
        assertEquals(emptyList<SdkTxDetail>(), shown)

        stored = detail()
        advanceTimeBy(4_000)
        assertEquals(listOf(detail()), shown)

        // Found: read once more after the first poll, then only signals re-read it.
        val readsWhenFound = reads
        advanceTimeBy(60_000)
        assertEquals(readsWhenFound + 1, reads)
        job.cancel()
    }

    @Test
    fun `a detail with withheld recipients stays pending, is polled, and settles when the row lands`() = runTest {
        var reads = 0
        var stored: SdkTxDetail = detail().copy(recipientsPendingMirror = true)
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(
                load = { reads++; stored },
                refreshSignals = emptyFlow(),
                firstPoll = 1.seconds,
                maxPoll = 4.seconds
            ).collect { shown += it }
        }
        runCurrent()
        assertEquals(1, reads)
        advanceTimeBy(1_001) // 1 s
        assertEquals(2, reads)
        advanceTimeBy(2_000) // then 2 s
        assertEquals(3, reads)
        advanceTimeBy(4_000) // then 4 s, the cap
        assertEquals(4, reads)
        advanceTimeBy(4_000) // stays at the cap
        assertEquals(5, reads)
        assertEquals(listOf(stored), shown)

        // The TXO row lands: the next poll shows the recipients and the timer stops.
        stored = detail()
        advanceTimeBy(4_000)
        assertEquals(listOf(detail().copy(recipientsPendingMirror = true), detail()), shown)
        val readsWhenSettled = reads
        advanceTimeBy(60_000)
        assertEquals(readsWhenSettled + 1, reads) // the one reconcile read, then no timer
        job.cancel()
    }

    @Test
    fun `a receive whose ownership is unknown is polled until its address shows, then settles`() = runTest {
        val ownAddress = "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"
        var ownershipKnown = false
        var reads = 0
        // The detail as the provider builds it, so the pending verdict is the real one.
        fun received() = buildSdkTxDetail(
            record = l1TxUiRecord(
                txidWireBytes = ByteArray(32) { 1 },
                netAmountDuffs = 70_000L,
                feeDuffs = null,
                contextCode = 1,
                directionCode = 0,
                firstSeenSec = 1_770_000_000L,
                blockTimestampSec = 0
            ),
            decoded = DecodedTransaction(
                txid = ByteArray(32) { 1 },
                inputs = emptyList(),
                outputs = listOf(DecodedTransaction.Output(ownAddress, 70_000L, byteArrayOf(0x76)))
            ),
            myOutputAddresses = if (ownershipKnown) setOf(ownAddress) else emptySet(),
            inputTxoAddresses = emptyList(),
            inputTxoValues = emptyList(),
            ownershipUnknown = !ownershipKnown
        )
        val shown = mutableListOf<List<String>>()
        val job = launch {
            sdkTxDetailFeed(
                load = { reads++; received() },
                refreshSignals = emptyFlow(),
                firstPoll = 1.seconds,
                maxPoll = 4.seconds
            ).collect { shown += it.outputAddresses }
        }
        advanceTimeBy(7_001) // reads at 0, 1, 3 and 7 s
        assertEquals(4, reads)
        assertEquals(listOf(emptyList<String>()), shown)

        ownershipKnown = true // no signal says so
        advanceTimeBy(4_000)
        assertEquals(listOf(emptyList(), listOf(ownAddress)), shown)
        val readsWhenSettled = reads
        advanceTimeBy(60_000)
        assertEquals(readsWhenSettled + 1, reads) // the one reconcile read, then no timer
        job.cancel()
    }

    @Test
    fun `a change that lands before the signals are collected is read once more`() = runTest {
        // A signal sent while the feed was starting is lost (the signals do not replay): the
        // first detail found is read once more after the first poll.
        var stored = detail(L1TxUiStatus.PENDING)
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(load = { stored }, refreshSignals = emptyFlow(), firstPoll = 1.seconds)
                .collect { shown += it }
        }
        runCurrent()
        stored = detail(L1TxUiStatus.INSTANT_LOCKED) // its signal was missed
        advanceTimeBy(1_001)

        assertEquals(listOf(detail(L1TxUiStatus.PENDING), detail(L1TxUiStatus.INSTANT_LOCKED)), shown)
        job.cancel()
    }

    @Test
    fun `a signal re-reads at once, before the next poll`() = runTest {
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var stored: SdkTxDetail? = null
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(load = { stored }, refreshSignals = signals, firstPoll = 10.seconds)
                .collect { shown += it }
        }
        runCurrent()
        stored = detail()
        signals.tryEmit(Unit)
        runCurrent()

        assertEquals(listOf(detail()), shown)
        job.cancel()
    }

    @Test
    fun `a changed detail is emitted in place and an unchanged one is not repeated`() = runTest {
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var stored = detail(L1TxUiStatus.PENDING)
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch { sdkTxDetailFeed(load = { stored }, refreshSignals = signals).collect { shown += it } }
        runCurrent()

        signals.tryEmit(Unit) // nothing changed
        runCurrent()
        stored = detail(L1TxUiStatus.INSTANT_LOCKED) // the IS lock flips its display row
        signals.tryEmit(Unit)
        runCurrent()

        assertEquals(listOf(detail(L1TxUiStatus.PENDING), detail(L1TxUiStatus.INSTANT_LOCKED)), shown)
        job.cancel()
    }

    @Test
    fun `a later failed read keeps what is shown and is retried until a read succeeds`() = runTest {
        // A display-row correction can be the last signal: a read that fails on it must not
        // leave the sheet on the old detail until some other signal comes.
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var stored: SdkTxDetail? = detail()
        var reads = 0
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(load = { reads++; stored }, refreshSignals = signals, firstPoll = 1.seconds)
                .collect { shown += it }
        }
        runCurrent()

        stored = null // the read on the correction's signal fails
        signals.tryEmit(Unit)
        runCurrent()
        assertEquals(listOf(detail()), shown)

        stored = detail(L1TxUiStatus.IN_BLOCK) // the corrected detail, readable again
        advanceTimeBy(1_001)

        assertEquals(listOf(detail(), detail(L1TxUiStatus.IN_BLOCK)), shown)
        // found again: polling stops until the next signal
        val readsWhenFound = reads
        advanceTimeBy(60_000)
        assertEquals(readsWhenFound, reads)
        job.cancel()
    }
}
