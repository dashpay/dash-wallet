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

package de.schildbach.wallet.service.platform.sdk

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.WalletTransaction
import org.dashfoundation.dashsdk.persistence.dao.TransactionDao
import org.dashfoundation.dashsdk.persistence.entities.TransactionEntity
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [DashSdkTxRowSource]: the shared row's bytes and context, with the bound wallet's own fee
 * (platform#7456), which stays null until Rust writes the wallet's accounting row, so the
 * probe's re-poll and TXO join still run.
 */
class DashSdkTxRowSourceTest {

    private val wire = ByteArray(32) { it.toByte() }
    private val raw = byteArrayOf(1, 2, 3)
    private val walletHex = "01".repeat(32)

    private val row = mockk<TransactionEntity> {
        every { txid } returns wire
        every { transactionData } returns raw
        every { context } returns 1
    }

    private fun source(
        walletIds: Set<String>,
        walletTransactions: suspend () -> List<WalletTransaction>
    ): DashSdkTxRowSource {
        val txDao = mockk<TransactionDao> {
            coEvery { getByTxid(any()) } returns row
            coEvery { getWalletTransactions(any(), any()) } coAnswers { walletTransactions() }
        }
        val db = mockk<DashDatabase> { every { transactionDao() } returns txDao }
        val manager = mockk<PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(walletIds.associateWith { mockk(relaxed = true) })
        }
        val service = mockk<DashSdkService> {
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        return DashSdkTxRowSource(service)
    }

    @Test
    fun `the fee is the bound wallet's own once its accounting row is written`() {
        val read = runBlocking {
            source(setOf(walletHex)) { listOf(WalletTransaction(row, -10_247L, 1, 247L)) }.sdkTxRow(wire)
        }!!
        assertEquals(247L, read.feeDuffs)
        assertArrayEquals(raw, read.rawTxBytes)
        assertEquals(1, read.context)
    }

    @Test
    fun `the fee stays unknown while the accounting row is unwritten, and the row is still returned`() {
        val unwritten = runBlocking {
            source(setOf(walletHex)) { listOf(WalletTransaction(row, null, null, null)) }.sdkTxRow(wire)
        }!!
        assertNull(unwritten.feeDuffs)
        assertArrayEquals(raw, unwritten.rawTxBytes)

        // No single bound wallet, or a failed read: unknown, never another wallet's fee or 0.
        val ambiguous = runBlocking {
            source(setOf(walletHex, "02".repeat(32))) { listOf(WalletTransaction(row, -1L, 1, 1L)) }.sdkTxRow(wire)
        }!!
        assertNull(ambiguous.feeDuffs)
        val failed = runBlocking {
            source(setOf(walletHex)) { throw IllegalStateException("db closed") }.sdkTxRow(wire)
        }!!
        assertNull(failed.feeDuffs)
        assertEquals(1, failed.context)
    }
}
