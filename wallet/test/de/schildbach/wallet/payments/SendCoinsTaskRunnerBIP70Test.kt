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
package de.schildbach.wallet.payments

import android.content.Context
import com.google.firebase.FirebaseApp
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.security.SecurityFunctions
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.service.platform.IdentityRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.dash.wallet.common.payments.bip70.Protos
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.payments.bip70.PaymentProtocol
import org.bitcoinj.wallet.SendRequest
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.WalletProtobufSerializer
import de.schildbach.wallet.data.PendingDirectPaymentConfig
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.NetworkStatus
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.PaymentRecoveryMetadata
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.SendEngineNotSyncedException
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import de.schildbach.wallet.util.toNeutralCoin

/**
 * Unit tests for SendCoinsTaskRunner BIP70/71/72 payment protocol functionality.
 *
 * These tests use MockWebServer to simulate a BIP70 payment server and verify
 * that the payment request fetching and parsing works correctly.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [29], manifest = Config.NONE)
class SendCoinsTaskRunnerBIP70Test {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var sendCoinsTaskRunner: SendCoinsTaskRunner

    // Mocks
    private lateinit var walletDataProvider: WalletData
    private lateinit var walletApplication: WalletApplication
    private lateinit var securityFunctions: SecurityFunctions
    private lateinit var packageInfoProvider: PackageInfoProvider
    private lateinit var analyticsService: AnalyticsService
    private lateinit var identityConfig: BlockchainIdentityConfig
    private lateinit var identityRepo: IdentityRepository
    private lateinit var platformRepo: PlatformRepo
    private lateinit var metadataProvider: TransactionMetadataProvider
    private lateinit var sdkL1SendService: de.schildbach.wallet.service.platform.sdk.SdkL1SendService
    private lateinit var l1SendProbeService: de.schildbach.wallet.service.platform.sdk.L1SendProbeService
    private lateinit var bridgedTransactionFactory: de.schildbach.wallet.service.platform.sdk.SdkBridgedTransactionFactory
    private lateinit var blockchainStateProvider: BlockchainStateProvider
    private lateinit var pendingPaymentConfig: PendingDirectPaymentConfig
    private lateinit var pendingPaymentVerifier: PendingDirectPaymentVerifier
    private lateinit var wallet: Wallet

    /** The payment paths' wipe barrier, shared with the verifier as in production. */
    private val fundingLock = FundingSelectionLock()

    /** The verifier's own wipe listener, captured so tearDown can stop its watches. */
    private val wipeListeners = mutableListOf<suspend () -> Unit>()

    private val networkParams: NetworkParameters = TestNet3Params.get()

    @Before
    fun setUp() {
        // Initialize MockWebServer
        mockWebServer = MockWebServer()
        mockWebServer.start()

        // Create mocks
        walletDataProvider = mockk(relaxed = true)
        walletApplication = mockk(relaxed = true)
        securityFunctions = mockk(relaxed = true)
        packageInfoProvider = mockk(relaxed = true)
        analyticsService = mockk(relaxed = true)
        identityConfig = mockk(relaxed = true)
        identityRepo = mockk(relaxed = true)
        platformRepo = mockk(relaxed = true)
        metadataProvider = mockk(relaxed = true)
        sdkL1SendService = mockk(relaxed = true)
        l1SendProbeService = mockk(relaxed = true)
        // No SDK row observed by default: the IS-lock rescue finds
        // nothing unless a test says otherwise.
        coEvery { l1SendProbeService.observedTxContext(any()) } returns null
        // The relaxed default for a String?-returning suspend fun is "",
        // which is not a decodable address — default to "no refund address"
        // (omitted refund_to); tests that exercise refund_to override this.
        coEvery { sdkL1SendService.refundAddressOrNull() } returns null
        // The relaxed default for a Long?-returning suspend fun is 0, which reads as "nothing is
        // sendable": every purchase screen built here would get a zero ceiling. Unknown instead.
        coEvery { sdkL1SendService.pooledMaxSendableDuffsOrNull() } returns null
        bridgedTransactionFactory = mockk(relaxed = true)
        // wallet = mockk(relaxed = true)

        // dashj requires a Context to be constructed before reading a wallet
        org.bitcoinj.core.Context.propagate(org.bitcoinj.core.Context.getOrCreate(networkParams))

        wallet = fixtureWallet

        // Setup default mock behaviors
        every { walletDataProvider.wallet } returns wallet
        // every { wallet.params } returns networkParams
        every { packageInfoProvider.httpUserAgent() } returns "DashWallet-Test/1.0"


        // Mock SecurityGuard.getInstance() and related security functions
        val mockSecurityGuard = mockk<SecurityGuard>(relaxed = true)
        mockkStatic(SecurityGuard::class)
        every { SecurityGuard.getInstance() } returns mockSecurityGuard
        every { mockSecurityGuard.retrievePassword() } returns "testPassword"
        every { securityFunctions.deriveKey(any(), any()) } returns mockk(relaxed = true)

        // No peers, no sync, nothing observed: the verifier never resolves a quarantined payment
        // on its own unless a test says otherwise.
        blockchainStateProvider = mockk(relaxed = true)
        every { blockchainStateProvider.getNetworkStatus() } returns NetworkStatus.DISCONNECTED
        coEvery { blockchainStateProvider.getState() } returns null
        pendingPaymentConfig = mockk(relaxed = true)
        coEvery { pendingPaymentConfig.getAllOrThrow() } returns emptyList()
        every { walletDataProvider.attachOnWalletWipedListener(any()) } answers { wipeListeners.add(firstArg()) }
        coEvery { sdkL1SendService.cutoverCommitted() } returns false
        // A readable state: the strict read agrees with whatever a test stubs for the lenient one.
        coEvery { sdkL1SendService.cutoverCommittedOrUnknown() } coAnswers { sdkL1SendService.cutoverCommitted() }
        // The routing decisions read the strict state; the tests set it through cutoverCommitted.
        coEvery { sdkL1SendService.cutoverCommittedOrThrow() } coAnswers { sdkL1SendService.cutoverCommitted() }
        // The real engine for broadcast/release/bridge, so those reach the mocked SDK services the
        // tests verify; observation answers from the mocked probe, with the engine treated as live.
        val sdkEngine = SdkPendingPaymentEngine(
            sdkL1SendService,
            mockk(relaxed = true),
            mockk(relaxed = true),
            bridgedTransactionFactory,
            mockk(relaxed = true)
        )
        val pendingPaymentEngine = object : PendingPaymentEngine by sdkEngine {
            override fun isObservationLive(): Boolean = true
            override suspend fun observation(txIdHex: String): EngineObservation =
                if (l1SendProbeService.observedTxContext(txIdHex) != null) {
                    EngineObservation.OBSERVED
                } else {
                    EngineObservation.ABSENT
                }
        }
        pendingPaymentVerifier = PendingDirectPaymentVerifier(
            walletDataProvider,
            walletApplication,
            blockchainStateProvider,
            metadataProvider,
            pendingPaymentConfig,
            pendingPaymentEngine,
            fundingLock
        ).apply { pollIntervalMs = 20L }

        // Create SendCoinsTaskRunner
        sendCoinsTaskRunner = spyk(
            SendCoinsTaskRunner(
                walletDataProvider,
                walletApplication,
                securityFunctions,
                packageInfoProvider,
                analyticsService,
                identityConfig,
                identityRepo,
                platformRepo,
                metadataProvider,
                // The BIP70 route is SDK-only (replace-then-delete policy);
                // the direct-pay tests program this named mock.
                sdkL1SendService,
                // Self-spend grace arming is exercised in
                // SendCoinsTaskRunnerSelfSpendGraceTest.
                mockk(relaxed = true),
                // Row-context reads drive the BIP70 IS-lock timeout
                // rescue; the rescue tests program this named mock.
                l1SendProbeService,
                // Phase 5d bridge factory: reached only under a committed
                // cutover — programmed by the post-cutover BIP70 tests.
                bridgedTransactionFactory,
                pendingPaymentVerifier,
                // the one lock the verifier holds: a single process-wide instance, as in production
                fundingSelection = fundingLock
            )
        )
        // don't wait the production 30 seconds for network evidence in tests
        sendCoinsTaskRunner.ambiguousSubmissionWaitMs = 500L

        coEvery { sendCoinsTaskRunner.logSendTxEvent(any()) } returns Unit

    }

    @After
    fun tearDown() {
        // Stop this test's watches: the verifier's scope outlives the test.
        runBlocking { wipeListeners.forEach { it() } }
        mockWebServer.shutdown()
        unmockkStatic(SecurityGuard::class)
        // The runner keeps finished test instances reachable; their mocks' recorded calls (each
        // poll of a watch) need not be.
        io.mockk.clearAllMocks()
    }

    /**
     * Creates a valid BIP70 PaymentRequest protobuf for testing.
     */
    private fun createPaymentRequest(
        address: Address,
        amount: Coin,
        memo: String = "Test payment",
        paymentUrl: String? = null
    ): ByteArray {
        val paymentDetails = Protos.PaymentDetails.newBuilder()
            .setNetwork(if (networkParams.id == NetworkParameters.ID_MAINNET) "main" else "test")
            .setTime(System.currentTimeMillis() / 1000)
            .setExpires((System.currentTimeMillis() / 1000) + 3600) // 1 hour from now
            .setMemo(memo)

        // Add output
        val output = Protos.Output.newBuilder()
            .setAmount(amount.value)
            .setScript(com.google.protobuf.ByteString.copyFrom(
                org.bitcoinj.script.ScriptBuilder.createOutputScript(address).program
            ))
            .build()
        paymentDetails.addOutputs(output)

        if (paymentUrl != null) {
            paymentDetails.setPaymentUrl(paymentUrl)
        }

        val paymentRequest = Protos.PaymentRequest.newBuilder()
            .setPaymentDetailsVersion(1)
            .setSerializedPaymentDetails(paymentDetails.build().toByteString())
            .build()

        return paymentRequest.toByteArray()
    }

    /**
     * Creates a BIP71 PaymentACK protobuf for testing.
     */
    private fun createPaymentAck(memo: String = "Payment received"): ByteArray {
        val payment = Protos.Payment.newBuilder()
            .setMemo("Test")
            .build()

        val paymentAck = Protos.PaymentACK.newBuilder()
            .setPayment(payment)
            .setMemo(memo)
            .build()

        return paymentAck.toByteArray()
    }

    @Test
    fun `fetchPaymentRequest returns valid PaymentIntent for BIP70 request`() = runTest {
        // Given: A mock BIP70 server
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.5")
        val testMemo = "Payment for Order #12345"
        val paymentUrl = mockWebServer.url("/payment").toString()

        val paymentRequestBytes = createPaymentRequest(
            address = testAddress,
            amount = testAmount,
            memo = testMemo,
            paymentUrl = paymentUrl
        )

        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_OK)
            .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
            .setBody(okio.Buffer().write(paymentRequestBytes))
        mockWebServer.enqueue(response)

        // Create base payment intent with payment request URL
        val basePaymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP70,
            null, // payeeName
            null, // payeeVerifiedBy
            null, // outputs
            null, // memo
            null, // paymentUrl
            null, // payeeData
            mockWebServer.url("/request").toString(), // paymentRequestUrl
            null, // paymentRequestHash
            null, // payeeUserId
            null  // payeeUsername
        )

        // When: Fetching the payment request
        val result = sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)

        // Then: The result should contain the correct payment details
        assertNotNull(result)
        assertTrue(result.hasAmount())
        assertEquals(testAmount.toNeutralCoin(), result.amount)
        assertEquals(testMemo, result.memo)
    }

    @Test
    fun `fetchPaymentRequest handles HTTP errors gracefully`() = runTest {
        // Given: A mock server returning an error
        val response = MockResponse()
            .setStatus("HTTP/1.1 500 failed for /request/private-order-token")
            .setBody("Internal Server Error")
        mockWebServer.enqueue(response)

        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val basePaymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP70,
            null, // payeeName
            null, // payeeVerifiedBy
            null, // outputs
            null, // memo
            null, // paymentUrl
            null, // payeeData
            mockWebServer.url("/request").toString(), // paymentRequestUrl
            null, // paymentRequestHash
            null, // payeeUserId
            null  // payeeUsername
        )

        // When/Then: Should throw an exception
        var exceptionThrown = false
        try {
            sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)
        } catch (e: Exception) {
            exceptionThrown = true
            // The reason phrase is the server's text and can repeat a private URL.
            assertEquals("HTTP error: 500", e.message)
        }
        assertTrue("Expected exception for HTTP error", exceptionThrown)
    }

    @Test
    fun `fetchPaymentRequest rejects expired payment requests`() = runTest {
        // Given: An expired payment request
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")

        // Create an expired payment request (expired 1 hour ago)
        val paymentDetails = Protos.PaymentDetails.newBuilder()
            .setNetwork("test")
            .setTime((System.currentTimeMillis() / 1000) - 7200) // 2 hours ago
            .setExpires((System.currentTimeMillis() / 1000) - 3600) // 1 hour ago (expired)
            .setMemo("Expired payment")

        val output = Protos.Output.newBuilder()
            .setAmount(testAmount.value)
            .setScript(com.google.protobuf.ByteString.copyFrom(
                org.bitcoinj.script.ScriptBuilder.createOutputScript(testAddress).program
            ))
            .build()
        paymentDetails.addOutputs(output)

        val paymentRequest = Protos.PaymentRequest.newBuilder()
            .setPaymentDetailsVersion(1)
            .setSerializedPaymentDetails(paymentDetails.build().toByteString())
            .build()

        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_OK)
            .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
            .setBody(okio.Buffer().write(paymentRequest.toByteArray()))
        mockWebServer.enqueue(response)

        val basePaymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP70,
            null, // payeeName
            null, // payeeVerifiedBy
            null, // outputs
            null, // memo
            null, // paymentUrl
            null, // payeeData
            mockWebServer.url("/request").toString(), // paymentRequestUrl
            null, // paymentRequestHash
            null, // payeeUserId
            null  // payeeUsername
        )

        // When/Then: The parser should throw an exception for expired payment requests
        var exceptionThrown = false
        try {
            sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)
        } catch (e: Exception) {
            exceptionThrown = true
            // The exception chain should contain PaymentProtocolException.Expired
            assertTrue(
                "Expected expired payment exception",
                e.message?.contains("expired", ignoreCase = true) == true ||
                    e.cause?.message?.contains("expired", ignoreCase = true) == true
            )
        }
        assertTrue("Expected exception for expired payment request", exceptionThrown)
    }

    @Test
    fun `fetchPaymentRequest includes correct HTTP headers`() = runTest {
        // Given: A mock server
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentRequestBytes = createPaymentRequest(testAddress, testAmount)

        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_OK)
            .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
            .setBody(okio.Buffer().write(paymentRequestBytes))
        mockWebServer.enqueue(response)

        val basePaymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP70,
            null, // payeeName
            null, // payeeVerifiedBy
            null, // outputs
            null, // memo
            null, // paymentUrl
            null, // payeeData
            mockWebServer.url("/request").toString(), // paymentRequestUrl
            null, // paymentRequestHash
            null, // payeeUserId
            null  // payeeUsername
        )

        // When: Fetching the payment request
        sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)

        // Then: Verify the request headers
        val request = mockWebServer.takeRequest()
        assertEquals("GET", request.method)
        assertEquals(PaymentProtocol.MIMETYPE_PAYMENTREQUEST, request.getHeader("Accept"))
        assertEquals("DashWallet-Test/1.0", request.getHeader("User-Agent"))
    }

    @Test
    fun `fetchPaymentRequest validates BIP72 trust check with matching outputs`() = runTest {
        // Given: A payment request that matches the base intent exactly
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")

        // Create payment request with same amount
        val paymentRequestBytes = createPaymentRequest(testAddress, testAmount)

        val response = MockResponse()
            .setResponseCode(HttpURLConnection.HTTP_OK)
            .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
            .setBody(okio.Buffer().write(paymentRequestBytes))
        mockWebServer.enqueue(response)

        // Base intent with matching outputs (BIP21 with payment request URL = BIP72)
        val outputs = arrayOf(
            PaymentIntent.Output(
                testAmount.toNeutralCoin(),
                org.bitcoinj.script.ScriptBuilder.createOutputScript(testAddress).program
            )
        )
        val basePaymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP21,
            null, null,
            outputs,
            null, null, null,
            mockWebServer.url("/request").toString(), // paymentRequestUrl
            null, null, null
        )

        // When: Fetching the payment request
        val result = sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)

        // Then: Should succeed with matching outputs
        assertNotNull(result)
        assertEquals(testAmount.toNeutralCoin(), result.amount)
    }

    @Test
    fun `fetchPaymentRequest handles null payment request URL`() = runTest {
        // Given: A payment intent without a payment request URL
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val basePaymentIntent = PaymentIntent.fromAddress(testAddress.toBase58(), null as String?)

        // When/Then: Should throw IllegalArgumentException
        var exceptionThrown = false
        try {
            sendCoinsTaskRunner.fetchPaymentRequest(basePaymentIntent)
        } catch (e: IllegalArgumentException) {
            exceptionThrown = true
            assertTrue(e.message?.contains("payment request URL") == true)
        }
        assertTrue("Expected exception for null payment request URL", exceptionThrown)
    }

    // ==================== payWithDashUrl Tests ====================

    @Test
    fun `payWithDashUrl parses BIP72 URI and fetches payment request`() = runTest {
        // Given: A BIP72 URI with payment request URL
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("2.0")
        val testMemo = "BIP72 Payment"
        val paymentUrl = mockWebServer.url("/payment").toString()

        val paymentRequestBytes = createPaymentRequest(
            address = testAddress,
            amount = testAmount,
            memo = testMemo,
            paymentUrl = paymentUrl
        )

        // Enqueue payment request response
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
                .setBody(okio.Buffer().write(paymentRequestBytes))
        )

        // Enqueue payment ACK response
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        // Create BIP72 URI (BIP21 with r= parameter)
        val requestUrl = mockWebServer.url("/request").toString()
        val bip72Uri = "dash:$testAddress?amount=2.0&r=$requestUrl"

        // When: Processing the BIP72 URI
        try {
            val tx = sendCoinsTaskRunner.payWithDashUrl(bip72Uri, "TestService")
            println(tx)
            // If we get here without exception, the request was processed
            // (though it may fail later due to wallet mocking limitations)
        } catch (e: Exception) {
            // Expected - wallet operations are mocked
            // Verify the payment request was fetched
            val request = mockWebServer.takeRequest()
            assertEquals("GET", request.method)
            assertTrue(request.path?.contains("/request") == true)
            e.printStackTrace()
        }
    }

    @Test
    fun `payWithDashUrl handles simple BIP21 URI without payment request`() = runTest {
        // Given: A simple BIP21 URI without payment request URL
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val bip21Uri = "dash:$testAddress?amount=1.5"

        // When: Processing the simple BIP21 URI
        try {
            sendCoinsTaskRunner.payWithDashUrl(bip21Uri, null)
            // Should not make HTTP requests for simple BIP21
        } catch (e: Exception) {
            // Expected - wallet operations are mocked
            // Verify no HTTP requests were made
            assertEquals(0, mockWebServer.requestCount)
        }
    }

    @Test
    fun `payWithDashUrl rejects invalid URI`() = runTest {
        // Given: An invalid URI
        val invalidUri = "not-a-valid-uri"

        // When/Then: Should throw an exception
        try {
            sendCoinsTaskRunner.payWithDashUrl(invalidUri, null)
            fail("Expected exception for invalid URI")
        } catch (e: Exception) {
            // Expected - invalid URI should throw
            assertNotNull(e)
        }
    }

    @Test
    fun `payWithDashUrl passes service name for metadata tracking`() = runTest {
        // Given: A BIP72 URI with a service name
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentUrl = mockWebServer.url("/payment").toString()

        val paymentRequestBytes = createPaymentRequest(
            address = testAddress,
            amount = testAmount,
            memo = "Service payment",
            paymentUrl = paymentUrl
        )

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
                .setBody(okio.Buffer().write(paymentRequestBytes))
        )

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        val requestUrl = mockWebServer.url("/request").toString()
        val bip72Uri = "dash:$testAddress?amount=1.0&r=$requestUrl"

        // When: Processing with a service name
        try {
            sendCoinsTaskRunner.payWithDashUrl(bip72Uri, "GiftCardService")
        } catch (e: Exception) {
            // Expected due to wallet mocking
            // The service name would be passed through to metadata tracking
        }

        // Verify HTTP request was made
        assertTrue(mockWebServer.requestCount > 0)
    }

    // ============ Direct-pay (SDK deferred — the only route) ============

    /**
     * The signed transaction an SDK deferred build hands back: decodable, because the runner
     * quarantines it, and absent from the fixture wallet, so nothing reads it as already sent.
     */
    private val deferredTx: Transaction by lazy {
        Transaction(networkParams).apply {
            addInput(
                Sha256Hash.of("bip70-deferred-${txCounter.incrementAndGet()}".toByteArray()),
                0,
                org.bitcoinj.script.ScriptBuilder.createEmpty()
            )
            addOutput(Coin.parseCoin("1.0"), Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"))
        }
    }
    private val deferredTxidHex: String by lazy { deferredTx.txId.toString() }

    private fun deferredPayment() = de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment(
        txidHex = deferredTxidHex,
        rawTxBytes = deferredTx.unsafeBitcoinSerialize(),
        feeDuffs = 1000L,
        native = null
    )

    private companion object {
        // static: a per-instance counter would hand every test the same txid
        val txCounter = AtomicInteger(0)

        /**
         * The coinjoin.wallet fixture, parsed once for the class. A parsed copy is tens of MB and
         * stays reachable for the rest of the test fork once loaded (dashj's global Context keeps
         * hold of it), so a copy per test had grown the fork to the edge of its 2 GB heap. The
         * tests only touch transactions and outpoints unique to themselves, so sharing it is safe.
         */
        val fixtureWallet: Wallet by lazy {
            org.bitcoinj.core.Context.propagate(org.bitcoinj.core.Context.getOrCreate(TestNet3Params.get()))
            SendCoinsTaskRunnerBIP70Test::class.java.getResourceAsStream("coinjoin.wallet").use {
                WalletProtobufSerializer().readWallet(it)
            }
        }
    }

    private fun bip70PaymentIntent(
        address: Address,
        amount: Coin,
        paymentUrl: String,
        paymentRequestHash: ByteArray? = null
    ) = PaymentIntent(
        PaymentIntent.Standard.BIP70,
        "Test Merchant",
        null,
        arrayOf(
            PaymentIntent.Output(
                amount.toNeutralCoin(),
                org.bitcoinj.script.ScriptBuilder.createOutputScript(address).program
            )
        ),
        "Test payment",
        paymentUrl,
        null,
        null,
        paymentRequestHash,
        null,
        null
    )

    @Test
    fun `directPay builds via SDK, broadcasts on ACK and returns the bridged tx`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentIntent =
            bip70PaymentIntent(testAddress, testAmount, mockWebServer.url("/payment").toString())

        val payment = deferredPayment()
        val liveTx = mockk<org.bitcoinj.core.Transaction>(relaxed = true)
        // Exercise the refund_to arm: a valid testnet address from the
        // SDK address pool goes into the Payment message.
        coEvery { sdkL1SendService.refundAddressOrNull() } returns
            "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, payment.rawTxBytes, any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(
                liveTx, adoptedWalletInstance = false
            )

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        val result = sendCoinsTaskRunner.sendDirectPayment(paymentIntent, "TestService")

        // The bridged live instance comes back; the recipients were the
        // intent's (address, duffs) pair; the reservation was never released.
        assertEquals(liveTx, result)
        io.mockk.coVerify(exactly = 1) {
            sdkL1SendService.buildDeferredPayment(
                listOf(testAddress.toBase58() to testAmount.value),
                any()
            )
        }
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.broadcastDeferredPayment(payment, any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }

        // And the Payment message actually went over HTTP.
        assertEquals(1, mockWebServer.requestCount)
        assertEquals("POST", mockWebServer.takeRequest().method)

        // Quarantined before the POST, and the quarantine dropped once the ack was committed.
        coVerifyOrder {
            pendingPaymentConfig.add(match { it.txId == deferredTx.txId }, any())
            pendingPaymentConfig.remove(deferredTx.txId)
        }
        assertFalse(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    /**
     * review 4306185713: after the cutover, an acknowledged FIRST submission whose own SDK
     * broadcast did not go out. An ack proves no delivery (the test server acks without
     * broadcasting) and the bridge's dashj announcement cannot relay through the held peer
     * group, so the record, the watch and the input locks stay and the outcome is pending.
     */
    private fun ackedButNotBroadcast(
        outcome: de.schildbach.wallet.service.platform.sdk.SdkWriteResult<String>,
        cutoverReadable: Boolean = true
    ) = runBlocking {
        if (cutoverReadable) {
            coEvery { sdkL1SendService.cutoverCommitted() } returns true
        } else {
            // the SDK owns L1, but its state cannot be read: the lenient read says "not committed"
            coEvery { sdkL1SendService.cutoverCommitted() } returns false
            coEvery { sdkL1SendService.cutoverCommittedOrUnknown() } returns null
        }
        val stored = storeBackedPendingPayments()
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent = bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns outcome
        coEvery { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(
                mockk(relaxed = true),
                adoptedWalletInstance = false
            )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent, "TestService")
            fail("an acknowledged payment nobody broadcast was reported as paid")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        assertEquals("the record (and its invoice block) stays", listOf(deferredTx.txId), stored.map { it.txId })
        assertTrue("watched until the network shows it", pendingPaymentVerifier.isTracked(deferredTx.txId))
        deferredTx.inputs.forEach {
            assertTrue("its inputs stay locked", wallet.isLockedOutput(it.outpoint))
        }
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
    }

    @Test
    fun `an acknowledged first payment stays pending when the cutover state cannot be read`() {
        // review 4306695898: the SDK owns L1, but its state cannot be read; the lenient read says
        // "not committed" and sent the payment down the pre-cutover completion
        ackedButNotBroadcast(
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.NotBroadcast("StaleReservationToken"),
            cutoverReadable = false
        )
    }

    @Test
    fun `an acknowledged resubmission stays pending when the cutover state cannot be read`() = runBlocking {
        coEvery { sdkL1SendService.cutoverCommitted() } returns false
        coEvery { sdkL1SendService.cutoverCommittedOrUnknown() } returns null
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 11 }
        abandonedT1For(requestHash, stored)
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        coEvery { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(mockk(relaxed = true), adoptedWalletInstance = false)
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("an acknowledged resubmission was finished with the cutover state unknown")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }
        assertEquals("the record (and its block) stays", 1, stored.size)
        assertTrue("watched until the network shows it", pendingPaymentVerifier.isTracked(deferredTx.txId))
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an acknowledged first payment the SDK refused to broadcast stays pending after the cutover`() =
        ackedButNotBroadcast(
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.NotBroadcast("StaleReservationToken")
        )

    @Test
    fun `an acknowledged first payment whose SDK broadcast is unconfirmed stays pending after the cutover`() =
        ackedButNotBroadcast(
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Ambiguous(RuntimeException("timeout"))
        )

    @Test
    fun `a nacked payment stays quarantined and is reported as pending`() = runTest {
        // A nack is answered only after the payee has had the transaction, so it is no proof the
        // payee will not broadcast it: the reservation is held, not released, and the watch goes on.
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentIntent =
            bip70PaymentIntent(testAddress, testAmount, mockWebServer.url("/payment").toString())

        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("nack")))
        )

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected PaymentSubmissionPendingException for NACK")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.broadcastDeferredPayment(any(), any()) }
        coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
        assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    @Test
    fun `an HTTP error after the request leaves the payment quarantined as pending`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentIntent =
            bip70PaymentIntent(testAddress, testAmount, mockWebServer.url("/payment").toString())

        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment

        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected PaymentSubmissionPendingException for HTTP 500")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.broadcastDeferredPayment(any(), any()) }
        assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    @Test
    fun `a delivered payment answered with 503 stays pending and is never replayed`() = runTest {
        // A 503 with Retry-After: 0 would make OkHttp replay the request at the HTTP level; the
        // one-shot body stops that, so the payee is sent the payment exactly once.
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns deferredPayment()

        mockWebServer.enqueue(
            MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAVAILABLE).setHeader("Retry-After", "0")
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected PaymentSubmissionPendingException for HTTP 503")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        assertEquals("the payment must be posted once", 1, mockWebServer.requestCount)
    }

    @Test
    fun `a request that never left the device releases the reservation and drops the quarantine`() = runTest {
        // .invalid is reserved by RFC 2606, so this host never resolves: the payee cannot have
        // received anything, and that is the one failure that frees the inputs again.
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), "http://payment.dash-wallet-test.invalid/pay")
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected the DNS failure to surface")
        } catch (e: PaymentSubmissionPendingException) {
            fail("a request that never left the device is not pending: $e")
        } catch (e: java.net.UnknownHostException) {
            assertNotNull(e)
        }

        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(payment) }
        coVerify(exactly = 1) { pendingPaymentConfig.remove(deferredTx.txId) }
        assertFalse(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    @Test
    fun `the order callback runs before anything is posted`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(
                mockk(relaxed = true), adoptedWalletInstance = false
            )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        var postsSeenByCallback = -1
        var recordedTxId: String? = null
        sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet, "CTXSpend", null) { txId ->
            postsSeenByCallback = mockWebServer.requestCount
            recordedTxId = txId
        }

        assertEquals(deferredTxidHex, recordedTxId)
        assertEquals("the order must be recorded before the payment is posted", 0, postsSeenByCallback)
    }

    @Test
    fun `an acknowledged gift card payment is attributed before its quarantine is cancelled`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        val liveTx = mockk<Transaction>(relaxed = true)
        every { liveTx.txId } returns deferredTx.txId
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(liveTx, adoptedWalletInstance = false)
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        sendCoinsTaskRunner.sendPrebuiltDirectPayment(
            payment,
            paymentIntent,
            wallet,
            "CTXSpend",
            PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = "https://icon")
        )

        // the quarantine record is the only durable copy of the provider until this is written
        coVerifyOrder {
            metadataProvider.markGiftCardTransaction(any(), "CTXSpend", "https://icon", any())
            pendingPaymentConfig.remove(deferredTx.txId)
        }
    }

    @Test
    fun `after the cutover an acknowledged gift card payment returns its own transaction and commits nothing to dashj`() =
        runTest {
            // The dashj commit of an SDK send (maybeCommitTx: a whole-wallet consistency check and a
            // save under the write lock) held the success screen for minutes on large wallets. Once
            // the SDK owns L1 nothing is committed into dashj; the attribution still lands, written
            // from the payment's own figures when the SDK has not recorded the transaction yet.
            coEvery { sdkL1SendService.cutoverCommitted() } returns true
            val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
            val paymentIntent =
                bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
            val payment = deferredPayment()
            coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
                de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
            mockWebServer.enqueue(
                MockResponse()
                    .setResponseCode(HttpURLConnection.HTTP_OK)
                    .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                    .setBody(okio.Buffer().write(createPaymentAck()))
            )

            val result = sendCoinsTaskRunner.sendPrebuiltDirectPayment(
                payment,
                paymentIntent,
                wallet,
                "CTXSpend",
                PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = "https://icon")
            )

            assertEquals(deferredTx.txId, result.txId)
            io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
            assertNull("nothing was committed into the dashj wallet", wallet.getTransaction(deferredTx.txId))
            val fallback = io.mockk.slot<org.dash.wallet.common.data.entity.TransactionMetadata>()
            coVerifyOrder {
                metadataProvider.markGiftCardTransaction(any(), "CTXSpend", "https://icon", capture(fallback))
                pendingPaymentConfig.remove(deferredTx.txId)
            }
            // a send of the invoice's 1 DASH plus the payment's 1000 duff fee
            assertEquals(-(Coin.COIN.value + 1000L), fallback.captured.value.value)
            assertEquals(org.dash.wallet.common.transactions.TransactionCategory.Sent, fallback.captured.type)
            assertFalse(pendingPaymentVerifier.isTracked(deferredTx.txId))
            io.mockk.coVerify(exactly = 1) { sendCoinsTaskRunner.logSendTxEvent(any()) }
        }

    @Test
    fun `after the cutover an acknowledged payment not attributed yet is left for its watch to log`() =
        runTest {
            // Kept for attribution, the pending-payment watch settles it and logs it then: logging
            // here as well would count it twice.
            coEvery { sdkL1SendService.cutoverCommitted() } returns true
            coEvery { metadataProvider.markGiftCardTransaction(any(), any(), any(), any()) } throws
                IllegalStateException("not recorded yet")
            val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
            val paymentIntent =
                bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
            val payment = deferredPayment()
            coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
                de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
            mockWebServer.enqueue(
                MockResponse()
                    .setResponseCode(HttpURLConnection.HTTP_OK)
                    .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                    .setBody(okio.Buffer().write(createPaymentAck()))
            )

            sendCoinsTaskRunner.sendPrebuiltDirectPayment(
                payment,
                paymentIntent,
                wallet,
                "CTXSpend",
                PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = "https://icon")
            )

            assertTrue("its record is kept", pendingPaymentVerifier.isTracked(deferredTx.txId))
            io.mockk.coVerify(exactly = 0) { sendCoinsTaskRunner.logSendTxEvent(any()) }
        }

    @Test
    fun `an acknowledged payment whose display bridge fails is pending and stays quarantined`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.NotBridged("wallet unavailable")
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)
            fail("Expected the acked-but-not-displayed payment to be reported")
        } catch (e: PaymentSubmissionPendingException) {
            // callers that keep the order and withhold a retry catch this type
            assertTrue(e is SendCoinsTaskRunner.Bip70AckedDisplayException)
        }

        // acked: consumed by the broadcast, never released, and the record stays for a later commit
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.broadcastDeferredPayment(payment, any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
    }

    @Test
    fun `a quarantined payment records which invoice it was for`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val requestHash = ByteArray(32) { 7 }
        val paymentIntent = bip70PaymentIntent(
            testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString(), requestHash
        )
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns deferredPayment()
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected PaymentSubmissionPendingException")
        } catch (e: PaymentSubmissionPendingException) {
            assertNotNull(e)
        }

        coVerify {
            pendingPaymentConfig.add(
                match { it.paymentRequestId == org.dash.wallet.common.util.Constants.HEX.encode(requestHash) },
                any()
            )
        }
    }

    @Test
    fun `a payment whose wallet was wiped before submission is refused and released`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        // a wipe has started on the installed wallet
        runBlocking { wipeListeners.forEach { it() } }

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)
            fail("Expected the payment to be refused")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        assertEquals("nothing may be posted for a wiped wallet", 0, mockWebServer.requestCount)
        // and nothing released either: the reservation went with the wiped wallet's engine, and a
        // release now would reach the engine (and outpoints) of whatever wallet comes next
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(payment) }
    }

    @Test
    fun `directPay completes as paid when the engine observes the server broadcast`() = runBlocking {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentIntent =
            bip70PaymentIntent(testAddress, testAmount, mockWebServer.url("/payment").toString())

        val payment = deferredPayment()
        val liveTx = mockk<org.bitcoinj.core.Transaction>(relaxed = true)
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        // The POST fails at the transport layer…
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))
        // …but the engine then OBSERVES the tx on the network at mempool
        // context — the BIP70 server broadcast it despite the failed
        // response. Context 0 is the field-observed arrival state (the
        // pinned engine never surfaces an InstantSend context), and a row
        // can only exist for a tx that reached the network: our own build
        // persists nothing.
        coEvery { l1SendProbeService.observedTxContext(deferredTxidHex) } returns 0
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(
                liveTx, adoptedWalletInstance = false
            )

        // real time here: the watch runs on its own scope, and its first poll includes MockK's
        // first-call warm-up, which can outlast the 500 ms the other tests allow
        sendCoinsTaskRunner.ambiguousSubmissionWaitMs = 10_000L
        val result = sendCoinsTaskRunner.sendDirectPayment(paymentIntent)

        // Completed as PAID by the pending-payment watch: the reservation was consumed, never
        // released, and the tx was committed through the bridge.
        assertEquals(deferredTx.txId, result.txId)
        io.mockk.coVerify(exactly = 1) { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.broadcastDeferredPayment(payment, any()) }
    }

    @Test
    fun `directPay fails closed on a non-address output before building`() = runTest {
        val testAmount = Coin.parseCoin("1.0")
        // OP_RETURN output — not expressible by the SDK's address-only builder.
        val opReturnScript = org.bitcoinj.script.ScriptBuilder.createOpReturnScript(
            byteArrayOf(1, 2, 3)
        ).program
        val paymentIntent = PaymentIntent(
            PaymentIntent.Standard.BIP70,
            "Test Merchant",
            null,
            arrayOf(PaymentIntent.Output(testAmount.toNeutralCoin(), opReturnScript)),
            "Test payment",
            mockWebServer.url("/payment").toString(),
            null,
            null,
            null,
            null,
            null
        )

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent)
            fail("Expected IllegalStateException for a non-address output")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("not SDK-routable"))
        }

        io.mockk.coVerify(exactly = 0) { sdkL1SendService.buildDeferredPayment(any(), any()) }
        assertEquals(0, mockWebServer.requestCount)
    }

    @Test
    fun `deferred build mirrors the reservation into wallet output locks until release`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val testAmount = Coin.parseCoin("1.0")
        val paymentIntent =
            bip70PaymentIntent(testAddress, testAmount, mockWebServer.url("/payment").toString())

        // A real fixture-wallet tx gives the mirror real input outpoints —
        // the ones a concurrent dashj-side spender (manual send, CoinJoin
        // mixer) must not double-select while the SDK holds them reserved.
        val realTx = wallet.getTransactions(false).first { it.inputs.isNotEmpty() }
        val payment = de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment(
            txidHex = deferredTxidHex,
            rawTxBytes = realTx.unsafeBitcoinSerialize(),
            feeDuffs = 260L,
            native = null
        )
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment

        val built = sendCoinsTaskRunner.buildDeferredBip70Payment(paymentIntent, wallet)
        val outpoints = realTx.inputs.map { it.outpoint }
        outpoints.forEach { assertTrue("locked after build: $it", wallet.isLockedOutput(it)) }

        sendCoinsTaskRunner.releaseDeferredPayment(built, wallet)
        outpoints.forEach { assertTrue("unlocked after release: $it", !wallet.isLockedOutput(it)) }
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(payment) }
    }

    @Test
    fun `a build refused by the funding gate is typed as not synced`() = runTest {
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        // what SdkL1SendService.buildDeferredPayment throws for a closed gate
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } throws IllegalStateException(
            "L1 funding gate closed: SDK L1 filter scan is still short of the chain tip"
        )

        val failure = runCatching { sendCoinsTaskRunner.buildDeferredBip70Payment(paymentIntent, wallet) }
            .exceptionOrNull()

        assertTrue("typed as not synced, got $failure", failure is SendEngineNotSyncedException)
    }

    @Test
    fun `a build that fails for another reason keeps its own exception`() = runTest {
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val other = IllegalStateException("app wallet not bound to the SDK")
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } throws other

        val failure = runCatching { sendCoinsTaskRunner.buildDeferredBip70Payment(paymentIntent, wallet) }
            .exceptionOrNull()

        assertTrue("rethrown unchanged, got $failure", failure === other)
    }

    @Test
    fun `a preview released after its wallet was replaced touches neither the replacement nor its engine`() = runTest {
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val realTx = wallet.getTransactions(false).first { it.inputs.isNotEmpty() }
        val payment = de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment(
            txidHex = deferredTxidHex,
            rawTxBytes = realTx.unsafeBitcoinSerialize(),
            feeDuffs = 260L,
            native = null
        )
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        val built = sendCoinsTaskRunner.buildDeferredBip70Payment(paymentIntent, wallet)

        // the screen is left open across a wipe; the replacement holds its own locks on the same
        // outpoints (a restore of the same seed), and the bound engine is now the replacement's
        val replacement = replacementWallet()
        val outpoints = realTx.inputs.map { it.outpoint }
        outpoints.forEach { replacement.lockOutput(it) }
        every { walletDataProvider.wallet } returns replacement

        sendCoinsTaskRunner.releaseDeferredPayment(built, wallet)

        outpoints.forEach { assertTrue("the replacement's lock was given back: $it", replacement.isLockedOutput(it)) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
    }

    // ==================== extractBip70Recipients (pure) ====================

    @Test
    fun `extractBip70Recipients maps standard outputs and rejects non-address scripts`() {
        val network = org.dash.wallet.common.payments.parsers.AddressNetwork.fromId(networkParams.id)
        val addressA = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val p2pkh = org.bitcoinj.script.ScriptBuilder.createOutputScript(addressA).program

        // Single and multi-output standard scripts map in order.
        val multi = PaymentIntent(
            PaymentIntent.Standard.BIP70, null, null,
            arrayOf(
                PaymentIntent.Output(Coin.valueOf(150_000).toNeutralCoin(), p2pkh),
                PaymentIntent.Output(Coin.valueOf(250_000).toNeutralCoin(), p2pkh)
            ),
            null, null, null, null, null, null, null
        )
        assertEquals(
            listOf(addressA.toBase58() to 150_000L, addressA.toBase58() to 250_000L),
            extractBip70Recipients(multi, network)
        )

        // An OP_RETURN output poisons the whole intent (fail closed).
        val withOpReturn = PaymentIntent(
            PaymentIntent.Standard.BIP70, null, null,
            arrayOf(
                PaymentIntent.Output(Coin.valueOf(150_000).toNeutralCoin(), p2pkh),
                PaymentIntent.Output(
                    Coin.valueOf(1).toNeutralCoin(),
                    org.bitcoinj.script.ScriptBuilder.createOpReturnScript(byteArrayOf(9, 9, 9)).program
                )
            ),
            null, null, null, null, null, null, null
        )
        assertEquals(null, extractBip70Recipients(withOpReturn, network))

        // A zero-amount output is not routable either.
        val zeroAmount = PaymentIntent(
            PaymentIntent.Standard.BIP70, null, null,
            arrayOf(PaymentIntent.Output(Coin.ZERO.toNeutralCoin(), p2pkh)),
            null, null, null, null, null, null, null
        )
        assertEquals(null, extractBip70Recipients(zeroAmount, network))
    }

    // ==================== acknowledgement vs a wipe (review 4245734681) ====================

    @Test
    fun `an acknowledgement that arrives after a wipe is not completed on the replacement wallet`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        // a real wallet: a relaxed mock hands dashj a mock Context and poisons the tests after it
        val replacement = Wallet.createDeterministic(networkParams, org.bitcoinj.script.Script.ScriptType.P2PKH)
        // stubbed so a regression fails on the assertions below rather than inside MockK
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.NotBridged("test")
        // the wipe finishes and installs a replacement while the payee is answering
        mockWebServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                every { walletDataProvider.wallet } returns replacement
                return MockResponse()
                    .setResponseCode(HttpURLConnection.HTTP_OK)
                    .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                    .setBody(okio.Buffer().write(createPaymentAck()))
            }
        }

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)
            fail("an acknowledgement for a wiped wallet was completed")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        // nothing may be broadcast through, or committed to, the wallet that replaced the signer
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.broadcastDeferredPayment(any(), any()) }
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
        assertNull(replacement.getTransaction(deferredTx.txId))
    }

    @Test
    fun `an acknowledged payment is committed to the wallet that signed it`() = runTest {
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentIntent =
            bip70PaymentIntent(testAddress, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString())
        val payment = deferredPayment()
        val liveTx = mockk<Transaction>(relaxed = true)
        every { liveTx.txId } returns deferredTx.txId
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(liveTx, adoptedWalletInstance = false)
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck()))
        )

        sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)

        // bound to the captured origin, not to whatever walletData.wallet reads at bridge time
        io.mockk.coVerify(exactly = 1) { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), wallet) }
    }

    // ==================== the POST vs a wipe ====================

    /** An acknowledgement for [request], as the payee would answer it. */
    private fun ackResponse(request: okhttp3.Request): okhttp3.Response = okhttp3.Response.Builder()
        .request(request)
        .protocol(okhttp3.Protocol.HTTP_1_1)
        .code(HttpURLConnection.HTTP_OK)
        .message("OK")
        .body(createPaymentAck().toResponseBody(PaymentProtocol.MIMETYPE_PAYMENTACK.toMediaTypeOrNull()))
        .build()

    /**
     * A wallet wipe started from inside the POST, after every ownership check the submission makes
     * before it. [start] returns once the wipe has begun (the wallet is retired) and has had time
     * to clear the recovery records, recording whether it did so while the POST was under way.
     */
    private inner class WipeDuringPost {
        private val cleared = java.util.concurrent.CountDownLatch(1)

        @Volatile var clearedDuringPost: Boolean? = null

        @Volatile private var wipe: Thread? = null

        init {
            coEvery { pendingPaymentConfig.clearAll() } answers { cleared.countDown() }
        }

        fun start(waitForClear: Boolean = true) {
            val listeners = wipeListeners.toList()
            wipe = kotlin.concurrent.thread { runBlocking { listeners.forEach { it() } } }
            val deadline = System.currentTimeMillis() + 5_000
            while (pendingPaymentVerifier.stillOwnedBy(wallet) && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            if (waitForClear) {
                clearedDuringPost = cleared.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        fun finished(): Boolean {
            wipe?.join(10_000)
            return cleared.count == 0L
        }
    }

    @Test
    fun `a wipe that starts after the last ownership check clears nothing until the POST is over`() = runBlocking {
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val payment = deferredPayment()
        val wipe = WipeDuringPost()
        sendCoinsTaskRunner.directPayExchange = { request ->
            wipe.start()
            ackResponse(request)
        }

        runCatching { sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet) }

        assertEquals(
            "the wipe cleared the recovery record while the payment was being posted",
            false,
            wipe.clearedDuringPost
        )
        assertTrue("the wipe completes once the POST is over", wipe.finished())
    }

    @Test
    fun `a POST cancelled by a wipe is reported pending, never as unsent`() = runBlocking {
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val payment = deferredPayment()
        val wipe = WipeDuringPost()
        sendCoinsTaskRunner.directPayExchange = {
            wipe.start(waitForClear = false)
            // the payee is still answering when the wipe arrives
            kotlinx.coroutines.withTimeoutOrNull(3_000) { kotlinx.coroutines.awaitCancellation() }
            throw java.net.SocketTimeoutException("read timed out")
        }

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)
            fail("a POST cancelled by a wipe was reported as settled")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
            assertTrue(
                "the wipe cancelled the POST, got ${e.cause}",
                e.cause is de.schildbach.wallet.payments.WalletWipedCancellationException
            )
        }

        assertTrue(wipe.finished())
        // nothing was given back as unsent: the merchant may hold it
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(payment) }
        // and the submission did not remove its own recovery record; only the wipe's clear did
        io.mockk.coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
    }

    /**
     * Reset Wallet as production runs it: the barrier raised when the user confirms, then the
     * teardown ([de.schildbach.wallet.util.WalletWipeSequence.finish]): drain, detach, destroy
     * (here the wipe listeners, the verifier's clear among them), complete. Runs on its own
     * thread, as the service teardown does.
     */
    private fun startResetWallet(detach: () -> Unit): Thread {
        fundingLock.raiseWipeBarrier()
        return kotlin.concurrent.thread {
            runBlocking {
                de.schildbach.wallet.util.WalletWipeSequence.finish(
                    pending = { de.schildbach.wallet.util.WalletWipeState.Pending.PENDING },
                    fundingBarrier = fundingLock,
                    detachWallet = { detach() },
                    destroy = { wipeListeners.toList().forEach { it() } },
                    markComplete = {}
                )
            }
        }
    }

    @Test
    fun `a wipe that starts while the POST is in flight detaches the wallet only after the POST returns`() =
        runBlocking {
            // The POST runs NonCancellable: cancelling its hold cannot stop it. The wipe must
            // therefore wait for it before it detaches anything, and the payment's recovery
            // record must still be on disk when it does.
            val stored = storeBackedPendingPayments()
            var installed: Wallet? = wallet
            every { walletDataProvider.wallet } answers { installed }
            val paymentIntent = bip70PaymentIntent(
                Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
                Coin.parseCoin("1.0"),
                mockWebServer.url("/payment").toString()
            )
            val payment = deferredPayment()
            // The reset can finish before the acknowledged payment is completed; the SDK then refuses
            // it. Unstubbed, the relaxed mock answers with a Throwable whose causes never end.
            coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
                de.schildbach.wallet.service.platform.sdk.SdkWriteResult.NotBroadcast("the wallet has been wiped")
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val postReturned = java.util.concurrent.atomic.AtomicBoolean(false)
            var wipe: Thread? = null
            sendCoinsTaskRunner.directPayExchange = { request ->
                wipe = startResetWallet {
                    events += "detach: POST returned=${postReturned.get()}, " +
                        "recorded=${stored.any { it.txId == deferredTx.txId }}"
                    installed = null
                }
                // a blocking network call, deaf to cancellation, still answering when the wipe began
                Thread.sleep(500)
                postReturned.set(true)
                events += "POST returned"
                ackResponse(request)
            }

            runCatching { sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet) }
            wipe?.join(10_000)

            assertEquals(
                "the wipe detached the wallet while the POST was in flight",
                listOf("POST returned", "detach: POST returned=true, recorded=true"),
                events
            )
            assertFalse("the reset finished", wipe?.isAlive ?: true)
            assertFalse("the barrier is lowered once the old wallet is gone", fundingLock.isWipeBarrierRaised)
        }

    @Test
    fun `an acknowledged payment whose SDK broadcast a wipe cancelled is pending, never unsent`() = runBlocking {
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val stored = storeBackedPendingPayments()
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } throws WalletWipedCancellationException()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        try {
            sendCoinsTaskRunner.sendDirectPayment(paymentIntent, "TestService")
            fail("an acknowledged payment whose broadcast a wipe cancelled was reported as settled")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
            assertTrue("${e.cause}", e.cause is WalletWipedCancellationException)
        }

        assertEquals("the recovery record stays", listOf(deferredTx.txId), stored.map { it.txId })
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        io.mockk.coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
    }

    @Test
    fun `a gift card whose SDK broadcast a wipe cancelled is pending, and DashSpend keeps its order`() =
        runBlocking {
            coEvery { sdkL1SendService.cutoverCommitted() } returns true
            val stored = storeBackedPendingPayments()
            val payment = deferredPayment()
            coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
            // the SDK call is made (marked, as the real service marks it), then Reset Wallet
            // starts and cancels the hold before the broadcast returns
            coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } coAnswers {
                kotlinx.coroutines.currentCoroutineContext()[SubmissionMark]?.submitting()
                fundingLock.raiseWipeBarrier()
                kotlinx.coroutines.yield()
                de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
            }
            val unresolved = mockk<org.dash.wallet.common.services.UnresolvedPaymentsProvider>(relaxed = true)
            coEvery { unresolved.hasUnresolvedGiftCardPurchase() } returns false
            every { unresolved.observeUnresolvedGiftCardPurchase() } returns MutableStateFlow(false)
            val orders = mockk<TransactionMetadataProvider>(relaxed = true)
            val dashSpend = dashSpendViewModel(orders, unresolved)

            try {
                dashSpend.payAndRecordOrder("dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=1.0", emptyList())
                fail("a gift card whose broadcast a wipe cancelled was reported as settled")
            } catch (e: PaymentSubmissionPendingException) {
                assertEquals(deferredTxidHex, e.txId)
                assertTrue("${e.cause}", e.cause is WalletWipedCancellationException)
            } finally {
                fundingLock.lowerWipeBarrier()
            }

            // the merchant may hold the payment: the order stays, and so does the block
            io.mockk.coVerify(exactly = 0) { orders.forgetTransaction(any()) }
            org.robolectric.shadows.ShadowLooper.idleMainLooper() // the state flow is shared on Main
            assertEquals(
                org.dash.wallet.features.exploredash.ui.dashspend.GiftCardSubmissionState.PENDING,
                dashSpend.submissionState.value
            )
            assertEquals("the recovery record stays", listOf(deferredTx.txId), stored.map { it.txId })
            io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
            io.mockk.coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
        }

    /** The gift card purchase screen, paying through the real runner. */
    private fun dashSpendViewModel(
        transactionMetadata: TransactionMetadataProvider,
        unresolved: org.dash.wallet.common.services.UnresolvedPaymentsProvider
    ): org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel {
        val walletData = mockk<org.dash.wallet.common.WalletDataProvider>(relaxed = true)
        every { walletData.observeTotalBalance() } returns MutableStateFlow(org.dash.wallet.common.money.Dash.valueOf(100_000_000L))
        val exchangeRates = mockk<org.dash.wallet.common.services.ExchangeRatesProvider>(relaxed = true)
        every { exchangeRates.observeExchangeRate(any()) } returns kotlinx.coroutines.flow.emptyFlow()
        val networkState = mockk<org.dash.wallet.common.services.NetworkStateInt>(relaxed = true)
        every { networkState.isConnected } returns MutableStateFlow(true)
        val blockchainState = mockk<BlockchainStateProvider>(relaxed = true)
        every { blockchainState.observeState() } returns kotlinx.coroutines.flow.emptyFlow()
        return org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel(
            walletData,
            exchangeRates,
            mockk(relaxed = true),
            sendCoinsTaskRunner,
            mockk(relaxed = true),
            transactionMetadata,
            mockk(relaxed = true),
            mockk(relaxed = true),
            networkState,
            mockk(relaxed = true),
            androidx.lifecycle.SavedStateHandle(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            blockchainState,
            unresolved
        )
    }

    @Test
    fun `a wipe that starts after a resubmission's last ownership check clears nothing until its POST is over`() =
        runBlocking {
            val stored = storeBackedPendingPayments()
            val requestHash = ByteArray(32) { 9 }
            abandonedT1For(requestHash, stored)
            val intent = bip70PaymentIntent(
                Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
                Coin.parseCoin("1.0"),
                mockWebServer.url("/payment").toString(),
                requestHash
            )
            val wipe = WipeDuringPost()
            sendCoinsTaskRunner.directPayExchange = { request ->
                wipe.start()
                ackResponse(request)
            }

            runCatching { sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet) }

            assertEquals(
                "the wipe cleared the recovery record while the resubmission was being posted",
                false,
                wipe.clearedDuringPost
            )
            assertTrue("the wipe completes once the POST is over", wipe.finished())
        }

    @Test
    fun `a payment sent but unreadable from the wallet afterwards is reported pending, not failed`() = runBlocking {
        // payWithDashUrl converts the sent transaction for its caller by reading the installed
        // wallet; a wipe can leave none. The payment is out: a plain failure here would have the
        // gift card flow discard its order and let it be paid again.
        coEvery { sendCoinsTaskRunner.payWithDashUrlTx(any(), any(), any(), any(), any()) } returns deferredTx
        every { walletDataProvider.transactionBag } throws IllegalStateException("Wallet is null")

        try {
            sendCoinsTaskRunner.payWithDashUrl("dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=1", "CTX")
            fail("a sent payment was reported as a failure")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }
    }

    // ==================== plain dash: payments after the cutover (review 4250735559) ==========

    @Test
    fun `a plain dash URI after the cutover records the order and a recovery record before broadcasting`() = runTest {
        // A PiggyCards-style order pays a bare dash: address. Once the SDK owns L1 the payment must
        // be built and reserved first, the order and the pending-payment record written, and only
        // then broadcast: a process death between the broadcast and the order write would
        // otherwise leave a paid order with nothing to redeem it against.
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        var callbackRan = false
        var recordWritten = false
        coEvery { pendingPaymentConfig.add(any(), any()) } answers { recordWritten = true }
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } answers {
            assertTrue("the order must be recorded before the broadcast", callbackRan)
            assertTrue("the recovery record must exist before the broadcast", recordWritten)
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)
        }
        // the old one-step SDK send, which broadcasts before the caller can record anything
        coEvery { sdkL1SendService.sendToAddress(any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast(deferredTxidHex)

        val result = sendCoinsTaskRunner.payWithDashUrlTx(
            "dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=1.0",
            "PiggyCards",
            PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = "https://icon")
        ) { txId ->
            assertEquals(deferredTxidHex, txId)
            callbackRan = true
        }

        assertEquals(deferredTx.txId, result.txId)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.broadcastDeferredPayment(payment, any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.sendToAddress(any(), any(), any(), any()) }
        // the SDK owns L1: nothing is committed into the dashj wallet
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
        assertNull(wallet.getTransaction(deferredTx.txId))
        // resolved: attributed (from the payment's own figures if the SDK has no row yet), then the
        // record dropped
        val fallback = io.mockk.slot<org.dash.wallet.common.data.entity.TransactionMetadata>()
        coVerifyOrder {
            metadataProvider.markGiftCardTransaction(any(), "PiggyCards", "https://icon", capture(fallback))
            pendingPaymentConfig.remove(deferredTx.txId)
        }
        assertEquals(-(Coin.COIN.value + 1000L), fallback.captured.value.value)
    }

    @Test
    fun `a plain dash URI after the cutover that is refused before the network releases and reports it`() = runTest {
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.NotBroadcast("refused pre-network")

        try {
            sendCoinsTaskRunner.payWithDashUrlTx("dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=1.0", "PiggyCards")
            fail("a refused broadcast was reported as sent")
        } catch (e: PaymentSubmissionPendingException) {
            fail("a definitive refusal is not pending: $e")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(payment) }
        coVerify(exactly = 1) { pendingPaymentConfig.remove(deferredTx.txId) }
    }

    @Test
    fun `a plain dash URI after the cutover whose broadcast outcome is unknown stays pending`() = runTest {
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val payment = deferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returns payment
        coEvery { sdkL1SendService.broadcastDeferredPayment(payment, any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Ambiguous(RuntimeException("timeout"))

        try {
            sendCoinsTaskRunner.payWithDashUrlTx("dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=1.0", "PiggyCards")
            fail("an unknown broadcast outcome was reported as definite")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(any()) }
        coVerify(exactly = 0) { pendingPaymentConfig.remove(any()) }
        assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    // ==================== racing submissions (review 5e6eb1215f01) ============================

    /** A second signed transaction, distinct from [deferredTx]: what another screen would build. */
    private fun otherDeferredPayment(): de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment {
        val tx = Transaction(networkParams).apply {
            addInput(
                Sha256Hash.of("bip70-racing-${txCounter.incrementAndGet()}".toByteArray()),
                0,
                org.bitcoinj.script.ScriptBuilder.createEmpty()
            )
            addOutput(Coin.parseCoin("1.0"), Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"))
        }
        return de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment(
            txidHex = tx.txId.toString(),
            rawTxBytes = tx.unsafeBitcoinSerialize(),
            feeDuffs = 1000L,
            native = null
        )
    }

    /** The store mock behaves like the store: what a quarantine writes, a later lookup reads. */
    private fun storeBackedPendingPayments(): MutableList<de.schildbach.wallet.data.PendingDirectPayment> {
        val stored = java.util.concurrent.CopyOnWriteArrayList<de.schildbach.wallet.data.PendingDirectPayment>()
        coEvery { pendingPaymentConfig.add(any(), any()) } answers {
            val payment = firstArg<de.schildbach.wallet.data.PendingDirectPayment>()
            stored.removeIf { it.txId == payment.txId }
            stored.add(payment)
            Unit
        }
        coEvery { pendingPaymentConfig.remove(any()) } answers {
            val txId = firstArg<Sha256Hash>()
            stored.removeIf { it.txId == txId }
            mockk(relaxed = true)
        }
        coEvery { pendingPaymentConfig.getAllOrThrow() } answers { stored.toList() }
        return stored
    }

    private suspend fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            kotlinx.coroutines.delay(10)
        }
    }

    /**
     * The racing submissions run outside the test's own job, so a test that fails while one is
     * parked on a gate reports the failure instead of waiting on it forever.
     */
    private val racingScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    @Test
    fun `two confirmations of one invoice racing before the quarantine post only one payment`() = runBlocking {
        // Two SendCoinsActivity instances, each with its own view model and its own in-flight
        // flag. Both ask for an outstanding submission before either has saved its quarantine,
        // so both lookups come back empty; the refund-address fetch is where the first one sits.
        storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 9 }
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        val first = deferredPayment()
        val second = otherDeferredPayment()
        val refundGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val refundCalls = AtomicInteger(0)
        coEvery { sdkL1SendService.refundAddressOrNull() } coAnswers {
            refundCalls.incrementAndGet()
            refundGate.await()
            null
        }
        // Delivered but unanswered: each POST that happens is a payment the payee may broadcast.
        repeat(2) { mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR)) }

        val a = racingScope.async {
            runCatching { sendCoinsTaskRunner.sendPrebuiltDirectPayment(first, intent, wallet) }
        }
        awaitUntil("the first submission to reach the refund fetch") { refundCalls.get() >= 1 }

        // what PaymentProtocolViewModel asks before handing off: nothing is saved yet
        assertNull(sendCoinsTaskRunner.findUnresolvedSubmission(requestHash))
        val b = racingScope.async {
            runCatching { sendCoinsTaskRunner.sendPrebuiltDirectPayment(second, intent, wallet) }
        }
        try {
            awaitUntil("the second submission to be refused or to reach the refund fetch") {
                b.isCompleted || refundCalls.get() >= 2
            }
        } finally {
            refundGate.complete(Unit)
        }
        awaitUntil("both submissions to finish") { a.isCompleted && b.isCompleted }
        val firstOutcome = a.await().exceptionOrNull()
        val secondOutcome = b.await().exceptionOrNull()

        assertEquals("only one payment may reach the payee", 1, mockWebServer.requestCount)
        assertTrue("the first is pending: $firstOutcome", firstOutcome is PaymentSubmissionPendingException)
        assertEquals(first.txidHex, (firstOutcome as PaymentSubmissionPendingException).txId)
        // the loser gets the outcome the duplicate path gives: the submission already outstanding
        assertTrue("the second is refused as a duplicate: $secondOutcome", secondOutcome is PaymentSubmissionPendingException)
        assertEquals(first.txidHex, (secondOutcome as PaymentSubmissionPendingException).txId)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(second) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(first) }
    }

    @Test
    fun `a claim is given back when its submission fails before the post`() = runBlocking {
        // A submission refused before anything left (a wipe, here) must not keep the invoice
        // claimed: the next confirmation is free to pay it.
        storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 5 }
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        coEvery { metadataProvider.setTransactionService(any(), any()) } throws IllegalStateException("db down")
        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(deferredPayment(), intent, wallet, serviceName = "Merchant")
            fail("expected the pre-post failure")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }
        assertEquals(0, mockWebServer.requestCount)

        coEvery { metadataProvider.setTransactionService(any(), any()) } returns Unit
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))
        val retry = otherDeferredPayment()
        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(retry, intent, wallet, serviceName = "Merchant")
            fail("expected pending")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals("the retry itself went out", retry.txidHex, e.txId)
        }
        assertEquals(1, mockWebServer.requestCount)
    }

    @Test
    fun `two gift card purchases racing before the quarantine broadcast only one`() = runBlocking {
        // The purchase screen refuses a gift card while another is unresolved, but it only reads
        // the store, and the store learns of a purchase only at its quarantine. A second screen
        // asking while the first records its order sees nothing and pays too.
        storeBackedPendingPayments()
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val first = deferredPayment()
        val second = otherDeferredPayment()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } returnsMany listOf(first, second)
        coEvery { sdkL1SendService.broadcastDeferredPayment(any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Ambiguous(RuntimeException("timeout"))
        val orderGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstRecording = kotlinx.coroutines.CompletableDeferred<Unit>()
        val giftCard = PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = null)
        val uri = "dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=0.1"

        val a = racingScope.async {
            runCatching {
                sendCoinsTaskRunner.payWithDashUrlTx(uri, "PiggyCards", giftCard) {
                    firstRecording.complete(Unit)
                    orderGate.await()
                }
            }
        }
        val secondOutcome = try {
            awaitUntil("the first purchase to record its order") { firstRecording.isCompleted || a.isCompleted }
            if (a.isCompleted) fail("the first purchase ended early: ${a.await()}")
            val b = racingScope.async {
                runCatching { sendCoinsTaskRunner.payWithDashUrlTx(uri, "PiggyCards", giftCard) { } }
            }
            awaitUntil("the second purchase to finish") { b.isCompleted }
            b.await().exceptionOrNull()
        } finally {
            orderGate.complete(Unit)
        }
        awaitUntil("the first purchase to finish") { a.isCompleted }

        io.mockk.coVerify(exactly = 1) { sdkL1SendService.broadcastDeferredPayment(first, any()) }
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.broadcastDeferredPayment(second, any()) }
        assertTrue("the second is refused as outstanding: $secondOutcome", secondOutcome is PaymentSubmissionPendingException)
        assertEquals(first.txidHex, (secondOutcome as PaymentSubmissionPendingException).txId)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(second) }
    }

    // ==================== the wallet the payment belongs to (review f04fe92ac0a6) ==============

    /** A second wallet instance standing in for the one a wipe installs mid-payment. */
    private fun replacementWallet(): Wallet = Wallet.createBasic(networkParams)

    @Test
    fun `a BIP70 payment whose wallet is replaced during the SDK build is released, never posted`() = runBlocking {
        // payWithDashUrlTx captures the wallet the user confirmed on. The SDK build suspends; a
        // wipe that finishes in that window installs a replacement. Submitting then would quarantine
        // the payment under, and adopt, a wallet that never made it.
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val paymentUrl = mockWebServer.url("/payment").toString()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTREQUEST)
                .setBody(okio.Buffer().write(createPaymentRequest(testAddress, Coin.parseCoin("1.0"), paymentUrl = paymentUrl)))
        )
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))
        val payment = deferredPayment()
        val replacement = replacementWallet()
        coEvery { sdkL1SendService.buildDeferredPayment(any(), any()) } answers {
            every { walletDataProvider.wallet } returns replacement
            payment
        }

        try {
            sendCoinsTaskRunner.payWithDashUrlTx(
                "dash:$testAddress?amount=1.0&r=${mockWebServer.url("/request")}",
                "TestService"
            )
            fail("a payment whose wallet was replaced during its build went ahead")
        } catch (e: PaymentSubmissionPendingException) {
            fail("it was submitted: $e")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        assertEquals("only the invoice fetch may reach the server", 1, mockWebServer.requestCount)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(payment) }
        coVerify(exactly = 0) { pendingPaymentConfig.add(any(), any()) }
    }

    @Test
    fun `a dash payment confirmed on a wallet replaced before it reached the runner is refused`() = runBlocking {
        // review 4304575003: the caller bound the purchase to the wallet the user confirmed on and
        // then waited (a lookup, an IO dispatch) before calling; the wallet was replaced meanwhile
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val testAddress = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val session = sendCoinsTaskRunner.currentWalletSession()
        every { walletDataProvider.wallet } returns replacementWallet()

        try {
            sendCoinsTaskRunner.payWithDashUrlTx(
                "dash:$testAddress?amount=1.0&r=${mockWebServer.url("/request")}",
                "TestService",
                session = session
            )
            fail("a payment confirmed on a replaced wallet was paid from the replacement")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        assertEquals("nothing was fetched or posted", 0, mockWebServer.requestCount)
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.buildDeferredPayment(any(), any()) }
        coVerify(exactly = 0) { pendingPaymentConfig.add(any(), any()) }
    }

    @Test
    fun `a plain send confirmed on a wallet replaced before it reached the runner is refused`() = runBlocking {
        // the integrations' sends (Coinbase, SwapKit) carry the session the same way
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val session = sendCoinsTaskRunner.currentWalletSession()
        every { walletDataProvider.wallet } returns replacementWallet()

        try {
            sendCoinsTaskRunner.sendCoins(
                "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL",
                org.dash.wallet.common.money.Dash.valueOf(100_000L),
                session = session
            )
            fail("a send confirmed on a replaced wallet was sent from the replacement")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        io.mockk.coVerify(exactly = 0) { sdkL1SendService.sendToAddress(any(), any(), any(), any()) }
    }

    @Test
    fun `the funnel keeps the origin wallet when it hands a request to the SDK`() = runBlocking {
        // review 5560810479: the typed overload saw the pre-cutover route, the cutover committed
        // before this funnel's own route check, and the funnel handed the request to the SDK
        // without its owner; the wallet was then replaced while the SDK bound a wallet to send from
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val replacement = replacementWallet()
        coEvery { sdkL1SendService.sendToAddress(any(), any(), any(), any()) } coAnswers {
            every { walletDataProvider.wallet } returns replacement
            // the service runs the caller's pre-broadcast conditions once a wallet is bound
            arg<suspend () -> Unit>(3).invoke()
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast("ab".repeat(32))
        }
        val request = org.bitcoinj.wallet.SendRequest.to(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("0.01")
        )

        try {
            sendCoinsTaskRunner.sendCoins(request, originWallet = wallet)
            fail("a payment confirmed on a replaced wallet was sent through the SDK")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a session for the installed wallet names that wallet`() {
        val session = sendCoinsTaskRunner.currentWalletSession()
        assertTrue(sendCoinsTaskRunner.walletOf(session) === wallet)
        assertNull(sendCoinsTaskRunner.walletOf(null))
    }

    @Test
    fun `a prebuilt payment is submitted for the wallet it was built on, not the installed one`() = runBlocking {
        // PaymentProtocolViewModel builds at preview time and submits on confirm; a wipe between the
        // two must not let the confirm adopt the replacement.
        val paymentIntent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString()
        )
        val payment = deferredPayment()
        every { walletDataProvider.wallet } returns replacementWallet()

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(payment, paymentIntent, wallet)
            fail("a payment built on a replaced wallet was submitted")
        } catch (e: IllegalStateException) {
            assertNotNull(e)
        }

        assertEquals(0, mockWebServer.requestCount)
        // never released through the replacement's engine, which never reserved it
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.releaseDeferredPayment(payment) }
        coVerify(exactly = 0) { pendingPaymentConfig.add(any(), any()) }
    }

    // ==================== the route is pinned once the order is recorded (review 2573c55dcc82) ==

    @Test
    fun `a plain payment recorded before the cutover commits is never rebuilt and sent as another transaction`() = runBlocking {
        // Pre-cutover: dashj completes and signs transaction A, and the caller records its order
        // for A. The cutover commits while that record is being written. The generic send funnel
        // then re-checks the cutover and would discard A, build B through the SDK and broadcast
        // it: the order stays keyed to A, which never goes out.
        var cutover = false
        coEvery { sdkL1SendService.cutoverCommitted() } answers { cutover }
        coEvery { sdkL1SendService.sendToAddress(any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.SdkWriteResult.Broadcast("ff".repeat(32))
        var recorded: String? = null

        val outcome = runCatching {
            sendCoinsTaskRunner.payWithDashUrlTx(
                "dash:yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL?amount=0.01",
                "PiggyCards",
                PaymentRecoveryMetadata(isGiftCardPurchase = true, merchantIconUrl = null)
            ) { txId ->
                recorded = txId
                cutover = true // committed while the order is being recorded
            }
        }

        assertNotNull("precondition: the order was recorded for a finalized transaction: $outcome", recorded)
        // nothing but the recorded transaction may go out, and it cannot go out after the cutover
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.sendToAddress(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { walletApplication.broadcastTransaction(any()) }
        assertTrue("refused, so the caller discards its order: $outcome", outcome.isFailure)
        assertFalse(
            "a refusal must not read as possibly sent",
            outcome.exceptionOrNull() is PaymentSubmissionPendingException
        )
        assertNull("the recorded transaction was not committed", wallet.getTransaction(Sha256Hash.wrap(recorded)))
    }

    // ==================== an abandoned invoice stays blocked (review 9fa90c30ccf1) ============

    @Test
    fun `a new transaction for an invoice whose earlier payment was abandoned is refused`() = runBlocking {
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 3 }
        val requestId = org.dash.wallet.common.util.Constants.HEX.encode(requestHash)
        val t1 = deferredTx
        // T1 was submitted, never seen, and released after the grace period
        stored.add(
            de.schildbach.wallet.data.PendingDirectPayment(
                t1.txId, t1.bitcoinSerialize(), mockWebServer.url("/payment").toString(), "Merchant",
                System.currentTimeMillis(), abandoned = true, paymentRequestId = requestId, walletId = Sha256Hash.of(wallet.watchingKey.pubKey).toString()
            )
        )
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        val t2 = otherDeferredPayment()

        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(t2, intent, wallet)
            fail("T2 was submitted for an invoice T1 may still pay")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(t1.txId.toString(), e.txId)
        }
        assertEquals(0, mockWebServer.requestCount)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(t2) }
    }

    @Test
    fun `a refreshed request for an order whose earlier payment is unresolved is refused`() = runBlocking {
        // The merchant re-served the request for the same order (new time, expiry, signature): its
        // serialized hash differs, but it is the same invoice, and T1 can still pay it.
        val stored = storeBackedPendingPayments()
        val address = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val url = mockWebServer.url("/payment").toString()
        val original = bip70PaymentIntent(address, Coin.parseCoin("1.0"), url, ByteArray(32) { 5 })
        val refreshed = bip70PaymentIntent(address, Coin.parseCoin("1.0"), url, ByteArray(32) { 6 })
        val t1 = deferredTx
        stored.add(
            de.schildbach.wallet.data.PendingDirectPayment(
                t1.txId, t1.bitcoinSerialize(), url, "Merchant", System.currentTimeMillis(),
                abandoned = true, paymentRequestId = original.paymentRequestId,
                orderId = original.orderIdentity(), walletId = Sha256Hash.of(wallet.watchingKey.pubKey).toString()
            )
        )

        assertEquals("the lookup names T1 for the refreshed request", t1.txId, sendCoinsTaskRunner.findUnresolvedSubmission(refreshed))
        assertEquals("T1 is offered for resubmission", t1.txId, sendCoinsTaskRunner.findAbandonedSubmission(refreshed, wallet)?.txId)
        val t2 = otherDeferredPayment()
        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(t2, refreshed, wallet)
            fail("T2 was submitted for an order T1 may still pay")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(t1.txId.toString(), e.txId)
        }
        assertEquals(0, mockWebServer.requestCount)
    }

    @Test
    fun `a new payment to a merchant with an unresolved payment is refused even when its order identity changed`() = runBlocking {
        // After an ambiguous POST the merchant re-serves the unpaid order with changed fields
        // (here its outputs and payment_url path), so its order identity no longer matches T1's.
        val stored = storeBackedPendingPayments()
        val address = Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL")
        val original = bip70PaymentIntent(address, Coin.parseCoin("1.0"), mockWebServer.url("/payment").toString(), ByteArray(32) { 7 })
        val reserved = bip70PaymentIntent(address, Coin.parseCoin("1.1"), mockWebServer.url("/payment/v2").toString(), ByteArray(32) { 8 })
        val t1 = deferredTx
        stored.add(
            de.schildbach.wallet.data.PendingDirectPayment(
                t1.txId, t1.bitcoinSerialize(), original.paymentUrl!!, "Merchant", System.currentTimeMillis(),
                paymentRequestId = original.paymentRequestId,
                orderId = original.orderIdentity(), walletId = Sha256Hash.of(wallet.watchingKey.pubKey).toString()
            )
        )
        assertNotEquals(original.orderIdentity(), reserved.orderIdentity())

        assertEquals(t1.txId, sendCoinsTaskRunner.findUnresolvedSubmission(reserved))
        val t2 = otherDeferredPayment()
        try {
            sendCoinsTaskRunner.sendPrebuiltDirectPayment(t2, reserved, wallet)
            fail("T2 was funded for a merchant T1 may still pay")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(t1.txId.toString(), e.txId)
        }
        assertEquals(0, mockWebServer.requestCount)
        io.mockk.coVerify(exactly = 1) { sdkL1SendService.releaseDeferredPayment(t2) }
    }

    private fun abandonedT1For(requestHash: ByteArray, stored: MutableList<de.schildbach.wallet.data.PendingDirectPayment>) =
        de.schildbach.wallet.data.PendingDirectPayment(
            deferredTx.txId, deferredTx.bitcoinSerialize(), mockWebServer.url("/payment").toString(), "Merchant",
            System.currentTimeMillis(), abandoned = true,
            paymentRequestId = org.dash.wallet.common.util.Constants.HEX.encode(requestHash), walletId = Sha256Hash.of(wallet.watchingKey.pubKey).toString()
        ).also { stored.add(it) }

    /**
     * An abandoned record found for the invoice, gone by the time the resubmission reactivates it
     * (its watch settled it, or discarded it once a conflicting spend made it invalid).
     */
    private fun abandonedT1GoneAfterItsLookup(requestHash: ByteArray) {
        val stored = storeBackedPendingPayments()
        abandonedT1For(requestHash, stored)
        var lookedUp = false
        coEvery { pendingPaymentConfig.getAllOrThrow() } answers {
            if (lookedUp) emptyList() else stored.toList().also { lookedUp = true }
        }
    }

    @Test
    fun `after the cutover a resubmission its watch settled meanwhile is paid when the network shows it`() = runBlocking {
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val requestHash = ByteArray(32) { 6 }
        abandonedT1GoneAfterItsLookup(requestHash)
        coEvery { l1SendProbeService.observedTxContext(deferredTxidHex) } returns 0
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )

        val result = sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)

        assertEquals(deferredTx.txId, result.txId)
        assertEquals("nothing posted again", 0, mockWebServer.requestCount)
    }

    @Test
    fun `after the cutover a resubmission whose record is gone and unseen is not reported paid`() = runBlocking {
        // The record went because a conflicting spend made T1 invalid: no dashj commit proves
        // anything after the cutover, and without the network's sighting it is not paid.
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val requestHash = ByteArray(32) { 7 }
        abandonedT1GoneAfterItsLookup(requestHash)
        coEvery { l1SendProbeService.observedTxContext(deferredTxidHex) } returns null
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("a payment that is no longer on record and unseen was reported as paid")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("no longer on record"))
        }
        assertEquals(0, mockWebServer.requestCount)
    }

    @Test
    fun `re-confirming an abandoned invoice posts the exact stored transaction and completes on ack`() = runBlocking {
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 4 }
        abandonedT1For(requestHash, stored)
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        val liveTx = mockk<Transaction>(relaxed = true)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(liveTx, adoptedWalletInstance = false)
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        val result = sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)

        assertEquals("T1 is what was completed", deferredTx.txId, result.txId)
        io.mockk.coVerify(exactly = 1) { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), wallet) }
        val posted = Protos.Payment.parseFrom(mockWebServer.takeRequest().body.readByteArray())
        assertEquals("one transaction, T1 itself", 1, posted.transactionsCount)
        assertTrue(posted.getTransactions(0).toByteArray().contentEquals(deferredTx.bitcoinSerialize()))
        // nothing new was built or reserved
        io.mockk.coVerify(exactly = 0) { sdkL1SendService.buildDeferredPayment(any(), any()) }
        // acknowledged: committed like any ack, and the record (the invoice block) goes
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `a resubmission whose outcome is unknown stays pending and keeps the invoice blocked`() = runBlocking {
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 6 }
        abandonedT1For(requestHash, stored)
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("an unknown outcome was reported as definite")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }

        assertEquals(1, stored.size)
        assertEquals(deferredTx.txId, sendCoinsTaskRunner.findUnresolvedSubmission(requestHash))
    }

    @Test
    fun `an ambiguous resubmission on a fresh process leaves the payment watched until it is seen`() = runBlocking {
        // review 4302741463: the screen skips the build (and its restoration barrier) for an
        // abandoned invoice, and nothing has scanned yet in this process; a lost reply must still
        // leave T1 watched, so a late broadcast by the payee is committed and settles the record
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 9 }
        abandonedT1For(requestHash, stored)
        assertFalse("restored on disk only, nothing watches it yet", pendingPaymentVerifier.isTracked(deferredTx.txId))
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR))

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("an unknown outcome was reported as definite")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }
        assertTrue("watched after the ambiguous resubmission", pendingPaymentVerifier.isTracked(deferredTx.txId))

        // the payee broadcasts T1 after all: the watch commits it and the record goes
        val liveTx = mockk<Transaction>(relaxed = true)
        coEvery { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), any()) } returns
            de.schildbach.wallet.service.platform.sdk.BridgedTxResult.Bridged(liveTx, adoptedWalletInstance = false)
        coEvery { l1SendProbeService.observedTxContext(deferredTxidHex) } returns 0
        awaitUntil("the late broadcast to settle the record") { stored.isEmpty() }
        io.mockk.coVerify(exactly = 1) { bridgedTransactionFactory.bridge(deferredTxidHex, any(), any(), any(), wallet) }
    }

    @Test
    fun `a resubmission protects its inputs again while it is posted and after a lost reply`() = runBlocking {
        // review 4307041830: T1 was released (inputs free, excluded from the funding gate); posting
        // it again without renewing that let another send select T1's inputs meanwhile
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 12 }
        abandonedT1For(requestHash, stored)
        deferredTx.inputs.forEach { assertFalse("released before", wallet.isLockedOutput(it.outpoint)) }
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        val posted = java.util.concurrent.CountDownLatch(1)
        val reply = java.util.concurrent.CountDownLatch(1)
        mockWebServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                posted.countDown()
                reply.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR) // the reply is lost
            }
        }

        val resubmission = racingScope.async { sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet) }
        try {
            assertTrue("the POST went out", posted.await(10, java.util.concurrent.TimeUnit.SECONDS))

            // in flight: protected exactly like a fresh quarantine
            assertFalse("reactivated durably", stored.single().abandoned)
            deferredTx.inputs.forEach { assertTrue("its inputs are locked again", wallet.isLockedOutput(it.outpoint)) }
            assertTrue("fresh SDK funding is blocked", pendingPaymentVerifier.hasUnprotectedPendingPayment())
        } finally {
            reply.countDown()
        }
        try {
            resubmission.await()
            fail("a resubmission with a lost reply was reported as definite")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }
        assertFalse("still active after the lost reply", stored.single().abandoned)
        deferredTx.inputs.forEach { assertTrue("still locked", wallet.isLockedOutput(it.outpoint)) }
        assertTrue(pendingPaymentVerifier.hasUnprotectedPendingPayment())
        assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
    }

    @Test
    fun `an overlapping resubmission of the same payment never undoes the one in flight`() = runBlocking {
        // the edge carried forward from 4307041830: two confirmations of one invoice, from separate
        // screens, both found T1 released and both passed the claim (it lets T1 itself through);
        // the one that then failed before its POST released T1 while the other's POST was in flight
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 14 }
        abandonedT1For(requestHash, stored)
        // both attempts read T1 as released before either goes on: each one's first store read is
        // its lookup of the earlier payment, and the first two reads wait for each other
        val lookups = java.util.concurrent.CyclicBarrier(2)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { pendingPaymentConfig.getAllOrThrow() } answers {
            if (reads.incrementAndGet() <= 2) lookups.await(10, java.util.concurrent.TimeUnit.SECONDS)
            stored.toList()
        }
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        // whichever attempt reaches the refund lookup first is the one whose POST is held; the
        // other fails right there, before its POST
        val refundLookups = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { sdkL1SendService.refundAddressOrNull() } answers {
            if (refundLookups.incrementAndGet() > 1) throw IllegalStateException("refund address unavailable")
            null
        }
        val posted = java.util.concurrent.CountDownLatch(1)
        val reply = java.util.concurrent.CountDownLatch(1)
        mockWebServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                posted.countDown()
                reply.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR)
            }
        }

        val attempts = List(2) { racingScope.async { runCatching { sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet) } } }
        try {
            assertTrue("one POST went out", posted.await(10, java.util.concurrent.TimeUnit.SECONDS))
            // the other attempt has finished by now, one way or another
            val settled = kotlinx.coroutines.withTimeout(10_000) {
                while (attempts.none { it.isCompleted }) kotlinx.coroutines.delay(10)
                attempts.first { it.isCompleted }.await()
            }
            assertTrue("the overlapping attempt did not go ahead: $settled", settled.isFailure)

            assertFalse("still active while the other POST is in flight", stored.single().abandoned)
            deferredTx.inputs.forEach { assertTrue("still locked", wallet.isLockedOutput(it.outpoint)) }
            assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
            assertTrue(pendingPaymentVerifier.hasUnprotectedPendingPayment())
        } finally {
            reply.countDown()
        }
        attempts.forEach { kotlinx.coroutines.withTimeout(10_000) { it.await() } }
        assertEquals("only one attempt reached the refund lookup", 1, refundLookups.get())
    }

    @Test
    fun `a resubmission that looked up T1 before another left it pending never releases it`() = runBlocking {
        // review 4307815170: B found T1 released and paused; A resubmitted it and its reply was
        // lost (T1 active and uncertain) and gave back its claim; B then reactivated A's active
        // record and, failing before its POST, released it again
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 15 }
        abandonedT1For(requestHash, stored)
        // B's lookup reads T1 released, then waits; every other read goes straight through
        val bLookedUp = java.util.concurrent.CountDownLatch(1)
        val resumeB = java.util.concurrent.CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { pendingPaymentConfig.getAllOrThrow() } answers {
            val snapshot = stored.toList()
            if (reads.incrementAndGet() == 1) {
                bLookedUp.countDown()
                resumeB.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            snapshot
        }
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        // A reaches the refund lookup first and posts; B, later, fails right there, before its POST
        val refundLookups = java.util.concurrent.atomic.AtomicInteger(0)
        coEvery { sdkL1SendService.refundAddressOrNull() } answers {
            if (refundLookups.incrementAndGet() > 1) throw IllegalStateException("refund address unavailable")
            null
        }
        mockWebServer.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_INTERNAL_ERROR)) // A's reply is lost

        val b = racingScope.async { runCatching { sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet) } }
        try {
            assertTrue("B looked T1 up", bLookedUp.await(10, java.util.concurrent.TimeUnit.SECONDS))
            try {
                sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
                fail("A's lost reply was reported as definite")
            } catch (e: PaymentSubmissionPendingException) {
                assertEquals(deferredTxidHex, e.txId)
            }
            assertFalse("A left T1 active", stored.single().abandoned)
        } finally {
            resumeB.countDown()
        }
        val bOutcome = kotlinx.coroutines.withTimeout(10_000) { b.await() }

        assertTrue("B did not go ahead: $bOutcome", bOutcome.isFailure)
        assertFalse("A's protection was not undone", stored.single().abandoned)
        deferredTx.inputs.forEach { assertTrue("still locked", wallet.isLockedOutput(it.outpoint)) }
        assertTrue(pendingPaymentVerifier.isTracked(deferredTx.txId))
        assertTrue(pendingPaymentVerifier.hasUnprotectedPendingPayment())
        val refusal = bOutcome.exceptionOrNull()
        assertTrue("reported as the payment already outstanding: $refusal", refusal is PaymentSubmissionPendingException)
        assertEquals(1, refundLookups.get())
    }

    @Test
    fun `a resubmission that never left releases the payment again`() = runBlocking {
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 13 }
        abandonedT1For(requestHash, stored)
        // nothing listens here: the connection is refused, so the request definitely never left
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            "http://127.0.0.1:1/payment",
            requestHash
        )

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("a request that never left was reported as sent")
        } catch (e: PaymentSubmissionPendingException) {
            fail("a request that never left was reported as pending: $e")
        } catch (e: Exception) {
            assertNotNull(e)
        }

        assertTrue("released again", stored.single().abandoned)
        deferredTx.inputs.forEach { assertFalse("its inputs are free again", wallet.isLockedOutput(it.outpoint)) }
        assertFalse(pendingPaymentVerifier.hasUnprotectedPendingPayment())
    }

    @Test
    fun `an acknowledged resubmission after the cutover stays pending until the network shows it`() = runBlocking {
        // 3fc3cd86956b: with the reservation released and the dashj peers held, nothing here can
        // relay T1; a payee that acks without broadcasting must not produce a success screen
        coEvery { sdkL1SendService.cutoverCommitted() } returns true
        val stored = storeBackedPendingPayments()
        val requestHash = ByteArray(32) { 8 }
        abandonedT1For(requestHash, stored)
        val intent = bip70PaymentIntent(
            Address.fromString(networkParams, "yWdXnYxGbouNoo8yMvcbZmZ3Gdp6BpySxL"),
            Coin.parseCoin("1.0"),
            mockWebServer.url("/payment").toString(),
            requestHash
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(HttpURLConnection.HTTP_OK)
                .setHeader("Content-Type", PaymentProtocol.MIMETYPE_PAYMENTACK)
                .setBody(okio.Buffer().write(createPaymentAck("Payment accepted")))
        )

        try {
            sendCoinsTaskRunner.resubmitAbandonedPayment(intent, wallet)
            fail("an unrelayed payment was reported as paid")
        } catch (e: PaymentSubmissionPendingException) {
            assertEquals(deferredTxidHex, e.txId)
        }
        assertEquals("the record (and its block) stays", 1, stored.size)
        assertTrue("watched until the network shows it", pendingPaymentVerifier.isTracked(deferredTx.txId))
        io.mockk.coVerify(exactly = 0) { bridgedTransactionFactory.bridge(any(), any(), any(), any(), any()) }
    }
}
