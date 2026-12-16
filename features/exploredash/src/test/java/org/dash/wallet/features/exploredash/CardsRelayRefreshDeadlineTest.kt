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
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.util.security.EncryptionProvider
import org.dash.wallet.features.exploredash.network.CardsRelayRemoteDataSource
import org.dash.wallet.features.exploredash.network.CardsRelayTimeouts
import org.dash.wallet.features.exploredash.network.service.cardsrelay.CardsRelayApi
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * OkHttp runs the authenticator inside the original call, so the call's deadline also covers the
 * token refresh and the replay. These tests use the real clients from [CardsRelayRemoteDataSource]
 * against a local HTTP server with real, scaled-down deadlines (1/20 of production): the first
 * refresh hangs past its own deadline, and the retried refresh and the replay must still fit.
 */
@RunWith(RobolectricTestRunner::class)
class CardsRelayRefreshDeadlineTest {
    private lateinit var config: CardsRelayConfig
    private lateinit var server: ServerSocket
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val refreshBodies = Collections.synchronizedList(mutableListOf<String>())
    private val merchantJson = """{ "id": "m-fixed", "enabled": true, "denominationsType": "fixed" }"""

    @Before
    fun setup() = runBlocking {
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
        server = ServerSocket(0)
        thread(isDaemon = true) { serve() }
        Unit
    }

    @After
    fun tearDown() = runBlocking {
        server.close()
        config.clearAll()
    }

    /** 401 for the stale token; the first refresh never answers; the second one rotates the tokens. */
    private fun serve() {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                return
            }
            thread(isDaemon = true) { handle(socket) }
        }
    }

    private fun handle(socket: Socket) = socket.use {
        val reader = BufferedReader(InputStreamReader(it.getInputStream()))
        val requestLine = reader.readLine() ?: return
        var length = 0
        var authorization = ""
        while (true) {
            val header = reader.readLine() ?: return
            if (header.isEmpty()) break
            val (name, value) = header.split(":", limit = 2).map(String::trim)
            when (name.lowercase()) {
                "content-length" -> length = value.toInt()
                "authorization" -> authorization = value
            }
        }
        val body = CharArray(length).also { chars -> reader.read(chars) }.concatToString()
        requests.add("$requestLine $authorization".trim())

        val (status, response) = when {
            requestLine.startsWith("POST /refresh-token") -> {
                refreshBodies.add(body)
                if (refreshBodies.size == 1) {
                    Thread.sleep(5_000) // past the refresh deadline: outcome unknown
                    return
                }
                200 to """{ "accessToken": "new-access", "refreshToken": "new-refresh" }"""
            }
            authorization.endsWith("old-access") -> 401 to """{ "code": "AUTH_INVALID", "message": "expired" }"""
            else -> 200 to merchantJson
        }
        val bytes = response.toByteArray()
        val head = "HTTP/1.1 $status X\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        it.getOutputStream().write(head.toByteArray() + bytes)
        it.getOutputStream().flush()
    }

    private fun api(timeouts: CardsRelayTimeouts): CardsRelayApi {
        val dataSource = CardsRelayRemoteDataSource(
            config,
            mock(),
            timeouts,
            baseUrlOverride = "http://127.0.0.1:${server.localPort}/"
        )
        return dataSource.buildApi(CardsRelayApi::class.java, dataSource.buildTokenAuthenticator())
    }

    @Test
    fun `the retried refresh and the replay fit in the call deadline`() = runBlocking {
        val timeouts = CardsRelayTimeouts(
            call = 2_000.milliseconds,
            refreshCall = 400.milliseconds,
            refreshRetryDelay = 50.milliseconds
        )

        val merchant = api(timeouts).getMerchant("m-fixed")

        assertEquals("m-fixed", merchant.id)
        assertEquals(2, refreshBodies.size)
        assertTrue(refreshBodies.all { it.contains("old-refresh") })
        assertEquals("Bearer new-access", requests.last().substringAfter("HTTP/1.1 "))
        assertEquals("new-refresh", config.getSecuredData(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN))
    }

    @Test
    fun `a budget without room for the retry is refused, the production one fits`() {
        // the shape this replaced: 20 s for the refresh and 20 s for the call that waits on it
        try {
            CardsRelayTimeouts(call = 400.milliseconds, refreshCall = 400.milliseconds)
            fail("a budget without room for the retry must be refused")
        } catch (expected: IllegalArgumentException) {
        }
        val production = CardsRelayTimeouts()
        // the retry starts within one refresh deadline plus the delay: well inside CardsRelay's 60 s
        assertTrue(production.refreshCall + production.refreshRetryDelay < 60.seconds)
    }

    private object PlainTextEncryptionProvider : EncryptionProvider {
        override fun encrypt(keyAlias: String, textToEncrypt: String): ByteArray = textToEncrypt.toByteArray()

        override fun decrypt(keyAlias: String, encryptedData: ByteArray): String =
            encryptedData.toString(Charsets.UTF_8)

        override fun deleteKey(keyAlias: String) = Unit
    }
}
