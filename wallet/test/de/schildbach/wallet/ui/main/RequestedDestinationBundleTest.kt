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

import android.app.Application
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class RequestedDestinationBundleTest {

    @Test
    fun aSavedDestination_isRestoredWithItsArguments() {
        val args = Bundle().apply { putString("username", "alice") }

        val restored = RequestedDestination.fromBundle(RequestedDestination(7, args).toBundle())

        assertEquals(7, restored?.id)
        assertEquals("alice", restored?.args?.getString("username"))
    }

    @Test
    fun aDestinationWithoutArguments_isRestoredWithout() {
        val restored = RequestedDestination.fromBundle(RequestedDestination(7, null).toBundle())

        assertEquals(7, restored?.id)
        assertNull(restored?.args)
    }

    @Test
    fun nothingSaved_restoresNothing() {
        assertNull(RequestedDestination.fromBundle(null))
        assertNull(RequestedDestination.fromBundle(Bundle()))
    }

    @Test
    fun theIdAndItsArguments_areOneSavedStateEntry() {
        // LockScreenActivity's size guard drops whole entries: the arguments go with the id.
        val outState = Bundle().apply {
            putBundle("pending_destination", RequestedDestination(7, Bundle()).toBundle())
        }

        assertEquals(setOf("pending_destination"), outState.keySet())
        outState.remove("pending_destination")
        assertNull(RequestedDestination.fromBundle(outState.getBundle("pending_destination")))
    }
}
