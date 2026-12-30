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
package org.dash.wallet.features.exploredash

import com.google.zxing.BarcodeFormat
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.services.ReceiveAddressUnavailableException
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayCard
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayMerchantResponse
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderRequest
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderResponse
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayPartialRefund
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayRefund
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelaySavingsBand
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.DenominationType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.LoginRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.VerifyEmailRequest
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.service.cardsrelay.CardsRelayApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardOrderItem
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.net.SocketTimeoutException

class CardsRelayRepositoryTest {
    private val fixedId = "bd4f671e-ae08-5c46-8045-be47e6c63a3b-fixed"
    private val rangeId = "1ac062d8-46f5-5123-a4ae-d497a573743c-range"
    private val refundAddress = "ydiJqDF7311FmQdBR4jYNUM1tjtJikLFFa"

    private val fixed = CardsRelayMerchantResponse(
        id = fixedId,
        enabled = true,
        denominationsType = "fixed",
        denominations = listOf("10", "25", "50", "100"),
        savingsPercentage = 70,
        savingsByDenomination = mapOf("10" to 70, "25" to 72, "100" to 70),
        redeemType = "number",
        stock = mapOf("10" to 3, "25" to 2, "50" to 0, "100" to 3)
    )
    private val range = CardsRelayMerchantResponse(
        id = rangeId,
        enabled = true,
        denominationsType = "range",
        denominations = listOf("5", "200"),
        savingsPercentage = 70,
        savingsByRange = listOf(
            CardsRelaySavingsBand("5", "53.75", 71),
            CardsRelaySavingsBand("53.75", "200", 70)
        )
    )

    private class FakeApi(
        private val merchants: Map<String, CardsRelayMerchantResponse>,
        var order: CardsRelayOrderResponse
    ) : CardsRelayApi {
        val requests = mutableListOf<Pair<String, CardsRelayOrderRequest>>()

        /** Thrown by the next POST /gift-cards calls, in order, after each is recorded. */
        val orderFailures = ArrayDeque<Exception>()
        override suspend fun login(loginRequest: LoginRequest): Response<Unit> = Response.success(Unit)
        override suspend fun verifyEmail(verifyEmailRequest: VerifyEmailRequest): RefreshTokenResponse? = null
        override suspend fun createOrder(
            idempotencyKey: String,
            request: CardsRelayOrderRequest
        ): CardsRelayOrderResponse {
            requests.add(idempotencyKey to request)
            orderFailures.removeFirstOrNull()?.let { throw it }
            return order
        }
        override suspend fun getOrder(id: String) = order
        override suspend fun getOrderByTxId(txid: String) = order
        override suspend fun getMerchant(id: String) = merchants.getValue(id)
    }

    private fun unpaidOrder() = CardsRelayOrderResponse(
        id = "1551abb9-2ab8-4ced-979c-96c3e84a37e1",
        status = "unpaid",
        paymentCryptoAmount = "0.335689",
        paymentCryptoCurrency = "DASH",
        paymentFiatAmount = "9.93",
        paymentFiatCurrency = "USD",
        rate = "29.581",
        percentDiscount = "0.7",
        paymentUrls = mapOf("DASH.DASH" to "dash:yPhbJEGGoCp2sdp9yQtgFnFxzHSacLfFpw?amount=0.335689"),
        refundAddress = refundAddress
    )

    private val walletData = mockk<WalletDataProvider>(relaxed = true) {
        every { reserveRefundAddressString(any()) } returns refundAddress
        every { assignRefundAddress(any(), any()) } returns true
        // the ones the Receive screen shows: an order must not use them
        every { freshReceiveAddressStringLive() } returns "yPGtdByWxvB7rhNRgBuD4GkqtFZAFCTWMp"
        every { currentReceiveAddressStringLive() } returns "yPGtdByWxvB7rhNRgBuD4GkqtFZAFCTWMp"
    }

    private fun repository(api: FakeApi): CardsRelayRepository {
        return CardsRelayRepository(
            api,
            mockk<CardsRelayConfig>(relaxed = true),
            mockk<TokenAuthenticator>(),
            walletData
        )
    }

    @Test
    fun `fixed merchant maps stock and denominations`() = runTest {
        val details = repository(FakeApi(mapOf(fixedId to fixed), unpaidOrder())).getMerchant(fixedId)!!
        assertEquals(DenominationType.Fixed.value, details.denominationsType)
        assertEquals(listOf(10.0, 25.0, 50.0, 100.0), details.denominations)
        assertEquals(0, details.quantity[50.0])
        assertEquals(2, details.quantity[25.0])
    }

    @Test
    fun `a denomination missing from stock, or with no count, is sold out`() = runTest {
        val partial = fixed.copy(stock = mapOf("10.00" to 3, "25" to null))
        val details = repository(FakeApi(mapOf(fixedId to partial), unpaidOrder())).getMerchant(fixedId)!!
        // matched by value, not by text: "10.00" is the $10 card
        assertEquals(mapOf(10.0 to 3, 25.0 to 0, 50.0 to 0, 100.0 to 0), details.quantity)
    }

    @Test
    fun `one card per order at launch`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed, rangeId to range), unpaidOrder())
        val repo = repository(api)
        for (cart in listOf(GiftCardShoppingCart(10.0, 2), GiftCardShoppingCart(10.0, 3))) {
            val refused = runCatching { repo.orderGiftcard("DASH", "USD", cart, fixedId) }
            assertTrue(refused.exceptionOrNull() is IllegalArgumentException)
        }
        val twoAmounts = GiftCardShoppingCart(10.0, 1).apply { add(GiftCardOrderItem(25.0, 1)) }
        assertTrue(
            runCatching { repo.orderGiftcard("DASH", "USD", twoAmounts, fixedId) }
                .exceptionOrNull() is IllegalArgumentException
        )
        assertTrue(
            runCatching { repo.orderGiftcard("DASH", "USD", GiftCardShoppingCart(5.0, 2), rangeId) }
                .exceptionOrNull() is IllegalArgumentException
        )
        // nothing reached CardsRelay
        assertTrue(api.requests.isEmpty())
    }

    @Test
    fun `an order is checked against the live details it is placed from`() = runTest {
        val live = mutableMapOf(fixedId to fixed, rangeId to range)
        val api = FakeApi(live, unpaidOrder())
        val repo = repository(api)
        suspend fun refused(cart: GiftCardShoppingCart, id: String) =
            runCatching { repo.orderGiftcard("DASH", "USD", cart, id) }.exceptionOrNull() is IllegalArgumentException

        // the cart holds $25 from an earlier read; the read now finds it sold out
        live[fixedId] = fixed.copy(stock = mapOf("10" to 3, "25" to 0))
        repo.getMerchant(fixedId)
        assertTrue(refused(GiftCardShoppingCart(25.0, 1), fixedId))
        // an amount no longer listed
        assertTrue(refused(GiftCardShoppingCart(30.0, 1), fixedId))
        // outside the range
        repo.getMerchant(rangeId)
        assertTrue(refused(GiftCardShoppingCart(4.99, 1), rangeId))
        assertTrue(refused(GiftCardShoppingCart(200.01, 1), rangeId))
        // a merchant disabled since
        live[fixedId] = fixed.copy(enabled = false)
        repo.getMerchant(fixedId)
        assertTrue(refused(GiftCardShoppingCart(10.0, 1), fixedId))
        // nothing reached CardsRelay
        assertTrue(api.requests.isEmpty())

        // what the live details still sell is ordered
        live[fixedId] = fixed
        repo.getMerchant(fixedId)
        repo.orderGiftcard("DASH", "USD", GiftCardShoppingCart(10.0, 1), fixedId)
        repo.orderGiftcard("DASH", "USD", GiftCardShoppingCart(200.0, 1), rangeId)
        assertEquals(2, api.requests.size)
    }

    @Test
    fun `a premium card's saving is negative, for the denomination or the band`() = runTest {
        // Mock Premium: $10 priced at $10.92
        val premiumFixed = fixed.copy(savingsPercentage = -920, savingsByDenomination = mapOf("10" to -920))
        val premiumRange = range.copy(
            savingsPercentage = -920,
            savingsByRange = listOf(CardsRelaySavingsBand("5", "200", -920))
        )
        val repo = repository(FakeApi(mapOf(fixedId to premiumFixed, rangeId to premiumRange), unpaidOrder()))
        repo.getMerchant(fixedId)
        repo.getMerchant(rangeId)
        assertEquals(-0.092, repo.getGiftCardDiscount(fixedId, 10.0), 1e-9)
        assertEquals(-0.092, repo.getGiftCardDiscount(rangeId, 12.34), 1e-9)
    }

    @Test
    fun `a range amount takes its band's saving, cents included`() = runTest {
        val repo = repository(FakeApi(mapOf(rangeId to range), unpaidOrder()))
        repo.getMerchant(rangeId)
        assertEquals(0.0071, repo.getGiftCardDiscount(rangeId, 53.74), 1e-9)
        assertEquals(0.0070, repo.getGiftCardDiscount(rangeId, 53.76), 1e-9)
        assertEquals(0.0070, repo.getGiftCardDiscount(rangeId, 200.0), 1e-9)
    }

    @Test
    fun `range merchant is stored as min-max`() = runTest {
        val details = repository(FakeApi(mapOf(rangeId to range), unpaidOrder())).getMerchant(rangeId)!!
        assertEquals(DenominationType.MinMax.value, details.denominationsType)
        assertEquals(5.0, details.minimumCardPurchase, 0.0)
        assertEquals(200.0, details.maximumCardPurchase, 0.0)
    }

    @Test
    fun `discount comes from the denomination or the band for the amount`() = runTest {
        val repo = repository(FakeApi(mapOf(fixedId to fixed, rangeId to range), unpaidOrder()))
        repo.getMerchant(fixedId)
        repo.getMerchant(rangeId)
        assertEquals(0.0072, repo.getGiftCardDiscount(fixedId, 25.0), 1e-9)
        assertEquals(0.0071, repo.getGiftCardDiscount(rangeId, 5.0), 1e-9)
        assertEquals(0.0070, repo.getGiftCardDiscount(rangeId, 100.0), 1e-9)
        // sold out: no entry in savingsByDenomination, falls back to the lowest saving
        assertEquals(0.0070, repo.getGiftCardDiscount(fixedId, 50.0), 1e-9)
    }

    @Test
    fun `fixed order sends items, range order sends fiatAmount, both with the refund address`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed, rangeId to range), unpaidOrder())
        val repo = repository(api)

        val cards = repo.orderGiftcard("DASH", "USD", GiftCardShoppingCart(25.0, 1), fixedId)
        assertEquals(1, cards.size)
        assertEquals("25.00", cards.first().fiatAmount)
        val (key, fixedRequest) = api.requests[0]
        assertTrue(key.isNotBlank())
        assertEquals("25", fixedRequest.items!!.single().denomination)
        assertEquals(1, fixedRequest.items!!.single().quantity)
        assertNull(fixedRequest.fiatAmount)
        assertEquals(refundAddress, fixedRequest.refundAddress)

        repo.orderGiftcard("DASH", "USD", GiftCardShoppingCart(5.0, 1), rangeId)
        val (secondKey, rangeRequest) = api.requests[1]
        assertTrue(secondKey != key)
        assertEquals("5.00", rangeRequest.fiatAmount)
        assertNull(rangeRequest.items)
    }

    @Test
    fun `fulfilled order maps one card per entry`() = runTest {
        val order = unpaidOrder().copy(
            status = "fulfilled",
            cards = listOf(CardsRelayCard("pin", "MOCK-1", "4821"), CardsRelayCard("pin", "MOCK-2", "9034"))
        )
        val cards = repository(FakeApi(emptyMap(), order)).getGiftCard(checkNotNull(order.id))
        assertEquals(listOf("MOCK-1", "MOCK-2"), cards.map { it.cardNumber })
        assertEquals(listOf("4821", "9034"), cards.map { it.cardPin })
        assertTrue(cards.all { it.status == GiftCardStatus.FULFILLED })
    }

    @Test
    fun `barcode comes from barcodeValue and barcodeFormat, never barcodeUrl`() = runTest {
        val order = unpaidOrder().copy(
            status = "fulfilled",
            cards = listOf(
                CardsRelayCard(
                    redeemType = "barcode",
                    number = "TEST-7F77-6584-D002",
                    pin = "2353",
                    barcodeUrl = "https://api-staging1.cardsrelay.com/test-assets/barcode.png",
                    barcodeValue = "1234567890123456",
                    barcodeFormat = "code128"
                ),
                CardsRelayCard(
                    redeemType = "number",
                    number = "TEST-2",
                    barcodeValue = "9876",
                    barcodeFormat = "aztec"
                ),
                CardsRelayCard(redeemType = "number", number = "TEST-3")
            )
        )
        val cards = repository(FakeApi(emptyMap(), order)).getGiftCard(checkNotNull(order.id))
        assertNull(cards[0].barcodeUrl)
        assertEquals("1234567890123456", cards[0].barcodeContent)
        assertEquals(BarcodeFormat.CODE_128, cards[0].barcodeFormat)
        // a format the wallet cannot draw: the value is kept, to be shown as text
        assertEquals("9876", cards[1].barcodeContent)
        assertNull(cards[1].barcodeFormat)
        assertNull(cards[2].barcodeContent)
    }

    @Test
    fun `order discount comes from savings, else percentDiscount`() = runTest {
        val api = FakeApi(emptyMap(), unpaidOrder().copy(percentDiscount = "0.8", savings = 80))
        val repo = repository(api)
        assertEquals("0.80", repo.getGiftCard("x").single().percentDiscount)
        api.order = unpaidOrder().copy(percentDiscount = "0.7", savings = null)
        assertEquals("0.7", repo.getGiftCard("x").single().percentDiscount)
    }

    @Test
    fun `partially refunded order keeps its issued cards and the refund status`() = runTest {
        val api = FakeApi(
            emptyMap(),
            unpaidOrder().copy(
                status = "fulfilled",
                cards = listOf(CardsRelayCard("number", "TEST-1")),
                partialRefund = CardsRelayPartialRefund(cardsRefunded = 2, status = "REFUND_PENDING")
            )
        )
        val card = repository(api).getGiftCard("x").single()
        assertEquals(GiftCardStatus.FULFILLED, card.status)
        assertEquals("TEST-1", card.cardNumber)
        assertEquals(2, card.partialRefundCards)
        assertEquals("REFUND_PENDING", card.partialRefundStatus)
    }

    @Test
    fun `rejected order carries its reason and refund, unknown status reads as paid`() = runTest {
        val api = FakeApi(emptyMap(), unpaidOrder().copy(status = "rejected", reason = "REFUND_PENDING"))
        val repo = repository(api)
        repo.getGiftCard("x").single().let {
            assertEquals(GiftCardStatus.REJECTED, it.status)
            assertEquals("REFUND_PENDING", it.rejectionReason)
            assertNull(it.refundTxId)
        }

        api.order = unpaidOrder().copy(
            status = "rejected",
            reason = "REFUNDED",
            refund = CardsRelayRefund("3f2a", "0.4999", refundAddress, "2026-12-01T10:00:00Z")
        )
        assertEquals("3f2a", repo.getGiftCard("x").single().refundTxId)

        api.order = unpaidOrder().copy(status = "under_review")
        assertEquals(GiftCardStatus.PAID, repo.getGiftCard("x").single().status)
    }

    private fun cardsRelayError(status: Int, body: String) =
        CTXSpendException("CardsRelay error $status POST /gift-cards", ServiceName.CardsRelay, status, body)

    private suspend fun failureOf(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: Exception) {
        e
    }

    private fun tenDollarCart() = GiftCardShoppingCart(listOf(GiftCardOrderItem(10.0, 1)))

    @Test
    fun `an order with no answer is retried with the same key and refund address`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        api.orderFailures.add(SocketTimeoutException("timeout"))
        val repo = repository(api)
        repo.getMerchant(fixedId)

        val cards = repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId)

        assertEquals("1551abb9-2ab8-4ced-979c-96c3e84a37e1", cards.single().id)
        assertEquals(2, api.requests.size)
        assertEquals(1, api.requests.map { it.first }.distinct().size)
        assertEquals(listOf(refundAddress, refundAddress), api.requests.map { it.second.refundAddress })
    }

    @Test
    fun `an order reserves one refund address and ties it to its id`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        api.orderFailures.add(SocketTimeoutException("timeout"))

        repository(api).orderGiftcard("DASH", "USD", tenDollarCart(), fixedId)

        val key = api.requests.map { it.first }.distinct().single()
        verify(exactly = 1) { walletData.reserveRefundAddressString(key) }
        verify(exactly = 1) { walletData.assignRefundAddress(key, unpaidOrder().id!!) }
        verify(exactly = 0) { walletData.cancelRefundAddress(any()) }
        verify(exactly = 0) { walletData.releaseRefundAddress(any(), any()) }
    }

    @Test
    fun `the refund address is freed only when the order delivered all its cards`() = runTest {
        val card = CardsRelayCard(number = "1", pin = "2")
        val delivered = unpaidOrder().copy(status = "fulfilled", cards = listOf(card))
        val api = FakeApi(emptyMap(), unpaidOrder())
        val repo = repository(api)

        listOf(
            unpaidOrder(),
            unpaidOrder().copy(status = "paid"),
            unpaidOrder().copy(status = "fulfilled"),
            unpaidOrder().copy(status = "rejected", reason = "REFUND_PENDING"),
            unpaidOrder().copy(status = "rejected", reason = "QUOTE_EXPIRED"),
            delivered.copy(partialRefund = CardsRelayPartialRefund(1, "REFUND_PENDING"))
        ).forEach {
            api.order = it
            repo.getGiftCard("x")
            repo.getGiftCardByTxId("y")
        }
        verify(exactly = 0) { walletData.releaseRefundAddress(any(), any()) }
        // each may still be refunded: the address is kept for the order, also after a reinstall
        verify(exactly = 12) { walletData.holdRefundAddress(refundAddress, delivered.id!!) }

        // an ID that names no transaction proves no refund, and a real one is checked against the chain by the wallet
        listOf("", "3f2a", "ab".repeat(32)).forEach {
            api.order = unpaidOrder().copy(status = "rejected", reason = "REFUNDED", refund = CardsRelayRefund(it))
            repo.getGiftCard("x")
        }
        verify(exactly = 15) { walletData.holdRefundAddress(refundAddress, delivered.id!!) }

        api.order = delivered
        repo.getGiftCard("x")
        verify(exactly = 1) { walletData.releaseRefundAddress(refundAddress, delivered.id!!) }
    }

    /** Whether the address was given back after an order that failed with [failures], in turn. */
    private suspend fun addressIsFreedAfter(vararg failures: IOException): Boolean {
        clearMocks(walletData, answers = false)
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        api.orderFailures.addAll(failures)
        assertNotNull(failureOf { repository(api).orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) })
        val cancelled = mutableListOf<String>()
        verify(atLeast = 0) { walletData.cancelRefundAddress(capture(cancelled)) }
        verify(exactly = 0) { walletData.assignRefundAddress(any(), any()) }
        return cancelled == listOf(api.requests.first().first)
    }

    @Test
    fun `a refused order gives its refund address back, one that may exist keeps it`() = runTest {
        val refused = cardsRelayError(403, """{"code":"ORDER_REFUSED","message":"x"}""")
        val inProgress = cardsRelayError(409, """{"code":"REQUEST_IN_PROGRESS","message":"x","retryAfter":1}""")
        val lost = SocketTimeoutException("timeout")

        assertTrue(addressIsFreedAfter(refused))

        assertFalse("the first try may have created it", addressIsFreedAfter(lost, refused))
        assertFalse(addressIsFreedAfter(inProgress, refused))
        assertFalse(addressIsFreedAfter(lost, lost, lost))
        assertFalse(addressIsFreedAfter(inProgress, inProgress, inProgress))
        assertFalse(addressIsFreedAfter(cardsRelayError(503, """{"code":"UNAVAILABLE","message":"x"}""")))
        assertFalse(addressIsFreedAfter(cardsRelayError(409, """{"code":"IDEMPOTENCY_CONFLICT","message":"x"}""")))
        assertFalse(addressIsFreedAfter(cardsRelayError(403, "<html>blocked</html>")))
    }

    @Test
    fun `an order whose refund address was not saved is not offered for payment`() = runTest {
        every { walletData.assignRefundAddress(any(), any()) } returns false
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())

        assertNotNull(failureOf { repository(api).orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) })
        verify(exactly = 0) { walletData.cancelRefundAddress(any()) }
    }

    @Test
    fun `no order is sent without a refund address`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        every { walletData.reserveRefundAddressString(any()) } throws ReceiveAddressUnavailableException("x")

        assertNotNull(failureOf { repository(api).orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) })

        assertTrue(api.requests.isEmpty())
    }

    @Test
    fun `REQUEST_IN_PROGRESS is retried with the same key`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        api.orderFailures.add(cardsRelayError(409, """{"code":"REQUEST_IN_PROGRESS","message":"x","retryAfter":2}"""))
        val repo = repository(api)
        repo.getMerchant(fixedId)

        repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId)

        assertEquals(2, api.requests.size)
        assertEquals(api.requests[0].first, api.requests[1].first)
        assertEquals(api.requests[0].second, api.requests[1].second)
    }

    @Test
    fun `a refusal is not retried`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        val refused = cardsRelayError(403, """{"code":"ORDER_REFUSED","message":"x"}""")
        api.orderFailures.add(refused)
        val repo = repository(api)
        repo.getMerchant(fixedId)

        val thrown = failureOf { repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) }

        assertSame(refused, thrown)
        assertEquals(1, api.requests.size)
    }

    @Test
    fun `retries stop after the limit and the last failure is thrown`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        repeat(CardsRelayRepository.MAX_ORDER_RETRIES + 1) { api.orderFailures.add(IOException("reset $it")) }
        val repo = repository(api)
        repo.getMerchant(fixedId)

        val thrown = failureOf { repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) }

        assertEquals("reset ${CardsRelayRepository.MAX_ORDER_RETRIES}", thrown?.message)
        assertEquals(CardsRelayRepository.MAX_ORDER_RETRIES + 1, api.requests.size)
        assertEquals(1, api.requests.map { it.first }.distinct().size)
    }

    @Test
    fun `a new purchase gets a new key`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        val repo = repository(api)
        repo.getMerchant(fixedId)

        repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId)
        repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId)

        assertEquals(2, api.requests.map { it.first }.distinct().size)
    }

    @Test
    fun `the refund amount is kept when the refund object has one`() = runTest {
        val api = FakeApi(
            emptyMap(),
            unpaidOrder().copy(
                status = "rejected",
                reason = "REFUNDED",
                refund = CardsRelayRefund("3f2a", "0.4999", refundAddress, "2026-12-01T10:00:00Z")
            )
        )
        val repo = repository(api)
        assertEquals("0.4999", repo.getGiftCard("x").single().refundCryptoAmount)

        api.order = unpaidOrder().copy(status = "rejected", reason = "REFUNDED")
        assertNull(repo.getGiftCard("x").single().refundCryptoAmount)
    }

    @Test
    fun `a retryAfter longer than the client waits is not cut short`() = runTest {
        val api = FakeApi(mapOf(fixedId to fixed), unpaidOrder())
        val inProgress = cardsRelayError(409, """{"code":"REQUEST_IN_PROGRESS","message":"x","retryAfter":30}""")
        api.orderFailures.add(inProgress)
        val repo = repository(api)
        repo.getMerchant(fixedId)

        val thrown = failureOf { repo.orderGiftcard("DASH", "USD", tenDollarCart(), fixedId) }

        assertSame(inProgress, thrown)
        assertEquals(1, api.requests.size)
    }
}
