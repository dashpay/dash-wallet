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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Builds the CardsRelay clients. Its login, token and error conventions match CTX's, so this reuses
 * [HeadersInterceptor], [TokenAuthenticator] and [CTXSpendTokenApi] with CardsRelay's own config.
 */
class CardsRelayRemoteDataSource(
    private val config: CardsRelayConfig,
    private val walletData: WalletDataProvider
) {
    companion object {
        private val log = LoggerFactory.getLogger(CardsRelayRemoteDataSource::class.java)
    }

    private val baseUrl: String
        get() = if (walletData.networkId == DashNetworks.MAINNET) {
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

    fun buildTokenApi(): CTXSpendTokenApi {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(getOkHttpClient(includeAuthorization = false))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(CTXSpendTokenApi::class.java)
    }

    private fun getOkHttpClient(
        authenticator: Authenticator? = null,
        includeAuthorization: Boolean = true
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(HeadersInterceptor(config, includeAuthorization, CardsRelayConstants.CLIENT_ID))
            .addInterceptor(ErrorHandlingInterceptor(ServiceName.CardsRelay))
            .connectTimeout(20.seconds.toJavaDuration())
            .callTimeout(20.seconds.toJavaDuration())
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
