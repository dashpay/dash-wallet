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
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The rules, the saved form and the address query behind gift card refund addresses (#1885). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class RefundAddressReservationsTest {

    private fun pool(size: Int, vararg used: Int) = (0 until size).map { ReceivePoolAddress("a$it", it, it in used) }

    @Test
    fun aReleasedAddressIsPickedBeforeANewOne() {
        val reservations = listOf(RefundReservation("a1"), RefundReservation("a2", "x", released = true))
        assertEquals("a2", RefundAddressPolicy.pick("a0", pool(30), reservations))
    }

    @Test
    fun anAddressIsFreeOnlyWhenEveryClaimOnItIsReleased() {
        val open = listOf(RefundReservation("a1", null, "x", released = true), RefundReservation("a1", null, "y"))
        assertEquals("a2", RefundAddressPolicy.pick("a0", pool(30), open))
        assertEquals("a1", RefundAddressPolicy.pick("a0", pool(30), open.map { it.copy(released = true) }))
    }

    @Test
    fun whenTheWindowIsFull_theOldestReservationIsTakenAgain() {
        val pool = pool(1000)
        var reservations = emptyList<RefundReservation>()
        val picked = (1..20).map {
            RefundAddressPolicy.pick("a0", pool, reservations)!!.also { address ->
                reservations = RefundAddressPolicy.reserve(RefundReservation(address), pool, reservations)
            }
        }
        // a0 is on the Receive screen; a1..a18 keep a restore with a gap limit of 20 able to find them
        assertEquals((1..18).map { "a$it" } + listOf("a1", "a2"), picked)
        assertEquals("the older claims stay open", 2, reservations.count { it.address == "a1" })
        // one that no known order has is shared before an order's own
        val named = reservations.map { if (it.address == "a7") it else it.copy(orderId = "order-${it.address}") }
        assertEquals("a7", RefundAddressPolicy.pick("a0", pool, named))
        // the last address of the window is left to the Receive screen
        assertEquals("a19", RefundAddressPolicy.advertised("a0", pool, reservations + RefundReservation("a0")))
    }

    @Test
    fun aPaidAddressIsNeitherShownNorPicked_andItsReservationIsDropped() {
        // a2 got its refund while a0 is still unpaid
        val pool = pool(30, 2)
        val reservations = listOf(RefundReservation("a0"), RefundReservation("a2", "x", released = true))
        assertEquals("a1", RefundAddressPolicy.advertised("a0", pool, reservations))
        assertEquals("a3", RefundAddressPolicy.pick("a0", pool, reservations))
        val updated = RefundAddressPolicy.reserve(RefundReservation("a3"), pool, reservations)
        assertEquals(listOf("a0", "a3"), updated.map { it.address })
    }

    @Test
    fun anAddressMissingFromThePool_isNotShownOnceReserved_andNothingIsPicked() {
        assertEquals("b0", RefundAddressPolicy.advertised("b0", pool(30), emptyList()))
        assertNull(RefundAddressPolicy.advertised("b0", pool(30), listOf(RefundReservation("b0"))))
        assertNull(RefundAddressPolicy.pick("b0", pool(30), emptyList()))
        assertNull("only the shown address is left", RefundAddressPolicy.pick("a0", pool(1), emptyList()))
    }

    @Test
    fun reservationsAreReadBackPerWallet_andCleared() {
        val context = RuntimeEnvironment.getApplication()
        val saved = listOf(
            RefundReservation("a1"),
            RefundReservation("a2", "r2", "order-2"),
            RefundReservation("a3", id = null, orderId = "order-3", released = true)
        )
        assertTrue(PrefsRefundReservationStore(context).save("w1", saved))

        val reopened = PrefsRefundReservationStore(context)
        assertEquals(saved, reopened.load("w1"))
        assertTrue(reopened.load("w2").isEmpty())
        assertTrue(reopened.clear())
        assertTrue(PrefsRefundReservationStore(context).load("w1").isEmpty())
    }

    @Test
    fun thePoolIsTheWalletsOwnExternalChain() {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), DashDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            fun exec(sql: String, vararg args: Any?) = db.openHelper.writableDatabase.execSQL(sql, args)
            val wallets = listOf("11", "22").map { requireNotNull(walletIdFromHex(it.repeat(32))) }
            wallets.forEach {
                exec(
                    "INSERT INTO wallets (walletId, walletGroupId, birthHeight, syncedHeight, lastSynced, " +
                        "isImported, createdAt, lastUpdated) VALUES (?, ?, 0, 0, 0, 0, 0, 0)", it, it
                )
            }
            fun account(id: Int, wallet: ByteArray, type: Int = 0, tag: Int = 0, index: Int = 0) = exec(
                "INSERT INTO accounts (id, walletId, accountType, accountIndex, accountTypeName, balanceConfirmed, " +
                    "balanceUnconfirmed, externalHighestUsed, internalHighestUsed, standardTag, registrationIndex, " +
                    "keyClass, userIdentityId, friendIdentityId, createdAt, lastUpdated) " +
                    "VALUES (?, ?, ?, ?, '', 0, 0, -1, -1, ?, 0, 0, x'', x'', 0, 0)",
                id, wallet, type, index, tag
            )
            fun address(name: String, account: Int, index: Int, pool: Int = 0, used: Int = 0) = exec(
                "INSERT INTO core_addresses (address, publicKey, poolTypeTag, addressIndex, derivationPath, isUsed, " +
                    "firstSeenHeight, lastSeenHeight, balance, createdAt, lastUpdated, accountId) " +
                    "VALUES (?, x'', ?, ?, '', ?, 0, 0, 0, 0, 0, ?)",
                name, pool, index, used, account
            )
            account(1, wallets[0])
            account(2, wallets[0], tag = 1) // BIP-32
            account(3, wallets[0], type = 1) // CoinJoin
            account(4, wallets[0], index = 1)
            account(5, wallets[1])
            address("own1", 1, 1)
            address("own0", 1, 0, used = 1)
            address("change", 1, 0, pool = 1)
            (2..5).forEach { address("other$it", it, 0) }
            // paid, but its row does not say so yet
            address("own2", 1, 2)
            val txid = ByteArray(32) { 7 }
            exec(
                "INSERT INTO transactions (txid, transactionData, context, blockHeight, blockTimestamp, " +
                    "blockPosition, hasBlockPosition, direction, transactionType, transactionTypeKind, " +
                    "netAmount, label, firstSeen, createdAt, lastUpdated) " +
                    "VALUES (?, x'', 0, 900, 0, 0, 0, 1, 'standard', 0, 0, '', 0, 0, 0)",
                txid
            )
            exec(
                "INSERT INTO txos (outpoint, vout, amount, address, scriptPubKey, height, isCoinbase, " +
                    "isConfirmed, isInstantLocked, isLocked, isSpent, createdAt, lastUpdated, walletId, " +
                    "txid, spendingTxid, spendingInputIndex, accountId, coreAddressId) " +
                    "VALUES (?, 0, 1000, 'own2', x'', 0, 0, 1, 0, 0, 0, 0, 0, ?, ?, NULL, NULL, NULL, NULL)",
                ByteArray(36) { 3 }, wallets[0], txid
            )

            assertEquals(
                listOf(
                    ReceivePoolAddress("own0", 0, true),
                    ReceivePoolAddress("own1", 1, false),
                    ReceivePoolAddress("own2", 2, true)
                ),
                readExternalReceivePool(db, wallets[0])
            )
        } finally {
            db.close()
        }
    }
}
