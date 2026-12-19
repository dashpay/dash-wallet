package de.schildbach.wallet.service.platform

import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.fetchTxMetadataDocuments
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.service.platform.work.PublishTransactionMetadataOperation
import de.schildbach.wallet.ui.RestoreWalletFromSeedActivity
import de.schildbach.wallet.ui.RestoreWalletFromSeedViewModel
import de.schildbach.wallet.ui.SeedRestoreResult
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import de.schildbach.wallet.util.MnemonicCodeExt
import de.schildbach.wallet.util.WalletWipeState
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.DeterministicSeed
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dash.wallet.txmetadata.txMetadataBatches
import org.dashfoundation.dashsdk.Network
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Destructive, emulator-only TM-11 check. Run only on a disposable copy with the reset driver. */
@RunWith(AndroidJUnit4::class)
class TxMetadataResetTest {
    @Test
    fun resetBetweenBatches() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("resetPhase")
        assumeTrue(phase in setOf("arm", "empty", "restore", "restart"))
        val run = UUID.fromString(args.getString("resetRun")).toString()
        val owner = checkNotNull(args.getString("resetOwner"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext.applicationContext as WalletApplication
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        val config = app.config()
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val docs = db.transactionMetadataDocumentDao()
        val display = db.transactionMetadataDao()
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        val checkpoint = longPreferencesKey("tx_metadata_restore_v2_$owner")
        val retry = stringSetPreferencesKey("tx_metadata_unreadable_$owner")
        val wm = WorkManager.getInstance(context)
        fun work() = wm.getWorkInfosForUniqueWork(PublishTransactionMetadataOperation.uniqueWorkName(run)).get().singleOrNull()
        val items = (1..2).map { i ->
            val tag = "reset-$run-$i"
            TxMetadataItem(Sha256Hash.hash(tag.toByteArray()), timestamp = null, memo = tag.padEnd(2200, 'x'))
        }
        val ids = items.map { TxId(it.txId.reversedArray()) }
        val sdk = app.sdkService()
        // A killed reset resumes asynchronously. Do not bootstrap a wallet during teardown.
        withTimeout(300_000) { while (context.isWipeInProgress) delay(250) }
        check(!context.isWalletReplacementRefused)
        sdk.ensureStarted()
        val manager = checkNotNull(sdk.walletManagerOrNull())
        check(manager.network == Network.TESTNET)
        fun fingerprint(ids: Collection<String>) = Sha256Hash.of(ids.sorted().joinToString(",").toByteArray()).toString()
        suspend fun history() = manager.sdk.fetchTxMetadataDocuments(WALLET_UTILS_ID, owner, 0)
        suspend fun assertCleared() {
            check(!context.isWipeInProgress && !context.isWalletReplacementRefused)
            check(!config.shouldSaveOnReset())
            check(WalletWipeState.inspect(context.filesDir, context.noBackupFilesDir) == WalletWipeState.State.NONE)
            check(app.identityConfig().ownIdentityIdOrThrow() == null)
            check(queue.count() == 0 && ids.none { display.exists(it) || docs.getTransactionMetadata(it).isNotEmpty() })
            val keys = config.snapshotPreservingErrors().asMap().keys.map { it.name }
            check(keys.none { it.contains(owner) || it.startsWith("pending_txmetadata_create_") })
            check(config.getPreservingErrors(checkpoint) == null && config.getPreservingErrors(retry) == null)
            check(config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_SAVE_WORK_ID) == null)
            check(config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE) == null)
            check(config.getPreservingErrors(DashPayConfig.LAST_METADATA_PUSH) == null)
            check(config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) != true)
            val settings = config.getTransactionMetadataSettings()
            check(!settings.saveToNetwork && settings.saveFrequency == TxMetadataSaveFrequency.defaultOption)
            check(!settings.savePrivateMemos && !settings.saveExchangeRates && !settings.savePaymentCategory)
            check(!settings.saveTaxCategory && !settings.saveGiftcardInfo && config.getSaveAfterTimestamp() == 0L)
            check(app.platformSync().txMetadataPublishStatus.first() == null)
            check(work()?.state.let { it == null || it == WorkInfo.State.CANCELLED })
            check(wm.getWorkInfosByTag("PublishTransactionMetadataWorker").get().all { it.state.isFinished })
        }
        if (phase != "arm") {
            if (phase != "restart") {
                check(!context.hasWallet() && !context.walletFileExists())
                check(sdk.loadedWalletIds().isEmpty())
            }
            if (phase == "restore") {
                assertCleared()
                check(display.load().isEmpty() && docs.countAllRequests() == 0)
                val host = inst.startActivitySync(
                    Intent(context, RestoreWalletFromSeedActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ) as RestoreWalletFromSeedActivity
                val vm = withContext(Dispatchers.Main) {
                    ViewModelProvider(host)[RestoreWalletFromSeedViewModel::class.java]
                }
                // This wallet never receives funds. Recovery words stay inside the test process.
                MnemonicCodeExt.initMnemonicCode(context)
                val seed = DeterministicSeed(ByteArray(16).also { SecureRandom().nextBytes(it) }, "", 0L)
                val words = checkNotNull(seed.mnemonicCode)
                check(vm.restoreWalletFromSeed(words) == SeedRestoreResult.RESTORED)
                withContext(Dispatchers.Main) { context.saveWalletAndFinalizeInitialization() }
                val walletId = sdk.bindAppWallet(words, seed.creationTimeSeconds)
                check(sdk.discoverIdentities(walletId).isEmpty())
            }
            if (phase != "empty") {
                check(context.walletFileExists())
                val id = sdk.loadedWalletIds().single()
                suspend fun assertOldOwnerDenied(action: suspend () -> Unit) {
                    val denied = runCatching { action() }.exceptionOrNull()
                    check(denied is IllegalStateException && denied.message == "SDK wallet does not manage the txMetadata owner")
                }
                assertOldOwnerDenied { SdkTxMetadataQueries(sdk).fetch(owner, 0) }
                assertOldOwnerDenied {
                    SdkTxMetadataPublisher(sdk).publish(
                        owner, items, shouldStop = { false },
                        beforeSubmit = { _, _ -> error("Old owner reached submission") },
                        onConfirmed = { _, _ -> error("Unexpected create") }
                    )
                }
                Log.i(TAG, "Replacement $run walletHash=${fingerprint(listOf(id))} denied old owner")
            }
            check(display.load().isEmpty() && docs.countAllRequests() == 0)
            assertCleared()
            val hash = checkNotNull(args.getString("resetHash"))
            val remote = history()
            val first = remote.single { Sha256Hash.of(it.encryptedMetadata).toString() == hash }
            check(fingerprint(remote.filterNot { it.id == first.id }.map { it.id }) == args.getString("resetBaseline"))
            Log.i(TAG, "Verified $phase $run. Prior history unchanged except one confirmed first batch.")
            return@runBlocking
        }
        check(args.getString("resetConfirm") == "wipe-disposable-$run")
        withTimeout(60_000) { while (!context.hasWallet()) delay(100) }
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        check(!config.shouldSaveOnReset() && config.getPreservingErrors(pending) == null && work() == null)
        check(txMetadataBatches(items).size == 2)
        val prepared = config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_LAST_SAVE_WORK_ID) == run
        if (!prepared) {
            check(!config.isSavingToNetwork() && queue.count() == 0 && ids.none { display.exists(it) })
        }
        val reader = SdkTxMetadataQueries(sdk)
        val before = reader.fetch(owner, 0)
        check(before.values.flatten().none { row -> items.any { row.txId.contentEquals(it.txId) } })
        val baseline = fingerprint(history().map { it.id })
        check(before.isNotEmpty())
        if (!prepared) {
            val old = before.entries.first { it.value.any { row -> !row.memo.isNullOrEmpty() } }
            val restore = TxMetadataRestore(app.metadataProvider(), queue, docs)
            restore.restore(owner, config) { _, _ -> mapOf(old.toPair()) }
            check(docs.countAllRequests() > 0 && queue.count() == 0)
            config.set(checkpoint, old.key.updatedAt)
            config.set(retry, setOf(old.key.id))
            config.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, Long.MAX_VALUE)
            config.set(DashPayConfig.TRANSACTION_METADATA_LAST_SAVE_WORK_ID, run)
            config.set(DashPayConfig.LAST_METADATA_PUSH, System.currentTimeMillis())
            config.setTransactionMetadataSettings(config.getTransactionMetadataSettings().copy(
                saveToNetwork = true, saveFrequency = TxMetadataSaveFrequency.oncePerWeek, savePrivateMemos = true,
                saveTaxCategory = true, savePaymentCategory = true, saveExchangeRates = true, saveGiftcardInfo = true
            ))
            config.set(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED, true)
            db.withTransaction {
                ids.forEachIndexed { i, id ->
                    display.insert(TransactionMetadata(id, 1, Coin.ZERO, TransactionCategory.Sent))
                    app.metadataProvider().setTransactionMemo(id, checkNotNull(items[i].memo))
                }
            }
        }
        val original = queue.load()
        check(original.map { it.txId } == ids && config.getSaveAfterTimestamp() > 0L)
        check(original.map { it.memo } == items.map { it.memo })
        check(config.getPreservingErrors(retry)?.isNotEmpty() == true && config.getPreservingErrors(checkpoint) != null)
        check(config.isSavingToNetwork() && config.getPreservingErrors(DashPayConfig.TRANSACTION_METADATA_FUTURE_FAILED) == true)
        inst.startActivitySync(Intent(context, RestoreWalletFromSeedActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        suspend fun gate(name: String) {
            val file = File(context.cacheDir, "reset-$name-$run")
            withTimeout(660_000) { while (!file.exists()) delay(100) }
            check(file.delete())
        }
        Log.i(TAG, "Armed $run pid=${Process.myPid()} baseline=$baseline walletHash=${fingerprint(sdk.loadedWalletIds())}")
        gate("publish")
        PublishTransactionMetadataOperation(context).create(run).enqueue().result.get()
        gate("wipe")
        check(work()?.state == WorkInfo.State.RUNNING)
        val journal = JSONObject(checkNotNull(config.getPreservingErrors(pending)))
        val receipt = journal.getJSONObject("rows")
        check(receipt.length() == 1 && receipt.getLong(original.first().id.toString()) == original.first().cacheTimestamp)
        check(app.platformSync().txMetadataPublishStatus.first() != null)
        val hash = journal.getString("ciphertextHash")
        // This covers immediate SDK confirmation and a retry that found the ciphertext.
        check(history().count { Sha256Hash.of(it.encryptedMetadata).toString() == hash } == 1)
        Log.i(TAG, "First receipt $run hash=$hash")
        withContext(Dispatchers.Main) {
            check(context.triggerWipe())
            check(context.isWipeInProgress && WalletWipeState.isPending(context.filesDir, context.noBackupFilesDir))
        }
        Log.i(TAG, "Fenced $run")
        withTimeout(300_000) { while (context.isWipeInProgress) delay(250) }
        check(!context.hasWallet() && !context.walletFileExists())
        assertCleared()
        check(display.load().isEmpty() && docs.countAllRequests() == 0)
        Log.i(TAG, "Wipe complete $run. Old work cancelled, metadata and settings empty.")
    }

    private companion object { const val TAG = "TxResetTest" }
}
