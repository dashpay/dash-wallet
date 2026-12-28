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
import androidx.core.os.bundleOf
import de.schildbach.wallet.service.platform.sdk.CREDITS_PER_DUFF
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.ceilCreditsToDuffs
import de.schildbach.wallet.service.platform.sdk.creditsToDash
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.ui.payments.contact.reviewMatchesRecipient
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import java.util.Locale

// Pure model of the username payment's amount screen (MO-1246). No Android but Bundle, no I/O.

/**
 * Whom a private payment to a username pays, as the Core / Shielded choice checked it: their
 * [username], their [identityId] (base58), the [displayName] their freshly read profile
 * publishes (null when none) and, for a contact, the [contactId]. Recipient data: never log it.
 */
data class ShieldedPayRecipient(
    val username: String,
    val identityId: String,
    val displayName: String?,
    val contactId: String?
) {
    override fun toString(): String = "ShieldedPayRecipient(<redacted>)"

    /** The amount screen's navigation arguments ([fromArgs]). */
    fun toArgs(): Bundle = bundleOf(
        ARG_USERNAME to username,
        ARG_IDENTITY_ID to identityId,
        ARG_DISPLAY_NAME to displayName,
        ARG_CONTACT_ID to contactId
    )

    companion object {
        const val ARG_USERNAME = "username"
        const val ARG_IDENTITY_ID = "identityId"
        const val ARG_DISPLAY_NAME = "displayName"
        const val ARG_CONTACT_ID = "contactUserId"

        /** The recipient of [args] ([toArgs]); null without a username or an identity id. */
        fun fromArgs(get: (String) -> String?): ShieldedPayRecipient? {
            val username = get(ARG_USERNAME)?.takeIf { it.isNotBlank() } ?: return null
            val identityId = get(ARG_IDENTITY_ID)?.takeIf { it.isNotBlank() } ?: return null
            return ShieldedPayRecipient(username, identityId, get(ARG_DISPLAY_NAME), get(ARG_CONTACT_ID))
        }
    }
}

/**
 * The To card's two lines (MO-1246, Figma 7418:54322): [username] (without "@") on top, the
 * [displayName] below it, or nothing below when null. The username is never shown twice.
 */
data class RecipientLabel(val username: String, val displayName: String?)

/** A username as shown: without any leading "@" and surrounding whitespace. */
internal fun usernameForDisplay(username: String): String = username.trim().trimStart('@').trim()

/**
 * [RecipientLabel] of a recipient: their username, and below it their display name when they
 * publish one that is not just their username again (compared without case or "@"); else
 * nothing below.
 */
internal fun recipientLabelOf(displayName: String?, username: String): RecipientLabel {
    val shownUsername = usernameForDisplay(username)
    val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
    val duplicate = name != null &&
        usernameForDisplay(name).lowercase(Locale.ROOT) == shownUsername.lowercase(Locale.ROOT)
    return RecipientLabel(shownUsername, if (duplicate) null else name)
}

/** A source's balance as the screen shows it. Only [Known] is an amount: the others are never zero. */
sealed interface SourceBalance {
    /** Not read yet. */
    data object Loading : SourceBalance

    /** Read, but not known: the runtime is not ready, the account not verified or its ledger not established, or the read failed. */
    data object Unavailable : SourceBalance

    data class Known(val balance: Dash) : SourceBalance {
        override fun toString(): String = "Known(<redacted>)"
    }
}

/** The Shielded balance read ([de.schildbach.wallet.service.platform.sdk.ExternalSendService.observeBalance]): null is unknown. */
internal fun shieldedSourceBalanceOf(balance: Dash?): SourceBalance =
    balance?.let { SourceBalance.Known(it) } ?: SourceBalance.Unavailable

/** The Identity Shielded read; null when there is no such balance (no identity). */
internal fun identitySourceBalanceOf(balance: IdentityShieldedBalance): SourceBalance? = when (balance) {
    IdentityShieldedBalance.None -> null
    IdentityShieldedBalance.Unknown -> SourceBalance.Unavailable
    is IdentityShieldedBalance.Known -> SourceBalance.Known(balance.balance)
}

/**
 * The sources a payer can pay from, in picker order: Shielded always; Identity Shielded only for
 * a payer known to have a username ([hasUsername] true; unknown offers Shielded only) whose
 * identity has such an account ([identityAccountExists]).
 */
internal fun usernamePaySources(hasUsername: Boolean?, identityAccountExists: Boolean): List<ShieldedPaySource> =
    if (hasUsername == true && identityAccountExists) {
        listOf(ShieldedPaySource.SHIELDED, ShieldedPaySource.IDENTITY_SHIELDED)
    } else {
        listOf(ShieldedPaySource.SHIELDED)
    }

/**
 * The source a payment opens on. Needs design (MO-1246): Shielded (account 0) for now, which
 * every payer has; the user changes it in Select source.
 */
internal val DEFAULT_USERNAME_PAY_SOURCE = ShieldedPaySource.SHIELDED

/**
 * The most credits a source balance [shown] in Dash can hold: the balance readers floor credits
 * to whole duffs ([creditsToDash]), so a source shown as `n` duffs holds `n * 1000` to
 * `n * 1000 + 999` credits. A plan debiting more than that is more than the source holds. One
 * debiting within it is not refused for credits the duff rendering dropped: a Max sweeps them,
 * and the plan itself proves its notes cover the debit ([plannedShieldedSpendOf]). Saturates
 * instead of overflowing.
 */
internal fun maxCreditsOf(shown: Dash): Long = try {
    Math.addExact(dashToCredits(shown), CREDITS_PER_DUFF - 1)
} catch (e: ArithmeticException) {
    Long.MAX_VALUE
}

/** [credits] as [Dash] for an amount the user sends (floored to the 8 decimals the keypad holds). */
internal fun dashOfCredits(credits: Long): Dash = creditsToDash(credits)

/** [credits] of a fee as [Dash], rounded up: a fee is never shown smaller than it is. */
internal fun feeDashOf(credits: Long): Dash = Dash(ceilCreditsToDuffs(credits))

/**
 * What a plan was asked for: the [source], the [amount] and the source's [balance] at the
 * time, which [attempt] it is (a retry of a failed plan asks again for the same figures), and the
 * [kind] of spend (a payment to a username is a transfer; an internal transfer's follows its To).
 * A plan answers only the key it was asked for; once any of them changes it is stale and never
 * used.
 */
data class PlanKey(
    val source: ShieldedPaySource,
    val amount: ShieldedSpendAmount,
    val balance: Dash,
    val attempt: Int = 0,
    val kind: ShieldedSpendKind = ShieldedSpendKind.Transfer
) {
    override fun toString(): String = "PlanKey($source, $amount, $kind)"
}

/** The plan for [key]; [plan] null while it is being made. */
data class PlanReading(val key: PlanKey, val plan: ShieldedSpendPlan?)

/** Why Continue is disabled, shown under the cards. */
sealed interface UsernamePayProblem {
    /** The source's balance is not known. */
    data object BalanceUnavailable : UsernamePayProblem

    /** The source cannot pay the amount and its fee. */
    data object InsufficientFunds : UsernamePayProblem

    /** The amount is not above the payment's own transfer [fee]: the recipient could not move it. */
    data class NotAboveFee(val fee: Dash) : UsernamePayProblem {
        override fun toString(): String = "NotAboveFee(<redacted>)"
    }

    /** Even the source's Max is not above its [fee]: no amount from this source can be sent. */
    data class BalanceTooSmall(val fee: Dash) : UsernamePayProblem {
        override fun toString(): String = "BalanceTooSmall(<redacted>)"
    }

    /** The amount needs more notes than one payment can spend; [max] is the most one can send. */
    data class TooManyNotes(val max: Dash) : UsernamePayProblem {
        override fun toString(): String = "TooManyNotes(<redacted>)"
    }

    /**
     * The fee cannot be calculated yet: there is nothing to plan from now (the shielded runtime
     * or the source account is not ready).
     */
    data object FeeUnavailable : UsernamePayProblem

    /** The fee calculation failed. */
    data object FeeFailed : UsernamePayProblem
}

/**
 * Why a payment of [amount] from a source holding [balance] cannot continue, given the [plan]
 * made for exactly this amount, source and balance (null while it is made): null when it can,
 * or while nothing is known yet (zero amount, balance loading, plan pending). [isMax]: the amount
 * is the source's Max, and [plan] its plan. [maxPlan] is the source's current Max plan: an amount
 * of too many notes names its amount, or says why not even that can be sent; while it is not
 * planned the fee is only not known, never a guessed Max.
 */
internal fun usernamePayProblem(
    amount: Dash,
    balance: SourceBalance,
    plan: ShieldedSpendPlan?,
    isMax: Boolean = false,
    maxPlan: ShieldedSpendPlan? = null
): UsernamePayProblem? {
    if (!amount.isPositive) return null
    val known = when (balance) {
        SourceBalance.Loading -> return null
        SourceBalance.Unavailable -> return UsernamePayProblem.BalanceUnavailable
        is SourceBalance.Known -> balance.balance
    }
    // More than the source holds can never be sent, whatever the fee.
    if (amount.isGreaterThan(known)) return UsernamePayProblem.InsufficientFunds
    return when (plan) {
        null -> null
        ShieldedSpendPlan.Unavailable -> UsernamePayProblem.FeeUnavailable
        ShieldedSpendPlan.Failed -> UsernamePayProblem.FeeFailed
        ShieldedSpendPlan.InsufficientFunds -> UsernamePayProblem.InsufficientFunds
        ShieldedSpendPlan.TooManyNotes -> if (maxPlan is ShieldedSpendPlan.Planned) {
            plannedPayProblem(maxPlan, known, isMax = true)
                ?: UsernamePayProblem.TooManyNotes(dashOfCredits(maxPlan.recipientCredits))
        } else {
            UsernamePayProblem.FeeFailed
        }
        is ShieldedSpendPlan.Planned -> plannedPayProblem(plan, known, isMax)
    }
}

/** Why the payment [plan] describes cannot be made from a source holding [known]; null when it can. */
internal fun plannedPayProblem(plan: ShieldedSpendPlan.Planned, known: Dash, isMax: Boolean): UsernamePayProblem? = when {
    plan.recipientCredits <= plan.feeCredits -> feeDashOf(plan.feeCredits).let { fee ->
        if (isMax) UsernamePayProblem.BalanceTooSmall(fee) else UsernamePayProblem.NotAboveFee(fee)
    }
    plan.totalDebitedCredits > maxCreditsOf(known) -> UsernamePayProblem.InsufficientFunds
    else -> null
}

// ── Confirm (MO-1247) ───────────────────────────────────────────────────────

/** Why Confirm is disabled on the confirm sheet: nothing can be sent to the recipient now. */
enum class UsernamePayBlockedReason {
    /** The shielded runtime is not ready, so the recipient could not be reviewed. */
    NOT_READY,

    /** The review failed or did not answer in time: unknown, never "not found". */
    CHECK_FAILED,

    /** Platform holds no such username (`ShieldedTipNameNotFound`). */
    NAME_NOT_FOUND,

    /** The recipient's profile publishes no valid shielded address (`ShieldedTipNoShieldedAddress`). */
    NO_SHIELDED_ADDRESS,

    /**
     * The username now belongs to another identity than the one picked (`ShieldedTipRecipientMismatch`
     * for a contact, or a review naming another identity).
     */
    RECIPIENT_MOVED,

    /** An earlier shielded payment to the recipient may still execute (the review's `unresolved`). */
    EARLIER_PAYMENT_PENDING,

    /** The review was made on another wallet than the plan. */
    WALLET_CHANGED
}

/** A review result the user must acknowledge before paying ([UsernamePayReview.Ready.warning]). */
enum class UsernamePayReviewWarning {
    /** The name now pays another identity or address than the one this source last confirmed for it. */
    RECIPIENT_CHANGED,

    /**
     * An earlier payment from this source to the name may already have been paid to the
     * recipient it pays now, and the wallet can no longer tell: paying again may pay twice.
     */
    MAYBE_PAID
}

/**
 * The warning for the review's [change]. Exhaustive: a change kind is never silently accepted.
 * The SDK reports a changed recipient over a maybe-paid tip (`Changed` when the name now pays
 * another recipient), so each review carries at most one.
 */
internal fun usernamePayReviewWarningOf(change: ShieldedTipRecipientChange): UsernamePayReviewWarning? =
    when (change) {
        ShieldedTipRecipientChange.New, ShieldedTipRecipientChange.Unchanged -> null
        is ShieldedTipRecipientChange.Changed -> UsernamePayReviewWarning.RECIPIENT_CHANGED
        is ShieldedTipRecipientChange.MaybePaid -> UsernamePayReviewWarning.MAYBE_PAID
    }

/** The fresh tip review the confirm sheet runs when it opens. */
sealed interface UsernamePayReview {
    data object Checking : UsernamePayReview

    /** Payable: [review] is the recipient Confirm sends to. */
    data class Ready(val review: ContactTipReview) : UsernamePayReview {
        /**
         * What the user must see on the sheet before Confirm; null when there is nothing to warn
         * about. The sheet pins it above its buttons ([usernamePayConfirmWarning]) and enables
         * Confirm only while it shows in full or, in a window too short for it, is scrolled to
         * its end, so their Confirm is the acknowledgement.
         */
        val warning: UsernamePayReviewWarning?
            get() = usernamePayReviewWarningOf(review.review.change)

        override fun toString(): String = "Ready(<redacted>)"
    }

    data class Blocked(val reason: UsernamePayBlockedReason) : UsernamePayReview
}

/**
 * [review] (null: the runtime is not ready) for the recipient picked ([recipient]) and the
 * confirmed [plan] paid from [source]: payable only when made on the plan's wallet from that
 * source, naming the picked identity, with no earlier payment unresolved.
 */
internal fun usernamePayReviewOf(
    review: ContactTipReview?,
    recipient: ShieldedPayRecipient,
    plan: ShieldedSpendPlan.Planned,
    source: ShieldedPaySource
): UsernamePayReview {
    if (review == null) return UsernamePayReview.Blocked(UsernamePayBlockedReason.NOT_READY)
    if (!review.walletIdHex.equals(plan.walletIdHex, ignoreCase = true)) {
        return UsernamePayReview.Blocked(UsernamePayBlockedReason.WALLET_CHANGED)
    }
    // What the SDK compared (the recipient last confirmed, an earlier tip that may have been
    // paid) is per source: a review from another source says nothing about this payment.
    if (review.source != source) return UsernamePayReview.Blocked(UsernamePayBlockedReason.CHECK_FAILED)
    // The name shown (and its display name) was checked for this identity: a review that now
    // names another one is not the recipient the user picked, contact or not.
    if (!reviewMatchesRecipient(review, recipient.identityId)) {
        return UsernamePayReview.Blocked(UsernamePayBlockedReason.RECIPIENT_MOVED)
    }
    if (review.review.unresolved) return UsernamePayReview.Blocked(UsernamePayBlockedReason.EARLIER_PAYMENT_PENDING)
    return UsernamePayReview.Ready(review)
}

/**
 * A refused review, typed by the SDK (5.2.0-int07); every other failure could not be checked,
 * and is never read as "not found" or "not published".
 */
internal fun usernamePayReviewOf(error: Throwable): UsernamePayReview = UsernamePayReview.Blocked(
    when (error) {
        is DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch -> UsernamePayBlockedReason.RECIPIENT_MOVED
        is DashSdkError.PlatformWallet.ShieldedTipNameNotFound -> UsernamePayBlockedReason.NAME_NOT_FOUND
        is DashSdkError.PlatformWallet.ShieldedTipNoShieldedAddress -> UsernamePayBlockedReason.NO_SHIELDED_ADDRESS
        else -> UsernamePayBlockedReason.CHECK_FAILED
    }
)

/**
 * The confirm sheet over the amount screen (MO-1247): exactly what Confirm sends. [plan] is the
 * plan the amount screen approved, paid from [source] to [recipient]; [rate] and [fiatCode] are
 * the amount screen's at Continue, so the fiat shown matches it. [authorizing] is set from the
 * first Confirm tap until the PIN/biometric ends, so a second tap does nothing. [generation]
 * tells one opening from the next (a late review of an earlier opening is dropped).
 */
data class UsernamePayConfirm(
    val generation: Int,
    val recipient: ShieldedPayRecipient,
    val source: ShieldedPaySource,
    val plan: ShieldedSpendPlan.Planned,
    val rate: Fiat?,
    val fiatCode: String?,
    val review: UsernamePayReview = UsernamePayReview.Checking,
    val authorizing: Boolean = false
) {
    /** What the recipient receives: the plan's amount, all 8 decimals (credits floored to duffs). */
    val amount: Dash get() = dashOfCredits(plan.recipientCredits)

    /** The plan's own fee, never shown smaller than it is (credits rounded up to duffs). */
    val fee: Dash get() = feeDashOf(plan.feeCredits)

    /** What leaves the source: the plan's debit, never shown smaller than it is. */
    val total: Dash get() = Dash(ceilCreditsToDuffs(plan.totalDebitedCredits))

    val recipientLabel: RecipientLabel get() = recipientLabelOf(recipient.displayName, recipient.username)

    /** Confirm: the recipient reviewed and payable, and no Confirm already being authorized. */
    val canConfirm: Boolean
        get() = review is UsernamePayReview.Ready && !authorizing

    /** The request Confirm sends; null while the recipient is not reviewed payable. */
    fun requestOrNull(): ShieldedTipSendRequest? {
        val ready = review as? UsernamePayReview.Ready ?: return null
        return ShieldedTipSendRequest(
            source,
            recipient.username,
            recipient.contactId,
            ready.review,
            plan,
            displayName = recipientLabel.displayName,
            rate = rate
        )
    }

    override fun toString(): String = "UsernamePayConfirm($generation, $source, review=$review, authorizing=$authorizing)"
}

/** What the amount screen shows of the [UsernamePayExecutor]'s send. */
sealed interface UsernamePayStatus {
    data object Idle : UsernamePayStatus

    /** The previous process's marker is being read, or an outcome is being acknowledged: nothing can be sent yet. */
    data object Busy : UsernamePayStatus

    data class Sending(val execution: UsernamePayExecution.Sending) : UsernamePayStatus

    /**
     * Terminal until acknowledged ([UsernamePayAmountViewModel.onResultAcknowledged]): the
     * [execution]'s [result]. [afterRestart]: the app was closed while a payment may have been
     * in flight, or before its outcome was seen ([result] is then
     * [ShieldedTipSendResult.MayHaveGoneThrough]).
     */
    data class Done(
        val execution: UsernamePayExecution,
        val result: ShieldedTipSendResult,
        val afterRestart: Boolean = false
    ) : UsernamePayStatus
}

/** The payment [status] is about; null when there is none, or a previous process's (not known whose). */
internal fun usernamePayRequestOf(status: UsernamePayStatus): ShieldedTipSendRequest? = when (status) {
    UsernamePayStatus.Idle, UsernamePayStatus.Busy -> null
    is UsernamePayStatus.Sending -> status.execution.request
    is UsernamePayStatus.Done -> (status.execution as? UsernamePayExecution.Finished)?.request
}

internal fun usernamePayStatusOf(execution: UsernamePayExecution): UsernamePayStatus = when (execution) {
    UsernamePayExecution.Idle -> UsernamePayStatus.Idle
    UsernamePayExecution.Restoring, UsernamePayExecution.Acknowledging -> UsernamePayStatus.Busy
    is UsernamePayExecution.Sending -> UsernamePayStatus.Sending(execution)
    is UsernamePayExecution.Finished -> UsernamePayStatus.Done(execution, execution.result)
    UsernamePayExecution.InterruptedByRestart ->
        UsernamePayStatus.Done(execution, ShieldedTipSendResult.MayHaveGoneThrough, afterRestart = true)
}
