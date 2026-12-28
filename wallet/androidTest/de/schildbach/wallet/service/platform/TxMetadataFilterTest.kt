package de.schildbach.wallet.service.platform

import android.app.Application
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataQueries
import de.schildbach.wallet.service.platform.sdk.ownIdentityIdOrThrow
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dashfoundation.dashsdk.Network
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run filterPhase=filter, release, verify as separate processes on an opt-in funded testnet wallet. */
@RunWith(AndroidJUnit4::class)
class TxMetadataFilterTest {
    @Test
    fun filteredEditsSurviveRestartAndPublishOnce() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("filterPhase")
        assumeTrue(phase in setOf("filter", "release", "verify"))
        val run = UUID.fromString(args.getString("filterRun")).toString()
        val owner = checkNotNull(args.getString("filterOwner"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val app = EntryPointAccessors.fromApplication(context, TxMetadataTestEntryPoint::class.java)
        check(app.platformRepo().platform.params.id == TestNet3Params.get().id)
        check(app.identityConfig().ownIdentityIdOrThrow() == owner)
        val sdk = app.sdkService()
        sdk.ensureStarted()
        check(sdk.walletManagerOrNull()?.network == Network.TESTNET)
        val reader = SdkTxMetadataQueries(sdk)
        val sync = app.platformSync() as PlatformSynchronizationService
        val config = app.config()
        val original = config.getTransactionMetadataSettings()
        check(!original.saveToNetwork)
        val db = app.database()
        val queue = db.transactionMetadataCacheDao()
        val pending = stringPreferencesKey("pending_txmetadata_create_$owner")
        check(config.getPreservingErrors(pending) == null)
        val wire = (1..2).map { Sha256Hash.hash("filter-$run-$it".toByteArray()) }
        val ids = wire.map { TxId(it.reversedArray()) }
        val memo = "memo-$run"
        val service = "service-$run"
        val filtered = original.copy(savePrivateMemos = false, saveTaxCategory = false, savePaymentCategory = true)
        val enabled = filtered.copy(savePrivateMemos = true, saveTaxCategory = true)
        suspend fun history() = reader.fetch(owner, 0)
            .mapValues { (_, items) -> items.filter { item -> wire.any { it.contentEquals(item.txId) } } }
            .filterValues { it.isNotEmpty() }
        suspend fun assertHistory(released: Boolean) {
            val documents = history()
            check(documents.size == if (released) 2 else 1)
            val first = documents.values.first().single()
            check(first.txId.contentEquals(wire[0]) && first.service == service)
            check(first.memo == null && first.taxCategory == null)
            if (released) {
                val second = documents.values.last()
                check(second.size == 2 && second.all { it.service == null })
                val mixed = second.single { it.txId.contentEquals(wire[0]) }
                val separate = second.single { it.txId.contentEquals(wire[1]) }
                check(mixed.memo == memo && mixed.taxCategory == "expense")
                check(separate.memo == null && separate.taxCategory == "income")
            }
        }
        suspend fun publish(settings: TransactionMetadataSettings): TxMetadataSaveInfo {
            check(queue.load().all { it.txId in ids })
            // The filter fixture uses synthetic timestamps 60..102 in all three processes.
            config.setTransactionMetadataSettings(settings.copy(saveToNetwork = true))
            config.set(DashPayConfig.TRANSACTION_METADATA_SAVE_AFTER, 50L)
            return sync.publishChangeCache(System.currentTimeMillis(), saveAll = false)
        }
        try {
            if (phase == "filter") {
                check(queue.load().isEmpty() && history().isEmpty())
                db.withTransaction {
                    ids.forEach { id ->
                        check(!db.transactionMetadataDao().exists(id))
                        db.transactionMetadataDao().insert(TransactionMetadata(id, 60, Coin.ZERO, TransactionCategory.Sent))
                    }
                    queue.insertMemo(ids[0], memo, 100)
                    queue.insert(TransactionMetadataCacheItem(101, ids[0], service = service, taxCategory = TaxCategory.Expense))
                    queue.insertTaxCategory(ids[1], TaxCategory.Income, 102)
                }
                check(publish(filtered) == TxMetadataSaveInfo(1, 1))
            }
            if (phase != "verify") {
                assertHistory(false)
                val held = queue.load()
                check(held.size == 3 && held.all { it.service == null })
                check(held[0].memo == memo && held[1].taxCategory == TaxCategory.Expense)
                check(held[2].txId == ids[1] && held[2].taxCategory == TaxCategory.Income)
                check(publish(filtered) == TxMetadataSaveInfo.NONE)
                check(queue.load() == held && queue.load().map { it.id } == held.map { it.id })
                if (phase == "filter") return@runBlocking
                check(publish(enabled) == TxMetadataSaveInfo(3, 3))
            }
            check(queue.load().isEmpty() && config.getPreservingErrors(pending) == null)
            check(publish(enabled) == TxMetadataSaveInfo.NONE)
            assertHistory(true)
        } finally {
            config.setTransactionMetadataSettings(original)
        }
    }
}
