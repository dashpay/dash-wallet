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
package de.schildbach.wallet.service.platform

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.TopUp
import de.schildbach.wallet.payments.FundingSelectionLock
import de.schildbach.wallet.payments.PendingDirectPaymentVerifier
import de.schildbach.wallet.payments.WalletWipedCancellationException
import de.schildbach.wallet.service.platform.sdk.SdkTopUpRecoveryService
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionConfidence
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.bouncycastle.crypto.params.KeyParameter
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dapiclient.DapiClient
import org.dashj.platform.dapiclient.model.GetTransactionResponse
import org.dashj.platform.dashpay.IdentityStatus
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.identity.Identity
import org.dashj.platform.sdk.platform.Identities
import org.dashj.platform.sdk.platform.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.concurrent.TimeUnit

class OrphanedRegistrationLockTest {
    private class FakeTopUpsDao : TopUpsDao {
        val rows = mutableMapOf<Sha256Hash, TopUp>()
        // Like Room's suspend DAO methods, the two the sweep calls throw once its coroutine is cancelled.
        override suspend fun insert(topUp: TopUp) {
            currentCoroutineContext().ensureActive()
            rows[topUp.txId] = topUp
        }
        override suspend fun getByUserId(userId: String) = rows.values.filter { it.toUserId == userId }
        override suspend fun getByTxId(txId: Sha256Hash): TopUp? {
            currentCoroutineContext().ensureActive()
            return rows[txId]
        }
        override fun observe(txId: Sha256Hash): Flow<TopUp?> = flowOf(rows[txId])
        override suspend fun getAll() = rows.values.toList()
        override suspend fun clear() = rows.clear()
        override suspend fun count() = rows.size
        override fun getUnused() = rows.values.filter { it.notUsed() }
    }

    private val ownId = hash("aa")
    private val context = Context(TestNet3Params.get())
    private val topUpsDao = FakeTopUpsDao()
    private val identityRepository = mockk<IdentityRepository>(relaxed = true)
    private val platformService = mockk<PlatformService>(relaxed = true)
    private val platformRepo = mockk<PlatformRepo>(relaxed = true)
    private val authExtension = mockk<AuthenticationGroupExtension>(relaxed = true)
    private val wallet = mockk<Wallet>(relaxed = true)
    private val walletData = mockk<WalletData>(relaxed = true)
    private val verifier = mockk<PendingDirectPaymentVerifier>()
    private val own = mockk<BlockchainIdentity>(relaxed = true)
    private val ownIdentity = mockk<Identity>(relaxed = true)
    private val identities = mockk<Identities>()
    private val dapiClient = mockk<DapiClient>()
    private val lockKey = mockk<ECKey>()
    private val fundingLock = FundingSelectionLock()
    private val sdkTopUpRecoveryService = mockk<SdkTopUpRecoveryService>(relaxed = true)

    init {
        every { platformRepo.platform } returns platformService
        every { platformService.client } returns dapiClient
        every { dapiClient.getTransactionKotlin(any()) } returns null
        every { wallet.context } returns context
        every { wallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) } returns authExtension
        every { walletData.wallet } returns wallet
        coEvery { verifier.awaitRestored() } just Runs
        every { platformService.getIdentity(any<Identifier>()) } returns null
        every { own.uniqueId } returns ownId
        every { own.uniqueIdString } returns "own"
        every { own.registrationStatus } returns IdentityStatus.REGISTERED
        every { own.identity } returns ownIdentity
        every { own.platform } returns mockk<Platform>().also { every { it.identities } returns identities }
        every { identities.topUp(any(), any(), any<Transaction>(), any<Long>(), any()) } returns 3_000_000_000L
        every { lockKey.isEncrypted } returns false
        every { identityRepository.blockchainIdentity } returns own
    }

    private fun repository() = TopUpRepositoryImpl(
        mockk(relaxed = true), walletData, identityRepository, platformRepo, topUpsDao,
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        sdkTopUpRecoveryService, verifier, mockk(relaxed = true), fundingLock
    )

    private fun hash(hex: String) = Sha256Hash.wrap(hex.repeat(32))

    private fun onCore(hex: String, height: Int, chainLocked: Boolean = true) {
        every { dapiClient.getTransactionKotlin(hex.repeat(32)) } returns
            GetTransactionResponse(ByteArray(0), hash("ee"), height, 6, false, chainLocked)
    }

    /** A dashj registration lock that Platform's Core reports chain locked at [minedAt], unless null. */
    private fun lock(
        hex: String,
        identityId: Sha256Hash = hash(hex),
        minedAt: Int? = MINED_AT,
        ageMs: Long = TimeUnit.DAYS.toMillis(1),
        updateTime: Date = Date(System.currentTimeMillis() - ageMs),
        confidence: TransactionConfidence = TransactionConfidence(hash(hex))
    ): AssetLockTransaction {
        val tx = mockk<AssetLockTransaction>(relaxed = true)
        every { tx.txId } returns hash(hex)
        every { tx.identityId } returns identityId
        every { tx.assetLockPublicKey } returns lockKey
        every { tx.getConfidence(any<Context>()) } returns confidence
        val walletCopy = mockk<Transaction>(relaxed = true)
        every { walletCopy.updateTime } returns updateTime
        every { wallet.getTransaction(hash(hex)) } returns walletCopy
        minedAt?.let { onCore(hex, it) }
        return tx
    }

    private fun fundingLocks(vararg locks: AssetLockTransaction) {
        every { authExtension.identityFundingTransactions } returns locks.toList()
    }

    private fun toppedUp(lock: AssetLockTransaction, height: Int = MINED_AT) =
        verify { identities.topUp(ownIdentity, 0, lock, height.toLong(), lockKey) }

    private fun assertNotToppedUp() =
        verify(exactly = 0) { identities.topUp(any(), any(), any<Transaction>(), any<Long>(), any()) }

    private fun rejectAsUsed(lock: AssetLockTransaction) {
        every { identities.topUp(any(), any(), lock, any<Long>(), any()) } throws IllegalStateException(
            "Asset lock transaction ${lock.txId} output 0 already completely used"
        )
    }

    @Test
    fun `credits a mined registration lock that never registered an identity`() = runTest {
        val orphan = lock("01")
        fundingLocks(orphan)

        repository().checkTopUps(null)

        toppedUp(orphan)
        verify(exactly = 0) { own.topUp(any(), any(), any(), any()) }
        val row = topUpsDao.rows.getValue(hash("01"))
        assertEquals("own", row.toUserId)
        assertEquals(true, row.used())
    }

    @Test
    fun `credits a lock still pending in dashj at Core's height and leaves the wallet's copy as it was`() = runTest {
        val confidence = TransactionConfidence(hash("11"))
        confidence.confidenceType = TransactionConfidence.ConfidenceType.PENDING
        val orphan = lock("11", minedAt = 1234, confidence = confidence)
        fundingLocks(orphan)

        repository().checkTopUps(null)

        toppedUp(orphan, 1234)
        assertEquals(TransactionConfidence.ConfidenceType.PENDING, confidence.confidenceType)
        assertEquals(true, topUpsDao.rows.getValue(hash("11")).used())
    }

    @Test
    fun `uses Core's height over the one dashj saved`() = runTest {
        val confidence = TransactionConfidence(hash("12"))
        confidence.appearedAtChainHeight = 900
        val orphan = lock("12", minedAt = 1000, confidence = confidence)
        fundingLocks(orphan)

        repository().checkTopUps(null)

        toppedUp(orphan, 1000)
        assertEquals(900, confidence.appearedAtChainHeight)
    }

    @Test
    fun `a rejected height does not stop a later launch from using the corrected one`() = runTest {
        val orphan = lock("14", minedAt = 999)
        fundingLocks(orphan)
        every { identities.topUp(any(), any(), orphan, 999L, any()) } throws
            IllegalStateException("Core chain locked height is below the proof height")

        repository().checkTopUps(null)
        assertNull(topUpsDao.rows[hash("14")])

        onCore("14", 1000)
        repository().checkTopUps(null)

        toppedUp(orphan, 1000)
        assertEquals(true, topUpsDao.rows.getValue(hash("14")).used())
    }

    @Test
    fun `decrypts the lock key with the wallet key`() = runTest {
        val orphan = lock("15")
        fundingLocks(orphan)
        val aesKey = KeyParameter(ByteArray(32))
        val decrypted = mockk<ECKey>()
        every { lockKey.isEncrypted } returns true
        every { lockKey.decrypt(aesKey) } returns decrypted

        repository().checkTopUps(aesKey)

        verify { identities.topUp(ownIdentity, 0, orphan, MINED_AT.toLong(), decrypted) }
    }

    @Test
    fun `skips a lock whose identity exists`() = runTest {
        fundingLocks(lock("02"))
        every { platformService.getIdentity(Identifier.from(hash("02"))) } returns mockk(relaxed = true)

        repository().checkTopUps(null)

        assertNotToppedUp()
        assertNull(topUpsDao.rows[hash("02")])
    }

    @Test
    fun `skips the lock that registered the wallet's identity`() = runTest {
        fundingLocks(lock("03", identityId = ownId))

        repository().checkTopUps(null)

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `skips a lock already credited`() = runTest {
        fundingLocks(lock("04"))
        topUpsDao.insert(TopUp(hash("04"), "own", creditedAt = 1L))

        repository().checkTopUps(null)

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `skips a lock Core has not seen mined`() = runTest {
        fundingLocks(lock("05", minedAt = 0))

        repository().checkTopUps(null)

        verify { dapiClient.getTransactionKotlin("05".repeat(32)) }
        assertNotToppedUp()
        assertNull(topUpsDao.rows[hash("05")])
    }

    @Test
    fun `skips a lock Core does not know`() = runTest {
        fundingLocks(lock("10", minedAt = null))

        repository().checkTopUps(null)

        assertNotToppedUp()
    }

    @Test
    fun `skips a mined lock that is not chain locked yet`() = runTest {
        fundingLocks(lock("16", minedAt = null))
        onCore("16", 1000, chainLocked = false)

        repository().checkTopUps(null)

        assertNotToppedUp()
    }

    @Test
    fun `skips a lock when Core cannot be reached`() = runTest {
        fundingLocks(lock("13", minedAt = null))
        every { dapiClient.getTransactionKotlin("13".repeat(32)) } throws IllegalStateException("dapi down")

        repository().checkTopUps(null)

        assertNotToppedUp()
    }

    @Test
    fun `skips a lock created within the last hour`() = runTest {
        fundingLocks(lock("06", ageMs = TimeUnit.MINUTES.toMillis(10)))

        repository().checkTopUps(null)

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `puts off a lock the wallet has no update time for`() = runTest {
        fundingLocks(lock("0e", updateTime = Date(0)))

        assertFalse(repository().checkTopUps(null))

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `does nothing and asks for a retry until the wallet's identity is registered`() = runTest {
        fundingLocks(lock("07"))
        every { own.registrationStatus } returns IdentityStatus.NOT_REGISTERED

        assertFalse(repository().checkTopUps(null))

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `does nothing and asks for a retry without the wallet identity's Platform record`() = runTest {
        fundingLocks(lock("08"))
        every { own.identity } returns null

        assertFalse(repository().checkTopUps(null))

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        assertNotToppedUp()
    }

    @Test
    fun `records the wallet identity when crediting a lock first recorded for another identity`() = runTest {
        val orphan = lock("09")
        fundingLocks(orphan)
        topUpsDao.insert(TopUp(hash("09"), "adopted"))

        repository().checkTopUps(null)

        toppedUp(orphan)
        val row = topUpsDao.rows.getValue(hash("09"))
        assertEquals("own", row.toUserId)
        assertEquals(true, row.used())
    }

    @Test
    fun `a lock Platform reports as used is not recorded as credited`() = runTest {
        val spent = lock("0a")
        fundingLocks(spent)
        topUpsDao.insert(TopUp(hash("0a"), "adopted"))
        rejectAsUsed(spent)

        repository().checkTopUps(null)

        val row = topUpsDao.rows.getValue(hash("0a"))
        assertEquals("adopted", row.toUserId)
        assertEquals(false, row.used())
    }

    @Test
    fun `a lock Platform reports as used leaves no top-up record when there was none`() = runTest {
        val spent = lock("0f")
        fundingLocks(spent)
        rejectAsUsed(spent)

        repository().checkTopUps(null)

        assertNull(topUpsDao.rows[hash("0f")])
    }

    @Test
    fun `a failure on one lock does not stop the others`() = runTest {
        val broken = lock("0b")
        val orphan = lock("0c")
        fundingLocks(broken, orphan)
        every { platformService.getIdentity(Identifier.from(hash("0b"))) } throws IllegalStateException("dapi down")

        repository().checkTopUps(null)

        verify(exactly = 0) { identities.topUp(any(), any(), broken, any<Long>(), any()) }
        toppedUp(orphan)
    }

    @Test
    fun `a sweep cancelled while Core looks up the lock does not submit it`() = runTest {
        val orphan = lock("17", minedAt = null)
        fundingLocks(orphan)
        lateinit var sweep: Job
        every { dapiClient.getTransactionKotlin("17".repeat(32)) } answers {
            sweep.cancel()
            GetTransactionResponse(ByteArray(0), hash("ee"), MINED_AT, 6, false, true)
        }

        sweep = launch { repository().checkTopUps(null) }
        sweep.join()

        assertTrue(sweep.isCancelled)
        assertNotToppedUp()
        assertNull(topUpsDao.rows[hash("17")])
    }

    @Test
    fun `a credit Platform accepted is recorded even if the sweep was cancelled while submitting`() = runTest {
        val orphan = lock("18")
        fundingLocks(orphan)
        lateinit var sweep: Job
        every { identities.topUp(any(), any(), orphan, any<Long>(), any()) } answers {
            sweep.cancel()
            3_000_000_000L
        }

        var returned = false
        sweep = launch {
            repository().checkTopUps(null)
            returned = true
        }
        sweep.join()

        toppedUp(orphan)
        assertEquals(true, topUpsDao.rows.getValue(hash("18")).used())
        assertEquals(false, returned)
    }

    @Test
    fun `a wallet reset begun while Core looks up the lock stops the sweep before it submits`() = runTest {
        val orphan = lock("19", minedAt = null)
        fundingLocks(orphan)
        every { dapiClient.getTransactionKotlin("19".repeat(32)) } answers {
            fundingLock.raiseWipeBarrier()
            GetTransactionResponse(ByteArray(0), hash("ee"), MINED_AT, 6, false, true)
        }

        val result = runCatching { repository().checkTopUps(null) }

        assertTrue(result.exceptionOrNull() is WalletWipedCancellationException)
        assertNotToppedUp()
        assertNull(topUpsDao.rows[hash("19")])
        fundingLock.awaitWipeDrained()
    }

    @Test
    fun `a top-up submitted as a wallet reset begins is recorded and releases its hold`() = runTest {
        val orphan = lock("1b")
        fundingLocks(orphan)
        every { identities.topUp(any(), any(), orphan, any<Long>(), any()) } answers {
            fundingLock.raiseWipeBarrier()
            3_000_000_000L
        }

        val result = runCatching { repository().checkTopUps(null) }

        assertTrue(result.exceptionOrNull() is WalletWipedCancellationException)
        toppedUp(orphan)
        assertEquals(true, topUpsDao.rows.getValue(hash("1b")).used())
        fundingLock.awaitWipeDrained()
    }

    @Test
    fun `a sweep refused by a wallet reset does not return as finished to a cancelled caller`() = runTest {
        fundingLocks(lock("1c"))
        fundingLock.raiseWipeBarrier()
        var returned = false
        val sweep = launch {
            repository().checkTopUps(null)
            returned = true
        }
        coEvery { sdkTopUpRecoveryService.hasPendingTopUpLocks() } answers {
            sweep.cancel()
            false
        }

        sweep.join()

        assertEquals(false, returned)
    }

    @Test
    fun `a wallet reset begun while Core finds nothing still ends the sweep as cancelled`() = runTest {
        fundingLocks(lock("1d", minedAt = null))
        every { dapiClient.getTransactionKotlin("1d".repeat(32)) } answers {
            fundingLock.raiseWipeBarrier()
            null
        }

        val result = runCatching { repository().checkTopUps(null) }

        assertTrue(result.exceptionOrNull() is WalletWipedCancellationException)
        assertNotToppedUp()
    }

    @Test
    fun `a sweep started during a wallet reset looks nothing up and submits nothing`() = runTest {
        fundingLocks(lock("1a"))
        fundingLock.raiseWipeBarrier()

        repository().checkTopUps(null)

        verify(exactly = 0) { platformService.getIdentity(any<Identifier>()) }
        verify(exactly = 0) { dapiClient.getTransactionKotlin(any()) }
        assertNotToppedUp()
    }

    @Test
    fun `cancellation is not swallowed`() {
        fundingLocks(lock("0d"))
        every { platformService.getIdentity(any<Identifier>()) } throws CancellationException("stopped")

        assertThrows(CancellationException::class.java) {
            runBlocking { repository().checkTopUps(null) }
        }
    }

    @Test
    fun `reports nothing left to retry once every lock is credited or skipped for good`() = runTest {
        val orphan = lock("20")
        val registered = lock("21")
        every { platformService.getIdentity(Identifier.from(hash("21"))) } returns mockk()
        fundingLocks(orphan, registered)

        assertTrue(repository().checkTopUps(null))
        toppedUp(orphan)
    }

    @Test
    fun `asks for a retry while a lock is too new to credit`() = runTest {
        fundingLocks(lock("22", ageMs = TimeUnit.MINUTES.toMillis(5)))

        assertFalse(repository().checkTopUps(null))
        assertNotToppedUp()
    }

    @Test
    fun `asks for a retry while a lock is not chain locked yet`() = runTest {
        fundingLocks(lock("23", minedAt = null).also { onCore("23", MINED_AT, chainLocked = false) })

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `asks for a retry when crediting a lock fails`() = runTest {
        val orphan = lock("24")
        fundingLocks(orphan)
        every { identities.topUp(any(), any(), orphan, any<Long>(), any()) } throws IllegalStateException("timeout")

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `asks for a retry when the locks cannot be listed`() = runTest {
        every { authExtension.identityFundingTransactions } throws IllegalStateException("not loaded")

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `asks for a retry when the SDK top-up queue cannot be checked`() = runTest {
        fundingLocks()
        coEvery { sdkTopUpRecoveryService.hasPendingTopUpLocks() } throws IllegalStateException("sdk down")

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `asks for a retry when a wallet reset refuses the sweep`() = runTest {
        fundingLocks(lock("25"))
        fundingLock.raiseWipeBarrier()

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `asks for a retry while the wallet has no identity yet`() = runTest {
        fundingLocks(lock("27"))
        every { identityRepository.blockchainIdentity } returns null

        assertFalse(repository().checkTopUps(null))
    }

    @Test
    fun `puts off a lock the wallet has no record of`() = runTest {
        val orphan = lock("28")
        fundingLocks(orphan)
        every { wallet.getTransaction(hash("28")) } returns null

        assertFalse(repository().checkTopUps(null))
        assertNotToppedUp()
    }

    @Test
    fun `reads the locks of the wallet in use, not the one the repository first saw`() = runTest {
        val repository = repository()
        fundingLocks()
        assertTrue(repository.checkTopUps(null))

        // Reset Wallet replaces the wallet in the same process; the singleton repository stays.
        val newWallet = mockk<Wallet>(relaxed = true)
        val newExtension = mockk<AuthenticationGroupExtension>(relaxed = true)
        every { newWallet.context } returns context
        every { newWallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) } returns newExtension
        every { walletData.wallet } returns newWallet
        val orphan = lock("26")
        val newCopy = mockk<Transaction>(relaxed = true)
        every { newCopy.updateTime } returns Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
        every { newWallet.getTransaction(hash("26")) } returns newCopy
        every { newExtension.identityFundingTransactions } returns listOf(orphan)

        repository.checkTopUps(null)

        toppedUp(orphan)
        verify(exactly = 1) { authExtension.identityFundingTransactions }
    }

    private companion object {
        const val MINED_AT = 1598126
    }
}
