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
import de.schildbach.wallet.service.platform.sdk.SdkTxAddresses
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.AddressMetadata
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Address marks (a deposit address of an exchange marked Transfer Out, a receive address given
 * to an exchange marked Transfer In) set a transaction's default tax category. They were read
 * from the dashj wallet only, so after the cutover a transaction only the SDK holds lost its
 * mark: a deposit to an exchange read as an Expense, a withdrawal from one as Income. The sheet
 * now reads the addresses from the SDK store's detail; the CSV export applies the marks itself
 * (TransactionExportTest).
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
    private val sdkAddresses = mutableMapOf<TxId, SdkTxAddresses>()

    private lateinit var provider: WalletTransactionMetadataProvider

    private fun row(txId: TxId, sent: Boolean, taxCategory: TaxCategory? = null) = TransactionMetadata(
        txId,
        timestamp = 1_765_000_000_000L,
        value = Coin.valueOf(if (sent) -1_000_226 else 1_000_000),
        type = if (sent) TransactionCategory.Sent else TransactionCategory.Received,
        taxCategory = taxCategory
    )

    private val refunds = mutableSetOf<TxId>()
    private val refundChanges = MutableStateFlow(0)

    @Before
    fun setUp() {
        // Only the SDK holds these: the held dashj wallet has neither.
        sdkAddresses[depositTxId] = SdkTxAddresses(listOf("yMyChangeInput"), listOf(exchangeDeposit))
        sdkAddresses[withdrawalTxId] = SdkTxAddresses(emptyList(), listOf(myReceiveAddress))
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

        provider = WalletTransactionMetadataProvider(
            transactionMetadataDao = metadataDao,
            addressMetadataDao = addressDao,
            iconBitmapDao = mockk(relaxed = true),
            walletData = walletData,
            giftCardDao = mockk(relaxed = true) {
                coEvery { isRefund(any()) } answers { firstArg<TxId>() in refunds }
                every { observeIsRefund(any()) } answers {
                    val txId = firstArg<TxId>()
                    refundChanges.map { txId in refunds }
                }
            },
            transactionRecordsDao = mockk(relaxed = true),
            swapOrderDao = mockk(relaxed = true),
            transactionMetadataChangeCacheDao = mockk(relaxed = true),
            transactionMetadataDocumentDao = mockk(relaxed = true),
            dashPayConfig = mockk(relaxed = true),
            sdkTxMetadataSource = object : SdkTxMetadataSource {
                override suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata? = null
                override suspend fun defaultMetadataFor(txIds: Collection<TxId>) = emptyMap<TxId, TransactionMetadata>()
                override suspend fun presenceOf(txId: TxId) = SdkTxPresence.HELD
                override suspend fun addressesOf(txId: TxId) = sdkAddresses[txId]
            }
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
    }

    @Test
    fun `a transaction no source holds has no mark`() = runTest {
        sdkAddresses.clear()

        assertNull(provider.observeTransactionMetadata(depositTxId).first()?.taxCategory)
    }

    @Test
    fun `the export gets the rows as stored and every mark`() = runTest {
        val exported = provider.getAllTransactionMetadata()

        exported.forEach { assertNull(it.taxCategory) }
        assertEquals(marks.toSet(), provider.getAddressMarks().toSet())
    }

    @Test
    fun `an open sheet follows a refund that is recognized and withdrawn`() = runTest {
        marks.clear()
        val seen = mutableListOf<TaxCategory?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            provider.observeTransactionMetadata(withdrawalTxId).collect { seen += it?.taxCategory }
        }
        refunds += withdrawalTxId
        refundChanges.value++
        refunds -= withdrawalTxId
        refundChanges.value++

        assertEquals(listOf(null, TaxCategory.TransferIn, null), seen)
    }

    @Test
    fun `a gift card refund is Transfer In, unless the user chose otherwise`() = runTest {
        marks.clear()
        assertNull(provider.getTransactionMetadata(withdrawalTxId)?.taxCategory)

        refunds += withdrawalTxId
        assertEquals(TaxCategory.TransferIn, provider.observeTransactionMetadata(withdrawalTxId).first()?.taxCategory)
        assertEquals(TaxCategory.TransferIn, provider.getTransactionMetadata(withdrawalTxId)?.taxCategory)

        table[withdrawalTxId] = row(withdrawalTxId, sent = false, taxCategory = TaxCategory.Income)
        assertEquals(TaxCategory.Income, provider.getTransactionMetadata(withdrawalTxId)?.taxCategory)
    }

    @Test
    fun `a refund's category is not published as a choice, an address mark's still is`() = runTest {
        refunds += withdrawalTxId
        marks.removeAll { it.taxCategory == TaxCategory.TransferIn }

        assertEquals(TaxCategory.TransferIn, provider.getTransactionMetadata(withdrawalTxId)?.taxCategory)
        assertNull(provider.getTransactionMetadataToPublish(withdrawalTxId)?.taxCategory)
        assertEquals(TaxCategory.TransferOut, provider.getTransactionMetadataToPublish(depositTxId)?.taxCategory)

        // the user's own choice is published
        table[withdrawalTxId] = row(withdrawalTxId, sent = false, taxCategory = TaxCategory.TransferIn)
        assertEquals(TaxCategory.TransferIn, provider.getTransactionMetadataToPublish(withdrawalTxId)?.taxCategory)
    }
}
