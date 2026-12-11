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

import android.app.Application
import android.os.Bundle
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavOptions
import androidx.navigation.Navigator
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.ui.payments.send.ExternalSendViewModel
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The lock screen's quick entry points (Quick Receive, the quick send) are restricted by an
 * argument their own graphs give the start destination, read by the view model from its
 * SavedStateHandle. These read that argument from the inflated graphs, so renaming it or
 * changing its default fails here, not only in the view model tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class QuickEntryGraphsTest {

    /** Inflates destinations without a FragmentManager: only the graph's structure is under test. */
    private class StructureNavigator(private val name: String) : Navigator<NavDestination>() {
        override fun createDestination(): NavDestination = NavDestination(name)

        override fun navigate(
            destination: NavDestination,
            args: Bundle?,
            navOptions: NavOptions?,
            navigatorExtras: Extras?
        ): NavDestination? = destination

        override fun popBackStack(): Boolean = true
    }

    private fun graph(id: Int): NavGraph {
        val controller = NavController(ApplicationProvider.getApplicationContext())
        for (name in listOf("fragment", "dialog")) {
            controller.navigatorProvider.addNavigator(name, StructureNavigator(name))
        }
        return controller.navInflater.inflate(id)
    }

    private fun NavGraph.startDestination(): NavDestination = requireNotNull(findNode(startDestinationId))

    private fun NavDestination.defaultFlag(name: String): Boolean? = arguments[name]?.defaultValue as? Boolean

    @Test
    fun quickReceive_showsBasicTabsOnly_evenInAdvancedMode() = runBlocking {
        val start = graph(R.navigation.nav_quick_receive).startDestination()
        val quickReceive = start.defaultFlag(ReceiveViewModel.ARG_QUICK_RECEIVE)

        assertEquals(true, quickReceive)
        // The tabs follow Basic mode with the Advanced mode setting on.
        assertFalse(ReceiveViewModel.tabModeFor(quickReceive == true, flowOf(true)).first())
    }

    @Test
    fun quickSend_startsTheRestrictedExternalSend() {
        val start = graph(R.navigation.nav_quick_send).startDestination()

        assertEquals(R.id.externalSendFragment, start.id)
        assertEquals(true, start.defaultFlag(ExternalSendViewModel.ARG_QUICK_SEND))
    }

    @Test
    fun theMainGraph_setsNeitherRestriction() {
        val home = graph(R.navigation.nav_home)
        val externalSend = requireNotNull(home.findNode(R.id.externalSendFragment))

        assertNotEquals(true, externalSend.defaultFlag(ExternalSendViewModel.ARG_QUICK_SEND))
        for (node in home) {
            assertNotEquals(node.toString(), true, node.defaultFlag(ReceiveViewModel.ARG_QUICK_RECEIVE))
        }
    }
}
