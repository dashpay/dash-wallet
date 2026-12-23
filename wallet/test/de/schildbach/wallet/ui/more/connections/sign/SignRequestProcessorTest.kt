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

package de.schildbach.wallet.ui.more.connections.sign

import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SignRequestProcessorTest {
    private val signer = FakeSigner()
    private val store = FakeStore()
    private val network = DashConnectNetwork.TESTNET

    /** A new processor over the same store, as after a restart. */
    private fun TestScope.processor() = SignRequestProcessor(signer, store, backgroundScopeOf(this))

    private fun backgroundScopeOf(scope: TestScope) =
        kotlinx.coroutines.CoroutineScope(scope.coroutineContext + kotlinx.coroutines.SupervisorJob())

    private suspend fun SignRequestProcessor.approve(check: suspend () -> Unit = {}, onSigned: () -> Unit = {}) =
        approve(network, TRANSITION, signer.review(TRANSITION), check, onSigned = onSigned)

    private suspend fun stored(state: SignRecordState) = store.addIfAbsent(
        SignRecord(network, transitionHash(TRANSITION), OWNER, TX_ID, SIGNED_BYTES, state, PROCESS, 1)
    )

    @Test
    fun `signs, stores, marks as sent, submits and records the confirmation, in that order`() = runTest {
        signer.onSubmit = { assertEquals(SignRecordState.SENT, store.records.single().state) }
        val result = processor().approve(
            check = { assertTrue(store.records.isEmpty() && signer.signedWith.isEmpty()) },
            onSigned = { assertEquals(SignRecordState.SIGNED, store.records.single().state) }
        )
        assertEquals(SubmitResult.Confirmed(TX_ID, alreadyDone = false), result)
        assertEquals(listOf(SignRecordState.SIGNED, SignRecordState.SENT, SignRecordState.CONFIRMED), store.states)
        assertEquals(listOf(SIGNED_BYTES.toList() to false), signer.submissions)
        assertEquals(listOf(signer.key.id), signer.signedWith)
        assertEquals(0, store.records.single().signedBytes.size)
    }

    @Test
    fun `a refused check signs and stores nothing`() = runTest {
        try {
            processor().approve(check = { throw IllegalStateException("locked") })
            fail()
        } catch (e: IllegalStateException) {
            assertEquals("locked", e.message)
        }
        assertTrue(signer.signedWith.isEmpty() && store.records.isEmpty() && signer.submissions.isEmpty())
    }

    @Test
    fun `nothing is submitted when the signed bytes cannot be stored`() = runTest {
        store.writeError = { IOException("disk full") }
        try {
            processor().approve()
            fail()
        } catch (e: IOException) {
            assertTrue(signer.submissions.isEmpty() && store.records.isEmpty())
        }
    }

    @Test
    fun `a request whose sent mark cannot be stored is not sent and stays signed`() = runTest {
        store.writeError = { state -> IOException("disk full").takeIf { state == SignRecordState.SENT } }
        assertEquals(SubmitResult.NotSent, processor().approve())
        assertTrue(signer.submissions.isEmpty())
        assertEquals(SignRecordState.SIGNED, store.records.single().state)
    }

    @Test
    fun `only the run that wrote a signed record knows that nothing was sent`() = runTest {
        signer.outcome = { SubmitOutcome.NotSent }
        val first = processor()
        assertEquals(SubmitResult.NotSent, first.approve())
        val record = first.find(network, TRANSITION)!!
        assertFalse(first.mayHaveBeenSent(record))
        first.resume(record)
        assertEquals(listOf(false, false), signer.submissions.map { it.second })

        val restarted = processor()
        assertTrue(restarted.mayHaveBeenSent(record))
        assertTrue(restarted.resume(record) is SubmitResult.Pending)
        assertTrue(signer.submissions.last().second)
    }

    @Test
    fun `a refusal that comes while another screen waits for the result reaches that screen`() = runTest {
        val broadcast = CompletableDeferred<Unit>()
        signer.onSubmit = { broadcast.await() }
        signer.outcome = { SubmitOutcome.Rejected("code 1") }
        val processor = processor()
        val first = async { processor.approve() }
        runCurrent()
        val reopened = async { processor.resume(store.records.single()) }
        runCurrent()
        broadcast.complete(Unit)
        assertEquals(SubmitResult.Rejected("code 1"), first.await())
        assertEquals(SubmitResult.Rejected("code 1"), reopened.await())
        assertEquals(1, signer.submissions.size)
    }

    @Test
    fun `a wallet reset during the signature leaves no record`() = runTest {
        try {
            processor().approve(
                network,
                TRANSITION,
                signer.review(TRANSITION),
                checkBeforeSigning = {},
                checkBeforeStoring = { throw IllegalStateException("reset") }
            )
            fail()
        } catch (e: IllegalStateException) {
            assertEquals(1, signer.signedWith.size)
        }
        assertTrue(store.records.isEmpty() && signer.submissions.isEmpty())
    }

    @Test
    fun `a cancellation from inside the SDK is a lost outcome, not the end of the work`() = runTest {
        signer.outcome = { throw CancellationException("closing") }
        assertTrue(processor().approve() is SubmitResult.Pending)
        assertEquals(SignRecordState.SENT, store.records.single().state)
    }

    @Test
    fun `an unreadable store never leads to a signature`() = runTest {
        store.readError = IOException("corrupt")
        try {
            processor().approve()
            fail()
        } catch (e: RecordsUnreadableException) {
            assertTrue(signer.signedWith.isEmpty())
        }
    }

    @Test
    fun `killed after storing, the next process sends the same bytes and cannot rule out a first copy`() = runTest {
        stored(SignRecordState.SIGNED)
        val processor = processor()
        assertEquals(
            SubmitResult.Confirmed(TX_ID, alreadyDone = false),
            processor.resume(processor.find(network, TRANSITION)!!)
        )
        assertEquals(listOf(SIGNED_BYTES.toList() to true), signer.submissions)
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `killed while sending, the next process sends the same bytes and says a copy may be out`() = runTest {
        stored(SignRecordState.SENT)
        val processor = processor()
        assertEquals(
            SubmitResult.Confirmed(TX_ID, alreadyDone = false),
            processor.resume(processor.find(network, TRANSITION)!!)
        )
        assertEquals(listOf(SIGNED_BYTES.toList() to true), signer.submissions)
        assertTrue(signer.signedWith.isEmpty())
    }

    @Test
    fun `approving a request that already has a record sends its bytes and does not sign again`() = runTest {
        stored(SignRecordState.SENT)
        processor().approve(check = { fail("nothing is signed, so there is nothing to check") })
        assertTrue(signer.signedWith.isEmpty())
        assertEquals(true, signer.submissions.single().second)
    }

    @Test
    fun `a confirmed request is done and sends nothing`() = runTest {
        stored(SignRecordState.CONFIRMED)
        assertEquals(SubmitResult.Confirmed(TX_ID, alreadyDone = true), processor().approve())
        assertTrue(signer.submissions.isEmpty() && signer.signedWith.isEmpty())
    }

    @Test
    fun `not sent goes back to signed only when no earlier copy may be out`() = runTest {
        signer.outcome = { SubmitOutcome.NotSent }
        assertEquals(SubmitResult.NotSent, processor().approve())
        assertEquals(SignRecordState.SIGNED, store.records.single().state)

        store.records.clear()
        val sent = stored(SignRecordState.SENT)
        assertEquals(SubmitResult.Pending(TX_ID), processor().resume(sent))
        assertEquals(SignRecordState.SENT, store.records.single().state)
    }

    @Test
    fun `an unknown outcome and an unexpected error both stay pending`() = runTest {
        signer.outcome = { SubmitOutcome.Pending }
        assertEquals(SubmitResult.Pending(TX_ID), processor().approve())
        listOf(IllegalStateException("native"), OutOfMemoryError()).forEach { error ->
            signer.outcome = { throw error }
            assertEquals(SubmitResult.Pending(TX_ID), processor().resume(store.records.single()))
        }
        assertEquals(SignRecordState.SENT, store.records.single().state)
        assertEquals(1, signer.signedWith.size)
    }

    @Test
    fun `a request refused for good is never signed again, one without credits can be`() = runTest {
        listOf(
            Triple(SubmitOutcome.Stale, SubmitResult.Stale, 1),
            Triple(SubmitOutcome.Rejected("no"), SubmitResult.Rejected("no"), 1),
            Triple(SubmitOutcome.InsufficientCredits, SubmitResult.InsufficientCredits, 2)
        ).forEach { (outcome, result, signatures) ->
            store.reset()
            signer.signedWith.clear()
            signer.outcome = { outcome }
            assertEquals(result, processor().approve())
            assertTrue(store.records.isEmpty())
            assertEquals(result, processor().approve())
            assertEquals(signatures, signer.signedWith.size)
        }
    }

    @Test
    fun `an outcome that cannot be recorded is still reported and stays safe to resume`() = runTest {
        store.writeError = { state -> IOException("disk full").takeIf { state == SignRecordState.CONFIRMED } }
        assertEquals(SubmitResult.Confirmed(TX_ID, alreadyDone = false), processor().approve())
        assertEquals(SignRecordState.SENT, store.records.single().state)
    }

    @Test
    fun `a record that a wallet reset removed sends nothing and stays pending while a copy may be out`() = runTest {
        // An earlier run's "signed" proves nothing either: the store may be an older copy of itself.
        listOf(SignRecordState.SENT, SignRecordState.SIGNED).forEach { state ->
            val record = stored(state)
            store.reset()
            assertEquals(SubmitResult.Pending(TX_ID), processor().resume(record))
        }
        assertTrue(signer.submissions.isEmpty())
    }

    @Test
    fun `a removed record stays pending although the caller saw it before anything was sent`() = runTest {
        signer.outcome = { SubmitOutcome.NotSent }
        val processor = processor()
        processor.approve()
        val record = store.records.single()
        store.reset()
        // Another screen may have sent it after the caller read it.
        assertFalse(processor.mayHaveBeenSent(record))
        assertEquals(SubmitResult.Pending(TX_ID), processor.resume(record))
        assertEquals(1, signer.submissions.size)
    }

    @Test
    fun `a sent mark that cannot be stored is no proof that an earlier run sent nothing`() = runTest {
        val record = stored(SignRecordState.SIGNED)
        store.writeError = { state -> IOException("disk full").takeIf { state == SignRecordState.SENT } }
        assertEquals(SubmitResult.Pending(TX_ID), processor().resume(record))
        assertTrue(signer.submissions.isEmpty())
    }

    @Test
    fun `two screens approving the same request sign and send it once`() = runTest {
        val processor = processor()
        val results = supervisorScope { List(2) { async { processor.approve() } }.awaitAll() }
        assertEquals(1, signer.signedWith.size)
        assertEquals(1, signer.submissions.size)
        assertEquals(listOf(false, true), results.map { (it as SubmitResult.Confirmed).alreadyDone })
    }

    @Test
    fun `closing the screen does not lose the outcome of a broadcast`() = runTest {
        val broadcast = CompletableDeferred<Unit>()
        signer.onSubmit = { broadcast.await() }
        val screen = launch { processor().approve() }
        runCurrent()
        screen.cancelAndJoin()
        broadcast.complete(Unit)
        runCurrent()
        assertEquals(SignRecordState.CONFIRMED, store.records.single().state)
    }

    @Test
    fun `records are kept per network`() = runTest {
        stored(SignRecordState.CONFIRMED)
        assertNull(processor().find(DashConnectNetwork.MAINNET, TRANSITION))
    }
}
