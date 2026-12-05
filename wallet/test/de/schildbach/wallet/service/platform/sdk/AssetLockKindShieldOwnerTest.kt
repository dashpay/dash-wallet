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

import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.dao.AssetLockDao
import org.dashfoundation.dashsdk.persistence.dao.TransactionDao
import org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Who a Core → Shielded asset lock (funding type 5) pays: the wallet's own pool
 * ("Internal Transfer"), someone else (a send: "Sending"/"Sent") or an owner the app
 * cannot tell ("Shielded transfer"). Field case: an External Send Core → someone else's
 * Shielded address showed "Internal Transfer · Transparent → Shielded" until an in-memory
 * seed landed, and again after every restart.
 */
class AssetLockKindShieldOwnerTest {

    private val hex = "ab".repeat(32)
    private val walletIdHex = "cd".repeat(32)
    private val foreign = ByteArray(43) { (it + 1).toByte() }
    private val own = ByteArray(43) { 7 }
    private val anotherOwnDiversifier = ByteArray(43) { 9 }

    private fun record(
        externalRecipients: Set<ByteArray> = emptySet(),
        externalLockTxids: Set<String> = emptySet(),
        ownAddresses: Set<ByteArray> = setOf(own),
        inFlight: Boolean = false
    ) = ShieldRecipientRecord(
        externalRecipients.mapTo(HashSet(), ::wireHexOf),
        externalLockTxids,
        ownAddresses.mapTo(HashSet(), ::wireHexOf),
        inFlight
    )

    // ── The pure classification ────────────────────────────────────────

    @Test
    fun ownRecipient_isTheOwnShield() {
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(hex, own, 2, record()))
    }

    @Test
    fun ownRecipient_winsEvenWhenAnExternalSendPaidIt() {
        // dashwallet-ios: is_own_shielded_address first — an External Send to the wallet's
        // own address is an own transfer.
        val r = record(externalRecipients = setOf(own), externalLockTxids = setOf(hex))
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(hex, own, 4, r))
    }

    @Test
    fun externalRecipient_isASend_pendingOrConsumed() {
        val r = record(externalRecipients = setOf(foreign))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(hex, foreign, 2, r))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(hex, foreign, 4, r))
    }

    @Test
    fun externalLockTxid_isASend_evenBeforeTheSdkRecordsTheRecipient() {
        val r = record(externalLockTxids = setOf(hex))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(hex.uppercase(), null, 1, r))
    }

    @Test
    fun unknownRecipient_isUndecided_neverGuessedExternal() {
        // Could be an own address with another diversifier: never "Sent", never Internal.
        assertEquals(
            AssetLockKind.SHIELD_UNDECIDED,
            classifyShieldLock(hex, anotherOwnDiversifier, 4, record())
        )
    }

    @Test
    fun unknownRecipient_withNoOwnAddressKnownYet_cannotBeDecided() {
        assertNull(classifyShieldLock(hex, foreign, 4, record(ownAddresses = emptySet())))
    }

    @Test
    fun noRecordedRecipient_whileAnExternalSendIsInFlight_isUndecided() {
        val r = record(inFlight = true)
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, classifyShieldLock(hex, null, 1, r))
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, classifyShieldLock(hex, null, null, r))
        // A consumed lock is not that send's fresh lock.
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(hex, null, 4, r))
    }

    @Test
    fun noRecordedRecipient_nothingInFlight_isTheOwnShield() {
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(hex, null, 4, record()))
    }

    @Test
    fun malformedRecipient_isUndecided() {
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, classifyShieldLock(hex, ByteArray(42), 4, record()))
    }

    @Test
    fun shieldLockConsumed_isFourOrSix() {
        assertEquals(listOf(4, 6), (0..7).filter { isShieldLockConsumed(it) })
        assertEquals(false, isShieldLockConsumed(null))
    }

    @Test
    fun malformedStoredRecord_isAFailedRead() {
        try {
            ShieldRecipientRecord.decode(setOf("zz"), null, null, null)
            fail("a malformed record must not decode")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    // ── The resolver ───────────────────────────────────────────────────

    private fun lockRow(recipient: ByteArray?, status: Int, amount: Long = 100_000L) = mockk<AssetLockEntity> {
        every { outPointHex } returns "$hex:0"
        every { statusRaw } returns status
        every { amountDuffs } returns amount
        every { shieldedRecipientRaw43 } returns recipient
    }

    private var lockRows: () -> List<AssetLockEntity> = { emptyList() }
    private var fundingType: Int? = 5
    private val transactionDao = mockk<TransactionDao> {
        coEvery { transactionKindForDisplayTxid(any()) } returns TX_TYPE_KIND_ASSET_LOCK
    }
    private val assetLockDao = mockk<AssetLockDao> {
        coEvery { fundingTypeForTxid(any()) } answers { fundingType }
        every { observeByWalletAndFundingType(any(), 5) } answers { flow { emit(lockRows()) } }
    }
    private val db = mockk<DashDatabase> {
        every { transactionDao() } returns transactionDao
        every { assetLockDao() } returns assetLockDao
    }
    private val sdkService = mockk<DashSdkService> {
        every { databaseOrNull() } returns db
        every { loadedWalletIds() } returns setOf(walletIdHex)
    }

    private fun resolver(store: ShieldRecipientStore) = AssetLockKindResolver(
        mockk<BlockchainIdentityConfig> {
            coEvery { get(BlockchainIdentityConfig.ASSET_LOCK_TXID) } returns null
        },
        mockk<TopUpsDao> { coEvery { getByTxId(any()) } returns null },
        mockk<InvitationsDao> { coEvery { loadByUsername(any()) } returns null },
        sdkService,
        store,
        shieldedDisplayHrp = { "tdash" }
    )

    @Test
    fun externalPending_andConsumed_resolveToTheSend() = runTest {
        val store = InMemoryShieldRecipientStore(record(externalRecipients = setOf(foreign)))
        lockRows = { listOf(lockRow(foreign, 2)) }
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver(store).kindForOrThrow(hex))
        lockRows = { listOf(lockRow(foreign, 4)) }
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver(store).kindForOrThrow(hex))
    }

    @Test
    fun ownRecipient_resolvesToTheOwnShield() = runTest {
        lockRows = { listOf(lockRow(own, 4)) }
        assertEquals(AssetLockKind.SHIELD, resolver(InMemoryShieldRecipientStore(record())).kindForOrThrow(hex))
    }

    @Test
    fun undecidedRecipient_resolvesToShieldedTransfer() = runTest {
        lockRows = { listOf(lockRow(foreign, 4)) }
        assertEquals(
            AssetLockKind.SHIELD_UNDECIDED,
            resolver(InMemoryShieldRecipientStore(record())).kindForOrThrow(hex)
        )
    }

    @Test
    fun aRestart_withNoInMemorySeed_stillReadsTheSend() = runTest {
        // The authoring process recorded the send; a NEW resolver (a restart: no seed) over
        // the same durable record still classifies the lock as the send.
        val store = InMemoryShieldRecipientStore()
        store.beginExternalSend(foreign)
        store.endExternalSend(hex)
        lockRows = { listOf(lockRow(foreign, 4)) }

        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver(store).kindFor(hex))
    }

    @Test
    fun recordReadFailure_isUndecided_neverTheOwnShield() = runTest {
        lockRows = { listOf(lockRow(foreign, 4)) }
        val store = InMemoryShieldRecipientStore(record(externalRecipients = setOf(foreign)), IOException("datastore"))
        val resolver = resolver(store)

        try {
            resolver.kindForOrThrow(hex)
            fail("an unreadable record must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, resolver.kindFor(hex))
    }

    @Test
    fun sdkLockReadFailure_isUndecided_neverTheOwnShield() = runTest {
        lockRows = { throw IOException("sdk db") }
        val resolver = resolver(InMemoryShieldRecipientStore(record(externalRecipients = setOf(foreign))))

        try {
            resolver.kindForOrThrow(hex)
            fail("an unreadable lock must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun unknownActiveWallet_isUndecided() = runTest {
        every { sdkService.loadedWalletIds() } returns emptySet()
        try {
            resolver(InMemoryShieldRecipientStore(record())).kindForOrThrow(hex)
            fail("a lock of an unnamed wallet must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun noOwnAddressKnownYet_isUndecidedThisPass() = runTest {
        lockRows = { listOf(lockRow(own, 4)) }
        try {
            resolver(InMemoryShieldRecipientStore(record(ownAddresses = emptySet()))).kindForOrThrow(hex)
            fail("an owner the app cannot tell yet must not be decided")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun anExternalSendInFlight_beforeTheLockRow_isNeverAnInternalMove() = runTest {
        // The SDK has the lock transaction but not its asset_locks row yet.
        fundingType = null
        assertEquals(
            AssetLockKind.SHIELD_UNDECIDED,
            resolver(InMemoryShieldRecipientStore(record(inFlight = true))).kindForOrThrow(hex)
        )
    }

    @Test
    fun aGenericReadFailure_throwsUnavailable_andKindForKeepsTheOldNull() = runTest {
        coEvery { assetLockDao.fundingTypeForTxid(any()) } throws IOException("sdk db")
        val resolver = resolver(InMemoryShieldRecipientStore(record()))
        try {
            resolver.kindForOrThrow(hex)
            fail("a failed read must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertNull(e.fallbackKind)
        }
        assertNull(resolver.kindFor(hex))
    }

    @Test
    fun shieldLockDetail_encodesTheRecipient_andSumsTheLock() = runTest {
        lockRows = { listOf(lockRow(foreign, 2, 60_000L), lockRow(null, 4, 40_000L)) }
        val detail = resolver(InMemoryShieldRecipientStore()).shieldLockDetailFor(hex)

        assertEquals(encodeOrchardAddress(foreign, "tdash"), detail?.recipientAddress)
        assertEquals(100_000L, detail?.amountDuffs)
        assertEquals(4, detail?.maxStatusRaw)
    }

    @Test
    fun shieldLockDetail_noLockRow_isNull() = runTest {
        lockRows = { emptyList() }
        assertNull(resolver(InMemoryShieldRecipientStore()).shieldLockDetailFor(hex))
    }

}
