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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A restored MainActivity drops its intent's navigation request only when that request was
 * already navigated to: saved state alone does not prove it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class LaunchNavigationReplayTest {

    @Test
    fun aFreshActivity_navigates() {
        assertFalse(MainActivity.replaysNavigatedRequest(false, false, false))
    }

    @Test
    fun aRestoredActivityWhoseRequestWasNavigated_dropsTheReplay() {
        assertTrue(MainActivity.replaysNavigatedRequest(true, false, false))
    }

    @Test
    fun aRestoredActivityWhoseNavigationFailedBeforeTheSave_navigatesNow() {
        assertFalse(
            MainActivity.replaysNavigatedRequest(restored = true, deliveredWhileWaiting = false, navigationPendingAtSave = true)
        )
    }

    @Test
    fun anIntentDeliveredWhileWaitingForTheWallet_isNew() {
        assertFalse(
            MainActivity.replaysNavigatedRequest(restored = true, deliveredWhileWaiting = true, navigationPendingAtSave = false)
        )
    }
}
