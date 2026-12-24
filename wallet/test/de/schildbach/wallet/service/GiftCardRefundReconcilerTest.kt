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
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.platform.sdk.SdkTxAddresses
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.GiftCardRefund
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

/** [GiftCardRefundReconciler] over the real tables; only the addresses of a transaction are faked. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class GiftCardRefundReconcilerTest {
    private lateinit var db: AppDatabase
    private lateinit var reconciler: GiftCardRefundReconciler
    private val sdk = mockk<SdkTxMetadataSource>()

    private val payment = TxId.wrap("a1".repeat(32))
    private val otherPayment = TxId.wrap("a2".repeat(32))
    private val incoming = TxId.wrap("b1".repeat(32))
    private val otherIncoming = TxId.wrap("b2".repeat(32))
    private val address = "yRefund"
    private val paid = 10_000_000L
    private val fee = 226L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        val walletData = mockk<WalletData> { every { wallet } returns null }
        coEvery { sdk.addressesOf(any()) } returns SdkTxAddresses(emptyList(), listOf("yChange", address))
        reconciler = GiftCardRefundReconciler(
            db.giftCardDao(), db.txDisplayCacheDao(), sdk, walletData, DisplayCacheRefreshBus()
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun row(txId: TxId, duffs: Long, time: Long, title: String = "Received") =
        db.txDisplayCacheDao().insertAll(
            listOf(
                TxDisplayCacheEntry(
                    rowId = txId.toString(), title = title, valueSatoshis = duffs, iconType = 0, iconBgType = 0,
                    statusText = "", comment = "", transactionAmount = 1, time = time, hasErrors = false,
                    service = null, exchangeRateFiatCode = null, exchangeRateFiatValue = null,
                    contactUsername = null, contactDisplayName = null, contactAvatarUrl = null, contactUserId = null
                )
            )
        )

    private suspend fun order(
        txId: TxId = payment,
        duffs: Long = paid,
        merchant: String = "Acme",
        number: String? = null
    ) {
        db.giftCardDao().insertGiftCard(GiftCard(txId, merchantName = merchant, price = 25.0, number = number))
        db.giftCardDao().insertRefund(GiftCardRefund(txId, address, duffs))
        row(txId, -duffs, time = HOUR * 10, title = "Gift card")
    }

    private suspend fun reconcile() = reconciler.reconcile({ "Refund $it" }, "Received")
    private suspend fun title(txId: TxId) =
        db.txDisplayCacheDao().getEntriesByIds(listOf(txId.toString())).single().title

    @Test
    fun `the payment less a network fee is the refund, and a second pass writes nothing`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)

        assertTrue(reconcile().rowsChanged)
        assertEquals("Refund Acme", title(incoming))
        assertEquals(incoming, db.giftCardDao().getRefund(payment)?.refundTxId)
        assertTrue(db.giftCardDao().isRefund(incoming))
        assertEquals("Acme", db.giftCardDao().observeRefundMerchant(incoming).first())
        assertNull(db.giftCardDao().observeRefundMerchant(payment).first())

        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = false, complete = true), reconcile())
    }

    @Test
    fun `an ordinary payment to the shared address stays received`() = runBlocking {
        order()
        row(incoming, paid - GiftCardRefundReconciler.MAX_REFUND_FEE_DUFFS - 1, time = HOUR * 12)
        row(otherIncoming, paid + 1, time = HOUR * 12)

        assertFalse(reconcile().rowsChanged)
        assertEquals("Received", title(incoming))
        assertEquals("Received", title(otherIncoming))
    }

    @Test
    fun `the right amount to another address stays received`() = runBlocking {
        coEvery { sdk.addressesOf(any()) } returns SdkTxAddresses(listOf(address), listOf("yOther"))
        order()
        row(incoming, paid - fee, time = HOUR * 12)

        assertFalse(reconcile().rowsChanged)
        assertEquals("Received", title(incoming))
    }

    @Test
    fun `a payment that fits two orders is not guessed, until the provider names it`() = runBlocking {
        order()
        order(otherPayment, paid + 100, "Other")
        row(incoming, paid - fee, time = HOUR * 12)

        assertFalse(reconcile().rowsChanged)
        assertEquals("Received", title(incoming))

        db.giftCardDao().setNamedRefund(otherPayment, incoming)
        assertTrue(reconcile().rowsChanged)
        assertEquals("Refund Other", title(incoming))
        // and it is not matched to the first order as well
        assertNull(db.giftCardDao().getRefund(payment)?.refundTxId)
    }

    @Test
    fun `two payments that fit one order are not guessed`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        row(otherIncoming, paid - fee, time = HOUR * 13)

        assertFalse(reconcile().rowsChanged)
    }

    @Test
    fun `a match is withdrawn when a second payment fits, and settled by the provider`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        reconcile()
        assertEquals("Refund Acme", title(incoming))

        row(otherIncoming, paid - fee, time = HOUR * 13)
        assertTrue(reconcile().rowsChanged)
        assertEquals("Received", title(incoming))
        assertEquals("Received", title(otherIncoming))
        assertFalse(db.giftCardDao().isRefund(incoming))
        assertFalse(reconcile().rowsChanged)

        db.giftCardDao().setNamedRefund(payment, otherIncoming)
        reconcile()
        assertEquals("Received", title(incoming))
        assertEquals("Refund Acme", title(otherIncoming))
    }

    @Test
    fun `a match is withdrawn when a second order fits, or its card is delivered`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        reconcile()
        order(otherPayment, paid + 100, "Other")
        reconcile()
        assertEquals("Received", title(incoming))

        db.transactionRecordsDao().forgetTransaction(otherPayment)
        reconcile()
        assertEquals("Refund Acme", title(incoming))
        db.giftCardDao().insertGiftCard(GiftCard(payment, merchantName = "Acme", price = 25.0, number = "1", index = 1))
        reconcile()
        assertEquals("Received", title(incoming))
    }

    @Test
    fun `a named refund stands when other payments fit`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        db.giftCardDao().setNamedRefund(payment, incoming)
        row(otherIncoming, paid - fee, time = HOUR * 13)
        reconcile()
        assertEquals("Refund Acme", title(incoming))
        assertEquals(0, db.giftCardDao().setMatchedRefund(payment, null))
    }

    @Test
    fun `an order with an unreadable payment gains no match and keeps the one it has`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        row(otherIncoming, paid - fee, time = HOUR * 13)
        coEvery { sdk.addressesOf(otherIncoming) } returns null
        coEvery { sdk.presenceOf(otherIncoming) } returns SdkTxPresence.HELD
        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = false, complete = false), reconcile())

        db.giftCardDao().setMatchedRefund(payment, incoming)
        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = true, complete = false), reconcile())
        assertEquals(incoming, db.giftCardDao().getRefund(payment)?.refundTxId)
    }

    @Test
    fun `a named refund needs no address or amount, and an unnamed one without them is skipped`() = runBlocking {
        row(incoming, paid - fee, time = HOUR * 12)
        db.giftCardDao().insertRefund(GiftCardRefund(otherPayment, null, null))
        db.giftCardDao().insertRefund(GiftCardRefund(payment, null, null, incoming, isNamed = true))
        assertTrue(reconcile().rowsChanged)
        assertEquals("Refund null", title(incoming))
        assertNull(db.giftCardDao().getRefund(otherPayment)?.refundTxId)
    }

    @Test
    fun `a refund named by the provider takes the title from the one matched`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        reconcile()

        // named before its row exists: the wrong row is corrected now, the right one when it arrives
        db.giftCardDao().setNamedRefund(payment, otherIncoming)
        reconcile()
        assertEquals("Received", title(incoming))

        row(otherIncoming, paid - 500_000L, time = HOUR * 13)
        reconcile()
        assertEquals("Refund Acme", title(otherIncoming))
        assertEquals("Received", title(incoming))
    }

    @Test
    fun `no refund for a delivered card, an earlier payment or an order never sent`() = runBlocking {
        order(number = "1234")
        row(incoming, paid - fee, time = HOUR * 12)
        assertFalse(reconcile().rowsChanged)

        order(otherPayment, duffs = 5_000_000L)
        row(otherIncoming, 5_000_000L - fee, time = HOUR * 7)
        assertFalse(reconcile().rowsChanged)

        db.giftCardDao().insertRefund(GiftCardRefund(TxId.wrap("a3".repeat(32)), address, 7_000_000L))
        row(TxId.wrap("b3".repeat(32)), 7_000_000L - fee, time = HOUR * 12)
        assertFalse(reconcile().rowsChanged)
    }

    @Test
    fun `addresses that cannot be read yet ask for another pass`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        coEvery { sdk.addressesOf(any()) } returns null
        coEvery { sdk.presenceOf(any()) } returns SdkTxPresence.UNAVAILABLE

        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = false, complete = false), reconcile())

        // the store holds the payment but could not read it
        coEvery { sdk.presenceOf(any()) } returns SdkTxPresence.HELD
        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = false, complete = false), reconcile())

        // an open store that doesn't hold the payment is an answer, not a reason to keep asking
        coEvery { sdk.presenceOf(any()) } returns SdkTxPresence.ABSENT
        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = false, complete = true), reconcile())

        coEvery { sdk.addressesOf(any()) } returns SdkTxAddresses(emptyList(), listOf(address))
        assertEquals(GiftCardRefundReconciler.Result(rowsChanged = true, complete = true), reconcile())
    }

    @Test
    fun `a title the SDK writer reset is written again`() = runBlocking {
        order()
        row(incoming, paid - fee, time = HOUR * 12)
        reconcile()
        row(incoming, paid - fee, time = HOUR * 12)

        assertTrue(reconcile().rowsChanged)
        assertEquals("Refund Acme", title(incoming))
    }

    companion object {
        private const val HOUR = 60 * 60 * 1000L
    }
}
