/*
 * Copyright 2024 Dash Core Group.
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
import de.schildbach.wallet.database.dao.TxHistoricalRate
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.util.toTxId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.utils.ExchangeRate
import org.bitcoinj.utils.Fiat
import org.bitcoinj.wallet.Wallet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/**
 * The one-time copy of the dashj wallet's exchange rates into the metadata table
 * ([DashjRateMigration]): only a missing rate is written, the pass is recorded as
 * done only when every one was, and it never runs twice.
 */
class DashjRateMigrationTest {
    private val params = TestNet3Params.get().also { Context.getOrCreate(it) }
    private val wallet = mockk<Wallet>()
    private val walletData = mockk<WalletData> { every { wallet } returns this@DashjRateMigrationTest.wallet }
    private val dao = mockk<TransactionMetadataDao>()
    private val provider = mockk<WalletTransactionMetadataProvider>()
    private val config = mockk<DashPayConfig>(relaxed = true)

    private fun tx(amount: String, rate: String?) = Transaction(params).apply {
        addOutput(Coin.parseCoin(amount), Address.fromBase58(params, "yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"))
        if (rate != null) exchangeRate = ExchangeRate(Fiat.parseFiat("USD", rate))
    }

    private fun stored(tx: Transaction) = TxHistoricalRate(tx.txId.toTxId(), "USD", "28.15")

    private fun migration(scope: kotlinx.coroutines.CoroutineScope) =
        DashjRateMigration(walletData, dao, provider, config, scope)

    private fun notDoneYet() {
        coEvery { config.getPreservingErrors(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA) } returns null
    }

    @Test
    fun copiesOnlyTheRatesTheTableLacks_thenRecordsThePassAsDone() = runTest {
        val inTable = tx("0.5", "28.15")
        val missing = tx("0.25", "31.40")
        val noRate = tx("0.1", null)
        notDoneYet()
        every { wallet.getTransactions(true) } returns setOf(inTable, missing, noRate)
        coEvery { dao.loadHistoricalRates(any()) } returns listOf(stored(inTable))
        coEvery { provider.copyRateIfMissing(any()) } returns true

        assertEquals(1, migration(this).runOnce())

        coVerify(exactly = 1) { provider.copyRateIfMissing(missing) }
        // A rate the table already has is left alone; a transaction without one has nothing to copy.
        coVerify(exactly = 0) { provider.copyRateIfMissing(inTable) }
        coVerify(exactly = 0) { provider.copyRateIfMissing(noRate) }
        coVerify(exactly = 1) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, true) }
        // The Past save skips transactions older than its last run: reopened before
        // the first rate is written and again after the last, so these are not skipped.
        io.mockk.coVerifyOrder {
            config.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, 0L)
            provider.copyRateIfMissing(missing)
            config.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, 0L)
            config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, true)
        }
    }

    @Test
    fun runOnceAndAwait_returnsOnlyAfterThePassHasEnded() = runTest {
        val missing = tx("0.25", "31.40")
        notDoneYet()
        every { wallet.getTransactions(true) } returns setOf(missing)
        coEvery { dao.loadHistoricalRates(any()) } returns emptyList()
        coEvery { provider.copyRateIfMissing(any()) } returns true

        migration(this).runOnceAndAwait()

        // What a Past save relies on: the rate is in the table and the pass recorded.
        coVerify(exactly = 1) { provider.copyRateIfMissing(missing) }
        coVerify(exactly = 1) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, true) }
    }

    @Test
    fun nothingMissing_isStillRecordedAsDone() = runTest {
        val inTable = tx("0.5", "28.15")
        notDoneYet()
        every { wallet.getTransactions(true) } returns setOf(inTable)
        coEvery { dao.loadHistoricalRates(any()) } returns listOf(stored(inTable))

        assertEquals(0, migration(this).runOnce())

        coVerify(exactly = 0) { provider.copyRateIfMissing(any()) }
        coVerify(exactly = 1) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, true) }
        // Nothing copied: the user's last Past save still stands.
        coVerify(exactly = 0) { config.set(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE, any()) }
    }

    @Test
    fun aPassAlreadyRecorded_doesNotTouchTheWallet() = runTest {
        // An install that ran it on an earlier launch, cutover long since committed.
        coEvery { config.getPreservingErrors(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA) } returns true

        assertNull(migration(this).runOnce())

        coVerify(exactly = 0) { dao.loadHistoricalRates(any()) }
        coVerify(exactly = 0) { provider.copyRateIfMissing(any()) }
        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }
    }

    @Test
    fun aFailedCopy_leavesThePassToBeRetried_andTheOthersAreStillCopied() = runTest {
        val failing = tx("0.5", "28.15")
        val fine = tx("0.25", "31.40")
        notDoneYet()
        every { wallet.getTransactions(true) } returns setOf(failing, fine)
        coEvery { dao.loadHistoricalRates(any()) } returns emptyList()
        coEvery { provider.copyRateIfMissing(failing) } throws IllegalStateException("injected")
        coEvery { provider.copyRateIfMissing(fine) } returns true

        assertEquals(1, migration(this).runOnce())

        coVerify(exactly = 1) { provider.copyRateIfMissing(fine) }
        // Not recorded: the next launch runs it again, and skips the one now in the table.
        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }
    }

    @Test
    fun noWalletLoadedYet_attemptsNothingAndRecordsNothing() = runTest {
        notDoneYet()
        every { walletData.wallet } returns null

        assertNull(migration(this).runOnce())

        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }
    }

    @Test
    fun anUnreadableLatch_meansNoPassThisLaunch() = runTest {
        // Unreadable is not "not done": running on it could repeat the pass on every launch.
        coEvery {
            config.getPreservingErrors(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA)
        } throws IOException("store unreadable")

        val result = runCatching { migration(this).runOnce() }

        assert(result.exceptionOrNull() is IOException)
        coVerify(exactly = 0) { provider.copyRateIfMissing(any()) }
        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }
    }

    @Test
    fun missingRatesAreFoundByTransactionId() {
        val a = tx("0.5", "28.15")
        val b = tx("0.25", "31.40")
        assertEquals(listOf(b), txsMissingStoredRate(listOf(a, b), setOf(a.txId.toString())))
        assertEquals(listOf(a, b), txsMissingStoredRate(listOf(a, b), emptySet()))
    }

    @Test
    fun stoppedForAWalletWipe_noPassRunsUntilTheWipeIsDone() = runTest {
        val missing = tx("0.25", "31.40")
        notDoneYet()
        every { wallet.getTransactions(true) } returns setOf(missing)
        coEvery { dao.loadHistoricalRates(any()) } returns emptyList()
        coEvery { provider.copyRateIfMissing(any()) } returns true
        val migration = migration(this)

        migration.stopForWalletWipe()
        assertNull(migration.runOnce())
        migration.runOnceAsync()
        testScheduler.advanceUntilIdle()

        // Neither a row of the wiped wallet nor its done-flag is written.
        coVerify(exactly = 0) { provider.copyRateIfMissing(any()) }
        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }

        migration.resumeAfterWalletWipe()
        assertEquals(1, migration.runOnce())
    }

    @Test
    fun aWalletWipe_cancelsARunningPassBeforeItRecordsAnything() = runTest {
        val first = tx("0.5", "28.15")
        val second = tx("0.25", "31.40")
        notDoneYet()
        every { wallet.getTransactions(true) } returns linkedSetOf(first, second)
        coEvery { dao.loadHistoricalRates(any()) } returns emptyList()
        val reachedFirst = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { provider.copyRateIfMissing(any()) } coAnswers {
            reachedFirst.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val migration = migration(this)

        migration.runOnceAsync()
        reachedFirst.await()
        migration.stopForWalletWipe()

        coVerify(exactly = 1) { provider.copyRateIfMissing(any()) }
        coVerify(exactly = 0) { config.set(DashPayConfig.DASHJ_RATES_COPIED_TO_METADATA, any()) }
    }

    @Test
    fun aStoredRateIsAUsablePair() {
        assert(hasStoredRate("USD", "28.15"))
        // The text an older Platform merge stored for "no rate", and half pairs.
        assert(!hasStoredRate("USD", "null"))
        assert(!hasStoredRate(null, "28.15"))
        assert(!hasStoredRate("USD", null))
    }
}
