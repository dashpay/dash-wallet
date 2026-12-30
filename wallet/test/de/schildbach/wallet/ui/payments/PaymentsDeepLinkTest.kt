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
import androidx.navigation.NavDeepLinkRequest
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavOptions
import androidx.navigation.Navigator
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet_test.R
import org.dash.wallet.common.util.DeepLinkDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Explore's Send Dash / Receive Dash ([DeepLinkDestination.SendDash] / [DeepLinkDestination.ReceiveDash])
 * open the payments screen every other entry point opens ([paymentsRoute]), in both modes,
 * never the older Basic screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class PaymentsDeepLinkTest {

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

    private fun homeGraph(): NavGraph {
        val controller = NavController(ApplicationProvider.getApplicationContext())
        for (name in listOf("fragment", "dialog")) {
            controller.navigatorProvider.addNavigator(name, StructureNavigator(name))
        }
        return controller.navInflater.inflate(R.navigation.nav_home)
    }

    @Test
    fun `Explore's send and receive links open the payments screen on their tab`() {
        val graph = homeGraph()
        val payments = requireNotNull(graph.findNode(paymentsRoute().destinationId))
        val basic = requireNotNull(graph.findNode(R.id.paymentsFragment))

        for ((link, tab) in listOf(
            DeepLinkDestination.SendDash(source = "explore") to PaymentsFragment.ACTIVE_TAB_PAY,
            DeepLinkDestination.ReceiveDash(source = "explore") to PaymentsFragment.ACTIVE_TAB_RECEIVE
        )) {
            assertTrue(link.toString(), payments.hasDeepLink(link.deepLink))
            assertFalse(link.toString(), basic.hasDeepLink(link.deepLink))

            // The tab and the analytics source reach the screen as its arguments.
            val match = requireNotNull(payments.matchDeepLink(NavDeepLinkRequest.Builder.fromUri(link.deepLink).build()))
            assertEquals(tab, match.matchingArgs?.getInt(PaymentsFragment.ARG_ACTIVE_TAB))
            assertEquals("explore", match.matchingArgs?.getString(PaymentsFragment.ARG_SOURCE))
        }
    }
}
