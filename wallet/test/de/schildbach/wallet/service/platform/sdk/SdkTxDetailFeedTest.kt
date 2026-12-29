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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun `a failed lock-recipient read keeps the recipient shown and reads again`() = runTest {
        // #1710 re-review: a failed read is unknown, not "no recipient recorded".
        val withRecipient = detail().copy(
            assetLockKind = AssetLockKind.TOPUP_EXTERNAL,
            identityRecipient = "EeEuq3fullidentityidfs17jG"
        )
        val unread = withRecipient.copy(identityRecipient = null, lockRecipientUnread = true)
        var stored = withRecipient
        var reads = 0
        val shown = mutableListOf<SdkTxDetail>()
        val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val job2 = launch {
            sdkTxDetailFeed(
                load = { reads++; stored },
                refreshSignals = signals,
                firstPoll = 1.seconds,
                maxPoll = 4.seconds
            ).collect { shown += it }
        }
        runCurrent()
        advanceTimeBy(1_001)
        stored = unread
        signals.emit(Unit)
        runCurrent()
        // The recipient stays on show.
        assertEquals("EeEuq3fullidentityidfs17jG", shown.last().identityRecipient)
        // And the failed read is retried on the backoff, without a signal, until it succeeds.
        val afterFailure = reads
        stored = withRecipient
        advanceTimeBy(1_001)
        assertTrue(reads > afterFailure)
        assertEquals(withRecipient, shown.last())
        job2.cancel()
    }

    @Test
    fun `an unread refresh keeps the shown identity across identity-send kinds and an unknown kind`() = runTest {
        // #1710 third review: a read can move an identity send between someone else's and
        // undecided, or fail to tell the kind at all; the identity stays on show either way. A
        // transaction read as definitely not a lock drops it.
        val shownDetail = detail().copy(
            assetLockKind = AssetLockKind.TOPUP_EXTERNAL,
            identityRecipient = "EeEuq3fullidentityidfs17jG"
        )
        for ((loaded, keeps) in listOf(
            shownDetail.copy(assetLockKind = AssetLockKind.TOPUP_UNDECIDED, identityRecipient = null, lockRecipientUnread = true) to true,
            shownDetail.copy(assetLockKind = null, identityRecipient = null, assetLockKindUnread = true) to true,
            shownDetail.copy(assetLockKind = AssetLockKind.SHIELD_EXTERNAL, identityRecipient = null, lockRecipientUnread = true) to false,
            shownDetail.copy(assetLockKind = null, identityRecipient = null) to false
        )) {
            var stored = shownDetail
            val shown = mutableListOf<SdkTxDetail>()
            val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val job = launch {
                sdkTxDetailFeed(load = { stored }, refreshSignals = signals, firstPoll = 1.seconds, maxPoll = 4.seconds)
                    .collect { shown += it }
            }
            runCurrent()
            advanceTimeBy(1_001)
            stored = loaded
            signals.emit(Unit)
            runCurrent()
            val last = shown.last()
            if (keeps) {
                assertEquals("$loaded", "EeEuq3fullidentityidfs17jG", last.identityRecipient)
                // An unknown kind keeps the shown one; a fallback kind is the read's.
                assertEquals(loaded.assetLockKind ?: shownDetail.assetLockKind, last.assetLockKind)
            } else {
                assertEquals("$loaded", null, last.identityRecipient)
            }
            job.cancel()
        }
    }

    @Test
    fun `an unread kind keeps the shown kind and its lock, a read kind wins`() = runTest {
        // #1710 fourth review (coderabbit 5079176165): an undecidable kind falls back to the
        // undecided kind; it must not replace a shown external send, nor drop its lock info.
        val shieldLock = ShieldLockDetail(recipientAddress = "tdash1recipientaddress", amountDuffs = 60_000L, maxStatusRaw = 2)
        val shownShield = detail().copy(assetLockKind = AssetLockKind.SHIELD_EXTERNAL, shieldLock = shieldLock)
        val shownIdentity = detail().copy(
            assetLockKind = AssetLockKind.TOPUP_EXTERNAL,
            identityRecipient = "EeEuq3fullidentityidfs17jG"
        )
        val cases = listOf(
            // unread kind, fallback undecided: the shown kind and lock stay
            Triple(shownShield, shownShield.copy(assetLockKind = AssetLockKind.SHIELD_UNDECIDED, shieldLock = null, assetLockKindUnread = true), shownShield),
            Triple(
                shownIdentity,
                shownIdentity.copy(assetLockKind = AssetLockKind.TOPUP_UNDECIDED, identityRecipient = null, assetLockKindUnread = true),
                shownIdentity
            ),
            // a successful classification wins, its recipient read failing keeps only the identity
            Triple(
                shownShield,
                shownShield.copy(assetLockKind = AssetLockKind.SHIELD_UNDECIDED),
                shownShield.copy(assetLockKind = AssetLockKind.SHIELD_UNDECIDED)
            )
        )
        for ((shownDetail, loaded, expected) in cases) {
            var stored = shownDetail
            val shown = mutableListOf<SdkTxDetail>()
            val signals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val job = launch {
                sdkTxDetailFeed(load = { stored }, refreshSignals = signals, firstPoll = 1.seconds, maxPoll = 4.seconds)
                    .collect { shown += it }
            }
            runCurrent()
            advanceTimeBy(1_001)
            stored = loaded
            signals.emit(Unit)
            runCurrent()
            val last = shown.last()
            assertEquals("$loaded", expected.assetLockKind, last.assetLockKind)
            assertEquals("$loaded", expected.shieldLock, last.shieldLock)
            assertEquals("$loaded", expected.identityRecipient, last.identityRecipient)
            job.cancel()
        }
    }

    @Test
    fun `the detail already shown seeds the feed, so an unread first read keeps its recipient`() = runTest {
        // #1710 fourth review (coderabbit 5079176156): the sheet publishes a detail before the
        // feed starts; the feed's first read failing the recipient must not blank it.
        val published = detail().copy(
            assetLockKind = AssetLockKind.TOPUP_EXTERNAL,
            identityRecipient = "EeEuq3fullidentityidfs17jG"
        )
        val unread = published.copy(identityRecipient = null, lockRecipientUnread = true)
        val shown = mutableListOf<SdkTxDetail>()
        val job = launch {
            sdkTxDetailFeed(load = { unread }, refreshSignals = emptyFlow(), firstPoll = 1.seconds, maxPoll = 4.seconds, shown = published)
                .collect { shown += it }
        }
        runCurrent()
        assertEquals("EeEuq3fullidentityidfs17jG", shown.single().identityRecipient)
        job.cancel()

        // A first read equal to what is shown is not emitted again.
        val again = mutableListOf<SdkTxDetail>()
        val job2 = launch {
            sdkTxDetailFeed(load = { published }, refreshSignals = emptyFlow(), firstPoll = 1.seconds, maxPoll = 4.seconds, shown = published)
                .collect { again += it }
        }
        runCurrent()
        advanceTimeBy(1_001)
        assertTrue(again.isEmpty())
        job2.cancel()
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
