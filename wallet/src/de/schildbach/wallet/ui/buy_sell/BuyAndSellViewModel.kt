/*
 * Copyright 2021 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.schildbach.wallet.ui.buy_sell

import androidx.lifecycle.*
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.data.BuyAndSellDashServicesModel
import de.schildbach.wallet.data.ServiceStatus
import de.schildbach.wallet.data.ServiceType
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
import org.bitcoinj.core.Coin
import org.bitcoinj.utils.ExchangeRate
import org.dash.wallet.common.money.MonetaryFormat
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.data.freshReceiveAddressStringOffMain
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.integrations.coinbase.repository.CoinBaseRepository
import org.dash.wallet.integrations.coinbase.utils.CoinbaseConfig
import org.dash.wallet.integrations.maya.api.DispatchingSwapProvider
import org.dash.wallet.integrations.maya.utils.SwapBackend
import org.dash.wallet.integrations.uphold.api.TopperClient
import org.dash.wallet.integrations.uphold.api.UpholdClient
import org.dash.wallet.integrations.uphold.api.getDashBalance
import org.dash.wallet.integrations.uphold.api.hasValidCredentials
import org.dash.wallet.integrations.uphold.api.isAuthenticated
import org.dash.wallet.integrations.uphold.api.loadPrefs
import org.slf4j.LoggerFactory
import javax.inject.Inject
import de.schildbach.wallet.util.toDashjFiat

data class BuyAndSellUIState(
    val servicesList: List<BuyAndSellDashServicesModel> = BuyAndSellDashServicesModel.getBuyAndSellDashServicesList(),
    val isConnected: Boolean = true,
    val balanceFormat: MonetaryFormat = MonetaryFormat().noCode(),
    val isCoinbaseAuthenticated: Boolean = false,
    val hasValidCredentials: Boolean = true
)

/**
 * @author Eric Britten
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BuyAndSellViewModel @Inject constructor(
    private val coinBaseRepository: CoinBaseRepository,
    val config: Configuration,
    private val coinbaseConfig: CoinbaseConfig,
    val analytics: AnalyticsService,
    private val upholdClient: UpholdClient,
    private val topperClient: TopperClient,
    private val networkState: NetworkStateInt,
    exchangeRates: ExchangeRatesProvider,
    private val walletData: WalletData,
    private val walletUIConfig: WalletUIConfig,
    private val swapProvider: DispatchingSwapProvider
): ViewModel() {

    companion object {
        private const val ZERO_BALANCE = "0.0"
        private val log = LoggerFactory.getLogger(BuyAndSellViewModel::class.java)
    }

    private var currentExchangeRate: org.dash.wallet.common.data.entity.ExchangeRate? = null

    private val _uiState = MutableStateFlow(
        BuyAndSellUIState(
            balanceFormat = config.format.noCode(),
            isCoinbaseAuthenticated = coinBaseRepository.isAuthenticated,
            hasValidCredentials = upholdClient.hasValidCredentials &&
                coinBaseRepository.hasValidCredentials &&
                topperClient.hasValidCredentials
        )
    )
    val uiState: StateFlow<BuyAndSellUIState> = _uiState.asStateFlow()

    init {
        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .flatMapLatest(exchangeRates::observeExchangeRate)
            .onEach { exchangeRate ->
                currentExchangeRate = exchangeRate

                showRowBalance(ServiceType.UPHOLD, (config.lastUpholdBalance ?: "").ifEmpty { ZERO_BALANCE })
                showRowBalance(ServiceType.COINBASE, coinbaseBalanceString())
            }
            .launchIn(viewModelScope)

        networkState.isConnected
            .onEach { isConnected ->
                _uiState.update { it.copy(isConnected = isConnected) }
                updateServicesStatus()
                updateBalances()
            }
            .launchIn(viewModelScope)

        // The Uphold row starts from a check that only sees a token is stored
        // (no key derivation on Main). Re-read it once the encrypted prefs are
        // loaded off Main: a token that cannot be decrypted then no longer
        // counts, and nothing else would refresh the row before the next resume.
        // The balance needs no refresh here: updateUpholdBalance loads the prefs
        // itself before it decides.
        viewModelScope.launch {
            try {
                upholdClient.loadPrefs()
                updateServicesStatus()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                log.warn("failed to load the Uphold prefs: {}", ex.javaClass.simpleName)
            }
        }

        viewModelScope.launch {
            topperClient.refreshSupportedAssets()
            topperClient.refreshPaymentMethods()
        }
    }

    private fun setDashServiceList(list: List<BuyAndSellDashServicesModel>) {
        _uiState.update { it.copy(servicesList = list.sortedBy { m -> m.serviceStatus }) }
    }

    fun updateServicesStatus() {
        setDashServiceList(
            _uiState.value.servicesList.map { model ->
                val serviceStatus = getItemStatus(model.serviceType)
                if (serviceStatus != model.serviceStatus) {
                    model.copy(serviceStatus = serviceStatus)
                } else {
                    model
                }
            }
        )
    }

    fun updateBalances() {
        if (networkState.isConnected.value) {
            if (upholdClient.isAuthenticated) {
                updateUpholdBalance()
            }

            if (coinBaseRepository.isAuthenticated) {
                updateCoinbaseBalance()
            }
        }
    }

    private fun getItemStatus(service: ServiceType): ServiceStatus {
        var isAuthenticated = false
        var hasValidCredentials = false

        when (service) {
            ServiceType.TOPPER -> {
                hasValidCredentials = topperClient.hasValidCredentials
                isAuthenticated = false
            }
            ServiceType.UPHOLD -> {
                hasValidCredentials = upholdClient.hasValidCredentials
                isAuthenticated = upholdClient.isAuthenticated
            }
            ServiceType.COINBASE -> {
                hasValidCredentials = coinBaseRepository.hasValidCredentials
                isAuthenticated = coinBaseRepository.isAuthenticated
            }
            ServiceType.MAYA -> {
                hasValidCredentials = true
                isAuthenticated = false
            }
            ServiceType.SWAPKIT -> {
                hasValidCredentials = true
                isAuthenticated = false
            }
        }

        if (!hasValidCredentials) {
            return ServiceStatus.IDLE_DISCONNECTED
        }

        val hasNetwork = networkState.isConnected.value

        return if (isAuthenticated) {
            if (hasNetwork) ServiceStatus.CONNECTED else ServiceStatus.DISCONNECTED
        } else {
            if (hasNetwork) ServiceStatus.IDLE else ServiceStatus.IDLE_DISCONNECTED
        }
    }

    private fun showRowBalance(serviceType: ServiceType, amount: String) {
        val list = _uiState.value.servicesList.map { model ->
            if (model.serviceType == serviceType) {
                val balance = try {
                    Coin.parseCoin(amount)
                } catch (x: Exception) {
                    Coin.ZERO
                }

                val currentRate = currentExchangeRate

                if (currentRate == null) {
                    model.copy(balance = balance)
                } else {
                    val exchangeRate = ExchangeRate(Coin.COIN, currentRate.fiat.toDashjFiat())
                    val localValue = exchangeRate.coinToFiat(balance)
                    model.copy(balance = balance, localBalance = localValue)
                }
            } else {
                model
            }
        }
        setDashServiceList(list)
    }

    private fun updateCoinbaseBalance() {
        viewModelScope.launch {
            try {
                val account = coinBaseRepository.getUserAccount()
                coinbaseConfig.set(CoinbaseConfig.LAST_BALANCE, account.coinBalance().duffs)
                showRowBalance(ServiceType.COINBASE, account.availableBalance.value)
            } catch (ex: Exception) {
                showRowBalance(ServiceType.COINBASE, coinbaseBalanceString())
            }
        }
    }

    private fun updateUpholdBalance() {
        viewModelScope.launch {
            try {
                // The caller's check only sees that a token is stored. A token
                // that cannot be decrypted must not send a request: its 401
                // would clear whatever token is stored by then.
                upholdClient.loadPrefs()
                if (!upholdClient.isAuthenticated) {
                    return@launch
                }
                val balance = upholdClient.getDashBalance()
                config.lastUpholdBalance = balance.toString()
                showRowBalance(
                    ServiceType.UPHOLD,
                    balance.toString()
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                showRowBalance(ServiceType.UPHOLD, (config.lastUpholdBalance ?: "").ifEmpty { "0.0" })
            }
        }
    }

    fun logEnterUphold() {
        analytics.logEvent(
            if (upholdClient.isAuthenticated) {
                AnalyticsConstants.Uphold.ENTER_CONNECTED
            } else {
                AnalyticsConstants.Uphold.ENTER_DISCONNECTED
            },
            mapOf()
        )
    }

    fun logEnterCoinbase() {
        analytics.logEvent(
            if (coinBaseRepository.isAuthenticated) {
                AnalyticsConstants.Coinbase.ENTER_CONNECTED
            } else {
                AnalyticsConstants.Coinbase.ENTER_DISCONNECTED
            },
            mapOf()
        )
    }

    suspend fun topperBuyUrl(walletName: String): String {
        return topperClient.getOnRampUrl(
            walletUIConfig.getExchangeCurrencyCode(),
            // Off-main: callers launch this from lifecycleScope (Main), and
            // dashj's freshReceiveAddress() forces a synchronous full-wallet save.
            walletData.freshReceiveAddressStringOffMain(),
            walletName
        )
    }

    fun logEvent(eventName: String) {
        analytics.logEvent(eventName, mapOf())
    }

    /**
     * Switches the cross-chain swap backend before the user enters the Maya portal
     * screens. Both the Maya and SwapKit menu entries flow into the same UI; this
     * call decides which backend the ViewModels there will use.
     */
    fun setSwapBackend(backend: SwapBackend) {
        swapProvider.setBackend(backend)
    }

    private suspend fun coinbaseBalanceString(): String =
        Coin.valueOf(coinbaseConfig.get(CoinbaseConfig.LAST_BALANCE) ?: 0).toPlainString()
}
