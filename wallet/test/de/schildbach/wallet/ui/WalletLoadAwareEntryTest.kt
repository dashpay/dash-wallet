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
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.dash.wallet.common.LaunchWalletLoadStatus
import org.dash.wallet.common.LaunchWalletLoadWait
import org.dash.wallet.common.afterLaunchWalletLoad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.function.Consumer

/**
 * The entry helpers of a WalletLoadAware screen: while the launch's wallet load
 * runs (a large wallet, seconds of parse), it waits without blocking the main
 * thread, so Back is never an input-dispatch ANR (12.0.2 report).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = WalletLoadAwareEntryTest.LoadingApp::class, sdk = [29], manifest = Config.NONE)
class WalletLoadAwareEntryTest {

    /** An application whose launch wallet load is still running, until [finish]. */
    class LoadingApp : Application(), LaunchWalletLoadStatus {
        var loading = true
        private val waiters = mutableListOf<Consumer<Boolean>>()

        override val isLaunchWalletLoadInProgress: Boolean get() = loading

        override fun whenLaunchWalletLoadFinishes(onDone: Consumer<Boolean>): Boolean {
            if (!loading) return false
            waiters += onDone
            return true
        }

        override fun removeLaunchWalletLoadCallback(onDone: Consumer<Boolean>) {
            waiters -= onDone
        }

        fun finish() {
            loading = false
            waiters.toList().forEach { it.accept(true) }
            waiters.clear()
        }
    }

    /** A screen using the wait-in-place helper the way the app's screens do. */
    class WaitingActivity : ComponentActivity() {
        private val wait = LaunchWalletLoadWait()
        var setupRan = false
        var createdWith: Bundle? = null
        var recreateRequests = 0
        var intentDelivered = false
        val replacedIntents = mutableListOf<Pair<Intent, Intent>>()
        val results = mutableListOf<Triple<Int, Int, Intent?>>()

        override fun onCreate(savedInstanceState: Bundle?) {
            val waiting = wait.begin(application, savedInstanceState)
            val state = if (waiting) null else wait.stateToRestore(savedInstanceState)
            super.onCreate(state)
            if (waiting) {
                wait.hold(this)
                return
            }
            intentDelivered = wait.restoreDeliveredIntent(this)
            setupRan = true
            createdWith = state
            wait.redeliverResults { requestCode, resultCode, data -> onActivityResult(requestCode, resultCode, data) }
        }

        @Deprecated("Deprecated in Java")
        override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            if (wait.onActivityResult(requestCode, resultCode, data)) return
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
            results += Triple(requestCode, resultCode, data)
        }

        override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
            if (wait.onRequestPermissionsResult(requestCode, permissions, grantResults)) return
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }

        /** As the system delivers a permission answer to this screen. */
        fun deliverPermissions(requestCode: Int, permissions: Array<String>, grantResults: IntArray) =
            onRequestPermissionsResult(requestCode, permissions, grantResults)

        /** As the system delivers a result to this screen. */
        fun deliverResult(requestCode: Int, resultCode: Int, data: Intent?) {
            @Suppress("DEPRECATION")
            onActivityResult(requestCode, resultCode, data)
        }

        override fun onNewIntent(intent: Intent) {
            super.onNewIntent(intent)
            wait.onNewIntent(this, intent) { replaced, newer -> replacedIntents += replaced to newer }
        }

        override fun onSaveInstanceState(outState: Bundle) {
            super.onSaveInstanceState(outState)
            wait.onSaveInstanceState(outState)
        }

        override fun recreate() {
            recreateRequests++
        }
    }

    private val app: LoadingApp
        get() = RuntimeEnvironment.getApplication() as LoadingApp

    @Before
    fun setUp() {
        app.loading = true
    }

    @Test
    fun `with no load running the screen goes on at once`() {
        val status = mockk<LaunchWalletLoadStatus>(relaxed = true) {
            every { whenLaunchWalletLoadFinishes(any()) } returns false
        }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        var ran = 0

        activity.afterLaunchWalletLoad(status) { ran++ }

        assertEquals(1, ran)
    }

    @Test
    fun `while the load runs the screen waits for it without blocking, and not after it closed`() {
        val waiter = slot<Consumer<Boolean>>()
        val status = mockk<LaunchWalletLoadStatus>(relaxed = true) {
            every { whenLaunchWalletLoadFinishes(capture(waiter)) } returns true
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create().start().resume()
        var ran = 0

        controller.get().afterLaunchWalletLoad(status) { ran++ }
        assertEquals("nothing runs while the wallet loads", 0, ran)

        waiter.captured.accept(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("runs once the load has finished", 1, ran)

        // A screen closed while waiting (Back): its waiter is removed, and an
        // answer that still arrives does nothing.
        controller.pause().stop().destroy()
        verify { status.removeLaunchWalletLoadCallback(waiter.captured) }
        waiter.captured.accept(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, ran)
    }

    @Test
    fun `a load that ends while the user is in another app goes on only once the screen is back in front`() {
        val waiter = slot<Consumer<Boolean>>()
        val status = mockk<LaunchWalletLoadStatus>(relaxed = true) {
            every { whenLaunchWalletLoadFinishes(capture(waiter)) } returns true
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create().start().resume()
        var ran = 0
        controller.get().afterLaunchWalletLoad(status) { ran++ }

        controller.pause().stop() // Home, or another app
        waiter.captured.accept(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("never navigates while in the background", 0, ran)

        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, ran)
        controller.pause().stop().destroy()
    }

    @Test
    fun `a screen created while the load runs skips its setup and is created again once it has loaded`() {
        val controller = Robolectric.buildActivity(WaitingActivity::class.java).create().start().resume()
        val activity = controller.get()

        assertFalse("nothing that reads the wallet runs while it loads", activity.setupRan)
        assertFalse(activity.isFinishing)
        assertEquals(0, activity.recreateRequests)

        app.finish()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, activity.recreateRequests)
        controller.pause().stop().destroy()
    }

    @Test
    fun `the waiting screen saves the state it was created with, and the screen created again gets it`() {
        val original = Bundle().apply { putString("payment", "under review") }
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).create(original).start().resume()
        assertNull("restores nothing while waiting", waiting.get().createdWith)

        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        app.loading = false
        val recreated = Robolectric.buildActivity(WaitingActivity::class.java).create(held).get()
        assertTrue(recreated.setupRan)
        assertEquals("under review", recreated.createdWith?.getString("payment"))
    }

    @Test
    fun `an intent that nothing handled yet is told of when another one replaces it`() {
        val first = Intent(Intent.ACTION_VIEW, Uri.parse("dash:first"))
        val second = Intent(Intent.ACTION_VIEW, Uri.parse("dash:second"))
        val fresh = Robolectric.buildActivity(WaitingActivity::class.java, first).create().start().resume()
        fresh.newIntent(second).newIntent(first)
        assertEquals(listOf(first to second, second to first), fresh.get().replacedIntents)

        val restored = Robolectric.buildActivity(WaitingActivity::class.java, first).create(Bundle()).start().resume()
        restored.newIntent(second)
        assertTrue("it was handled before the restart", restored.get().replacedIntents.isEmpty())
    }

    @Test
    fun `an intent delivered while waiting is the screen's intent once it is created again`() {
        val first = Intent(Intent.ACTION_VIEW, Uri.parse("dash:first"))
        val second = Intent(Intent.ACTION_VIEW, Uri.parse("dash:second"))
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java, first).create().start().resume()
        waiting.newIntent(second)

        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        // The system recreates the activity with its original intent.
        app.loading = false
        val recreated = Robolectric.buildActivity(WaitingActivity::class.java, first).create(held).get()
        assertEquals(second.data, recreated.intent.data)
        assertTrue("the screen is told the intent is new to it", recreated.intentDelivered)
        assertNull("first created fresh: nothing to restore, and none of the wait's own entries", recreated.createdWith)
    }

    @Test
    fun `a screen first created fresh is still fresh when it is created again after its wait`() {
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).create().start().resume()
        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        // recreate() hands the new screen a non-null bundle; a payment link
        // must still be parsed from the intent, as on a first creation.
        app.loading = false
        val recreated = Robolectric.buildActivity(WaitingActivity::class.java).create(held).get()
        assertTrue(recreated.setupRan)
        assertNull(recreated.createdWith)
        assertFalse("no intent was delivered while it waited", recreated.intentDelivered)
    }

    @Test
    fun `a result that comes back while the screen waits is delivered once it is created again`() {
        val original = Bundle().apply { putString("profile", "editing") }
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).create(original).start().resume()
        val photo = Intent().setData(Uri.parse("content://photos/1"))
        waiting.get().deliverResult(7, android.app.Activity.RESULT_OK, photo)
        assertTrue("not handled by the waiting screen", waiting.get().results.isEmpty())

        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        app.loading = false
        val recreated = Robolectric.buildActivity(WaitingActivity::class.java).create(held).get()
        assertEquals(1, recreated.results.size)
        assertEquals(android.app.Activity.RESULT_OK, recreated.results.single().second)
        assertEquals(photo.data, recreated.results.single().third?.data)
        assertEquals("editing", recreated.createdWith?.getString("profile"))
    }

    @Test
    fun `a permission answer that comes back while the screen waits reaches it once it is created again`() {
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).create(Bundle()).start().resume()
        waiting.get().deliverPermissions(3, arrayOf(android.Manifest.permission.CAMERA), intArrayOf(0))

        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        app.loading = false
        val recreated = Robolectric.buildActivity(WaitingActivity::class.java).create(held).get()
        val (requestCode, resultCode, data) = recreated.results.single()
        assertEquals(3, requestCode)
        assertEquals(android.app.Activity.RESULT_OK, resultCode)
        // As ComponentActivity hands a permission answer to its launchers.
        val extras = androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
        assertEquals(android.Manifest.permission.CAMERA, data?.getStringArrayExtra(extras.EXTRA_PERMISSIONS)?.single())
        assertEquals(0, data?.getIntArrayExtra(extras.EXTRA_PERMISSION_GRANT_RESULTS)?.single())
    }

    @Test
    fun `a permission answer while waiting clears the restored request-outstanding flag`() {
        // Saved with a permission prompt open, before the process died.
        val original = Bundle().apply { putBoolean("android:hasCurrentPermissionsRequest", true) }
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).create(original).start().resume()
        // As the framework delivers it: it clears its own live flag first.
        android.app.Activity::class.java.getDeclaredField("mHasCurrentPermissionsRequest").apply {
            isAccessible = true
            setBoolean(waiting.get(), false)
        }
        waiting.get().deliverPermissions(3, arrayOf(android.Manifest.permission.CAMERA), intArrayOf(-1))

        val held = Bundle()
        waiting.pause().stop().saveInstanceState(held)
        waiting.destroy()

        // Answered: the recreated screen must not think a request is still open,
        // or it would cancel every later one without showing a prompt.
        assertFalse(held.getBoolean("android:hasCurrentPermissionsRequest"))
    }
}
