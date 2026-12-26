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

package de.schildbach.wallet.service

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.GiftCardRefund
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dash.wallet.features.exploredash.data.explore.PaidGiftCardOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [GiftCardRefundReconciler] over the real tables. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class GiftCardRefundReconcilerTest {
    private lateinit var db: AppDatabase
    private lateinit var reconciler: GiftCardRefundReconciler

    private val payment = TxId.wrap("a1".repeat(32))
    private val incoming = TxId.wrap("b1".repeat(32))
    private val otherIncoming = TxId.wrap("b2".repeat(32))

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        reconciler = GiftCardRefundReconciler(db.giftCardDao(), db.txDisplayCacheDao(), DisplayCacheRefreshBus())
    }

    @After
    fun tearDown() = db.close()

    private suspend fun row(txId: TxId, duffs: Long = 9_999_774L, title: String = "Received") =
        db.txDisplayCacheDao().insertAll(
            listOf(
                TxDisplayCacheEntry(
                    rowId = txId.toString(), title = title, valueSatoshis = duffs, iconType = 0, iconBgType = 0,
                    statusText = "", comment = "", transactionAmount = 1, time = 1L, hasErrors = false,
                    service = null, exchangeRateFiatCode = null, exchangeRateFiatValue = null,
                    contactUsername = null, contactDisplayName = null, contactAvatarUrl = null, contactUserId = null
                )
            )
        )

    private suspend fun order() {
        db.giftCardDao().insertGiftCard(GiftCard(payment, merchantName = "Acme", price = 25.0))
        db.transactionMetadataDao().insert(
            TransactionMetadata(payment, 1L, Coin.COIN, TransactionCategory.Sent, service = ServiceName.CardsRelay)
        )
        row(payment, -10_000_000L, "Gift card")
    }

    private suspend fun titleRows() = reconciler.titleRows({ "Refund $it" }, "Received")
    private suspend fun title(txId: TxId) =
        db.txDisplayCacheDao().getEntriesByIds(listOf(txId.toString())).single().title

    @Test
    fun `only the named payment is titled, and a second pass writes nothing`() = runBlocking {
        order()
        row(incoming)
        row(otherIncoming)
        assertFalse(titleRows())

        db.giftCardDao().recordRefund(payment, incoming)
        assertTrue(titleRows())
        assertEquals("Refund Acme", title(incoming))
        assertEquals("Received", title(otherIncoming))
        assertEquals("Gift card", title(payment))
        assertTrue(db.giftCardDao().isRefund(incoming))
        assertEquals("Acme", db.giftCardDao().observeRefundMerchant(incoming).first())
        assertNull(db.giftCardDao().observeRefundMerchant(payment).first())
        assertFalse(titleRows())
    }

    @Test
    fun `a refund named before its row exists is titled when the row arrives`() = runBlocking {
        order()
        db.giftCardDao().recordRefund(payment, incoming)
        assertFalse(titleRows())

        row(incoming)
        assertTrue(titleRows())
        assertEquals("Refund Acme", title(incoming))
    }

    @Test
    fun `the title moves when the provider names another refund`() = runBlocking {
        order()
        row(incoming)
        row(otherIncoming)
        db.giftCardDao().recordRefund(payment, incoming)
        titleRows()

        db.giftCardDao().recordRefund(payment, otherIncoming)
        assertTrue(titleRows())
        assertEquals("Received", title(incoming))
        assertEquals("Refund Acme", title(otherIncoming))
        assertFalse(titleRows())
    }

    @Test
    fun `a title a rewrite of the row reset is written again`() = runBlocking {
        order()
        row(incoming)
        db.giftCardDao().recordRefund(payment, incoming)
        titleRows()
        row(incoming)

        assertTrue(titleRows())
        assertEquals("Refund Acme", title(incoming))
    }

    @Test
    fun `a sent row never takes a refund title`() = runBlocking {
        order()
        row(incoming, duffs = -5L, title = "Sent")
        db.giftCardDao().recordRefund(payment, incoming)
        assertFalse(titleRows())
        assertEquals("Sent", title(incoming))
    }

    @Test
    fun `a second refund named for an order replaces the first and keeps its label`() = runBlocking {
        val dao = db.giftCardDao()
        order()
        dao.recordRefund(payment, incoming)
        dao.setRefundLabeled(payment, incoming)
        dao.recordRefund(payment, incoming)
        assertEquals(GiftCardRefund(payment, incoming, incoming), dao.getRefund(payment))

        dao.recordRefund(payment, otherIncoming)
        assertEquals(GiftCardRefund(payment, otherIncoming, incoming), dao.getRefund(payment))
    }

    @Test
    fun `a refund named after a wallet reset is not recorded`() = runBlocking {
        order()
        // the reset keeps the gift cards
        db.transactionMetadataDao().clear()
        db.giftCardDao().recordRefund(payment, incoming)
        assertTrue(db.giftCardDao().getRefunds().isEmpty())
    }

    @Test
    fun `paid orders are the provider's recent ones, one entry per payment`() = runBlocking {
        val dao = db.giftCardDao()
        suspend fun order(txId: TxId, service: String, timestamp: Long, orderId: String?) {
            repeat(2) { dao.insertGiftCard(GiftCard(txId, note = orderId, index = it)) }
            db.transactionMetadataDao().insert(
                TransactionMetadata(txId, timestamp, Coin.COIN, TransactionCategory.Sent, service = service)
            )
        }
        order(payment, ServiceName.CardsRelay, 2_000L, "order-1")
        order(incoming, ServiceName.CardsRelay, 3_000L, null)
        order(otherIncoming, ServiceName.CardsRelay, 999L, "old")
        order(TxId.wrap("c1".repeat(32)), ServiceName.PiggyCards, 2_000L, "other provider")

        assertEquals(
            listOf(PaidGiftCardOrder(incoming, null), PaidGiftCardOrder(payment, "order-1")),
            dao.observePaidOrders(ServiceName.CardsRelay, 1_000L).first()
        )
    }
}
