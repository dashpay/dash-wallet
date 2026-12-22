/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.integrations.uphold.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.securepreferences.SecurePreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.freshReceiveAddressStringOffMain
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.money.MoneyFormat
import org.dash.wallet.common.money.dashToFiat
import org.dash.wallet.common.money.moneyFormat
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.util.toDash
import org.dash.wallet.integrations.uphold.api.TopperClient
import org.dash.wallet.integrations.uphold.api.UpholdClient
import org.dash.wallet.integrations.uphold.api.checkCapabilities
import org.dash.wallet.integrations.uphold.api.getAccessToken
import org.dash.wallet.integrations.uphold.api.getDashBalance
import org.dash.wallet.integrations.uphold.api.isAuthenticated
import org.dash.wallet.integrations.uphold.api.loadPrefs
import org.dash.wallet.integrations.uphold.api.revokeAccessToken
import org.dash.wallet.integrations.uphold.data.UpholdConstants
import org.dash.wallet.integrations.uphold.data.UpholdException
import org.slf4j.LoggerFactory
import retrofit2.HttpException
import javax.inject.Inject

data class UpholdPortalUIState(
    val balance: Dash = Dash.ZERO,
    val fiatBalance: FiatValue? = null,
    val isBalanceUpdating: Boolean = false,
    val isUserLoggedIn: Boolean = false,
    val errorCode: Int? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UpholdViewModel @Inject constructor(
    private val upholdClient: UpholdClient,
    private val analytics: AnalyticsService,
    private val globalConfig: Configuration,
    private val walletUIConfig: WalletUIConfig,
    private val topperClient: TopperClient,
    private val walletData: WalletDataProvider,
    exchangeRatesProvider: ExchangeRatesProvider
) : ViewModel() {
    companion object {
        private val log = LoggerFactory.getLogger(UpholdViewModel::class.java)
    }

    private var exchangeRate: ExchangeRate? = null

    private val _uiState = MutableStateFlow(UpholdPortalUIState(isUserLoggedIn = upholdClient.isAuthenticated))
    val uiState: StateFlow<UpholdPortalUIState> = _uiState.asStateFlow()

    val balanceFormat: MoneyFormat
        get() = globalConfig.moneyFormat.noCode()

    init {
        globalConfig.lastUpholdBalance?.let { balance ->
            _uiState.update { it.copy(balance = Dash.parse(balance)) }
        }

        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .flatMapLatest(exchangeRatesProvider::observeExchangeRate)
            .onEach { rate ->
                exchangeRate = rate
                val fiatBalance = exchangeRate?.dashToFiat(_uiState.value.balance)
                _uiState.update { it.copy(fiatBalance = fiatBalance) }
            }
            .launchIn(viewModelScope)

        upholdClient.rawPreferences.registerOnSharedPreferenceChangeListener { _, prefName ->
            if (prefName == SecurePreferences.hashPrefKey(UpholdClient.UPHOLD_ACCESS_TOKEN)) {
                _uiState.update { it.copy(isUserLoggedIn = upholdClient.isAuthenticated) }
            }
        }

        // isUserLoggedIn starts from a check that only sees a token is stored
        // (no key derivation on Main). Re-read it once the encrypted prefs are
        // loaded off Main: a token that cannot be decrypted then no longer
        // counts, and the load changes nothing in the file, so the listener
        // above would not report it.
        viewModelScope.launch { resolveLogin() }
    }

    /**
     * Loads the encrypted prefs off Main, publishes the login state they give
     * and returns it. Until then isUserLoggedIn may come from the check that
     * only sees a token is stored, so the portal calls this before it acts on
     * that state. Prefs that cannot be loaded count as logged out.
     */
    suspend fun resolveLogin(): Boolean {
        val loggedIn = try {
            upholdClient.loadPrefs()
            upholdClient.isAuthenticated
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            log.warn("failed to load the Uphold prefs: {}", ex.javaClass.simpleName)
            false
        }
        _uiState.update { it.copy(isUserLoggedIn = loggedIn) }
        return loggedIn
    }

    suspend fun refreshBalance() {
        try {
            _uiState.update { it.copy(isBalanceUpdating = true) }
            // isUserLoggedIn may still come from the check that only sees a
            // token is stored. A token that cannot be decrypted must not send a
            // request: its 401 would clear whatever token is stored by then.
            if (!resolveLogin()) {
                _uiState.update { it.copy(isBalanceUpdating = false) }
                return
            }
            val balance = upholdClient.getDashBalance()
            globalConfig.lastUpholdBalance = balance.toString()
            val dash = balance.toDash()
            val fiatBalance = exchangeRate?.dashToFiat(dash)
            _uiState.update { it.copy(balance = dash, fiatBalance = fiatBalance, isBalanceUpdating = false) }
        } catch (ex: CancellationException) {
            // Cancelled while the prefs load (the fragment's scope ended): the
            // retained state must not keep showing a refresh that stopped.
            _uiState.update { it.copy(isBalanceUpdating = false) }
            throw ex
        } catch (ex: Exception) {
            log.error("Error refreshing balance: ${ex.message}")

            if (ex is UpholdException) {
                if (ex.code == 401) {
                    _uiState.update { it.copy(isUserLoggedIn = false, isBalanceUpdating = false) }
                } else {
                    _uiState.update { it.copy(errorCode = ex.code, isBalanceUpdating = false) }
                }
            } else {
                _uiState.update { it.copy(errorCode = -1, isBalanceUpdating = false) }
            }
        }
    }

    suspend fun onAuthResult(code: String, state: String) {
        if (upholdClient.encryptionKey.equals(state)) {
            try {
                upholdClient.getAccessToken(code)
                _uiState.update { it.copy(isUserLoggedIn = true) }
                refreshBalance()
                checkCapabilities()
            } catch (ex: Exception) {
                log.error("Error obtaining Uphold access token: ${ex.message}")

                if (ex is HttpException) {
                    _uiState.update { it.copy(errorCode = ex.code()) }
                }
            }
        } else {
            log.error("Uphold state does not match the encryption key")
            _uiState.update { it.copy(errorCode = -1) }
        }
    }

    suspend fun checkCapabilities() {
        try {
            upholdClient.checkCapabilities()
        } catch (ex: Exception) {
            log.error("Error obtaining capabilities: " + ex.message)
        }
    }

    fun revokeUpholdAccessToken() {
        viewModelScope.launch {
            analytics.logEvent(AnalyticsConstants.Uphold.DISCONNECT, mapOf())

            try {
                upholdClient.revokeAccessToken()
                _uiState.update { it.copy(isUserLoggedIn = false) }
            } catch (ex: Exception) {
                log.error("Error revoking Uphold access token: " + ex.message)
                val errorCode = if (ex is HttpException) ex.code() else -1

                if (errorCode == 401) {
                    _uiState.update { it.copy(isUserLoggedIn = false) }
                } else {
                    _uiState.update { it.copy(errorCode = errorCode) }
                }
            }
        }
    }

    fun getLinkAccountUrl(): String {
        return String.format(UpholdConstants.INITIAL_URL, upholdClient.encryptionKey)
    }

    suspend fun topperBuyUrl(walletName: String): String {
        return topperClient.getOnRampUrl(
            walletUIConfig.getExchangeCurrencyCode(),
            // Off-main: callers launch this from lifecycleScope (Main), and the
            // underlying freshReceiveAddress() forces a synchronous full-wallet save.
            walletData.freshReceiveAddressStringOffMain(),
            walletName
        )
    }

    fun logEvent(eventName: String) {
        analytics.logEvent(eventName, mapOf())
    }

    fun errorHandled() {
        _uiState.update { it.copy(errorCode = null) }
    }
}
