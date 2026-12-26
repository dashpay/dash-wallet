/*
 * Copyright 2022 Dash Core Group.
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

package org.dash.wallet.features.exploredash.utils

import android.content.Context
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.dash.wallet.common.util.security.EncryptionProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Token and account state for a CTX-style DashSpend API. Open so another service with the same
 * login, token and order endpoints (CardsRelay) keeps its own state in its own preferences file
 * under the same keys.
 */
@Singleton
open class CTXSpendConfig protected constructor(
    context: Context,
    walletDataProvider: WalletDataProvider,
    encryptionProvider: EncryptionProvider,
    preferencesName: String
) : BaseConfig(context, preferencesName, walletDataProvider, encryptionProvider) {
    @Inject constructor(
        context: Context,
        walletDataProvider: WalletDataProvider,
        encryptionProvider: EncryptionProvider
    ) : this(context, walletDataProvider, encryptionProvider, PREFERENCES_NAME)

    companion object {
        const val PREFERENCES_NAME = "ctxspend"

        val PREFS_KEY_ACCESS_TOKEN = stringPreferencesKey("last_ctx_spend_access_token")
        val PREFS_KEY_REFRESH_TOKEN = stringPreferencesKey("last_ctx_spend_refresh_token")
        val PREFS_KEY_ACCESS_TOKEN_TIME = longPreferencesKey("last_ctx_spend_access_token_time")
        val PREFS_KEY_REFRESH_TOKEN_TIME = longPreferencesKey("last_ctx_spend_refresh_token_time")
        val PREFS_KEY_CTX_PAY_EMAIL = stringPreferencesKey("ctx_spend_email")
        val PREFS_DEVICE_UUID = stringPreferencesKey("device_uuid")
        val PREFS_LAST_PURCHASE_START = longPreferencesKey("last_purchase_start")
    }

    // Serializes the token writes with what ends a session: a write that passed its check is done before the clear
    private val sessionMutex = Mutex()

    /** Identifies the signed-in session: another one after a sign-in, a sign-out or a wallet reset. */
    private var session: Int = 0

    /** For work whose result is not to be used once the session it began in has ended. */
    suspend fun currentSession(): Int = sessionMutex.withLock { session }

    /** The tokens and the session they belong to. */
    class SessionTokens(val session: Int, val accessToken: String?, val refreshToken: String?)

    /** One read of them all, never the tokens of a session that is being cleared with the number of the next. */
    suspend fun sessionTokens(): SessionTokens = sessionMutex.withLock {
        SessionTokens(session, getSecuredData(PREFS_KEY_ACCESS_TOKEN), getSecuredData(PREFS_KEY_REFRESH_TOKEN))
    }

    /**
     * Saves the tokens of a sign-in or, with [ofSession] (from the [sessionTokens] it was asked with), of a refresh.
     *
     * @return false, with nothing saved, when [ofSession] has ended meanwhile: the tokens would sign the user,
     *   or the wallet that replaced theirs, in to the old account
     */
    suspend fun saveTokenState(
        accessToken: String,
        refreshToken: String? = null,
        now: Long = System.currentTimeMillis(),
        ofSession: Int? = null
    ): Boolean = withContext(NonCancellable) {
        sessionMutex.withLock {
            if (ofSession == null) {
                session++
            } else if (ofSession != session) {
                return@withContext false
            }
            setSecuredData(PREFS_KEY_ACCESS_TOKEN, accessToken)
            set(PREFS_KEY_ACCESS_TOKEN_TIME, now)

            if (!refreshToken.isNullOrBlank()) {
                setSecuredData(PREFS_KEY_REFRESH_TOKEN, refreshToken)
                set(PREFS_KEY_REFRESH_TOKEN_TIME, now)
            }
            true
        }
    }

    /** Signs out; with [ofSession], only if that session has not ended meanwhile. */
    suspend fun clearTokenState(ofSession: Int? = null) = withContext(NonCancellable) {
        sessionMutex.withLock {
            if (ofSession != null && ofSession != session) return@withContext
            session++
            setSecuredData(PREFS_KEY_ACCESS_TOKEN, "")
            setSecuredData(PREFS_KEY_REFRESH_TOKEN, "")
            set(PREFS_KEY_ACCESS_TOKEN_TIME, 0L)
            set(PREFS_KEY_REFRESH_TOKEN_TIME, 0L)
        }
    }

    /** Also what a wallet reset calls. */
    override suspend fun clearAll() = sessionMutex.withLock {
        session++
        super.clearAll()
    }
}
