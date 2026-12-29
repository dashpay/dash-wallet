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

import android.app.Application
import androidx.room.Room
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.entities.AccountEntity
import org.dashfoundation.dashsdk.persistence.entities.CoreAddressEntity
import org.dashfoundation.dashsdk.persistence.entities.WalletEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The store reads behind an own withdrawal's [CounterpartyOwnership] (thepastaclaw on
 * #1690), against an in-memory instance of the AAR's own Room schema:
 * [sdkIsOwnCoreAddress] refuses a contact's watch-only DashPay external account, and
 * [sdkCoreReceiptsTo] counts only AssetUnlock payouts — an ordinary payment to the
 * address never settles a queued withdrawal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ShieldedOwnershipStoreQueryTest {

    private lateinit var db: DashDatabase

    private val walletId = requireNotNull(walletIdFromHex("11".repeat(32)))
    private val otherWalletId = requireNotNull(walletIdFromHex("22".repeat(32)))

    @Before
    fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            DashDatabase::class.java
        ).allowMainThreadQueries().build()
        db.walletDao().upsert(WalletEntity(walletId = walletId, walletGroupId = walletId))
        db.walletDao().upsert(WalletEntity(walletId = otherWalletId, walletGroupId = otherWalletId))
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun exec(sql: String, vararg args: Any?) {
        db.openHelper.writableDatabase.execSQL(sql, args)
    }

    private suspend fun account(wallet: ByteArray, accountType: Int, name: String): Long =
        db.accountDao().insert(
            AccountEntity(walletId = wallet, accountType = accountType, accountIndex = 0, accountTypeName = name)
        )

    private suspend fun address(accountId: Long, address: String) =
        db.coreAddressDao().upsert(
            CoreAddressEntity(
                address = address,
                poolTypeTag = 0,
                addressIndex = 0,
                derivationPath = "m/0",
                isUsed = true,
                accountId = accountId
            )
        )

    @Test
    fun ownCoreAddress_isTheWalletsOwnAccount_neverAContactsExternalAccount() = runBlocking {
        address(account(walletId, accountType = 0, name = "standard"), "own")
        address(
            account(walletId, SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL, "dashpayExternalAccount"),
            "contact"
        )
        address(account(otherWalletId, accountType = 0, name = "standard"), "foreign")

        assertTrue(sdkIsOwnCoreAddress(db, walletId, "own"))
        assertFalse("a contact's DIP-15 address pays someone else", sdkIsOwnCoreAddress(db, walletId, "contact"))
        assertFalse(sdkIsOwnCoreAddress(db, walletId, "foreign"))
        assertFalse(sdkIsOwnCoreAddress(db, walletId, "unknown"))
    }

    private var txSeed = 1

    /** A transaction of [typeKind] paying [amount] duffs to [address]; returns nothing. */
    private fun receipt(address: String, amount: Long, typeKind: Int, direction: Int = 0, firstSeenSec: Long = 1_700_000_000L) {
        val seed = txSeed++
        val txid = ByteArray(32).also {
            it[0] = seed.toByte()
            it[31] = 1
        }
        exec(
            "INSERT INTO transactions (txid, transactionData, context, blockHeight, blockTimestamp, " +
                "blockPosition, hasBlockPosition, direction, transactionType, transactionTypeKind, " +
                "netAmount, label, firstSeen, createdAt, lastUpdated) " +
                "VALUES (?, x'', 0, 900, 0, 0, 0, ?, 'standard', ?, 0, '', ?, 0, 0)",
            txid,
            direction,
            typeKind,
            firstSeenSec
        )
        exec(
            "INSERT INTO txos (outpoint, vout, amount, address, scriptPubKey, height, isCoinbase, " +
                "isConfirmed, isInstantLocked, isLocked, isSpent, createdAt, lastUpdated, walletId, " +
                "txid, spendingTxid, spendingInputIndex, accountId, coreAddressId) " +
                "VALUES (?, 0, ?, ?, x'', 0, 0, 1, 0, 0, 0, 0, 0, ?, ?, NULL, NULL, NULL, NULL)",
            ByteArray(36) { seed.toByte() },
            amount,
            address,
            walletId,
            txid
        )
    }

    @Test
    fun coreReceipts_areAssetUnlockPayoutsOnly() {
        // An ordinary incoming payment to the withdrawal's address: not a payout.
        receipt("addr", 4_810L, TX_TYPE_KIND_STANDARD)
        assertEquals(emptyList<CoreReceiptCandidate>(), sdkCoreReceiptsTo(db, walletId, "addr"))

        receipt("addr", 4_810L, TX_TYPE_KIND_ASSET_UNLOCK)
        // Change of an own send is not a receipt either.
        receipt("addr", 9_999L, TX_TYPE_KIND_ASSET_UNLOCK, direction = 1)
        assertEquals(
            listOf(CoreReceiptCandidate(4_810L, 1_700_000_000_000L)),
            sdkCoreReceiptsTo(db, walletId, "addr")
        )
        assertEquals(emptyList<CoreReceiptCandidate>(), sdkCoreReceiptsTo(db, otherWalletId, "addr"))
    }

    @Test
    fun coreReceipts_followTheWalletsOwnDirection_notTheSharedRows() {
        fun account(owner: ByteArray, direction: Int) = exec(
            "INSERT INTO transaction_accounting (walletId, txid, netAmount, direction, fee, lastUpdated) " +
                "SELECT ?, txid, 0, ?, NULL, 0 FROM transactions",
            owner,
            direction
        )
        receipt("addr", 4_810L, TX_TYPE_KIND_ASSET_UNLOCK, direction = 1)
        account(otherWalletId, direction = 0)
        assertEquals(emptyList<CoreReceiptCandidate>(), sdkCoreReceiptsTo(db, walletId, "addr"))

        account(walletId, direction = 0)
        assertEquals(
            listOf(CoreReceiptCandidate(4_810L, 1_700_000_000_000L)),
            sdkCoreReceiptsTo(db, walletId, "addr")
        )
    }

    @Test
    fun assetUnlock_isAnOwnIdentityWithdrawal_onlyWithItsAmount() = runBlocking {
        val withdrawal = OwnWithdrawal("addr", 5_000L, maxCoreFee = 190L)
        val resolver = AssetLockKindResolver(
            mockk(relaxed = true) { coEvery { get(BlockchainIdentityConfig.ASSET_LOCK_TXID) } returns null },
            mockk { coEvery { getByTxId(any()) } returns null },
            mockk(relaxed = true),
            mockk(relaxed = true) { every { databaseOrNull() } returns db },
            paysIdentityWithdrawal = { outputs -> outputs.any(withdrawal::isPaidBy) }
        )
        suspend fun kindOf(address: String, amount: Long): AssetLockKind? {
            val txid = "01" + "00".repeat(30) + "%02x".format(txSeed)
            receipt(address, amount, TX_TYPE_KIND_ASSET_UNLOCK)
            return resolver.kindFor(txid)
        }
        assertEquals(AssetLockKind.IDENTITY_WITHDRAWAL, kindOf("addr", 4_810L))
        assertEquals("someone else's payout to it", AssetLockKind.UNSHIELD_EXTERNAL, kindOf("addr", 9_000L))
        assertEquals(AssetLockKind.UNSHIELD_EXTERNAL, kindOf("other", 4_810L))
    }
}
