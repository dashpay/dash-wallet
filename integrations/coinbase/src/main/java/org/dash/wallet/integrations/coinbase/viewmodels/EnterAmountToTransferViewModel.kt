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

package org.dash.wallet.integrations.coinbase.viewmodels

import androidx.lifecycle.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.SingleLiveEvent
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.getDashBalance
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.money.MoneyFormat
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.util.*
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.util.GenericUtils
import org.dash.wallet.integrations.coinbase.CoinbaseConstants
import org.dash.wallet.integrations.coinbase.model.CoinbaseToDashExchangeRateUIModel
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class EnterAmountToTransferViewModel @Inject constructor(
    var exchangeRates: ExchangeRatesProvider,
    var configuration: Configuration,
    walletDataProvider: WalletDataProvider,
    blockchainStateProvider: BlockchainStateProvider,
    walletUIConfig: WalletUIConfig
) : ViewModel() {

    var coinbaseExchangeRate: CoinbaseToDashExchangeRateUIModel? = null
    private var maxAmountInDashWalletFormatted: String = CoinbaseConstants.VALUE_ZERO
    private val dashFormat = MoneyFormat().withLocale(GenericUtils.getDeviceLocale())
        .noCode().minDecimals(6).optionalDecimals()
    val decimalSeparator =
        DecimalFormatSymbols.getInstance(GenericUtils.getDeviceLocale()).decimalSeparator
    private val format = Constants.SEND_PAYMENT_LOCAL_MONEY_FORMAT.noCode()

    var fiatAmount: FiatValue? = null
    var fiatBalance: String = ""
    var inputValue: String = CoinbaseConstants.VALUE_ZERO
    var isMaxAmountSelected: Boolean = false
    var formattedValue: String = ""
    val onContinueTransferEvent = SingleLiveEvent<Pair<FiatValue, Dash>>()
    var isFiatSelected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
            }
        }

    private val _isTransferFromWalletToCoinbase = MutableStateFlow(false)
    val transferDirectionState: LiveData<Boolean>
        get() = _isTransferFromWalletToCoinbase.asLiveData()

    private val _dashBalanceInWallet = MutableStateFlow(walletDataProvider.getDashBalance())
    val dashBalanceInWalletState: StateFlow<Dash>
        get() = _dashBalanceInWallet

    var localCurrencyCode: String = Constants.USD_CURRENCY
        private set

    private val _localCurrencyExchangeRate = MutableLiveData<ExchangeRate?>()
    val localCurrencyExchangeRate: LiveData<ExchangeRate?>
        get() = _localCurrencyExchangeRate

    private val _enteredConvertDashAmount = MutableLiveData<Pair<FiatValue, Dash>>()
    val enteredConvertDashAmount: LiveData<Pair<FiatValue, Dash>>
        get() = _enteredConvertDashAmount

    private val _isBlockchainSynced = MutableLiveData<Boolean>()
    private var lastPostedSynced: Boolean? = null
    val isBlockchainSynced: LiveData<Boolean>
        get() = _isBlockchainSynced

    /**
     * The chain is at the tip. A Max transfer out of the wallet needs this even after the
     * wallet's first scan: it sends whatever the wallet holds when it runs, and the send
     * refuses it during a catch-up.
     */
    var isChainFullySynced: Boolean = false
        private set

    private val _isBlockchainSyncFailed = MutableLiveData<Boolean>()
    val isBlockchainSyncFailed: LiveData<Boolean>
        get() = _isBlockchainSyncFailed

    val dashWalletEmptyCallback = SingleLiveEvent<Unit>()
    val removeBannerCallback = SingleLiveEvent<Unit>()
    val keyboardStateCallback = MutableLiveData<Boolean>()

    init {
        setDashWalletBalance()
        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .onEach { localCurrencyCode = it }
            .flatMapLatest(exchangeRates::observeExchangeRate)
            .onEach(_localCurrencyExchangeRate::postValue)
            .launchIn(viewModelScope)

        blockchainStateProvider.observeState()
            .filterNotNull()
            .combine(blockchainStateProvider.observeFirstSyncDone()) { state, firstSyncDone ->
                updateSyncStatus(state, firstSyncDone)
            }
            .launchIn(viewModelScope)
    }

    private fun updateSyncStatus(state: BlockchainState, firstSyncDone: Boolean) {
        // The same rule as the Send screen: once the wallet has finished its first scan, a
        // catch-up does not block a transfer out of the wallet; a sync failure still does.
        val synced = !state.blocksFixedPayment(firstSyncDone)
        isChainFullySynced = state.isSynced()
        // Compared with the last value posted, not the last delivered: a second change made
        // before the first post reaches the main thread was dropped (thepastaclaw on #1721).
        if (lastPostedSynced != synced) {
            lastPostedSynced = synced
            _isBlockchainSynced.postValue(synced)
        }

        _isBlockchainSyncFailed.postValue(state.syncFailed())
    }

    private fun setDashWalletBalance() {
        maxAmountInDashWalletFormatted = dashFormat.minDecimals(0)
            .optionalDecimals(0, 8).format(dashBalanceInWalletState.value).toString()
    }

    fun applyNewValue(value: String, monetaryCode: String): String {
        inputValue = value.ifEmpty { CoinbaseConstants.VALUE_ZERO }
        val isFraction = inputValue.indexOf(decimalSeparator) > -1
        val lengthOfDecimalPart = inputValue.length - inputValue.indexOf(decimalSeparator)

        return if (localCurrencyCode == monetaryCode) {
            val cleanedValue = GenericUtils.formatFiatWithoutComma(inputValue)
            fiatAmount = FiatValue.parseFiat(localCurrencyCode, cleanedValue)
            val localCurrencySymbol = GenericUtils.getLocalCurrencySymbol(localCurrencyCode)

            fiatBalance = if (isFraction && lengthOfDecimalPart > 2) {
                format.format(fiatAmount!!).toString()
            } else {
                inputValue
            }
            if (fiatAmount!!.isCurrencyFirst()) {
                "$localCurrencySymbol $fiatBalance"
            } else {
                "$fiatBalance $localCurrencySymbol"
            }
        } else {
            val rawFormattedValue = if (inputValue.contains("E")) {
                DecimalFormat("########.########").format(inputValue.toDouble())
            } else {
                inputValue
            }
            
            // Limit to 8 decimal places max using BigDecimal for proper rounding
            formattedValue = if (rawFormattedValue.endsWith(".") || rawFormattedValue.isEmpty()) {
                // Don't process incomplete decimal entries
                rawFormattedValue
            } else if (isFraction && lengthOfDecimalPart <= 8) {
                // Preserve input format for incomplete decimal entries like "0.0"
                rawFormattedValue
            } else {
                try {
                    val bigDecimal = rawFormattedValue.toBigDecimal()
                    bigDecimal.setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                } catch (e: Exception) {
                    rawFormattedValue
                }
            }
            "$formattedValue $monetaryCode"
        }
    }

    val hasBalance: Boolean
        get() {
            if (inputValue.isEmpty()) return false
            if (inputValue == CoinbaseConstants.VALUE_ZERO) return false
            
            // Allow incomplete decimal entries like "0." or "0.0" to keep UI responsive
            if (inputValue.endsWith(".") || inputValue.matches(Regex("0\\.0+"))) {
                return false
            }
            
            return (inputValue.toBigDecimalOrNull() ?: BigDecimal.ZERO) > BigDecimal.ZERO
        }

    fun setOnTransferDirectionListener(walletToCoinbase: Boolean) {
        // there must be a non-zero balance
        if (!walletToCoinbase && dashBalanceInWalletState.value.isZero) {
            dashWalletEmptyCallback.call()
            return
        }
        _isTransferFromWalletToCoinbase.value = !walletToCoinbase
    }

    val maxValue: String
        get() {
            val amount = if (_isTransferFromWalletToCoinbase.value) {
                maxAmountInDashWalletFormatted
            } else {
                maxAmountCoinbaseAccount
            }
            val cleanedValue = if (isFiatSelected) {
                applyCoinbaseExchangeRate(amount)
            } else {
                amount
            }

            return cleanedValue
        }

    private val maxAmountCoinbaseAccount: String
        get() = coinbaseExchangeRate?.coinbaseAccount?.availableBalance?.value ?: CoinbaseConstants.VALUE_ZERO

    private fun applyCoinbaseExchangeRate(amount: String): String {
        return coinbaseExchangeRate?.let { uiModel ->
            val cleanedValue = amount
                .replace(',', '.') // TODO: the amount sometimes comes here with a comma as decimal separator.
                // TODO: it's better to identify the root of this and replace in there to prevent this problem from appearing anywhere else.
                .toBigDecimal() / uiModel.currencyToDashExchangeRate
            cleanedValue.setScale(8, RoundingMode.HALF_UP).toPlainString()
        } ?: CoinbaseConstants.VALUE_ZERO
    }

    fun applyExchangeRateToFiat(fiatValue: FiatValue): Dash {
        return coinbaseExchangeRate?.let {
            val cleanedValue = fiatValue.toBigDecimal() * it.currencyToDashExchangeRate
            val plainValue = cleanedValue.setScale(8, RoundingMode.HALF_UP).toPlainString()
            try {
                Dash.parse(plainValue)
            } catch (x: Exception) {
                Dash.ZERO
            }
        } ?: Dash.ZERO
    }

    private val applyCoinbaseExchangeRateToFiat: String
        get() {
            val cleanedValue = scaleValue(inputValue)
            val dashAmount = toCoin(cleanedValue)

            return if (dashAmount.isZero) {
                CoinbaseConstants.VALUE_ZERO.toBigDecimal()
                    .toPlainString()
            } else {
                cleanedValue
            }
        }

    private val amountInDash: Dash
        get() {
            val scaledValue = scaleValue(inputValue)
            return if (scaledValue.isEmpty()) {
                Dash.ZERO
            } else {
                toCoin(scaledValue)
            }
        }

    private val coinbaseExchangeRateAppliedOnInput: String
        get() = applyCoinbaseExchangeRate(inputValue)

    val formatInput: String
        get() {
            return if ((inputValue.toBigDecimalOrNull() ?: BigDecimal.ZERO) > BigDecimal.ZERO) {
                if (isFiatSelected) {
                    coinbaseExchangeRateAppliedOnInput
                } else {
                    applyCoinbaseExchangeRateToFiat
                }
            } else {
                inputValue
            }
        }

    fun setBalanceForWallet() {
        if (hasBalance) {
            val dashAmt = if (isFiatSelected) {
                amountInDash
            } else {
                toCoin(inputValue)
            }
            val formatDash = dashFormat.format(dashAmt).toString()
            val rateApplied = applyCoinbaseExchangeRate(formatDash)
            val fiatAmt = FiatValue.parseFiat(localCurrencyCode, rateApplied)

            _enteredConvertDashAmount.value = Pair(fiatAmt, dashAmt)
        } else {
            _enteredConvertDashAmount.value =
                Pair(FiatValue.parseFiat(localCurrencyCode, CoinbaseConstants.VALUE_ZERO), Dash.ZERO)
        }
    }

    fun getCoinbaseBalanceInFiatFormat(dashAmt: String): String = getFiat(dashAmt).toFormattedString()

    fun getExchangeRate(): ExchangeRate? {
        return coinbaseExchangeRate?.let {
            val rate = BigDecimal.ONE.divide(it.currencyToDashExchangeRate, 10, RoundingMode.HALF_UP)
            ExchangeRate(localCurrencyCode, rate.toString()).takeIf { it.fiat.isPositive }
        }
    }

    private fun scaleValue(valueToScale: String): String {
        return coinbaseExchangeRate?.let {
            val cleanedValue = valueToScale.toBigDecimal() * it.currencyToDashExchangeRate
            cleanedValue.setScale(8, RoundingMode.HALF_UP).toPlainString()
        } ?: ""
    }

    private fun toCoin(inputVal: String) : Dash {
        val formattedValue = GenericUtils.formatFiatWithoutComma(inputVal)
        return try {
            Dash.parse(formattedValue)
        } catch (x: Exception) {
            Dash.ZERO
        }
    }

    private fun getFiat(dashValue: String): FiatValue {
        val rateApplied = applyCoinbaseExchangeRate(dashValue)
        val formattedValue = GenericUtils.formatFiatWithoutComma(rateApplied)
        return FiatValue.parseFiat(localCurrencyCode, formattedValue)
    }
}
