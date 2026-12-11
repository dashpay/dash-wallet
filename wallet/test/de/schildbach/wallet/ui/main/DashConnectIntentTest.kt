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
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A DashConnect code the quick scan read opens Connections as a scan (no callback offered), as
 * the Home "Scan QR" does; only a URL another app or a browser opened may offer the callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class DashConnectIntentTest {

    private val uri = "dash-key:abc?callback=https%3A%2F%2Fexample.com%2Fdone"

    @Test
    fun aQuickScannedCode_isNotOpenedFromUrl() {
        val intent = MainActivity.createDashConnectIntent(RuntimeEnvironment.getApplication(), uri)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Uri.parse(uri), intent.data)
        assertFalse(MainActivity.dashConnectOpenedFromUrl(intent))
    }

    @Test
    fun aUrlAnotherAppOpened_isOpenedFromUrl() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))

        assertTrue(MainActivity.dashConnectOpenedFromUrl(intent))
    }
}
