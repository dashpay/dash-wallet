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
import de.schildbach.wallet_test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Who a Core → Shielded asset lock (funding type 5) pays: the wallet's own pool
 * ("Internal Transfer"), someone else (a send: "Sending"/"Sent") or an owner the app
 * cannot tell ("Shielded transfer"). Decided when the row is built, from the recipient the
 * SDK recorded with the lock row against the wallet's CURRENT default Orchard address — no
 * app-side record, so nothing of a wiped wallet can make a later send read as own
 * (pre-review finding 3).
 */
class AssetLockKindShieldOwnerTest {

    private val hex = "ab".repeat(32)
    private val walletIdHex = "cd".repeat(32)
    private val foreign = ByteArray(43) { (it + 1).toByte() }
    private val own = ByteArray(43) { 7 }

    // ── The pure classification ────────────────────────────────────────

    @Test
    fun theDefaultAddress_isTheOwnShield() {
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(own.copyOf(), own))
    }

    @Test
    fun anotherRecipient_isASend() {
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(foreign, own))
    }

    @Test
    fun theIdentityShieldedAddress_isAnOwnMoveIntoIdentityShielded() {
        val identity = ByteArray(43) { 9 }
        assertEquals(AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED, classifyShieldLock(identity.copyOf(), own, identity))
        // Account 0's address wins; another address is still a send; unknown is as before.
        assertEquals(AssetLockKind.SHIELD, classifyShieldLock(own.copyOf(), own, identity))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(foreign, own, identity))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(identity, own, null))
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, classifyShieldLock(identity, own, ByteArray(42) { 9 }))
    }

    @Test
    fun malformedRecipient_isUndecided() {
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, classifyShieldLock(ByteArray(42), own))
    }

    @Test
    fun shieldLockConsumed_isFourOrSix() {
        assertEquals(listOf(4, 6), (0..7).filter { isShieldLockConsumed(it) })
        assertEquals(false, isShieldLockConsumed(null))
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

    /** The wallet's default Orchard address, as the SDK answers it now (per wallet id hex). */
    private var defaultAddress: suspend (String) -> ByteArray? = { id -> if (id == walletIdHex) own else null }

    private fun resolver(
        identityShielded: suspend () -> IdentityShieldedAddressRead = { IdentityShieldedAddressRead.NoIdentity }
    ) = AssetLockKindResolver(
        mockk<BlockchainIdentityConfig> {
            coEvery { get(BlockchainIdentityConfig.ASSET_LOCK_TXID) } returns null
        },
        mockk<TopUpsDao> { coEvery { getByTxId(any()) } returns null },
        mockk<InvitationsDao> { coEvery { loadByUsername(any()) } returns null },
        sdkService,
        defaultShieldedAddress = { walletId -> defaultAddress(wireHexOf(walletId)) },
        identityShieldedAddress = { identityShielded() },
        shieldedDisplayHrp = { "tdash" }
    )

    @Test
    fun aLockPayingTheIdentitysShieldedAccount_isAnOwnMove_unknownKeepsTheSend() = runTest {
        val identity = ByteArray(43) { 9 }
        lockRows = { listOf(lockRow(identity, 4)) }
        assertEquals(
            AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED,
            resolver { IdentityShieldedAddressRead.Address(identity) }.kindForOrThrow(hex)
        )
        // Decided: no identity at all, or the identity's address read and different, is a send.
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver { IdentityShieldedAddressRead.NoIdentity }.kindForOrThrow(hex))
        assertEquals(
            AssetLockKind.SHIELD_EXTERNAL,
            resolver { IdentityShieldedAddressRead.Address(ByteArray(43) { 1 }) }.kindForOrThrow(hex)
        )
        // Undecided (the account not proved after a restart, or a failed read): the row keeps
        // what it shows, never turned into a send.
        for (read in listOf<suspend () -> IdentityShieldedAddressRead>(
            { IdentityShieldedAddressRead.Unknown },
            { throw IOException("busy") }
        )) {
            try {
                resolver(read).kindForOrThrow(hex)
                fail("expected the kind to be undecided")
            } catch (e: AssetLockKindUnavailableException) {
                assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
            }
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, resolver(read).kindFor(hex))
        }
        // Account 0's own address never needs the identity read.
        lockRows = { listOf(lockRow(own.copyOf(), 4)) }
        assertEquals(AssetLockKind.SHIELD, resolver { throw IOException("busy") }.kindForOrThrow(hex))
        // The row of such a lock: an own "Internal Transfer", named into Identity Shielded.
        assertEquals(R.string.transaction_row_internal_transfer, assetLockRowTitleRes(AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED))
        assertEquals(R.string.username_pay_source_identity_shielded, AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED.routeLabelRes)
        assertEquals(true, AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED.isPoolTransfer)
        assertEquals(false, AssetLockKind.SHIELD_TO_IDENTITY_SHIELDED.isShieldSend)
    }

    @Test
    fun externalPending_andConsumed_resolveToTheSend() = runTest {
        lockRows = { listOf(lockRow(foreign, 2)) }
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver().kindForOrThrow(hex))
        lockRows = { listOf(lockRow(foreign, 4)) }
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver().kindForOrThrow(hex))
    }

    @Test
    fun ownRecipient_resolvesToTheOwnShield() = runTest {
        lockRows = { listOf(lockRow(own, 4)) }
        assertEquals(AssetLockKind.SHIELD, resolver().kindForOrThrow(hex))
    }

    @Test
    fun noRecordedRecipient_isUndecided_neverTheOwnShield() = runTest {
        lockRows = { listOf(lockRow(null, 4)) }
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, resolver().kindForOrThrow(hex))
    }

    @Test
    fun afterAWipe_theOldWalletsAddress_isNotOwn() = runTest {
        // The old wallet's default address was `own`; the restored/new wallet's is another.
        // A send from the new wallet to the old address is a send, not an Internal Transfer.
        val newDefault = ByteArray(43) { 3 }
        defaultAddress = { newDefault }
        lockRows = { listOf(lockRow(own, 2)) }
        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver().kindForOrThrow(hex))
    }

    @Test
    fun defaultAddressReadFailure_isUndecided_neverGuessed() = runTest {
        lockRows = { listOf(lockRow(foreign, 4)) }
        defaultAddress = { throw IOException("sdk") }
        val resolver = resolver()
        try {
            resolver.kindForOrThrow(hex)
            fail("an unreadable default address must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
        assertEquals(AssetLockKind.SHIELD_UNDECIDED, resolver.kindFor(hex))
    }

    @Test
    fun noDefaultAddress_isUndecidedThisPass() = runTest {
        lockRows = { listOf(lockRow(own, 4)) }
        defaultAddress = { null }
        try {
            resolver().kindForOrThrow(hex)
            fail("an owner the app cannot tell now must not be decided")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun sdkLockReadFailure_isUndecided_neverTheOwnShield() = runTest {
        lockRows = { throw IOException("sdk db") }
        try {
            resolver().kindForOrThrow(hex)
            fail("an unreadable lock must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun unknownActiveWallet_isUndecided() = runTest {
        every { sdkService.loadedWalletIds() } returns emptySet()
        try {
            resolver().kindForOrThrow(hex)
            fail("a lock of an unnamed wallet must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.SHIELD_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun aGenericReadFailure_throwsUnavailable_andKindForKeepsTheOldNull() = runTest {
        coEvery { assetLockDao.fundingTypeForTxid(any()) } throws IOException("sdk db")
        val resolver = resolver()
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
        val detail = resolver().shieldLockDetailFor(hex)

        assertEquals(encodeOrchardAddress(foreign, "tdash"), detail?.recipientAddress)
        assertEquals(100_000L, detail?.amountDuffs)
        assertEquals(4, detail?.maxStatusRaw)
    }

    @Test
    fun shieldLockDetail_noLockRow_isNull() = runTest {
        lockRows = { emptyList() }
        assertNull(resolver().shieldLockDetailFor(hex))
    }
}
