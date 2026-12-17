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
import de.schildbach.wallet.database.dao.AddressMetadataDao
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.AddressMetadata
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.common.transactions.TxInfo
import org.dash.wallet.common.transactions.TxInputInfo
import org.dash.wallet.common.transactions.TxOutputInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Address marks (a deposit address of an exchange marked Transfer Out, a receive address given
 * to an exchange marked Transfer In) set a transaction's default tax category. They were read
 * from the dashj wallet only, so after the cutover a transaction only the SDK holds lost its
 * mark: a deposit to an exchange read as an Expense, a withdrawal from one as Income.
 */
class WalletTransactionMetadataProviderAddressMarkTest {

    private val depositTxId = TxId.wrap("1111111111111111111111111111111111111111111111111111111111111111")
    private val withdrawalTxId = TxId.wrap("2222222222222222222222222222222222222222222222222222222222222222")
    private val exchangeDeposit = "yXAgYqn2caKexchangeDepositAddress"
    private val myReceiveAddress = "yMyReceiveAddressGivenToTheExchange"

    private val marks = mutableListOf(
        AddressMetadata(exchangeDeposit, false, TaxCategory.TransferOut, "coinbase"),
        AddressMetadata(myReceiveAddress, false, TaxCategory.TransferIn, "coinbase")
    )
    private val table = mutableMapOf<TxId, TransactionMetadata>()
    private val transactions = mutableMapOf<String, TxInfo>()
    private var inputReads = 0

    private lateinit var provider: WalletTransactionMetadataProvider

    /** A transaction as the wallet's view serves it; [inputReads] counts reads of its inputs. */
    private fun txInfo(txId: TxId, inputAddress: String?, vararg outputs: String) = TxInfo(
        txId = txId.toString(),
        updateTimeMillis = 1_765_000_000_000L,
        inputs = {
            inputReads++
            listOf(TxInputInfo(inputAddress, connectedIsMine = true))
        },
        outputs = { outputs.mapIndexed { i, address -> TxOutputInfo(1_000L, address, index = i) } }
    )

    private fun row(txId: TxId, sent: Boolean, taxCategory: TaxCategory? = null) = TransactionMetadata(
        txId,
        timestamp = 1_765_000_000_000L,
        value = Coin.valueOf(if (sent) -1_000_226 else 1_000_000),
        type = if (sent) TransactionCategory.Sent else TransactionCategory.Received,
        taxCategory = taxCategory
    )

    @Before
    fun setUp() {
        // Only the SDK holds these: the held dashj wallet has neither.
        transactions[depositTxId.toString()] = txInfo(depositTxId, "yMyChangeInput", exchangeDeposit, "yMyChange")
        transactions[withdrawalTxId.toString()] = txInfo(withdrawalTxId, null, myReceiveAddress)
        table[depositTxId] = row(depositTxId, sent = true)
        table[withdrawalTxId] = row(withdrawalTxId, sent = false)

        val metadataDao = mockk<TransactionMetadataDao>(relaxed = true)
        coEvery { metadataDao.load(any<TxId>()) } answers { table[firstArg()]?.copy() }
        every { metadataDao.observe(any()) } answers { flowOf(table[firstArg()]?.copy()) }
        coEvery { metadataDao.load() } answers { table.values.map { it.copy() } }

        val addressDao = mockk<AddressMetadataDao>(relaxed = true)
        coEvery { addressDao.loadAll() } answers { marks.toList() }
        coEvery { addressDao.count() } answers { marks.size }
        coEvery { addressDao.loadRecipient(any()) } answers {
            marks.firstOrNull { !it.isInput && it.address == firstArg<String>() }
        }
        coEvery { addressDao.loadSender(any()) } answers {
            marks.firstOrNull { it.isInput && it.address == firstArg<String>() }
        }

        val wallet = mockk<org.bitcoinj.wallet.Wallet>(relaxed = true)
        every { wallet.getTransaction(any()) } returns null
        val walletData = mockk<WalletData>(relaxed = true)
        every { walletData.wallet } returns wallet
        val walletView = mockk<WalletDataProvider>()
        every { walletView.getTransaction(any()) } answers { transactions[firstArg<String>()] }

        provider = WalletTransactionMetadataProvider(
            transactionMetadataDao = metadataDao,
            addressMetadataDao = addressDao,
            iconBitmapDao = mockk(relaxed = true),
            walletData = walletData,
            giftCardDao = mockk(relaxed = true),
            transactionRecordsDao = mockk(relaxed = true),
            swapOrderDao = mockk(relaxed = true),
            transactionMetadataChangeCacheDao = mockk(relaxed = true),
            transactionMetadataDocumentDao = mockk(relaxed = true),
            dashPayConfig = mockk(relaxed = true),
            sdkTxMetadataSource = object : SdkTxMetadataSource {
                override suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata? = null
                override suspend fun defaultMetadataFor(txIds: Collection<TxId>) = emptyMap<TxId, TransactionMetadata>()
                override suspend fun presenceOf(txId: TxId) = SdkTxPresence.HELD
            },
            walletDataProvider = dagger.Lazy { walletView }
        )
    }

    @Test
    fun `the sheet shows Transfer Out for a deposit to an exchange only the SDK holds`() = runTest {
        assertEquals(TaxCategory.TransferOut, provider.observeTransactionMetadata(depositTxId).first()?.taxCategory)
        assertEquals(TaxCategory.TransferOut, provider.getTransactionMetadata(depositTxId)?.taxCategory)
    }

    @Test
    fun `the sheet shows Transfer In for a withdrawal from an exchange only the SDK holds`() = runTest {
        assertEquals(TaxCategory.TransferIn, provider.observeTransactionMetadata(withdrawalTxId).first()?.taxCategory)
    }

    @Test
    fun `a spent input's sender mark comes first`() = runTest {
        marks += AddressMetadata("yMyChangeInput", true, TaxCategory.Expense, "maya")

        assertEquals(TaxCategory.Expense, provider.getTransactionMetadata(depositTxId)?.taxCategory)
    }

    @Test
    fun `a category the user chose stands`() = runTest {
        table[depositTxId] = row(depositTxId, sent = true, taxCategory = TaxCategory.Expense)

        assertEquals(TaxCategory.Expense, provider.observeTransactionMetadata(depositTxId).first()?.taxCategory)
        val exported = provider.getAllTransactionMetadata().associateBy { it.txId }
        assertEquals(TaxCategory.Expense, exported[depositTxId]?.taxCategory)
    }

    @Test
    fun `a transaction no source holds has no mark`() = runTest {
        transactions.clear()

        assertNull(provider.observeTransactionMetadata(depositTxId).first()?.taxCategory)
    }

    @Test
    fun `the export applies the marks to transactions only the SDK holds`() = runTest {
        val exported = provider.getAllTransactionMetadata().associateBy { it.txId }

        assertEquals(TaxCategory.TransferOut, exported[depositTxId]?.taxCategory)
        assertEquals(TaxCategory.TransferIn, exported[withdrawalTxId]?.taxCategory)
        // No sender marks: the export never reads (decodes) the spent outputs.
        assertEquals(0, inputReads)
    }

    @Test
    fun `the export reads no transaction when there are no marks`() = runTest {
        marks.clear()
        transactions.clear()

        val exported = provider.getAllTransactionMetadata()

        assertEquals(2, exported.size)
        exported.forEach { assertNull(it.taxCategory) }
    }
}
