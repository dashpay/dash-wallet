/*
 * Copyright 2021 Dash Core Group.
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
package org.dash.wallet.features.exploredash.network.authenticator

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenResponse
import org.dash.wallet.features.exploredash.network.service.ctxspend.CTXSpendTokenApi
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.utils.CTXSpendConfig
import org.slf4j.LoggerFactory
import retrofit2.HttpException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Renews the access token on a 401 and retries the request once.
 *
 * [retryUnconfirmedRefresh] is for CardsRelay, whose refresh tokens are single use: a refresh that
 * ends in a timeout, a dropped connection or a 5xx may or may not have spent the token, and CardsRelay
 * honours one retry with the same token within 60 seconds of the call that spent it. Any later reuse
 * revokes the whole token family. So such a failure is retried once, at once (after [retryDelay]).
 * A connection that was never made sent nothing, and a 4xx was answered, so neither is retried.
 */
class TokenAuthenticator(
    private val tokenApi: CTXSpendTokenApi,
    private val config: CTXSpendConfig,
    private val retryUnconfirmedRefresh: Boolean = false,
    private val retryDelay: Duration = 1.seconds
) : Authenticator {
    @Inject constructor(tokenApi: CTXSpendTokenApi, config: CTXSpendConfig) : this(tokenApi, config, false)

    companion object {
        private val log = LoggerFactory.getLogger(TokenAuthenticator::class.java)

        // Shared across every TokenAuthenticator instance (the OkHttp retry path plus the
        // DI/factory-built instances) so concurrent refreshes are serialized against the
        // single shared token store. Without this, a refresh that loses the race could
        // receive a 401 for an already-rotated refresh token and clear tokens that another
        // caller just saved.
        private val tokenMutex = Mutex()
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.responseCount >= 2) {
            return null
        }

        return runBlocking {
            refreshAccessToken(response.request.accessToken)
                ?.let { response.request.withAccessToken(it) }
        }
    }

    /**
     * Refreshes the access token under a process-wide lock and persists the result, so the
     * OkHttp retry path and explicit [CTXSpendRepository.refreshToken] calls never issue
     * overlapping refreshes.
     *
     * @param staleAccessToken the rejected access token, when known (the OkHttp retry path).
     *   If another caller already rotated the token, the freshly stored token is returned
     *   without a network call. Pass null to force a refresh.
     * @return the valid access token, or null when the refresh token was rejected (state is
     *   cleared), the refresh failed transiently (state is preserved), or the user signed out or
     *   in again while it ran (that newer state is left alone). With
     *   [retryUnconfirmedRefresh], a failure that may have spent the token is retried once first.
     */
    suspend fun refreshAccessToken(staleAccessToken: String? = null): String? = tokenMutex.withLock {
        val currentAccessToken = config.getSecuredData(CTXSpendConfig.PREFS_KEY_ACCESS_TOKEN)

        if (staleAccessToken != null && !currentAccessToken.isNullOrBlank() && currentAccessToken != staleAccessToken) {
            return@withLock currentAccessToken
        }

        // The refresh suspends (and may retry), while sign-out and sign-in write the token store without
        // this lock. Every write below first checks that the store still holds the token this refresh
        // sent, so a late result never revives a signed-out session or overwrites a newer sign-in.
        val sentRefreshToken = config.getSecuredData(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN) ?: ""
        suspend fun sameSession() =
            (config.getSecuredData(CTXSpendConfig.PREFS_KEY_REFRESH_TOKEN) ?: "") == sentRefreshToken

        try {
            withContext(NonCancellable) {
                val tokenResponse = try {
                    requestToken(sentRefreshToken)
                } catch (e: Exception) {
                    if (!retryUnconfirmedRefresh || !e.mayHaveSpentToken()) {
                        throw e
                    }
                    // the one retry CardsRelay honours, well inside its 60 second window
                    log.warn("token refresh outcome unknown ({}); retrying once", e::class.java.simpleName)
                    delay(retryDelay)
                    if (!sameSession()) {
                        log.info("signed out or in again during the token refresh; not retrying")
                        return@withContext null
                    }
                    requestToken(sentRefreshToken)
                }
                val accessToken = tokenResponse?.accessToken?.takeIf { it.isNotBlank() }
                    ?: return@withContext null

                if (!sameSession()) {
                    log.info("signed out or in again during the token refresh; dropping its result")
                    return@withContext null
                }
                config.saveTokenState(accessToken, tokenResponse.refreshToken)
                accessToken
            }
        } catch (e: Exception) {
            // Only a genuine refresh-token rejection drops the session. The refresh endpoint
            // returns HTTP 401 for that case, which ErrorHandlingInterceptor's /refresh-token
            // passthrough surfaces as an HttpException; any other failure is treated as
            // transient and the tokens are kept so the user stays signed in.
            if (e.isRefreshTokenRejected() && sameSession()) {
                config.clearTokenState()
            }
            null
        }
    }

    private suspend fun requestToken(refreshToken: String): RefreshTokenResponse? =
        tokenApi.refreshToken(RefreshTokenRequest(refreshToken = refreshToken))

    private val Response.responseCount: Int
        get() {
            var result = 1
            var priorResponse = this.priorResponse
            while (priorResponse != null) {
                result++
                priorResponse = priorResponse.priorResponse
            }
            return result
        }

    private val Request.accessToken: String?
        get() = header("Authorization")
            ?.takeIf { it.startsWith("Bearer ") }
            ?.removePrefix("Bearer ")
            ?.takeIf { it.isNotBlank() }

    private fun Request.withAccessToken(accessToken: String): Request =
        newBuilder()
            .header("Authorization", "Bearer $accessToken")
            .build()

    private fun Exception.isRefreshTokenRejected(): Boolean =
        this is HttpException && code() == 401

    /**
     * True when the refresh may have reached the server and spent the token without the wallet seeing
     * the new one: a 5xx, a timeout or a dropped connection. False for a 4xx (answered) and for a
     * connection that was never made (nothing sent).
     */
    private fun Exception.mayHaveSpentToken(): Boolean = when (this) {
        is CTXSpendException -> errorCode?.let { it in 500..599 } ?: false
        is HttpException -> code() in 500..599
        is UnknownHostException, is ConnectException, is NoRouteToHostException -> false
        is IOException -> true
        else -> false
    }
}
