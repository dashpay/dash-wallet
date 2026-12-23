/*
 * Copyright 2025 Dash Core Group.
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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment
import androidx.lifecycle.asFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.FiatValue
import org.dash.wallet.common.money.dashToFiat
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.enter_amount.processAmountKeyInput
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.util.GenericUtils
import org.dash.wallet.common.util.toBigDecimal
import org.dash.wallet.common.util.toFormattedString
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.DenominationType
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.PurchaseGiftCardConfirmDialog
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel
import org.dash.wallet.features.exploredash.ui.explore.dialogs.ExploreDashInfoDialog
import org.dash.wallet.features.exploredash.utils.CardsRelayConstants
import org.dash.wallet.features.exploredash.utils.PiggyCardsConstants
import org.dash.wallet.features.exploredash.utils.PiggyCardsTestMerchants
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import kotlin.math.max

@AndroidEntryPoint
class PurchaseGiftCardFragmentV2 : Fragment() {

    companion object {
        private val log = LoggerFactory.getLogger(PurchaseGiftCardFragmentV2::class.java)
    }

    private val viewModel by exploreViewModels<DashSpendViewModel>()
    private val exploreViewModel by exploreViewModels<ExploreViewModel>()

    private val numberFormat = NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = 2
        maximumFractionDigits = 2
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = ComposeView(requireContext()).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            DashWalletTheme {
                val colors = LocalDashColors.current
                val merchant by viewModel.giftCardMerchant.collectAsStateWithLifecycle()
                val isFixedDenomination by viewModel.isFixedDenomination.collectAsStateWithLifecycle()
                val isMultiple by viewModel.isFixedDenominationMultiple.collectAsStateWithLifecycle()
                val isBlockchainReplaying by viewModel.isBlockchainReplaying.collectAsStateWithLifecycle()
                val balance by viewModel.balance.asFlow().collectAsStateWithLifecycle(null)
                val exchangeRate by viewModel.usdExchangeRate.asFlow().collectAsStateWithLifecycle(null)
                val purchaseFunds by viewModel.purchaseFunds.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { viewModel.refreshFeeReserve() }

                // Hold the screen blank until the merchant is loaded and the Fixed/Flexible mode
                // has been resolved. Without this gate we briefly render FlexibleSingle (the default
                // for null/null) before flipping to the real mode after loadMerchant completes.
                if (merchant == null || isFixedDenomination == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.backgroundPrimary)
                    )
                    return@DashWalletTheme
                }

                var amountText by rememberSaveable { mutableStateOf("0") }
                val denominationQuantities = remember { mutableStateMapOf<Double, Int>() }
                var showBalance by remember { mutableStateOf(false) }
                var minFiat by remember { mutableStateOf<FiatValue?>(null) }
                var maxFiat by remember { mutableStateOf<FiatValue?>(null) }

                // Refresh min/max values whenever the exchange rate or merchant changes.
                // Keying on both is necessary because the merchant loads asynchronously after
                // the exchange rate, so a rate-only key would read before the merchant is set.
                LaunchedEffect(exchangeRate, merchant) {
                    viewModel.refreshMinMaxCardPurchaseValues()
                    minFiat = viewModel.minCardPurchaseFiat
                    maxFiat = viewModel.maxCardPurchaseFiat
                }

                // When isFixed switches, reset local state
                LaunchedEffect(isFixedDenomination) {
                    amountText = "0"
                    denominationQuantities.clear()
                }

                val isCardsRelay = viewModel.selectedProvider == GiftCardProviderType.CardsRelay
                // CardsRelay takes one card per order at launch
                val maxCardsPerOrder = if (isCardsRelay) CardsRelayConstants.MAX_QUANTITY else null

                // Compute the purchase mode from ViewModel state. CardsRelay has no Multiple tab, so a
                // Multiple choice left from another merchant must not put its range card in that mode.
                val mode = remember(isFixedDenomination, merchant, maxFiat, isMultiple, isCardsRelay) {
                    buildPurchaseMode(isFixedDenomination, isMultiple.takeUnless { isCardsRelay }, merchant)
                }

                // Balance text
                val (dashBalanceString, fiatBalanceString) = remember(balance, exchangeRate) {
                    buildFiatBalanceText(balance, exchangeRate)
                }

                // What a purchase can cost: the balance less the network fee the payment pays,
                // both from one snapshot so a reserve is never paired with another balance.
                val fiatBalance = remember(purchaseFunds, exchangeRate) {
                    buildFiatBalance(purchaseFunds.ceiling, exchangeRate)
                }

                // Total amount for multiple/fixed modes
                val totalDouble = denominationQuantities.entries.sumOf { (denom, qty) -> denom * qty }
                val totalAmountText = numberFormat.format(totalDouble)

                // canContinue logic per mode
                val canContinue = when (mode) {
                    is GiftCardPurchaseMode.FlexibleSingle -> {
                        val amount = amountText.toBigDecimalOrNull() ?: BigDecimal.ZERO
                        val min = minFiat?.toBigDecimal() ?: BigDecimal.ZERO
                        val max = maxFiat?.toBigDecimal() ?: BigDecimal.valueOf(Double.MAX_VALUE)
                        val balanceMax = fiatBalance.toBigDecimal()
                        amount > BigDecimal.ZERO &&
                            amount >= min &&
                            amount <= max &&
                            amount < balanceMax &&
                            !isBlockchainReplaying
                    }

                    is GiftCardPurchaseMode.FlexibleMultiple,
                    is GiftCardPurchaseMode.Fixed -> {
                        val withinLimits = withinOrderLimits(
                            denominationQuantities,
                            merchant?.quantities.orEmpty(),
                            maxCardsPerOrder
                        )
                        val min = minFiat?.toBigDecimal()?.toDouble() ?: 0.00
                        denominationQuantities.isNotEmpty() &&
                            totalDouble > 0.0 &&
                            totalDouble >= min &&
                            totalDouble < fiatBalance.toBigDecimal().toDouble() &&
                            !isBlockchainReplaying &&
                            totalDouble < MAX_ORDER_TOTAL_USD &&
                            withinLimits
                    }
                }

                // Min/max hint text for single flexible mode
                val minHintText = minFiat?.toFormattedString()
                    ?.let { getString(R.string.purchase_gift_card_min, it) } ?: ""
                val maxHintText = maxFiat?.toFormattedString()
                    ?.let { getString(R.string.purchase_gift_card_max, it) } ?: ""

                // Show error when amount is out of range
                val errorText = when {
                    isBlockchainReplaying -> getString(R.string.send_coins_fragment_hint_replaying)
                    mode is GiftCardPurchaseMode.FlexibleSingle -> {
                        val amount = amountText.toBigDecimalOrNull() ?: BigDecimal.ZERO
                        val min = minFiat?.toBigDecimal() ?: BigDecimal.ZERO
                        val max = maxFiat?.toBigDecimal() ?: BigDecimal.valueOf(Double.MAX_VALUE)
                        val balanceMax = fiatBalance.toBigDecimal()

                        when {
                            amount > BigDecimal.ZERO && amount < min -> getString(
                                R.string.purchase_gift_card_min,
                                minFiat?.toFormattedString() ?: ""
                            )

                            amount > balanceMax -> getString(R.string.insufficient_money_msg)
                            amount > max -> getString(
                                R.string.purchase_gift_card_max,
                                maxFiat?.toFormattedString() ?: ""
                            )

                            else -> ""
                        }
                    }

                    else -> {
                        val balanceMax = fiatBalance.toBigDecimal().toDouble()
                        if (totalDouble > balanceMax) {
                            getString(R.string.purchase_gift_card_insufficient_money_error)
                        } else {
                            ""
                        }
                    }
                }

                val discountHintText = remember(
                    mode,
                    amountText,
                    totalDouble,
                    merchant,
                    minFiat,
                    maxFiat,
                    exchangeRate,
                    isBlockchainReplaying
                ) {
                    buildDiscountHintText(
                        mode,
                        amountText,
                        totalDouble,
                        denominationQuantities.toMap(),
                        merchant,
                        minFiat,
                        maxFiat,
                        isBlockchainReplaying
                    )
                }

                val uiState = PurchaseGiftCardV2UiState(
                    mode = mode,
                    merchantName = merchant?.name.orEmpty(),
                    merchantLogoUrl = merchant?.logoLocation,
                    dashBalance = dashBalanceString,
                    fiatBalance = fiatBalanceString,
                    showBalance = showBalance,
                    amountText = amountText,
                    minHintText = minHintText,
                    maxHintText = maxHintText,
                    denominationQuantities = denominationQuantities.toMap(),
                    totalAmountText = totalAmountText,
                    canContinue = canContinue,
                    errorText = errorText,
                    discountHintText = discountHintText,
                    allowedQuantities = merchant?.quantities ?: mapOf(),
                    // CardsRelay takes one card per order for a flexible amount
                    showMultipleTab = !isCardsRelay,
                    maxCardsPerOrder = maxCardsPerOrder
                )

                PurchaseGiftCardScreenV2(
                    uiState = uiState,
                    onBack = { findNavController().popBackStack() },
                    onInfo = {
                        ExploreDashInfoDialog().show(requireActivity())
                    },
                    onTabChanged = { isMultiple ->
                        amountText = "0"
                        denominationQuantities.clear()
                        viewModel.setIsFixedDenominationMultiple(isMultiple)
                        viewModel.resetSelectedDenomination()
                        // Keep current merchant; just switch UI mode
                    },
                    onToggleBalance = { showBalance = !showBalance },
                    onKeyInput = { key ->
                        amountText = processAmountKeyInput(amountText, key)
                        // Update viewModel order info so confirm dialog has up-to-date amount
                        val fiatAmount = try {
                            FiatValue.parseFiat(Constants.USD_CURRENCY, amountText)
                        } catch (e: Exception) {
                            log.debug("Failed to parse fiat amount: $amountText", e)
                            null
                        }
                        fiatAmount?.let { viewModel.setGiftCardOrderInfo(it, 1) }
                    },
                    onReset = {
                        denominationQuantities.clear()
                        viewModel.resetSelectedDenomination()
                    },
                    onQuantityChanged = { denomination, quantity ->
                        if (quantity == 0) {
                            denominationQuantities.remove(denomination)
                        } else {
                            denominationQuantities[denomination] = quantity
                        }
                        viewModel.setGiftCardOrderQuantities(denominationQuantities.toMap())
                    },
                    onShowToast = { message ->
                        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
                    },
                    onContinue = {
                        when (val m = mode) {
                            is GiftCardPurchaseMode.FlexibleSingle -> {
                                val fiat = try {
                                    FiatValue.parseFiat(Constants.USD_CURRENCY, amountText)
                                } catch (e: Exception) {
                                    log.debug("Failed to parse fiat amount: $amountText", e)
                                    return@PurchaseGiftCardScreenV2
                                }
                                viewModel.setGiftCardOrderInfo(fiat, 1)
                            }

                            is GiftCardPurchaseMode.FlexibleMultiple,
                            is GiftCardPurchaseMode.Fixed -> {
                            }
                        }
                        PurchaseGiftCardConfirmDialog().show(requireActivity())
                    }
                )
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupMerchant()
    }

    private fun setupMerchant() {
        val savedMerchantId = viewModel.getSavedMerchantId()
        val savedProvider = viewModel.getSavedProvider()
        val currentMerchant = exploreViewModel.selectedItem.value
        val currentProvider = viewModel.selectedProvider

        viewLifecycleOwner.lifecycleScope.launch {
            if (savedMerchantId != null && currentMerchant == null &&
                savedProvider != null && currentProvider == null
            ) {
                if (!loadMerchantById(savedMerchantId, savedProvider)) {
                    findNavController().popBackStack()
                }
            } else if (currentMerchant is Merchant && currentMerchant.merchantId != null &&
                !currentMerchant.source.isNullOrEmpty() && currentProvider != null
            ) {
                loadMerchant(currentMerchant)
            } else {
                findNavController().popBackStack()
            }
        }
    }

    private suspend fun loadMerchantById(merchantId: String, provider: String): Boolean {
        val merchant = viewModel.getMerchantById(merchantId) ?: return false
        viewModel.selectedProvider = GiftCardProviderType.fromProviderName(provider)
        loadMerchant(merchant)
        return true
    }

    private suspend fun loadMerchant(merchant: Merchant) {
        // Invalidate any mode flag carried over from a previously-viewed merchant in the same
        // ViewModel scope. Without this, a Flexible→Fixed (or Fixed→Flexible) transition would
        // briefly render the previous merchant's mode before the new one resolves.
        viewModel.setIsFixedDenomination(null)
        viewModel.setGiftCardMerchant(merchant)
        if (viewModel.giftCardMerchant.value?.active != true) {
            findNavController().popBackStack()
            return
        }

        // Optimistic mode determination from cached data so the screen renders immediately
        // without waiting for updateMerchantDetails (which makes a network call that can take
        // several seconds). Prefer the active provider's cached type; fall back to the merchant
        // row's persisted denominationsType for deeplink-loaded merchants whose @Ignore
        // giftCardProviders list isn't populated.
        // CardsRelay sells only what GET /merchants/{id} lists now (amounts, stock, savings), so
        // its screen waits for that answer and is never drawn from the cached explore data.
        val isCardsRelay = viewModel.selectedProvider == GiftCardProviderType.CardsRelay
        val currentProviderName = viewModel.selectedProvider?.name
        val cachedDenominationType = currentProviderName?.let { name ->
            merchant.giftCardProviders.find { it.provider == name }?.denominationsType
        } ?: merchant.denominationsType
        cachedDenominationType?.takeIf { it.isNotEmpty() && !isCardsRelay }?.let { typeStr ->
            try {
                val isFixed = DenominationType.fromString(typeStr) is DenominationType.Fixed
                viewModel.setIsFixedDenomination(isFixed)
            } catch (_: IllegalArgumentException) {
                // Unknown cached type — leave null and let the network response decide.
            }
        }

        if (isCardsRelay) {
            // the confirmation reads this flag too
            viewModel.setIsFixedDenominationMultiple(null)
            // A confirmation restored with the activity (after a rotation) shows the cart priced
            // from the earlier read: close it, so the buyer confirms again from the details read
            // now. Not while a payment is under way, which the dialog still has to report.
            if (viewModel.submissionState.value == GiftCardSubmissionState.IDLE) {
                dismissRestoredConfirmation()
            }
        }
        val updated = if (isCardsRelay) {
            viewModel.refreshedMerchantDetails(merchant) ?: run {
                // Once resumed: a pop after the state is saved (app in the background) is ignored,
                // which would leave this screen blank with no way on.
                viewLifecycleOwner.lifecycle.withResumed {
                    // A confirmation restored with the activity (after a rotation) still holds the
                    // cart: close it too, so nothing is ordered after this refresh failed. Not while
                    // a payment is under way: it can still complete, and the confirmation reports it.
                    if (viewModel.submissionState.value == GiftCardSubmissionState.IDLE) {
                        dismissRestoredConfirmation()
                        Toast.makeText(
                            requireContext(),
                            getString(
                                R.string.gift_card_amounts_unavailable,
                                getString(R.string.cardsrelay_provider_name)
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    findNavController().popBackStack()
                }
                return
            }
        } else {
            viewModel.updateMerchantDetails(merchant)
        }
        if (isCardsRelay && viewModel.submissionState.value == GiftCardSubmissionState.IDLE) {
            // The read succeeded. A payment kept a restored confirmation open above and has failed
            // since: it shows the cart priced from before this read, so close it as at the start.
            dismissRestoredConfirmation()
        }
        if (updated.active != true) {
            popWhenResumed()
            return
        }
        viewModel.setGiftCardMerchant(updated)
        val providerName = viewModel.selectedProvider?.name
        if (providerName == null) {
            popWhenResumed()
            return
        }
        val provider = updated.giftCardProviders.find { it.provider == providerName }
        if (provider == null) {
            popWhenResumed()
            return
        }
        // updateMerchantDetails refreshed this provider row's denominationsType from the
        // provider's API, so this reflects what is currently purchasable rather than the
        // cached explore dataset. If the network call failed we fall back to the cached
        // type; an unparseable cached value resolves to the Flexible default.
        val denominationType = try {
            DenominationType.fromString(provider.denominationsType)
        } catch (_: IllegalArgumentException) {
            null
        }
        viewModel.setIsFixedDenomination(denominationType is DenominationType.Fixed)
    }

    private fun dismissRestoredConfirmation() {
        requireActivity().supportFragmentManager.fragments
            .filterIsInstance<PurchaseGiftCardConfirmDialog>()
            .forEach { it.dismissAllowingStateLoss() }
    }

    /**
     * Leaves the screen once it is resumed. The live lookup can finish while the app is in the
     * background, and a pop after the state is saved is ignored, leaving this screen blank.
     */
    private suspend fun popWhenResumed() {
        viewLifecycleOwner.lifecycle.withResumed { findNavController().popBackStack() }
    }

    private fun buildPurchaseMode(
        isFixed: Boolean?,
        isMultiple: Boolean?,
        merchant: Merchant?
    ): GiftCardPurchaseMode {
        return when {
            isFixed != true && isMultiple != true -> GiftCardPurchaseMode.FlexibleSingle
            isFixed == true -> {
                val denoms = merchant?.denominations ?: emptyList()
                GiftCardPurchaseMode.Fixed(denoms)
            }
            else -> {
                val minimum = max(merchant?.minCardPurchase ?: 0.0, 5.0)
                val maximum = merchant?.maxCardPurchase ?: 500.00
                val denominations = listOf(
                    minimum,
                    minimum * 2,
                    minimum * 4,
                    maximum / 2,
                    maximum
                ).filter { it in minimum..maximum }
                    .distinct()
                    .sorted()
                if (PiggyCardsConstants.SUPPORT_PIGGY_CARDS_TEST_MERCHANT) {
                    if (PiggyCardsTestMerchants.ALL.any { it.merchantId == merchant?.merchantId }) {
                        val min = merchant?.minCardPurchase ?: 1.0
                        return GiftCardPurchaseMode.FlexibleMultiple(
                            List(5) { min + it.toDouble() }
                        )
                    }
                }
                GiftCardPurchaseMode.FlexibleMultiple(denominations)
            }
        }
    }

    private fun buildDiscountHintText(
        mode: GiftCardPurchaseMode,
        amountText: String,
        totalDouble: Double,
        denominationQuantities: Map<Double, Int>,
        merchant: Merchant?,
        minFiat: FiatValue?,
        maxFiat: FiatValue?,
        isBlockchainReplaying: Boolean
    ): String {
        merchant ?: return ""
        if (isBlockchainReplaying) return ""
        val isCardsRelay = viewModel.selectedProvider == GiftCardProviderType.CardsRelay
        // A CardsRelay merchant's savingsPercentage is its lowest saving: an amount can save
        // more (or cost more) than it, so the hint is decided by the amount's own saving below.
        if (!isCardsRelay && merchant.savingsFraction == 0.0) return ""
        val amount = when (mode) {
            GiftCardPurchaseMode.FlexibleSingle -> {
                try {
                    FiatValue.parseFiat(Constants.USD_CURRENCY, amountText)
                } catch (_: Exception) {
                    return ""
                }
            }
            else -> {
                try {
                    FiatValue.parseFiat(Constants.USD_CURRENCY, totalDouble.toBigDecimal().toPlainString())
                } catch (_: Exception) {
                    return ""
                }
            }
        }
        if (amount.isZero) return ""
        if (mode is GiftCardPurchaseMode.FlexibleSingle) {
            if (minFiat != null && amount.isLessThan(minFiat)) return ""
            if (maxFiat != null && amount.isGreaterThan(maxFiat)) return ""
        }
        // Priced as the confirmation and checkout price it: each amount at its own discount (a range
        // card's saving depends on the amount), not the merchant's lowest
        val cards = when (mode) {
            GiftCardPurchaseMode.FlexibleSingle -> mapOf(amount.toBigDecimal().toDouble() to 1)
            else -> denominationQuantities
        }
        val price = viewModel.priceOf(cards)
        val face = amount.toBigDecimal()
        // CardsRelay: the amount's own saving (its denomination or band), as the confirmation shows
        // it; worked back from the rounded price, a 71 bps band would read 0.73% on $12.34
        val cardsRelayCard = cards.keys.singleOrNull()?.takeIf { isCardsRelay }
        val savingsFraction = cardsRelayCard?.let { viewModel.getGiftCardDiscount(it) }
            ?: BigDecimal.ONE.subtract(price.divide(face, 6, RoundingMode.HALF_UP)).toDouble()
        if (savingsFraction == 0.0) return ""
        if (isCardsRelay && savingsFraction < 0.0) {
            // a premium card, priced above its face value: say it costs more, not "-9.2% discount"
            return getString(
                R.string.purchase_gift_card_premium_hint,
                amount.toFormattedString(),
                FiatValue.parseFiat(Constants.USD_CURRENCY, price.toPlainString()).toFormattedString(),
                GenericUtils.formatPercent(-savingsFraction)
            )
        }
        return getString(
            R.string.purchase_gift_card_discount_hint,
            amount.toFormattedString(),
            FiatValue.parseFiat(Constants.USD_CURRENCY, price.toPlainString()).toFormattedString(),
            GenericUtils.formatPercent(savingsFraction)
        )
    }

    private fun buildFiatBalanceText(balance: Dash?, exchangeRate: ExchangeRate?): Pair<String, String> {
        balance ?: return Pair("", "")
        val dashText = viewModel.dashFormat.format(balance).toString()
        return if (exchangeRate != null) {
            Pair(dashText, exchangeRate.dashToFiat(balance).toFormattedString())
        } else {
            Pair(dashText, "")
        }
    }

    private fun buildFiatBalance(balance: Dash?, exchangeRate: ExchangeRate?): FiatValue {
        val defaultResult = FiatValue.valueOf(exchangeRate?.currencySymbol ?: Constants.USD_CURRENCY, 0)
        balance ?: return defaultResult
        return if (exchangeRate != null) {
            exchangeRate.dashToFiat(balance)
        } else {
            defaultResult
        }
    }
}
