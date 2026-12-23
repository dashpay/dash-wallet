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

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.ui.payments.send.ConfirmNote
import de.schildbach.wallet.ui.payments.send.ResultContent
import de.schildbach.wallet.ui.payments.send.SendConfirmSheet
import de.schildbach.wallet_test.R

// The confirm sheet and outcomes of a private payment to a username (MO-1247). There is no
// Figma frame for them: the External Send's confirm sheet, sending and result overlays are
// reused as they are ([SendConfirmSheet], [de.schildbach.wallet.ui.payments.send.SendingOverlay],
// [de.schildbach.wallet.ui.payments.send.ResultOverlay]).

/** The message of a confirm sheet whose Confirm is disabled for [reason]. */
@StringRes
internal fun blockedMessageOf(reason: UsernamePayBlockedReason): Int = when (reason) {
    UsernamePayBlockedReason.NOT_READY -> R.string.username_pay_confirm_not_ready
    UsernamePayBlockedReason.CHECK_FAILED -> R.string.username_pay_confirm_check_failed
    UsernamePayBlockedReason.NAME_NOT_FOUND -> R.string.username_pay_name_not_found
    UsernamePayBlockedReason.NO_SHIELDED_ADDRESS -> R.string.username_pay_no_shielded_address
    UsernamePayBlockedReason.RECIPIENT_MOVED -> R.string.username_pay_recipient_moved
    UsernamePayBlockedReason.EARLIER_PAYMENT_PENDING -> R.string.username_pay_earlier_payment_pending
    UsernamePayBlockedReason.WALLET_CHANGED -> R.string.username_pay_wallet_changed
}

/** The message of a payment not sent for [reason]. Each says that nothing was sent. */
@StringRes
internal fun notSentMessageOf(reason: ShieldedTipNotSentReason): Int = when (reason) {
    ShieldedTipNotSentReason.NAME_NOT_FOUND -> R.string.username_pay_name_not_found
    ShieldedTipNotSentReason.NO_SHIELDED_ADDRESS -> R.string.username_pay_no_shielded_address
    ShieldedTipNotSentReason.RECIPIENT_MOVED -> R.string.username_pay_recipient_moved
    ShieldedTipNotSentReason.RECIPIENT_CHANGED -> R.string.username_pay_recipient_changed
    ShieldedTipNotSentReason.PENDING -> R.string.username_pay_earlier_payment_pending
    ShieldedTipNotSentReason.PLAN_CHANGED -> R.string.username_pay_plan_changed
    ShieldedTipNotSentReason.NOT_READY -> R.string.external_send_not_sent_not_synced
    ShieldedTipNotSentReason.WALLET_CHANGED -> R.string.username_pay_wallet_changed
    ShieldedTipNotSentReason.GENERIC -> R.string.external_send_not_sent_generic
}

/**
 * What the outcome overlay shows for [result], in the External Send's words: Sent closes the
 * flow; Not sent goes back to edit (a changed plan to review the new fee); "may have gone
 * through" closes it, and nothing offers a retry. [afterRestart]: the app was closed while the
 * payment may have been in flight, or before its outcome was seen (the External Send's words).
 */
internal fun usernamePayResultContentOf(result: ShieldedTipSendResult, afterRestart: Boolean = false): ResultContent =
    when (result) {
    ShieldedTipSendResult.Sent -> ResultContent(
        org.dash.wallet.common.R.drawable.ic_success_green,
        R.string.external_send_sent_title,
        R.string.external_send_sent_message,
        R.string.external_send_close
    )
    is ShieldedTipSendResult.NotSent -> ResultContent(
        org.dash.wallet.common.R.drawable.ic_error,
        if (result.reason == ShieldedTipNotSentReason.PLAN_CHANGED) {
            R.string.username_pay_plan_changed_title
        } else {
            R.string.external_send_not_sent_title
        },
        notSentMessageOf(result.reason),
        R.string.external_send_edit
    )
    ShieldedTipSendResult.MayHaveGoneThrough -> ResultContent(
        org.dash.wallet.common.R.drawable.ic_toast_info_warning,
        R.string.external_send_ambiguous_title,
        if (afterRestart) R.string.external_send_ambiguous_after_restart_message else R.string.external_send_ambiguous_message,
        R.string.external_send_close
    )
    }

/**
 * [usernamePayResultContentOf] over a screen whose recipient may not be the payment's:
 * [otherRecipient] ([UsernamePayAmountUIState.otherRecipientUsername]) names whom it was to, and
 * the button only closes it (a Not sent payment's Edit would open another recipient's draft).
 */
internal fun usernamePayResultContentOf(
    result: ShieldedTipSendResult,
    afterRestart: Boolean,
    otherRecipient: String?
): ResultContent {
    val content = usernamePayResultContentOf(result, afterRestart)
    if (otherRecipient == null) return content
    return content.copy(button = R.string.external_send_close, recipient = otherRecipient)
}

/**
 * The System messages under the confirm sheet's rows, in order: that the recipient won't see
 * the sender (Needs design), and the review's state while Confirm is disabled. What the user must
 * see before an enabled Confirm is not among them: [usernamePayConfirmWarning].
 */
internal fun usernamePayConfirmNotes(confirm: UsernamePayConfirm): List<ConfirmNote> {
    val username = confirm.recipientLabel.username
    val notes = mutableListOf(
        ConfirmNote(R.string.username_pay_confirm_private_sender, R.drawable.ic_system_message_info, listOf(username))
    )
    when (val review = confirm.review) {
        UsernamePayReview.Checking -> notes += ConfirmNote.notInstant(R.string.username_pay_confirm_checking)
        is UsernamePayReview.Ready -> Unit
        is UsernamePayReview.Blocked -> notes += warning(blockedMessageOf(review.reason))
    }
    return notes
}

/**
 * The warning pinned above the confirm sheet's buttons ([UsernamePayReview.Ready.warning]): the
 * name now pays another address than last time, or an earlier payment to it may already have gone
 * through (Needs design); null when there is none. It comes from the same review that lets
 * Confirm be enabled, so it is never added after Confirm is.
 */
internal fun usernamePayConfirmWarning(confirm: UsernamePayConfirm): ConfirmNote? =
    when ((confirm.review as? UsernamePayReview.Ready)?.warning) {
        null -> null
        UsernamePayReviewWarning.RECIPIENT_CHANGED ->
            warning(R.string.username_pay_confirm_recipient_changed, listOf(confirm.recipientLabel.username))
        UsernamePayReviewWarning.MAYBE_PAID -> warning(R.string.username_pay_confirm_maybe_paid)
    }

private fun warning(@StringRes text: Int, args: List<String> = emptyList()) =
    ConfirmNote(text, org.dash.wallet.common.R.drawable.ic_toast_info_warning, args)

/**
 * The External Send's confirm sheet for [confirm]: the plan's amount (all 8 decimals) with its
 * fiat at the amount screen's rate, From (the source), To (the recipient's name and username),
 * the plan's exact fee and total, [usernamePayConfirmNotes], and [usernamePayConfirmWarning]
 * pinned above the buttons. Confirm is enabled only once the recipient was reviewed payable
 * ([UsernamePayConfirm.canConfirm]) and that warning, if any, is shown in full or, in a window
 * too short for it, scrolled to its end.
 */
@Composable
internal fun UsernamePayConfirmSheet(confirm: UsernamePayConfirm, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val label = confirm.recipientLabel
    val toValue = label.displayName?.let { stringResource(R.string.username_pay_confirm_recipient, it, label.username) }
        ?: label.username
    SendConfirmSheet(
        amount = confirm.amount,
        rate = confirm.rate,
        fiatCode = confirm.fiatCode,
        fromValue = stringResource(
            when (confirm.source) {
                ShieldedPaySource.SHIELDED -> R.string.external_send_balance_shielded
                ShieldedPaySource.IDENTITY_SHIELDED -> R.string.username_pay_source_identity_shielded
            }
        ),
        toValue = toValue,
        fee = FeeEstimate(confirm.fee, exact = true),
        feeLoading = false,
        total = confirm.total,
        feeIncluded = false,
        notes = usernamePayConfirmNotes(confirm),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
        confirmEnabled = confirm.canConfirm,
        pinnedWarning = usernamePayConfirmWarning(confirm)
    )
}
