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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayCard
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.DenominationType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.LoginRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.VerifyEmailRequest
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.interceptor.ErrorHandlingInterceptor
import org.dash.wallet.features.exploredash.network.interceptor.HeadersInterceptor
import org.dash.wallet.features.exploredash.network.service.cardsrelay.CardsRelayApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayApiError
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderError
import org.dash.wallet.features.exploredash.repository.CardsRelayRepository
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardShoppingCart
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Parses the example bodies of the CardsRelay client API guide through the real Retrofit/Gson stack,
 * the CardsRelay headers and the error interceptor. The bodies are the 1 Dec 2026 guide's (the one
 * MO-1197 names) as updated by the 10 Dec guide: `TEST-` card numbers, `savings`, `partialRefund`,
 * `barcodeValue` and `barcodeFormat`.
 */
class CardsRelayApiParsingTest {
    private val refundAddress = "yXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX"
    private val fixedId = "6f1c0a52-3d1b-4c1e-9a77-0c2f4f6d9e11-fixed"
    private val rangeId = "6f1c0a52-3d1b-4c1e-9a77-0c2f4f6d9e11-range"
    private val orderId = "0b8f4a52-1c7e-4e0a-9c6e-3a1d0f5b7e20"

    /** Answers each request with the canned response for its method and path, and records it. */
    private class FakeServer : Interceptor {
        val routes = mutableMapOf<String, Pair<Int, String>>()
        val requests = mutableListOf<Request>()

        fun on(methodAndPath: String, code: Int, body: String) {
            routes[methodAndPath] = code to body
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests.add(request)
            val (code, body) = routes["${request.method} ${request.url.encodedPath}"] ?: (404 to "")
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private val server = FakeServer()

    private val config = mockk<CardsRelayConfig>(relaxed = true) {
        coEvery { getSecuredData(any()) } returns "access-token"
    }

    private val api: CardsRelayApi = Retrofit.Builder()
        .baseUrl(CardsRelayConstants.DEV_BASE_URL)
        .client(
            OkHttpClient.Builder()
                .addInterceptor(HeadersInterceptor(config, true, CardsRelayConstants.CLIENT_ID))
                .addInterceptor(ErrorHandlingInterceptor(ServiceName.CardsRelay))
                .addInterceptor(server)
                .build()
        )
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(CardsRelayApi::class.java)

    private val repository = CardsRelayRepository(
        api,
        config,
        mockk<TokenAuthenticator>(),
        mockk<WalletDataProvider>(relaxed = true) {
            every { reserveRefundAddressString(any()) } returns refundAddress
            every { assignRefundAddress(any(), any()) } returns true
        }
    )

    private val fixedMerchant = """
        {
            "id": "$fixedId",
            "enabled": true,
            "denominationsType": "fixed",
            "denominations": ["10", "25", "50", "100"],
            "savingsPercentage": 500,
            "savingsByDenomination": { "10": 500, "25": 500, "100": 450 },
            "redeemType": "number",
            "stock": { "10": 3, "25": 2, "50": 0, "100": 3 }
        }
    """.trimIndent()

    private val rangeMerchant = """
        {
            "id": "$rangeId",
            "enabled": true,
            "denominationsType": "range",
            "denominations": ["5", "200"],
            "savingsPercentage": 400,
            "savingsByRange": [
              { "min": "5", "max": "52.5", "bps": 500 },
              { "min": "52.5", "max": "200", "bps": 400 }
            ],
            "redeemType": "url"
        }
    """.trimIndent()

    /** The create response; [savings] is the 10 Dec addition. */
    private val unpaidOrder = """
        {
            "id": "$orderId",
            "status": "unpaid",
            "paymentCryptoAmount": "1.2345",
            "paymentCryptoCurrency": "DASH",
            "paymentFiatAmount": "47.50",
            "paymentFiatCurrency": "USD",
            "rate": "38.4615",
            "percentDiscount": "5.0",
            "savings": 500,
            "paymentUrls": { "DASH.DASH": "dash:$refundAddress?amount=1.2345" },
            "expiresAt": "2026-11-18T15:30:00Z",
            "refundAddress": "$refundAddress"
        }
    """.trimIndent()

    private val fulfilledOrder = """
        {
            "id": "$orderId",
            "status": "fulfilled",
            "paymentFiatAmount": "47.50",
            "paymentFiatCurrency": "USD",
            "refundAddress": "$refundAddress",
            "cards": [
               { "redeemType": "pin", "number": "TEST-6A3A-36D8-F87E", "pin": "4821" },
               { "redeemType": "pin", "number": "TEST-0C51-9B2E-44D7", "pin": "9034" }
            ],
            "redeemType": "pin",
            "number": "TEST-6A3A-36D8-F87E",
            "pin": "4821"
        }
    """.trimIndent()

    private fun rejected(reason: String, extra: String = "") = """
        { "id": "$orderId", "status": "rejected", "reason": "$reason", "refundAddress": "$refundAddress"$extra }
    """.trimIndent()

    private val refund = """
        "refund": {
            "txId": "3f2a0000000000000000000000000000000000000000000000000000000c9d1",
            "cryptoAmount": "0.4999",
            "address": "$refundAddress",
            "sentAt": "2026-12-01T10:00:00Z"
        }
    """.trimIndent()

    private fun order(body: String): List<GiftCardInfo> {
        server.on("GET /gift-cards/$orderId", 200, body)
        return kotlinx.coroutines.runBlocking { repository.getGiftCard(orderId) }
    }

    private fun Request.bodyText(): String = Buffer().also { body?.writeTo(it) }.readUtf8()

    private suspend fun errorOf(block: suspend () -> Unit): CTXSpendException {
        try {
            block()
        } catch (e: CTXSpendException) {
            return e
        }
        fail("expected a CTXSpendException")
        throw IllegalStateException()
    }

    // --- success bodies ---

    @Test
    fun `every request carries the client id`() = runTest {
        server.on("GET /merchants/$fixedId", 200, fixedMerchant)
        repository.getMerchant(fixedId)
        assertEquals(CardsRelayConstants.CLIENT_ID, server.requests.single().header("X-Client-Id"))
        assertEquals("Bearer access-token", server.requests.single().header("Authorization"))
    }

    @Test
    fun `login and verify-email bodies`() = runTest {
        server.on("POST /login", 202, """{ "expiresIn": 600 }""")
        assertTrue(api.login(LoginRequest(email = "user@example.com")).isSuccessful)

        server.on("POST /verify-email", 200, """{ "accessToken": "access-1", "refreshToken": "refresh-1" }""")
        val tokens = api.verifyEmail(VerifyEmailRequest(email = "user@example.com", code = "042917"))
        assertEquals("access-1", tokens?.accessToken)
        assertEquals("refresh-1", tokens?.refreshToken)
    }

    @Test
    fun `fixed merchant detail`() = runTest {
        server.on("GET /merchants/$fixedId", 200, fixedMerchant)
        val details = checkNotNull(repository.getMerchant(fixedId))
        assertEquals(fixedId, details.id)
        assertTrue(details.enabled)
        assertEquals(DenominationType.Fixed.value, details.denominationsType)
        assertEquals(listOf(10.0, 25.0, 50.0, 100.0), details.denominations)
        assertEquals(0, details.quantity[50.0])
        assertEquals(0.045, repository.getGiftCardDiscount(fixedId, 100.0), 1e-9)
    }

    @Test
    fun `range merchant detail`() = runTest {
        server.on("GET /merchants/$rangeId", 200, rangeMerchant)
        val details = checkNotNull(repository.getMerchant(rangeId))
        assertEquals(DenominationType.MinMax.value, details.denominationsType)
        assertEquals(listOf(5.0, 200.0), details.denominations)
        assertEquals("url", details.redeemType)
        assertEquals(0.05, repository.getGiftCardDiscount(rangeId, 20.0), 1e-9)
        assertEquals(0.04, repository.getGiftCardDiscount(rangeId, 100.0), 1e-9)
    }

    @Test
    fun `null list items and map values are skipped, not dereferenced`() = runTest {
        val range = """
            { "id": "$rangeId", "enabled": true, "denominationsType": "range", "denominations": ["5", "200"],
              "savingsPercentage": 400, "savingsByRange": [ null, { "min": "5", "max": "200", "bps": 500 } ] }
        """.trimIndent()
        server.on("GET /merchants/$rangeId", 200, range)
        checkNotNull(repository.getMerchant(rangeId))
        assertEquals(0.05, repository.getGiftCardDiscount(rangeId, 20.0), 1e-9)

        val fixed = """
            { "id": "$fixedId", "enabled": true, "denominationsType": "fixed", "denominations": ["10", "25"],
              "savingsPercentage": 300, "savingsByDenomination": { "10": null, "25": 500 },
              "stock": { "10": null, "25": 2 } }
        """.trimIndent()
        server.on("GET /merchants/$fixedId", 200, fixed)
        val details = checkNotNull(repository.getMerchant(fixedId))
        // a null count reads as sold out, not as unlimited
        assertEquals(mapOf(10.0 to 0, 25.0 to 2), details.quantity)
        assertEquals(0.03, repository.getGiftCardDiscount(fixedId, 10.0), 1e-9)
        assertEquals(0.05, repository.getGiftCardDiscount(fixedId, 25.0), 1e-9)
    }

    @Test
    fun `a band list with nothing usable falls back to the lowest saving`() = runTest {
        val range = """
            { "id": "$rangeId", "enabled": true, "denominationsType": "range", "denominations": ["5", "200"],
              "savingsPercentage": 400, "savingsByRange": [ null, { "min": null, "max": "200", "bps": 900 } ] }
        """.trimIndent()
        server.on("GET /merchants/$rangeId", 200, range)
        checkNotNull(repository.getMerchant(rangeId))
        assertEquals(0.04, repository.getGiftCardDiscount(rangeId, 20.0), 1e-9)
    }

    @Test
    fun `create order sends the idempotency key and refund address, parses the response`() = runTest {
        server.on("GET /merchants/$fixedId", 200, fixedMerchant)
        server.on("POST /gift-cards", 200, unpaidOrder)
        val cart = GiftCardShoppingCart(25.0, 1)

        val cards = repository.orderGiftcard("DASH", "USD", cart, fixedId)

        val post = server.requests.last()
        assertFalse(post.header("Idempotency-Key").isNullOrBlank())
        assertEquals("Bearer access-token", post.header("Authorization"))
        val body = post.bodyText()
        assertTrue(body, body.contains("\"refundAddress\":\"$refundAddress\""))
        assertTrue(body, body.contains("\"denomination\":\"25\""))
        assertTrue(body, body.contains("\"quantity\":1"))
        assertEquals(1, cards.size)
        cards.forEach {
            assertEquals(orderId, it.id)
            assertEquals(GiftCardStatus.UNPAID, it.status)
            assertEquals("1.2345", it.cryptoAmount)
            assertEquals("5.00", it.percentDiscount)
            assertEquals("dash:$refundAddress?amount=1.2345", it.paymentUrls?.get("DASH.DASH"))
        }
    }

    @Test
    fun `fulfilled order reads the cards list, not the top-level copy`() {
        val cards = order(fulfilledOrder)
        assertEquals(listOf("TEST-6A3A-36D8-F87E", "TEST-0C51-9B2E-44D7"), cards.map { it.cardNumber })
        assertEquals(listOf("4821", "9034"), cards.map { it.cardPin })
        assertTrue(cards.all { it.status == GiftCardStatus.FULFILLED })
    }

    @Test
    fun `each rejection reason is kept`() {
        listOf("QUOTE_EXPIRED", "UNDERPAID", "CANCELLED", "REFUND_PENDING").forEach { reason ->
            val card = order(rejected(reason)).single()
            assertEquals(GiftCardStatus.REJECTED, card.status)
            assertEquals(reason, card.rejectionReason)
            assertNull(card.refundTxId)
        }
    }

    @Test
    fun `refunded order with and without the refund object`() {
        val withRefund = order(rejected("REFUNDED", ",\n$refund")).single()
        assertEquals("REFUNDED", withRefund.rejectionReason)
        assertEquals("3f2a0000000000000000000000000000000000000000000000000000000c9d1", withRefund.refundTxId)

        val withoutRefund = order(rejected("REFUNDED")).single()
        assertEquals("REFUNDED", withoutRefund.rejectionReason)
        assertNull(withoutRefund.refundTxId)
    }

    @Test
    fun `the refund object parses all four fields`() = runTest {
        server.on("GET /gift-cards/$orderId", 200, rejected("REFUNDED", ",\n$refund"))
        val parsed = api.getOrder(orderId)
        assertEquals(refundAddress, parsed.refundAddress)
        assertEquals("0.4999", parsed.refund?.cryptoAmount)
        assertEquals(refundAddress, parsed.refund?.address)
        assertEquals("2026-12-01T10:00:00Z", parsed.refund?.sentAt)
    }

    @Test
    fun `unknown status and reason do not fail parsing`() {
        val card = order("""{ "id": "$orderId", "status": "under_review", "reason": "SOMETHING_NEW" }""").single()
        assertEquals(GiftCardStatus.PAID, card.status)
        assertEquals("SOMETHING_NEW", card.rejectionReason)
    }

    @Test
    fun `a missing status reads as paid`() {
        assertEquals(GiftCardStatus.PAID, order("""{ "id": "$orderId" }""").single().status)
    }

    @Test
    fun `an order body without an id is refused, not shown`() = runTest {
        server.on("GET /gift-cards/$orderId", 200, """{ "status": "fulfilled" }""")
        val ex = errorOf { repository.getGiftCard(orderId) }
        assertEquals(ServiceName.CardsRelay, ex.serviceName)
    }

    @Test
    fun `partially refunded order (10 Dec guide)`() {
        val cards = order(
            """
            {
                "id": "$orderId",
                "status": "fulfilled",
                "cards": [ { "redeemType": "number", "number": "TEST-6A3A-36D8-F87E" } ],
                "partialRefund": {
                    "cardsRefunded": 1,
                    "status": "REFUNDED",
                    "txId": "3f2a",
                    "cryptoAmount": "0.1499",
                    "address": "$refundAddress",
                    "sentAt": "2026-12-05T10:00:00Z"
                }
            }
            """.trimIndent()
        )
        assertEquals("TEST-6A3A-36D8-F87E", cards.single().cardNumber)
        assertEquals(1, cards.single().partialRefundCards)
        assertEquals("REFUNDED", cards.single().partialRefundStatus)
        assertEquals("3f2a", cards.single().partialRefundTxId)
    }

    @Test
    fun `barcode card (10 Dec guide)`() {
        val card = order(
            """
            {
                "id": "$orderId",
                "status": "fulfilled",
                "cards": [ {
                    "redeemType": "barcode", "number": "TEST-331D-D567-EF02", "pin": "1234",
                    "barcodeValue": "9335797951192854", "barcodeFormat": "code128"
                } ]
            }
            """.trimIndent()
        ).single()
        assertEquals("9335797951192854", card.barcodeContent)
    }

    @Test
    fun `txid lookup returns the order body`() = runTest {
        val txid = "3f2a0000000000000000000000000000000000000000000000000000000c9d1"
        server.on("GET /gift-cards", 200, fulfilledOrder)
        val cards = repository.getGiftCardByTxId(txid)
        assertEquals(txid, server.requests.single().url.queryParameter("txid"))
        assertEquals(2, cards.size)
    }

    // --- error bodies ---

    @Test
    fun `error body with fields`() = runTest {
        server.on("GET /merchants/$fixedId", 200, fixedMerchant)
        server.on(
            "POST /gift-cards",
            422,
            """
            { "code": "AMOUNT_BELOW_LIMIT", "message": "Human readable, safe to log, not for display",
              "fields": { "fiatAmount": "1.00", "min": "5.00", "max": "200.00" } }
            """.trimIndent()
        )
        val ex = errorOf { repository.orderGiftcard("DASH", "USD", GiftCardShoppingCart(10.0, 1), fixedId) }
        val error = checkNotNull(CardsRelayApiError.of(ex))
        assertEquals(422, error.httpStatus)
        assertEquals("AMOUNT_BELOW_LIMIT", error.code)
        assertEquals("Human readable, safe to log, not for display", error.message)
        assertEquals(mapOf("fiatAmount" to "1.00", "min" to "5.00", "max" to "200.00"), error.fields)
        assertFalse(error.isAuthInvalid)
        assertFalse(error.isTemporary)
        assertNull(CardsRelayOrderError.of(ex, isSignedIn = true))
    }

    @Test
    fun `code invalid carries attempts left`() = runTest {
        server.on(
            "POST /verify-email",
            400,
            """{ "code": "CODE_INVALID", "message": "Wrong code", "attemptsLeft": 3 }"""
        )
        val error = checkNotNull(
            CardsRelayApiError.of(errorOf { api.verifyEmail(VerifyEmailRequest("user@example.com", "000000")) })
        )
        assertEquals(CardsRelayApiError.CODE_INVALID, error.code)
        assertEquals(3, error.attemptsLeft)
        assertNull(error.retryAfterSeconds)
    }

    @Test
    fun `rate limited carries retry after`() = runTest {
        server.on("POST /login", 429, """{ "code": "RATE_LIMITED", "message": "Too many codes", "retryAfter": 1800 }""")
        val error = checkNotNull(CardsRelayApiError.of(errorOf { api.login(LoginRequest(email = "user@example.com")) }))
        assertEquals(CardsRelayApiError.RATE_LIMITED, error.code)
        assertEquals(1800, error.retryAfterSeconds)
    }

    @Test
    fun `401 means sign in again only once the session is gone, 503 means try later`() = runTest {
        server.on("GET /merchants/$fixedId", 200, fixedMerchant)
        val cart = GiftCardShoppingCart(10.0, 1)

        server.on("POST /gift-cards", 401, """{ "code": "AUTH_INVALID", "message": "Token expired" }""")
        val auth = errorOf { repository.orderGiftcard("DASH", "USD", cart, fixedId) }
        assertTrue(checkNotNull(CardsRelayApiError.of(auth)).isAuthInvalid)
        assertFalse(checkNotNull(CardsRelayApiError.of(auth)).isTemporary)
        // the refresh dropped the session: sign in again; tokens still stored: the refresh only failed for now
        assertEquals(CardsRelayOrderError.SIGN_IN_AGAIN, CardsRelayOrderError.of(auth, isSignedIn = false))
        assertEquals(CardsRelayOrderError.TEMPORARILY_UNAVAILABLE, CardsRelayOrderError.of(auth, isSignedIn = true))

        server.on("POST /gift-cards", 503, """{ "code": "SERVICE_UNAVAILABLE", "message": "Checkout paused" }""")
        val down = errorOf { repository.orderGiftcard("DASH", "USD", cart, fixedId) }
        assertTrue(checkNotNull(CardsRelayApiError.of(down)).isTemporary)
        assertFalse(checkNotNull(CardsRelayApiError.of(down)).isAuthInvalid)
        assertEquals(CardsRelayOrderError.TEMPORARILY_UNAVAILABLE, CardsRelayOrderError.of(down, isSignedIn = true))
    }

    @Test
    fun `a 404 without a body is NOT_FOUND, and a non-JSON body parses to no code`() {
        assertEquals(CardsRelayApiError.NOT_FOUND, CardsRelayApiError.parse(404, "").code)
        assertEquals(CardsRelayApiError.NOT_FOUND, CardsRelayApiError.parse(404, "<html>Not Found</html>").code)
        val html = CardsRelayApiError.parse(502, "<html>Bad Gateway</html>")
        assertNull(html.code)
        assertTrue(html.fields.isEmpty())
        // a non-numeric hint is dropped, not a crash
        assertNull(
            CardsRelayApiError.parse(429, """{ "code": "RATE_LIMITED", "retryAfter": "soon" }""").retryAfterSeconds
        )
    }

    @Test
    fun `other providers' errors are not CardsRelay errors`() {
        val ctx = CTXSpendException("CTX error", ServiceName.CTXSpend, 401, """{ "code": "AUTH_INVALID" }""")
        assertNull(CardsRelayApiError.of(ctx))
    }

    // --- logging ---

    @Test
    fun `toString never shows card numbers, pins, links or addresses`() {
        val card = CardsRelayCard(
            redeemType = "url",
            number = "TEST-740B-466E-30B3",
            pin = "4821",
            barcodeValue = "9335797951192854",
            redeemUrl = "https://example.com/redeem/abc",
            redeemUrlChallenge = "8107"
        )
        val text = CardsRelayOrderResponse(
            id = orderId,
            status = "fulfilled",
            paymentUrls = mapOf("DASH.DASH" to "dash:$refundAddress?amount=1"),
            refundAddress = refundAddress,
            cards = listOf(card)
        ).toString() + card.toString()
        listOf("TEST-740B-466E-30B3", "4821", "9335797951192854", "example.com", "8107", refundAddress).forEach {
            assertFalse("$it leaked: $text", text.contains(it))
        }
        assertTrue(text.contains(orderId))
    }
}
