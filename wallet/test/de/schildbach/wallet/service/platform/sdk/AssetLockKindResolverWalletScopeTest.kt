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

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.script.ScriptBuilder
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.dao.AssetLockDao
import org.dashfoundation.dashsdk.persistence.dao.TransactionDao
import org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The restore fallback's credit-account probe must read only the ACTIVE SDK
 * wallet's accounts: `core_addresses` has no walletId, and the SDK store can
 * hold an orphan wallet from an earlier restore. When the active wallet
 * cannot be named, the probe fails closed and the verdict is not cached.
 */
class AssetLockKindResolverWalletScopeTest {

    private val params = Constants.NETWORK_PARAMETERS.also { Context.propagate(Context(it)) }
    private val walletIdHex = "cd".repeat(32)

    private val lockBytes = AssetLockTransaction(params, ECKey(), Coin.COIN).apply {
        addInput(Sha256Hash.ZERO_HASH, 0, ScriptBuilder().build())
    }.bitcoinSerialize()
    private val hex = Sha256Hash.twiceOf(lockBytes).toString()

    private val queries = ArrayList<SupportSQLiteQuery>()
    private var creditAccountType = 2
    private val readable = mockk<SupportSQLiteDatabase> {
        every { query(any<SupportSQLiteQuery>()) } answers {
            val q = firstArg<SupportSQLiteQuery>()
            queries += q
            if (q.sql.startsWith("SELECT transactionData")) {
                cursorOf(listOf(lockBytes)) { c, row -> every { c.getBlob(0) } returns row }
            } else {
                // The identity-registration account (AccountTypeTagFFI 2) by default.
                cursorOf(listOf(creditAccountType)) { c, row -> every { c.getInt(0) } returns row }
            }
        }
    }
    private val transactionDao = mockk<TransactionDao> {
        coEvery { transactionKindForDisplayTxid(any()) } returns TX_TYPE_KIND_ASSET_LOCK
    }
    private val db = mockk<DashDatabase> {
        every { transactionDao() } returns transactionDao
        every { assetLockDao() } returns mockk<AssetLockDao> {
            coEvery { fundingTypeForTxid(any()) } returns null
        }
        every { openHelper } returns mockk<SupportSQLiteOpenHelper> {
            every { readableDatabase } returns readable
        }
    }
    private val sdkService = mockk<DashSdkService> {
        every { databaseOrNull() } returns db
    }

    private fun resolver() = AssetLockKindResolver(
        mockk<BlockchainIdentityConfig> {
            coEvery { get(BlockchainIdentityConfig.ASSET_LOCK_TXID) } returns null
        },
        mockk<TopUpsDao> { coEvery { getByTxId(any()) } returns null },
        mockk<InvitationsDao> { coEvery { loadByUsername(any()) } returns null },
        sdkService
    )

    @Test
    fun creditAccountLookup_isScopedToTheActiveWallet() = runTest {
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)

        assertEquals(AssetLockKind.UPGRADE, resolver().kindFor(hex))

        val accountQuery = queries.single { it.sql.contains("core_addresses") }
        assertTrue(accountQuery.sql, accountQuery.sql.contains("a.walletId = ?"))
        val binds = HashMap<Int, Any?>()
        val program = mockk<SupportSQLiteProgram>(relaxed = true) {
            every { bindBlob(any(), any()) } answers { binds[firstArg()] = secondArg<ByteArray>() }
            every { bindString(any(), any()) } answers { binds[firstArg()] = secondArg<String>() }
        }
        accountQuery.bindTo(program)
        assertArrayEquals(walletIdFromHex(walletIdHex), binds[1] as ByteArray)
    }

    @Test
    fun aFailedFundingTypeRead_letsTheCreditFallbackClassify_butATopUpCreditIsUndecided() = runTest {
        // #1710 re-review: the credit-account fallback still runs when the funding type cannot be
        // read, but a top-up credit cannot say whom it pays (an unbound top-up of someone else's
        // identity credits the wallet's own top-up account too): undecided, never "Topup Fee".
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)
        every { db.assetLockDao() } returns mockk<AssetLockDao> {
            coEvery { fundingTypeForTxid(any()) } throws java.io.IOException("sdk db")
        }
        val resolver = resolver()
        assertEquals(AssetLockKind.UPGRADE, resolver.kindForOrThrow(hex))

        for (topUpAccount in listOf(3, 4)) {
            creditAccountType = topUpAccount
            try {
                resolver.kindForOrThrow(hex)
                org.junit.Assert.fail("a top-up credit with an unknown funding type must stay undecided")
            } catch (e: AssetLockKindUnavailableException) {
                assertEquals(AssetLockKind.TOPUP_UNDECIDED, e.fallbackKind)
            }
        }
        // Nothing classifies it: undecided, and never cached as "not an asset lock".
        creditAccountType = 99
        try {
            resolver.kindForOrThrow(hex)
            org.junit.Assert.fail("unclassified with an unknown funding type must stay undecided")
        } catch (e: AssetLockKindUnavailableException) {
            assertEquals(null, e.fallbackKind)
        }
        every { db.assetLockDao() } returns mockk<AssetLockDao> { coEvery { fundingTypeForTxid(any()) } returns null }
        creditAccountType = 2
        assertEquals(AssetLockKind.UPGRADE, resolver.kindForOrThrow(hex))
    }

    @Test
    fun platformAddressFundingType_resolvesToPlatformWithoutTheAccountProbe() = runTest {
        // `AssetLockFundingType::AssetLockAddressTopUp` — the Core → Platform-address send.
        every { db.assetLockDao() } returns mockk<AssetLockDao> {
            coEvery { fundingTypeForTxid(hex) } returns ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP
        }
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)

        assertEquals(AssetLockKind.PLATFORM, resolver().kindFor(hex))
        // The durable funding type answered: no credit-account fallback ran.
        verify(exactly = 0) { readable.query(any<SupportSQLiteQuery>()) }
    }

    @Test
    fun seededPlatformKind_winsBeforeTheSdkRowLands() = runTest {
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)
        val resolver = resolver()
        resolver.seed(hex.uppercase(), AssetLockKind.PLATFORM)

        assertEquals(AssetLockKind.PLATFORM, resolver.kindFor(hex))
        coVerify(exactly = 0) { transactionDao.transactionKindForDisplayTxid(any()) }
    }

    @Test
    fun seededExternalShieldKind_winsBeforeTheSdkRowLands() = runTest {
        // Core → third-party Shielded send: only the authoring path knows the recipient
        // was external, so the in-memory seed is what makes the row read as a send.
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)
        val resolver = resolver()
        resolver.seed(hex, AssetLockKind.SHIELD_EXTERNAL)

        assertEquals(AssetLockKind.SHIELD_EXTERNAL, resolver.kindFor(hex))
        coVerify(exactly = 0) { transactionDao.transactionKindForDisplayTxid(any()) }
    }

    @Test
    fun shieldFundingType_withoutARecordedRecipient_isUndecided() = runTest {
        // A lock the SDK recorded no recipient for (tracked before recipients were
        // recorded): its owner cannot be told, so "Shielded transfer", never Internal.
        every { db.assetLockDao() } returns mockk<AssetLockDao> {
            coEvery { fundingTypeForTxid(hex) } returns 5
            every { observeByWalletAndFundingType(any(), 5) } returns flowOf(
                listOf(
                    mockk<AssetLockEntity> {
                        every { outPointHex } returns "$hex:0"
                        every { statusRaw } returns 4
                        every { amountDuffs } returns 100_000L
                        every { shieldedRecipientRaw43 } returns null
                    }
                )
            )
        }
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex)

        assertEquals(AssetLockKind.SHIELD_UNDECIDED, resolver().kindFor(hex))
    }

    @Test
    fun noLoadedWallet_failsClosedAndIsNotNegativeCached() = runTest {
        every { sdkService.loadedWalletIds() } returns emptySet()
        assertUnknownWalletVerdictIsPartial()
    }

    @Test
    fun ambiguousWallets_failClosedAndAreNotNegativeCached() = runTest {
        every { sdkService.loadedWalletIds() } returns setOf(walletIdHex, "ef".repeat(32))
        assertUnknownWalletVerdictIsPartial()
    }

    private suspend fun assertUnknownWalletVerdictIsPartial() {
        val resolver = resolver()
        assertNull(resolver.kindFor(hex))
        assertNull(resolver.kindFor(hex))
        // Re-probed on the second pass: the skipped probe was not pinned.
        coVerify(exactly = 2) { transactionDao.transactionKindForDisplayTxid(hex) }
        // And no unscoped account read ran.
        verify(exactly = 0) { readable.query(any<SupportSQLiteQuery>()) }
    }

    private fun <T> cursorOf(rows: List<T>, stubRow: (Cursor, T) -> Unit): Cursor {
        var index = -1
        val cursor = mockk<Cursor>(relaxed = true)
        every { cursor.moveToFirst() } answers { index = 0; rows.isNotEmpty() }
        every { cursor.moveToNext() } answers { index++; index < rows.size }
        every { cursor.isNull(0) } returns false
        rows.firstOrNull()?.let { stubRow(cursor, it) }
        return cursor
    }
}
