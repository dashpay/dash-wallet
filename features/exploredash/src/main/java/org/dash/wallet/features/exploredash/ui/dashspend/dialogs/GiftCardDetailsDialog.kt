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

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Size
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.text.HtmlCompat
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.zxing.BarcodeFormat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.money.TxIds
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashList
import org.dash.wallet.common.ui.components.ListItem
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.NavBarBackClose
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.dialogs.ComposeBottomSheet
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.util.DeepLinkDestination
import org.dash.wallet.common.util.Qr
import org.dash.wallet.common.util.copy
import org.dash.wallet.common.util.deepLinkNavigate
import org.dash.wallet.common.util.findFragmentActivity
import org.dash.wallet.common.util.openCustomTab
import org.dash.wallet.features.exploredash.BuildConfig
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.Barcode
import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel
import org.dash.wallet.features.exploredash.ui.explore.MerchantLogo
import org.slf4j.LoggerFactory
import java.text.DecimalFormat
import java.text.NumberFormat
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Currency
import org.dash.wallet.common.R as CommonR

private val log = LoggerFactory.getLogger(GiftCardDetailsDialog::class.java)

@AndroidEntryPoint
class GiftCardDetailsDialog : ComposeBottomSheet() {
    companion object {
        private const val ARG_TRANSACTION_ID = "transactionId"
        private const val ARG_CARD_INDEX = "cardIndex"
        private const val WAIT_LIMIT_FOR_ERROR = 60

        /** [transactionId] is the hex transaction id (`Sha256Hash.toString()` format). */
        fun newInstance(transactionId: String, cardIndex: Int = 0) =
            GiftCardDetailsDialog().apply {
                arguments = bundleOf(
                    ARG_TRANSACTION_ID to transactionId,
                    ARG_CARD_INDEX to cardIndex
                )
            }
    }
    override val backgroundStyle = R.style.PrimaryBackground
    override val forceExpand = true

    private val viewModel by viewModels<GiftCardDetailsViewModel>()
    private val ctxSpendViewModel by activityViewModels<DashSpendViewModel>()
    private var originalBrightness: Float = -1f

    private val bottomSheetCallback = object : BottomSheetBehavior.BottomSheetCallback() {
        override fun onStateChanged(bottomSheet: View, newState: Int) {}
        override fun onSlide(bottomSheet: View, slideOffset: Float) {
            if (slideOffset < -0.5) setMaxBrightness(false)
        }
    }

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {}

    @Composable
    override fun Content() {
        GiftCardDetailsContent(
            viewModel = viewModel,
            waitLimitForError = WAIT_LIMIT_FOR_ERROR,
            onCloseClick = { dismiss() },
            onMaxBrightness = { enable -> setMaxBrightness(enable) },
            onViewTransaction = {
                deepLinkNavigate(DeepLinkDestination.Transaction(viewModel.transactionId))
            },
            onContactSupport = { contactSupport() },
            onOrderHelp = { url -> openOrderHelp(url) },
            onErrorLogged = { error, message -> ctxSpendViewModel.logError(error, message) }
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        requireArguments().getString(ARG_TRANSACTION_ID)?.let { transactionId ->
            val cardIndex = requireArguments().getInt(ARG_CARD_INDEX, 0)
            viewModel.init(transactionId, cardIndex)
        }

        subscribeToBottomSheetCallback()
    }

    private fun contactSupport() {
        val error = viewModel.uiState.value.error as? CTXSpendException
        val intent = ctxSpendViewModel.createEmailIntent(
            "${error?.serviceName ?: "DashSpend"} Issue with tx: ${TxIds.toBase58(viewModel.transactionId)}",
            sendToService = true,
            error,
            // no purchase is under way here: the report takes the merchant and amounts from the saved cards
            orderedCards = viewModel.uiState.value.giftCards
        )
        val chooser = Intent.createChooser(intent, getString(R.string.report_issue_dialog_mail_intent_chooser))
        launcher.launch(chooser)
    }

    private fun openOrderHelp(url: String) {
        // only that it was used: neither the order nor the user
        viewModel.logEvent(AnalyticsConstants.DashSpend.ORDER_HELP)
        try {
            requireActivity().openCustomTab(url)
        } catch (e: ActivityNotFoundException) {
            log.warn("there is no browser to open the order help page")
            Toast.makeText(requireContext(), R.string.gift_card_order_help_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private fun setMaxBrightness(enable: Boolean) {
        val window = dialog?.window ?: return
        val params = window.attributes
        if (enable) {
            if (originalBrightness < 0) originalBrightness = params.screenBrightness
            params.screenBrightness = 1.0f
        } else {
            params.screenBrightness = originalBrightness
        }
        window.attributes = params
    }

    private fun subscribeToBottomSheetCallback() {
        val bottomSheet = (dialog as BottomSheetDialog)
            .findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let { BottomSheetBehavior.from(it).addBottomSheetCallback(bottomSheetCallback) }
    }

    override fun dismiss() {
        setMaxBrightness(false)
        super.dismiss()
    }

    override fun onDestroyView() {
        val bottomSheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let { BottomSheetBehavior.from(it).removeBottomSheetCallback(bottomSheetCallback) }
        setMaxBrightness(false)
        super.onDestroyView()
    }
}

// ─── Composable UI ───────────────────────────────────────────────────────────

@Composable
private fun GiftCardDetailsContent(
    viewModel: GiftCardDetailsViewModel,
    waitLimitForError: Int,
    onCloseClick: () -> Unit,
    onMaxBrightness: (Boolean) -> Unit,
    onViewTransaction: () -> Unit,
    onContactSupport: () -> Unit,
    onOrderHelp: (String) -> Unit,
    onErrorLogged: (Exception, String) -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }

    LaunchedEffect(uiState.error, uiState.queries) {
        if (uiState.error != null && uiState.queries == waitLimitForError) {
            onErrorLogged(
                uiState.error!!,
                "${uiState.giftCard?.merchantName} did not deliver the card after $waitLimitForError tries"
            )
        }
    }

    val orderHelpUrl = remember(uiState.serviceName, uiState.giftCard?.note) { viewModel.orderHelpUrl(uiState) }

    GiftCardDetailsView(
        uiState = uiState,
        waitLimitForError = waitLimitForError,
        onOrderHelp = orderHelpUrl?.let { url -> { onOrderHelp(url) } },
        onCloseClick = onCloseClick,
        onMaxBrightness = onMaxBrightness,
        onViewTransaction = onViewTransaction,
        onContactSupport = onContactSupport,
        onHowToUse = { viewModel.logEvent(AnalyticsConstants.DashSpend.HOW_TO_USE) },
        onBalanceCheck = { url -> context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) },
        onCopyNumber = { number -> number.copy(activity, "card number") },
        onCopyPin = { pin -> pin.copy(activity, "card pin") },
        onCopyOrder = { order -> order.copy(activity, "order") },
        onRefresh = {
            viewModel.refresh()
        }
    )
}

/**
 * "Taking more time than usual": only while the sheet is still asking, and not for an order waiting for
 * the right account (the notice says what to do). After [waitLimitForError] answers, or for CardsRelay
 * after [GiftCardUIState.isTakingLonger]'s 30 seconds, which a count of answers at its slower rate would
 * put off by minutes, also before CardsRelay has an order status to give.
 */
internal fun showsTimeoutError(uiState: GiftCardUIState, waitLimitForError: Int): Boolean =
    !uiState.accountRequired && !uiState.pollingStopped &&
        when (uiState.status) {
            GiftCardStatus.UNPAID, GiftCardStatus.PAID ->
                uiState.queries >= waitLimitForError || uiState.isTakingLonger
            // CardsRelay, an order looked up by its transaction that it has not recorded yet: no status
            null -> uiState.isTakingLonger
            else -> false
        }

/**
 * Whether the sheet shows [GiftCardUIState.error]. An error that stopped the polling is final, so it is
 * shown without waiting for the limit: a failure to ask at all (not logged in, no answer) that has no
 * order status. So is an ended order ([GiftCardUIState.hasOrderEnded]), even one still watched for what
 * comes next (CardsRelay: a refund on its way, an underpaid order). A card that already has its number or
 * link is shown as it is: an error from asking the provider (for another card of the order, or an answer
 * that came late) must not hide it. A restored card can have its barcode before its number: that is
 * enough to redeem it.
 */
internal fun showsError(uiState: GiftCardUIState, waitLimitForError: Int): Boolean {
    val hasDetails = uiState.barcode != null ||
        uiState.giftCard?.let { it.number != null || !it.merchantUrl.isNullOrEmpty() } == true
    return !uiState.accountRequired &&
        (showsTimeoutError(uiState, waitLimitForError) || uiState.pollingStopped || uiState.hasOrderEnded) &&
        uiState.error != null &&
        !hasDetails
}

@Composable
internal fun GiftCardDetailsView(
    uiState: GiftCardUIState,
    waitLimitForError: Int = 60,
    onCloseClick: () -> Unit = {},
    onMaxBrightness: (Boolean) -> Unit = {},
    onViewTransaction: () -> Unit = {},
    onContactSupport: () -> Unit = {},
    // null when the order has no help page
    onOrderHelp: (() -> Unit)? = null,
    onHowToUse: () -> Unit = {},
    onBalanceCheck: (String) -> Unit = {},
    onCopyNumber: (String) -> Unit = {},
    onCopyPin: (String) -> Unit = {},
    onCopyOrder: (String) -> Unit = {},
    onRefresh: () -> Unit = {}
) {
    val colors = LocalDashColors.current
    var showHowToUse by remember { mutableStateOf(false) }

    val shouldShowTimeoutError = showsTimeoutError(uiState, waitLimitForError)
    val shouldShowError = showsError(uiState, waitLimitForError)

    Column(
        modifier = Modifier
            .fillMaxWidth()
    ) {
        NavBarBackClose(onBackClick = onCloseClick, onCloseClick = onCloseClick)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                // the sheet is as tall as the screen but starts below its top: that much of its end is off screen
                .padding(bottom = 20.dp + dimensionResource(CommonR.dimen.offset_dialog_margin_top)),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            MerchantHeader(uiState = uiState)

            GiftCardItemCard(
                giftCard = uiState.giftCard,
                barcode = uiState.barcode,
                order = uiState.giftCard?.note,
                shouldShowError = shouldShowError,
                shouldShowTimeoutError = shouldShowTimeoutError,
                error = uiState.error,
                onMaxBrightness = onMaxBrightness,
                onBalanceCheck = { uiState.giftCard?.merchantUrl?.let { onBalanceCheck(it) } },
                onCopyNumber = onCopyNumber,
                onCopyPin = onCopyPin,
                onCopyOrder = onCopyOrder,
                onRefresh = onRefresh,
                accountRequired = uiState.accountRequired,
                // a card a partly refunded order did not issue: it will never arrive, so no waiting
                isNotIssued = uiState.notice != null &&
                    uiState.status == GiftCardStatus.FULFILLED &&
                    uiState.giftCard?.number.isNullOrEmpty() &&
                    uiState.giftCard?.merchantUrl.isNullOrEmpty()
            )

            uiState.notice?.let { notice ->
                DashList {
                    ListItem(title = stringResource(notice.resourceId, *notice.args.toTypedArray()))
                }
            }

            DashList {
                NavigationRow(
                    label = stringResource(R.string.purchase_view_transaction),
                    onClick = onViewTransaction
                )
            }

            if (shouldShowError && (uiState.error as? CTXSpendException)?.isRefund != true) {
                val supportLabel = when ((uiState.error as? CTXSpendException)?.serviceName) {
                    ServiceName.CTXSpend -> stringResource(R.string.gift_card_contact_ctx)
                    ServiceName.PiggyCards -> stringResource(R.string.gift_card_contact_piggycards)
                    ServiceName.CardsRelay -> stringResource(R.string.gift_card_contact_cardsrelay)
                    else -> stringResource(R.string.gift_card_contact_support)
                }
                DashList {
                    NavigationRow(label = supportLabel, onClick = onContactSupport)
                }
            }

            // also for a delivered card (its code may not work) and a refund, which have no support row
            onOrderHelp?.let { onClick ->
                DashList {
                    NavigationRow(label = stringResource(R.string.gift_card_order_help), onClick = onClick)
                }
            }

            if (!showHowToUse) {
                DashButton(
                    text = stringResource(R.string.purchase_see_how_to_use_gift_card),
                    style = Style.PlainBlue,
                    onClick = {
                        onHowToUse()
                        showHowToUse = true
                    }
                )
            } else {
                HowToUseCard()
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = stringResource(R.string.purchase_powered_by),
                    style = MyTheme.Typography.LabelMedium,
                    color = colors.textTertiary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )

                val poweredByRes = when (uiState.serviceName) {
                    ServiceName.CTXSpend -> R.drawable.ic_ctx_logo_blue
                    ServiceName.CardsRelay -> R.drawable.ic_cardsrelay_logo
                    else -> R.drawable.ic_piggycards_logo
                }
                Image(
                    painter = painterResource(poweredByRes),
                    contentDescription = null,
                    modifier = Modifier.height(22.dp)
                )
            }
        }
    }
}

@Composable
private fun MerchantHeader(uiState: GiftCardUIState) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MerchantLogo(
            merchantName = uiState.giftCard?.merchantName,
            logoBitmap = uiState.icon,
            size = 50.dp,
            shape = CircleShape
        )

        Column(modifier = Modifier.padding(start = 15.dp)) {
            Text(
                text = uiState.giftCard?.merchantName.orEmpty().ifEmpty {
                    // CardsRelay doesn't name the merchant of an order looked up after a restore
                    if (uiState.giftCard != null || uiState.noSavedCard) {
                        stringResource(R.string.explore_payment_gift_card)
                    } else {
                        ""
                    }
                },
                style = MyTheme.Typography.BodyMediumMedium,
                color = colors.textPrimary
            )
            uiState.date?.let { date ->
                val datePart = date.format(DateTimeFormatter.ofPattern("MMMM dd, yyyy"))
                val timePart = date.format(DateTimeFormatter.ofPattern("h:mm a"))
                Text(
                    text = stringResource(R.string.purchase_gift_card_date_format, datePart, timePart),
                    style = MyTheme.Typography.LabelMedium,
                    color = colors.textTertiary
                )
            }
        }
    }
}

@Composable
private fun GiftCardItemCard(
    giftCard: GiftCard?,
    barcode: Barcode?,
    order: String?,
    shouldShowError: Boolean,
    shouldShowTimeoutError: Boolean,
    error: Exception?,
    onMaxBrightness: (Boolean) -> Unit,
    onBalanceCheck: () -> Unit,
    onCopyNumber: (String) -> Unit,
    onCopyPin: (String) -> Unit,
    onCopyOrder: (String) -> Unit,
    onRefresh: () -> Unit,
    accountRequired: Boolean = false,
    isNotIssued: Boolean = false
) {
    val colors = LocalDashColors.current
    val currencyFormat = remember {
        (NumberFormat.getCurrencyInstance() as DecimalFormat).apply {
            currency = Currency.getInstance(Constants.USD_CURRENCY)
        }
    }

    // left empty while it isn't known, never shown as $0.00
    val price = giftCard?.price?.takeIf { it > 0.0 }?.let { currencyFormat.format(it) }.orEmpty()
    val hasNumber = !giftCard?.number.isNullOrEmpty()
    val hasPin = !giftCard?.pin.isNullOrEmpty()
    val hasMerchantUrl = !giftCard?.merchantUrl.isNullOrEmpty()
    val hasRedeemUrlChallenge = !giftCard?.redeemUrlChallenge.isNullOrEmpty()
    // polling stopped until the user signs in to the right account: nothing is on its way yet
    val isLoading = giftCard != null &&
        !accountRequired &&
        !isNotIssued &&
        !hasNumber &&
        !hasMerchantUrl &&
        barcode == null &&
        !shouldShowError

    DashList {
        if (isNotIssued) {
            ListItem(title = stringResource(R.string.gift_card_not_issued))
        }

        // Barcode area
        if (!shouldShowError && !hasMerchantUrl && !isNotIssued && !(accountRequired && barcode == null)) {
            BarcodeSection(
                barcode = barcode,
                onMaxBrightness = onMaxBrightness
            )
        }

        if (!hasMerchantUrl) {
            // Original purchase row
            ListItem(
                label = stringResource(R.string.purchase_original_purchase),
                trailingText = price
            )
        } else {
            ListItem(
                label = stringResource(R.string.purchase_original_purchase),
                trailingText = price,
                trailingActionText = stringResource(R.string.purchase_check_current_balance),
                onTrailingActionClick = { onBalanceCheck() }
            )
            if (hasRedeemUrlChallenge) {
                ListItem(
                    label = stringResource(R.string.purchase_redeem_url_challange),
                    trailingText = giftCard.redeemUrlChallenge,
                    trailingTrailingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_copy),
                            contentDescription = null,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onCopyNumber(giftCard.redeemUrlChallenge!!) }
                        )
                    }
                )
            }
        }

        // Error text
        if (shouldShowError && error != null) {
            val rawMessage = when {
                shouldShowTimeoutError -> stringResource(R.string.gift_card_delay)
                error is CTXSpendException && error.resourceString != null -> {
                    stringResource(
                        error.resourceString!!.resourceId,
                        *error.resourceString!!.args.toTypedArray()
                    )
                }
                else -> null
            }
            val errorText = rawMessage?.let {
                HtmlCompat.fromHtml(it, HtmlCompat.FROM_HTML_MODE_COMPACT).toString()
            } ?: stringResource(R.string.gift_card_details_error)

            ListItem(title = errorText)
        }

        // Card number row
        if (hasNumber && !shouldShowError) {
            ListItem(
                label = stringResource(R.string.purchase_card_number),
                trailingText = giftCard.number ?: "",
                trailingTrailingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = null,
                        modifier = Modifier
                            .size(14.dp)
                            .clickable { onCopyNumber(giftCard.number!!) }
                    )
                }
            )
        }

        // A barcode value in a format the wallet cannot draw is shown as text
        val barcodeText = giftCard?.barcodeValue?.takeIf { giftCard.barcodeFormat == null }
        if (barcodeText != null && !shouldShowError) {
            ListItem(
                label = stringResource(R.string.gift_card_barcode_value),
                trailingText = barcodeText,
                trailingTrailingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = null,
                        modifier = Modifier
                            .size(14.dp)
                            .clickable { onCopyNumber(barcodeText) }
                    )
                }
            )
        }

        // Card PIN row
        if (hasPin && !shouldShowError) {
            ListItem(
                label = stringResource(R.string.purchase_card_pin),
                trailingText = giftCard.pin ?: "",
                trailingTrailingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = null,
                        modifier = Modifier
                            .size(14.dp)
                            .clickable { onCopyPin(giftCard.pin!!) }
                    )
                }
            )
        }

        if (BuildConfig.DEBUG && order != null) {
            // there are UI bugs with this
            if (order.isNotEmpty()) {
                ListItem(
                    label = stringResource(R.string.purchase_order_number),
                    trailingText = order,
                    trailingTrailingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_copy),
                            contentDescription = null,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onCopyOrder(order) }
                        )
                    },
                    onClick = { onRefresh() }
                )
            }
        }

        // Cashier instructions
        if ((hasNumber || hasPin) && !shouldShowError) {
            ListItem(
                helpTextAbove = stringResource(R.string.purchase_cashier_instructions),
                title = stringResource(R.string.purchase_cashier_instructions_body)
            )
        }

        // Loading indicator
        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = colors.dashBlue,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}

@Composable
private fun BarcodeSection(
    barcode: Barcode?,
    onMaxBrightness: (Boolean) -> Unit
) {
    val density = LocalDensity.current
    val colors = LocalDashColors.current
    var barcodeBitmap by remember(barcode) { mutableStateOf<Bitmap?>(null) }
    var barcodeError by remember(barcode) { mutableStateOf(false) }
    var isSquareBarcode by remember(barcode) { mutableStateOf(false) }
    var containerWidthPx by remember { mutableIntStateOf(0) }
    val barcodeHeightPx = with(density) { 108.dp.toPx().toInt() }

    LaunchedEffect(barcode, containerWidthPx) {
        if (barcode != null && containerWidthPx > 0) {
            barcodeError = false
            barcodeBitmap = null
            val bitmap = try {
                withContext(Dispatchers.Default) {
                    Qr.bitmap(barcode.value, barcode.barcodeFormat, Size(containerWidthPx, barcodeHeightPx))
                }
            } catch (e: CancellationException) {
                // A width or barcode change restarted this effect; the new run owns the state.
                throw e
            } catch (e: Exception) {
                // A failing encoder can outrun cancellation; the restarted run owns the state.
                currentCoroutineContext().ensureActive()
                log.error(
                    "failed to render a ${barcode.value.length}-char ${barcode.barcodeFormat} barcode: " +
                        e.javaClass.simpleName
                )
                null
            }
            isSquareBarcode = barcode.barcodeFormat == BarcodeFormat.QR_CODE ||
                barcode.barcodeFormat == BarcodeFormat.AZTEC
            if (bitmap != null) {
                barcodeBitmap = bitmap
                onMaxBrightness(true)
            } else {
                barcodeError = true
            }
        }
    }

    // Scanners need dark bars on a light background, so the panel stays white in dark mode too.
    val panelModifier = if (barcodeBitmap != null) {
        Modifier.background(MyTheme.ColorScheme.White, RoundedCornerShape(10.dp))
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
            .then(panelModifier)
            .padding(vertical = 8.dp)
            .onGloballyPositioned { containerWidthPx = it.size.width },
        contentAlignment = Alignment.Center
    ) {
        when {
            barcodeError -> {
                PlaceholderBox(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.gift_card_barcode_failed),
                        style = MyTheme.Typography.BodySmall,
                        color = colors.red,
                        textAlign = TextAlign.Center
                    )
                }
            }

            barcodeBitmap != null -> {
                val barcodeHeight = if (isSquareBarcode) 160.dp else 78.dp
                Image(
                    bitmap = barcodeBitmap!!.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(barcodeHeight)
                )
            }

            barcode != null -> {
                // Barcode exists but bitmap still computing
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(78.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = colors.dashBlue,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            else -> {
                // No barcode yet – show placeholder text
                PlaceholderBox(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.barcode_placeholder),
                        style = MyTheme.Typography.BodySmall,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaceholderBox(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val colors = LocalDashColors.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.backgroundPrimary)
            .padding(vertical = 24.dp, horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun NavigationRow(label: String, onClick: () -> Unit) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MyTheme.Typography.TitleSmallMedium,
            color = colors.textPrimary
        )
        Icon(
            painter = painterResource(R.drawable.ic_light_gray_arrow_right),
            contentDescription = null,
            tint = colors.gray,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun HowToUseCard() {
    val colors = LocalDashColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.backgroundSecondary)
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp)
    ) {
        Text(
            text = stringResource(R.string.purchase_how_to_use_gift_card),
            style = MyTheme.Typography.LabelMediumMedium,
            color = colors.textTertiary,
            maxLines = 1,
            modifier = Modifier.padding(top = 16.dp, bottom = 4.dp)
        )

        HowToUseItem(
            iconRes = R.drawable.ic_self_checkout_blue,
            title = stringResource(R.string.purchase_self_checkout),
            description = stringResource(R.string.purchase_Request_assistance)
        )

        HowToUseItem(
            iconRes = R.drawable.ic_instore_blue,
            title = stringResource(R.string.purchase_in_store),
            description = stringResource(R.string.purchase_tell_the_cashier)
        )

        HowToUseItem(
            iconRes = R.drawable.ic_online_blue,
            title = stringResource(R.string.explore_online_merchant),
            description = stringResource(R.string.purchase_in_the_payment_section)
        )
    }
}

@Composable
private fun HowToUseItem(iconRes: Int, title: String, description: String) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp),
        verticalAlignment = Alignment.Top
    ) {
        Image(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier
                .size(26.dp)
                .padding(top = 2.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(
                text = title,
                style = MyTheme.Typography.TitleSmallSemibold,
                color = colors.textPrimary,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MyTheme.Typography.BodySmall,
                color = colors.textTertiary
            )
        }
    }
}

// ─── Previews ────────────────────────────────────────────────────────────────

private fun previewState(vararg cards: GiftCard) = GiftCardUIState(
    giftCards = cards.toMutableList(),
    barcodes = cards.toList().map {
        Barcode(it.barcodeValue!!, it.barcodeFormat!!)
    },
    date = LocalDateTime.of(2024, 8, 26, 10, 56),
    serviceName = ServiceName.CTXSpend
)

private fun fakeCard(
    index: Int,
    number: String? = null,
    pin: String? = null,
    barcode: String? = null,
    barcodeFormat: BarcodeFormat? = null,
    merchantUrl: String? = null
) = GiftCard.fromHex(
    txId = TxIds.ZERO_HASH_HEX,
    merchantName = "Target",
    price = 25.00,
    number = number,
    pin = pin,
    merchantUrl = merchantUrl,
    barcodeValue = barcode,
    barcodeFormat = barcodeFormat,
    index = index,
    note = "5x49g"
)

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun RenderedBarcodePreview() {
    GiftCardDetailsView(
        uiState = previewState(
            fakeCard(
                index = 1,
                number = "6006491727005748",
                pin = "1411",
                barcode = "6006491727005748",
                barcodeFormat = BarcodeFormat.CODE_128
            )
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun LoadingPreview() {
    GiftCardDetailsView(
        uiState = GiftCardUIState(
            giftCards = mutableListOf(fakeCard(index = 0)),
            date = LocalDateTime.of(2024, 8, 26, 10, 56),
            serviceName = ServiceName.CTXSpend
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun ClaimLinkPreview() {
    GiftCardDetailsView(
        uiState = GiftCardUIState(
            giftCards = mutableListOf(fakeCard(index = 0, merchantUrl = "https://dash.org")),
            date = LocalDateTime.of(2024, 8, 26, 10, 56),
            serviceName = ServiceName.CTXSpend
        )
    )
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7)
@Composable
private fun ErrorPreview() {
    GiftCardDetailsView(
        uiState = GiftCardUIState(
            giftCards = mutableListOf(fakeCard(index = 0)),
            date = LocalDateTime.of(2024, 8, 26, 10, 56),
            serviceName = ServiceName.CTXSpend,
            status = GiftCardStatus.REJECTED,
            error = CTXSpendException(
                "error",
                ServiceName.CTXSpend,
                401,
                "unknown error",
                IllegalArgumentException("unknown")
            )
        )
    )
}
