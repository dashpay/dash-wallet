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
import androidx.sqlite.db.SimpleSQLiteQuery
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [POOLED_SPENDABLE_UTXO_COUNT_SQL], the production query, run against an in-memory instance of
 * the AAR's own Room schema. Rows are shaped like a device's: `txos.accountId` is NULL, and a
 * coin's account is found only through its address in `core_addresses`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class PooledSpendableUtxoCountQueryTest {

    private lateinit var db: DashDatabase

    private val walletId = requireNotNull(walletIdFromHex("11".repeat(32)))
    private val otherWalletId = requireNotNull(walletIdFromHex("22".repeat(32)))

    private companion object {
        const val BIP44 = 1L
        const val BIP32 = 2L
        const val COINJOIN = 3L
        const val CONTACT_RECEIVING = 4L
        const val CONTACT_WATCH_ONLY = 5L
        const val BIP44_ACCOUNT_1 = 6L
    }

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            DashDatabase::class.java
        ).allowMainThreadQueries().build()
        insertWallet(walletId)
        insertWallet(otherWalletId)
        insertAccount(BIP44, accountType = 0, standardTag = 0, accountIndex = 0)
        insertAccount(BIP32, accountType = 0, standardTag = 1, accountIndex = 0)
        insertAccount(COINJOIN, accountType = 1, standardTag = 0, accountIndex = 0)
        insertAccount(CONTACT_RECEIVING, accountType = 12, standardTag = 0, accountIndex = 0)
        insertAccount(CONTACT_WATCH_ONLY, accountType = 13, standardTag = 0, accountIndex = 0)
        insertAccount(BIP44_ACCOUNT_1, accountType = 0, standardTag = 0, accountIndex = 1)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun count(): Int = db.openHelper.readableDatabase
        .query(SimpleSQLiteQuery(POOLED_SPENDABLE_UTXO_COUNT_SQL, arrayOf<Any?>(walletId)))
        .use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    @Test
    fun coinJoinCoins_areNotCounted() {
        // The reported wallet: one ordinary coin and many mixed ones. Counting the mixed coins
        // sized the fee reserve at its cap and refused payments the wallet could make.
        insertAddress("ordinary", BIP44)
        insertTxo(1, "ordinary")
        repeat(100) { i ->
            insertAddress("mixed-$i", COINJOIN)
            insertTxo(10 + i, "mixed-$i")
        }

        assertEquals(1, count())
    }

    @Test
    fun everyPooledAccount_isCounted() {
        insertAddress("bip44", BIP44)
        insertAddress("bip32", BIP32)
        insertAddress("contact", CONTACT_RECEIVING)
        insertTxo(1, "bip44")
        insertTxo(2, "bip44")
        insertTxo(3, "bip32")
        insertTxo(4, "contact")

        assertEquals(4, count())
    }

    @Test
    fun watchOnlyContactCoins_andOtherAccountIndexes_areNotCounted() {
        insertAddress("paid-to-contact", CONTACT_WATCH_ONLY)
        insertAddress("account-1", BIP44_ACCOUNT_1)
        insertTxo(1, "paid-to-contact")
        insertTxo(2, "account-1")

        assertEquals(0, count())
    }

    @Test
    fun aCoinWithNoAccountYet_isCounted() {
        // A receive before its block: no core_addresses row, or one with no account. Leaving
        // it out would size a fee for fewer coins than the send spends.
        insertTxo(1, "not-in-core-addresses")
        insertAddress("no-account", accountId = null)
        insertTxo(2, "no-account")

        assertEquals(2, count())
    }

    @Test
    fun spentCoins_andAnotherWalletsCoins_areNotCounted() {
        insertAddress("bip44", BIP44)
        insertTxo(1, "bip44", isSpent = true)
        insertTxo(2, "elsewhere", ownerWalletId = otherWalletId)

        assertEquals(0, count())
    }

    @Test
    fun theAccountColumn_isPreferredWhenFilled() {
        // No Android SDK fills txos.accountId today. One that does must still attribute a
        // coin whose address row is missing.
        insertTxo(1, "no-address-row", accountId = COINJOIN)
        insertTxo(2, "no-address-row-2", accountId = BIP44)

        assertEquals(1, count())
    }

    private fun exec(sql: String, vararg args: Any?) =
        db.openHelper.writableDatabase.execSQL(sql, args)

    private fun insertWallet(id: ByteArray) = exec(
        "INSERT INTO wallets (walletId, walletGroupId, birthHeight, syncedHeight, lastSynced, " +
            "isImported, createdAt, lastUpdated) VALUES (?, ?, 0, 0, 0, 0, 0, 0)",
        id,
        id
    )

    private fun insertAccount(id: Long, accountType: Int, standardTag: Int, accountIndex: Int) = exec(
        "INSERT INTO accounts (id, walletId, accountType, accountIndex, accountTypeName, " +
            "balanceConfirmed, balanceUnconfirmed, externalHighestUsed, internalHighestUsed, " +
            "standardTag, registrationIndex, keyClass, userIdentityId, friendIdentityId, " +
            "createdAt, lastUpdated) VALUES (?, ?, ?, ?, 'test', 0, 0, 0, 0, ?, 0, 0, ?, ?, 0, 0)",
        id,
        walletId,
        accountType,
        accountIndex,
        standardTag,
        // Distinct per account: the DashPay account types are unique on these columns.
        byteArrayOf(id.toByte()),
        byteArrayOf(id.toByte())
    )

    private fun insertAddress(address: String, accountId: Long?) = exec(
        "INSERT INTO core_addresses (address, publicKey, poolTypeTag, addressIndex, derivationPath, " +
            "isUsed, firstSeenHeight, lastSeenHeight, balance, createdAt, lastUpdated, accountId) " +
            "VALUES (?, ?, 0, 0, '', 1, 0, 0, 0, 0, 0, ?)",
        address,
        ByteArray(0),
        accountId
    )

    private fun insertTxo(
        n: Int,
        address: String,
        isSpent: Boolean = false,
        accountId: Long? = null,
        ownerWalletId: ByteArray = walletId
    ) = exec(
        "INSERT INTO txos (outpoint, vout, amount, address, scriptPubKey, height, isCoinbase, " +
            "isConfirmed, isInstantLocked, isLocked, isSpent, createdAt, lastUpdated, walletId, " +
            "txid, spendingTxid, spendingInputIndex, accountId, coreAddressId) " +
            "VALUES (?, 0, 10000, ?, ?, 0, 0, 1, 0, 0, ?, 0, 0, ?, NULL, NULL, NULL, ?, NULL)",
        ByteArray(36) { i -> if (i == 0) (n and 0xff).toByte() else (n shr 8).toByte() },
        address,
        ByteArray(0),
        if (isSpent) 1 else 0,
        ownerWalletId,
        accountId
    )
}
