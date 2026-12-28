/*
 * Copyright 2026 Dash Core Group.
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

package de.schildbach.wallet.ui.payments.username

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.findNavController
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.transactions.TransactionResultActivity
import de.schildbach.wallet.ui.payments.send.DirectionRow
import de.schildbach.wallet.ui.payments.send.FromToCardStack
import de.schildbach.wallet.ui.payments.send.HIDDEN_BALANCE
import de.schildbach.wallet.ui.payments.send.ResultOverlay
import de.schildbach.wallet.ui.payments.send.RowChevron
import de.schildbach.wallet.ui.payments.send.SendingOverlay
import de.schildbach.wallet.ui.payments.send.externalSendRequiresPin
import de.schildbach.wallet.ui.payments.send.SheetOverlay
import de.schildbach.wallet.ui.payments.send.SourceBalanceTrailing
import de.schildbach.wallet.ui.payments.send.SourceRadio
import de.schildbach.wallet.ui.payments.send.currencyCodesFor
import de.schildbach.wallet.ui.shielded.toDisplay
import de.schildbach.wallet.ui.shielded.toDisplayString
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet_test.R
import javax.inject.Inject
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.handleWhenResumed
import org.dash.wallet.common.ui.components.ActionItem
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.Menu
import org.dash.wallet.common.ui.components.MyImages
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.TopNavBase
import org.dash.wallet.common.ui.enter_amount.AmountEntryPage
import org.dash.wallet.common.ui.enter_amount.AmountEntryPrimaryButton

/**
 * Enter amount and source of a private payment to a username (MO-1246, Figma 7418:54322), opened
 * by the Shielded choice of the Core / Shielded sheet with the recipient it checked
 * ([ShieldedPayRecipient.toArgs]). Continue opens the confirm sheet over it (MO-1247), which
 * reviews the recipient afresh; Confirm captures the exact request, then asks for the
 * PIN/biometric, then hands it to the app-scoped [UsernamePayExecutor], as the External Send
 * does: leaving the screen does not cancel the send.
 */
@AndroidEntryPoint
class UsernamePayAmountFragment : Fragment() {

    companion object {
        /**
         * Open the amount screen for [recipient] from a host of the pay choice (a contacts list,
         * a profile sheet). Inside [MainActivity] it is pushed on that activity's `nav_home`
         * directly, so no navigation request is left on the activity's intent to be replayed
         * when it is recreated. Elsewhere (a profile sheet over another activity, such as the
         * transaction result) it goes through [MainActivity.createIntent], as the Core payment does.
         */
        fun open(activity: FragmentActivity, recipient: ShieldedPayRecipient) {
            val navController = try {
                (activity as? MainActivity)?.findNavController(R.id.nav_host_fragment)
            } catch (e: IllegalStateException) {
                null // its nav host is not set up yet
            }
            if (navController != null && navController.graph.findNode(R.id.usernamePayAmountFragment) != null) {
                navController.navigate(R.id.usernamePayAmountFragment, recipient.toArgs())
            } else {
                activity.startActivity(
                    MainActivity.createIntent(activity, R.id.usernamePayAmountFragment, recipient.toArgs())
                )
            }
        }
    }

    private val viewModel by viewModels<UsernamePayAmountViewModel>()

    @Inject
    lateinit var authManager: AuthenticationManager

    @Inject
    lateinit var config: Configuration

    @Inject
    lateinit var lockScreenBroadcaster: LockScreenBroadcaster

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DashWalletTheme {
                    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                    BackHandler { onBack() }
                    UsernamePayAmountScreen(
                        uiState = uiState,
                        actions = UsernamePayAmountActions(
                            onBack = ::onBack,
                            onKeyInput = viewModel::onKeyInput,
                            onCurrencySelected = viewModel::onCurrencySelected,
                            onMaxClick = viewModel::onMaxClick,
                            onShowSourceSheet = viewModel::onShowSourceSheet,
                            onDismissSourceSheet = viewModel::onDismissSourceSheet,
                            onSourceSelected = viewModel::onSourceSelected,
                            onContinue = viewModel::onContinue,
                            onDismissConfirm = viewModel::onDismissConfirm,
                            onConfirm = ::authenticateAndSend,
                            onLeave = ::leave,
                            onResultClosed = viewModel::onResultAcknowledged
                        )
                    )
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Opened without a recipient (malformed arguments): nothing to pay.
        if (viewModel.uiState.value.recipient == null) {
            findNavController().popBackStack()
            return
        }
        // The SDK's confirmed Sent outcome opens the transaction result screen a Core payment
        // ends on (MO-1248), once, and only while this screen is resumed and the wallet unlocked.
        // The executor keeps the outcome until it is acknowledged, so a screen recreated or
        // returned to meanwhile opens it then. Opening acknowledges it in the same turn.
        handleWhenResumed(
            viewModel.openSuccess,
            lockScreenBroadcaster.unlocked,
            viewModel::takeSuccess,
            putBack = {}
        ) { success ->
            showSuccess(success)
            true
        }
        // This recipient's closed terminal outcome (sent, or may have gone through) ends the flow at Home.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.map { it.finished }.distinctUntilChanged().filter { it }.collect { leaveToHome() }
            }
        }
    }

    /**
     * Back is ignored while the lock screen covers this screen. It closes the source sheet or
     * the confirm sheet first, closes an outcome as its button does (a confirmed Sent opens the
     * transaction result screen), and otherwise leaves (a send in flight continues).
     */
    private fun onBack() {
        if ((activity as? LockScreenHost)?.lockScreenDisplayed == true) return
        val state = viewModel.uiState.value
        val success = state.openSuccess
        when {
            // A confirmed Sent is shown on the transaction result screen before it is acknowledged.
            success != null -> if (viewModel.takeSuccess(success)) showSuccess(success)
            state.status is UsernamePayStatus.Done -> viewModel.onResultAcknowledged()
            state.showSourceSheet -> viewModel.onDismissSourceSheet()
            state.confirm != null -> viewModel.onDismissConfirm()
            else -> leave()
        }
    }

    /**
     * Opens the transaction result screen for [success] (as a Core payment ends) and acknowledges
     * the outcome. That ends this flow at Home, unless [success] is another recipient's payment:
     * the result screen names whom it was to, and closing it comes back to this recipient's
     * draft. Called on the main thread with [success] the current
     * [UsernamePayAmountUIState.openSuccess]; acknowledging clears it before the next main-thread
     * event, so it is opened once.
     */
    private fun showSuccess(success: ShieldedPaymentSuccess) {
        if (!isAdded) return
        startActivity(TransactionResultActivity.createIntent(requireActivity(), success))
        viewModel.onResultAcknowledged()
    }

    private fun leave() {
        val navController = findNavController()
        // A second tap while the pop runs would pop the screen below too.
        if (navController.currentDestination?.id == R.id.usernamePayAmountFragment) navController.popBackStack()
    }

    /** Back to Home, as a completed External Send; [leave] when Home is not on the back stack. */
    private fun leaveToHome() {
        val navController = findNavController()
        if (navController.currentDestination?.id == R.id.usernamePayAmountFragment &&
            !navController.popBackStack(R.id.walletFragment, false)
        ) {
            leave()
        }
    }

    /**
     * Capture what the confirm sheet shows BEFORE authenticating, then send exactly that, as the
     * External Send does ([externalSendRequiresPin]: at or above the biometric limit only the
     * PIN). The first tap disables Confirm until the authentication ends; a failed or cancelled
     * authentication sends nothing and reserves nothing.
     */
    private fun authenticateAndSend() {
        val request = viewModel.confirmedRequest() ?: return
        val pinOnly = externalSendRequiresPin(request.amount, config.biometricLimit)
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.authorizeAndSubmit(request) {
                activity?.let { authManager.authenticate(it, pinOnly) }
            }
        }
    }
}

/** The callbacks of [UsernamePayAmountScreen], one per user action. */
class UsernamePayAmountActions(
    val onBack: () -> Unit,
    val onKeyInput: (String) -> Unit,
    val onCurrencySelected: (dashMode: Boolean) -> Unit,
    val onMaxClick: () -> Unit,
    val onShowSourceSheet: () -> Unit,
    val onDismissSourceSheet: () -> Unit,
    val onSourceSelected: (ShieldedPaySource) -> Unit,
    val onContinue: () -> Unit,
    val onDismissConfirm: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onLeave: () -> Unit = {},
    val onResultClosed: () -> Unit = {}
)

@DrawableRes
private fun iconFor(source: ShieldedPaySource): Int = when (source) {
    ShieldedPaySource.SHIELDED -> R.drawable.ic_shielded_balance
    ShieldedPaySource.IDENTITY_SHIELDED -> R.drawable.ic_shielded_balance
}

@StringRes
private fun titleFor(source: ShieldedPaySource): Int = when (source) {
    ShieldedPaySource.SHIELDED -> R.string.external_send_balance_shielded
    ShieldedPaySource.IDENTITY_SHIELDED -> R.string.username_pay_source_identity_shielded
}

/** A balance as text: the amount, or loading / unavailable (never a zero), or masked. */
@Composable
private fun balanceText(balance: SourceBalance, shown: Boolean): String = when {
    !shown -> HIDDEN_BALANCE
    balance is SourceBalance.Known -> balance.balance.toDisplayString()
    balance == SourceBalance.Loading -> stringResource(R.string.username_pay_balance_loading)
    else -> stringResource(R.string.username_pay_balance_unavailable)
}

@Composable
private fun problemText(problem: UsernamePayProblem): String = when (problem) {
    UsernamePayProblem.BalanceUnavailable -> stringResource(R.string.username_pay_problem_balance_unavailable)
    UsernamePayProblem.InsufficientFunds -> stringResource(R.string.username_pay_problem_insufficient)
    is UsernamePayProblem.NotAboveFee ->
        stringResource(R.string.username_pay_problem_not_above_fee, problem.fee.toDisplayString())
    is UsernamePayProblem.BalanceTooSmall ->
        stringResource(R.string.username_pay_problem_balance_too_small, problem.fee.toDisplayString())
    is UsernamePayProblem.TooManyNotes ->
        stringResource(R.string.username_pay_problem_too_many_notes, problem.max.toDisplayString())
    UsernamePayProblem.FeeUnavailable -> stringResource(R.string.username_pay_problem_fee_unavailable)
    UsernamePayProblem.FeeFailed -> stringResource(R.string.username_pay_problem_fee_failed)
}

/**
 * Figma 7418:54322: back and "Send", the amount (Max, DASH / fiat), the From card (the source
 * and its balance) over the To card (the recipient), the keypad and Continue; Select source as
 * the External Send's sheet, with each source's balance.
 */
@Composable
fun UsernamePayAmountScreen(uiState: UsernamePayAmountUIState, actions: UsernamePayAmountActions) {
    val colors = LocalDashColors.current
    // As the External Send: opens as the Autohide Balance setting says (masked until read); the
    // user's own show / hide then wins, kept while the screen is (re)created.
    var balanceToggled by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val balanceShown = balanceToggled ?: (uiState.autoHideBalance == false)
    val onToggleBalance = { balanceToggled = !balanceShown }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundPrimary)
    ) {
        AmountPage(uiState, actions, balanceShown, onToggleBalance)
        if (uiState.showSourceSheet) {
            SourceSheet(uiState, actions, balanceShown)
        }
        uiState.confirm?.let { UsernamePayConfirmSheet(it, actions.onDismissConfirm, actions.onConfirm) }
        when (val status = uiState.status) {
            UsernamePayStatus.Idle, UsernamePayStatus.Busy -> Unit
            is UsernamePayStatus.Sending ->
                SendingOverlay(shieldedLeg = true, onLeave = actions.onLeave, recipient = uiState.otherRecipientUsername)
            is UsernamePayStatus.Done ->
                // A confirmed Sent is shown by the transaction result screen ([ShieldedPaymentSuccess]).
                if (usernamePaySuccessOf(status) == null) {
                    ResultOverlay(
                        usernamePayResultContentOf(status.result, status.afterRestart, uiState.otherRecipientUsername),
                        onClose = actions.onResultClosed
                    )
                }
        }
    }
}

@Composable
private fun AmountPage(
    uiState: UsernamePayAmountUIState,
    actions: UsernamePayAmountActions,
    balanceShown: Boolean,
    onToggleBalance: () -> Unit
) {
    val fiatCode = uiState.fiatCode
    val codes = remember(fiatCode) { currencyCodesFor(fiatCode) }
    Column(modifier = Modifier.fillMaxSize()) {
        TopNavBase(
            leadingIcon = MyImages.MenuChevron,
            leadingContentDescription = stringResource(R.string.external_send_back),
            onLeadingClick = actions.onBack,
            trailingPart = false,
            title = stringResource(R.string.username_pay_title)
        )
        AmountEntryPage(
            amount = uiState.amountText,
            currencyCodes = codes,
            selectedCurrencyIndex = if (uiState.dashMode || fiatCode == null) 0 else 1,
            onKeyInput = actions.onKeyInput,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            secondaryAmount = uiState.secondaryAmountText,
            showPrimaryChevron = false,
            currencyPickerShowsAll = true,
            amountMinHeight = 0.dp,
            onCurrencySelected = if (uiState.currencyPickerEnabled) {
                { index -> actions.onCurrencySelected(index == 0) }
            } else {
                null
            },
            onMaxClick = if (uiState.offersMax) actions.onMaxClick else null,
            belowAmount = {
                Spacer(modifier = Modifier.height(20.dp))
                FromToCards(uiState, actions, balanceShown, onToggleBalance)
                uiState.problem?.let { ProblemText(problemText(it)) }
            },
            primaryButton = {
                AmountEntryPrimaryButton(
                    text = stringResource(R.string.button_continue),
                    enabled = uiState.canContinue,
                    onClick = actions.onContinue
                )
            }
        )
    }
}

@Composable
private fun FromToCards(
    uiState: UsernamePayAmountUIState,
    actions: UsernamePayAmountActions,
    balanceShown: Boolean,
    onToggleBalance: () -> Unit
) {
    val colors = LocalDashColors.current
    val label = uiState.recipientLabel ?: return
    FromToCardStack(
        from = {
            val balance = uiState.balance
            val changeDescription = stringResource(R.string.external_send_change_source)
            DirectionRow(
                icon = iconFor(uiState.source),
                label = stringResource(R.string.external_send_from),
                title = stringResource(titleFor(uiState.source)),
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = actions.onShowSourceSheet)
                    .semantics { contentDescription = changeDescription },
                trailing = {
                    val known = (balance as? SourceBalance.Known)?.balance
                    SourceBalanceTrailing(
                        revealed = balanceShown,
                        onToggle = onToggleBalance,
                        value = balanceText(balance, balanceShown),
                        showDashSymbol = balanceShown && known != null,
                        secondary = if (balanceShown) known?.toFiatAt(uiState.rate)?.toDisplay() else null
                    )
                }
            )
        },
        to = {
            val changeDescription = stringResource(R.string.username_pay_change_recipient)
            DirectionRow(
                icon = R.drawable.ic_shielded_balance,
                label = stringResource(R.string.external_send_to),
                title = stringResource(R.string.external_send_balance_shielded),
                // The recipient was chosen on the previous screen: going back changes it.
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = actions.onBack)
                    .semantics { contentDescription = changeDescription },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Figma 7418:54322: the username over the display name (none when absent).
                        Column(horizontalAlignment = Alignment.End, modifier = Modifier.widthIn(max = 180.dp)) {
                            Text(
                                text = label.username,
                                style = MyTheme.Typography.SubheadMedium,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.End
                            )
                            label.displayName?.let { displayName ->
                                Text(
                                    text = displayName,
                                    style = MyTheme.Typography.BodySmall,
                                    color = colors.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.End
                                )
                            }
                        }
                        Spacer(modifier = Modifier.size(10.dp))
                        RowChevron()
                    }
                }
            )
        }
    )
}

@Composable
private fun ProblemText(text: String) {
    Text(
        text = text,
        style = MyTheme.Typography.BodySmall,
        color = LocalDashColors.current.red,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 6.dp)
    )
}

/** Figma 7076:47424 "Select source", as the External Send's: each source with its balance and a radio. */
@Composable
private fun SourceSheet(uiState: UsernamePayAmountUIState, actions: UsernamePayAmountActions, balanceShown: Boolean) {
    SheetOverlay(onDismiss = actions.onDismissSourceSheet) {
        TopNavBase(
            leadingPart = false,
            trailingIcon = MyImages.NavBarClose,
            trailingContentDescription = stringResource(R.string.external_send_close),
            onTrailingClick = actions.onDismissSourceSheet,
            title = stringResource(R.string.external_send_select_source)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Menu {
            uiState.sources.forEach { source ->
                val balance = uiState.balanceOf(source)
                val text = balanceText(balance, balanceShown)
                ActionItem(
                    title = stringResource(titleFor(source)),
                    icon = iconFor(source),
                    subtitle = if (balance is SourceBalance.Known && balanceShown) {
                        stringResource(R.string.username_pay_balance_dash, text)
                    } else {
                        text
                    },
                    trailingContent = { SourceRadio(source == uiState.source) },
                    onClick = { actions.onSourceSelected(source) }
                )
            }
        }
        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Preview(showBackground = true, widthDp = 420, heightDp = 926)
@Composable
private fun UsernamePayAmountPreview() {
    DashWalletTheme {
        UsernamePayAmountScreen(
            uiState = UsernamePayAmountUIState(
                recipient = ShieldedPayRecipient("bob", "id", "Bob Lee", null),
                shieldedBalance = SourceBalance.Known(Dash(50_000_000)),
                autoHideBalance = false
            ),
            actions = UsernamePayAmountActions({}, {}, {}, {}, {}, {}, {}, {})
        )
    }
}
