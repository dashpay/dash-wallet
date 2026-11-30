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

package de.schildbach.wallet.ui

import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import de.schildbach.wallet.WalletApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.function.Consumer

/**
 * The entry helpers of a WalletLoadAware screen: while the launch's wallet load
 * runs (a large wallet, seconds of parse), it waits without blocking the main
 * thread or hands over to the loading screen, so Back is never an
 * input-dispatch ANR (12.0.2 report).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class WalletLoadAwareEntryTest {

    @Test
    fun `the kept entry intent is this app's own screen and grants nothing`() {
        val original = Intent(Intent.ACTION_VIEW, Uri.parse("dash:yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U?amount=0.01")).apply {
            putExtra("note", "lunch")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            clipData = ClipData.newRawUri("x", Uri.parse("content://elsewhere/secret"))
            component = ComponentName("elsewhere", "elsewhere.Target")
        }
        val own = ComponentName("hashengineering.darkcoin.wallet_test", "de.schildbach.wallet.ui.send.SendCoinsActivity")

        val copy = entryIntentCopy(original, own)

        assertEquals(own, copy.component)
        assertEquals(Intent.ACTION_VIEW, copy.action)
        assertEquals(original.data, copy.data)
        assertEquals("lunch", copy.getStringExtra("note"))
        assertEquals(0, copy.flags)
        assertNull(copy.clipData)
    }

    @Test
    fun `an intent that carries content access is never handed over`() {
        assertTrue(carriesContentAccess(Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)))
        assertTrue(carriesContentAccess(Intent().apply { clipData = ClipData.newRawUri("x", Uri.parse("content://a/b")) }))
        assertTrue(carriesContentAccess(Intent(Intent.ACTION_VIEW, Uri.parse("content://shop/request.bip70"))))
        org.junit.Assert.assertFalse(carriesContentAccess(Intent(Intent.ACTION_VIEW, Uri.parse("dash:yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"))))
        org.junit.Assert.assertFalse(carriesContentAccess(null))
    }

    @Test
    fun `with no load running the screen goes on at once`() {
        val app = mockk<WalletApplication>(relaxed = true) {
            every { whenLaunchWalletLoadFinishes(any()) } returns false
        }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        var ran = 0

        activity.afterLaunchWalletLoad(app) { ran++ }

        assertEquals(1, ran)
    }

    @Test
    fun `while the load runs the screen waits for it without blocking, and not after it closed`() {
        val waiter = slot<Consumer<Boolean>>()
        val app = mockk<WalletApplication>(relaxed = true) {
            every { whenLaunchWalletLoadFinishes(capture(waiter)) } returns true
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        var ran = 0

        controller.get().afterLaunchWalletLoad(app) { ran++ }
        assertEquals("nothing runs while the wallet loads", 0, ran)

        waiter.captured.accept(true)
        assertEquals("runs once the load has finished", 1, ran)

        // A screen closed while waiting (Back): its waiter is removed, and an
        // answer that still arrives does nothing.
        controller.destroy()
        verify { app.removeLaunchWalletLoadCallback(waiter.captured) }
        waiter.captured.accept(true)
        assertEquals(1, ran)
    }

    @Test
    fun `while the load runs a screen hands over with its intent only when asked to`() {
        val app = mockk<WalletApplication>(relaxed = true) {
            every { isLaunchWalletLoadInProgress } returns true
        }
        val kept = slot<Intent>()
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("dashpay://connect?v=2"))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java, link).create().get()

        assertTrue(activity.redirectWhileWalletLoads(app, keepIntent = true))

        assertTrue(activity.isFinishing)
        verify { app.setPendingEntryIntent(capture(kept)) }
        assertEquals(link.data, kept.captured.data)
        assertEquals(activity.componentName, kept.captured.component)

        val restored = Robolectric.buildActivity(ComponentActivity::class.java, link).create().get()
        val other = mockk<WalletApplication>(relaxed = true) {
            every { isLaunchWalletLoadInProgress } returns true
        }
        assertTrue(restored.redirectWhileWalletLoads(other, keepIntent = false))
        verify(exactly = 0) { other.setPendingEntryIntent(any()) }
    }
}
