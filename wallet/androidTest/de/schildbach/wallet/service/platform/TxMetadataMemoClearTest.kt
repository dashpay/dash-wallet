package de.schildbach.wallet.service.platform

import android.app.Application
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.SaveMetadataAndResetDialogFragment
import de.schildbach.wallet.ui.RestoreWalletFromSeedActivity
import de.schildbach.wallet_test.R
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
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

/** Opt in on two disposable testnet wallets with the same owner. Use a fresh UUID for each run. */
@RunWith(AndroidJUnit4::class)
class TxMetadataMemoClearTest {
    @Test
    fun memoClearRoundTrip() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("memoPhase")
        assumeTrue(phase in setOf("seed", "receive", "clear", "verify", "save", "replay", "fresh"))
        val run = UUID.fromString(args.getString("memoRun")).toString()
        val owner = checkNotNull(args.getString("memoOwner"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext.applicationContext as Application
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val reader = SdkTxMetadataQueries(sdk)
        val config = app.config()
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val docs = db.transactionMetadataDocumentDao()
        val rows = db.transactionMetadataDao()
        val provider = app.metadataProvider()
        val restore = TxMetadataRestore(provider, queue, docs)
        val wire = Sha256Hash.hash("memo-$run".toByteArray())
        val id = TxId(wire.reversedArray())
        val original = "note-$run"
        val control = "service-$run"
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        suspend fun history() = reader.fetch(owner, 0)
            .mapValues { (_, items) -> items.filter { it.txId.contentEquals(wire) } }
            .filterValues { it.isNotEmpty() }

        suspend fun verify(count: Int) {
            val documents = history()
            check(documents.size == count) { "Expected $count documents, found ${documents.size}" }
            val items = documents.values.map { it.single() }
            val expectedMemos = if (count == 1) listOf(original) else listOf(original, "")
            check(items.mapNotNull { it.memo } == expectedMemos)
            if (count == 3) check(items.last().memo == null && items.last().service == control)
            restore.restore("memo-$run", config) { _, _ -> documents }
            val expected = if (count == 1) original else ""
            check(docs.getTransactionMemo(id) == expected)
            check(rows.load(id)?.memo == expected)
            check(rows.loadPresentableMetadata(listOf(id))[id]?.memo.orEmpty() == expected)
            if (count == 3) check(rows.load(id)?.service == control)
            if (count == 3 || phase != "save") check(queue.load().isEmpty())
            check(config.getPreservingErrors(pending) == null)
        }

        when (phase) {
            "receive" -> return@runBlocking verify(1)
            "verify" -> return@runBlocking verify(2)
            "replay" -> return@runBlocking verify(3)
            "fresh" -> {
                check(!rows.exists(id) && docs.getTransactionMetadata(id).isEmpty())
                return@runBlocking verify(3)
            }
        }
        check(!config.isSavingToNetwork()) { "Disable automatic publishing on the disposable wallet" }
        val queued = queue.load()
        check(queued.isEmpty() || (phase == "save" && queued.all {
            it.txId == id && it.service == control && it.memo == null
        }))
        check(config.getPreservingErrors(pending) == null)
        when (phase) {
            "seed" -> check(history().isEmpty() && !rows.exists(id))
            "clear" -> verify(1)
            "save" -> verify(2)
        }
        // Never add unrelated wallet transactions to this test's Past upload.
        val cutoff = DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE
        val previous = config.get(cutoff)
        config.set(cutoff, Long.MAX_VALUE)
        try {
            if (phase == "save") {
                if (queued.isEmpty()) provider.setTransactionService(id, control)
                // Simulate an upgraded reader still displaying the old value. The synthetic
                // transaction is outside the wallet history, so run the worker's Past step for it.
                rows.updateMemo(id, original)
                try {
                    (app.platformSync() as PlatformSynchronizationService).queuePastMetadata(Sha256Hash.wrap(id.bytes))
                    check(queue.load().all { it.txId == id && it.memo == null })
                } finally {
                    rows.updateMemo(id, "")
                }
                saveThroughResetDialog(context)
                verify(3)
            } else {
                val memo = if (phase == "seed") original else ""
                provider.setTransactionMemo(id, memo, fallbackMetadata =
                    TransactionMetadata(id, 1L, Coin.ZERO, TransactionCategory.Sent))
                check(queue.load().single().let { it.txId == id && it.memo == memo })
                val work = UUID.randomUUID().toString()
                val name = PublishTransactionMetadataOperation.uniqueWorkName(work)
                PublishTransactionMetadataOperation(context).create(work).enqueue().result.get()
                val wm = WorkManager.getInstance(context)
                withTimeout(180_000) {
                    while (true) {
                        val state = wm.getWorkInfosForUniqueWork(name).get().single().state
                        if (state.isFinished) {
                            check(state == WorkInfo.State.SUCCEEDED)
                            break
                        }
                        delay(400)
                    }
                }
                verify(if (phase == "seed") 1 else 2)
            }
        } finally {
            config.editPreferences { if (previous == null) it.remove(cutoff) else it[cutoff] = previous }
        }
    }

    // Exercise the production dialog and worker, stopping at the handoff to the destructive reset.
    private suspend fun saveThroughResetDialog(context: Application) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(
            Intent(context, RestoreWalletFromSeedActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as RestoreWalletFromSeedActivity
        val saved = CompletableDeferred<Boolean?>()
        val label = context.getString(R.string.reset_wallet_metadata_button_with)
        fun click(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            if (node.text?.toString() == label) {
                var parent: AccessibilityNodeInfo? = node
                while (parent != null) {
                    if (parent.isClickable) return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    parent = parent.parent
                }
            }
            return (0 until node.childCount).any { click(node.getChild(it)) }
        }
        try {
            inst.runOnMainSync { SaveMetadataAndResetDialogFragment().show(host) { saved.complete(it) } }
            withTimeout(30_000) { while (!click(inst.uiAutomation.rootInActiveWindow)) delay(300) }
            check(withTimeout(180_000) { saved.await() } == true)
        } finally {
            inst.runOnMainSync { host.finish() }
        }
    }
}
