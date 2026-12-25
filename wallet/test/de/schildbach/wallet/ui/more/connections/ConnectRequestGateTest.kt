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
        assertFalse(gate.refused.value)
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
    fun `a request refused without any open one is said too`() {
        gate.refuse()
        assertTrue(isUnsaid)
    }
}
