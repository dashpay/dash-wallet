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

package org.dash.wallet.features.exploredash.ui.dashspend.dialogs

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.payments.parsers.isPaymentUriParseError
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.DirectPayException
import org.dash.wallet.common.services.InsufficientFundsException
import org.dash.wallet.common.services.PaymentStillConfirmingException
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.SendEngineNotSyncedException
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.EnterAmount
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.NavBarTitle
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dialogs.ComposeBottomSheet
import org.dash.wallet.common.ui.enter_amount.EnterAmountViewModel
import org.dash.wallet.common.util.Constants
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardInfo
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderError
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel
import org.dash.wallet.features.exploredash.ui.dashspend.DuplicateGiftCardSubmissionException
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardPurchaseMode
import org.dash.wallet.features.exploredash.ui.dashspend.GiftCardSubmissionState
import org.dash.wallet.features.exploredash.ui.explore.MerchantLogo
import org.dash.wallet.features.exploredash.utils.SavingsFormatting
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import org.slf4j.LoggerFactory
import java.text.NumberFormat
import java.util.Currency
import javax.inject.Inject
import kotlin.math.abs

data class PurchaseConfirmUIState(
    val merchantName: String = "",
    val merchantLogoUrl: String? = null,
    val purchaseValueText: String = "",
    val purchaseValueCurrency: String = "$",
    val giftCardTotalText: String = "",
    val discountText: String = "",
    /** The card costs more than its value, so [discountText] is a fee. */
    val isFee: Boolean = false,
    val youPayText: String = "",
    val breakdownText: String? = null,
    val isLoading: Boolean = false,
    /** A purchase is already submitted or unresolved, so this order must not be paid for again. */
    val submissionBlocked: Boolean = false,
    val useExpandedLayout: Boolean = false,
    val isNetworkAvailable: Boolean = true
)

@AndroidEntryPoint
class PurchaseGiftCardConfirmDialog : ComposeBottomSheet() {
    override val backgroundStyle = R.style.PrimaryBackground

    private var needsExpand = false
    override val forceExpand: Boolean
        get() = needsExpand

    companion object {
        private val log = LoggerFactory.getLogger(PurchaseGiftCardConfirmDialog::class.java)

        // Baseline screen height (in dp, at the default font scale) needed to fit the amount,
        // detail card and action buttons in the wrap-content sheet. The actual threshold is
        // this value multiplied by the current fontScale: bigger fonts inflate the content, so
        // they require a taller screen before the compact layout is safe. Below the threshold we
        // force the sheet to expand (full height + scrollable body with pinned buttons).
        // Tune this value if clipping is still observed.
        private const val SMALL_SCREEN_HEIGHT_DP = 720
        private val USD_CURRENCY = Currency.getInstance(Constants.USD_CURRENCY)
        private val noCentsFormat = NumberFormat.getCurrencyInstance().apply {
            currency = USD_CURRENCY
            minimumFractionDigits = 0
        }
        private val currencyFormatNoSymbol = NumberFormat.getInstance()
        private val currencyFormat = NumberFormat.getCurrencyInstance().apply {
            currency = USD_CURRENCY
        }
    }

    private val viewModel by exploreViewModels<DashSpendViewModel>()
    private val enterAmountViewModel by activityViewModels<EnterAmountViewModel>()

    @Inject
    lateinit var authManager: AuthenticationManager

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Optionally handle result here
    }

    private val _uiState = MutableStateFlow(PurchaseConfirmUIState())
    val uiState: StateFlow<PurchaseConfirmUIState> = _uiState.asStateFlow()

    @Composable
    override fun Content() {
        PurchaseGiftCardConfirmContent(
            uiStateFlow = uiState,
            onCancel = { dismiss() },
            onConfirm = { onConfirmButtonClicked() }
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val merchant = viewModel.giftCardMerchant.value
        if (merchant == null) {
            log.warn("PurchaseGiftCardConfirmDialog: No merchant available, dismissing dialog")
            dismiss()
            return
        }

        val order = orderTexts(merchant)
        val breakdown = order.breakdownText

        val breakdownLines = breakdown?.lineSequence()?.count() ?: 0
        // Expand when there are multiple breakdown lines, or when the available height is too
        // small to show everything without clipping the bottom action buttons. The effective
        // content height grows with the user's font scale (and narrow screens wrap text taller),
        // so the threshold is scaled by fontScale rather than compared to a fixed dp value.
        val config = resources.configuration
        val requiredHeightDp = SMALL_SCREEN_HEIGHT_DP * config.fontScale
        val isShortScreen = config.screenHeightDp < requiredHeightDp
        needsExpand = breakdownLines >= 2 || isShortScreen
        if (needsExpand) {
            view.updateLayoutParams { height = ViewGroup.LayoutParams.MATCH_PARENT }
        }

        _uiState.value = order.copy(
            isLoading = false,
            useExpandedLayout = needsExpand,
            isNetworkAvailable = true
        )

        viewModel.isNetworkAvailable.observe(viewLifecycleOwner) { isNetworkAvailable ->
            _uiState.update {
                it.copy(isNetworkAvailable = isNetworkAvailable)
            }
        }

        // Held by the view model, so a dialog rebuilt after activity recreation starts out
        // knowing a purchase is outstanding instead of offering Confirm again.
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.submissionState.collect { state ->
                // Confirm would be offered, but purchaseGiftCard() would refuse it: CardsRelay's live details
                // for this merchant are not loaded. A payment kept this confirmation open while the purchase
                // screen could not read them again, then failed, possibly before this view (rebuilt with the
                // activity) was watching, and that screen has closed since. Close it, saying why, as the
                // purchase screen does when the read fails.
                if (state == GiftCardSubmissionState.IDLE && !viewModel.canOrderFromHeldDetails()) {
                    log.warn("CardsRelay live details are not loaded for this confirmation: closing")
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.gift_card_amounts_unavailable, getString(R.string.cardsrelay_provider_name)),
                        Toast.LENGTH_LONG
                    ).show()
                    dismissAllowingStateLoss()
                    return@collect
                }
                // Confirm is offered again: show the amounts as priced now. A dialog kept open
                // through a payment that then failed would otherwise show the price from before
                // the merchant's details were read again, while checkout prices the cart anew.
                val order = viewModel.giftCardMerchant.value
                    ?.takeIf { state == GiftCardSubmissionState.IDLE }
                    ?.let { orderTexts(it) }
                _uiState.update {
                    it.copy(
                        purchaseValueText = order?.purchaseValueText ?: it.purchaseValueText,
                        giftCardTotalText = order?.giftCardTotalText ?: it.giftCardTotalText,
                        discountText = order?.discountText ?: it.discountText,
                        isFee = order?.isFee ?: it.isFee,
                        youPayText = order?.youPayText ?: it.youPayText,
                        breakdownText = if (order != null) order.breakdownText else it.breakdownText,
                        isLoading = state == GiftCardSubmissionState.IN_PROGRESS,
                        submissionBlocked = state != GiftCardSubmissionState.IDLE
                    )
                }
                // The restrictions showLoading() applies, for a dialog rebuilt while a purchase is
                // under way too (review 4307041834): its own flow, which would lift them, ended
                // with the previous view, so they follow the purchase state here.
                val purchasing = state == GiftCardSubmissionState.IN_PROGRESS
                dialog?.setCancelable(!purchasing)
                dialog?.setCanceledOnTouchOutside(!purchasing)
            }
        }
    }

    /** The order's amounts as the cart and the merchant's details price them now. */
    private fun orderTexts(merchant: Merchant): PurchaseConfirmUIState {
        val orderEntries = viewModel.giftCardOrderInfo.value.entries
        val orderTotalAmount = orderEntries.sumOf { it.key * it.value }
        // Compute a weighted savings fraction: sum each (denom * qty * (1 - per-denom discount))
        // across line items, then derive the overall discount. A single getGiftCardDiscount call
        // on orderTotalAmount returns 0 for mixed-denomination orders because no card matches the
        // summed total exactly.
        val discountedTotal = orderEntries.sumOf { (denom, qty) ->
            val perDenomDiscount = viewModel.getGiftCardDiscount(denom)
            denom * qty * (1.0 - perDenomDiscount)
        }
        val savingsFraction = if (orderTotalAmount > 0.0) {
            1.0 - discountedTotal / orderTotalAmount
        } else {
            0.0
        }

        val isFixed = viewModel.isFixedDenomination.value
        val isMultiple = viewModel.isFixedDenominationMultiple.value
        val mode = when {
            isFixed != true && isMultiple != true -> GiftCardPurchaseMode.FlexibleSingle
            isFixed == true -> GiftCardPurchaseMode.Fixed(merchant.denominations)
            else -> GiftCardPurchaseMode.FlexibleMultiple(emptyList())
        }

        val breakdown = when (mode) {
            is GiftCardPurchaseMode.FlexibleSingle -> null
            is GiftCardPurchaseMode.FlexibleMultiple,
            is GiftCardPurchaseMode.Fixed -> {
                val nonZero = viewModel.giftCardOrderInfo.value.filter { it.value > 0 }.toSortedMap()
                if (nonZero.isNotEmpty()) {
                    nonZero.entries.joinToString("\n") { (denom, qty) ->
                        "$qty x ${noCentsFormat.format(denom)}"
                    }
                } else {
                    null
                }
            }
        }

        val isFee = SavingsFormatting.isFee(savingsFraction * 100, decimals = 2)

        // The price checkout checks against the ceiling, so the two never differ by a cent.
        val youPayText = currencyFormat.format(viewModel.cartPrice())

        return PurchaseConfirmUIState(
            merchantName = merchant.name ?: "",
            merchantLogoUrl = merchant.logoLocation,
            purchaseValueText = currencyFormatNoSymbol.format(orderTotalAmount.toBigDecimal().toDouble()),
            purchaseValueCurrency = "$",
            giftCardTotalText = noCentsFormat.format(orderTotalAmount.toBigDecimal().toDouble()),
            discountText = SavingsFormatting.format(
                context = requireContext(),
                // the row's label says whether it is a fee or a discount
                percent = abs(savingsFraction * 100),
                decimals = 2,
                discountPrefix = ""
            ),
            isFee = isFee,
            youPayText = youPayText,
            breakdownText = breakdown
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Created now, while the activity is attached. A payment outlives this dialog (the lock screen
        // dismisses it), and a first access once it is over would find no activity and crash.
        enterAmountViewModel
        if (savedInstanceState == null) {
            // A fresh instance means the user opened this screen to buy something. A rebuilt one
            // (activity recreation) must keep whatever state the outstanding purchase left.
            viewModel.beginNewPurchase()
        }
    }

    private fun onConfirmButtonClicked() {
        // Claim before purchaseGiftCard(), which creates a fresh order at the merchant. Merely
        // checking here would let two quick taps both pass, since the state was not claimed until
        // payAndRecordOrder, and each would leave an order behind.
        if (!viewModel.tryStartSubmission()) {
            log.warn("ignoring Confirm, a gift card purchase is already outstanding")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            // Give the claim back on every path that never reaches submission. Once
            // payAndRecordOrder has run the state is no longer IN_PROGRESS, so this is a no-op.
            try {
                // Double-check merchant is still available before proceeding
                if (viewModel.giftCardMerchant.value == null) {
                    log.warn("PurchaseGiftCardConfirmDialog: Merchant became null during confirmation, dismissing")
                    dismiss()
                    return@launch
                }
                showLoading()
                if (!isAdded || authManager.authenticate(requireActivity()) == null) {
                    hideLoading()
                    return@launch
                }
                // The ceiling the amount screen used was read before the confirmation; read it
                // again before the provider creates an order the payment could not fund.
                when (viewModel.checkCartAgainstCeiling()) {
                    DashSpendViewModel.CartCheck.FITS -> {}
                    DashSpendViewModel.CartCheck.TOO_BIG -> {
                        log.warn("gift card cart no longer fits the purchase ceiling; no order placed")
                        hideLoading()
                        showInsufficientFunds()
                        return@launch
                    }
                    DashSpendViewModel.CartCheck.UNKNOWN -> {
                        log.warn("gift card purchase ceiling cannot be read now; no order placed")
                        hideLoading()
                        showNotSynced()
                        return@launch
                    }
                }

                val data = try {
                    viewModel.purchaseGiftCard()
                } catch (ex: CTXSpendException) {
                    hideLoading()
                    // the provider's own English text, whichever message the buyer is shown
                    log.error(
                        "purchase gift card failed: {} {} {}: {}",
                        ex.serviceName,
                        ex.errorCode,
                        ex.errorKey,
                        ex.errorKeyText
                    )
                    val cardsRelayError = CardsRelayOrderError.of(
                        ex,
                        isSignedIn = ex.serviceName == ServiceName.CardsRelay &&
                            viewModel.isUserSignedInService(GiftCardProviderType.CardsRelay)
                    )
                    when {
                        cardsRelayError != null -> showCardsRelayOrderError(ex, cardsRelayError)
                        ex.isNetworkError -> {
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    getString(R.string.gift_card_error),
                                    getString(R.string.button_close)
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            "DashPay DashSpend Issue: Network Error",
                                            sendToService = true,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                        ex.errorCode == 400 && ex.isLimitError -> {
                            viewModel.logError(ex, "${ex.serviceName} returned error: limits")
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    // the CTX text names CTX Support: another provider's buyer is sent
                                    // to that provider's support by the button below
                                    if (ex.serviceName == ServiceName.CTXSpend) {
                                        getString(R.string.gift_card_limit_error)
                                    } else {
                                        getString(R.string.gift_card_limit_error_support)
                                    },
                                    getString(R.string.button_close),
                                    when (ex.serviceName) {
                                        ServiceName.CTXSpend -> getString(R.string.gift_card_contact_ctx)
                                        ServiceName.CardsRelay -> getString(R.string.gift_card_contact_cardsrelay)
                                        else -> getString(R.string.gift_card_contact_piggycards)
                                    }
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            "${ex.serviceName} Issue: Spending Limit Problem",
                                            sendToService = true,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                        ex.isOutOfStock -> {
                            val serviceName = giftCardProviderName(ex.serviceName)
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    getString(R.string.gift_card_out_of_stock_error),
                                    getString(R.string.button_close),
                                    getString(R.string.gift_card_contact_support)
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            "$serviceName Issue: Out of Stock",
                                            sendToService = true,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                        ex.errorCode == 500 -> {
                            val serviceName = giftCardProviderName(ex.serviceName)
                            viewModel.logError(ex, "${ex.serviceName} returned error: Error 500")
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    // A keyed error (maintenance, kill switch) says more than "server error":
                                    // its translated text, else the provider's own, as in the generic dialog
                                    ex.errorKeyMessage?.let { getString(it) }
                                        ?: ex.errorKeyText
                                        ?: getString(R.string.gift_card_server_error, serviceName),
                                    getString(R.string.button_close),
                                    when (ex.serviceName) {
                                        ServiceName.CTXSpend -> getString(R.string.gift_card_contact_ctx)
                                        ServiceName.CardsRelay -> getString(R.string.gift_card_contact_cardsrelay)
                                        else -> getString(R.string.gift_card_contact_piggycards)
                                    }
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            "${ex.serviceName} Issue: Purchase, Internal Server Error",
                                            sendToService = true,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                        ex.isRegionNotAllowed -> {
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    getString(R.string.gift_card_server_region_error),
                                    getString(R.string.button_close),
                                    getString(R.string.gift_card_contact_support)
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            "DashSpend Issue: Purchase, Region Not Allowed",
                                            sendToService = false,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                        else -> {
                            if (isAdded) {
                                AdaptiveDialog.create(
                                    R.drawable.ic_error,
                                    getString(R.string.gift_card_purchase_failed),
                                    purchaseFailureText(requireContext(), ex),
                                    getString(R.string.button_close),
                                    getString(R.string.gift_card_contact_support)
                                ).show(requireActivity()) { result ->
                                    if (result == true) {
                                        val intent = viewModel.createEmailIntent(
                                            subject = "DashPay DashSpend Issue: Purchase Error",
                                            sendToService = false,
                                            ex
                                        )

                                        val chooser = Intent.createChooser(
                                            intent,
                                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                                        )
                                        launcher.launch(chooser)
                                    }
                                }
                            }
                        }
                    }
                    return@launch
                }

                val dashPaymentUrl = data.first().paymentUrls?.get("DASH.DASH")
                if (dashPaymentUrl == null) {
                    log.error("paymentUrls missing DASH.DASH for gift card ${data.first().id}")
                    hideLoading()
                    if (isAdded) {
                        AdaptiveDialog.create(
                            R.drawable.ic_error,
                            getString(R.string.gift_card_purchase_failed),
                            getString(R.string.gift_card_error),
                            getString(R.string.button_close)
                        ).show(requireActivity())
                    }
                    return@launch
                }
                val transactionId = createSendingRequestFromDashUri(dashPaymentUrl, data)
                transactionId?.let {
                    enterAmountViewModel.clearSavedState()
                    showGiftCardDetailsDialog(it)
                }
            } finally {
                viewModel.releaseUnusedSubmission()
            }
        }
    }

    /** A CardsRelay refusal with its own message; no order was created. */
    private fun showCardsRelayOrderError(ex: CTXSpendException, error: CardsRelayOrderError) {
        viewModel.logError(ex, "CardsRelay refused the order: ${ex.errorCode} ${ex.apiErrorCode} -> $error")
        if (!isAdded) {
            return
        }
        when (error) {
            CardsRelayOrderError.SIGN_IN_AGAIN -> AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.token_expired_title),
                getString(R.string.gift_card_sign_in_again, GiftCardProviderType.CardsRelay.name),
                getString(R.string.button_close)
            ).show(requireActivity())
            CardsRelayOrderError.TEMPORARILY_UNAVAILABLE -> AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.gift_card_purchase_failed),
                getString(R.string.gift_card_provider_unavailable, GiftCardProviderType.CardsRelay.name),
                getString(R.string.button_close)
            ).show(requireActivity())
            CardsRelayOrderError.TRY_AGAIN_SHORTLY -> AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.gift_card_purchase_failed),
                getString(R.string.gift_card_try_again_shortly),
                getString(R.string.button_close)
            ).show(requireActivity())
            CardsRelayOrderError.REQUEST_IN_PROGRESS -> AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.gift_card_purchase_failed),
                getString(R.string.gift_card_request_in_progress, GiftCardProviderType.CardsRelay.name),
                getString(R.string.button_close)
            ).show(requireActivity())
            // the user can close this and pick another amount or provider
            CardsRelayOrderError.OUT_OF_STOCK, CardsRelayOrderError.MERCHANT_DISABLED -> AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.gift_card_purchase_failed),
                getString(
                    if (error == CardsRelayOrderError.OUT_OF_STOCK) {
                        R.string.gift_card_amount_sold_out
                    } else {
                        R.string.gift_card_provider_merchant_disabled
                    },
                    GiftCardProviderType.CardsRelay.name
                ),
                getString(R.string.button_close)
            ).show(requireActivity())
            CardsRelayOrderError.UNPAID_ORDERS_BLOCK,
            CardsRelayOrderError.DAILY_LIMIT,
            CardsRelayOrderError.ORDER_REFUSED,
            CardsRelayOrderError.WALLET_ERROR -> {
                val message = when (error) {
                    CardsRelayOrderError.UNPAID_ORDERS_BLOCK -> getString(R.string.gift_card_unpaid_orders_block)
                    CardsRelayOrderError.DAILY_LIMIT -> getString(R.string.gift_card_daily_limit_error)
                    CardsRelayOrderError.ORDER_REFUSED ->
                        getString(R.string.gift_card_order_refused, GiftCardProviderType.CardsRelay.name)
                    // a wallet bug (refund address, idempotency key): nothing the user can fix; logged above
                    else -> getString(R.string.gift_card_error)
                }
                val subject = when (error) {
                    CardsRelayOrderError.UNPAID_ORDERS_BLOCK -> "CardsRelay Issue: Orders Paused, Unpaid Orders"
                    CardsRelayOrderError.DAILY_LIMIT -> "CardsRelay Issue: Spending Limit Problem"
                    CardsRelayOrderError.ORDER_REFUSED -> "CardsRelay Issue: Order Refused"
                    else -> "CardsRelay Issue: Purchase Error"
                }
                AdaptiveDialog.create(
                    R.drawable.ic_error,
                    getString(R.string.gift_card_purchase_failed),
                    message,
                    getString(R.string.button_close),
                    getString(R.string.gift_card_contact_cardsrelay)
                ).show(requireActivity()) { result ->
                    if (result == true) {
                        val intent = viewModel.createEmailIntent(subject, sendToService = true, ex)
                        val chooser = Intent.createChooser(
                            intent,
                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                        )
                        launcher.launch(chooser)
                    }
                }
            }
        }
    }

    private fun showInsufficientFunds() {
        if (isAdded) {
            AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.insufficient_money_title),
                getString(R.string.insufficient_money_msg),
                getString(R.string.button_close)
            ).show(requireActivity())
        }
    }

    private fun showNotSynced() {
        if (isAdded) {
            AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.gift_card_purchase_failed),
                getString(R.string.send_coins_fragment_hint_replaying),
                getString(R.string.button_close)
            ).show(requireActivity())
        }
    }

    private suspend fun createSendingRequestFromDashUri(
        url: String,
        giftCards: List<GiftCardInfo>
    ): String? {
        return try {
            // submission and order recording together, so a destroyed view cannot separate them
            viewModel.payAndRecordOrder(url, giftCards)
        } catch (x: InsufficientFundsException) {
            hideLoading()
            log.error("purchaseGiftCard InsufficientMoneyException", x)
            showInsufficientFunds()
            null
        } catch (ex: PaymentSubmissionPendingException) {
            // The payment left the device but the merchant's answer was lost. The wallet keeps
            // checking the network in the background; the transaction shows up as sent once it is
            // found, and its inputs are released if it never appears. Don't let the user retry now.
            log.warn("purchaseGiftCard submission result unknown for {}", ex.txId, ex)
            // payAndRecordOrder has already recorded the order against this transaction id.
            enterAmountViewModel.clearSavedState()
            showPaymentPending()
            null
        } catch (ex: PaymentStillConfirmingException) {
            // An earlier payment's outcome is still unknown and its inputs could not be kept out
            // of this one. Nothing was sent; the order rows recorded for it are discarded by
            // payAndRecordOrder like any other unsent payment.
            log.warn("purchaseGiftCard refused, an earlier payment is still being confirmed", ex)
            hideLoading()
            if (isAdded) {
                AdaptiveDialog.create(
                    R.drawable.ic_warning,
                    getString(R.string.payment_submission_pending_title),
                    getString(R.string.payment_still_confirming),
                    getString(R.string.button_close)
                ).show(requireActivity())
            }
            null
        } catch (ex: SendEngineNotSyncedException) {
            // The wallet has not caught up with the chain. Nothing was sent, payAndRecordOrder
            // discards the order rows, and the same purchase works once the sync finishes: say
            // that, not "contact support".
            log.warn("purchaseGiftCard refused, the wallet is not synced yet", ex)
            hideLoading()
            if (isAdded) {
                AdaptiveDialog.create(
                    R.drawable.ic_error,
                    getString(R.string.send_coins_error_msg),
                    getString(R.string.send_coins_fragment_hint_replaying),
                    getString(R.string.button_close)
                ).show(requireActivity())
            }
            null
        } catch (ex: DuplicateGiftCardSubmissionException) {
            // A purchase is already submitted or unresolved for this order. Do not start another.
            log.warn("ignoring duplicate gift card submission, state is {}", ex.state)
            hideLoading()
            null
        } catch (ex: DirectPayException) {
            log.error("purchaseGiftCard DirectPayException", ex)
            hideLoading()
            if (isAdded) {
                AdaptiveDialog.create(
                    R.drawable.ic_error,
                    getString(R.string.payment_request_problem_title),
                    getString(R.string.payment_request_problem_message),
                    getString(R.string.button_close)
                ).show(requireActivity()) {
                    val intent = viewModel.createEmailIntent(
                        subject = "DashPay DashSpend Issue: DirectPay Error",
                        sendToService = false,
                        CTXSpendException(ex.message ?: "purchase gift card error: direct pay", cause = ex)
                    )

                    val chooser = Intent.createChooser(
                        intent,
                        getString(R.string.report_issue_dialog_mail_intent_chooser)
                    )
                    launcher.launch(chooser)
                }
            }
            null
        } catch (ex: Exception) {
            log.error("purchaseGiftCard error", ex)
            hideLoading()
            if (isAdded) {
                val message = getString(
                    when {
                        ex.cause?.isPaymentUriParseError == true &&
                            ex.message?.contains("mismatched network") == true ->
                            R.string.gift_card_error_wrong_network
                        else -> R.string.gift_card_error
                    }
                )
                AdaptiveDialog.create(
                    R.drawable.ic_error,
                    getString(R.string.send_coins_error_msg),
                    message,
                    getString(R.string.button_close),
                    getString(R.string.gift_card_contact_support)
                ).show(requireActivity()) { result ->
                    if (result == true) {
                        val intent = viewModel.createEmailIntent(
                            subject = "DashPay DashSpend Issue: Purchase Error",
                            sendToService = false,
                            CTXSpendException(
                                ex.message ?: "purchase gift card error: sending payment",
                                viewModel.giftCardMerchant.value?.source,
                                cause = ex
                            )
                        )

                        val chooser = Intent.createChooser(
                            intent,
                            getString(R.string.report_issue_dialog_mail_intent_chooser)
                        )
                        launcher.launch(chooser)
                    }
                }
            }
            null
        }
    }

    /**
     * The payment was submitted but its result is unknown. Leave the purchase flow afterwards:
     * this order is paid for as far as we know, and keeping the sheet open would put a live
     * Confirm button back in front of the user once the warning is closed. Clearing the entered
     * amount is not enough on its own, because the cart comes from the view model's order info,
     * so Confirm would place and pay for a second identical order out of any other unlocked
     * outputs.
     */
    private fun showPaymentPending() {
        hideLoading()
        if (isAdded) {
            AdaptiveDialog.create(
                R.drawable.ic_warning,
                getString(R.string.payment_submission_pending_title),
                getString(R.string.payment_submission_pending_message),
                getString(R.string.button_close)
            ).show(requireActivity()).also { dismissPurchaseFlow() }
        }
    }

    /** Returns to the start of the flow and closes this sheet, as a successful purchase does. */
    private fun dismissPurchaseFlow() {
        val navController = findNavController()
        navController.popBackStack(navController.graph.startDestinationId, false)
        this@PurchaseGiftCardConfirmDialog.dismissAllowingStateLoss()
    }

    private fun showGiftCardDetailsDialog(txId: String) {
        if (isAdded) {
            if (viewModel.giftCardOrderInfo.value.entries.sumOf { it.value } > 1) {
                GiftCardOrderDetailsDialog.newInstance(txId).show(requireActivity()).also {
                    val navController = findNavController()
                    navController.popBackStack(navController.graph.startDestinationId, false)
                    this@PurchaseGiftCardConfirmDialog.dismissAllowingStateLoss()
                }
            } else {
                GiftCardDetailsDialog.newInstance(txId).show(requireActivity()).also {
                    val navController = findNavController()
                    navController.popBackStack(navController.graph.startDestinationId, false)
                    this@PurchaseGiftCardConfirmDialog.dismissAllowingStateLoss()
                }
            }
        }
    }

    private fun showLoading() {
        _uiState.value = _uiState.value.copy(isLoading = true)
        dialog?.setCancelable(false)
        dialog?.setCanceledOnTouchOutside(false)
    }

    private fun hideLoading() {
        if (isAdded) {
            _uiState.value = _uiState.value.copy(isLoading = false)
            dialog?.setCancelable(true)
            dialog?.setCanceledOnTouchOutside(true)
        }
    }
}

// ─── Layer 2: state-collection bridge ────────────────────────────────────────
@Composable
private fun PurchaseGiftCardConfirmContent(
    uiStateFlow: StateFlow<PurchaseConfirmUIState>,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val uiState by uiStateFlow.collectAsState()
    PurchaseGiftCardConfirmView(
        uiState = uiState,
        onCancel = onCancel,
        onConfirm = onConfirm
    )
}

// ─── Layer 3: pure UI (used by previews) ─────────────────────────────────────
@Composable
internal fun PurchaseGiftCardConfirmView(
    uiState: PurchaseConfirmUIState,
    onCancel: () -> Unit = {},
    onConfirm: () -> Unit = {}
) {
    val colors = LocalDashColors.current
    Column(
        modifier = if (uiState.useExpandedLayout) {
            Modifier
                .fillMaxSize()
                .padding(bottom = 24.dp)
        } else {
            Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp)
        }
    ) {
        NavBarTitle(
            title = stringResource(R.string.purchase_confirm_transaction)
        )

        Column(
            modifier = Modifier
                // Always allow the body to scroll so the pinned buttons below stay
                // visible on short screens. fill = false keeps the sheet wrapping its
                // content when it fits, and only caps/scrolls the body when it doesn't.
                .weight(1f, fill = uiState.useExpandedLayout)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            EnterAmount(
                primaryAmount = uiState.purchaseValueText,
                currencyCodes = listOf(Constants.USD_CURRENCY),
                showSecondary = false,
                showMaxButton = false,
                showPrimaryChevron = false,
                showBalanceButton = false
            )

            // Detail card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(
                        elevation = 20.dp,
                        shape = RoundedCornerShape(20.dp),
                        spotColor = Color(0x1AB8C1CC),
                        ambientColor = Color(0x1AB8C1CC)
                    )
                    .clip(RoundedCornerShape(20.dp))
                    .background(colors.backgroundSecondary)
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // FROM row — Dash Wallet
                ConfirmRow(
                    label = stringResource(R.string.purchase_gift_card_from),
                    isCaption = true
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_dash_pay),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    ConfirmValueText(
                        text = stringResource(R.string.dash_wallet_name),
                        isCaption = true
                    )
                }

                // TO row — Merchant
                ConfirmRow(
                    label = stringResource(R.string.purchase_gift_card_to),
                    isCaption = true
                ) {
                    MerchantLogo(
                        merchantName = uiState.merchantName,
                        logoUrl = uiState.merchantLogoUrl,
                        size = 18.dp,
                        shape = RoundedCornerShape(4.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    ConfirmValueText(
                        text = uiState.merchantName,
                        isCaption = true
                    )
                }

                // GIFT CARD VALUE row
                ConfirmRow(label = stringResource(R.string.purchase_gift_card_total_label)) {
                    ConfirmValueText(text = uiState.giftCardTotalText)
                }

                // Optional denomination breakdown
                uiState.breakdownText?.let { breakdown ->
                    ConfirmRow(label = stringResource(R.string.purchase_gift_card_quantity_label)) {
                        ConfirmValueText(
                            text = breakdown,
                            textAlign = TextAlign.End
                        )
                    }
                }

                // DISCOUNT or FEE row
                ConfirmRow(
                    label = stringResource(
                        if (uiState.isFee) R.string.purchase_gift_card_fee else R.string.purchase_gift_card_discount
                    )
                ) {
                    ConfirmValueText(text = uiState.discountText)
                }

                // YOU PAY row
                ConfirmRow(label = stringResource(R.string.purchase_gift_card_you_pay)) {
                    ConfirmValueText(text = uiState.youPayText)
                }
            }
        }

        // Bottom buttons (btn-l tinted-gray + btn-l filled-blue)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
                .animateContentSize(),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            DashButton(
                text = stringResource(R.string.cancel),
                style = Style.TintedGray,
                size = Size.Large,
                onClick = onCancel,
                modifier = Modifier.weight(1f),
                isEnabled = !uiState.isLoading
            )
            DashButton(
                text = stringResource(R.string.purchase_gift_card_confirm),
                style = Style.FilledBlue,
                size = Size.Large,
                isLoading = uiState.isLoading,
                onClick = onConfirm,
                isEnabled = uiState.isNetworkAvailable && !uiState.isLoading && !uiState.submissionBlocked,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ConfirmRow(
    label: String,
    isCaption: Boolean = false,
    trailing: @Composable () -> Unit
) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = if (isCaption) MyTheme.Typography.FootnoteMedium else MyTheme.Typography.BodyMediumMedium,
            color = colors.textTertiary,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) { trailing() }
    }
}

@Composable
private fun ConfirmValueText(
    text: String,
    isCaption: Boolean = false,
    textAlign: TextAlign = TextAlign.End
) {
    val colors = LocalDashColors.current
    Text(
        text = text,
        style = if (isCaption) MyTheme.Typography.Footnote else MyTheme.Typography.BodyMedium,
        color = colors.textPrimary,
        textAlign = textAlign
    )
}

// ─── Previews ────────────────────────────────────────────────────────────────

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun PurchaseGiftCardConfirmPreview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "25.00",
            giftCardTotalText = "$25",
            discountText = "5%",
            youPayText = "$23.75"
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun PurchaseGiftCardConfirmFeePreview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "25.00",
            giftCardTotalText = "$25",
            discountText = "9.2%",
            isFee = true,
            youPayText = "$27.30"
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun PurchaseGiftCardConfirmBreakdownPreview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "60.00",
            giftCardTotalText = "$60",
            breakdownText = "1 x $10\n2 x $25",
            discountText = "5%",
            youPayText = "$57.00"
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun PurchaseGiftCardConfirmBreakdown2Preview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "60.00",
            giftCardTotalText = "$60",
            breakdownText = "3 x $20",
            discountText = "5%",
            youPayText = "$57.00"
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun PurchaseGiftCardConfirmLoadingPreview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "25.00",
            giftCardTotalText = "$25",
            discountText = "5%",
            youPayText = "$23.75",
            isLoading = true
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7, heightDp = 720)
@Composable
private fun PurchaseGiftCardConfirmExpandedPreview() {
    PurchaseGiftCardConfirmView(
        uiState = PurchaseConfirmUIState(
            merchantName = "Target",
            purchaseValueText = "260.00",
            giftCardTotalText = "$260",
            breakdownText = "1 x \$5\n2 x \$10\n3 x \$25\n2 x \$50\n1 x \$80",
            discountText = "5%",
            youPayText = "$247.00"
        )
    )
}

/**
 * What the buyer is told about a failed order that has no dialog of its own: the provider's reason when it
 * gave one. Never the exception's message, which is technical text for the log and the support report.
 */
internal fun purchaseFailureText(context: Context, ex: CTXSpendException): String =
    ex.errorKeyMessage?.let { context.getString(it) }
        ?: ex.errorKeyText
        ?: ex.providerReason?.takeIf { it.isNotBlank() }
        ?: if (ex.isNoResponse) {
            context.getString(R.string.gift_card_no_response, giftCardProviderName(ex.serviceName))
        } else {
            context.getString(R.string.gift_card_error)
        }

/** The provider's name as the purchase-failure dialogs and support emails show it. */
internal fun giftCardProviderName(serviceName: String?): String = when (serviceName) {
    ServiceName.CTXSpend -> "CTX"
    ServiceName.CardsRelay -> "CardsRelay"
    else -> "PiggyCards"
}
