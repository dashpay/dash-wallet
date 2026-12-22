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

package de.schildbach.wallet.ui.payments.username

import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.FIXTURE_WALLET_ID_HEX
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UsernamePayExecutorTest {
    private fun request() = ShieldedTipSendRequest(
        ShieldedPaySource.SHIELDED,
        "bob",
        null,
        ContactTipReview(
            FIXTURE_WALLET_ID_HEX,
            ShieldedTipReview(
                ShieldedTipRecipient(ByteArray(32) { 1 }, ByteArray(43) { 2 }),
                ShieldedTipRecipientChange.New,
                false
            ),
            ShieldedPaySource.SHIELDED
        ),
        plannedForTest(feeCredits = 1_000, recipientCredits = 5_000_000)
    )

    private val marker = FakeInFlightMarker()

    private fun TestScope.executor(send: suspend (ShieldedTipSendRequest) -> ShieldedTipSendResult) =
        UsernamePayExecutor(send, marker, TestScope(UnconfinedTestDispatcher(testScheduler)))

    @Test
    fun oneSendAtATime_untilItsOutcomeIsAcknowledged() = runTest {
        val gate = CompletableDeferred<Unit>()
        var sends = 0
        val executor = executor {
            sends++
            gate.await()
            ShieldedTipSendResult.Sent
        }
        val first = request()
        assertTrue(executor.submit(first))
        assertFalse(executor.submit(request()))
        gate.complete(Unit)
        val finished = executor.state.value as UsernamePayExecution.Finished
        assertEquals(ShieldedTipSendResult.Sent, finished.result)
        assertFalse("an unacknowledged outcome is never replaced", executor.submit(request()))
        executor.acknowledge(finished)
        assertEquals(UsernamePayExecution.Idle, executor.state.value)
        assertEquals(1, sends)
    }

    @Test
    fun theMarker_isWrittenBeforeTheSend_andKeptUntilAnOutcomeIsAcknowledged() = runTest {
        var markedWhenSent: Boolean? = null
        val executor = executor {
            markedWhenSent = marker.set
            ShieldedTipSendResult.MayHaveGoneThrough
        }
        assertTrue(executor.submit(request()))
        assertEquals(true, markedWhenSent)
        assertTrue("kept through an unknown outcome", marker.set)
        executor.acknowledge(executor.state.value)
        assertFalse(marker.set)
        assertEquals(UsernamePayExecution.Idle, executor.state.value)
    }

    @Test
    fun aNotSentOutcome_clearsTheMarkerAtOnce() = runTest {
        val executor = executor { ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.PENDING) }
        assertTrue(executor.submit(request()))
        assertFalse(marker.set)
    }

    @Test
    fun aMarkerThatCannotBeWritten_sendsNothing() = runTest {
        marker.failWrites = true
        var sends = 0
        val executor = executor {
            sends++
            ShieldedTipSendResult.Sent
        }
        assertTrue(executor.submit(request()))
        assertEquals(0, sends)
        assertEquals(
            ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC),
            (executor.state.value as UsernamePayExecution.Finished).result
        )
    }

    @Test
    fun aMarkerLeftByAPreviousProcess_orUnreadable_isAnInterruption_thatBlocksSending() = runTest {
        marker.set = true
        val restored = executor { ShieldedTipSendResult.Sent }
        assertEquals(UsernamePayExecution.InterruptedByRestart, restored.state.value)
        assertFalse(restored.submit(request()))
        restored.acknowledge(UsernamePayExecution.InterruptedByRestart)
        assertFalse(marker.set)
        assertEquals(UsernamePayExecution.Idle, restored.state.value)

        marker.failReads = true
        assertEquals(UsernamePayExecution.InterruptedByRestart, executor { ShieldedTipSendResult.Sent }.state.value)
    }

    @Test
    fun aSendThatThrows_mayHaveGoneThrough() = runTest {
        val executor = executor { throw IllegalStateException("?") }
        assertTrue(executor.submit(request()))
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            (executor.state.value as UsernamePayExecution.Finished).result
        )
    }

    @Test
    fun aSendOfAWipedWallet_publishesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val executor = executor {
            gate.await()
            ShieldedTipSendResult.Sent
        }
        assertTrue(executor.submit(request()))
        executor.forgetWalletState()
        assertFalse("the wipe clears the marker", marker.set)
        gate.complete(Unit)
        assertEquals(UsernamePayExecution.Idle, executor.state.value)
        assertFalse("a send of the wiped wallet touches no marker", marker.set)
    }
}
