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
import de.schildbach.wallet.database.entity.TopUp
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Base58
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
 * D-71S4-02: who an unbound identity top-up lock (funding type 2) pays, from the identity the
 * SDK recorded on the lock (`asset_locks.identityRecipientId`, platform#5931) —
 * dashwallet-ios #1519's three-way rule: one of the wallet's identities (the own top-up, read as
 * before), someone else's (a send) or undecided (the wallet's identities cannot be read now:
 * "Identity transfer"). A lock with no recorded recipient keeps the own reading.
 */
class AssetLockKindIdentityTopUpTest {

    private val hex = "ab".repeat(32)
    private val walletIdHex = "cd".repeat(32)
    private val ownId = ByteArray(32) { 7 }
    private val secondOwnId = ByteArray(32) { 8 }
    private val otherId = ByteArray(32) { 9 }

    // ── The pure classification ────────────────────────────────────────

    @Test
    fun classify_ownExternalUndecided() {
        assertNull(classifyIdentityTopUpLock(ownId.copyOf(), listOf(secondOwnId, ownId)))
        assertEquals(AssetLockKind.TOPUP_EXTERNAL, classifyIdentityTopUpLock(otherId, listOf(ownId)))
        assertEquals(AssetLockKind.TOPUP_EXTERNAL, classifyIdentityTopUpLock(otherId, emptyList()))
        assertEquals(AssetLockKind.TOPUP_UNDECIDED, classifyIdentityTopUpLock(otherId, null))
    }

    // ── The resolver ───────────────────────────────────────────────────

    private fun lockRow(recipient: ByteArray?) = mockk<AssetLockEntity> {
        every { outPointHex } returns "$hex:0"
        every { identityRecipientId } returns recipient
    }

    private var lockRows: () -> List<AssetLockEntity> = { emptyList() }
    private var fundingType: Int? = 2
    private var topUpRecorded = false
    private var appIdentity: String? = null
    private var managed: suspend (String) -> List<ByteArray>? = { id -> if (id == walletIdHex) listOf(ownId) else null }

    private val transactionDao = mockk<TransactionDao> {
        coEvery { transactionKindForDisplayTxid(any()) } returns TX_TYPE_KIND_ASSET_LOCK
    }
    private val assetLockDao = mockk<AssetLockDao> {
        coEvery { fundingTypeForTxid(any()) } answers { fundingType }
        every { observeByWalletAndFundingType(any(), 2) } answers { flow { emit(lockRows()) } }
    }
    private val db = mockk<DashDatabase> {
        every { transactionDao() } returns transactionDao
        every { assetLockDao() } returns assetLockDao
    }
    private val sdkService = mockk<DashSdkService> {
        every { databaseOrNull() } returns db
        every { loadedWalletIds() } returns setOf(walletIdHex)
    }

    private fun resolver() = AssetLockKindResolver(
        mockk<BlockchainIdentityConfig> {
            coEvery { get(BlockchainIdentityConfig.ASSET_LOCK_TXID) } returns null
            coEvery { get(BlockchainIdentityConfig.IDENTITY_ID) } answers { appIdentity }
        },
        mockk<TopUpsDao> { coEvery { getByTxId(any()) } answers { if (topUpRecorded) mockk<TopUp>() else null } },
        mockk<InvitationsDao> { coEvery { loadByUsername(any()) } returns null },
        sdkService,
        defaultShieldedAddress = { null },
        shieldedDisplayHrp = { "tdash" },
        managedIdentityIds = { id -> managed(id) }
    )

    @Test
    fun someoneElsesIdentity_isASend_evenWhenAnOlderBuildRecordedItAsTheOwnTopUp() = runTest {
        lockRows = { listOf(lockRow(otherId)) }
        assertEquals(AssetLockKind.TOPUP_EXTERNAL, resolver().kindForOrThrow(hex))
        // QA run 71's device: the external lock sits in topup_table as the own top-up (D-71S4-01).
        topUpRecorded = true
        assertEquals(AssetLockKind.TOPUP_EXTERNAL, resolver().kindForOrThrow(hex))
        assertEquals(Base58.encode(otherId), resolver().identityTopUpRecipientFor(hex))
    }

    @Test
    fun aFailedFundingTypeRead_stillLetsTheAppRecordsClassify_andIsUndecidedOnlyWithoutThem() = runTest {
        // #1710 review: the funding-type read now runs first; its failure is unknown, not an
        // exit, so a row the app recorded keeps its kind.
        coEvery { assetLockDao.fundingTypeForTxid(any()) } throws java.io.IOException("sdk db")
        topUpRecorded = true
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
        topUpRecorded = false
        try {
            resolver().kindForOrThrow(hex)
            fail("nothing classified it and the funding type is unknown: undecided")
        } catch (e: AssetLockKindUnavailableException) {
            assertNull(e.fallbackKind)
        }
    }

    @Test
    fun oneOfTheWalletsIdentities_keepsTheTopUpReading() = runTest {
        lockRows = { listOf(lockRow(ownId.copyOf())) }
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
        // The app's registered identity is own even before the SDK's managed list is up.
        managed = { null }
        appIdentity = Base58.encode(ownId)
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
    }

    @Test
    fun unrecordedRecipient_keepsTheTopUpReading() = runTest {
        lockRows = { listOf(lockRow(null)) }
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
        assertNull(resolver().identityTopUpRecipientFor(hex))
        // A malformed recorded id is no recipient either.
        lockRows = { listOf(lockRow(ByteArray(20))) }
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
    }

    @Test
    fun unreadableIdentities_areUndecided() = runTest {
        lockRows = { listOf(lockRow(otherId)) }
        managed = { null }
        assertEquals(AssetLockKind.TOPUP_UNDECIDED, resolver().kindForOrThrow(hex))
        managed = { throw IOException("sdk") }
        assertEquals(AssetLockKind.TOPUP_UNDECIDED, resolver().kindForOrThrow(hex))
    }

    @Test
    fun unreadableLockRows_orUnnamedWallet_areUndecided_neverGuessed() = runTest {
        lockRows = { throw IOException("sdk db") }
        try {
            resolver().kindForOrThrow(hex)
            fail("an unreadable lock must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.TOPUP_UNDECIDED, e.fallbackKind)
        }
        lockRows = { listOf(lockRow(otherId)) }
        every { sdkService.loadedWalletIds() } returns emptySet()
        try {
            resolver().kindForOrThrow(hex)
            fail("a lock of an unnamed wallet must not decide the kind")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(AssetLockKind.TOPUP_UNDECIDED, e.fallbackKind)
        }
    }

    @Test
    fun theBoundOwnTopUp_isNeverReadForARecipient() = runTest {
        // Funding type 1 (the own identity's bound top-up) keeps its reading whatever it records.
        fundingType = 1
        lockRows = { throw AssertionError("a bound top-up is not read for a recipient") }
        assertEquals(AssetLockKind.TOPUP, resolver().kindForOrThrow(hex))
    }
}
