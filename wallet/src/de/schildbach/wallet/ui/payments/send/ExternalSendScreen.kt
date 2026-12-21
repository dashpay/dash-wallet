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

package de.schildbach.wallet.ui.payments.send

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.IdentityResolution
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendDestination
import de.schildbach.wallet.service.platform.sdk.SendSupport
import de.schildbach.wallet.service.platform.sdk.balanceKindOf
import de.schildbach.wallet.ui.shielded.toDisplay
import de.schildbach.wallet.ui.shielded.toDisplayString
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet_test.R
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.ui.components.ActionItem
import org.dash.wallet.common.ui.components.AddressField
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.Menu
import org.dash.wallet.common.ui.components.MyImages
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.TopIntro
import org.dash.wallet.common.ui.components.TopNavBase
import org.dash.wallet.common.ui.enter_amount.AmountEntryPage
import org.dash.wallet.common.ui.enter_amount.AmountEntryPrimaryButton

/** The callbacks of [ExternalSendScreen], one per user action. */
class ExternalSendActions(
    val onBack: () -> Unit,
    val onAddressChanged: (String) -> Unit,
    val onScanClick: () -> Unit,
    val onShowClipboard: () -> Unit,
    val onClipboardEntrySelected: (String) -> Unit,
    val onAddressContinue: () -> Unit,
    val onKeyInput: (String) -> Unit,
    val onCurrencySelected: (dashMode: Boolean) -> Unit,
    val onMaxClick: () -> Unit,
    /** The quick send's "Show balance": authenticate, then show the balances. */
    val onRevealBalance: () -> Unit,
    val onShowSourceSheet: () -> Unit,
    val onDismissSourceSheet: () -> Unit,
    val onSourceSelected: (SendBalance) -> Unit,
    val onRetryIdentity: () -> Unit,
    val onRetryPayee: () -> Unit,
    val onAmountContinue: () -> Unit,
    val onDismissConfirm: () -> Unit,
    val onConfirm: () -> Unit,
    val onLeave: () -> Unit,
    val onResultClosed: (ExternalSendResult) -> Unit
)

/**
 * The external send flow (MO-1121, Figma 6860:47472): the address page (7057:48055 /
 * 7062:48931 / 7062:48871), the amount page (7058:48231), the source sheet (7076:47424) and the
 * confirm sheet (7076:47968 / 7107:48421). Progress and outcome have no frames; they follow the
 * shielded flows (a dimmed progress card) and [org.dash.wallet.common.ui.components.ModalDialog].
 */
@Composable
fun ExternalSendScreen(uiState: ExternalSendUIState, actions: ExternalSendActions) {
    val colors = LocalDashColors.current
    // The user's own show / hide of the balance (null: as the Autohide Balance setting says),
    // held here so it lasts the whole payment: the amount page is left for the address page
    // when the recipient is edited, and comes back with the balance as the user left it.
    var balanceToggled by rememberSaveable { mutableStateOf<Boolean?>(null) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundPrimary)
    ) {
        when (uiState.step) {
            // A chosen contact has no address page: it opens on the amount once resolved.
            ExternalSendStep.ADDRESS -> if (uiState.contactUserId != null) {
                ContactLookupPage(uiState, actions)
            } else {
                AddressPage(uiState, actions)
            }
            ExternalSendStep.AMOUNT -> AmountPage(uiState, actions, balanceToggled) { balanceToggled = it }
        }

        if (uiState.showSourceSheet && uiState.step == ExternalSendStep.AMOUNT) {
            SourceSheet(uiState, actions)
        }

        val confirm = uiState.confirm
        if (confirm != null && uiState.status == ExternalSendStatus.Idle) {
            ConfirmSheet(uiState, confirm, actions)
        }

        when (val status = uiState.status) {
            is ExternalSendStatus.Sending -> SendingOverlay(status.shieldedLeg, actions.onLeave)
            // A sent outcome with its txid opens the transaction result screen instead (the fragment).
            is ExternalSendStatus.Done -> if (uiState.openTransactionResult == null) {
                ResultOverlay(status.result, status.afterRestart) { actions.onResultClosed(status.result) }
            }
            ExternalSendStatus.Idle, ExternalSendStatus.Restoring -> {}
        }
    }
}

// ── Contact lookup (the profile sheet's Pay) ─────────────────────────────────

/** While a chosen contact's address is resolved: checking, a retry, or why they cannot be paid. */
@Composable
private fun ContactLookupPage(uiState: ExternalSendUIState, actions: ExternalSendActions) {
    Column(modifier = Modifier.fillMaxSize()) {
        TopNavBase(
            leadingIcon = MyImages.MenuChevron,
            leadingContentDescription = stringResource(R.string.external_send_back),
            onLeadingClick = actions.onBack,
            trailingPart = false,
            title = stringResource(R.string.external_send_address_title)
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            ContactStatus(uiState, actions.onRetryPayee)
        }
    }
}

/**
 * A chosen contact's ([ExternalSendUIState.contactUserId]) address lookup: checking, a retry
 * when it could not be read, or why they cannot be paid; nothing once resolved. Shown on the
 * lookup page, and on the amount page when a contact address turned out paid and the next one
 * is looked up there ([ExternalSendViewModel.onResultAcknowledged]).
 */
@Composable
private fun ContactStatus(uiState: ExternalSendUIState, onRetry: () -> Unit) {
    val colors = LocalDashColors.current
    when (val payee = uiState.payee) {
        null -> StatusText(stringResource(R.string.external_send_contact_resolving), colors.textSecondary)
        PayeeLookup.Unavailable -> Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            StatusText(stringResource(R.string.external_send_contact_resolve_failed), colors.red)
            DashButton(
                text = stringResource(R.string.button_retry),
                style = Style.TintedBlue,
                size = Size.Small,
                stretch = false,
                onClick = onRetry
            )
        }
        is PayeeLookup.NotContact -> StatusText(
            stringResource(
                R.string.external_send_contact_not_contact,
                payee.userData?.dashPayProfile?.username ?: stringResource(R.string.external_send_contact_this_user)
            ),
            colors.red
        )
        is PayeeLookup.Contact -> {}
    }
}

// ── Address page ────────────────────────────────────────────────────────────

@Composable
private fun AddressPage(uiState: ExternalSendUIState, actions: ExternalSendActions) {
    val colors = LocalDashColors.current
    Column(modifier = Modifier.fillMaxSize()) {
        TopNavBase(
            leadingIcon = MyImages.MenuChevron,
            leadingContentDescription = stringResource(R.string.external_send_back),
            onLeadingClick = actions.onBack,
            trailingPart = false,
            title = stringResource(R.string.external_send_address_title)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 10.dp)
        ) {
            // Figma "menu" (7057:48065): 6dp card padding + 14dp content inset.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.backgroundSecondary, RoundedCornerShape(20.dp))
                    .padding(20.dp)
            ) {
                val errorRes = addressErrorMessage(uiState)
                AddressField(
                    value = uiState.addressInput,
                    onValueChange = actions.onAddressChanged,
                    label = stringResource(R.string.external_send_address_label),
                    placeholder = stringResource(R.string.external_send_address_placeholder),
                    message = errorRes?.let { stringResource(it) },
                    isError = errorRes != null,
                    // Until the mode is read the flow takes no input (a scan result is held).
                    enabled = uiState.acceptsInput,
                    onScanClick = actions.onScanClick
                )

                if (uiState.addressInput.isEmpty() && !uiState.clipboardShown) {
                    Spacer(modifier = Modifier.height(20.dp))
                    DashButton(
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        text = stringResource(R.string.external_send_show_clipboard),
                        style = Style.TintedBlue,
                        size = Size.Medium,
                        stretch = false,
                        isEnabled = uiState.acceptsInput,
                        onClick = actions.onShowClipboard
                    )
                }

                if (uiState.clipboardShown) {
                    Spacer(modifier = Modifier.height(20.dp))
                    ClipboardEntries(
                        uiState.clipboardEntries,
                        uiState.clipboardNeedsAdvancedMode,
                        actions.onClipboardEntrySelected
                    )
                }
            }
        }
        // Figma BottomBar (7057:48221): a 300dp button, 20dp above and below.
        DashButton(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 60.dp, end = 60.dp, top = 20.dp, bottom = 20.dp),
            text = stringResource(R.string.button_continue),
            style = Style.FilledBlue,
            size = Size.Large,
            isEnabled = uiState.canContinueAddress,
            onClick = actions.onAddressContinue
        )
    }
}

/**
 * Figma 7062:48946: a hint, then each clipboard address as a tappable blue line. With none, why:
 * [needsAdvancedMode] (only Platform addresses or identities, which Basic mode does not send to)
 * says to turn Advanced mode on, as the address page does for a typed one; otherwise, empty.
 */
@Composable
private fun ClipboardEntries(entries: List<String>, needsAdvancedMode: Boolean, onSelected: (String) -> Unit) {
    val colors = LocalDashColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(
                when {
                    entries.isNotEmpty() -> R.string.external_send_clipboard_hint
                    needsAdvancedMode -> R.string.external_send_needs_advanced_mode
                    else -> R.string.external_send_clipboard_empty
                }
            ),
            style = MyTheme.Typography.BodySmall,
            color = if (entries.isEmpty() && needsAdvancedMode) colors.red else colors.textPrimary
        )
        if (entries.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
        }
        entries.forEach { entry ->
            val description = stringResource(R.string.external_send_clipboard_entry_description, entry)
            Text(
                text = entry,
                style = MyTheme.Typography.BodyMedium,
                color = colors.dashBlue,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onSelected(entry) }
                    .semantics { contentDescription = description }
            )
        }
    }
}

// ── Amount page ─────────────────────────────────────────────────────────────

@Composable
private fun AmountPage(
    uiState: ExternalSendUIState,
    actions: ExternalSendActions,
    balanceToggled: Boolean?,
    onBalanceToggled: (Boolean) -> Unit
) {
    val fiatCode = uiState.fiatCode
    val codes = remember(fiatCode) { currencyCodesFor(fiatCode) }
    Column(modifier = Modifier.fillMaxSize()) {
        TopNavBase(
            leadingIcon = MyImages.MenuChevron,
            leadingContentDescription = stringResource(R.string.external_send_back),
            onLeadingClick = actions.onBack,
            trailingPart = false,
            centralPart = false
        )
        TopIntro(heading = stringResource(R.string.external_send_title))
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
            // Figma DashPay - Android 40209:28833: both currencies listed, and the amount row hugs
            // its content (10dp under the top bar; 20dp more to the cards, below).
            currencyPickerShowsAll = true,
            amountMinHeight = 0.dp,
            keypadEnabled = uiState.formEditable,
            onCurrencySelected = if (fiatCode != null && uiState.rate != null) {
                { index -> actions.onCurrencySelected(index == 0) }
            } else {
                null
            },
            onMaxClick = if (uiState.offersMax) actions.onMaxClick else null,
            belowAmount = {
                Spacer(modifier = Modifier.height(20.dp))
                FromToCards(uiState, actions, balanceToggled, onBalanceToggled)
                AmountProblemText(uiState.shownAmountProblem)
                IdentityStatus(uiState, actions.onRetryIdentity)
                PayeeStatus(uiState, actions.onRetryPayee)
            },
            primaryButton = {
                AmountEntryPrimaryButton(
                    text = stringResource(R.string.button_continue),
                    enabled = uiState.canContinueAmount,
                    onClick = actions.onAmountContinue
                )
            }
        )
    }
}

/** What the Send screen's header shows for a masked balance (PaymentHeaderView). */
private const val HIDDEN_BALANCE = "**********"

/** The show / hide balance button, with PaymentHeaderView's icons and descriptions. */
@Composable
private fun BalanceRevealToggle(revealed: Boolean, onToggle: () -> Unit) {
    val description = stringResource(
        if (revealed) org.dash.wallet.common.R.string.hide_balance else org.dash.wallet.common.R.string.show_balance
    )
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(
                if (revealed) org.dash.wallet.common.R.drawable.ic_show else org.dash.wallet.common.R.drawable.ic_hide
            ),
            contentDescription = null,
            tint = LocalDashColors.current.textTertiary,
            modifier = Modifier.size(20.dp)
        )
    }
}

/** Figma 7059:48453: the From card over the To card, a small down-arrow badge between them. */
@Composable
private fun FromToCards(
    uiState: ExternalSendUIState,
    actions: ExternalSendActions,
    balanceToggled: Boolean?,
    onBalanceToggled: (Boolean) -> Unit
) {
    val colors = LocalDashColors.current
    val destination = uiState.destination ?: return
    // Opens as the Autohide Balance setting says (masked until it is read, and when it cannot
    // be); the user's own show / hide ([balanceToggled]) then wins for the rest of the payment.
    // The quick send shows it only after the PIN ([ExternalSendUIState.balanceHidden]).
    val balanceRevealed = balanceToggled ?: (uiState.autoHideBalance == false)
    val balanceShown = balanceRevealed && !uiState.balanceHidden
    Box(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            SendCard {
                val balance = uiState.balance
                val changeDescription = stringResource(R.string.external_send_change_source)
                DirectionRow(
                    icon = iconFor(uiState.source),
                    label = stringResource(R.string.external_send_from),
                    title = stringResource(titleFor(uiState.source)),
                    modifier = Modifier
                        .clickable(
                            enabled = !uiState.finished,
                            role = Role.Button,
                            onClick = actions.onShowSourceSheet
                        )
                        .semantics { contentDescription = changeDescription },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Masked until the user reveals it, as the Send screen's header
                            // does: a payment opened in public (a scan) does not show the
                            // balance or its fiat value to a bystander. The quick send
                            // ([ExternalSendUIState.balanceHidden]) reveals it only after the PIN.
                            BalanceRevealToggle(
                                revealed = balanceShown,
                                onToggle = {
                                    if (uiState.balanceHidden) {
                                        onBalanceToggled(true)
                                        actions.onRevealBalance()
                                    } else {
                                        onBalanceToggled(!balanceRevealed)
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.size(8.dp))
                            Column(horizontalAlignment = Alignment.End) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = when {
                                            !balanceShown -> HIDDEN_BALANCE
                                            else -> balance?.toDisplayString()
                                                ?: stringResource(R.string.external_send_value_unknown)
                                        },
                                        style = MyTheme.Typography.SubheadMedium,
                                        color = colors.textPrimary
                                    )
                                    if (balanceShown && balance != null) {
                                        Icon(
                                            painter = painterResource(org.dash.wallet.common.R.drawable.ic_dash_d_black),
                                            contentDescription = null,
                                            tint = colors.textPrimary,
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                }
                                if (balanceShown) {
                                    balance?.toFiatAt(uiState.rate)?.let { fiat ->
                                        Text(
                                            text = fiat.toDisplay(),
                                            style = MyTheme.Typography.BodySmall,
                                            color = colors.textSecondary
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.size(10.dp))
                            Icon(
                                painter = painterResource(org.dash.wallet.common.R.drawable.ic_menu_row_arrow),
                                contentDescription = null,
                                tint = colors.textTertiary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                )
            }
            SendCard {
                DirectionRow(
                    icon = iconFor(destination),
                    label = stringResource(R.string.external_send_to),
                    title = stringResource(titleFor(destination)),
                    trailing = {
                        Text(
                            // A contact is named, never shown by an address: they are paid at
                            // their contact address, not the one in the link.
                            text = uiState.payeeName ?: ExternalSendViewModel.shorten(destination.display),
                            style = MyTheme.Typography.BodyMedium,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }
        }
        // Figma btn-s (7059:48473): 30dp, centred on the 5dp gap between the cards.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 58.dp)
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.backgroundSecondary)
                .border(2.dp, colors.backgroundPrimary, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(org.dash.wallet.common.R.drawable.ic_arrow_downward_blue_24dp),
                contentDescription = null,
                tint = colors.dashBlue,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

/** A Figma "menu" card: secondary background, 20dp corners, 6dp padding. */
@Composable
private fun SendCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LocalDashColors.current.backgroundSecondary, RoundedCornerShape(20.dp))
            .padding(6.dp),
        content = content
    )
}

/** Figma "Action item / Var 6" and "list-direction": icon, label over title, trailing content. */
@Composable
private fun DirectionRow(
    @DrawableRes icon: Int,
    label: String,
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit
) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .then(modifier)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(30.dp)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(text = label, style = MyTheme.Typography.Footnote, color = colors.textSecondary)
            Text(text = title, style = MyTheme.Typography.SubheadMedium, color = colors.textPrimary)
        }
        trailing()
    }
}

/**
 * The payee lookup under the cards: a chosen contact's ([ContactStatus]), or a link's DashPay
 * user: checking, or a retry when it could not be read.
 */
@Composable
private fun PayeeStatus(uiState: ExternalSendUIState, onRetry: () -> Unit) {
    if (uiState.contactUserId != null) {
        ContactStatus(uiState, onRetry)
        return
    }
    val username = uiState.payeeUsername ?: return
    val colors = LocalDashColors.current
    when (uiState.payee) {
        null -> StatusText(stringResource(R.string.external_send_contact_checking, username), colors.textSecondary)
        PayeeLookup.Unavailable -> Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            StatusText(stringResource(R.string.external_send_contact_unavailable, username), colors.red)
            DashButton(
                text = stringResource(R.string.button_retry),
                style = Style.TintedBlue,
                size = Size.Small,
                stretch = false,
                onClick = onRetry
            )
        }
        else -> {}
    }
}

/** The identity check (AC8) under the cards: checking, not found, or a retry. */
@Composable
private fun IdentityStatus(uiState: ExternalSendUIState, onRetry: () -> Unit) {
    if (uiState.destination !is SendDestination.Identity) return
    val colors = LocalDashColors.current
    when (uiState.identityResolution) {
        null -> StatusText(stringResource(R.string.external_send_identity_checking), colors.textSecondary)
        IdentityResolution.NotFound -> StatusText(stringResource(R.string.external_send_identity_not_found), colors.red)
        IdentityResolution.Unknown -> Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            StatusText(stringResource(R.string.external_send_identity_unknown), colors.red)
            DashButton(
                text = stringResource(R.string.button_retry),
                style = Style.TintedBlue,
                size = Size.Small,
                stretch = false,
                onClick = onRetry
            )
        }
        is IdentityResolution.Found -> {}
    }
}

@Composable
private fun StatusText(text: String, color: Color) {
    Text(
        text = text,
        style = MyTheme.Typography.BodySmall,
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 6.dp)
    )
}

// ── Sheets ──────────────────────────────────────────────────────────────────

/** Figma 7076:47424 "Select source": the four balances with a radio; unsupported rows disabled. */
@Composable
private fun SourceSheet(uiState: ExternalSendUIState, actions: ExternalSendActions) {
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
                val supported = uiState.supportOf(source) == SendSupport.SUPPORTED
                val selected = source == uiState.source
                ActionItem(
                    title = stringResource(titleFor(source)),
                    icon = iconFor(source),
                    enabled = supported,
                    subtitle = if (supported) null else stringResource(R.string.external_send_source_unavailable),
                    trailingContent = { Radio(selected) },
                    onClick = { actions.onSourceSelected(source) }
                )
            }
        }
        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Composable
private fun Radio(selected: Boolean) {
    val colors = LocalDashColors.current
    Box(
        modifier = Modifier
            .size(22.dp)
            .border(
                width = if (selected) 6.dp else 1.5.dp,
                color = if (selected) colors.dashBlue else colors.lightGray,
                shape = CircleShape
            )
    )
}

/** Figma 7076:47968 / 7107:48421, through the shared [SendConfirmSheet]. */
@Composable
private fun ConfirmSheet(uiState: ExternalSendUIState, confirm: ExternalSendConfirm, actions: ExternalSendActions) {
    val request = confirm.request
    val destination = request.destination
    val toValue = when (destination) {
        // A contact payment's destination is their contact address: the contact is named instead.
        is SendDestination.Core -> request.contactPayment?.let { uiState.payeeName }
            ?: ExternalSendViewModel.shorten(destination.display)
        is SendDestination.Identity ->
            (uiState.identityResolution as? IdentityResolution.Found)?.username
                ?: ExternalSendViewModel.shorten(destination.display)
        else -> ExternalSendViewModel.shorten(destination.display)
    }
    SendConfirmSheet(
        // What the recipient receives (a Core → Core Max: the amount minus the fee, unknown
        // while the fee is; a withdrawal to Core pays its Core fee on top of the amount).
        amount = confirm.recipientAmount?.takeIf { !confirm.feeIncluded || !confirm.feeLoading },
        rate = uiState.rate,
        fiatCode = uiState.fiatCode,
        fromValue = stringResource(balanceNameFor(request.source)),
        toValue = toValue,
        fee = confirm.fee,
        feeLoading = confirm.feeLoading,
        total = confirm.total,
        feeIncluded = confirm.feeIncluded,
        notes = externalConfirmNotes(request.source, destination),
        onDismiss = actions.onDismissConfirm,
        onConfirm = actions.onConfirm,
        confirmEnabled = confirm.canConfirm
    )
}

/**
 * Figma 7107:48594 (in 7107:48421): from the Shielded balance to anywhere but Shielded, two
 * System messages: the send is not instant (icon `info-rect-small`), and the amount and
 * destination become public (icon `system_message-public`). No other route shows a note.
 */
internal fun externalConfirmNotes(source: SendBalance, destination: SendDestination): List<ConfirmNote> {
    if (source != SendBalance.SHIELDED || destination is SendDestination.Shielded) return emptyList()
    val publicNote = when (destination) {
        is SendDestination.Core -> R.string.external_send_shielded_public_to_core
        is SendDestination.Platform -> R.string.external_send_shielded_public_to_platform
        else -> R.string.external_send_shielded_public_to_identity
    }
    return listOf(
        ConfirmNote.notInstant(R.string.external_send_shielded_not_instant),
        ConfirmNote.becomesPublic(publicNote)
    )
}

// ── Icons and names ─────────────────────────────────────────────────────────

@DrawableRes
internal fun iconFor(source: SendBalance): Int = when (source) {
    SendBalance.CORE -> org.dash.wallet.common.R.drawable.ic_dash_blue_filled
    SendBalance.SHIELDED -> R.drawable.ic_shielded_balance
    SendBalance.PLATFORM -> R.drawable.ic_menu_credits
    SendBalance.IDENTITY -> R.drawable.ic_contact
}

@DrawableRes
internal fun iconFor(destination: SendDestination): Int = iconFor(balanceKindOf(destination))

@StringRes
internal fun titleFor(source: SendBalance): Int = when (source) {
    SendBalance.CORE -> R.string.external_send_balance_core
    SendBalance.SHIELDED -> R.string.external_send_balance_shielded
    SendBalance.PLATFORM -> R.string.external_send_balance_platform
    SendBalance.IDENTITY -> R.string.external_send_balance_identity
}

@StringRes
internal fun titleFor(destination: SendDestination): Int = titleFor(balanceKindOf(destination))

@StringRes
internal fun balanceNameFor(source: SendBalance): Int = when (source) {
    SendBalance.CORE -> R.string.external_send_balance_name_core
    SendBalance.SHIELDED -> R.string.external_send_balance_name_shielded
    SendBalance.PLATFORM -> R.string.external_send_balance_name_platform
    SendBalance.IDENTITY -> R.string.external_send_balance_name_identity
}

@Preview(showBackground = true, widthDp = 420, heightDp = 926)
@Composable
private fun ExternalSendAmountPreview() {
    DashWalletTheme {
        ExternalSendScreen(
            uiState = ExternalSendUIState(
                step = ExternalSendStep.AMOUNT,
                destination = SendDestination.Shielded(
                    "tdash1zqumn3c48sdenak7qr0f8jp3z2d8vg5kafv5snc73tjadg27ajyr7sflp726gtts4u2elrs27eg4a"
                ),
                amountText = "1",
                balance = Dash.COIN * 2L,
                maxSendable = Dash.COIN * 2L
            ),
            actions = previewActions()
        )
    }
}

/** QA's case (MO-1121): a small phone; Cancel/Confirm must stay on screen, the details scroll. */
@Preview(showBackground = true, widthDp = 320, heightDp = 640)
@Composable
private fun ExternalSendConfirmShieldedToIdentitySmallPreview() {
    ConfirmPreview(SendDestination.Identity("3rTvtFT7juaJkxdY3Fh6oQBbeBeXsp9gY8HgKLUPowM5"))
}

/** Figma 7107:48421 (Shielded → Core) on a small phone. */
@Preview(showBackground = true, widthDp = 320, heightDp = 640)
@Composable
private fun ExternalSendConfirmShieldedToCoreSmallPreview() {
    ConfirmPreview(SendDestination.Core("yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"))
}

/** Figma 7107:48421 at its own size (420 x 840). */
@Preview(showBackground = true, widthDp = 420, heightDp = 840)
@Composable
private fun ExternalSendConfirmShieldedToCorePreview() {
    ConfirmPreview(SendDestination.Core("yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"))
}

@Composable
private fun ConfirmPreview(destination: SendDestination) {
    val amount = Dash(50_000_000L)
    DashWalletTheme {
        ExternalSendScreen(
            uiState = ExternalSendUIState(
                step = ExternalSendStep.AMOUNT,
                destination = destination,
                source = SendBalance.SHIELDED,
                amountText = "0.5",
                balance = Dash.COIN * 2L,
                confirm = ExternalSendConfirm(
                    request = ExternalSendRequest(
                        source = SendBalance.SHIELDED,
                        destination = destination,
                        amount = amount,
                        isMax = false,
                        expectedWalletIdHex = null
                    ),
                    fee = FeeEstimate(Dash(10_000L), exact = false),
                    feeLoading = false
                )
            ),
            actions = previewActions()
        )
    }
}

private fun previewActions() = ExternalSendActions(
    onBack = {}, onAddressChanged = {}, onScanClick = {}, onShowClipboard = {}, onClipboardEntrySelected = {},
    onAddressContinue = {}, onKeyInput = {}, onCurrencySelected = {}, onMaxClick = {}, onRevealBalance = {},
    onShowSourceSheet = {}, onDismissSourceSheet = {}, onSourceSelected = {}, onRetryIdentity = {}, onRetryPayee = {},
    onAmountContinue = {},
    onDismissConfirm = {}, onConfirm = {}, onLeave = {}, onResultClosed = {}
)

/**
 * The message under the address field, or null: the wrong network, an input that is no
 * destination, or a destination only Advanced mode sends to. A payment request the older Send
 * screen owns ([ExternalSendUIState.addressIsPaymentRequest]: an invoice, a Bluetooth link) or a
 * DashConnect link ([ExternalSendUIState.addressIsConnectLink]) is no error: Continue opens it. Basic mode does not send to identities, so its invalid
 * message names addresses only.
 */
internal fun addressErrorMessage(uiState: ExternalSendUIState): Int? = when {
    uiState.addressParse == de.schildbach.wallet.service.platform.sdk.DestinationParse.WrongNetwork ->
        R.string.external_send_wrong_network
    uiState.addressParse == de.schildbach.wallet.service.platform.sdk.DestinationParse.Invalid &&
        !uiState.addressIsPaymentRequest && !uiState.addressIsConnectLink ->
        if (uiState.advancedMode == true) {
            R.string.external_send_invalid_address
        } else {
            R.string.external_send_invalid_address_basic
        }
    uiState.destinationNeedsAdvancedMode -> R.string.external_send_needs_advanced_mode
    else -> null
}
