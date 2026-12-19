package de.schildbach.wallet.service.platform

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.platform.ComposeView
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsPreviewViewModel
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsScreen
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsUIState
import de.schildbach.wallet.ui.onboarding.SelectSecurityLevelActivity
import de.schildbach.wallet.ui.txMetadataPublishMessage
import de.schildbach.wallet.ui.txMetadataSaveMessage
import de.schildbach.wallet_test.R
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.bitcoinj.core.Base58
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolate the scheduler from Platform. This worker never creates documents or touches wallet data. */
class ConfirmationRetryFixture(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = if (runAttemptCount == 0) Result.retry() else Result.success()
}

@RunWith(AndroidJUnit4::class)
class TxMetadataPublishStatusTest {
    /** Run with publishPhase=queue then restart with publishPhase=resume and the same publishRun UUID. */
    @Test
    fun showsPendingRetryUntilPositiveConfirmation() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("publishPhase")
        require(phase == null || phase == "queue" || phase == "resume")
        val run = if (phase == null) UUID.randomUUID() else UUID.fromString(args.getString("publishRun"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext as Application
        val config = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java).config()
        val wm = WorkManager.getInstance(context)
        val name = "pending-$run"
        val evidence = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        val queue = db.transactionMetadataCacheDao()
        val envelope = run.toString().toByteArray()
        val owner = Base58.encode(Sha256Hash.hash(envelope))
        val journal = TxMetadataPublishJournal(config, owner)
        val checking = MutableStateFlow<String?>(null)
        val status = observeTxMetadataPublishStatus(config, flowOf(owner), checking) {
            PublishTransactionMetadataOperation.observeQueuedRetry(context)
        }
        val vm = object : TransactionMetadataSettingsPreviewViewModel {
            override val uiState = MutableStateFlow(TransactionMetadataSettingsUIState())
            override fun updatePreferences(settings: TransactionMetadataSettings) = Unit
            override fun observePublishOperation(workId: String): Flow<Resource<WorkInfo>> = flowOf(Resource.canceled())
        }
        val observer = status.onEach { vm.uiState.value = vm.uiState.value.copy(publishStatus = it) }.launchIn(this)
        var keepForRestart = false
        try {
            if (phase != "resume") {
                assertNull(status.first())
                queue.insertMemo(TxId.of(envelope), "fixture", 1234)
                journal.record(envelope, queue.load())
                assertEquals(TxMetadataPublishStatus.PENDING, status.first())
                val request = OneTimeWorkRequestBuilder<ConfirmationRetryFixture>()
                    .addTag("PublishTransactionMetadataWorker")
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()
                wm.enqueue(request).result.get()
                check(evidence.edit().putInt("pid", Process.myPid()).putString("work", request.id.toString()).commit())
            } else {
                assertNotEquals(evidence.getInt("pid", 0), Process.myPid())
            }
            val workId = UUID.fromString(checkNotNull(evidence.getString("work", null)))
            withTimeout(20_000) { status.first { it == TxMetadataPublishStatus.RETRY_QUEUED } }
            val info = checkNotNull(wm.getWorkInfoById(workId).get())
            assertEquals(WorkInfo.State.ENQUEUED, info.state)
            assertEquals(1, info.runAttemptCount)
            val resources = context.resources
            val pending = resources.txMetadataPublishMessage(TxMetadataPublishStatus.PENDING)
            assertEquals(pending, resources.txMetadataPublishMessage(TxMetadataPublishStatus.RETRY_QUEUED))
            assertNotEquals(pending, resources.txMetadataPublishMessage(TxMetadataPublishStatus.CHECKING))
            val retry = Resource.loading(info)
            val failure = Resource.error("private worker error", info)
            assertEquals(context.getString(R.string.tx_metadata_save_retry),
                resources.txMetadataSaveMessage(null, retry, false)?.title)
            assertEquals(context.getString(R.string.tx_metadata_save_failed),
                resources.txMetadataSaveMessage(null, failure, false)?.title)
            assertEquals(resources.txMetadataPublishMessage(TxMetadataPublishStatus.PENDING),
                resources.txMetadataSaveMessage(TxMetadataPublishStatus.PENDING, failure, true))
            assertNull(resources.txMetadataSaveMessage(null, Resource.success(info), false))
            assertEquals(1, queue.load().size)
            val automation = instrumentation.uiAutomation
            val host = instrumentation.startActivitySync(
                Intent(context, SelectSecurityLevelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            fun visible(node: AccessibilityNodeInfo?, text: String): Boolean {
                if (node == null) return false
                if (node.isVisibleToUser && node.text?.toString()?.contains(text) == true) return true
                return (0 until node.childCount).any { visible(node.getChild(it), text) }
            }
            suspend fun expect(expected: TxMetadataPublishStatus?) {
                withTimeout(10_000) { vm.uiState.first { it.publishStatus == expected } }
                val message = expected?.let { context.resources.txMetadataPublishMessage(it) }
                val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
                while (true) {
                    instrumentation.waitForIdleSync()
                    val root = automation.rootInActiveWindow
                    val matches = if (message == null) {
                        TxMetadataPublishStatus.entries.none { visible(root, context.resources.txMetadataPublishMessage(it).title) }
                    } else visible(root, message.title) && visible(root, message.detail)
                    if (matches && visible(root, context.getString(de.schildbach.wallet_test.R.string.transaction_metadata_title))) break
                    check(android.os.SystemClock.elapsedRealtime() < deadline) { "Missing visible confirmation status $expected" }
                    delay(100)
                }
                Log.i("TxPublishUI", "pid=" + Process.myPid() + " phase=$phase visible=$expected rows=" + queue.load().size)
            }
            try {
                instrumentation.runOnMainSync {
                    host.setContentView(ComposeView(host).apply {
                        setContent { DashWalletTheme { TransactionMetadataSettingsScreen({}, {}, {}, vm) } }
                    })
                }
                expect(TxMetadataPublishStatus.RETRY_QUEUED)
                if (phase == "queue") {
                    keepForRestart = true
                    return@runBlocking
                }
                checking.value = owner
                assertFalse(journal.reconcile(queue) {
                    expect(TxMetadataPublishStatus.CHECKING)
                    false
                })
                checking.value = null
                expect(TxMetadataPublishStatus.RETRY_QUEUED)
                assertEquals(1, queue.load().size)
                wm.cancelWorkById(workId).result.get()
                expect(TxMetadataPublishStatus.PENDING)
                assertTrue(journal.reconcile(queue) { it == Sha256Hash.of(envelope).toString() })
                expect(null)
                assertTrue(queue.load().isEmpty())
            } finally {
                instrumentation.runOnMainSync { host.finish() }
            }
        } finally {
            observer.cancel()
            db.close()
            if (!keepForRestart) {
                evidence.getString("work", null)?.let { wm.cancelWorkById(UUID.fromString(it)).result.get() }
                journal.clear()
                context.deleteDatabase(name)
                context.deleteSharedPreferences(name)
            }
        }
    }
}
