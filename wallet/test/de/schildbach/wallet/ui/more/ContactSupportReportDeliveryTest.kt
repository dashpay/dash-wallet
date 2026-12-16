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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [deliverReportWhenResumed]: the chooser and the dismiss wait for the sheet to be resumed, so
 * a report that finishes while the user is in another app no longer dismisses a stopped sheet
 * (the IllegalStateException crash), and auto-logout is back on as soon as the report is built,
 * never left off for the wait.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactSupportReportDeliveryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    private class Owner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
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
        val built = CompletableDeferred<String>()
        val delivered = mutableListOf<String>()
        var restored = 0

        val job = launch {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                build = { built.await() },
                deliver = { delivered += it },
                restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { false }
            )
        }
        // The user leaves the app while the report is generated: the host stops.
        owner.registry.currentState = Lifecycle.State.CREATED
        built.complete("report")

        assertTrue("nothing may be delivered to a stopped sheet", delivered.isEmpty())
        assertEquals("auto-logout is back on before the wait", 1, restored)
        assertTrue(job.isActive)

        owner.registry.currentState = Lifecycle.State.RESUMED

        assertEquals(listOf("report"), delivered)
        assertEquals(1, restored)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `a report built while resumed is delivered at once`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val delivered = mutableListOf<String>()
        var restored = 0

        deliverReportWhenResumed(
            lifecycle = owner.lifecycle,
            build = { "report" },
            deliver = { delivered += it },
            restoreAutoLogout = { restored++ },
            lockScreenOwnsAutoLogout = { false }
        )

        assertEquals(listOf("report"), delivered)
        assertEquals(1, restored)
    }

    @Test
    fun `a sheet destroyed before the user returns delivers nothing and leaves auto-logout on`() =
        runTest(dispatcher) {
            val owner = Owner().apply { registry.currentState = Lifecycle.State.CREATED }
            val delivered = mutableListOf<String>()
            var restored = 0

            val job = launch {
                deliverReportWhenResumed(
                    lifecycle = owner.lifecycle,
                    build = { "report" },
                    deliver = { delivered += it },
                    restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { false }
                )
            }
            owner.registry.currentState = Lifecycle.State.DESTROYED

            assertTrue(delivered.isEmpty())
            assertEquals(1, restored)
            assertTrue(job.isCompleted)
        }

    @Test
    fun `a sheet whose scope is cancelled while the report is built restores auto-logout`() =
        runTest(dispatcher) {
            val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            val built = CompletableDeferred<String>()
            val delivered = mutableListOf<String>()
            var restored = 0

            val job = launch {
                deliverReportWhenResumed(
                    lifecycle = owner.lifecycle,
                    build = { built.await() },
                    deliver = { delivered += it },
                    restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { false }
                )
            }
            job.cancel()

            assertTrue(delivered.isEmpty())
            assertEquals(1, restored)
        }

    @Test
    fun `a failed build restores auto-logout and delivers nothing`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val delivered = mutableListOf<String>()
        var restored = 0

        val failure = try {
            deliverReportWhenResumed<String>(
                lifecycle = owner.lifecycle,
                build = { throw IllegalStateException("collection failed") },
                deliver = { delivered += it },
                restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { false }
            )
            null
        } catch (e: IllegalStateException) {
            e
        }

        assertTrue(failure != null)
        assertTrue(delivered.isEmpty())
        assertEquals(1, restored)
    }

    @Test
    fun `a failed delivery leaves auto-logout on`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        var restored = 0

        val failure = try {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                build = { "report" },
                deliver = { throw IllegalStateException("dismiss failed") },
                restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { false }
            )
            null
        } catch (e: IllegalStateException) {
            e
        }

        assertTrue(failure != null)
        assertEquals(1, restored)
    }

    @Test
    fun `a report cancelled by the lock screen leaves the timer to the lock screen`() = runTest(dispatcher) {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val built = CompletableDeferred<String>()
        var lockScreenActive = false
        var restored = 0

        val job = launch {
            deliverReportWhenResumed(
                lifecycle = owner.lifecycle,
                build = { built.await() },
                deliver = { },
                restoreAutoLogout = { restored++ },
                lockScreenOwnsAutoLogout = { lockScreenActive }
            )
        }
        // The lock screen takes over the timer and dismisses the sheet, cancelling the report.
        lockScreenActive = true
        job.cancel()

        assertEquals("the timer is not restarted under the PIN screen", 0, restored)
    }
}
