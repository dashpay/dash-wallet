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

package org.dash.wallet.features.exploredash.ui.dashspend

import android.os.Bundle
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.money.dashToFiat
import org.dash.wallet.common.money.fiatToDash
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.enter_amount.EnterAmountFragment
import org.dash.wallet.common.ui.enter_amount.EnterAmountViewModel
import org.dash.wallet.common.ui.observeOnDestroy
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.util.GenericUtils
import org.dash.wallet.common.util.discountBy
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.toBigDecimal
import org.dash.wallet.common.util.toFormattedString
import org.dash.wallet.common.util.toFormattedStringRoundUp
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.databinding.FragmentPurchaseCtxspendGiftCardBinding
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.PurchaseGiftCardConfirmDialog
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel
import org.dash.wallet.features.exploredash.utils.CTXSpendConstants.DEFAULT_DISCOUNT_AS_DOUBLE
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import org.slf4j.LoggerFactory
import java.text.NumberFormat
import java.util.Currency

fun min(a: Dash, b: Dash?): Dash {
    return if (b == null || a < b) a else b
}

@AndroidEntryPoint
class PurchaseGiftCardFragment : Fragment(R.layout.fragment_purchase_ctxspend_gift_card) {
    companion object {
        private val log = LoggerFactory.getLogger(PurchaseGiftCardFragment::class.java)
    }
    private val binding by viewBinding(FragmentPurchaseCtxspendGiftCardBinding::bind)
    private var enterAmountFragment: EnterAmountFragment? = null
    private val viewModel by exploreViewModels<DashSpendViewModel>()
    private val exploreViewModel by exploreViewModels<ExploreViewModel>()
    private val enterAmountViewModel by activityViewModels<EnterAmountViewModel>()
    private val fixedAmountFormat = NumberFormat.getCurrencyInstance().apply {
        this.currency = Currency.getInstance(Constants.USD_CURRENCY)
        minimumFractionDigits = 0
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewModel.refreshFeeReserve()
        binding.titleBar.setNavigationOnClickListener {
            enterAmountViewModel.clearSavedState()
            findNavController().popBackStack()
        }

        setPaymentHeader()

        // Try to restore from saved state first
        val savedMerchantId = viewModel.getSavedMerchantId()
        val savedProvider = viewModel.getSavedProvider()
        val currentMerchant = exploreViewModel.selectedItem.value
        val currentProvider = viewModel.selectedProvider

        viewLifecycleOwner.lifecycleScope.launch {
            if (savedMerchantId != null && currentMerchant == null &&
                savedProvider != null && currentProvider == null
            ) {
                // restore state if saved merchant exists
                if (!setupMerchant(savedMerchantId, savedProvider)) {
                    findNavController().popBackStack()
                }
            } else if (currentMerchant is Merchant && currentMerchant.merchantId != null &&
                !currentMerchant.source.isNullOrEmpty() && currentProvider != null
            ) {
                setupMerchant(currentMerchant)
            } else {
                // No valid merchant available
                findNavController().popBackStack()
            }
        }

        viewModel.isFixedDenomination.observe(viewLifecycleOwner) { isFixed ->
            if (isFixed == null) {
                // Not resolved yet
                return@observe
            }

            if (isFixed) {
                setupMerchantDenominations()
            } else {
                setupEnterAmountFragment()
                setCardPurchaseLimits()
            }
        }

        enterAmountViewModel.onContinueDashEvent.observe(viewLifecycleOwner) {
            PurchaseGiftCardConfirmDialog().show(requireActivity())
        }

        enterAmountViewModel.fiatAmountValue.observe(viewLifecycleOwner) {
            viewModel.giftCardMerchant.value?.let { merchant ->
                if (!merchant.fixedDenomination) {
                    showCardPurchaseLimits()
                    viewModel.setGiftCardOrderInfo(it, viewModel.getFirstCardQuantity())
                }
            }
        }

        // Observe giftCardMerchant StateFlow changes
        viewModel.giftCardMerchant.observe(viewLifecycleOwner) { merchant ->
            merchant?.let {
                // Update UI elements that depend on the merchant
                binding.paymentHeaderView.setSubtitle(it.name.orEmpty())
                binding.paymentHeaderView.setPaymentAddressViewIcon(
                    it.logoLocation,
                    R.drawable.ic_image_placeholder
                )

                // Refresh merchant-dependent values
                if (viewModel.isFixedDenomination.value != null) {
                    if (it.fixedDenomination) {
                        setupMerchantDenominations()
                    } else {
                        setCardPurchaseLimits()
                    }
                }

                // Update discount display
                setDiscountHint()

                // Check if merchant is still active
                setMerchantEnabled()
            }
        }

        viewModel.giftCardOrderInfo.observe(viewLifecycleOwner) {
            setDiscountHint()
        }

        viewModel.usdExchangeRate.observe(viewLifecycleOwner) { rate ->
            viewModel.balance.value?.let { balance -> updateBalanceLabel(balance, rate) }
            setCardPurchaseLimits()
            setDiscountHint()
            enterAmountViewModel.setMinAmount(viewModel.minCardPurchaseDash, true)
            enterAmountViewModel.setMaxAmount(
                min(
                    viewModel.maxCardPurchaseDash,
                    viewModel.balanceWithDiscount
                )
            )
        }

        viewModel.isNetworkAvailable.observe(viewLifecycleOwner) { isConnected ->
            enterAmountFragment?.handleNetworkState(isConnected)
        }

        viewModel.isBlockchainReplaying.observe(viewLifecycleOwner) {
            updateView()
        }

        viewLifecycleOwner.observeOnDestroy {
            viewModel.resetSelectedDenomination()
        }
    }

    private fun setupEnterAmountFragment() {
        val fragment = EnterAmountFragment.newInstanceDash(
            dashToFiat = false,
            showCurrencySelector = false,
            isMaxButtonVisible = false,
            isCurrencyOptionsPickerVisible = false,
            showAmountResultContainer = false,
            faitCurrencyCode = Constants.USD_CURRENCY
        )

        fragment.setViewDetails(continueText = getString(R.string.button_continue))

        childFragmentManager
            .beginTransaction()
            .setReorderingAllowed(true)
            .add(R.id.enter_amount_fragment_placeholder, fragment)
            .commitNow()
        enterAmountFragment = fragment

        binding.enterAmountFragmentPlaceholder.isVisible = true
        binding.composeContainer.isVisible = false
        binding.fixedDenomText.isVisible = false
        updateView()
    }

    private fun setupMerchantDenominations() {
        binding.enterAmountFragmentPlaceholder.isVisible = false
        binding.composeContainer.isVisible = true
        binding.fixedDenomText.isVisible = true
        binding.fixedDenomText.text = fixedAmountFormat.format(0)

        binding.composeContainer.setContent {
            DashWalletTheme {
                DenominationsBottomContainer()
            }
        }
    }

    /** if the merchant is not active, then close this fragment */
    private fun setMerchantEnabled(): Boolean {
        if (viewModel.giftCardMerchant.value?.active != true) {
            findNavController().popBackStack()
            return false
        }

        return true
    }

    private fun setCardPurchaseLimits() {
        viewModel.refreshMinMaxCardPurchaseValues()
        enterAmountViewModel.setMinAmount(viewModel.minCardPurchaseDash, true)
        enterAmountViewModel.setMaxAmount(min(viewModel.maxCardPurchaseDash, viewModel.balanceWithDiscount))
        showCardPurchaseLimits()
    }

    private fun showCardPurchaseLimits() {
        if (view == null || !isAdded) {
            return
        }

        viewModel.giftCardMerchant.value?.let { merchant ->
            if (merchant.fixedDenomination) {
                return
            }
        } ?: return

        val amountFiat = enterAmountViewModel.fiatAmountValue.value
        amountFiat?.let {
            val isBlockchainReplaying = viewModel.isBlockchainReplaying.value
            if (!viewModel.withinLimits(amountFiat)) {
                binding.minValue.text =
                    getString(R.string.purchase_gift_card_min, viewModel.minCardPurchaseFiat.toFormattedString())
                binding.maxValue.text =
                    getString(R.string.purchase_gift_card_max, viewModel.maxCardPurchaseFiat.toFormattedString())
                // don't show min/max values if blockchain is replaying
                binding.minValue.isVisible = !isBlockchainReplaying
                binding.maxValue.isVisible = !isBlockchainReplaying
                binding.discountValue.isVisible = false
                return
            }
            val amountDash = enterAmountViewModel.amountDash.value
            val balance = viewModel.balance.value
            showBalanceError(balance != null && amountDash?.isGreaterThan(balance) == true)
        }

        binding.minValue.isVisible = false
        binding.maxValue.isVisible = false
        setDiscountHint()
    }

    private fun setDiscountHint() {
        if (view == null || !isAdded) {
            return
        }

        val merchant = viewModel.giftCardMerchant.value ?: run {
            binding.discountValue.isVisible = false
            return
        }
        val savingsFraction = if (merchant.fixedDenomination) {
            viewModel.getGiftCardDiscount(viewModel.getFirstCardValueAsFiat().toBigDecimal().toDouble())
        } else {
            merchant.savingsFraction
        }

        // do not show discount if the entered value is zero or the discount is zero
        if (savingsFraction == DEFAULT_DISCOUNT_AS_DOUBLE ||
            viewModel.getFirstCardValueAsFiat().isZero
        ) {
            binding.discountValue.isVisible = false
            return
        }

        // only show the discount
        binding.discountValue.isVisible = !viewModel.isBlockchainReplaying.value
        val selectedRate = viewModel.usdExchangeRate.value

        if (selectedRate == null) {
            binding.discountValue.setTextColor(resources.getColor(R.color.error_red, null))
            binding.discountValue.text = getString(R.string.exchange_rate_not_found)
            return
        }

        if (exceedsBalance()) {
            showBalanceError(true)
            return
        }

        if (!viewModel.withinLimits(viewModel.getFirstCardValueAsFiat())) {
            binding.discountValue.isVisible = false
            return
        }

        binding.discountValue.setTextColor(resources.getColor(R.color.content_primary, null))
        val purchaseAmount = viewModel.getFirstCardValueAsFiat()
        val discountedAmount = purchaseAmount.discountBy(savingsFraction)

        binding.discountValue.text = getString(
            R.string.purchase_gift_card_discount_hint,
            purchaseAmount.toFormattedString(),
            discountedAmount.toFormattedStringRoundUp(),
            GenericUtils.formatPercent(savingsFraction)
        )
    }

    private fun showBalanceError(show: Boolean) {
        if (view == null || !isAdded) {
            return
        }

        if (show) {
            binding.discountValue.text = getString(R.string.insufficient_money_msg)
            binding.discountValue.setTextColor(resources.getColor(R.color.error_red, null))
            binding.discountValue.isVisible = true
            binding.minValue.isVisible = false
            binding.maxValue.isVisible = false
        } else {
            setDiscountHint()
        }
    }

    private fun setPaymentHeader() {
        binding.paymentHeaderView.setTitle(getString(R.string.explore_option_buy))
        binding.paymentHeaderView.setPreposition(getString(R.string.purchase_gift_card_at))
        binding.paymentHeaderView.setOnShowHideBalanceClicked {
            binding.paymentHeaderView.triggerRevealBalance()
            viewModel.balance.value?.let { balance ->
                updateBalanceLabel(balance, viewModel.usdExchangeRate.value)
            }
        }

        viewModel.balance.observe(viewLifecycleOwner) { balance ->
            updateBalanceLabel(balance, viewModel.usdExchangeRate.value)
            // The ceiling follows the balance and the fee reserve read with it, which arrives
            // after the first limits were set from a restored balance.
            if (viewModel.usdExchangeRate.value != null) {
                enterAmountViewModel.setMaxAmount(
                    min(viewModel.maxCardPurchaseDash, viewModel.balanceWithDiscount)
                )
            }
        }
    }

    private fun updateBalanceLabel(balance: Dash, rate: org.dash.wallet.common.data.entity.ExchangeRate?) {
        var balanceText = viewModel.dashFormat.format(balance).toString()
        rate?.let { balanceText += " ~ ${it.dashToFiat(balance).toFormattedString()}" }
        binding.paymentHeaderView.setBalanceValue(balanceText)
    }

    private suspend fun setupMerchant(merchantId: String, provider: String): Boolean {
        val merchant = viewModel.getMerchantById(merchantId)
        return if (merchant != null) {
            viewModel.selectedProvider = GiftCardProviderType.fromProviderName(provider)
            setupMerchant(merchant)
            true
        } else {
            false
        }
    }

    /** [DashSpendViewModel.selectedProvider] must already be set */
    private suspend fun setupMerchant(merchant: Merchant) {
        viewModel.setGiftCardMerchant(merchant)

        lifecycleScope.launch {
            val updatedMerchant = viewModel.updateMerchantDetails(merchant)

            if (setMerchantEnabled()) {
                viewModel.setGiftCardMerchant(updatedMerchant)
                viewModel.setIsFixedDenomination(updatedMerchant.fixedDenomination)
            }
        }
    }

    private fun exceedsBalance(): Boolean {
        val rate = viewModel.usdExchangeRate.value ?: return false

        val balanceWithDiscount = viewModel.balanceWithDiscount ?: return false

        var paymentValue = viewModel.getFirstCardValueAsFiat()
        // this is called when the after a purchase with the user's selected currency, not USD
        if (paymentValue.currencyCode != Constants.USD_CURRENCY) {
            paymentValue = FiatValue.valueOf(Constants.USD_CURRENCY, paymentValue.value)
        }
        val amountDash = rate.fiatToDash(paymentValue)

        return amountDash.isGreaterThan(balanceWithDiscount)
    }

    @Composable
    private fun DenominationsBottomContainer() {
        val merchant = viewModel.giftCardMerchant.collectAsState().value ?: return
        val isReplaying = viewModel.isBlockchainReplaying.collectAsStateWithLifecycle()
        // Collected so the button is evaluated again when the balance or reserve changes:
        // exceedsBalance() reads them through the view model.
        val purchaseFunds = viewModel.purchaseFunds.collectAsStateWithLifecycle()

        val colors = LocalDashColors.current
        Box(
            modifier = Modifier.background(
                color = colors.backgroundSecondary,
                shape = RoundedCornerShape(
                    topStart = 16.dp,
                    topEnd = 16.dp,
                    bottomStart = 0.dp,
                    bottomEnd = 0.dp
                )
            )
        ) {
            val selectedDenomination = viewModel.giftCardOrderInfo.collectAsStateWithLifecycle()
            MerchantDenominations(
                modifier = Modifier.padding(20.dp),
                denominations = merchant.denominations,
                currency = Currency.getInstance(Constants.USD_CURRENCY),
                selectedDenomination = selectedDenomination.value.keys.firstOrNull()?.toBigDecimal()?.toDouble(),
                canContinue = purchaseFunds.value.let { !exceedsBalance() } && !isReplaying.value,
                onDenominationSelected = { denomination ->
                    val fiat = FiatValue.parseFiat(Constants.USD_CURRENCY, denomination.toString())
                    val quantity = selectedDenomination.value.values.firstOrNull() ?: 1
                    viewModel.setGiftCardOrderInfo(fiat, quantity)
                    binding.fixedDenomText.text = fixedAmountFormat.format(denomination)
                    setDiscountHint()
                },
                onContinue = {
                    PurchaseGiftCardConfirmDialog().show(requireActivity())
                }
            )
        }
    }

    // taken from SendCoinsFragment.updateView
    private fun updateView() {
        val isReplaying = viewModel.isBlockchainReplaying.value
        enterAmountFragment?.setError(
            if (isReplaying) getString(R.string.send_coins_fragment_hint_replaying) else ""
        )
        enterAmountViewModel.blockContinue = isReplaying
    }
}
