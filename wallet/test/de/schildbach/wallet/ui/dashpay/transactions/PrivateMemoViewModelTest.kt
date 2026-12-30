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
package de.schildbach.wallet.ui.dashpay.transactions

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import de.schildbach.wallet.util.toTxId
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.transactions.TransactionCategory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule

/** The private-note dialog's model: its reads and writes can wait behind the dashj wallet lock. */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateMemoViewModelTest {
    @get:Rule
    val instantTaskExecutorRule: TestRule = InstantTaskExecutorRule()

    private val txId = Sha256Hash.wrap("ab".repeat(32))
    private val metadataProvider = mockk<TransactionMetadataProvider>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a note typed while the stored one loads is kept`() = runBlocking {
        val stored = CompletableDeferred<TransactionMetadata?>()
        coEvery { metadataProvider.getTransactionMetadata(txId.toTxId()) } coAnswers { stored.await() }
        val viewModel = PrivateMemoViewModel(metadataProvider, mockk(relaxed = true))
        viewModel.init(txId)

        viewModel.onMemoEdited("rent")
        stored.complete(
            TransactionMetadata(txId.toTxId(), 0L, Coin.ZERO, TransactionCategory.Sent, memo = "old")
        )
        // the load has finished, its result applied
        withTimeout(5_000) { viewModel.viewModelScope.coroutineContext.job.children.toList().joinAll() }

        assertEquals("rent", viewModel.memo.value)
        assertTrue(viewModel.canSave.value == true)
    }

    @Test
    fun `a note cleared while the stored one loads stays cleared`() = runBlocking {
        val stored = CompletableDeferred<TransactionMetadata?>()
        coEvery { metadataProvider.getTransactionMetadata(txId.toTxId()) } coAnswers { stored.await() }
        val viewModel = PrivateMemoViewModel(metadataProvider, mockk(relaxed = true))
        viewModel.init(txId)

        viewModel.onMemoEdited("r")
        viewModel.onMemoEdited("")
        stored.complete(
            TransactionMetadata(txId.toTxId(), 0L, Coin.ZERO, TransactionCategory.Sent, memo = "old")
        )
        withTimeout(5_000) { viewModel.viewModelScope.coroutineContext.job.children.toList().joinAll() }

        assertEquals("", viewModel.memo.value)
        assertTrue("clearing the stored note is a change", viewModel.canSave.value == true)
    }

    @Test
    fun `a save waits for the initial load, which can create the row`() = runBlocking {
        val stored = CompletableDeferred<TransactionMetadata?>()
        coEvery { metadataProvider.getTransactionMetadata(txId.toTxId()) } coAnswers { stored.await() }
        val viewModel = PrivateMemoViewModel(metadataProvider, mockk(relaxed = true))
        viewModel.init(txId)
        viewModel.onMemoEdited("rent")

        val save = launch(Dispatchers.Default) { viewModel.saveMemo() }
        kotlinx.coroutines.delay(200)
        coVerify(exactly = 0) { metadataProvider.setTransactionMemo(any(), any(), any()) }

        stored.complete(null)
        withTimeout(5_000) { save.join() }
        coVerify(exactly = 1) { metadataProvider.setTransactionMemo(txId.toTxId(), "rent", any()) }
    }

    @Test
    fun `a note is saved off the main thread`() = runBlocking {
        coEvery { metadataProvider.getTransactionMetadata(txId.toTxId()) } returns null
        var savedOn: Thread? = null
        coEvery { metadataProvider.setTransactionMemo(any(), any(), any()) } answers { savedOn = Thread.currentThread() }
        val viewModel = PrivateMemoViewModel(metadataProvider, mockk(relaxed = true))
        viewModel.init(txId)

        viewModel.onMemoEdited("rent")
        viewModel.saveMemo()

        coVerify(exactly = 1) { metadataProvider.setTransactionMemo(txId.toTxId(), "rent", any()) }
        val thread = savedOn
        assertNotNull("saved", thread)
        assertNotEquals(Thread.currentThread(), thread)
    }
}
