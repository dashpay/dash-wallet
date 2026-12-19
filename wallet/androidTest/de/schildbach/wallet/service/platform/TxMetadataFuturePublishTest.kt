package de.schildbach.wallet.service.platform

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.RestoreWalletFromSeedActivity
import de.schildbach.wallet.ui.SettingsFragment
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsFragment
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsViewModel
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import de.schildbach.wallet_test.R
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dashfoundation.dashsdk.Network
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run future, fail, retry and verify in separate processes on a disposable funded testnet wallet. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TxMetadataFuturePublishTest {
    @Test
    fun newTransactionsOnlyAndVisibleFailure() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("futurePhase")
        assumeTrue(phase in setOf("future", "fail", "retry", "verify"))
        val run = UUID.fromString(args.getString("futureRun")).toString()
        val owner = checkNotNull(args.getString("futureOwner"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext.applicationContext as Application
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val reader = SdkTxMetadataQueries(sdk)
        val sync = app.platformSync() as PlatformSynchronizationService
        val config = app.config()
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val wire = (0..3).map { Sha256Hash.hash("future-$run-$it".toByteArray()) }
        val ids = wire.map { TxId(it.reversedArray()) }
        fun memo(i: Int) = "fixture-$run-$i"
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        check(config.getPreservingErrors(pending) == null)
        check(!config.isSavingToNetwork() && queue.load().all { it.txId in ids })
        suspend fun history() = reader.fetch(owner, 0).values
            .map { batch -> batch.filter { item -> wire.any { it.contentEquals(item.txId) } } }
            .filter { it.isNotEmpty() }
        suspend fun verifyHistory(past: Boolean) {
            val batches = history()
            check(batches.size == if (past) 2 else 1)
            val fresh = batches.first().single()
            check(fresh.txId.contentEquals(wire[3]) && fresh.memo == memo(3))
            if (past) {
                check(batches.last().size == 3)
                for (i in 0..2) check(batches.last().single { it.txId.contentEquals(wire[i]) }.memo == memo(i))
            }
        }
        suspend fun add(i: Int, timestamp: Long) {
            check(!db.transactionMetadataDao().exists(ids[i]))
            db.transactionMetadataDao().insert(TransactionMetadata(ids[i], timestamp, Coin.ZERO, TransactionCategory.Sent))
        }
        suspend fun edit(i: Int, text: String = memo(i)) = app.metadataProvider().setTransactionMemo(ids[i], text)
        val host by lazy { inst.startActivitySync(
            Intent(context, RestoreWalletFromSeedActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as RestoreWalletFromSeedActivity }
        fun show(fragment: Fragment) {
            val activity = host
            inst.runOnMainSync {
                activity.supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment).commitNow()
            }
        }
        val title = context.getString(R.string.tx_metadata_save_failed)
        fun visible(node: AccessibilityNodeInfo?, text: String): Boolean {
            if (node == null) return false
            if (node.isVisibleToUser && node.text?.toString()?.contains(text) == true) return true
            return (0 until node.childCount).any { visible(node.getChild(it), text) }
        }
        suspend fun expectFailure(details: Boolean, retrying: Boolean = false) {
            val heading = if (retrying) context.getString(R.string.tx_metadata_save_retry) else title
            val detail = context.getString(if (retrying) R.string.tx_metadata_save_retry_detail else R.string.tx_metadata_save_failed_detail)
            withTimeout(25_000) {
                while (true) {
                    val root = inst.uiAutomation.rootInActiveWindow
                    if (visible(root, heading) && (!details || visible(root, detail))) break
                    delay(200)
                }
            }
            Log.i("TxFutureTest", "Visible failure, details=$details retrying=$retrying")
        }
        if (phase == "future") {
            check(history().isEmpty() && queue.load().isEmpty())
            val original = config.getTransactionMetadataSettings()
            val future = original.copy(saveToNetwork = true, savePrivateMemos = true,
                saveFrequency = TxMetadataSaveFrequency.afterEveryTransaction)
            try {
                add(0, 1L)
                edit(0) // queued while off
                add(1, 2L)
                config.setTransactionMetadataSettings(future)
                delay(20)
                add(2, System.currentTimeMillis())
                config.setTransactionMetadataSettings(original)
                edit(2) // transaction from the previous opt-in
                delay(20)
                config.setTransactionMetadataSettings(future)
                val cutoff = config.getSaveAfterTimestamp()
                delay(20)
                edit(1) // new edit to an old transaction
                add(3, System.currentTimeMillis())
                edit(3)
                check(queue.load().size == 4)
                // Advance the scheduler clock past the randomized holdback, retaining real transaction times.
                if (args.getString("futureOffline") == "true") {
                    val network = context.getSystemService(ConnectivityManager::class.java)
                    Log.i("TxFutureTest", "Ready to disconnect $run")
                    withTimeout(60_000) { while (network.activeNetwork != null) delay(200) }
                    try {
                        sync.maybePublishChangeCache(System.currentTimeMillis() + 7 * 60_000)
                    } catch (_: de.schildbach.wallet.service.platform.sdk.TxMetadataCreateRetry) {
                        // No submission took place. The next scheduled run owns the retry.
                    }
                    check(config.get(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) == true)
                    check(queue.count() == 4 && config.getPreservingErrors(pending) == null)
                    show(SettingsFragment())
                    expectFailure(false, retrying = true)
                    show(TransactionMetadataSettingsFragment())
                    expectFailure(true, retrying = true)
                    Log.i("TxFutureTest", "Ready to reconnect $run")
                    withTimeout(60_000) { while (network.activeNetwork == null) delay(200) }
                    delay(3000)
                }
                repeat(2) { sync.maybePublishChangeCache(System.currentTimeMillis() + 7 * 60_000) }
                check(config.getSaveAfterTimestamp() == cutoff)
                check(queue.load().map { it.txId }.toSet() == ids.take(3).toSet() && queue.count() == 3)
                verifyHistory(false)
                check(config.get(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) != true)
                if (args.getString("futureOffline") == "true") {
                    withTimeout(15_000) {
                        while (visible(inst.uiAutomation.rootInActiveWindow, context.getString(R.string.tx_metadata_save_retry))) delay(200)
                    }
                    inst.runOnMainSync { host.finish() }
                }
            } finally {
                config.setTransactionMetadataSettings(original)
            }
            return@runBlocking
        }
        if (phase == "verify") {
            verifyHistory(true)
            check(queue.count() == 0)
            return@runBlocking
        }
        verifyHistory(false)
        val savedAt = DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE
        suspend fun save(expected: WorkInfo.State) {
            lateinit var vm: TransactionMetadataSettingsViewModel
            inst.runOnMainSync { vm = ViewModelProvider(host)[TransactionMetadataSettingsViewModel::class.java] }
            val name = PublishTransactionMetadataOperation.uniqueWorkName(vm.saveToNetworkNow())
            withTimeout(240_000) {
                while (true) {
                    val info = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().singleOrNull()
                    if (info != null && info.state.isFinished) {
                        check(info.state == expected)
                        break
                    }
                    delay(250)
                }
            }
        }
        try {
            show(SettingsFragment())
            if (phase == "fail") {
                check(queue.count() == 3)
                // Limit Past to the fixture queue. A single oversized item must fail before broadcast.
                config.set(savedAt, Long.MAX_VALUE)
                edit(0, "x".repeat(5000))
                save(WorkInfo.State.FAILED)
            }
            check(config.get(savedAt) == Long.MAX_VALUE && queue.count() == 4)
            expectFailure(false)
            show(TransactionMetadataSettingsFragment())
            expectFailure(true)
            if (phase == "retry") {
                edit(0)
                save(WorkInfo.State.SUCCEEDED)
                check(queue.count() == 0 && config.get(savedAt) != Long.MAX_VALUE)
                verifyHistory(true)
                withTimeout(15_000) { while (visible(inst.uiAutomation.rootInActiveWindow, title)) delay(200) }
            } else verifyHistory(false)
        } finally {
            inst.runOnMainSync { host.finish() }
        }
    }
}
