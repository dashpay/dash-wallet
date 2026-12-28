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
import com.google.zxing.BarcodeFormat
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.AddressMetadataDao
import de.schildbach.wallet.database.dao.IconBitmapDao
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.database.dao.TransactionRecordsDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Sha256Hash
import de.schildbach.wallet.data.WalletData
import org.bitcoinj.core.Transaction
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.integrations.maya.data.SwapOrderDao
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [WalletTransactionMetadataProvider.updateGiftCardMetadata], over the real gift card table.
 *
 * The DAO's @Update rewrites every column, so a card has to be merged against the
 * stored row — otherwise a caller passing a partial GiftCard (e.g. only number/pin
 * after fulfillment) would null out fields it didn't set (note, merchantUrl, ...).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class WalletTransactionMetadataProviderGiftCardTest {

    private lateinit var db: AppDatabase
    private lateinit var giftCardDao: GiftCardDao
    private lateinit var cacheDao: TransactionMetadataChangeCacheDao
    private lateinit var metadataDao: TransactionMetadataDao
    private lateinit var recordsDao: TransactionRecordsDao
    private lateinit var walletData: WalletData
    private lateinit var wallet: Wallet
    private lateinit var provider: WalletTransactionMetadataProvider
    private val sdkStoreRows = mutableMapOf<org.dash.wallet.common.data.TxId, TransactionMetadata>()
    private var sdkStoreOpen = true

    private val txId: org.dash.wallet.common.data.TxId =
        org.dash.wallet.common.data.TxId.wrap("0000000000000000000000000000000000000000000000000000000000000001")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        giftCardDao = db.giftCardDao()
        cacheDao = mockk(relaxed = true)
        metadataDao = mockk(relaxed = true)
        recordsDao = mockk(relaxed = true)
        wallet = mockk(relaxed = true)
        walletData = mockk(relaxed = true)
        every { walletData.wallet } returns wallet
        every { wallet.getTransaction(any()) } returns null
        provider = WalletTransactionMetadataProvider(
            transactionMetadataDao = metadataDao,
            addressMetadataDao = mockk<AddressMetadataDao>(relaxed = true),
            iconBitmapDao = mockk<IconBitmapDao>(relaxed = true),
            walletData = walletData,
            giftCardDao = giftCardDao,
            transactionRecordsDao = recordsDao,
            swapOrderDao = mockk<SwapOrderDao>(relaxed = true),
            transactionMetadataChangeCacheDao = cacheDao,
            transactionMetadataDocumentDao = db.transactionMetadataDocumentDao(),
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            // The SDK store holds none of these transactions either, unless a test says so.
            sdkTxMetadataSource = object : SdkTxMetadataSource {
                override suspend fun defaultMetadataFor(txId: org.dash.wallet.common.data.TxId): TransactionMetadata? =
                    sdkStoreRows[txId].takeIf { sdkStoreOpen }
                override suspend fun defaultMetadataFor(
                    txIds: Collection<org.dash.wallet.common.data.TxId>
                ): Map<org.dash.wallet.common.data.TxId, TransactionMetadata> = emptyMap()
                override suspend fun presenceOf(txId: org.dash.wallet.common.data.TxId): SdkTxPresence = when {
                    !sdkStoreOpen -> SdkTxPresence.UNAVAILABLE
                    txId in sdkStoreRows -> SdkTxPresence.HELD
                    else -> SdkTxPresence.ABSENT
                }
            }
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun stored() = giftCardDao.getCardForTransaction(txId.bytes)

    @Test
    fun `a paid order is queued for the network before its card arrives`() = runBlocking<Unit> {
        val order = GiftCard(txId = txId, merchantName = "Acme", price = 25.0, note = "order-123", index = 0)
        giftCardDao.insertGiftCards(listOf(order, order.copy(index = 1)))

        provider.markGiftCardTransaction(txId, "cardsrelay", null)

        coVerify(exactly = 1) {
            cacheDao.insertGiftCardData(txId, null, null, "Acme", 25.0, null, "order-123", null, 0, any(), null, null, any())
        }
    }

    @Test
    fun `an order that cannot be queued fails marking its payment, so it is marked again`() = runBlocking<Unit> {
        giftCardDao.insertGiftCard(GiftCard(txId = txId, merchantName = "Acme", note = "order-123"))
        coEvery {
            cacheDao.insertGiftCardData(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } throws IllegalStateException("closed")

        val result = runCatching { provider.markGiftCardTransaction(txId, "cardsrelay", null) }

        assertEquals("closed", result.exceptionOrNull()?.message)
    }

    @Test
    fun `a delivered card is queued with its provider`() = runBlocking<Unit> {
        val marked = mockk<TransactionMetadata>(relaxed = true) { every { service } returns "cardsrelay" }
        coEvery { metadataDao.load(txId) } returns marked

        provider.updateGiftCardMetadata(GiftCard(txId = txId, merchantName = "Acme", price = 25.0, number = "1"))

        coVerify {
            cacheDao.insertGiftCardData(txId, "1", null, "Acme", 25.0, null, null, null, 0, "cardsrelay", null, null, any())
        }
    }

    @Test
    fun `an unknown merchant name is not queued over a saved one`() = runBlocking<Unit> {

        provider.updateGiftCardMetadata(GiftCard(txId = txId, price = 25.0, number = "1", note = "order-123"))

        coVerify {
            cacheDao.insertGiftCardData(txId, "1", null, null, 25.0, null, "order-123", null, 0, any(), null, null, any())
        }
    }

    @Test
    fun `partial update preserves existing note, merchantUrl, barcode and merchantName`() = runBlocking<Unit> {
        // Existing row carries the full set of fields written at purchase time
        // (note = order id, merchantUrl = redeem url) plus a previously stored barcode.
        val existing = GiftCard(
            txId = txId,
            merchantName = "Acme",
            price = 25.0,
            number = null,
            pin = null,
            barcodeValue = "stored-barcode",
            barcodeFormat = null,
            merchantUrl = "https://redeem.example/abc",
            note = "order-123",
            index = 0
        )
        giftCardDao.insertGiftCard(existing)

        // Fulfillment writes only the newly-arrived number/pin.
        val incoming = existing.copy(
            number = "1234-5678",
            pin = "9999",
            // simulate the unsafe-caller pattern: these are null on the incoming object
            barcodeValue = null,
            merchantUrl = null,
            note = null
        )

        provider.updateGiftCardMetadata(incoming)

        val merged = stored().single()
        assertEquals("number should be updated", "1234-5678", merged.number)
        assertEquals("pin should be updated", "9999", merged.pin)
        assertEquals("note must be preserved", "order-123", merged.note)
        assertEquals("merchantUrl must be preserved", "https://redeem.example/abc", merged.merchantUrl)
        assertEquals("barcodeValue must be preserved", "stored-barcode", merged.barcodeValue)
        assertEquals("merchantName must be preserved", "Acme", merged.merchantName)
        assertEquals("price must be preserved", 25.0, merged.price, 0.0)
        assertEquals("index must be preserved", 0, merged.index)
    }

    @Test
    fun `empty merchantName and zero price on incoming fall back to existing values`() = runBlocking<Unit> {
        val existing = GiftCard(
            txId = txId,
            merchantName = "Acme",
            price = 25.0,
            number = "1111",
            pin = "2222",
            barcodeValue = null,
            barcodeFormat = null,
            merchantUrl = "https://x",
            note = "order-7",
            index = 0
        )
        giftCardDao.insertGiftCard(existing)

        // Caller hands us defaults (merchantName="", price=0.0) without realising they would
        // clobber the stored merchant info.
        val incoming = GiftCard(
            txId = txId,
            merchantName = "",
            price = 0.0,
            number = null,
            pin = null,
            barcodeValue = null,
            barcodeFormat = null,
            merchantUrl = null,
            note = null,
            index = 0
        )

        provider.updateGiftCardMetadata(incoming)

        val merged = stored().single()
        assertEquals("Acme", merged.merchantName)
        assertEquals(25.0, merged.price, 0.0)
        assertEquals("1111", merged.number)
        assertEquals("2222", merged.pin)
        assertEquals("https://x", merged.merchantUrl)
        assertEquals("order-7", merged.note)
    }

    @Test
    fun `insert path is used when no existing row matches the index`() = runBlocking<Unit> {
        // No local row for this (txId, index) yet — e.g. the dummy row wasn't saved.

        val incoming = GiftCard(
            txId = txId,
            merchantName = "Acme",
            price = 25.0,
            number = "1234",
            pin = "5678",
            barcodeValue = null,
            barcodeFormat = null,
            merchantUrl = null,
            note = "order-fresh",
            index = 0
        )

        provider.updateGiftCardMetadata(incoming)

        val inserted = stored().single()
        assertEquals("Acme", inserted.merchantName)
        assertEquals("1234", inserted.number)
        assertEquals("5678", inserted.pin)
        assertEquals("order-fresh", inserted.note)
        assertNull(inserted.merchantUrl)
    }

    @Test
    fun `merge respects the index when multiple cards exist for the same txId`() = runBlocking<Unit> {
        // Multi-card PiggyCards order — two rows distinguished only by index.
        val card0 = GiftCard(
            txId = txId, merchantName = "Acme", price = 25.0,
            number = null, pin = null,
            barcodeValue = null, barcodeFormat = null,
            merchantUrl = "https://redeem/0", note = "order-multi", index = 0
        )
        val card1 = GiftCard(
            txId = txId, merchantName = "Acme", price = 25.0,
            number = null, pin = null,
            barcodeValue = null, barcodeFormat = null,
            merchantUrl = "https://redeem/1", note = "order-multi", index = 1
        )
        giftCardDao.insertGiftCards(listOf(card0, card1))

        // Only update card at index 1.
        val incoming = card1.copy(
            number = "card-one-number",
            pin = "card-one-pin",
            merchantUrl = null,
            note = null
        )

        provider.updateGiftCardMetadata(incoming)

        assertEquals("the other card is untouched", card0, stored().first())
        val merged = stored().last()
        assertEquals("merge must select the row at the requested index", 1, merged.index)
        assertEquals("card-one-number", merged.number)
        assertEquals("card-one-pin", merged.pin)
        assertEquals("must preserve that row's merchantUrl", "https://redeem/1", merged.merchantUrl)
        assertEquals("must preserve note", "order-multi", merged.note)
    }

    @Test
    fun `cache write is gated on index == 0 and uses merged values`() = runBlocking<Unit> {
        val existing = GiftCard(
            txId = txId, merchantName = "Acme", price = 25.0,
            number = null, pin = null,
            barcodeValue = null, barcodeFormat = null,
            merchantUrl = "https://kept", note = "order-9", index = 0
        )
        giftCardDao.insertGiftCard(existing)

        val incoming = existing.copy(number = "N", pin = "P", merchantUrl = null, note = null)

        provider.updateGiftCardMetadata(incoming)

        // The cache write must use the post-merge merchantUrl, not the null incoming value.
        // cacheTimestamp has a System.currentTimeMillis() default; match it with any() so the
        // verification doesn't race the wall clock.
        coVerify {
            cacheDao.insertGiftCardData(
                txId = txId,
                giftCardNumber = "N",
                giftCardPin = "P",
                merchantName = "Acme",
                originalPrice = 25.0,
                merchantUrl = "https://kept",
                order = "order-9",
                index = 0,
                giftCardChallenge = null,
                service = any(),
                barcodeValue = null,
                barcodeFormat = null,
                cacheTimestamp = any()
            )
        }
    }

    @Test
    fun `no cache write for non-zero index`() = runBlocking<Unit> {
        val existing = GiftCard(
            txId = txId, merchantName = "Acme", price = 25.0,
            number = null, pin = null,
            barcodeValue = null, barcodeFormat = null,
            merchantUrl = "https://kept", note = "order-9", index = 2
        )
        giftCardDao.insertGiftCard(existing)

        provider.updateGiftCardMetadata(existing.copy(number = "N", pin = "P"))

        coVerify(exactly = 0) {
            cacheDao.insertGiftCardData(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `a card's own barcode is queued with it`() = runBlocking<Unit> {
        provider.updateGiftCardMetadata(
            GiftCard(txId = txId, number = "1", barcodeValue = "990011", barcodeFormat = BarcodeFormat.QR_CODE)
        )

        coVerify {
            cacheDao.insertGiftCardData(
                txId, "1", null, null, null, null, null, null, 0, any(), "990011", "QR_CODE", any()
            )
        }
    }

    @Test
    fun `updates of a card at the same moment keep each other's fields`() = runBlocking<Unit> {
        // each writer knows one field, as a delivery and a restore each know a part of the card
        repeat(50) { round ->
            val card = GiftCard(
                txId = org.dash.wallet.common.data.TxId.wrap("%064x".format(round + 100)),
                merchantName = "Acme"
            )
            giftCardDao.insertGiftCard(card)
            val parts = listOf(
                GiftCard(txId = card.txId, number = "1234"),
                GiftCard(txId = card.txId, pin = "99"),
                GiftCard(txId = card.txId, note = "order-1"),
                GiftCard(txId = card.txId, merchantUrl = "https://redeem"),
                GiftCard(txId = card.txId, barcodeValue = "5678")
            )

            withContext(Dispatchers.IO) {
                val start = CompletableDeferred<Unit>()
                parts.forEach { part ->
                    launch {
                        start.await()
                        provider.updateGiftCardMetadata(part)
                    }
                }
                start.complete(Unit)
            }

            assertEquals(
                "round $round",
                parts.fold(card) { merged, part -> merged.updatedWith(part) },
                giftCardDao.getCardForTransaction(card.txId.bytes).single()
            )
        }
    }

    @Test
    fun `an older barcode is not queued after a newer one`() = runBlocking<Unit> {
        val queued = java.util.Collections.synchronizedList(mutableListOf<String?>())
        coEvery {
            cacheDao.insertGiftCardData(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } answers { queued.add(arg(10)) }
        coEvery { cacheDao.insertBarcode(any(), any(), any(), any(), any()) } answers { queued.add(arg(1)) }
        // the first writer stops between saving the card and queuing it
        val saved = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { metadataDao.load(txId) } coAnswers {
            saved.complete(Unit)
            resume.await()
            null
        }

        withContext(Dispatchers.IO) {
            launch {
                provider.updateGiftCardMetadata(
                    GiftCard(txId, barcodeValue = "old", barcodeFormat = BarcodeFormat.CODE_128)
                )
            }
            saved.await()
            val second = launch { provider.updateGiftCardBarcode(txId, 0, "new", BarcodeFormat.CODE_128) }
            // time enough for the second to overtake the first, if it could
            withTimeoutOrNull(500) { second.join() }
            resume.complete(Unit)
        }

        assertEquals("new", stored().single().barcodeValue)
        assertEquals(listOf("old", "new"), queued.toList())
    }

    @Test
    fun `the merchant a delivery names fills in a missing name and replaces no saved one`() = runBlocking<Unit> {
        giftCardDao.insertGiftCard(GiftCard(txId, note = "order-1"))

        provider.updateGiftCardMetadata(GiftCard(txId, merchantName = "Acme", number = "1"))
        assertEquals("Acme", stored().single().merchantName)

        provider.updateGiftCardMetadata(GiftCard(txId, merchantName = "Acme $25 card", pin = "9"))
        assertEquals(GiftCard(txId, "Acme", number = "1", pin = "9", note = "order-1"), stored().single())

        // a name restored from the network is a saved one too, and can be newer
        provider.syncPlatformMetadata(
            txId,
            mockk<TransactionMetadata>(relaxed = true),
            GiftCard(txId, merchantName = "Acme Inc"),
            null
        )
        assertEquals("Acme Inc", stored().single().merchantName)
    }

    @Test
    fun `a restore fills in the stored card and keeps the rest`() = runBlocking<Unit> {
        giftCardDao.insertGiftCard(GiftCard(txId = txId, merchantName = "Acme", number = "1234"))

        provider.syncPlatformMetadata(txId, mockk<TransactionMetadata>(relaxed = true), GiftCard(txId, pin = "99"), null)

        assertEquals(GiftCard(txId, merchantName = "Acme", number = "1234", pin = "99"), stored().single())
    }

    @Test
    fun `a card imported from the stored documents has its order id`() = runBlocking<Unit> {
        coEvery { metadataDao.load(txId) } returns null
        sdkStoreRows[txId] = TransactionMetadata(
            txId, 1L, org.dash.wallet.common.money.Coin.COIN, org.dash.wallet.common.transactions.TransactionCategory.Sent
        )
        val documents = db.transactionMetadataDocumentDao()
        documents.insert(TransactionMetadataDocument("a", 1L, txId, order = "order-9", giftCardChallenge = "c", index = 0))
        // a later document has only what changed
        documents.insert(TransactionMetadataDocument("b", 2L, txId, merchantName = "Acme"))

        provider.importTransactionMetadata(txId)

        val card = stored().single()
        assertEquals("Acme", card.merchantName)
        assertEquals("order-9", card.note)
        assertEquals("c", card.redeemUrlChallenge)
        assertEquals(0, card.index)
    }

    @Test
    fun `a restored order id is kept when nothing else of the card was saved`() = runBlocking<Unit> {
        val restored = GiftCard(txId = txId, note = "order-9")

        provider.syncPlatformMetadata(txId, mockk<TransactionMetadata>(relaxed = true), restored, null)

        assertEquals("order-9", stored().single().note)
    }

    @Test
    fun `a restored change with one field only is applied`() = runBlocking<Unit> {
        giftCardDao.insertGiftCard(GiftCard(txId = txId, merchantUrl = "https://redeem"))
        val metadata = mockk<TransactionMetadata>(relaxed = true)

        provider.syncPlatformMetadata(txId, metadata, GiftCard(txId, price = 25.0), null)
        provider.syncPlatformMetadata(txId, metadata, GiftCard(txId, redeemUrlChallenge = "code"), null)

        assertEquals(
            GiftCard(txId, merchantUrl = "https://redeem", price = 25.0, redeemUrlChallenge = "code"),
            stored().single()
        )
    }

    @Test
    fun `metadata without gift card data saves no card`() = runBlocking<Unit> {
        provider.syncPlatformMetadata(txId, mockk<TransactionMetadata>(relaxed = true), GiftCard(txId), null)

        assertEquals(emptyList<GiftCard>(), stored())
    }

    // ==================== forgetTransaction ====================

    @Test
    fun `forgetTransaction discards every record in one database transaction`() = runBlocking<Unit> {
        coEvery { recordsDao.forgetTransaction(txId) } returns 2

        provider.forgetTransaction(txId)

        // one atomic call covers the cards, the queued platform changes and the metadata
        coVerify(exactly = 1) { recordsDao.forgetTransaction(txId) }
    }

    @Test
    fun `forgetTransaction refuses to touch a transaction the wallet holds`() = runBlocking<Unit> {
        // the payment did reach the network after all: this is real user data
        every { wallet.getTransaction(Sha256Hash.wrap(txId.bytes)) } returns mockk<Transaction>(relaxed = true)

        provider.forgetTransaction(txId)

        coVerify(exactly = 0) { recordsDao.forgetTransaction(any()) }
    }

    @Test
    fun `forgetTransaction refuses to touch a transaction only the SDK store holds`() = runBlocking<Unit> {
        // Since #1603 an SDK-only transaction has real metadata too; the dashj wallet not
        // holding it is no proof the payment was never sent.
        sdkStoreRows[txId] = mockk(relaxed = true)

        val settled = provider.forgetTransaction(txId)

        org.junit.Assert.assertTrue("a real transaction settles the cleanup", settled)
        coVerify(exactly = 0) { recordsDao.forgetTransaction(any()) }
    }

    @Test
    fun `forgetTransaction does nothing when the SDK store cannot be consulted`() = runBlocking<Unit> {
        // "store not open" is not "store does not hold it": the SDK may hold a real payment
        // the dashj wallet never saw, so fail closed and leave it for a later round
        sdkStoreOpen = false

        val settled = provider.forgetTransaction(txId)

        org.junit.Assert.assertFalse("an unchecked SDK store must not settle the cleanup", settled)
        coVerify(exactly = 0) { recordsDao.forgetTransaction(any()) }
    }

    @Test
    fun `forgetTransaction does nothing when no wallet is available to confirm absence`() = runBlocking<Unit> {
        // cannot tell "never broadcast" from "cannot check right now", so fail closed
        every { walletData.wallet } returns null

        provider.forgetTransaction(txId)

        coVerify(exactly = 0) { recordsDao.forgetTransaction(any()) }
    }
}
