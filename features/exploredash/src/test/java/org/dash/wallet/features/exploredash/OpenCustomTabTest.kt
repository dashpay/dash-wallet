/*
 * Copyright (c) 2026. Dash Core Group.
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

package org.dash.wallet.features.exploredash

import android.app.Application
import android.content.ActivityNotFoundException
import androidx.test.core.app.ApplicationProvider
import org.dash.wallet.common.SecureActivity
import org.dash.wallet.common.util.openCustomTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Opening a page pauses the auto-lock, which the return to the wallet starts again. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class OpenCustomTabTest {
    class TestActivity : SecureActivity() {
        var autoLogoutOn = true

        override fun turnOffAutoLogout() {
            autoLogoutOn = false
        }

        override fun turnOnAutoLogout() {
            autoLogoutOn = true
        }
    }

    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val activity = Robolectric.buildActivity(TestActivity::class.java).get()

    @Test
    fun aPageThatOpens_pausesTheAutoLock() {
        activity.openCustomTab("https://example.com")

        assertEquals("https://example.com", shadowOf(application).nextStartedActivity.dataString)
        assertEquals(false, activity.autoLogoutOn)
    }

    @Test
    fun withoutABrowser_theAutoLockStaysOn() {
        // like a device: starting an activity that isn't there fails
        shadowOf(application).checkActivities(true)

        assertThrows(ActivityNotFoundException::class.java) { activity.openCustomTab("https://example.com") }

        assertEquals(true, activity.autoLogoutOn)
    }
}
