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

package de.schildbach.wallet.ui.more.connections.sign

import android.content.res.Configuration
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.schildbach.wallet.ui.compose_views.ConnectCard
import de.schildbach.wallet.ui.compose_views.DetailRow
import de.schildbach.wallet.ui.compose_views.formatDate
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.first
import org.dash.wallet.common.ui.components.DashButton
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.SheetButton
import org.dash.wallet.common.ui.components.SheetButtonGroup
import org.dash.wallet.common.ui.components.Size
import org.dash.wallet.common.ui.components.Style
import org.dash.wallet.common.ui.components.SystemMessage
import org.dash.wallet.common.ui.components.SystemMessageStyle
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel

private const val SIGNER_KEY = "signer"

/**
 * Whether the whole request has been on the screen: the signer card is its last part, so the end of
 * that card has to have come into view. [signerEnd] is null while the card is not laid out.
 */
internal fun isRequestSeen(signerEnd: Int?, viewportEnd: Int): Boolean = signerEnd != null && signerEnd <= viewportEnd

/** What the sheet's buttons do. */
class SignSheetActions(
    val onSeen: () -> Unit = {},
    val onApprove: () -> Unit = {},
    val onDeny: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onReturn: () -> Unit = {},
    val onBuyCredits: () -> Unit = {},
    val onClose: () -> Unit = {}
)

/** The approval sheet of a `dashpay://sign` request, with the look of the App Connect one. */
@Composable
internal fun SignRequestSheet(state: SignRequestUIState, actions: SignSheetActions, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(top = 30.dp)) {
        when {
            state.end != null -> EndContent(state.end, state.returnHost, state.isResuming, actions)
            state.review != null -> ReviewContent(state.review, state.step, state.returnHost, actions)
            else -> CheckingContent(state.isResuming)
        }
    }
}

@Composable
private fun CheckingContent(isResuming: Boolean) {
    val colors = LocalDashColors.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 80.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        CircularProgressIndicator(color = colors.dashBlue, modifier = Modifier.size(36.dp))
        Text(
            stringResource(if (isResuming) R.string.dashpay_sign_resuming else R.string.dashpay_sign_checking),
            style = MyTheme.Typography.BodyMedium,
            color = colors.textSecondary,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ColumnScope.ReviewContent(
    review: SignReviewState,
    step: SignStep,
    returnHost: String?,
    actions: SignSheetActions
) {
    val colors = LocalDashColors.current
    val summary = review.summary
    // Not saved: after the process ended the request is checked anew and has to be read from the top.
    val list = remember { LazyListState() }
    if (!review.isSeen) {
        LaunchedEffect(summary) {
            snapshotFlow { list.layoutInfo }.first { layout ->
                val signer = layout.visibleItemsInfo.firstOrNull { it.key == SIGNER_KEY }
                isRequestSeen(signer?.let { it.offset + it.size }, layout.viewportEndOffset)
            }
            actions.onSeen()
        }
    }

    LazyColumn(
        state = list,
        modifier = Modifier
            .weight(1f, fill = false)
            // Lets the View-based bottom sheet see this scroll, so dragging down scrolls back up
            // instead of dismissing the sheet, which declines the request.
            .nestedScroll(rememberNestedScrollInteropConnection()),
        contentPadding = PaddingValues(horizontal = 40.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item {
            Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title(summary),
                    style = MyTheme.Typography.HeadlineMediumBold,
                    color = colors.textPrimary,
                    modifier = Modifier.fillMaxWidth().semantics { heading() }
                )
                Text(
                    stringResource(R.string.dashpay_sign_subtitle),
                    style = MyTheme.Typography.BodyMedium,
                    color = colors.textSecondary
                )
            }
        }
        if (review.keyChanged) item { Warning(stringResource(R.string.dashpay_sign_key_changed)) }
        if (review.key.securityLevel == SecurityLevel.MASTER) {
            item {
                Warning(
                    stringResource(R.string.dashpay_sign_master_title),
                    stringResource(R.string.dashpay_sign_master_message)
                )
            }
        }
        if (summary.addsMasterKey) {
            item {
                Warning(
                    stringResource(R.string.dashpay_sign_adds_master_title),
                    stringResource(R.string.dashpay_sign_adds_master_message)
                )
            }
        }
        if (summary.disablesMasterKey) {
            item {
                Warning(
                    stringResource(R.string.dashpay_sign_disables_master_title),
                    stringResource(R.string.dashpay_sign_disables_master_message)
                )
            }
        }
        if (summary.feeIncreasePercent > 0) {
            item {
                Warning(
                    stringResource(R.string.dashpay_sign_fee_title, summary.feeIncreasePercent),
                    stringResource(R.string.dashpay_sign_fee_message)
                )
            }
        }
        items(summary.effects) { EffectCard(it) }
        if (summary.decodedFields.isNotEmpty()) {
            item { DecodedFieldsHeader() }
            items(summary.decodedFields) { DecodedField(it) }
        }
        item(key = SIGNER_KEY) { SignerCard(review, returnHost) }
    }

    // One line that is always there, so nothing moves when what it says changes.
    Text(
        when {
            step == SignStep.SIGNING -> stringResource(R.string.dashpay_sign_signing)
            step == SignStep.SENDING -> stringResource(R.string.dashpay_sign_sending)
            !review.isSeen -> stringResource(R.string.dashpay_sign_read_request)
            else -> pluralStringResource(R.plurals.dashpay_sign_valid_for, review.minutesLeft, review.minutesLeft)
        },
        style = MyTheme.Typography.Footnote,
        color = colors.textSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp).padding(top = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    )
    val working = step != SignStep.REVIEW
    SheetButtonGroup(
        primaryButton = SheetButton(
            text = stringResource(R.string.dash_connect_approve),
            style = Style.FilledBlue,
            isEnabled = !working && review.isSeen,
            isLoading = working,
            onClick = actions.onApprove
        ),
        secondaryButton = SheetButton(
            text = stringResource(if (step == SignStep.SENDING) R.string.button_close else R.string.dash_connect_deny),
            style = Style.TintedGray,
            isEnabled = step != SignStep.SIGNING,
            onClick = actions.onDeny
        ),
        verticalPadding = 12.dp,
        growsWithText = true
    )
}

@Composable
private fun Warning(title: String, message: String? = null) = SystemMessage(
    title = title,
    description = message,
    style = SystemMessageStyle.Yellow,
    icon = { Image(painterResource(R.drawable.ic_connect_warning), contentDescription = null) }
)

@Composable
private fun DecodedFieldsHeader() {
    val colors = LocalDashColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.dashpay_sign_fields_title),
            style = MyTheme.Typography.Subhead,
            color = colors.textPrimary
        )
        Text(
            stringResource(R.string.dashpay_sign_fields_message),
            style = MyTheme.Typography.Footnote,
            color = colors.textSecondary
        )
    }
}

@Composable
private fun DecodedField(text: String) = ConnectCard(filled = true) {
    Text(
        text,
        style = MyTheme.Typography.Footnote.copy(fontFamily = FontFamily.Monospace),
        color = LocalDashColors.current.textPrimary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)
    )
}

@Composable
private fun SignerCard(review: SignReviewState, returnHost: String?) = ConnectCard(filled = true) {
    DetailRow(
        stringResource(R.string.dashpay_sign_signed_by),
        review.username?.let { "$it\n${review.identityId}" } ?: review.identityId
    )
    DetailRow(
        stringResource(R.string.dashpay_sign_key),
        stringResource(
            R.string.dashpay_sign_key_value,
            shownKeyId(review.key.id),
            stringResource(purposeName(review.key.purpose)),
            stringResource(levelName(review.key.securityLevel))
        )
    )
    review.claimedAppId?.let { DetailRow(stringResource(R.string.dashpay_sign_claimed_app), it) }
    returnHost?.let { DetailRow(stringResource(R.string.dashpay_sign_returns_to), it) }
    DetailRow(
        stringResource(R.string.dashpay_sign_valid_until),
        DateUtils.formatDateTime(
            LocalContext.current,
            review.expiresAt * 1000,
            DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL
        )
    )
}

@Composable
private fun PriceRow(dash: String) = DetailRow(
    stringResource(R.string.dashpay_sign_price),
    stringResource(R.string.dashpay_sign_dash, dash)
)

@Composable
private fun title(summary: SignSummary): String {
    val effect = summary.effects.singleOrNull()
    return when {
        effect is SignEffect.CreditTransfer -> stringResource(R.string.dashpay_sign_title_transfer, effect.dash)
        summary.effects.all { it is SignEffect.KeyAdded || it is SignEffect.KeyDisabled } ->
            pluralStringResource(R.plurals.dashpay_sign_title_keys, summary.effects.size, summary.effects.size)
        effect is SignEffect.Document && effect.dash != null && effect.action == "Purchase" ->
            stringResource(R.string.dashpay_sign_title_purchase, effect.documentType, effect.dash)
        effect is SignEffect.Document -> stringResource(R.string.dashpay_sign_title_document, effect.documentType)
        effect is SignEffect.Token && effect.dash != null ->
            stringResource(R.string.dashpay_sign_title_buy_tokens, effect.dash)
        effect is SignEffect.Token -> stringResource(R.string.dashpay_sign_title_tokens)
        effect is SignEffect.Contract -> stringResource(
            if (effect.isNew) R.string.dashpay_sign_title_new_contract else R.string.dashpay_sign_title_update_contract
        )
        effect is SignEffect.Other -> stringResource(otherTitle(effect.kindName))
        else -> pluralStringResource(
            R.plurals.dashpay_sign_title_batch,
            summary.effects.size,
            summary.effects.size
        )
    }
}

@Composable
private fun EffectCard(effect: SignEffect) = ConnectCard(filled = true) {
    when (effect) {
        is SignEffect.CreditTransfer -> {
            DetailRow(
                stringResource(R.string.dashpay_sign_amount),
                stringResource(R.string.dashpay_sign_dash, effect.dash)
            )
            DetailRow(stringResource(R.string.dashpay_sign_to_identity), effect.recipientId)
        }
        is SignEffect.KeyAdded -> KeyRows(R.string.dashpay_sign_key_added, effect.key)
        is SignEffect.KeyDisabled -> KeyRows(R.string.dashpay_sign_key_disabled, effect.key)
        is SignEffect.Document -> {
            DetailRow(stringResource(R.string.dashpay_sign_action), documentAction(effect))
            effect.dash?.let { PriceRow(it) }
            effect.recipientId?.let { DetailRow(stringResource(R.string.dashpay_sign_to_identity), it) }
            DetailRow(stringResource(R.string.dashpay_sign_document), effect.documentId)
            DetailRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
        }
        is SignEffect.Token -> {
            DetailRow(stringResource(R.string.dashpay_sign_action), tokenAction(effect.action))
            effect.units?.let { DetailRow(stringResource(R.string.dashpay_sign_token_units), it) }
            effect.dash?.let { PriceRow(it) }
            effect.recipientId?.let { DetailRow(stringResource(R.string.dashpay_sign_token_identity), it) }
            DetailRow(stringResource(R.string.dashpay_sign_token), effect.tokenId)
            DetailRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
        }
        is SignEffect.Contract -> {
            DetailRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
            if (effect.documentTypes.isNotEmpty()) {
                DetailRow(stringResource(R.string.dashpay_sign_document_types), effect.documentTypes.joinToString(", "))
            }
        }
        is SignEffect.Other -> DetailRow(stringResource(R.string.dashpay_sign_action), otherAction(effect.kindName))
    }
}

@Composable
private fun KeyRows(@StringRes action: Int, key: KeyDetails) {
    DetailRow(
        stringResource(action),
        stringResource(
            R.string.dashpay_sign_key_value,
            shownKeyId(key.id),
            stringResource(purposeName(key.purpose)),
            stringResource(levelName(key.securityLevel))
        )
    )
    DetailRow(stringResource(R.string.dashpay_sign_key_type), typeName(key.type))
    DetailRow(stringResource(R.string.dashpay_sign_key_data), key.data)
    DetailRow(stringResource(R.string.dashpay_sign_key_bounds), boundsText(key.bounds))
    DetailRow(
        stringResource(R.string.dashpay_sign_key_budget),
        key.budgetDash?.let { stringResource(R.string.dash_connect_funding_limit_value, it) }
            ?: stringResource(R.string.dash_connect_funding_limit_unlimited)
    )
    DetailRow(
        stringResource(R.string.dashpay_sign_key_expires),
        key.expiresAt?.let { formatDate(it) } ?: stringResource(R.string.dashpay_sign_never)
    )
    if (key.readOnly) {
        DetailRow(
            stringResource(R.string.dashpay_sign_key_read_only),
            stringResource(R.string.dashpay_sign_key_read_only_value)
        )
    }
}

@Composable
private fun boundsText(bounds: KeyBounds?): String = when (bounds) {
    null -> stringResource(R.string.dashpay_sign_bounds_none)
    is KeyBounds.Contract -> stringResource(R.string.dashpay_sign_bounds_contract, bounds.contractId)
    is KeyBounds.DocumentType ->
        stringResource(R.string.dashpay_sign_bounds_document, bounds.documentType, bounds.contractId)
    is KeyBounds.Group -> stringResource(R.string.dashpay_sign_bounds_group, bounds.groupId)
}

/** The rs-dpp action names the SDK reports. An unknown one is shown as it is. */
@Composable
private fun documentAction(effect: SignEffect.Document): String {
    val known = when (effect.action) {
        "Create" -> R.string.dashpay_sign_document_create
        "Replace" -> R.string.dashpay_sign_document_replace
        "Delete", "IndexOnlyDelete", "Erase" -> R.string.dashpay_sign_document_delete
        "Transfer" -> R.string.dashpay_sign_document_transfer
        "Purchase" -> R.string.dashpay_sign_document_purchase
        "UpdatePrice" -> R.string.dashpay_sign_document_price
        else -> R.string.dashpay_sign_document_other
    }
    return if (known == R.string.dashpay_sign_document_other) {
        stringResource(known, effect.action, effect.documentType)
    } else {
        stringResource(known, effect.documentType)
    }
}

@Composable
private fun tokenAction(action: String): String = when (action) {
    "Transfer" -> R.string.dashpay_sign_token_transfer
    "Mint" -> R.string.dashpay_sign_token_mint
    "Burn" -> R.string.dashpay_sign_token_burn
    "Freeze" -> R.string.dashpay_sign_token_freeze
    "Unfreeze" -> R.string.dashpay_sign_token_unfreeze
    "DestroyFrozenFunds" -> R.string.dashpay_sign_token_destroy
    "Claim" -> R.string.dashpay_sign_token_claim
    "EmergencyAction" -> R.string.dashpay_sign_token_emergency
    "ConfigUpdate" -> R.string.dashpay_sign_token_config
    "DirectPurchase" -> R.string.dashpay_sign_token_purchase
    "SetPriceForDirectPurchase" -> R.string.dashpay_sign_token_set_price
    else -> null
}?.let { stringResource(it) } ?: action

@StringRes
private fun otherTitle(kindName: String): Int = when (kindName) {
    "IdentityCreditWithdrawal" -> R.string.dashpay_sign_title_withdrawal
    "MasternodeVote" -> R.string.dashpay_sign_title_vote
    "IdentityCreditTransferToAddresses" -> R.string.dashpay_sign_title_to_addresses
    "ShieldFromIdentity" -> R.string.dashpay_sign_title_shield
    "IdentityKeyLimitsUpdate" -> R.string.dashpay_sign_title_key_limits
    else -> R.string.dashpay_sign_title_other
}

/** The rs-dpp kind names the SDK reports. An unknown one is shown as it is. */
@Composable
private fun otherAction(kindName: String): String = when (kindName) {
    "IdentityCreditWithdrawal" -> R.string.dashpay_sign_action_withdrawal
    "MasternodeVote" -> R.string.dashpay_sign_action_vote
    "IdentityCreditTransferToAddresses" -> R.string.dashpay_sign_action_to_addresses
    "ShieldFromIdentity" -> R.string.dashpay_sign_action_shield
    "IdentityKeyLimitsUpdate" -> R.string.dashpay_sign_action_key_limits
    else -> null
}?.let { stringResource(it) } ?: kindName

/** Key ids are unsigned 32-bit numbers, which the SDK hands over as an [Int]. */
private fun shownKeyId(id: Int): Long = id.toUInt().toLong()

@StringRes
private fun purposeName(purpose: KeyPurpose): Int = when (purpose) {
    KeyPurpose.AUTHENTICATION -> R.string.dashpay_sign_purpose_authentication
    KeyPurpose.ENCRYPTION -> R.string.dashpay_sign_purpose_encryption
    KeyPurpose.DECRYPTION -> R.string.dashpay_sign_purpose_decryption
    KeyPurpose.TRANSFER -> R.string.dashpay_sign_purpose_transfer
    KeyPurpose.SYSTEM -> R.string.dashpay_sign_purpose_system
    KeyPurpose.VOTING -> R.string.dashpay_sign_purpose_voting
    KeyPurpose.OWNER -> R.string.dashpay_sign_purpose_owner
}

@StringRes
private fun levelName(level: SecurityLevel): Int = when (level) {
    SecurityLevel.MASTER -> R.string.dashpay_sign_level_master
    SecurityLevel.CRITICAL -> R.string.dashpay_sign_level_critical
    SecurityLevel.HIGH -> R.string.dashpay_sign_level_high
    SecurityLevel.MEDIUM -> R.string.dashpay_sign_level_medium
}

private fun typeName(type: KeyType): String = when (type) {
    KeyType.ECDSA_SECP256K1 -> "ECDSA secp256k1"
    KeyType.BLS12_381 -> "BLS12-381"
    KeyType.ECDSA_HASH160 -> "ECDSA HASH160"
    KeyType.BIP13_SCRIPT_HASH -> "BIP 13 script hash"
    KeyType.EDDSA_25519_HASH160 -> "EdDSA 25519 HASH160"
    else -> type.name
}

/** What an ended request says, and which buttons it needs besides returning and closing. */
private class EndText(
    @DrawableRes val icon: Int,
    val title: String,
    val message: String,
    val canRetry: Boolean = false,
    @StringRes val retryText: Int = R.string.dashpay_sign_try_again,
    val canBuyCredits: Boolean = false
)

@Composable
private fun endText(end: SignEnd): EndText? = when (end) {
    // Has a layout of its own.
    is SignEnd.WrongIdentity -> null
    SignEnd.Confirmed -> EndText(
        R.drawable.ic_success_green,
        stringResource(R.string.dashpay_sign_confirmed_title),
        stringResource(R.string.dashpay_sign_confirmed_message)
    )
    SignEnd.AlreadyDone -> EndText(
        R.drawable.ic_success_green,
        stringResource(R.string.dashpay_sign_already_done_title),
        stringResource(R.string.dashpay_sign_already_done_message)
    )
    SignEnd.Pending -> EndText(
        R.drawable.ic_hourglass_frame_1,
        stringResource(R.string.dashpay_sign_pending_title),
        stringResource(R.string.dashpay_sign_pending_message),
        canRetry = true,
        retryText = R.string.dashpay_sign_check_again
    )
    SignEnd.NotSent -> warning(
        R.string.dashpay_sign_not_sent_title,
        R.string.dashpay_sign_not_sent_message,
        canRetry = true
    )
    SignEnd.Stale -> warning(R.string.dashpay_sign_stale_title, R.string.dashpay_sign_stale_message)
    SignEnd.NotEnoughCredits -> EndText(
        R.drawable.ic_warning_yellow_circle,
        stringResource(R.string.dash_connect_insufficient_credits_title),
        stringResource(R.string.dashpay_sign_credits_message),
        canRetry = true,
        canBuyCredits = true
    )
    is SignEnd.Rejected -> EndText(
        R.drawable.ic_error,
        stringResource(R.string.dashpay_sign_rejected_title),
        stringResource(R.string.dashpay_sign_rejected_message, end.reason)
    )
    SignEnd.Expired -> warning(R.string.dashpay_sign_expired_title, R.string.dashpay_sign_expired_message)
    SignEnd.TooFarAhead -> warning(R.string.dashpay_sign_clock_title, R.string.dashpay_sign_clock_message)
    is SignEnd.WrongNetwork -> EndText(
        R.drawable.ic_warning_yellow_circle,
        stringResource(R.string.dashpay_sign_network_title),
        stringResource(
            R.string.dashpay_sign_network_message,
            stringResource(networkName(end.requested)),
            stringResource(networkName(end.wallet))
        )
    )
    SignEnd.Invalid -> EndText(
        R.drawable.ic_error,
        stringResource(R.string.dashpay_sign_invalid_title),
        stringResource(R.string.dashpay_sign_invalid_message)
    )
    SignEnd.Unsupported -> warning(R.string.dashpay_sign_unsupported_title, R.string.dashpay_sign_unsupported_message)
    is SignEnd.NotHeld -> EndText(
        R.drawable.ic_warning_yellow_circle,
        stringResource(R.string.dashpay_sign_not_held_title),
        stringResource(R.string.dashpay_sign_not_held_message, end.requestedId)
    )
    SignEnd.NoEligibleKey -> warning(R.string.dashpay_sign_no_key_title, R.string.dashpay_sign_no_key_message)
    SignEnd.SigningFailed -> warning(
        R.string.dashpay_sign_signing_failed_title,
        R.string.dashpay_sign_signing_failed_message,
        canRetry = true
    )
    SignEnd.Unavailable -> warning(
        R.string.dashpay_sign_unavailable_title,
        R.string.dashpay_sign_unavailable_message,
        canRetry = true
    )
    SignEnd.RecordsUnavailable -> warning(
        R.string.dashpay_sign_unavailable_title,
        R.string.dashpay_sign_records_message,
        canRetry = true
    )
}

@Composable
private fun warning(@StringRes title: Int, @StringRes message: Int, canRetry: Boolean = false) =
    EndText(R.drawable.ic_warning_yellow_circle, stringResource(title), stringResource(message), canRetry)

@StringRes
private fun networkName(network: DashConnectNetwork): Int = when (network) {
    DashConnectNetwork.MAINNET -> R.string.dashpay_sign_mainnet
    DashConnectNetwork.TESTNET -> R.string.dashpay_sign_testnet
    DashConnectNetwork.DEVNET -> R.string.dashpay_sign_devnet
}

private class EndButton(
    val text: String,
    val onClick: () -> Unit,
    val isEnabled: Boolean = true,
    val isLoading: Boolean = false
)

@Composable
private fun EndContent(
    end: SignEnd,
    returnHost: String?,
    isResuming: Boolean,
    actions: SignSheetActions
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    // A long website name in large text must not push the buttons off the screen or hide the message.
    val maxButtonsHeight = maxHeight * MAX_BUTTONS_SHARE
    val text = endText(end)
    Column {
        Column(
            Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 40.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        ) {
            when {
                end is SignEnd.WrongIdentity -> WrongIdentityText(end, returnHost)
                text != null -> CenteredText(text, warnsOfReturn = returnHost != null)
            }
        }
        // While a stored request is checked again there is no answer to act on or to report yet.
        val buttons = buildList {
            if (text?.canBuyCredits == true) {
                add(EndButton(stringResource(R.string.credit_balance_button_buy), actions.onBuyCredits, !isResuming))
            }
            if (text?.canRetry == true) {
                add(EndButton(stringResource(text.retryText), actions.onRetry, !isResuming, isLoading = isResuming))
            }
            if (returnHost != null) {
                val label = stringResource(R.string.dashpay_sign_return_to, returnHost)
                add(EndButton(label, actions.onReturn, !isResuming))
            }
            val staysInWallet = end is SignEnd.WrongIdentity && returnHost != null
            val closeText = if (staysInWallet) R.string.dashpay_sign_stay_in_wallet else R.string.button_close
            if (size < MAX_END_BUTTONS) add(EndButton(stringResource(closeText), actions.onClose))
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxButtonsHeight)
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 40.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            buttons.forEachIndexed { index, button ->
                DashButton(
                    text = button.text,
                    style = if (index == 0) Style.FilledBlue else Style.TintedGray,
                    size = Size.Large,
                    isEnabled = button.isEnabled,
                    isLoading = button.isLoading,
                    growsWithText = true,
                    onClick = button.onClick
                )
            }
        }
    }
}

@Composable
private fun CenteredText(text: EndText, warnsOfReturn: Boolean) = Column(
    Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 20.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp)
) {
    val colors = LocalDashColors.current
    Box(Modifier.padding(bottom = 8.dp).size(48.dp), contentAlignment = Alignment.Center) {
        Image(painterResource(text.icon), contentDescription = null, modifier = Modifier.size(48.dp))
    }
    Text(
        text.title,
        style = MyTheme.Typography.HeadlineSmallBold,
        color = colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() }
    )
    Text(
        text.message,
        style = MyTheme.Typography.BodyMedium,
        color = colors.textSecondary,
        textAlign = TextAlign.Center
    )
    if (warnsOfReturn) {
        Text(
            stringResource(R.string.dash_connect_return_warning),
            style = MyTheme.Typography.Footnote,
            color = colors.textTertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

/** Figma "Bottom sheet Another identity" (40871:9165). */
@Composable
private fun WrongIdentityText(end: SignEnd.WrongIdentity, returnHost: String?) = Column(
    Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 30.dp)
) {
    val colors = LocalDashColors.current
    val requested = end.requestedName ?: end.requestedId
    val active = end.activeName ?: end.activeId
    val message = when {
        active == null -> withBoldNames(stringResource(R.string.dashpay_sign_identity_none_message), Bold(requested))
        returnHost == null -> withBoldNames(
            stringResource(R.string.dashpay_sign_identity_scanned_message),
            Bold(requested),
            Bold(active)
        )
        else -> withBoldNames(
            stringResource(R.string.dashpay_sign_identity_message),
            returnHost,
            Bold(requested),
            Bold(active)
        )
    }
    Image(
        painterResource(R.drawable.ic_warning_yellow_rounded),
        contentDescription = null,
        modifier = Modifier.padding(20.dp).size(90.dp)
    )
    Text(
        stringResource(R.string.dashpay_sign_identity_title),
        style = MyTheme.Typography.HeadlineMediumBold,
        color = colors.textPrimary,
        modifier = Modifier.padding(top = 20.dp).semantics { heading() }
    )
    Text(
        message,
        style = MyTheme.Typography.BodyLarge,
        color = colors.textPrimary,
        modifier = Modifier.padding(top = 4.dp)
    )
}

private class Bold(val text: String)

/** Puts [args] in the places `%1$s`, `%2$s`… of [template], which a formatted string can't do with a style. */
private fun withBoldNames(template: String, vararg args: Any): AnnotatedString = buildAnnotatedString {
    var end = 0
    PLACEHOLDER.findAll(template).forEach { place ->
        append(template, end, place.range.first)
        when (val arg = args[place.groupValues[1].toInt() - 1]) {
            is Bold -> withStyle(MyTheme.Typography.BodyLargeSemibold.toSpanStyle()) { append(arg.text) }
            else -> append(arg.toString())
        }
        end = place.range.last + 1
    }
    append(template, end, template.length)
}

private val PLACEHOLDER = Regex("%(\\d)\\\$s")

private const val MAX_BUTTONS_SHARE = 0.6f

/** The sheet also has a close button of its own, in the corner. */
private const val MAX_END_BUTTONS = 3

private val previewReview = SignReviewState(
    summary = SignSummary(
        effects = listOf(SignEffect.CreditTransfer("0.001", "5DbLwAxEWR695MsqP4KybNQD5n7CUDWydJYNg63FzUo8")),
        decodedFields = emptyList(),
        feeIncreasePercent = 0,
        addsMasterKey = false,
        disablesMasterKey = false
    ),
    identityId = "2GbdAouQuca93htg2Vd1baGfTvD5rrHYH9grazrk1s65",
    username = "john.doe",
    key = ReviewedKey(3, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL, KeyType.ECDSA_SECP256K1),
    claimedAppId = "64VKCEsdQnHvaKxVobZ2x4u93JJzuWi1SSDFdsCbVR9s",
    expiresAt = 1_798_761_600,
    minutesLeft = 54
)

@Preview(name = "Review", showBackground = true)
@Preview(name = "Review dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SignReviewPreview() = DashWalletTheme {
    SignRequestSheet(
        SignRequestUIState(review = previewReview, returnHost = "yap.pr"),
        SignSheetActions(),
        Modifier.heightIn(max = 800.dp)
    )
}

@Preview(name = "Pending", showBackground = true)
@Preview(name = "Pending dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SignPendingPreview() = DashWalletTheme {
    SignRequestSheet(SignRequestUIState(end = SignEnd.Pending, returnHost = "yap.pr"), SignSheetActions())
}
