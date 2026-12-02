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
package de.schildbach.wallet.service

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Metadata for a transaction that only the Kotlin SDK's store holds.
 *
 * Field case (2026-10-02, topple testnet, int28): the DashPay one-way-contact
 * receive e5169bfc… was found by the SDK's contact backfill and stored in the SDK's
 * transactions/txos tables, but never reached the held dashj wallet. Opening its
 * details logged "txmetadata for e5169bfc… DROPPED — no wallet tx and no fallback
 * row", so its memo, exchange rate and other platform metadata were never shown.
 */
class WalletTransactionMetadataProviderSdkStoreTest {

    private val sdkOnlyTxId =
        TxId.wrap("e5169bfc4989585abd4b0476188611b981e3c750539da5b8a39fe135e3bbb957")
    private val unknownTxId =
        TxId.wrap("00000000000000000000000000000000000000000000000000000000000000aa")

    /** What the SDK store yields for the field tx: +100000 duffs received. */
    private val sdkRow = TransactionMetadata(
        sdkOnlyTxId,
        timestamp = 1_759_400_000_000L,
        value = Coin.valueOf(100_000),
        type = TransactionCategory.Received
    )

    private val store = mutableMapOf<TxId, TransactionMetadata>()
    private var singleLookups = 0
    private val batchLookups = mutableListOf<Set<TxId>>()
    private lateinit var metadataDao: TransactionMetadataDao
    private lateinit var documentDao: TransactionMetadataDocumentDao
    private lateinit var changeCacheDao: TransactionMetadataChangeCacheDao
    private lateinit var provider: WalletTransactionMetadataProvider

    @Before
    fun setUp() {
        metadataDao = mockk(relaxed = true)
        coEvery { metadataDao.insert(any()) } answers {
            val m = firstArg<TransactionMetadata>()
            store[m.txId] = m
        }
        coEvery { metadataDao.load(any<TxId>()) } answers { store[firstArg()] }
        coEvery { metadataDao.exists(any()) } answers { store.containsKey(firstArg()) }
        coEvery { metadataDao.update(any()) } answers {
            val m = firstArg<TransactionMetadata>()
            store[m.txId] = m
        }
        coEvery { metadataDao.updateMemo(any(), any()) } answers {
            val id = firstArg<TxId>()
            store[id]?.let { store[id] = it.copy(memo = secondArg()) }
        }

        // Platform metadata documents fetched for the SDK-only tx. Nothing for
        // any other txid (relaxed mock returns null for nullable results).
        documentDao = mockk(relaxed = true)
        coEvery { documentDao.getTransactionMemo(sdkOnlyTxId) } returns "rent share"
        coEvery { documentDao.getTransactionExchangeRate(sdkOnlyTxId) } returns ExchangeRate("USD", "24.50")
        coEvery { documentDao.getTransactionService(sdkOnlyTxId) } returns null
        coEvery { documentDao.getTransactionTaxCategory(sdkOnlyTxId) } returns TaxCategory.Income.name
        coEvery { documentDao.getSentTimestamp(sdkOnlyTxId) } returns 1_759_399_000_000L
        coEvery { documentDao.getTransactionIconUrl(any()) } returns null
        coEvery { documentDao.getMerchantName(any()) } returns null
        coEvery { documentDao.getGiftCardNumber(any()) } returns null
        coEvery { documentDao.getGiftCardPin(any()) } returns null
        coEvery { documentDao.getBarcodeValue(any()) } returns null
        coEvery { documentDao.getBarcodeFormat(any()) } returns null

        changeCacheDao = mockk(relaxed = true)

        // The held dashj wallet holds neither transaction. Real testnet Context:
        // insertTransactionMetadata propagates it, and a mock one would pollute
        // bitcoinj's thread-local context for other tests in the JVM.
        val wallet = mockk<org.bitcoinj.wallet.Wallet>(relaxed = true)
        every { wallet.getTransaction(any()) } returns null
        every { wallet.context } returns org.bitcoinj.core.Context(org.bitcoinj.params.TestNet3Params.get())
        val walletData = mockk<WalletData>(relaxed = true)
        every { walletData.wallet } returns wallet

        val sdkStore = object : SdkTxMetadataSource {
            override suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata? {
                singleLookups++
                return sdkRow.takeIf { txId == sdkOnlyTxId }?.copy()
            }

            override suspend fun defaultMetadataFor(txIds: Collection<TxId>): Map<TxId, TransactionMetadata> {
                batchLookups.add(txIds.toSet())
                return txIds.filter { it == sdkOnlyTxId }.associateWith { sdkRow.copy() }
            }

            override suspend fun presenceOf(txId: TxId): SdkTxPresence =
                if (txId == sdkOnlyTxId) SdkTxPresence.HELD else SdkTxPresence.ABSENT
        }

        provider = WalletTransactionMetadataProvider(
            transactionMetadataDao = metadataDao,
            addressMetadataDao = mockk(relaxed = true),
            iconBitmapDao = mockk(relaxed = true),
            walletData = walletData,
            giftCardDao = mockk(relaxed = true),
            transactionRecordsDao = mockk(relaxed = true),
            swapOrderDao = mockk(relaxed = true),
            transactionMetadataChangeCacheDao = changeCacheDao,
            transactionMetadataDocumentDao = documentDao,
            dashPayConfig = mockk(relaxed = true),
            sdkTxMetadataSource = sdkStore
        )
    }

    @Test
    fun `should keep platform metadata for a tx present only in the SDK store`() = runTest {
        // What the tx-detail sheet does on open.
        provider.importTransactionMetadata(sdkOnlyTxId)

        val row = store[sdkOnlyTxId]
        assertNotNull("SDK-only tx must get a metadata row, not be DROPPED", row)
        row!!
        // From the SDK store.
        assertEquals(Coin.valueOf(100_000), row.value)
        assertEquals(TransactionCategory.Received, row.type)
        // From the platform metadata documents.
        assertEquals("rent share", row.memo)
        assertEquals("USD", row.currencyCode)
        assertEquals("24.50", row.rate)
        assertEquals(TaxCategory.Income, row.taxCategory)
        assertEquals(1_759_399_000_000L, row.timestamp)
        // Fetched from platform, so nothing to publish back.
        coVerify(exactly = 0) { changeCacheDao.insert(any()) }
    }

    @Test
    fun `should return metadata for a tx present only in the SDK store`() = runTest {
        // The private-memo screen reads through getTransactionMetadata.
        val row = provider.getTransactionMetadata(sdkOnlyTxId)

        assertNotNull(row)
        assertEquals("rent share", row!!.memo)
        assertEquals(Coin.valueOf(100_000), row.value)
    }

    @Test
    fun `should persist a memo edit for an SDK-store tx without a caller fallback`() = runTest {
        provider.setTransactionMemo(sdkOnlyTxId, "edited")

        assertEquals("edited", store[sdkOnlyTxId]?.memo)
        assertEquals(Coin.valueOf(100_000), store[sdkOnlyTxId]?.value)
    }

    @Test
    fun `should prefer the SDK store row over the caller fallback`() = runTest {
        // A caller fallback built without the SDK detail (e.g. a platform row)
        // carries no real value; the SDK store knows the amount.
        val callerFallback = TransactionMetadata(
            sdkOnlyTxId,
            timestamp = 0L,
            value = Coin.ZERO,
            type = TransactionCategory.Received
        )

        provider.setTransactionMemo(sdkOnlyTxId, "edited", fallbackMetadata = callerFallback)

        assertEquals(Coin.valueOf(100_000), store[sdkOnlyTxId]?.value)
    }

    @Test
    fun `should still use the caller fallback when the SDK store lacks the tx`() = runTest {
        val callerFallback = TransactionMetadata(
            unknownTxId,
            timestamp = 1L,
            value = Coin.valueOf(-5_000),
            type = TransactionCategory.Sent
        )

        provider.setTransactionMemo(unknownTxId, "note", fallbackMetadata = callerFallback)

        assertEquals("note", store[unknownTxId]?.memo)
        assertEquals(Coin.valueOf(-5_000), store[unknownTxId]?.value)
    }

    @Test
    fun `should drop metadata only when neither store holds the tx and there is no fallback`() = runTest {
        provider.importTransactionMetadata(unknownTxId)

        assertNull(store[unknownTxId])
        coVerify(exactly = 0) { metadataDao.insert(match { it.txId == unknownTxId }) }
    }

    @Test
    fun `should resolve a platform sync batch with one SDK lookup`() = runTest {
        val existingTxId = TxId.wrap("00000000000000000000000000000000000000000000000000000000000000bb")
        store[existingTxId] = sdkRow.copy(txId = existingTxId)
        val platformRow = TransactionMetadata(
            sdkOnlyTxId,
            timestamp = 0L,
            value = Coin.ZERO,
            type = TransactionCategory.Invalid,
            memo = "rent share"
        )

        // What PlatformSyncService does: one batch around the per-item imports.
        provider.withBatchedImport(listOf(sdkOnlyTxId, unknownTxId, existingTxId)) {
            provider.syncPlatformMetadata(sdkOnlyTxId, platformRow, null, null)
            provider.syncPlatformMetadata(unknownTxId, platformRow.copy(txId = unknownTxId), null, null)
        }

        // Only the txids with no metadata row were looked up, in one batch.
        assertEquals(listOf(setOf(sdkOnlyTxId, unknownTxId)), batchLookups)
        assertEquals(0, singleLookups)
        // The SDK row supplied the value; the platform row supplied the memo.
        assertEquals(Coin.valueOf(100_000), store[sdkOnlyTxId]?.value)
        assertEquals(TransactionCategory.Received, store[sdkOnlyTxId]?.type)
        assertEquals("rent share", store[sdkOnlyTxId]?.memo)
        // Known absent from the SDK store: the caller's row is used, with no extra lookup.
        assertEquals(Coin.ZERO, store[unknownTxId]?.value)
    }

    @Test
    fun `should look up a single SDK row outside a batch`() = runTest {
        provider.importTransactionMetadata(sdkOnlyTxId)

        assertEquals(1, singleLookups)
        assertEquals(emptyList<Set<TxId>>(), batchLookups)
    }

    private fun ratedTx(): org.bitcoinj.core.Transaction {
        val params = org.bitcoinj.params.TestNet3Params.get()
        org.bitcoinj.core.Context.getOrCreate(params)
        return org.bitcoinj.core.Transaction(params).apply {
            addOutput(
                org.bitcoinj.core.Coin.parseCoin("0.5"),
                org.bitcoinj.core.Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy")
            )
            exchangeRate = org.bitcoinj.utils.ExchangeRate(org.bitcoinj.utils.Fiat.parseFiat("USD", "28.15"))
        }
    }

    @Test
    fun copyRateIfMissing_setsOnlyTheRateOfAnExistingRow_andQueuesNothing() = runTest {
        val tx = ratedTx().apply { memo = "old memo the user cleared" }
        val id = TxId.wrap(tx.txId.toString())
        // The user cleared the memo: the row has none.
        store[id] = sdkRow.copy(txId = id, memo = "")

        assertEquals(true, provider.copyRateIfMissing(tx))

        coVerify(exactly = 1) { metadataDao.updateExchangeRate(id, "USD", "28.15") }
        // Rate only: the memo on the dashj transaction is not written back.
        coVerify(exactly = 0) { metadataDao.updateMemo(any(), any()) }
        // Nothing of a past transaction is queued for Platform.
        coVerify(exactly = 0) { changeCacheDao.insertExchangeRate(any(), any(), any(), any()) }
        coVerify(exactly = 0) { changeCacheDao.insertMemo(any(), any(), any()) }
        coVerify(exactly = 0) { changeCacheDao.insert(any()) }
    }

    @Test
    fun syncTransaction_writesTheTransactionsMemoToARowWithoutOne_inOneLockHold() = runTest {
        val tx = ratedTx().apply { memo = "from the wallet file" }
        val id = TxId.wrap(tx.txId.toString())
        store[id] = sdkRow.copy(txId = id, memo = "", currencyCode = "USD", rate = "28.15")

        // Completes: the memo write does not take the row lock a second time.
        provider.syncTransaction(tx)

        assertEquals("from the wallet file", store[id]?.memo)
        coVerify(exactly = 1) { metadataDao.updateMemo(id, "from the wallet file") }
    }

    @Test
    fun syncTransaction_leavesARowsOwnMemoAlone() = runTest {
        val tx = ratedTx().apply { memo = "from the wallet file" }
        val id = TxId.wrap(tx.txId.toString())
        store[id] = sdkRow.copy(txId = id, memo = "the user's memo", currencyCode = "USD", rate = "28.15")

        provider.syncTransaction(tx)

        assertEquals("the user's memo", store[id]?.memo)
        coVerify(exactly = 0) { metadataDao.updateMemo(any(), any()) }
    }

    @Test
    fun copyRateIfMissing_aRowHoldingTheNullText_takesTheTransactionsRate() = runTest {
        val tx = ratedTx()
        val id = TxId.wrap(tx.txId.toString())
        // What an older Platform re-merge left for a transaction whose documents had no rate.
        store[id] = sdkRow.copy(txId = id, currencyCode = null, rate = "null")

        assertEquals(true, provider.copyRateIfMissing(tx))

        coVerify(exactly = 1) { metadataDao.updateExchangeRate(id, "USD", "28.15") }
    }

    @Test
    fun copyRateIfMissing_aRowCreatedWithoutTheRate_getsTheCapturedRate() = runTest {
        // The loaded wallet does not hold the transaction (it was replaced since the
        // copy listed it), so the row comes from the SDK store, which has no rate.
        coEvery { documentDao.getTransactionExchangeRate(sdkOnlyTxId) } returns null
        val tx = mockk<org.bitcoinj.core.Transaction>()
        every { tx.txId } returns org.bitcoinj.core.Sha256Hash.wrap(sdkOnlyTxId.toString())
        every { tx.exchangeRate } returns
            org.bitcoinj.utils.ExchangeRate(org.bitcoinj.utils.Fiat.parseFiat("USD", "28.15"))

        assertEquals(true, provider.copyRateIfMissing(tx))

        assertNotNull(store[sdkOnlyTxId])
        coVerify(exactly = 1) { metadataDao.updateExchangeRate(sdkOnlyTxId, "USD", "28.15") }
    }

    @Test
    fun copyRateIfMissing_noRowCanBeCreated_throws() = runTest {
        // Neither the loaded wallet nor the SDK store holds it: not a copied rate.
        val tx = ratedTx()

        val thrown = runCatching { provider.copyRateIfMissing(tx) }.exceptionOrNull()

        assertEquals(IllegalStateException::class.java, thrown?.javaClass)
        coVerify(exactly = 0) { metadataDao.updateExchangeRate(any(), any(), any()) }
    }

    @Test
    fun copyRateIfMissing_leavesAStoredRateAlone() = runTest {
        val tx = ratedTx()
        val id = TxId.wrap(tx.txId.toString())
        store[id] = sdkRow.copy(txId = id, currencyCode = "USD", rate = "24.50")

        assertEquals(false, provider.copyRateIfMissing(tx))

        coVerify(exactly = 0) { metadataDao.updateExchangeRate(any(), any(), any()) }
    }

    @Test
    fun platformMetadataWithoutARate_keepsTheStoredRate() = runTest {
        store[sdkOnlyTxId] = sdkRow.copy(currencyCode = "USD", rate = "24.50")

        provider.syncPlatformMetadata(
            sdkOnlyTxId,
            sdkRow.copy(currencyCode = null, rate = "null", memo = "rent share"),
            null,
            null
        )

        assertEquals("24.50", store[sdkOnlyTxId]!!.rate)
        assertEquals("USD", store[sdkOnlyTxId]!!.currencyCode)
        assertEquals("rent share", store[sdkOnlyTxId]!!.memo)
    }
}
