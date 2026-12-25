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

import de.schildbach.wallet.service.platform.sdk.CORE_MIN_IDENTITY_TOP_UP_DUFFS
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendDestination
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.money.Dash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

class SignTopUpTest {
    private val cost = SignCost(credits(50_000_000_000), credits(8_000_000))
    private val balance = credits(1_008_000_000)
    private val amount = topUpAmounts(cost, balance)!!.second
    private val needed = cost.total

    private val wallet = FakeWallet().also { it.balance = balance }
    private val history = FakeHistory()
    private val core = flowOf<Dash?>(Dash(1_000_000_000))
    private val sends = mockk<ExternalSendService> {
        coEvery { estimateFee(SendBalance.CORE, SendBalance.IDENTITY) } returns FeeEstimate(Dash(300), true)
        every { observeBalance(any()) } returns core
    }
    private var platformMax: Dash? = Dash(1_000_000_000)
    private var shieldedMax: suspend () -> Dash? = { Dash(1_000_000_000) }

    /** MockK cannot return a [Dash], which is a value class, from a suspending function. */
    private val service = object : ExternalSendService by sends {
        override suspend fun maxSendable(source: SendBalance, destinationKind: SendBalance): Dash? =
            if (source == SendBalance.PLATFORM) platformMax else shieldedMax()
    }
    private val awaited = FakeAwaited()
    private val topUp get() = WalletSignTopUp(service, wallet, history, awaited)

    private fun credits(value: Long) = BigInteger.valueOf(value)

    private fun sending(vararg results: ExternalSendResult, onSent: () -> Unit = {}) {
        val left = results.toMutableList()
        coEvery { sends.send(any(), any(), any(), any(), any()) } answers {
            onSent()
            left.removeAt(0)
        }
    }

    private suspend fun offered() = topUp.offer(OWNER, cost, balance)!!.sources.map { it.balance }

    private suspend fun pay(source: SendBalance = SendBalance.CORE, check: suspend () -> Unit = {}) =
        topUp.pay(WALLET, OWNER, source, amount, needed, check)

    @Test
    fun `the shortfall is what is missing, and the top-up a little more`() {
        assertNull(topUpAmounts(cost, cost.total))
        val (shortfall, paid) = topUpAmounts(cost, balance)!!
        assertEquals(Dash(49_000_000), shortfall)
        assertTrue(paid.duffs - shortfall.duffs in 1..100_000)
    }

    @Test
    fun `a small shortfall is topped up by at least what Platform takes`() {
        val (shortfall, paid) = topUpAmounts(cost, cost.total - BigInteger.ONE)!!
        assertEquals("one credit is a whole duff", Dash(1), shortfall)
        assertTrue(paid.duffs >= CORE_MIN_IDENTITY_TOP_UP_DUFFS)
    }

    @Test
    fun `an amount no wallet can hold does not overflow`() {
        val (shortfall, paid) = topUpAmounts(SignCost(BigInteger.TWO.pow(64), BigInteger.ZERO), BigInteger.ZERO)!!
        assertTrue(shortfall.duffs > 0 && paid.duffs >= shortfall.duffs)
    }

    @Test
    fun `only balances that can pay all of it and their fee are offered`() = runTest {
        assertEquals(
            listOf(SendBalance.CORE, SendBalance.PLATFORM, SendBalance.SHIELDED),
            offered()
        )
        every { sends.observeBalance(SendBalance.CORE) } returns flowOf(null, amount)
        platformMax = Dash(amount.duffs - 1)
        shieldedMax = { amount }
        assertEquals(listOf(SendBalance.SHIELDED), offered())
        every { sends.observeBalance(SendBalance.CORE) } returns flowOf(Dash(amount.duffs + 300))
        assertEquals(listOf(SendBalance.CORE, SendBalance.SHIELDED), offered())
    }

    @Test
    fun `an unknown balance or fee is not offered, and does not hold the sheet up`() = runTest {
        coEvery { sends.estimateFee(any(), any()) } returns null
        platformMax = null
        shieldedMax = { awaitCancellation() }
        assertTrue(offered().isEmpty())
        assertNull("nothing is missing", topUp.offer(OWNER, cost, cost.total))
    }

    @Test
    fun `the top-up pays this wallet's identity and waits for the credits`() = runTest {
        sending(ExternalSendResult.Sent(null)) { wallet.balance = needed }
        assertEquals(TopUpResult.ARRIVED, pay())
        coVerify(exactly = 1) {
            sends.send(SendBalance.CORE, SendDestination.Identity(OWNER), amount, false, WALLET)
        }
        assertTrue("Core has a row of its own", history.topUps.isEmpty())
    }

    @Test
    fun `credits that do not arrive leave the result open`() = runTest {
        sending(ExternalSendResult.Sent(null))
        assertEquals(TopUpResult.UNKNOWN, pay())
    }

    @Test
    fun `a refused top-up says that nothing was spent`() = runTest {
        sending(ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS))
        assertEquals(TopUpResult.NOT_SENT, pay())
    }

    @Test
    fun `credits that arrived meanwhile are not paid again`() = runTest {
        wallet.balance = needed
        assertEquals(TopUpResult.NOT_NEEDED, pay())
        coVerify(exactly = 0) { sends.send(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an earlier top-up counts, and another is paid only once that one proved too small`() = runTest {
        val earlier = ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)
        sending(earlier) { wallet.balance = needed }
        assertEquals(TopUpResult.NOT_NEEDED, pay())

        wallet.balance = balance
        var sent = 0
        sending(earlier, ExternalSendResult.Sent(null)) {
            wallet.balance = if (++sent == 2) needed else balance + BigInteger.ONE
        }
        assertEquals(TopUpResult.ARRIVED, pay())
        assertEquals(2, sent)

        wallet.balance = balance
        sending(earlier)
        assertEquals("the earlier credits are still on their way", TopUpResult.UNKNOWN, pay())
        wallet.balance = null
        sending(earlier)
        assertEquals("nothing to compare with", TopUpResult.UNKNOWN, pay())
    }

    @Test
    fun `each payment is checked right before it, after the balance is read`() = runTest {
        val refused = IllegalStateException("expired")
        suspend fun payRefusing(at: Int): Boolean {
            var checks = 0
            return try {
                pay { if (++checks == at) throw refused }
                false
            } catch (e: IllegalStateException) {
                e === refused
            }
        }
        var sent = 0
        sending(ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)) {
            sent++
            wallet.balance = balance + BigInteger.ONE
        }
        assertTrue(payRefusing(at = 1))
        assertEquals(0, sent)
        assertTrue(payRefusing(at = 2))
        assertEquals("the earlier one was completed, and nothing paid on top", 1, sent)
        wallet.balance = needed
        assertFalse("nothing is paid, so nothing is asked", payRefusing(at = 1))
    }

    @Test
    fun `after a top-up that has not arrived no balance is preselected until its credits show`() = runTest {
        suspend fun offer(credits: BigInteger = balance, identity: String = OWNER) =
            topUp.offer(identity, cost, credits)
        assertEquals(SendBalance.CORE, offer()!!.preselected)
        sending(ExternalSendResult.MayHaveGoneThrough, ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS))
        assertEquals(TopUpResult.UNKNOWN, pay(SendBalance.PLATFORM))
        assertTrue(offer()!!.mayRepeat)
        assertNull(offer()!!.preselected)
        assertFalse("another identity", offer(identity = OTHER_IDENTITY)!!.mayRepeat)
        assertEquals(TopUpResult.NOT_SENT, pay())
        assertTrue("the first one may still arrive", offer()!!.mayRepeat)
        val less = balance + BigInteger.ONE
        sending(ExternalSendResult.Sent(null)) { wallet.balance = less }
        assertEquals(TopUpResult.ARRIVED, topUp.pay(WALLET, OWNER, SendBalance.CORE, amount, less) {})
        assertTrue("a smaller one that arrived does not settle it", offer(less)!!.mayRepeat)
        assertNull(offer(needed))
        assertFalse(offer()!!.mayRepeat)
    }

    @Test
    fun `a top-up is marked before it is sent, and never sent without the mark`() = runTest {
        sending(ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS)) {
            assertEquals("it can be closed from here on", listOf(OWNER to needed), awaited.marks.values.toList())
        }
        assertEquals(TopUpResult.NOT_SENT, pay())
        assertTrue(awaited.marks.isEmpty())

        sending(ExternalSendResult.Sent(null)) { wallet.balance = needed }
        assertEquals(TopUpResult.ARRIVED, pay())
        assertTrue(awaited.marks.isEmpty())

        wallet.balance = balance
        awaited.error = java.io.IOException("disk full")
        var sent = false
        sending(ExternalSendResult.Sent(null)) { sent = true }
        try {
            pay()
            fail("must not be paid")
        } catch (e: java.io.IOException) {
            assertFalse(sent)
        }
    }

    @Test
    fun `the last check comes after the mark, and a refusal takes the mark back`() = runTest {
        sending(ExternalSendResult.Sent(null))
        try {
            pay {
                assertEquals(listOf(OWNER to needed), awaited.marks.values.toList())
                throw IllegalStateException("expired")
            }
            fail("must not be paid")
        } catch (e: IllegalStateException) {
            assertTrue(awaited.marks.isEmpty())
        }
        coVerify(exactly = 0) { sends.send(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refused top-up takes back its own mark only, whatever another one did meanwhile`() = runTest {
        sending(ExternalSendResult.NotSent(NotSentReason.IN_PROGRESS)) {
            runBlocking { awaited.await("another", OWNER, needed) }
        }
        assertEquals(TopUpResult.NOT_SENT, pay())
        assertEquals(setOf("another"), awaited.marks.keys)
        assertTrue(topUp.offer(OWNER, cost, balance)!!.mayRepeat)
    }

    @Test
    fun `a top-up that arrived leaves the mark of a smaller one that has not`() = runTest {
        awaited.await("another", OWNER, needed - BigInteger.ONE)
        sending(ExternalSendResult.Sent(null)) { wallet.balance = needed }
        assertEquals(TopUpResult.ARRIVED, pay())
        assertEquals(setOf("another"), awaited.marks.keys)
    }

    @Test
    fun `a top-up that has not arrived is marked, also when another one settled the mark meanwhile`() = runTest {
        sending(ExternalSendResult.Sent(null)) { awaited.marks.clear() }
        assertEquals(TopUpResult.UNKNOWN, pay())
        assertEquals(listOf(OWNER to needed), awaited.marks.values.toList())
    }

    @Test
    fun `a top-up from Platform gets its own row, once it was sent`() = runTest {
        sending(ExternalSendResult.Sent(null)) { wallet.balance = needed }
        pay(SendBalance.PLATFORM)
        assertEquals(listOf(amount), history.topUps)
        wallet.balance = balance
        sending(ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS))
        pay(SendBalance.PLATFORM)
        assertEquals(1, history.topUps.size)
        sending(ExternalSendResult.MayHaveGoneThrough) { wallet.balance = needed }
        assertEquals(TopUpResult.ARRIVED, pay(SendBalance.PLATFORM))
        assertEquals("its credits are there", 2, history.topUps.size)
        history.error = java.io.IOException("disk full")
        wallet.balance = balance
        sending(ExternalSendResult.Sent(null)) { wallet.balance = needed }
        assertEquals("the money moved all the same", TopUpResult.ARRIVED, pay(SendBalance.PLATFORM))
    }
}
