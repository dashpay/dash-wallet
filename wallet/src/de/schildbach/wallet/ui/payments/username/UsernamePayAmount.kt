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
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ceilCreditsToDuffs
import de.schildbach.wallet.service.platform.sdk.creditsToDash
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.ui.shielded.parseDecimalOrNull
import de.schildbach.wallet.ui.shielded.toDashAt
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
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

/** [rate] as fiat per DASH; null (no rate) when it is absent, malformed or not positive. */
internal fun usableRateOrNull(rate: ExchangeRate?): Fiat? {
    if (rate?.rate == null) return null
    val fiat = try {
        rate.fiat
    } catch (e: NumberFormatException) {
        return null
    }
    return fiat.takeIf { it.isPositive }
}

/**
 * Typed fiat [text] in [fiatCode] as Dash at [rate]: null when it does not parse, without a
 * rate, or when it is not a whole number of fiat units or more than a `Long` holds (in fiat
 * units or in duffs). Exact: a huge amount is never wrapped into another one.
 */
internal fun fiatTextToDashOrNull(text: String, fiatCode: String, rate: Fiat?): Dash? {
    val value = parseDecimalOrNull(text) ?: return null
    val units = try {
        // BigDecimal's own: BigInteger.longValueExact is missing before Android 12 (API 31).
        value.scaleByPowerOfTen(Fiat.SMALLEST_UNIT_EXPONENT).longValueExact()
    } catch (e: ArithmeticException) {
        return null
    }
    return Fiat.valueOf(fiatCode, units).toDashAt(rate)
}

/** [credits] as [Dash] for an amount the user sends (floored to the 8 decimals the keypad holds). */
internal fun dashOfCredits(credits: Long): Dash = creditsToDash(credits)

/** [credits] of a fee as [Dash], rounded up: a fee is never shown smaller than it is. */
internal fun feeDashOf(credits: Long): Dash = Dash(ceilCreditsToDuffs(credits))

/**
 * What a plan was asked for: the [source], the [amount] and the source's [balance] at the
 * time, and which [attempt] it is (a retry of a failed plan asks again for the same figures).
 * A plan answers only the key it was asked for; once any of them changes it is stale and never
 * used.
 */
data class PlanKey(
    val source: ShieldedPaySource,
    val amount: ShieldedSpendAmount,
    val balance: Dash,
    val attempt: Int = 0
) {
    override fun toString(): String = "PlanKey($source, $amount)"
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
 * or while nothing is known yet (zero amount, balance loading, plan pending).
 */
internal fun usernamePayProblem(amount: Dash, balance: SourceBalance, plan: ShieldedSpendPlan?): UsernamePayProblem? {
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
        is ShieldedSpendPlan.Planned -> when {
            plan.recipientCredits <= plan.feeCredits -> UsernamePayProblem.NotAboveFee(feeDashOf(plan.feeCredits))
            plan.totalDebitedCredits > maxCreditsOf(known) -> UsernamePayProblem.InsufficientFunds
            else -> null
        }
    }
}
