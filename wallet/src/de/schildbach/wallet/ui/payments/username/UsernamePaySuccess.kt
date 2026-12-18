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

import android.os.Parcelable
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import kotlinx.parcelize.Parcelize

/**
 * What the transaction result screen shows for a private payment to a username the SDK
 * confirmed sent (MO-1248), the same screen a Core payment ends on: all of it from the completed
 * operation, never from a balance delta.
 *
 * @property amountDuffs what the recipient receives: the confirmed plan's amount (credits
 *   floored to duffs, as the confirm sheet showed it).
 * @property feeDuffs the confirmed plan's own fee, never shown smaller than it is (credits rounded
 *   up to duffs, as the confirm sheet showed it).
 * @property source the balance it was paid from.
 * @property username / [displayName] the recipient as the confirm sheet named them.
 * @property recipientIdentityId the reviewed recipient's identity id (Base58): Close opens their
 *   profile, as after a Core payment to a DashPay user.
 * @property rateFiatCode / [rateFiatValue] the confirm sheet's rate (the value of 1 DASH, in the
 *   smallest fiat unit), so the fiat value is the one confirmed; both null when it showed none.
 * @property completedAtMs when the SDK confirmed the payment sent.
 *
 * Recipient and amount data: [toString] is redacted.
 */
@Parcelize
data class ShieldedPaymentSuccess(
    val amountDuffs: Long,
    val feeDuffs: Long,
    val source: ShieldedPaySource,
    val username: String,
    val displayName: String?,
    val recipientIdentityId: String,
    val rateFiatCode: String?,
    val rateFiatValue: Long?,
    val completedAtMs: Long
) : Parcelable {
    override fun toString(): String = "ShieldedPaymentSuccess(<redacted>)"
}

/**
 * The success screen of [status], or null: only for the SDK's confirmed Sent outcome of a send
 * this process saw finish. A Not sent, a "may have gone through" (an unconfirmed submission, or
 * one interrupted by a restart) and every other state never show success.
 */
internal fun usernamePaySuccessOf(status: UsernamePayStatus): ShieldedPaymentSuccess? {
    val done = status as? UsernamePayStatus.Done ?: return null
    if (done.afterRestart || done.result != ShieldedTipSendResult.Sent) return null
    val finished = done.execution as? UsernamePayExecution.Finished ?: return null
    if (finished.result != ShieldedTipSendResult.Sent) return null
    val request = finished.request
    val label = recipientLabelOf(request.displayName, request.username)
    val rate = request.rate
    return ShieldedPaymentSuccess(
        amountDuffs = request.amount.duffs,
        feeDuffs = feeDashOf(request.plan.feeCredits).duffs,
        source = request.source,
        username = label.username,
        displayName = label.displayName,
        recipientIdentityId = org.bitcoinj.core.Base58.encode(request.review.review.recipient.identityId),
        rateFiatCode = rate?.currencyCode,
        rateFiatValue = rate?.value,
        completedAtMs = finished.finishedAtMs
    )
}

/** The name of the balance a private payment to a username is paid from, as the confirm sheet shows it. */
@androidx.annotation.StringRes
fun shieldedPaySourceNameRes(source: ShieldedPaySource): Int = when (source) {
    ShieldedPaySource.SHIELDED -> de.schildbach.wallet_test.R.string.external_send_balance_shielded
    ShieldedPaySource.IDENTITY_SHIELDED -> de.schildbach.wallet_test.R.string.username_pay_source_identity_shielded
}
