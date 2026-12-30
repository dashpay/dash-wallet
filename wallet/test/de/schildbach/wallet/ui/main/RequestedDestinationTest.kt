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

package de.schildbach.wallet.ui.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestedDestinationTest {
    private val home = 1
    private val pay = 2

    private fun open(
        requested: String? = "requested",
        hasSavedState: Boolean = false,
        deliveredWhileWaiting: Boolean = false,
        restoredPending: String? = null
    ) = destinationToOpen(requested, hasSavedState, deliveredWhileWaiting, restoredPending)

    @Test
    fun aFreshStart_opensTheRequestedDestination() {
        assertEquals("requested", open())
        assertNull(open(requested = null))
    }

    @Test
    fun aRecreatedScreen_doesNotOpenAnAlreadyHandledDestinationAgain() {
        // Its restored stack already holds it, and the system hands back the intent's extras.
        assertNull(open(hasSavedState = true))
    }

    @Test
    fun aRestoredScreen_opensAnotherContactsPay_deliveredWhileTheWalletLoaded() {
        // Contact A's payment is restored; contact B's Pay came while the screen waited for the
        // wallet load, after the saved state: it was never handled, so it opens.
        assertEquals("payB", open(requested = "payB", hasSavedState = true, deliveredWhileWaiting = true))
        // Over an older pending one too: B is the user's latest request.
        assertEquals(
            "payB",
            open(requested = "payB", hasSavedState = true, deliveredWhileWaiting = true, restoredPending = "payA")
        )
        // B is on top of A's restored payment screen, the same destination with arguments: it
        // is not taken as already shown.
        assertFalse(requestedDestinationShown(currentDestination = pay, destination = pay, hasArgs = true))
    }

    @Test
    fun aScreenRecreatedBeforeItsColdStartRetry_opensTheSavedDestination_notTheIntentHandedBack() {
        // B's Pay came while the wallet loaded, the nav host was not ready, the retry was posted
        // (B saved), and the process was stopped before it ran. The system may hand back the
        // original launch intent (Home, or contact A): the saved B opens, not that intent.
        assertEquals("payB", open(requested = "payA", hasSavedState = true, restoredPending = "payB"))
        assertEquals("payB", open(requested = null, hasSavedState = true, restoredPending = "payB"))
        // A new intent with no destination of its own leaves the saved one to open.
        assertEquals(
            "payB",
            open(requested = null, hasSavedState = true, deliveredWhileWaiting = true, restoredPending = "payB")
        )
    }

    @Test
    fun homeOnShow_isNotStackedAgain() {
        assertTrue(requestedDestinationShown(currentDestination = home, destination = home, hasArgs = false))
        assertFalse(requestedDestinationShown(currentDestination = home, destination = pay, hasArgs = false))
        assertFalse(requestedDestinationShown(currentDestination = null, destination = home, hasArgs = false))
    }
}
