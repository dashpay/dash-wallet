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
package de.schildbach.wallet.ui.more

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [deliverReportWhenResumed]: the chooser and the dismiss wait for the sheet to be resumed, so
 * a report that finishes while the user is in another app no longer dismisses a stopped sheet
 * (the IllegalStateException crash), and auto-logout is back on as soon as the report is built,
 * never left off for the wait. [AutoLogoutHold]: a report restarts the timer at most once, and
 * never after its sheet closed or the lock screen took over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactSupportReportDeliveryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    private class Owner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    /** The application's timer: it only runs or not, with no count of who stopped it. */
    private class Timer {
        var running = true
        var starts = 0

        fun hold() = AutoLogoutHold(
            stopTimer = { running = false },
            startTimer = {
                running = true
                starts++
            }
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a report built while the sheet is stopped is delivered only once it resumes`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val built = CompletableDeferred<String>()
        val delivered = mutableListOf<String>()

        val job = launch {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                autoLogoutHold = timer.hold(),
                isLocked = { false },
                build = { built.await() },
                deliver = { delivered += it }
            )
        }
        assertFalse("auto-logout is off while the report is built", timer.running)
        // The user leaves the app while the report is generated: the host stops.
        owner.registry.currentState = Lifecycle.State.CREATED
        built.complete("report")

        assertTrue("nothing may be delivered to a stopped sheet", delivered.isEmpty())
        assertTrue("auto-logout is back on before the wait", timer.running)
        assertTrue(job.isActive)

        owner.registry.currentState = Lifecycle.State.RESUMED

        assertEquals(listOf("report"), delivered)
        assertEquals(1, timer.starts)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `a report built while resumed is delivered at once`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val delivered = mutableListOf<String>()

        deliverReportWhenResumed(
            lifecycle = owner.lifecycle,
            autoLogoutHold = timer.hold(),
            isLocked = { false },
            build = { "report" },
            deliver = { delivered += it }
        )

        assertEquals(listOf("report"), delivered)
        assertTrue(timer.running)
        assertEquals(1, timer.starts)
    }

    @Test
    fun `a sheet destroyed before the user returns delivers nothing and leaves auto-logout on`() =
        runTest(dispatcher) {
            val owner = Owner().apply { registry.currentState = Lifecycle.State.CREATED }
            val timer = Timer()
            val delivered = mutableListOf<String>()

            val job = launch {
                deliverReportWhenResumed(
                    lifecycle = owner.lifecycle,
                    autoLogoutHold = timer.hold(),
                    isLocked = { false },
                    build = { "report" },
                    deliver = { delivered += it }
                )
            }
            owner.registry.currentState = Lifecycle.State.DESTROYED

            assertTrue(delivered.isEmpty())
            assertTrue(timer.running)
            assertTrue(job.isCompleted)
        }

    @Test
    fun `a sheet whose scope is cancelled while the report is built restores auto-logout`() =
        runTest(dispatcher) {
            val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            val timer = Timer()
            val built = CompletableDeferred<String>()
            val delivered = mutableListOf<String>()

            val job = launch {
                deliverReportWhenResumed(
                    lifecycle = owner.lifecycle,
                    autoLogoutHold = timer.hold(),
                    isLocked = { false },
                    build = { built.await() },
                    deliver = { delivered += it }
                )
            }
            job.cancel()

            assertTrue(delivered.isEmpty())
            assertTrue(timer.running)
        }

    @Test
    fun `a failed build restores auto-logout and delivers nothing`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val delivered = mutableListOf<String>()

        val failure = try {
            deliverReportWhenResumed<String>(
                lifecycle = owner.lifecycle,
                autoLogoutHold = timer.hold(),
                isLocked = { false },
                build = { throw IllegalStateException("collection failed") },
                deliver = { delivered += it }
            )
            null
        } catch (e: IllegalStateException) {
            e
        }

        assertTrue(failure != null)
        assertTrue(delivered.isEmpty())
        assertTrue(timer.running)
    }

    @Test
    fun `a failed delivery leaves auto-logout on`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()

        val failure = try {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                autoLogoutHold = timer.hold(),
                isLocked = { false },
                build = { "report" },
                deliver = { throw IllegalStateException("dismiss failed") }
            )
            null
        } catch (e: IllegalStateException) {
            e
        }

        assertTrue(failure != null)
        assertTrue(timer.running)
        assertEquals(1, timer.starts)
    }

    @Test
    fun `a report cancelled by the lock screen leaves the timer to the lock screen`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val hold = timer.hold()
        val built = CompletableDeferred<String>()

        val job = launch {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                autoLogoutHold = hold,
                isLocked = { false },
                build = { built.await() },
                deliver = { }
            )
        }
        // The lock screen takes over the timer and dismisses the sheet, cancelling the report.
        hold.abandon()
        job.cancel()

        assertFalse("the timer is not restarted under the PIN screen", timer.running)
        assertEquals(0, timer.starts)
    }

    @Test
    fun `a closed sheet's report finishing late does not restart the timer under the next report`() =
        runTest(dispatcher) {
            val timer = Timer()
            val ownerA = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            val holdA = timer.hold()
            // Report A's blocking collection, which runs on after its scope is cancelled.
            val buildA = CompletableDeferred<String>()
            val jobA = launch {
                deliverReportWhenResumed(
                    lifecycle = ownerA.lifecycle,
                    autoLogoutHold = holdA,
                    isLocked = { false },
                    build = { withContext(NonCancellable) { buildA.await() } },
                    deliver = { }
                )
            }
            // Sheet A goes away (closed, or recreated by a configuration change): dismiss() or
            // onDestroyView() releases its hold, and the scope is cancelled.
            holdA.release()
            jobA.cancel()
            assertTrue(timer.running)

            // A second sheet's report holds the timer while A is still collecting.
            val ownerB = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            val buildB = CompletableDeferred<String>()
            val jobB = launch {
                deliverReportWhenResumed(
                    lifecycle = ownerB.lifecycle,
                    autoLogoutHold = timer.hold(),
                    isLocked = { false },
                    build = { buildB.await() },
                    deliver = { }
                )
            }
            assertFalse(timer.running)

            // A's collection finally returns and reaches its cleanup.
            buildA.complete("report A")
            assertTrue(jobA.isCompleted)
            assertFalse("A must not restart the timer B holds", timer.running)

            buildB.complete("report B")
            assertTrue(jobB.isCompleted)
            assertTrue(timer.running)
            assertEquals(2, timer.starts)
        }

    @Test
    fun `releasing a hold twice starts the timer once`() {
        val timer = Timer()
        val hold = timer.hold()

        hold.acquire()
        hold.release()
        hold.release()

        assertEquals(1, timer.starts)
    }

    @Test
    fun `a hold abandoned before it is taken never stops the timer`() {
        val timer = Timer()
        val hold = timer.hold()

        hold.abandon()
        hold.acquire()

        assertTrue(timer.running)
    }

    @Test
    fun `a hold released before it is taken never stops the timer`() {
        val timer = Timer()
        val hold = timer.hold()

        // The sheet goes before its report's coroutine takes the hold.
        hold.release()
        hold.acquire()
        hold.release()

        assertTrue(timer.running)
        assertEquals(0, timer.starts)
    }

    @Test
    fun `a report that finishes once the lock screen is up is not delivered over it`() = runTest(dispatcher) {
        // The lock screen covers the activity without stopping it, and removes the sheet later.
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val built = CompletableDeferred<String>()
        val delivered = mutableListOf<String>()
        var locked = false
        var result: Boolean? = null

        val job = launch {
            result = deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                autoLogoutHold = timer.hold(),
                isLocked = { locked },
                build = { built.await() },
                deliver = { delivered += it }
            )
        }
        locked = true
        built.complete("report")

        assertTrue("no chooser over the PIN screen", delivered.isEmpty())
        assertEquals("the caller is told, so Send can come back", false, result)
        assertTrue(timer.running)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `a report sent again after unlocking is delivered`() = runTest(dispatcher) {
        // A crash sheet shown at launch sits above the PIN screen; the user sends it, then
        // unlocks and sends it again.
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val timer = Timer()
        val delivered = mutableListOf<String>()
        var locked = true

        val first = deliverReportWhenResumed(
            lifecycle = owner.lifecycle,
            autoLogoutHold = timer.hold(),
            isLocked = { locked },
            build = { "report" },
            deliver = { delivered += it }
        )
        locked = false
        val second = deliverReportWhenResumed(
            lifecycle = owner.lifecycle,
            autoLogoutHold = timer.hold(),
            isLocked = { locked },
            build = { "report" },
            deliver = { delivered += it }
        )

        assertFalse(first)
        assertTrue(second)
        assertEquals(listOf("report"), delivered)
        assertTrue(timer.running)
        assertEquals(2, timer.starts)
    }
}
