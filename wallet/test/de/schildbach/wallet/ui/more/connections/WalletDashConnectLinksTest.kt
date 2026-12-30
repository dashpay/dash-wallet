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

package de.schildbach.wallet.ui.more.connections

import android.app.Activity
import android.app.Application
import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.main.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class WalletDashConnectLinksTest {
    private val supportsPlatform = Constants.SUPPORTS_PLATFORM
    private val activity = Robolectric.buildActivity(Activity::class.java).create().get()
    private val links = WalletDashConnectLinks()

    private fun cutOver(isCommitted: Boolean) {
        Constants.SUPPORTS_PLATFORM = true
        ConnectAvailability.setCutoverForTest(isCommitted)
    }

    @After
    fun tearDown() {
        ConnectAvailability.resetForTest()
        Constants.SUPPORTS_PLATFORM = supportsPlatform
    }

    @Test
    fun `a code that was scanned or pasted for an address opens as a scan`() {
        cutOver(true)
        for (code in listOf("dashpay://sign?v=2", "DASHPAY://Connect?v=2")) {
            assertTrue(links.open(activity, " $code\n"))
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(MainActivity::class.java.name, intent.component!!.className)
            assertEquals(code, MainActivity.scannedDashConnect(intent))
            assertNull("the system logs an intent's data", intent.data)
        }
    }

    @Test
    fun `an address is left alone, and so is a code before the cutover`() {
        cutOver(true)
        assertFalse(links.open(activity, "yMsgnH1xKGa85n4bq2imrZbG2KgrmGttAV"))
        assertFalse(links.open(activity, "dashpay://invite?du=a"))
        cutOver(false)
        assertFalse(links.open(activity, "dashpay://sign?v=2"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
