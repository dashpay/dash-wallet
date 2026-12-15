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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestedDestinationTest {
    private val home = 1
    private val pay = 2

    private fun opens(
        hasDestination: Boolean = true,
        hasSavedState: Boolean = false,
        deliveredWhileWaiting: Boolean = false,
        destinationPending: Boolean = false
    ) = opensRequestedDestination(hasDestination, hasSavedState, deliveredWhileWaiting, destinationPending)

    @Test
    fun aFreshStart_opensTheRequestedDestination() {
        assertTrue(opens())
        assertFalse(opens(hasDestination = false))
    }

    @Test
    fun aRecreatedScreen_doesNotOpenAnAlreadyHandledDestinationAgain() {
        // Its restored stack already holds it, and the system hands back the intent's extras.
        assertFalse(opens(hasSavedState = true))
    }

    @Test
    fun aRestoredScreen_opensAnotherContactsPay_deliveredWhileTheWalletLoaded() {
        // Contact A's payment is restored; contact B's Pay came while the screen waited for the
        // wallet load, after the saved state: it was never handled, so it opens.
        assertTrue(opens(hasSavedState = true, deliveredWhileWaiting = true))
        // B is on top of A's restored payment screen, the same destination with arguments: it
        // is not taken as already shown.
        assertFalse(requestedDestinationShown(currentDestination = pay, destination = pay, hasArgs = true))
    }

    @Test
    fun aScreenRecreatedBeforeItsColdStartRetry_opensTheDestination() {
        // The nav host was not ready, the retry was posted (pending saved), and the screen was
        // recreated before it ran: the restored stack does not have the destination.
        assertTrue(opens(hasSavedState = true, destinationPending = true))
        // Once opened, the extras are consumed: a later recreation has nothing to open.
        assertFalse(opens(hasDestination = false, hasSavedState = true))
    }

    @Test
    fun homeOnShow_isNotStackedAgain() {
        assertTrue(requestedDestinationShown(currentDestination = home, destination = home, hasArgs = false))
        assertFalse(requestedDestinationShown(currentDestination = home, destination = pay, hasArgs = false))
        assertFalse(requestedDestinationShown(currentDestination = null, destination = home, hasArgs = false))
    }
}
