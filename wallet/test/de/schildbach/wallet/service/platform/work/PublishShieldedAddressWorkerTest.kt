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

package de.schildbach.wallet.service.platform.work

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Clock
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.WorkerWrapper
import androidx.work.impl.schedulers
import androidx.work.impl.utils.SerialExecutorImpl
import androidx.work.impl.utils.SynchronousExecutor
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublishOutcome
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublishTarget
import de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublisher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * A trigger appended ([PublishShieldedAddressWorker.ENQUEUE_POLICY]) behind a pass that ends
 * without publishing. The chain is the real WorkManager's, on its in-memory test database; no
 * scheduler is installed, so the test runs each request itself, with WorkManager's own
 * [WorkerWrapper], and moves the clock past each backoff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class PublishShieldedAddressWorkerTest {
    private val target = ShieldedAddressPublishTarget("org.dash.dash.test", "ab".repeat(32), "identity")
    private val publisher = mockk<ShieldedAddressPublisher>()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var now = 1_700_000_000_000L

    private val taskExecutor = object : TaskExecutor {
        private val serial = SerialExecutorImpl(SynchronousExecutor())
        override fun getMainThreadExecutor(): Executor = SynchronousExecutor()
        override fun getSerialTaskExecutor(): SerialExecutor = serial
    }
    private val configuration = Configuration.Builder()
        .setClock(Clock { now })
        .setExecutor(SynchronousExecutor())
        .setTaskExecutor(SynchronousExecutor())
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker = PublishShieldedAddressWorker(appContext, workerParameters, publisher)
        })
        .build()
    private lateinit var workManager: WorkManagerImpl

    @Before
    fun setUp() {
        workManager = WorkManagerImpl(
            context,
            configuration,
            taskExecutor,
            WorkDatabase.create(context, taskExecutor.serialTaskExecutor, configuration.clock, true),
            schedulersCreator = schedulers()
        )
        WorkManagerImpl.setDelegate(workManager)
    }

    @After
    fun tearDown() {
        WorkManagerImpl.setDelegate(null)
        workManager.workDatabase.close()
    }

    /** Enqueues one trigger as the scheduler does; returns the id of its request. */
    private fun trigger(): String {
        val before = chain().keys
        runBlocking { PublishShieldedAddressWorker.enqueue(context, target) }
        return (chain().keys - before).single()
    }

    private fun chain(): Map<String, WorkInfo.State> = workManager.workDatabase.workSpecDao()
        .getWorkSpecIdAndStatesForName(target.uniqueWorkName)
        .associate { it.id to it.state }

    /** Runs the request [id] once, past any backoff it is in. */
    private fun run(id: String) {
        now += TimeUnit.DAYS.toMillis(1)
        val spec = checkNotNull(workManager.workDatabase.workSpecDao().getWorkSpec(id))
        val wrapper = WorkerWrapper.Builder(
            context,
            configuration,
            taskExecutor,
            workManager.processor,
            workManager.workDatabase,
            spec,
            emptyList()
        ).build()
        wrapper.run()
        wrapper.future.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun aTriggerBehindAPassWithoutTheCredits_stillRuns() {
        coEvery { publisher.publish(target) } returnsMany listOf(
            ShieldedAddressPublishOutcome.InsufficientCredits(50_000L, 1_000L),
            ShieldedAddressPublishOutcome.Published
        )
        val first = trigger()
        val second = trigger()
        assertEquals(WorkInfo.State.BLOCKED, chain()[second])

        run(first)
        assertEquals(WorkInfo.State.ENQUEUED, chain()[second])

        run(second)
        assertEquals(WorkInfo.State.SUCCEEDED, chain()[second])
        coVerify(exactly = 2) { publisher.publish(target) }
    }

    @Test
    fun aTriggerBehindAPassThatExhaustsItsAttempts_stillRuns_andIsBoundedItself() {
        coEvery { publisher.publish(target) } returns
            ShieldedAddressPublishOutcome.Retry("offline", mayHaveBeenWritten = false)
        val first = trigger()
        val second = trigger()

        repeat(PublishShieldedAddressWorker.MAX_ATTEMPTS - 1) {
            run(first)
            assertEquals(WorkInfo.State.ENQUEUED, chain()[first])
            assertEquals(WorkInfo.State.BLOCKED, chain()[second])
        }
        run(first)
        assertEquals(WorkInfo.State.ENQUEUED, chain()[second])

        // The second trigger has its own attempts, and no more than those.
        repeat(PublishShieldedAddressWorker.MAX_ATTEMPTS) { run(second) }
        assertEquals(true, chain().getValue(second).isFinished)
        coVerify(exactly = 2 * PublishShieldedAddressWorker.MAX_ATTEMPTS) { publisher.publish(target) }
    }

    @Test
    fun aTriggerBehindAPassTheWalletWipeStopped_neverRuns() {
        coEvery { publisher.publish(target) } returns
            ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = false)
        val first = trigger()
        val second = trigger()

        run(first)

        assertEquals(WorkInfo.State.FAILED, chain()[first])
        assertEquals(WorkInfo.State.FAILED, chain()[second])
        coVerify(exactly = 1) { publisher.publish(target) }
    }

    @Test
    fun resetWallet_cancelsTheTriggersBehindAPassToo() {
        val first = trigger()
        val second = trigger()

        PublishShieldedAddressWorker.cancelAll(context)

        assertEquals(WorkInfo.State.CANCELLED, chain()[first])
        assertEquals(WorkInfo.State.CANCELLED, chain()[second])
    }
}
