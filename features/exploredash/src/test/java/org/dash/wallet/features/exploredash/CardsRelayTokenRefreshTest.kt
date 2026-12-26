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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.util.security.EncryptionProvider
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenResponse
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendTokenApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderError
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import retrofit2.HttpException
import retrofit2.Response
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.Duration

/**
 * CardsRelay refresh tokens are single use, with one retry honoured within 60 s of the call that spent
 * the token (guide, POST /refresh-token). A refresh whose outcome is unknown is retried once, at once.
 */
@RunWith(RobolectricTestRunner::class)
class CardsRelayTokenRefreshTest {
    private lateinit var config: CardsRelayConfig

    /**
     * Plays [outcomes] in order: a response, or an exception to throw. Records the tokens sent, and
     * runs [duringFirstCall] while the first request is in flight.
     */
    private class ScriptedTokenApi(
        vararg outcomes: Any,
        private val duringFirstCall: suspend () -> Unit = {}
    ) : CTXSpendTokenApi {
        private val queue = ArrayDeque(outcomes.toList())
        val sent = mutableListOf<String?>()

        override suspend fun refreshToken(refreshTokenRequest: RefreshTokenRequest): RefreshTokenResponse {
            sent.add(refreshTokenRequest.refreshToken)
            if (sent.size == 1) {
                duringFirstCall()
            }
            return when (val next = queue.removeFirst()) {
                is Exception -> throw next
                else -> next as RefreshTokenResponse
            }
        }
    }

    @Before
    fun setup() = runTest {
        val walletDataProvider = mock<WalletDataProvider> {
            on { attachOnWalletWipedListener(any()) } doAnswer {}
        }
        config = CardsRelayConfig(
            ApplicationProvider.getApplicationContext<Context>(),
            walletDataProvider,
            PlainTextEncryptionProvider
        )
        config.clearAll()
        config.saveTokenState("old-access", "old-refresh")
    }

    @After
    fun tearDown() = runTest {
        config.clearAll()
    }

    private fun authenticator(api: CTXSpendTokenApi, retry: Boolean = true) =
        TokenAuthenticator(api, config, retryUnconfirmedRefresh = retry, retryDelay = Duration.ZERO)

    private val fresh = RefreshTokenResponse(refreshToken = "new-refresh", accessToken = "new-access")

    private fun cardsRelay(status: Int) =
        CTXSpendException("CardsRelay error $status POST /refresh-token", ServiceName.CardsRelay, status, "{}")

    private suspend fun storedRefreshToken() = config.getSecuredData(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN)

    @Test
    fun `tokens that arrive after a wallet reset are dropped`() = runTest {
        val api = ScriptedTokenApi(fresh, duringFirstCall = { config.clearAll() })
        assertNull(authenticator(api).refreshAccessToken())
        assertNull(storedRefreshToken())
        assertNull(config.getSecuredData(CTXSpendConfig.PREFS_KEY_ACCESS_TOKEN))
    }

    @Test
    fun `the refresh of an ended session leaves the next sign-in alone`() = runTest {
        val rejected = HttpException(Response.error<Unit>(401, "".toResponseBody()))
        for (outcome in listOf(fresh, rejected)) {
            config.saveTokenState("old-access", "old-refresh")
            val api = ScriptedTokenApi(outcome, duringFirstCall = {
                config.clearAll()
                config.saveTokenState("other-access", "other-refresh")
            })
            assertNull(authenticator(api).refreshAccessToken())
            assertEquals("other-refresh", storedRefreshToken())
        }
    }

    @Test
    fun `the retry resends the token of the failed attempt, not a newer one`() = runTest {
        val api = ScriptedTokenApi(
            cardsRelay(503),
            fresh,
            duringFirstCall = { config.saveTokenState("other-access", "other-refresh") }
        )
        authenticator(api).refreshAccessToken()
        assertEquals(listOf("old-refresh", "old-refresh"), api.sent)
    }

    @Test
    fun `a 503 is retried once with the same token`() = runTest {
        val api = ScriptedTokenApi(cardsRelay(503), fresh)
        assertEquals("new-access", authenticator(api).refreshAccessToken())
        assertEquals(listOf("old-refresh", "old-refresh"), api.sent)
        assertEquals("new-refresh", storedRefreshToken())
    }

    @Test
    fun `a timeout is retried once`() = runTest {
        val api = ScriptedTokenApi(SocketTimeoutException("timeout"), fresh)
        assertEquals("new-access", authenticator(api).refreshAccessToken())
        assertEquals(2, api.sent.size)
    }

    @Test
    fun `only one retry, then the session is kept for a later attempt`() = runTest {
        val api = ScriptedTokenApi(cardsRelay(503), SocketTimeoutException("timeout"))
        assertNull(authenticator(api).refreshAccessToken())
        assertEquals(2, api.sent.size)
        assertEquals("old-refresh", storedRefreshToken())
    }

    @Test
    fun `a connection never made is not retried`() = runTest {
        val api = ScriptedTokenApi(ConnectException("refused"))
        assertNull(authenticator(api).refreshAccessToken())
        assertEquals(1, api.sent.size)
        assertEquals("old-refresh", storedRefreshToken())
    }

    @Test
    fun `an answered 4xx is not retried`() = runTest {
        val api = ScriptedTokenApi(cardsRelay(429))
        assertNull(authenticator(api).refreshAccessToken())
        assertEquals(1, api.sent.size)
        assertEquals("old-refresh", storedRefreshToken())
    }

    @Test
    fun `a 401 on the retry drops the session`() = runTest {
        val api = ScriptedTokenApi(cardsRelay(503), http401())
        assertNull(authenticator(api).refreshAccessToken())
        assertEquals(2, api.sent.size)
        assertTrue(storedRefreshToken().isNullOrEmpty())
    }

    @Test
    fun `CTX does not retry`() = runTest {
        val api = ScriptedTokenApi(cardsRelay(503))
        assertNull(authenticator(api, retry = false).refreshAccessToken())
        assertEquals(1, api.sent.size)
    }

    /** The 401 an authenticated request got for [accessToken], as OkHttp hands it to the authenticator. */
    private fun unauthorized(accessToken: String): okhttp3.Response {
        val request = Request.Builder()
            .url("https://api-staging1.cardsrelay.com/gift-cards")
            .header("Authorization", "Bearer $accessToken")
            .build()
        return okhttp3.Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("""{"code":"AUTH_INVALID"}""".toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val checkout401 = CTXSpendException(
        "CardsRelay error 401 POST /gift-cards",
        ServiceName.CardsRelay,
        401,
        """{"code":"AUTH_INVALID","message":"Token expired"}"""
    )

    private suspend fun signedIn() = !config.getSecuredData(CTXSpendConfig.PREFS_KEY_ACCESS_TOKEN).isNullOrEmpty()

    @Test
    fun `checkout 401 after a refresh that only failed for now keeps the user signed in`() = runTest {
        // the refresh hits a 503, its one retry is rate limited: no verdict on the refresh token
        val api = ScriptedTokenApi(cardsRelay(503), cardsRelay(429))
        assertNull(authenticator(api).authenticate(null, unauthorized("old-access")))
        // OkHttp now returns the checkout's own 401 to the screen
        assertTrue(signedIn())
        assertEquals(
            CardsRelayOrderError.TEMPORARILY_UNAVAILABLE,
            CardsRelayOrderError.of(checkout401, isSignedIn = signedIn())
        )
    }

    @Test
    fun `checkout 401 after the refresh token was rejected asks to sign in again`() = runTest {
        val api = ScriptedTokenApi(http401())
        assertNull(authenticator(api).authenticate(null, unauthorized("old-access")))
        assertFalse(signedIn())
        assertEquals(CardsRelayOrderError.SIGN_IN_AGAIN, CardsRelayOrderError.of(checkout401, isSignedIn = signedIn()))
    }

    @Test
    fun `a sign-in and a sign-out start another session, a token refresh does not`() = runTest {
        val first = config.currentSession()
        config.saveTokenState("new-access", "new-refresh", ofSession = first)
        assertEquals(first, config.currentSession())

        config.clearAll()
        val signedOut = config.currentSession()
        assertTrue(signedOut != first)
        config.saveTokenState("other-access", "other-refresh")
        assertTrue(config.currentSession() != signedOut)
    }

    private object PlainTextEncryptionProvider : EncryptionProvider {
        override fun encrypt(keyAlias: String, textToEncrypt: String): ByteArray = textToEncrypt.toByteArray()

        override fun decrypt(keyAlias: String, encryptedData: ByteArray): String =
            encryptedData.toString(Charsets.UTF_8)

        override fun deleteKey(keyAlias: String) = Unit
    }

    private fun http401(): HttpException {
        val body = "{}".toResponseBody("application/json".toMediaType())
        return HttpException(Response.error<RefreshTokenResponse>(401, body))
    }
}
