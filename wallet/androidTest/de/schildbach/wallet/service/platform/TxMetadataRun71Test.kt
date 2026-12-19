package de.schildbach.wallet.service.platform

import android.app.Application
import android.content.Intent
import android.os.Process
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.fragment.app.Fragment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.ui.RestoreWalletFromSeedActivity
import de.schildbach.wallet.ui.SettingsFragment
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.TransactionMetadataSettingsFragment
import de.schildbach.wallet_test.R
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TxId
import org.dashfoundation.dashsdk.Network
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable testnet wallet only. Reuse the Future and legacy-seed fixtures. No creates. */
@RunWith(AndroidJUnit4::class)
class TxMetadataRun71Test {
    @Test
    fun restoreRatesAndConfirmAfterRestart() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("run71Phase")
        assumeTrue(phase in setOf("rates", "queue", "resume"))
        val owner = checkNotNull(args.getString("run71Owner"))
        val run = UUID.fromString(args.getString("futureRun")).toString()
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext.applicationContext as Application
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val config = app.config()
        val sync = app.platformSync() as PlatformSynchronizationService
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        check(!config.isSavingToNetwork() && queue.count() == 0)
        val key = stringPreferencesKey("pending_txmetadata_create_$owner")
        if (phase != "resume") check(config.getPreservingErrors(key) == null)
        val history = SdkTxMetadataQueries(sdk).fetch(owner, 0)
        val wire = Sha256Hash.hash("future-$run-3".toByteArray())
        val (doc, items) = history.entries.single { it.value.singleOrNull()?.txId?.contentEquals(wire) == true }
        val missing = items.single()
        check(missing.exchangeRate == null && missing.currencyCode == null && missing.memo == "fixture-$run-3")
        val id = TxId(wire.reversedArray())
        val rows = db.transactionMetadataDao()
        val docs = db.transactionMetadataDocumentDao()
        if (phase == "rates") {
            val (control, batch) = history.entries.single { it.key.id == args.getString("legacyDocument") }
            val real = batch.single()
            check(real.exchangeRate != null && real.currencyCode != null)
            val realId = TxId(real.txId.reversedArray())
            // Reproduce a store with documents fetched before the display rows were imported.
            check(!rows.exists(id) && !rows.exists(realId))
            docs.insert(TransactionMetadataDocument(doc.id, doc.updatedAt, id, memo = missing.memo))
            docs.insert(TransactionMetadataDocument(control.id, control.updatedAt, realId,
                currencyCode = real.currencyCode, rate = real.exchangeRate))
            config.remove(DashPayConfig.TRANSACTION_METADATA_REMERGE_DONE)
            sync.remergeStoredPlatformMetadataOnce()
            val restored = checkNotNull(rows.load(id))
            check(restored.memo == missing.memo && restored.rate == null)
            val valid = checkNotNull(rows.load(realId))
            check(valid.rate == real.exchangeRate.toString() && valid.currencyCode == real.currencyCode)
            // Simulate an upgrade after the old re-merge already marked itself complete.
            check(config.get(DashPayConfig.TRANSACTION_METADATA_REMERGE_DONE) == true)
            rows.update(restored.copy(rate = "null"))
            config.remove(DashPayConfig.TRANSACTION_METADATA_RATES_REPAIRED)
            repeat(2) { sync.remergeStoredPlatformMetadataOnce() }
            check(rows.load(id) == restored && rows.load(realId) == valid)
            check(config.get(DashPayConfig.TRANSACTION_METADATA_RATES_REPAIRED) == true)
            check(queue.count() == 0)
            Log.i("TxRun71", "Restored absent and real rates, repaired legacy row, repeat pass unchanged")
            return@runBlocking
        }
        check(checkNotNull(rows.load(id)).rate == null)
        val wm = WorkManager.getInstance(context)
        val evidence = context.getSharedPreferences("run71-$run", android.content.Context.MODE_PRIVATE)
        val journal = TxMetadataPublishJournal(config, owner)
        val status = sync.txMetadataPublishStatus
        val heading = context.getString(R.string.tx_metadata_publish_pending)
        val detail = context.getString(R.string.tx_metadata_publish_pending_detail)
        if (phase == "queue") {
            // Model a lost response using the real encrypted document. Never send it again.
            journal.record(doc.encryptedMetadata, emptyList())
            val request = OneTimeWorkRequestBuilder<ConfirmationRetryFixture>()
                .addTag("PublishTransactionMetadataWorker")
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                .build()
            wm.enqueue(request).result.get()
            check(evidence.edit().putInt("pid", Process.myPid()).putString("work", request.id.toString())
                .putString("heading", heading).putString("detail", detail).commit())
        } else {
            check(evidence.getInt("pid", 0) != Process.myPid())
            check(evidence.getString("heading", null) == heading && evidence.getString("detail", null) == detail)
            // Force the scheduling difference seen by QA while leaving the journal untouched.
            wm.cancelWorkById(UUID.fromString(evidence.getString("work", null))).result.get()
        }
        val expected = if (phase == "queue") TxMetadataPublishStatus.RETRY_QUEUED else TxMetadataPublishStatus.PENDING
        withTimeout(30_000) { status.first { it == expected } }
        val host = inst.startActivitySync(
            Intent(context, RestoreWalletFromSeedActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as RestoreWalletFromSeedActivity
        fun visible(node: AccessibilityNodeInfo?, text: String): Boolean {
            if (node == null) return false
            if (node.isVisibleToUser && node.text?.toString()?.contains(text) == true) return true
            return (0 until node.childCount).any { visible(node.getChild(it), text) }
        }
        suspend fun show(fragment: Fragment, details: Boolean) {
            inst.runOnMainSync {
                host.supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment).commitNow()
            }
            withTimeout(20_000) {
                while (true) {
                    val root = inst.uiAutomation.rootInActiveWindow
                    if (visible(root, heading) && (!details || visible(root, detail))) break
                    delay(100)
                }
            }
        }
        try {
            show(SettingsFragment(), false)
            show(TransactionMetadataSettingsFragment(), true)
            Log.i("TxRun71", "pid=${Process.myPid()} state=$expected same title and detail on both screens")
            if (phase == "resume") {
                check(journal.reconcile(queue) { hash ->
                    check(hash == Sha256Hash.of(doc.encryptedMetadata).toString())
                    SdkTxMetadataPublisher(sdk).hasPublished(owner, hash)
                })
                check(config.getPreservingErrors(key) == null && queue.count() == 0)
                withTimeout(15_000) {
                    while (visible(inst.uiAutomation.rootInActiveWindow, heading)) delay(100)
                }
                check(evidence.edit().clear().commit())
                Log.i("TxRun71", "Positive testnet readback cleared confirmation")
            }
        } finally {
            inst.runOnMainSync { host.finish() }
        }
    }
}
