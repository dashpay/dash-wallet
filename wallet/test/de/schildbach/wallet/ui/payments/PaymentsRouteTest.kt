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

package de.schildbach.wallet.ui.payments

import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.advancedModeFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PaymentsRouteTest {
    @Test
    fun `every payments entry point opens the payments screen with its transition`() {
        // Both modes: Basic mode is the same screen with the Advanced-mode balances hidden.
        val route = paymentsRoute()
        assertEquals(R.id.advancedPaymentsFragment, route.destinationId)
        assertEquals(R.anim.slide_in_bottom, route.enterAnim)
        assertEquals(R.anim.slide_out_bottom, route.popExitAnim)
    }

    @Test
    fun `an unreadable setting is Basic mode`() = runBlocking {
        // What the payments pages read while the setting cannot be read.
        val advanced = advancedModeFlow(
            flow { throw IOException("datastore unreadable") },
            retryDelayMs = { 0L }
        ).first()
        assertFalse(advanced)
    }

    @Test
    fun `an unset setting is Basic mode`() = runBlocking {
        assertFalse(advancedModeFlow(flow { emit(null) }).first())
    }

    @Test
    fun `both payments screens highlight the payments item`() {
        assertTrue(isPaymentsDestination(R.id.paymentsFragment))
        assertTrue(isPaymentsDestination(R.id.advancedPaymentsFragment))
        assertFalse(isPaymentsDestination(R.id.walletFragment))
    }
}
