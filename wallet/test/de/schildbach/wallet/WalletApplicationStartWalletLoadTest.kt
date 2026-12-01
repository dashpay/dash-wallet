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

package de.schildbach.wallet

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import de.schildbach.wallet.util.AnrSupervisor
import de.schildbach.wallet.util.DeferredWalletLoad
import io.mockk.every
import io.mockk.mockk
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.spyk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

/**
 * [WalletApplication.routeWalletLoad], the wallet-load routing of
 * `onCreate`: the load of every launch, the user's own included, runs off the
 * main thread (12.0.2 report, 2026-11-28: a launcher start parsed a 61.6 MB
 * wallet on the main thread and was killed for missing the bind deadline at
 * FOREGROUND importance).
 *
 * Robolectric's process is a foreground one, so on the old code this routing
 * took the synchronous `fullInitialization()` path. (`onCreate` itself does
 * not run here: `super.onCreate()` performs the Hilt injection.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class WalletApplicationStartWalletLoadTest {
    @get:Rule val directory = TemporaryFolder()

    private lateinit var app: WalletApplication

    @Before
    fun setUp() {
        val filesDir = directory.newFolder("files")
        val noBackupDir = directory.newFolder("no_backup")
        val walletFile = File(filesDir, "wallet-protobuf").apply { writeBytes(ByteArray(16)) }
        val plain = WalletApplication()
        WalletApplication::class.java.getDeclaredField("walletFile").apply {
            isAccessible = true
            set(plain, walletFile)
        }
        // initEnvironment needs a real application context (assets, system
        // services); it is the same on every start path and not under test.
        app = spyk(plain)
        every { app["initEnvironment"]() } returns Unit
        // No base context: the routing's file lookups resolve in the temp folder.
        every { app.filesDir } returns filesDir
        every { app.noBackupFilesDir } returns noBackupDir
        every { app.getFileStreamPath(any()) } answers { File(filesDir, firstArg<String>()) }
        // The launch-complete step (watchdog + milestone) is observed, not run.
        every { app.completeLaunch() } just runs
    }

    @Test
    fun `a foreground start hands the parse to the worker and returns without loading`() {
        val queued = mutableListOf<Runnable>()

        app.routeWalletLoad(Executor { queued += it })

        assertEquals("the parse is handed to the worker", 1, queued.size)
        assertTrue("the gate holds readers until the load ends", gate().isInProgress())
        assertNull("nothing was parsed on the calling (main) thread", field("wallet"))
        assertFalse(field("walletLoadFailed") as Boolean)
    }

    @Test
    fun `a worker that cannot start opens degraded and strands no reader`() {
        app.routeWalletLoad(Executor { throw OutOfMemoryError("unable to create native thread") })

        assertTrue(field("walletLoadFailed") as Boolean)
        assertFalse("no gate is left for a worker that never ran", gate().isInProgress())
        // Returns at once: a stranded gate would block this main-thread read forever.
        assertTrue(app.isWalletLoadDegraded)
    }

    @Test
    fun `a worker that cannot start completes the launch only after onCreate returns`() {
        app.routeWalletLoad(Executor { throw OutOfMemoryError("unable to create native thread") })

        // The completion ran inline, inside what would be onCreate: the rest of
        // onCreate can still crash, so the launch is not a success yet.
        verify(exactly = 0) { app.completeLaunch() }

        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { app.completeLaunch() }
    }

    @Test
    fun `the watchdog and the milestone wait for the deferred load to finish`() {
        val queued = mutableListOf<Runnable>()
        app.routeWalletLoad(Executor { queued += it })
        verify(exactly = 0) { app.completeLaunch() }

        // The worker runs (this junk file fails the parse: degraded, still a
        // finished load) and posts the completion to the main thread.
        queued.single().run()
        verify(exactly = 0) { app.completeLaunch() }

        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(gate().isInProgress())
        verify(exactly = 1) { app.completeLaunch() }
    }

    @Test
    fun `the launch load in progress is reported without waiting, and waiters hear when it ends`() {
        val noLoadAnswer = app.whenLaunchWalletLoadFinishes { throw AssertionError("no load is running") }
        assertFalse("no load yet: the caller goes on at once", noLoadAnswer)

        val queued = mutableListOf<Runnable>()
        app.routeWalletLoad(Executor { queued += it })
        assertTrue(app.isLaunchWalletLoadInProgress)

        val answers = mutableListOf<Boolean>()
        val seenInProgress = mutableListOf<Boolean>()
        assertTrue(
            app.whenLaunchWalletLoadFinishes {
                answers += it
                seenInProgress += app.isLaunchWalletLoadInProgress
            }
        )
        val gone = java.util.function.Consumer<Boolean> { throw AssertionError("removed waiters are not called") }
        assertTrue(app.whenLaunchWalletLoadFinishes(gone))
        app.removeLaunchWalletLoadCallback(gone)

        queued.single().run() // this junk file fails the parse: a finished, degraded load
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(app.isLaunchWalletLoadInProgress)
        assertEquals("told once, with no usable wallet", listOf(false), answers)
        assertEquals("told only once the load reads as finished", listOf(false), seenInProgress)
    }

    @Test
    fun `a pending entry intent is handed over once`() {
        val entry = Intent("test.ENTRY")
        app.setPendingEntryIntent(entry)

        assertEquals(entry, app.takePendingEntryIntent())
        assertNull(app.takePendingEntryIntent())
    }

    @Test
    fun `a closed loading screen discards only its own pending entry intent`() {
        val cancelled = Intent("test.CANCELLED")
        app.setPendingEntryIntent(cancelled)
        app.discardPendingEntryIntent(cancelled)
        assertNull("Back on the loading screen cancels its link", app.peekPendingEntryIntent())

        val replaced = Intent("test.REPLACED")
        val later = Intent("test.LATER")
        app.setPendingEntryIntent(replaced)
        app.setPendingEntryIntent(later)
        app.discardPendingEntryIntent(replaced)
        assertEquals("a later link that replaced it is kept", later, app.peekPendingEntryIntent())
    }

    @Test
    fun `only screens that are not WalletLoadAware wait for the load before they are created`() {
        val plain = mockk<Activity>()
        val aware = mockk<Activity>(moreInterfaces = arrayOf(WalletLoadAware::class))

        assertTrue(WalletApplication.awaitsWalletLoadBeforeCreate(plain, false))
        assertFalse(WalletApplication.awaitsWalletLoadBeforeCreate(aware, false))
        assertFalse("never during a safe-mode retry", WalletApplication.awaitsWalletLoadBeforeCreate(plain, true))
    }

    @Test
    fun `a launch completed twice starts the watchdog once`() {
        // A worker that cannot start completes inline during onCreate: the
        // posted completion and the end of onCreate both call completeLaunch.
        // AnrSupervisor.start() would queue its runnable a second time.
        val supervisor = mockk<AnrSupervisor>(relaxed = true)
        WalletApplication::class.java.getDeclaredField("anrSupervisor").apply {
            isAccessible = true
            set(app, supervisor)
        }
        every { app.completeLaunch() } answers { callOriginal() }

        app.completeLaunch()
        app.completeLaunch()

        verify(exactly = 1) { supervisor.start() }
    }

    private fun gate(): DeferredWalletLoad = field("deferredWalletLoad") as DeferredWalletLoad

    private fun field(name: String): Any? = WalletApplication::class.java.getDeclaredField(name).run {
        isAccessible = true
        get(app)
    }
}
