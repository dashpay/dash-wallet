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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A restored MainActivity drops its intent's navigation request only when that request was
 * already navigated to: saved state alone does not prove it. A request still to be navigated to
 * is saved ([RequestedDestination]) and decided by [destinationToOpen].
 */
class LaunchNavigationReplayTest {

    @Test
    fun aFreshActivity_navigates() {
        assertEquals(
            "payAlice",
            destinationToOpen("payAlice", hasSavedState = false, deliveredWhileWaiting = false, restoredPending = null)
        )
    }

    @Test
    fun aRestoredActivityWhoseRequestWasNavigated_dropsTheReplay() {
        assertNull(
            destinationToOpen("payAlice", hasSavedState = true, deliveredWhileWaiting = false, restoredPending = null)
        )
    }

    @Test
    fun aRestoredActivityWhoseNavigationFailedBeforeTheSave_navigatesNow() {
        assertEquals(
            "payAlice",
            destinationToOpen(
                "payAlice",
                hasSavedState = true,
                deliveredWhileWaiting = false,
                restoredPending = "payAlice"
            )
        )
    }

    @Test
    fun anIntentDeliveredWhileWaitingForTheWallet_isNew() {
        assertEquals(
            "payBob",
            destinationToOpen("payBob", hasSavedState = true, deliveredWhileWaiting = true, restoredPending = null)
        )
    }
}
