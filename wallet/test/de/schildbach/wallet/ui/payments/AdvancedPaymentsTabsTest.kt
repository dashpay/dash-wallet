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

import de.schildbach.wallet.ui.payments.PaymentsFragment.Companion.ACTIVE_TAB_INTERNAL
import de.schildbach.wallet.ui.payments.PaymentsFragment.Companion.ACTIVE_TAB_PAY
import de.schildbach.wallet.ui.payments.PaymentsFragment.Companion.ACTIVE_TAB_RECEIVE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedPaymentsTabsTest {
    private val twoTabs = listOf(ACTIVE_TAB_RECEIVE, ACTIVE_TAB_PAY)
    private val threeTabs = listOf(ACTIVE_TAB_RECEIVE, ACTIVE_TAB_INTERNAL, ACTIVE_TAB_PAY)

    @Test
    fun `Internal is always shown where Platform is supported, whatever the shielded flag`() {
        assertEquals(threeTabs, advancedPaymentsTabIds(supportsPlatform = true))
        assertEquals(twoTabs, advancedPaymentsTabIds(supportsPlatform = false))
    }

    @Test
    fun `Basic mode shows Internal only with Platform and the shielded flag on`() {
        // Unlike Advanced, Basic also needs the shielded flag (v12.0.3 behaviour).
        assertEquals(threeTabs, PaymentsFragment.tabIdsFor(basicShowsInternalTab(true, shieldedFlag = true)))
        assertEquals(twoTabs, PaymentsFragment.tabIdsFor(basicShowsInternalTab(true, shieldedFlag = false)))
        assertEquals(twoTabs, PaymentsFragment.tabIdsFor(basicShowsInternalTab(true, shieldedFlag = null)))
        assertEquals(twoTabs, PaymentsFragment.tabIdsFor(basicShowsInternalTab(false, shieldedFlag = true)))
    }

    @Test
    fun `the payments screen's tabs follow the mode`() {
        // Advanced mode: Internal wherever Platform is supported, whatever the flag.
        for (flag in listOf(true, false, null)) {
            assertEquals(threeTabs, paymentsTabIds(supportsPlatform = true, advancedMode = true, shieldedFlag = flag))
        }
        assertEquals(twoTabs, paymentsTabIds(supportsPlatform = false, advancedMode = true, shieldedFlag = true))
        // Basic mode: Internal (Core <-> Shielded) only with the shielded flag read as on.
        assertEquals(threeTabs, paymentsTabIds(supportsPlatform = true, advancedMode = false, shieldedFlag = true))
        assertEquals(twoTabs, paymentsTabIds(supportsPlatform = true, advancedMode = false, shieldedFlag = false))
        assertEquals(twoTabs, paymentsTabIds(supportsPlatform = true, advancedMode = false, shieldedFlag = null))
        assertEquals(twoTabs, paymentsTabIds(supportsPlatform = false, advancedMode = false, shieldedFlag = true))
    }

    @Test
    fun `a stored Internal tab opens Receive when Basic mode has two tabs`() {
        val basicTwoTabs = PaymentsFragment.tabIdsFor(showInternalTab = false)
        assertEquals(0, AdvancedPaymentsFragment.positionOf(basicTwoTabs, ACTIVE_TAB_INTERNAL))
        assertEquals(ACTIVE_TAB_RECEIVE, basicTwoTabs[0])
        assertEquals(1, AdvancedPaymentsFragment.positionOf(basicTwoTabs, ACTIVE_TAB_PAY))
    }

    @Test
    fun `a tab that is not shown falls back to the first page`() {
        assertEquals(1, AdvancedPaymentsFragment.positionOf(threeTabs, ACTIVE_TAB_INTERNAL))
        assertEquals(2, AdvancedPaymentsFragment.positionOf(threeTabs, ACTIVE_TAB_PAY))
        assertEquals(1, AdvancedPaymentsFragment.positionOf(twoTabs, ACTIVE_TAB_PAY))
        assertEquals(0, AdvancedPaymentsFragment.positionOf(twoTabs, ACTIVE_TAB_INTERNAL))
    }

    @Test
    fun `page item ids never reuse the positional ids of earlier releases`() {
        // Earlier releases keyed the pages by position: 0 Receive, 1 Internal, 2 Send.
        val positional = threeTabs.indices.map { it.toLong() }
        val ids = threeTabs.map { AdvancedPaymentsFragment.pageItemId(it) }
        assertTrue(ids.none { it in positional })
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `the bottom navigation shows on the Receive and Send tabs, not on Internal`() {
        assertTrue(AdvancedPaymentsFragment.showsBottomNavigation(ACTIVE_TAB_RECEIVE))
        assertTrue(AdvancedPaymentsFragment.showsBottomNavigation(ACTIVE_TAB_PAY))
        assertFalse(AdvancedPaymentsFragment.showsBottomNavigation(ACTIVE_TAB_INTERNAL))
    }
}
