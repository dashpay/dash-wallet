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

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.ui.compose_views.ConnectCard
import de.schildbach.wallet.ui.compose_views.DetailRow
import de.schildbach.wallet.ui.compose_views.formatDate
import de.schildbach.wallet.ui.compose_views.truncateMiddle
import de.schildbach.wallet.ui.more.connections.formatDash
import de.schildbach.wallet.ui.more.connections.protocol.SignOrigin
import de.schildbach.wallet.ui.payments.send.iconFor
import de.schildbach.wallet.ui.payments.send.titleFor
import de.schildbach.wallet_test.R
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger
import java.text.NumberFormat

private val ROW_PADDING = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)

// Rows

/** An amount in DASH; a tap shows the exact credits Platform counts. */
@Composable
internal fun AmountRow(label: String, credits: BigInteger) {
    val colors = LocalDashColors.current
    var inCredits by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(
                    if (inCredits) R.string.dashpay_sign_show_dash else R.string.dashpay_sign_show_credits
                )
            ) { inCredits = !inCredits }
            .then(ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, style = MyTheme.Typography.LabelMedium, color = colors.textSecondary)
        Text(
            if (inCredits) {
                stringResource(R.string.dashpay_sign_credits, NumberFormat.getIntegerInstance().format(credits))
            } else {
                stringResource(R.string.dashpay_sign_dash, formatDash(credits))
            },
            style = MyTheme.Typography.BodyLarge,
            color = colors.textPrimary
        )
        Text(
            stringResource(if (inCredits) R.string.dashpay_sign_show_dash else R.string.dashpay_sign_show_credits),
            style = MyTheme.Typography.Footnote,
            color = colors.dashBlue
        )
    }
}

/** An id shortened to what a person compares; a tap shows all of it, with a button that copies it. */
@Composable
internal fun IdRow(label: String, id: String, name: String? = null, isContact: Boolean = false) {
    val colors = LocalDashColors.current
    var isWhole by rememberSaveable(id) { mutableStateOf(false) }
    Column(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(
                    if (isWhole) R.string.dashpay_sign_show_short else R.string.dashpay_sign_show_full
                )
            ) { isWhole = !isWhole }
            .then(ROW_PADDING),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, style = MyTheme.Typography.LabelMedium, color = colors.textSecondary)
        name?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    it,
                    style = MyTheme.Typography.BodyLargeSemibold,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isContact) ContactBadge()
            }
        }
        if (name == null && isContact) ContactBadge()
        Text(
            if (isWhole) id else truncateMiddle(id),
            style = MyTheme.Typography.BodyLarge,
            color = if (name == null) colors.textPrimary else colors.textSecondary
        )
        if (isWhole) CopyButton(id)
    }
}

@Composable
private fun ContactBadge() = Text(
    stringResource(R.string.dashpay_sign_contact),
    style = MyTheme.Typography.Footnote,
    color = LocalDashColors.current.dashBlue,
    modifier = Modifier
        .clip(CircleShape)
        .background(LocalDashColors.current.dashBlue5)
        .padding(horizontal = 8.dp, vertical = 2.dp)
)

@Composable
private fun CopyButton(text: String) {
    val clipboard = LocalClipboardManager.current
    var isCopied by remember(text) { mutableStateOf(false) }
    Text(
        stringResource(if (isCopied) R.string.dashpay_sign_copied else R.string.dashpay_sign_copy),
        style = MyTheme.Typography.Footnote,
        color = LocalDashColors.current.dashBlue,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button) {
                clipboard.setText(AnnotatedString(text))
                isCopied = true
            }
            .padding(vertical = 8.dp)
    )
}

@Composable
private fun CardTitle(text: String, message: String? = null) = Column(
    Modifier.padding(horizontal = 14.dp).padding(top = 12.dp, bottom = 4.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp)
) {
    val colors = LocalDashColors.current
    Text(
        text,
        style = MyTheme.Typography.BodyLargeSemibold,
        color = colors.textPrimary,
        modifier = Modifier.semantics { heading() }
    )
    message?.let { Text(it, style = MyTheme.Typography.Footnote, color = colors.textSecondary) }
}

// Warnings

/** Anything a MASTER key is part of, when nothing about the request is a high risk by itself. */
@Composable
internal fun MasterKeyWarning() = RedCard {
    Text(
        stringResource(R.string.dashpay_sign_master_title),
        style = MyTheme.Typography.SubheadMedium,
        color = LocalDashColors.current.textPrimary
    )
    Text(
        stringResource(R.string.dashpay_sign_master_message),
        style = MyTheme.Typography.BodyMedium,
        color = LocalDashColors.current.textPrimary
    )
}

/** Names the level, every reason for it, and the PIN it needs. */
@Composable
internal fun RiskWarning(risks: List<SignRisk>, involvesMasterKey: Boolean) = RedCard {
    val colors = LocalDashColors.current
    val isCritical = risks.level == SignRiskLevel.CRITICAL
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(org.dash.wallet.common.R.drawable.ic_warning_triangle),
            contentDescription = null,
            tint = colors.red,
            modifier = Modifier.size(22.dp)
        )
        Text(
            stringResource(if (isCritical) R.string.dashpay_sign_risk_critical else R.string.dashpay_sign_risk_high),
            style = MyTheme.Typography.HeadlineSmallBold,
            color = colors.red,
            modifier = Modifier.semantics { heading() }
        )
    }
    if (involvesMasterKey) {
        Text(
            stringResource(R.string.dashpay_sign_master_title) + " " +
                stringResource(R.string.dashpay_sign_master_message),
            style = MyTheme.Typography.SubheadMedium,
            color = colors.textPrimary
        )
    }
    risks.forEach { Text(stringResource(riskText(it)), style = MyTheme.Typography.BodyMedium, color = colors.textPrimary) }
    Text(
        stringResource(R.string.dashpay_sign_risk_pin),
        style = MyTheme.Typography.Footnote,
        color = colors.textSecondary
    )
}

@StringRes
private fun riskText(risk: SignRisk): Int = when (risk) {
    SignRisk.ADDS_MASTER_KEY -> R.string.dashpay_sign_risk_adds_master
    SignRisk.ADDS_UNLIMITED_KEY -> R.string.dashpay_sign_risk_adds_unlimited
    SignRisk.DISABLES_MASTER_KEY -> R.string.dashpay_sign_risk_disables_master
    SignRisk.SHIELDS_TO_UNKNOWN -> R.string.dashpay_sign_risk_shield
    SignRisk.GIVES_AWAY_USERNAME -> R.string.dashpay_sign_risk_username
    SignRisk.GIVES_AWAY_DOCUMENT -> R.string.dashpay_sign_risk_document
    SignRisk.ISSUES_TOKENS -> R.string.dashpay_sign_risk_token
    SignRisk.UPDATES_CONTRACT -> R.string.dashpay_sign_risk_contract
    SignRisk.UNKNOWN_ACTION -> R.string.dashpay_sign_risk_unknown
}

@Composable
private fun RedCard(content: @Composable () -> Unit) = Column(
    Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(20.dp))
        .background(LocalDashColors.current.red.copy(alpha = 0.1f))
        .padding(horizontal = 20.dp, vertical = 16.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
) { content() }

// Top-up

/** What the identity lacks, and which balance pays it in. Without one that can, only the first is left. */
@Composable
internal fun TopUpCard(offer: TopUpOffer, source: SendBalance?, isEnabled: Boolean, onSelect: (SendBalance) -> Unit) =
    ConnectCard {
        val colors = LocalDashColors.current
        CardTitle(
            stringResource(R.string.dashpay_sign_shortfall, dash(offer.shortfall)),
            if (offer.sources.isEmpty()) {
                stringResource(R.string.dashpay_sign_credits_message) + " " +
                    stringResource(R.string.dashpay_sign_no_source)
            } else {
                stringResource(R.string.dashpay_sign_top_up_message, dash(offer.amount))
            }
        )
        if (offer.sources.isNotEmpty()) {
            Text(
                stringResource(R.string.dashpay_sign_pay_from),
                style = MyTheme.Typography.LabelMedium,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = 14.dp).padding(top = 10.dp)
            )
            Column(Modifier.selectableGroup()) {
                offer.sources.forEach { SourceRow(it, it == source, isEnabled) { onSelect(it) } }
            }
        }
    }

@Composable
private fun SourceRow(source: SendBalance, isSelected: Boolean, isEnabled: Boolean, onSelect: () -> Unit) {
    val colors = LocalDashColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .selectable(isSelected, enabled = isEnabled, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 52.dp)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(iconFor(source)), contentDescription = null, modifier = Modifier.size(26.dp))
        }
        Text(
            stringResource(titleFor(source)),
            style = MyTheme.Typography.BodyLarge,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f)
        )
        RadioButton(
            selected = isSelected,
            onClick = null,
            enabled = isEnabled,
            colors = RadioButtonDefaults.colors(selectedColor = colors.dashBlue)
        )
    }
}

internal fun dash(amount: Dash): String = amount.toPlainString()

// Who asks and who signs

/** Everything here is the request's own word, which the title says once for all of it. */
@Composable
internal fun SenderCard(review: SignReviewState) = ConnectCard(filled = true) {
    CardTitle(
        stringResource(R.string.dashpay_sign_sender_title),
        stringResource(R.string.dashpay_sign_sender_message)
    )
    val appLabel = stringResource(R.string.dashpay_sign_claimed_app)
    if (review.claimedAppId == null) {
        DetailRow(appLabel, stringResource(R.string.dashpay_sign_no_app))
    } else {
        IdRow(appLabel, review.claimedAppId)
    }
    DetailRow(
        stringResource(R.string.dashpay_sign_returns_to),
        review.claimedHost ?: stringResource(R.string.dashpay_sign_no_host)
    )
    DetailRow(
        stringResource(R.string.dashpay_sign_came_as),
        stringResource(
            if (review.origin == SignOrigin.LINK) {
                R.string.dashpay_sign_came_as_link
            } else {
                R.string.dashpay_sign_came_as_scan
            }
        )
    )
    review.summary.contractIds.forEach { IdRow(stringResource(R.string.dashpay_sign_acts_on), it) }
}

@Composable
internal fun SignerCard(review: SignReviewState) = ConnectCard(filled = true) {
    IdRow(stringResource(R.string.dashpay_sign_signs_as), review.identityId, review.username)
    DetailRow(
        stringResource(R.string.dashpay_sign_key),
        stringResource(
            R.string.dashpay_sign_key_value,
            shownKeyId(review.key.id),
            stringResource(purposeName(review.key.purpose)),
            stringResource(levelName(review.key.securityLevel))
        )
    )
    AmountRow(stringResource(R.string.dashpay_sign_fee_estimate), review.summary.cost.fee)
    DetailRow(
        stringResource(R.string.dashpay_sign_valid_until),
        DateUtils.formatDateTime(
            LocalContext.current,
            review.expiresAt * 1000,
            DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL
        )
    )
}

// What the request does

/** A request that changes keys in several ways is introduced as one. */
@Composable
internal fun EffectsTitle(summary: SignSummary) {
    val changesKeys = summary.effects.size > 1 &&
        summary.effects.all { it is SignEffect.KeyAdded || it is SignEffect.KeyDisabled }
    if (changesKeys) {
        Text(
            stringResource(R.string.dashpay_sign_do_change_keys),
            style = MyTheme.Typography.HeadlineSmallBold,
            color = LocalDashColors.current.textPrimary,
            modifier = Modifier.semantics { heading() }
        )
    }
}

@Composable
internal fun EffectCard(effect: SignEffect, people: Map<String, SignPerson>) = ConnectCard(filled = true) {
    CardTitle(effectTitle(effect))
    when (effect) {
        is SignEffect.CreditTransfer -> {
            AmountRow(stringResource(R.string.dashpay_sign_amount), effect.credits)
            PersonRow(R.string.dashpay_sign_to, effect.recipientId, people)
        }
        is SignEffect.Withdrawal -> {
            AmountRow(stringResource(R.string.dashpay_sign_amount), effect.credits)
            val to = stringResource(R.string.dashpay_sign_to)
            when {
                effect.address != null -> IdRow(to, effect.address)
                effect.hasScript -> DetailRow(to, stringResource(R.string.dashpay_sign_to_unknown_script))
                else -> DetailRow(to, stringResource(R.string.dashpay_sign_to_registered_address))
            }
        }
        is SignEffect.ToAddress -> {
            AmountRow(stringResource(R.string.dashpay_sign_amount), effect.credits)
            IdRow(stringResource(R.string.dashpay_sign_to), effect.address)
        }
        is SignEffect.Shield -> {
            AmountRow(stringResource(R.string.dashpay_sign_amount), effect.credits)
            DetailRow(stringResource(R.string.dashpay_sign_to), stringResource(R.string.dashpay_sign_to_shielded))
        }
        is SignEffect.KeyAdded -> KeyRows(effect.key)
        is SignEffect.KeyDisabled -> KeyRows(effect.key)
        is SignEffect.KeyLimits -> KeyLimitsRows(effect)
        is SignEffect.Document -> {
            effect.credits?.let { AmountRow(stringResource(R.string.dashpay_sign_price), it) }
            effect.votingCredits?.let { AmountRow(stringResource(R.string.dashpay_sign_voting_balance), it) }
            effect.recipientId?.let { PersonRow(R.string.dashpay_sign_new_owner, it, people) }
            IdRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
            IdRow(stringResource(R.string.dashpay_sign_document), effect.documentId)
        }
        is SignEffect.Token -> {
            effect.units?.let {
                DetailRow(
                    stringResource(R.string.dashpay_sign_amount),
                    stringResource(R.string.dashpay_sign_token_units, it)
                )
            }
            effect.credits?.let { AmountRow(stringResource(R.string.dashpay_sign_total_price), it) }
            effect.recipientId?.let {
                val isPayee = effect.action == "Transfer" || effect.action == "Mint"
                PersonRow(if (isPayee) R.string.dashpay_sign_to else R.string.dashpay_sign_affected_identity, it, people)
            }
            IdRow(stringResource(R.string.dashpay_sign_token), effect.tokenId)
            IdRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
        }
        is SignEffect.Contract -> {
            IdRow(stringResource(R.string.dashpay_sign_contract), effect.contractId)
            if (effect.documentTypes.isNotEmpty()) {
                DetailRow(stringResource(R.string.dashpay_sign_document_types), effect.documentTypes.joinToString(", "))
            }
        }
        is SignEffect.Other -> DetailRow(stringResource(R.string.dashpay_sign_kind), effect.kindName)
    }
}

@Composable
private fun PersonRow(@StringRes label: Int, id: String, people: Map<String, SignPerson>) {
    val person = people[id]
    IdRow(stringResource(label), id, person?.username?.let(::safeText), person?.isContact == true)
}

@Composable
private fun KeyRows(key: KeyDetails) {
    DetailRow(stringResource(R.string.dashpay_sign_key_use), stringResource(purposeName(key.purpose)))
    DetailRow(stringResource(R.string.dashpay_sign_key_level), stringResource(levelName(key.securityLevel)))
    DetailRow(stringResource(R.string.dashpay_sign_key_bounds), boundsText(key.bounds))
    if (key.budgetCredits == null) {
        DetailRow(stringResource(R.string.dashpay_sign_key_budget), stringResource(R.string.dashpay_sign_no_limit))
    } else {
        AmountRow(stringResource(R.string.dashpay_sign_key_budget), key.budgetCredits)
    }
    DetailRow(
        stringResource(R.string.dashpay_sign_key_expires),
        key.expiresAt?.let { formatDate(it) } ?: stringResource(R.string.dashpay_sign_never)
    )
    DetailRow(stringResource(R.string.dashpay_sign_key_type), typeName(key.type))
    IdRow(stringResource(R.string.dashpay_sign_key_data), key.data)
    if (key.readOnly) {
        DetailRow(
            stringResource(R.string.dashpay_sign_key_read_only),
            stringResource(R.string.dashpay_sign_key_read_only_value)
        )
    }
}

@Composable
private fun KeyLimitsRows(limits: SignEffect.KeyLimits) {
    limits.key?.let { key ->
        DetailRow(stringResource(R.string.dashpay_sign_key_use), stringResource(purposeName(key.purpose)))
        DetailRow(stringResource(R.string.dashpay_sign_key_level), stringResource(levelName(key.securityLevel)))
        DetailRow(stringResource(R.string.dashpay_sign_key_bounds), boundsText(key.bounds))
    }
    val unchanged = stringResource(R.string.dashpay_sign_unchanged)
    if (limits.budgetCredits == null) {
        DetailRow(stringResource(R.string.dashpay_sign_key_budget), unchanged)
    } else {
        AmountRow(stringResource(R.string.dashpay_sign_key_budget), limits.budgetCredits)
    }
    DetailRow(stringResource(R.string.dashpay_sign_key_expires), limits.expiresAt?.let { formatDate(it) } ?: unchanged)
}

@Composable
private fun boundsText(bounds: KeyBounds?): String = when (bounds) {
    null -> stringResource(R.string.dashpay_sign_bounds_none)
    is KeyBounds.Contract -> stringResource(R.string.dashpay_sign_bounds_contract, bounds.contractId)
    is KeyBounds.DocumentType ->
        stringResource(R.string.dashpay_sign_bounds_document, bounds.documentType, bounds.contractId)
    is KeyBounds.Group -> stringResource(R.string.dashpay_sign_bounds_group, bounds.groupId)
}

@Composable
private fun effectTitle(effect: SignEffect): String = when (effect) {
    is SignEffect.CreditTransfer -> stringResource(R.string.dashpay_sign_do_transfer, formatDash(effect.credits))
    is SignEffect.Withdrawal -> stringResource(R.string.dashpay_sign_do_withdrawal, formatDash(effect.credits))
    is SignEffect.ToAddress -> stringResource(R.string.dashpay_sign_do_to_address, formatDash(effect.credits))
    is SignEffect.Shield -> stringResource(R.string.dashpay_sign_do_shield, formatDash(effect.credits))
    is SignEffect.KeyAdded -> stringResource(R.string.dashpay_sign_do_add_key, shownKeyId(effect.key.id))
    is SignEffect.KeyDisabled -> stringResource(R.string.dashpay_sign_do_disable_key, shownKeyId(effect.key.id))
    is SignEffect.KeyLimits -> stringResource(R.string.dashpay_sign_do_key_limits, shownKeyId(effect.keyId))
    is SignEffect.Document -> documentTitle(effect)
    is SignEffect.Token -> tokenTitle(effect.action)
    is SignEffect.Contract -> stringResource(
        if (effect.isNew) R.string.dashpay_sign_do_create_contract else R.string.dashpay_sign_do_update_contract
    )
    is SignEffect.Other -> stringResource(
        when (effect.kindName) {
            "MasternodeVote" -> R.string.dashpay_sign_do_vote
            "ContractUserModeration" -> R.string.dashpay_sign_do_moderate
            "ContractFeeClaim" -> R.string.dashpay_sign_do_claim_fees
            else -> R.string.dashpay_sign_do_other
        }
    )
}

/** The rs-dpp action names the SDK reports. An unknown one is shown as it is. */
@Composable
private fun documentTitle(effect: SignEffect.Document): String {
    val known = when (effect.action) {
        "Create" -> R.string.dashpay_sign_do_document_create
        "Replace" -> R.string.dashpay_sign_do_document_replace
        "Delete", "IndexOnlyDelete", "Erase" -> R.string.dashpay_sign_do_document_delete
        "Transfer" -> R.string.dashpay_sign_do_document_transfer
        "Purchase" -> R.string.dashpay_sign_do_document_purchase
        "UpdatePrice" -> R.string.dashpay_sign_do_document_price
        else -> return stringResource(R.string.dashpay_sign_do_document_other, effect.action, effect.documentType)
    }
    return stringResource(known, effect.documentType)
}

@Composable
private fun tokenTitle(action: String): String = when (action) {
    "Transfer" -> R.string.dashpay_sign_do_token_transfer
    "Mint" -> R.string.dashpay_sign_do_token_mint
    "Burn" -> R.string.dashpay_sign_do_token_burn
    "Freeze" -> R.string.dashpay_sign_do_token_freeze
    "Unfreeze" -> R.string.dashpay_sign_do_token_unfreeze
    "DestroyFrozenFunds" -> R.string.dashpay_sign_do_token_destroy
    "Claim" -> R.string.dashpay_sign_do_token_claim
    "EmergencyAction" -> R.string.dashpay_sign_do_token_emergency
    "ConfigUpdate" -> R.string.dashpay_sign_do_token_config
    "DirectPurchase" -> R.string.dashpay_sign_do_token_purchase
    "SetPriceForDirectPurchase" -> R.string.dashpay_sign_do_token_set_price
    else -> null
}?.let { stringResource(it) } ?: stringResource(R.string.dashpay_sign_do_token_other, action)

@Composable
internal fun DecodedFieldsHeader() = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    val colors = LocalDashColors.current
    Text(
        stringResource(R.string.dashpay_sign_fields_title),
        style = MyTheme.Typography.Subhead,
        color = colors.textPrimary,
        modifier = Modifier.semantics { heading() }
    )
    Text(
        stringResource(R.string.dashpay_sign_fields_message),
        style = MyTheme.Typography.Footnote,
        color = colors.textSecondary
    )
}

@Composable
internal fun DecodedField(text: String) = ConnectCard(filled = true) {
    Text(
        text,
        style = MyTheme.Typography.Footnote.copy(fontFamily = FontFamily.Monospace),
        color = LocalDashColors.current.textPrimary,
        modifier = ROW_PADDING
    )
}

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
