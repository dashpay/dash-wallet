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

package de.schildbach.wallet.service.platform.sdk

import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dashfoundation.dashsdk.errors.DashSdkError

/**
 * Exactly what the user confirmed for a private payment to a username (MO-1247), passed to
 * [ShieldedBalanceService.sendShieldedTip] unchanged: the [plan] whose amount and fee the confirm
 * sheet showed, paid from [source], to the recipient of the fresh [review] the sheet showed, for
 * [username]. [contactIdentityIdBase58] is the contact's identity id when the payment started
 * from a contact (the SDK then refuses a name that moved to another identity), null otherwise.
 * [displayName] is the recipient's display name the sheet showed (null when none), recorded
 * with the recipient before the send so History can name the payment (MO-1248), and [rate] the
 * sheet's fiat rate (the value of 1 DASH; null when it showed no fiat), so the success screen
 * shows the fiat value the user confirmed.
 *
 * Compared by reference: a request is one confirmation, and a second confirmation of the same
 * figures is a different request. Recipient and amount data: [toString] is redacted.
 */
class ShieldedTipSendRequest(
    val source: ShieldedPaySource,
    val username: String,
    val contactIdentityIdBase58: String?,
    val review: ContactTipReview,
    val plan: ShieldedSpendPlan.Planned,
    val displayName: String? = null,
    val rate: Fiat? = null
) {
    /** What the recipient receives, as the confirm sheet shows it ([creditsToDash], floored to duffs). */
    val amount: Dash get() = creditsToDash(plan.recipientCredits)

    override fun toString(): String = "ShieldedTipSendRequest($source, <redacted>)"
}

/** Why a private payment to a username was not sent. In every case nothing was sent. */
enum class ShieldedTipNotSentReason {
    /** The username no longer exists (`ShieldedTipNameNotFound`). */
    NAME_NOT_FOUND,

    /** The recipient's profile no longer publishes a valid shielded address (`ShieldedTipNoShieldedAddress`). */
    NO_SHIELDED_ADDRESS,

    /** The contact's username now belongs to another identity (`ShieldedTipRecipientMismatch`). */
    RECIPIENT_MOVED,

    /** The username now resolves to another shielded address than the one confirmed (`ShieldedTipRecipientChanged`). */
    RECIPIENT_CHANGED,

    /**
     * Another tip from this wallet is being sent, or an earlier shielded payment to the recipient
     * may still execute (`ShieldedTipPending`). Never retried: that earlier payment may be this
     * one.
     */
    PENDING,

    /**
     * The confirmed plan no longer holds: the notes, the fee or the protocol version moved
     * (`ShieldedPlanChanged`). Nothing was reserved: plan again and confirm the new figures.
     */
    PLAN_CHANGED,

    /** The shielded runtime is not ready (or not running) now. */
    NOT_READY,

    /** The shielded runtime is bound to another wallet than the one the plan and review were made on. */
    WALLET_CHANGED,

    /** Any other refusal: nothing was sent. */
    GENERIC
}

/** The outcome of [ShieldedBalanceService.sendShieldedTip]. */
sealed interface ShieldedTipSendResult {
    /** The SDK accepted and broadcast the tip. */
    data object Sent : ShieldedTipSendResult

    /** Provably nothing was sent. */
    data class NotSent(val reason: ShieldedTipNotSentReason) : ShieldedTipSendResult

    /**
     * The tip may have left the wallet and may still execute: terminal, NEVER retried (a
     * shielded sync resolves it, and until then the SDK refuses another tip to the recipient).
     */
    data object MayHaveGoneThrough : ShieldedTipSendResult
}

/**
 * The outcome of a plan-bound `sendShieldedTip` that threw [t] (SDK 5.2.0-int07 KDoc):
 * - an unconfirmed submission ([isSubmissionOutcomeUnconfirmed]: `ShieldedSpendUnconfirmed`,
 *   `TransactionBroadcastUnconfirmed`, `StateTransitionResultUnconfirmed`, anywhere in the cause
 *   chain) may have gone through, checked first so no other arm can read it as not sent;
 * - each typed refusal is not sent, with its reason;
 * - "any other error: this call sent nothing", for the SDK's own errors;
 * - an error that is not the SDK's (it did not come from the documented call) is unknown, so
 *   it may have gone through: the safe side.
 */
internal fun shieldedTipSendResultOf(t: Throwable): ShieldedTipSendResult = when {
    isSubmissionOutcomeUnconfirmed(t) -> ShieldedTipSendResult.MayHaveGoneThrough
    t is DashSdkError.PlatformWallet.ShieldedPlanChanged -> notSent(ShieldedTipNotSentReason.PLAN_CHANGED)
    t is DashSdkError.PlatformWallet.ShieldedTipPending -> notSent(ShieldedTipNotSentReason.PENDING)
    t is DashSdkError.PlatformWallet.ShieldedTipNameNotFound -> notSent(ShieldedTipNotSentReason.NAME_NOT_FOUND)
    t is DashSdkError.PlatformWallet.ShieldedTipNoShieldedAddress ->
        notSent(ShieldedTipNotSentReason.NO_SHIELDED_ADDRESS)
    t is DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch -> notSent(ShieldedTipNotSentReason.RECIPIENT_MOVED)
    t is DashSdkError.PlatformWallet.ShieldedTipRecipientChanged ->
        notSent(ShieldedTipNotSentReason.RECIPIENT_CHANGED)
    t is DashSdkError -> notSent(ShieldedTipNotSentReason.GENERIC)
    else -> ShieldedTipSendResult.MayHaveGoneThrough
}

private fun notSent(reason: ShieldedTipNotSentReason) = ShieldedTipSendResult.NotSent(reason)

/**
 * Where [ShieldedBalanceServiceImpl.sendShieldedTip] records whom a private payment pays
 * ([shieldedTipRecipientOf]), durably, BEFORE handing it to the SDK (MO-1248): the SDK's Sent
 * row names only the address, so a crash after the send still leaves the row nameable.
 */
interface ShieldedTipRecipientRecorder {
    /**
     * Returns once [recipient] is durable: true when this created its (address, identity) record,
     * false when one existed (left as it was, see [refresh]). Throws otherwise, and the payment
     * is then not sent.
     */
    suspend fun record(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient): Boolean

    /**
     * Bring an existing (address, identity) record up to [recipient]: the payment was, or may have
     * been, sent. Never for one that sent nothing: that would rename the earlier payments.
     */
    suspend fun refresh(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient)

    /** Drop the (address, identity) record of [recipient]: the attempt that created it sent nothing. */
    suspend fun forget(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient)

    companion object {
        /** Records nothing: for constructions that never send a tip (tests). */
        val NONE = object : ShieldedTipRecipientRecorder {
            override suspend fun record(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) = false
            override suspend fun refresh(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) = Unit
            override suspend fun forget(recipient: de.schildbach.wallet.database.entity.ShieldedTipRecipient) = Unit
        }
    }
}
