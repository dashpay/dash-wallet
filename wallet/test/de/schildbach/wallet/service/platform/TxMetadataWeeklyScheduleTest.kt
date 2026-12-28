package de.schildbach.wallet.service.platform

import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataPublisher
import de.schildbach.wallet.service.platform.sdk.TxMetadataAwaitingConfirmation
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.utils.TransactionMetadataSettings
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.txmetadata.TxMetadataItem
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class TxMetadataWeeklyScheduleTest {
    @Test
    fun immediateConfirmationStartsNewWeek() = checkWeeklySchedule(delayed = false)

    @Test
    fun confirmationAfterRestartStartsNewWeek() = checkWeeklySchedule(delayed = true)

    private fun checkWeeklySchedule(delayed: Boolean) = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val queue = db.transactionMetadataCacheDao()
            val day = 86_400_000L
            val now = System.currentTimeMillis()
            val owner = org.bitcoinj.core.Base58.encode(ByteArray(32))
            val identity = mockk<BlockchainIdentityConfig>()
            coEvery { identity.getPreservingErrors(BlockchainIdentityConfig.IDENTITY_ID) } returns owner
            coEvery { identity.getPreservingErrors(BlockchainIdentityConfig.CREATION_STATE) } returns "IDENTITY_REGISTERED"
            val cfg = mockk<DashPayConfig>(relaxed = true)
            var settings = TransactionMetadataSettings(saveToNetwork = true, saveAfterTimestamp = now - 2 * day,
                saveFrequency = TxMetadataSaveFrequency.oncePerWeek)
            coEvery { cfg.getTransactionMetadataSettings() } answers { settings }
            val key = stringPreferencesKey("pending_txmetadata_create_$owner")
            var receipt: String? = null
            var last = now - 6 * day
            coEvery { cfg.getPreservingErrors(key) } answers { receipt }
            coEvery { cfg.set(key, any()) } answers { receipt = secondArg() }
            coEvery { cfg.remove(key) } answers { receipt = null }
            coEvery { cfg.get(DashPayConfig.LAST_METADATA_PUSH) } answers { last }
            coEvery { cfg.set(DashPayConfig.LAST_METADATA_PUSH, any()) } answers { last = secondArg() }
            val out = mutableListOf<List<TxMetadataItem>>()
            val publisher = mockk<SdkTxMetadataPublisher>()
            coEvery { publisher.publish(owner, any(), any(), any(), any(), any()) } coAnswers {
                val batch = secondArg<List<TxMetadataItem>>()
                arg<suspend (IntRange, ByteArray) -> Unit>(3)(batch.indices, byteArrayOf(1, 2))
                check(receipt != null)
                out.add(batch)
                if (delayed && out.size == 1) throw TxMetadataAwaitingConfirmation()
                arg<suspend (String, IntRange) -> Unit>(5)("confirmed", batch.indices)
            }
            fun service() = PlatformSynchronizationService(
                platform = mockk(),
                platformRepo = mockk(),
                analytics = mockk(),
                config = cfg,
                walletApplication = mockk(),
                transactionMetadataProvider = mockk(),
                transactionMetadataChangeCacheDao = queue,
                transactionMetadataDocumentDao = mockk(),
                blockchainIdentityDataDao = mockk(),
                dashPayProfileDao = mockk(),
                dashPayContactRequestDao = mockk(),
                dashPayConfig = cfg,
                giftCardDao = mockk(),
                invitationsDao = mockk(),
                usernameRequestDao = mockk(),
                usernameVoteDao = mockk(),
                identityConfig = identity,
                topUpRepository = mockk(),
                identityRepository = mockk(),
                walletDataProvider = mockk(),
                walletSeam = mockk(),
                sdkProfileQueries = mockk(),
                sdkTxMetadataQueries = mockk(relaxed = true),
                sdkTxMetadataPublisher = publisher,
                sdkUsernameQueries = mockk(),
                sdkIdentityVerifyQueries = mockk(),
                sdkWalletBinder = mockk(relaxed = true),
                nonInteractiveWalletUnlock = mockk(),
                l1ShadowSyncService = mockk(),
                shieldedBalanceService = mockk(),
                platformAddressSyncService = mockk(),
                cutoverUiDataService = mockk(),
                sdkBlockchainStateService = mockk(),
                cutoverTxSeamService = mockk(),
                shieldedTransferExecutor = mockk(),
                externalSendExecutor = mockk(),
                contactRequestNotificationService = mockk(),
                dashPaySyncStatus = mockk(),
                shieldedHistoryRowSync = mockk(),
                transparentUsernameCreation = mockk()
            )
            val ids = (0..12).map { TxId.of("weekly-$it".toByteArray()) }
            suspend fun add(i: Int) {
                db.transactionMetadataDao().insert(TransactionMetadata(ids[i], now - day, Coin.ZERO, TransactionCategory.Sent))
                queue.insertMemo(ids[i], "memo $i", now + i)
            }
            val first = service()
            add(0)
            queue.insertTaxCategory(ids[0], TaxCategory.Expense, now)
            add(1)
            first.maybePublishChangeCache(now)
            first.maybePublishChangeCache(now + day)
            check(out.isEmpty() && queue.count() == 3)
            last = now - 8 * day
            if (delayed) {
                val failure = runCatching { first.maybePublishChangeCache(now) }.exceptionOrNull()
                check(failure is TxMetadataAwaitingConfirmation && receipt != null && queue.count() == 3)
                coEvery { publisher.hasPublished(owner, any()) } returns false andThen true
                val restarted = service()
                val pending = runCatching { restarted.maybePublishChangeCache(now + 300_000) }.exceptionOrNull()
                check(pending is TxMetadataAwaitingConfirmation && last == now - 8 * day)
                check(receipt != null && queue.count() == 3 && out.size == 1)
                restarted.maybePublishChangeCache(now + 600_000)
            } else {
                first.maybePublishChangeCache(now)
            }
            check(out.single().map { it.memo } == listOf("memo 0", "memo 1"))
            check(out.single().first().taxCategory == "expense")
            check(queue.count() == 0 && receipt == null && last >= now)
            val saved = last
            first.publishChangeCache(now, saveAll = false)
            check(last == saved)
            add(2)
            first.maybePublishChangeCache(saved + day)
            val restart = service()
            repeat(2) { restart.maybePublishChangeCache(saved + day) }
            check(out.size == 1 && queue.load().single().memo == "memo 2" && last == saved)
            settings = settings.copy(saveFrequency = TxMetadataSaveFrequency.afterTenTransactions)
            queue.insertTaxCategory(ids[2], TaxCategory.Expense, now + 2)
            for (i in 3..10) add(i)
            restart.maybePublishChangeCache(saved + day)
            check(queue.count() == 10 && out.size == 1)
            add(11)
            repeat(2) { restart.maybePublishChangeCache(saved + day) }
            check(out.size == 2 && out.last().map { it.memo } == (2..11).map { "memo $it" })
            check(out.last().first().taxCategory == "expense" && queue.count() == 0)
            settings = settings.copy(saveFrequency = TxMetadataSaveFrequency.afterEveryTransaction, saveToNetwork = false)
            add(12)
            repeat(2) { restart.maybePublishChangeCache(saved + day) }
            check(out.size == 2 && queue.load().single().memo == "memo 12")
            settings = settings.copy(saveToNetwork = true)
            repeat(2) { restart.maybePublishChangeCache(saved + day) }
            check(out.size == 3 && out.last().single().memo == "memo 12" && queue.count() == 0 && receipt == null)
        } finally {
            db.close()
        }
    }
}
