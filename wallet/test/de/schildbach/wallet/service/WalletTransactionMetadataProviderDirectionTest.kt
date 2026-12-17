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
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.util.toTxId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Address
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.Script
import org.bitcoinj.script.ScriptBuilder
import org.bitcoinj.wallet.DeterministicSeed
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * An SDK send filed as Income (QA defect D-52S3-01).
 *
 * After the cutover dashj does not know the inputs an SDK send spent, so a dashj copy of the
 * send (bridged into dashj, or delivered by the Tools sync diagnostic) reads as a receive of its
 * change. A metadata row built from that copy stored a positive value with type Received, and
 * the sheet derived the default tax category, Income, from that sign.
 */
class WalletTransactionMetadataProviderDirectionTest {
    private val params = TestNet3Params.get()
    private val externalAddress: Address = Address.fromKey(params, ECKey.fromPrivate(ByteArray(32) { 1 }))

    private lateinit var wallet: Wallet
    private lateinit var sdkSend: Transaction
    private lateinit var sdkSendId: TxId

    /** The SDK store's row for the send: 0.01 out plus a 226-duff fee. */
    private lateinit var sdkRow: TransactionMetadata

    private val table = mutableMapOf<TxId, TransactionMetadata>()
    private var cutoverState: () -> String? = { "CUT_OVER" }
    private var sdkPresence = SdkTxPresence.HELD
    private var sdkRowServed = true
    private val batchLookups = mutableListOf<Set<TxId>>()
    /** When set, answers the SDK store's single-row lookups in place of [sdkRow]. */
    private var sdkLookup: (suspend (TxId) -> TransactionMetadata?)? = null
    private lateinit var metadataDao: TransactionMetadataDao
    private val addressDao = mockk<de.schildbach.wallet.database.dao.AddressMetadataDao>(relaxed = true)
    private lateinit var provider: WalletTransactionMetadataProvider

    @Before
    fun setUp() {
        Context.propagate(Context(params))
        wallet = Wallet.fromSeed(
            params,
            DeterministicSeed(ByteArray(16) { it.toByte() }, "", 1_600_000_000L),
            Script.ScriptType.P2PKH
        )
        // An SDK send as dashj sees it: an input dashj does not know, 0.01 to someone else and
        // 0.4 of change back to the wallet. dashj values it at +0.4.
        sdkSend = Transaction(params).apply {
            addInput(Sha256Hash.of("sdk-owned-parent".toByteArray()), 0, ScriptBuilder.createEmpty())
            addOutput(org.bitcoinj.core.Coin.parseCoin("0.01"), externalAddress)
            addOutput(org.bitcoinj.core.Coin.parseCoin("0.4"), wallet.freshReceiveAddress())
        }
        wallet.receivePending(sdkSend, null)
        sdkSendId = sdkSend.txId.toTxId()
        sdkRow = TransactionMetadata(
            sdkSendId,
            timestamp = 1_765_000_000_000L,
            value = Coin.valueOf(-1_000_226),
            type = TransactionCategory.Sent
        )

        metadataDao = mockk(relaxed = true)
        coEvery { metadataDao.insert(any()) } answers {
            val m = firstArg<TransactionMetadata>()
            table[m.txId] = m
        }
        coEvery { metadataDao.load(any<TxId>()) } answers { table[firstArg()] }
        coEvery { metadataDao.exists(any()) } answers { table.containsKey(firstArg()) }
        coEvery { metadataDao.updateValueAndType(any(), any(), any()) } answers {
            val id = firstArg<TxId>()
            table[id]?.let { table[id] = it.copy(value = secondArg(), type = thirdArg()) }
        }

        val walletData = mockk<WalletData>(relaxed = true)
        every { walletData.wallet } returns wallet
        every { walletData.transactionBag } returns wallet
        every { walletData.networkParameters } returns params
        val dashPayConfig = mockk<DashPayConfig>(relaxed = true)
        every { dashPayConfig.observePreservingErrors(DashPayConfig.CUTOVER_STATE) } answers {
            flow { emit(cutoverState()) }
        }

        // No platform metadata documents for the send.
        val documentDao = mockk<TransactionMetadataDocumentDao>(relaxed = true)
        coEvery { documentDao.getTransactionExchangeRate(any()) } returns null
        coEvery { documentDao.getSentTimestamp(any()) } returns null
        coEvery { documentDao.getTransactionMemo(any()) } returns null
        coEvery { documentDao.getTransactionService(any()) } returns null
        coEvery { documentDao.getTransactionTaxCategory(any()) } returns null
        coEvery { documentDao.getTransactionIconUrl(any()) } returns null
        coEvery { documentDao.getMerchantName(any()) } returns null
        coEvery { documentDao.getGiftCardNumber(any()) } returns null
        coEvery { documentDao.getGiftCardPin(any()) } returns null
        coEvery { documentDao.getBarcodeValue(any()) } returns null
        coEvery { documentDao.getBarcodeFormat(any()) } returns null
        coEvery { documentDao.getMerchantUrl(any()) } returns null

        val sdkStore = object : SdkTxMetadataSource {
            override suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata? =
                sdkLookup?.invoke(txId) ?: sdkRow.takeIf { txId == sdkSendId && sdkPresence == SdkTxPresence.HELD && sdkRowServed }?.copy()

            override suspend fun defaultMetadataFor(txIds: Collection<TxId>): Map<TxId, TransactionMetadata> {
                batchLookups.add(txIds.toSet())
                return txIds.mapNotNull { id -> defaultMetadataFor(id)?.let { id to it } }.toMap()
            }

            override suspend fun presenceOf(txId: TxId): SdkTxPresence =
                if (txId == sdkSendId) sdkPresence else SdkTxPresence.ABSENT
        }

        provider = WalletTransactionMetadataProvider(
            transactionMetadataDao = metadataDao,
            addressMetadataDao = addressDao,
            iconBitmapDao = mockk(relaxed = true),
            walletData = walletData,
            giftCardDao = mockk(relaxed = true),
            transactionRecordsDao = mockk(relaxed = true),
            swapOrderDao = mockk(relaxed = true),
            transactionMetadataChangeCacheDao = mockk(relaxed = true),
            transactionMetadataDocumentDao = documentDao,
            dashPayConfig = dashPayConfig,
            sdkTxMetadataSource = sdkStore
        )
    }

    /** What a 12.1 wallet stored for the send: dashj's reading. */
    private fun dashjMisreadRow() = TransactionMetadata(
        sdkSendId,
        timestamp = 1_765_000_000_000L,
        value = Coin.valueOf(40_000_000),
        type = TransactionCategory.Received
    )

    @Test
    fun `dashj misreads the SDK send as a receive`() {
        // The premise of every test below.
        assertEquals(org.bitcoinj.core.Coin.parseCoin("0.4"), sdkSend.getValue(wallet))
    }

    @Test
    fun `after the cutover a row for a send dashj holds takes the SDK's value and direction`() = runTest {
        provider.importTransactionMetadata(sdkSendId)

        val row = table[sdkSendId]
        assertNotNull(row)
        assertEquals(Coin.valueOf(-1_000_226), row!!.value)
        assertEquals(TransactionCategory.Sent, row.type)
        assertEquals(TaxCategory.Expense, row.defaultTaxCategory)
    }

    @Test
    fun `the dashj listener's insert takes the SDK's direction too`() = runTest {
        provider.syncTransaction(sdkSend)

        assertEquals(TransactionCategory.Sent, table[sdkSendId]?.type)
        assertEquals(TaxCategory.Expense, table[sdkSendId]?.defaultTaxCategory)
    }

    @Test
    fun `an unreadable cutover state counts as cut over`() = runTest {
        cutoverState = { throw java.io.IOException("datastore unreadable") }

        provider.importTransactionMetadata(sdkSendId)

        assertEquals(TransactionCategory.Sent, table[sdkSendId]?.type)
    }

    @Test
    fun `before the cutover dashj's row stands`() = runTest {
        cutoverState = { "DUAL_RUNNING" }

        provider.importTransactionMetadata(sdkSendId)

        assertEquals(Coin.valueOf(40_000_000), table[sdkSendId]?.value)
        assertEquals(TransactionCategory.Received, table[sdkSendId]?.type)
    }

    @Test
    fun `a tx the SDK store does not hold keeps dashj's row`() = runTest {
        sdkPresence = SdkTxPresence.ABSENT

        provider.importTransactionMetadata(sdkSendId)

        assertEquals(TransactionCategory.Received, table[sdkSendId]?.type)
    }

    @Test
    fun `no row while the SDK store holds the tx but cannot serve it`() = runTest {
        sdkRowServed = false

        provider.importTransactionMetadata(sdkSendId)
        assertNull(table[sdkSendId])

        // An unreadable store is not "not held" either.
        sdkPresence = SdkTxPresence.UNAVAILABLE
        provider.importTransactionMetadata(sdkSendId)
        assertNull(table[sdkSendId])
    }

    @Test
    fun `a stored misread row is corrected when its sheet opens, keeping the user's fields`() = runTest {
        table[sdkSendId] = dashjMisreadRow().copy(memo = "rent", taxCategory = TaxCategory.Income, rate = "30.1")

        provider.importTransactionMetadata(sdkSendId)

        val row = table[sdkSendId]!!
        assertEquals(Coin.valueOf(-1_000_226), row.value)
        assertEquals(TransactionCategory.Sent, row.type)
        // A category the user chose, the memo and the rate stay.
        assertEquals(TaxCategory.Income, row.taxCategory)
        assertEquals("rent", row.memo)
        assertEquals("30.1", row.rate)
    }

    @Test
    fun `a repair that read the SDK store earlier never puts back what a later one fixed`() = runTest {
        // Two imports of one row: the first reads the store while it still says received, the
        // second after it says sent. Whatever order their writes would land in, sent stays.
        table[sdkSendId] = dashjMisreadRow()
        val firstRead = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var lookups = 0
        sdkLookup = {
            if (++lookups == 1) {
                firstRead.complete(Unit)
                release.await()
                dashjMisreadRow().copy(value = Coin.valueOf(1))
            } else {
                sdkRow.copy()
            }
        }

        val first = launch { provider.importTransactionMetadata(sdkSendId) }
        firstRead.await()
        val second = launch { provider.importTransactionMetadata(sdkSendId) }
        testScheduler.advanceUntilIdle()
        release.complete(Unit)
        joinAll(first, second)

        assertEquals(TransactionCategory.Sent, table[sdkSendId]!!.type)
        assertEquals(Coin.valueOf(-1_000_226), table[sdkSendId]!!.value)
    }

    @Test
    fun `a stored row that agrees with the SDK is not rewritten`() = runTest {
        table[sdkSendId] = sdkRow.copy(memo = "rent")

        provider.importTransactionMetadata(sdkSendId)

        coVerify(exactly = 0) { metadataDao.updateValueAndType(any(), any(), any()) }
    }

    @Test
    fun `a stored send with a stale amount takes the SDK's amount`() = runTest {
        table[sdkSendId] = sdkRow.copy(value = Coin.valueOf(-1_000_000), memo = "rent")

        provider.importTransactionMetadata(sdkSendId)

        val row = table[sdkSendId]!!
        assertEquals(Coin.valueOf(-1_000_226), row.value)
        assertEquals(TransactionCategory.Sent, row.type)
        assertEquals("rent", row.memo)
    }

    @Test
    fun `a stored transfer is not rewritten`() = runTest {
        table[sdkSendId] = dashjMisreadRow().copy(type = TransactionCategory.TransferIn)

        provider.importTransactionMetadata(sdkSendId)

        coVerify(exactly = 0) { metadataDao.updateValueAndType(any(), any(), any()) }
    }

    @Test
    fun `before the cutover a stored row is not rewritten`() = runTest {
        cutoverState = { "DUAL_RUNNING" }
        table[sdkSendId] = dashjMisreadRow()

        provider.importTransactionMetadata(sdkSendId)

        coVerify(exactly = 0) { metadataDao.updateValueAndType(any(), any(), any()) }
    }

    @Test
    fun `after the cutover a platform sync batch includes the txs dashj holds`() = runTest {
        provider.withBatchedImport(listOf(sdkSendId)) {
            provider.importTransactionMetadata(sdkSendId)
        }

        assertEquals(listOf(setOf(sdkSendId)), batchLookups)
        assertEquals(TransactionCategory.Sent, table[sdkSendId]?.type)
    }

    @Test
    fun `before the cutover a platform sync batch skips the txs dashj holds`() = runTest {
        cutoverState = { "DUAL_RUNNING" }

        provider.withBatchedImport(listOf(sdkSendId)) { }

        assertEquals(emptyList<Set<TxId>>(), batchLookups)
    }

    @Test
    fun `a placeholder row a platform sync stored is corrected when its sheet opens`() = runTest {
        // What syncPlatformMetadata inserts while the SDK store cannot serve the transaction.
        table[sdkSendId] = TransactionMetadata(sdkSendId, 0L, Coin.ZERO, TransactionCategory.Invalid, memo = "rent")

        provider.importTransactionMetadata(sdkSendId)

        assertEquals(Coin.valueOf(-1_000_226), table[sdkSendId]?.value)
        assertEquals(TransactionCategory.Sent, table[sdkSendId]?.type)
        assertEquals("rent", table[sdkSendId]?.memo)
    }

    @Test
    fun `a platform merge and a gift card mark never write the value or the direction`() = runTest {
        table[sdkSendId] = sdkRow.copy()
        val platformRow = TransactionMetadata(sdkSendId, 0L, Coin.ZERO, TransactionCategory.Invalid, memo = "rent")

        provider.syncPlatformMetadata(sdkSendId, platformRow, null, null)
        provider.markGiftCardTransaction(sdkSendId, "piggycards", null)

        // Whole-row writes of a row read earlier would put back a value corrected meanwhile.
        coVerify(exactly = 0) { metadataDao.update(any()) }
        coVerify { metadataDao.mergePlatformFields(sdkSendId, null, null, null, null, "rent", null, 0L) }
        coVerify { metadataDao.updateService(sdkSendId, "piggycards") }
        coVerify { metadataDao.updateTaxCategory(sdkSendId, TaxCategory.Expense) }
    }

    @Test
    fun `an address mark of a transaction dashj holds is read from dashj when the SDK store cannot serve it`() = runTest {
        coEvery { addressDao.loadAll() } returns listOf(
            org.dash.wallet.common.data.entity.AddressMetadata(
                externalAddress.toBase58(),
                false,
                TaxCategory.TransferOut,
                "coinbase"
            )
        )
        table[sdkSendId] = sdkRow.copy()

        assertEquals(TaxCategory.TransferOut, provider.getTransactionMetadata(sdkSendId)?.taxCategory)
    }
}
