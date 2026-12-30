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

package de.schildbach.wallet.ui.more.connections

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectRequestGateTest {
    private val gate = ConnectRequestGate
    private val isUnsaid get() = runBlocking { gate.isUnsaid.first() }

    @After
    fun tearDown() = gate.resetForTest()

    @Test
    fun `one request holds the gate until it is over`() {
        val first = Any()
        assertTrue(gate.admits())
        gate.open(first)
        assertFalse(gate.admits())
        gate.close(Any())
        assertFalse("only its owner closes it", gate.admits())
        gate.close(first)
        assertTrue(gate.admits())
    }

    @Test
    fun `a refused request is said by the open sheet, or else by the app`() {
        gate.open(this)
        gate.onSheetShown()
        gate.admits()
        assertEquals(true to false, gate.refused.value to isUnsaid)
        gate.onSheetGone()
        assertTrue("the sheet went without saying it", isUnsaid)
        gate.onRefusalShown()
        assertEquals(false to false, gate.refused.value to isUnsaid)
    }

    @Test
    fun `closing a request that never had a sheet keeps what nothing has said yet`() {
        gate.open(this)
        gate.admits()
        gate.close(this)
        assertTrue(isUnsaid)
        gate.open(this)
        gate.onSheetShown()
        gate.close(this)
        assertFalse("its sheet said it", gate.refused.value)
    }

    @Test
    fun `the first link keeps its place until its screen opens, and later ones are announced`() {
        val waiting = WaitingConnectLink()
        val first = waiting.take("dashpay://connect?a", openedFromUrl = true)!!
        assertNull(waiting.take("dashpay://sign?b", openedFromUrl = true))
        assertSame(first, waiting.link)
        assertTrue(isUnsaid)
        assertFalse("nor from a scanner", gate.admits())
        waiting.handOver()
        assertNull(waiting.link)
        assertTrue("the screen of the first one can take over", gate.openIfAdmitted(this))
        assertTrue("which has not said it yet", isUnsaid)
        gate.close(this)

        waiting.take("dashpay://connect?c", openedFromUrl = false)
        waiting.handOver()
        waiting.takeBack(first)
        assertSame(first, waiting.link)
        assertFalse(gate.admits())
    }

    @Test
    fun `a waiting link does not open over a request whose screen was restored meanwhile`() {
        val waiting = WaitingConnectLink()
        val link = waiting.take("dashpay://connect?a", openedFromUrl = true)!!
        gate.open(this)
        assertFalse(waiting.open())
        assertTrue("and that is said", isUnsaid)
        waiting.takeBack(link)
        assertNull("nor does it take the gate from it", waiting.link)
        gate.close(this)

        waiting.take("dashpay://connect?b", openedFromUrl = true)
        assertTrue(waiting.open())
    }

    @Test
    fun `a request refused without any open one is said too`() {
        gate.refuse()
        assertTrue(isUnsaid)
    }
}
