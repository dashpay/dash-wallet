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

package org.dash.wallet.common.ui.enter_amount

import android.os.Bundle
import android.view.View
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.money.Monetary
import org.dash.wallet.common.money.ExchangeRate
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.R
import org.dash.wallet.common.databinding.FragmentEnterAmountBinding
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.toCoin
import org.dash.wallet.common.money.toDash
import org.dash.wallet.common.money.toFiatValue
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.exchange_rates.ExchangeRatesDialog
import org.dash.wallet.common.ui.segmented_picker.PickerDisplayMode
import org.dash.wallet.common.ui.segmented_picker.SegmentedOption
import org.dash.wallet.common.ui.segmented_picker.SegmentedPicker
import org.dash.wallet.common.ui.segmented_picker.SegmentedPickerStyle
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.util.GenericUtils
import java.text.DecimalFormatSymbols
import javax.inject.Inject

@AndroidEntryPoint
class EnterAmountFragment : Fragment(R.layout.fragment_enter_amount) {
    companion object {
        private const val ARG_INITIAL_AMOUNT = "initial_amount"
        private const val ARG_DASH_TO_FIAT = "dash_to_fiat"
        private const val ARG_MAX_BUTTON_VISIBLE = "max_visible"
        private const val ARG_SHOW_CURRENCY_SELECTOR_BUTTON = "show_currency_selector"
        private const val ARG_CURRENCY_OPTIONS_PICKER_VISIBLE = "currency_options_picker_visible"
        private const val ARG_SHOW_AMOUNT_RESULT_CONTAINER = "show_amount_result_container"
        private const val ARG_CURRENCY_CODE = "currency_code"
        private const val ARG_REQUIRE_PIN_MAX_BUTTON = "require_pin_max_button"
        private const val STATE_MAX_BEHIND_PIN = "max_behind_pin"

        @JvmStatic
        fun newInstance(
            dashToFiat: Boolean = false,
            initialAmount: Monetary? = null,
            isMaxButtonVisible: Boolean = true,
            showCurrencySelector: Boolean = true,
            isCurrencyOptionsPickerVisible: Boolean = true,
            showAmountResultContainer: Boolean = true,
            faitCurrencyCode: String? = null,
            requirePinForMaxButton: Boolean = false
        ): EnterAmountFragment {
            val args = bundleOf(
                ARG_DASH_TO_FIAT to dashToFiat,
                ARG_MAX_BUTTON_VISIBLE to isMaxButtonVisible,
                ARG_SHOW_CURRENCY_SELECTOR_BUTTON to showCurrencySelector,
                ARG_CURRENCY_OPTIONS_PICKER_VISIBLE to isCurrencyOptionsPickerVisible,
                ARG_SHOW_AMOUNT_RESULT_CONTAINER to showAmountResultContainer,
                ARG_CURRENCY_CODE to faitCurrencyCode,
                ARG_REQUIRE_PIN_MAX_BUTTON to requirePinForMaxButton
            )
            initialAmount?.let { args.putSerializable(ARG_INITIAL_AMOUNT, it) }

            return EnterAmountFragment().apply {
                arguments = args
            }
        }

        /** Neutral counterpart of [newInstance] for modules that don't depend on dashj. */
        @JvmStatic
        fun newInstanceDash(
            dashToFiat: Boolean = false,
            initialAmount: Dash? = null,
            isMaxButtonVisible: Boolean = true,
            showCurrencySelector: Boolean = true,
            isCurrencyOptionsPickerVisible: Boolean = true,
            showAmountResultContainer: Boolean = true,
            faitCurrencyCode: String? = null,
            requirePinForMaxButton: Boolean = false
        ): EnterAmountFragment = newInstance(
            dashToFiat,
            initialAmount?.toCoin(),
            isMaxButtonVisible,
            showCurrencySelector,
            isCurrencyOptionsPickerVisible,
            showAmountResultContainer,
            faitCurrencyCode,
            requirePinForMaxButton
        )
    }

    private val binding by viewBinding(FragmentEnterAmountBinding::bind)
    private val viewModel: EnterAmountViewModel by activityViewModels()
    @Inject lateinit var authManager: AuthenticationManager
    private val decimalSeparator = DecimalFormatSymbols.getInstance(GenericUtils.getDeviceLocale()).decimalSeparator
    private var pickedCurrencyOption by mutableIntStateOf(0)
    private var currencyOptions by mutableStateOf(
        listOf(SegmentedOption(Constants.USD_CURRENCY), SegmentedOption(Constants.DASH_CURRENCY))
    )

    var maxSelected: Boolean = false
        private set
    var didAuthorize: Boolean = false

    private val requirePinForBalance by lazy {
        requireArguments().getBoolean(ARG_REQUIRE_PIN_MAX_BUTTON)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The view model restores the amount: the host must know it is Max's ([clearMaxBehindPin]).
        maxSelected = savedInstanceState?.getBoolean(STATE_MAX_BEHIND_PIN) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MAX_BEHIND_PIN, requirePinForBalance && maxSelected)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val args = requireArguments()
        binding.maxButtonWrapper.isVisible = args.getBoolean(ARG_MAX_BUTTON_VISIBLE)
        binding.amountView.showCurrencySelector = args.getBoolean(ARG_SHOW_CURRENCY_SELECTOR_BUTTON)
        binding.amountView.showResultContainer = args.getBoolean(ARG_SHOW_AMOUNT_RESULT_CONTAINER)
        binding.currencyOptions.isVisible = args.getBoolean(ARG_CURRENCY_OPTIONS_PICKER_VISIBLE)

        args.getString(ARG_CURRENCY_CODE)?.let {
            viewModel.selectedCurrencyCode = it
        }

        val dashToFiat = args.getBoolean(ARG_DASH_TO_FIAT)
        binding.amountView.dashToFiat = dashToFiat

        if (args.containsKey(ARG_INITIAL_AMOUNT)) {
            val initialAmount = args.getSerializable(ARG_INITIAL_AMOUNT)
            when {
                initialAmount is Coin && dashToFiat -> {
                    viewModel._amount.value = initialAmount
                }
                initialAmount is Fiat && !dashToFiat -> {
                    viewModel._fiatAmount.value = initialAmount
                }
                else -> throw IllegalArgumentException("dashToFiat argument and type of initialAmount do not match")
            }
        }

        setupAmountView(dashToFiat)

        binding.keyboardView.onKeyboardActionListener = keyboardActionListener
        binding.continueBtn.setOnClickListener {
            if (binding.continueProgress.isVisible) return@setOnClickListener
            val dashAmount = binding.amountView.dashAmount
            val fiatAmount = binding.amountView.fiatAmount
            viewModel.onContinueEvent.value = Pair(dashAmount, fiatAmount)
            viewModel.onContinueDashEvent.value = Pair(dashAmount.toDash(), fiatAmount.toFiatValue())
        }

        viewModel.selectedExchangeRate.observe(viewLifecycleOwner) { rate ->
            binding.amountView.exchangeRate = if (rate != null) {
                currencyOptions = listOf(SegmentedOption(rate.currencyCode), SegmentedOption(Constants.DASH_CURRENCY))
                ExchangeRate(Coin.COIN, rate.fiat)
            } else {
                null
            }
        }

        viewModel.canContinue.observe(viewLifecycleOwner) { canContinue ->
            if (continueLoading) return@observe
            binding.continueBtn.isEnabled = if (!didAuthorize && requirePinForBalance && !viewModel.blockContinue) {
                viewModel.amount.value?.isPositive == true
            } else {
                canContinue
            }
        }
    }

    fun setViewDetails(continueText: String, keyboardHeader: View? = null) {
        lifecycleScope.launchWhenStarted {
            binding.continueBtn.text = continueText
            keyboardHeader?.let {
                binding.keyboardContainer.addView(keyboardHeader, 0)
                binding.keyboardHeaderDivider.isVisible = true
            }
        }
    }

    fun setError(errorText: String) {
        lifecycleScope.launchWhenStarted {
            binding.errorLabel.text = errorText
            binding.errorLabel.isVisible = errorText.isNotEmpty()
        }
    }

    /**
     * Show a progress circle on the continue button and DISABLE it — for
     * hosts whose action runs asynchronously after the tap. The disabled
     * state is sticky: [canContinue] emissions cannot re-enable the button
     * while loading (that observer would otherwise flip it back on within
     * milliseconds).
     */
    fun setContinueLoading(loading: Boolean) {
        continueLoading = loading
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.lifecycle.withStarted {
                binding.continueProgress.isVisible = loading
                binding.continueBtn.text = if (loading) "" else getString(R.string.button_continue)
                // isEnabled alone gives the app's standard disabled look: the
                // button theme already maps it to `disabledBackgroundColor`.
                binding.continueBtn.isEnabled = !loading
            }
        }
    }

    /** True while [setContinueLoading] holds the button in its busy state. */
    private var continueLoading = false

    fun applyMaxAmount() {
        lifecycleScope.launchWhenStarted {
            onMaxAmountButtonClick()
        }
    }

    fun setAmount(amount: Coin) {
        if (binding.amountView.dashToFiat) {
            binding.amountView.input = amount.toPlainString()
        } else {
            viewModel.selectedExchangeRate.value?.let {
                val rate = ExchangeRate(it.fiat)
                binding.amountView.input = binding.amountView.fiatFormat.format(rate.coinToFiat(amount)).toString()
            }
        }
    }

    /**
     * The PIN no longer counts: Max's amount, which tells the balance, goes back to zero if Max
     * asks for the PIN here. True if it did. An amount the user typed stays. Also without a view.
     */
    fun clearMaxBehindPin(): Boolean {
        if (!requirePinForBalance || !maxSelected) return false
        maxSelected = false
        viewModel.clearAmount()
        if (view != null) setAmountFromSavedState()
        return true
    }

    private fun setAmountFromSavedState() {
        if (binding.amountView.dashToFiat) {
            binding.amountView.input = viewModel.amount.value?.toPlainString() ?: Coin.ZERO.toPlainString()
        } else {
            binding.amountView.input = viewModel.fiatAmount.value?.toPlainString()
                ?: Fiat.valueOf(viewModel.selectedCurrencyCode, 0).toPlainString()
        }
    }

    private fun setupAmountView(dashToFiat: Boolean) {
        pickedCurrencyOption = if (dashToFiat) 1 else 0
        binding.currencyOptions.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        binding.currencyOptions.setContent {
            DashWalletTheme {
                val colors = LocalDashColors.current
                SegmentedPicker(
                    currencyOptions,
                    modifier = Modifier
                        .height(48.dp)
                        .width(40.dp),
                    selectedIndex = pickedCurrencyOption,
                    style = SegmentedPickerStyle(
                        displayMode = PickerDisplayMode.Vertical,
                        cornerRadius = 8f,
                        backgroundColor = Color.Transparent,
                        thumbColor = colors.primary5,
                        textStyle = MyTheme.Micro,
                        shadowElevation = 0
                    )
                ) { currency, _ ->
                    binding.amountView.dashToFiat = currency.title == Constants.DASH_CURRENCY
                }
            }
        }

        setAmountFromSavedState()

        binding.maxButton.setOnClickListener {
            lifecycleScope.launch { onMaxAmountButtonClick() }
        }

        binding.amountView.setOnCurrencyToggleClicked {
            lifecycleScope.launch {
                ExchangeRatesDialog(viewModel.getSelectedCurrencyCode()) { rate, _, dialog ->
                    viewModel.selectedCurrencyCode = rate.currencyCode
                    dialog.dismiss()
                }.show(requireActivity())
            }
        }

        binding.amountView.setOnDashToFiatChanged { isDashToFiat ->
            pickedCurrencyOption = if (isDashToFiat) 1 else 0
            viewModel._dashToFiatDirection.value = binding.amountView.dashToFiat
        }

        binding.amountView.setOnAmountChanged { dash, fiat ->
            viewModel._amount.value = dash
            fiat?.let { viewModel._fiatAmount.value = it }
        }

        // The user's own amount now, as after a Backspace.
        binding.amountView.setOnAmountPasted { maxSelected = false }
    }

    private suspend fun onMaxAmountButtonClick() {
        if (!didAuthorize && requirePinForBalance) {
            val locksBefore = (activity as? LockScreenHost)?.lockCount
            authManager.authenticate(requireActivity(), false) ?: return
            // The wallet locked while the PIN was being checked, here or in another activity: that
            // lock ends it too.
            val host = activity as? LockScreenHost
            if (host?.lockScreenDisplayed == true || host?.lockCount != locksBefore) return
            didAuthorize = true
        }

        binding.amountView.dashToFiat = true
        binding.amountView.input = (viewModel.maxAmount.value ?: Coin.ZERO).toPlainString()
        maxSelected = true
    }

    private val keyboardActionListener = object : NumericKeyboardView.OnKeyboardActionListener {
        var value = StringBuilder()

        fun refreshValue() {
            value.clear()
            value.append(binding.amountView.input)
        }

        override fun onNumber(number: Int) {
            refreshValue()

            if (value.toString() == "0") {
                // avoid entering leading zeros without decimal separator
                value.clear()
            }

            val formattedValue = value.toString()
            val isFraction = formattedValue.indexOf(decimalSeparator) > -1

            if (isFraction) {
                val lengthOfDecimalPart = formattedValue.length - formattedValue.indexOf(decimalSeparator)
                val decimalsThreshold = if (binding.amountView.dashToFiat) 8 else 2

                if (lengthOfDecimalPart > decimalsThreshold) {
                    return
                }
            }

            if (!maxSelected) {
                value.append(number)

                try {
                    binding.amountView.input = value.toString()
                } catch (_: Exception) {
                    value.deleteCharAt(value.length - 1)
                    binding.amountView.input = value.toString()
                }
            }
        }
        override fun onBack(longClick: Boolean) {
            refreshValue()

            if (longClick) {
                value.clear()
            } else if (value.isNotEmpty()) {
                value.deleteCharAt(value.length - 1)
            }

            binding.amountView.input = value.toString()
            maxSelected = false
        }

        override fun onFunction() {
            if (maxSelected) {
                return
            }

            refreshValue()

            if (value.indexOf(decimalSeparator) < 0) {
                value.append(decimalSeparator)
            }

            binding.amountView.input = value.toString()
        }
    }

    fun handleNetworkState(hasInternet: Boolean) {
        lifecycleScope.launchWhenStarted {
            binding.bottomCard.isVisible = hasInternet
            binding.networkStatusStub.isVisible = !hasInternet
        }
    }

    fun setMessage(message: String) {
        binding.messageText.text = message
        binding.messageText.isVisible = message.isNotEmpty()
    }
}
