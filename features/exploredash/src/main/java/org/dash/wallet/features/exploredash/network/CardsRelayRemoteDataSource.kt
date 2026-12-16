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
package org.dash.wallet.features.exploredash.network

import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.money.DashNetworks
import org.dash.wallet.features.exploredash.network.authenticator.TokenAuthenticator
import org.dash.wallet.features.exploredash.network.interceptor.ErrorHandlingInterceptor
import org.dash.wallet.features.exploredash.network.interceptor.HeadersInterceptor
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendTokenApi
import org.dash.wallet.features.exploredash.utils.CardsRelayConfig
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.slf4j.LoggerFactory
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Deadlines for the CardsRelay clients. An authenticated call's [call] deadline also covers the
 * token refresh its 401 triggers and the replay after it: OkHttp runs the authenticator inside the
 * original call. So two refresh attempts (each bounded by [refreshCall]) and the [refreshRetryDelay]
 * between them must leave room for the request itself and its replay, and the retry starts well
 * inside CardsRelay's 60 second window for reusing a refresh token.
 */
data class CardsRelayTimeouts(
    val call: Duration = 40.seconds,
    val refreshCall: Duration = 8.seconds,
    val refreshRetryDelay: Duration = 1.seconds
) {
    init {
        require(refreshCall * 2 + refreshRetryDelay <= call / 2) {
            "two refresh attempts must fit in half of the call deadline"
        }
    }
}

/**
 * Builds the CardsRelay clients. Its login, token and error conventions match CTX's, so this reuses
 * [HeadersInterceptor], [TokenAuthenticator] and [CTXSpendTokenApi] with CardsRelay's own config.
 */
class CardsRelayRemoteDataSource(
    private val config: CardsRelayConfig,
    private val walletData: WalletDataProvider,
    private val timeouts: CardsRelayTimeouts = CardsRelayTimeouts(),
    private val baseUrlOverride: String? = null
) {
    companion object {
        private val log = LoggerFactory.getLogger(CardsRelayRemoteDataSource::class.java)
    }

    private val baseUrl: String
        get() = baseUrlOverride ?: if (walletData.networkId == DashNetworks.MAINNET) {
            CardsRelayConstants.BASE_URL
        } else {
            CardsRelayConstants.DEV_BASE_URL
        }

    fun <Api> buildApi(api: Class<Api>, authenticator: TokenAuthenticator): Api {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(getOkHttpClient(authenticator))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(api)
    }

    /**
     * CardsRelay refresh tokens are single use: a refresh whose outcome is unknown is retried once
     * with the same token, after [CardsRelayTimeouts.refreshRetryDelay].
     */
    fun buildTokenAuthenticator(): TokenAuthenticator = TokenAuthenticator(
        buildTokenApi(),
        config,
        retryUnconfirmedRefresh = true,
        retryDelay = timeouts.refreshRetryDelay
    )

    private fun buildTokenApi(): CTXSpendTokenApi {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(getOkHttpClient(includeAuthorization = false, callTimeout = timeouts.refreshCall))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(CTXSpendTokenApi::class.java)
    }

    private fun getOkHttpClient(
        authenticator: Authenticator? = null,
        includeAuthorization: Boolean = true,
        callTimeout: Duration = timeouts.call
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(HeadersInterceptor(config, includeAuthorization, CardsRelayConstants.CLIENT_ID))
            .addInterceptor(ErrorHandlingInterceptor(ServiceName.CardsRelay))
            .connectTimeout(20.seconds.toJavaDuration())
            .callTimeout(callTimeout.toJavaDuration())
            .readTimeout(20.seconds.toJavaDuration())
            .also { client ->
                authenticator?.let { client.authenticator(it) }
                // Request lines and status codes only: bodies carry access and refresh tokens, the
                // login email, card numbers and pins, none of which belong in the device log.
                val logging = HttpLoggingInterceptor { message -> log.info(message) }
                logging.redactHeader("Authorization")
                logging.level = HttpLoggingInterceptor.Level.BASIC
                client.addInterceptor(logging)
            }
            .build()
    }
}
