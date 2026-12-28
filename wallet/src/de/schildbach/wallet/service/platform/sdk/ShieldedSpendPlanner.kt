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

import kotlinx.coroutines.CancellationException
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.dashfoundation.dashsdk.wallet.ShieldedTipSource
import org.slf4j.LoggerFactory
import javax.inject.Inject
import org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount as SdkShieldedSpendAmount
import org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan as SdkShieldedSpendPlan

/**
 * The shielded account a username payment (MO-1246) or an internal transfer (MO-1269) is paid from.
 */
enum class ShieldedPaySource {
    /** The wallet's Shielded balance: Orchard account 0. */
    SHIELDED,

    /**
     * The Identity Shielded balance (MO-1242): the shielded account of the user's own identity
     * (Orchard account `0x40000000 + identity index`), where payments to their username land.
     */
    IDENTITY_SHIELDED
}

/**
 * The SDK's tip source for [paySource] (`reviewShieldedTip` reads what is on file for it):
 * [ShieldedPaySource.SHIELDED] is account [ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT];
 * [ShieldedPaySource.IDENTITY_SHIELDED] is the identity [ownIdentityIdBase58] reads itself, never
 * its account number: Rust resolves the identity's account from the seed and refuses an account
 * number of a slot that holds an identity. [ownIdentityIdBase58] is read only for
 * [ShieldedPaySource.IDENTITY_SHIELDED]: account 0 needs no payer identity, so an unreadable
 * identity record never stops a Shielded review. Null without a registered identity, or for a
 * malformed one: nothing to review from, never a guessed account. Throws what the read throws.
 */
internal inline fun tipSourceOf(
    paySource: ShieldedPaySource,
    ownIdentityIdBase58: () -> String?
): ShieldedTipSource? =
    when (paySource) {
        ShieldedPaySource.SHIELDED -> ShieldedTipSource.Account(ShieldedBalanceServiceImpl.DEFAULT_SHIELDED_ACCOUNT)
        ShieldedPaySource.IDENTITY_SHIELDED ->
            ownIdentityIdBase58()?.let(::decodeIdentityId)?.let { ShieldedTipSource.Identity(it) }
    }

/** What a [ShieldedSpendPlanner] plans: an exact amount, or everything the source can send (Max). */
sealed interface ShieldedSpendAmount {
    /**
     * [credits] for the recipient; the fee is paid on top, for a [ShieldedSpendKind.Withdrawal]
     * the asset unlock's Core fee too.
     */
    data class Exact(val credits: Long) : ShieldedSpendAmount {
        init {
            require(credits > 0) { "a spend plans a positive amount" }
        }

        override fun toString(): String = "Exact(<redacted>)"
    }

    /** All of the source's spendable notes, the fee taken from them (Max). */
    data object SweepAll : ShieldedSpendAmount
}

/** A [ShieldedSpendPlanner]'s answer. Only [Planned] is an amount; every other answer is not a fee. */
sealed interface ShieldedSpendPlan {
    /**
     * The spend the SDK planned on the wallet [walletIdHex]: [recipientCredits] reach the
     * recipient, [feeCredits] is this payment's own shielded pool fee, and [totalDebitedCredits]
     * leave the source. For [ShieldedSpendAmount.SweepAll] [recipientCredits] is the Max, which
     * with several notes is not the balance minus one fee.
     *
     * [sdkPlan] is the SDK's own plan, of the [ShieldedSpendKind] asked for, from the source's
     * account: the send must run exactly it (the SDK's `plan = sdkPlan` overload of that spend,
     * with its [SdkShieldedSpendPlan.amount]), which the SDK refuses with `ShieldedPlanChanged`
     * once the notes or the fee moved. Build one only through [plannedShieldedSpendOf], which
     * checks it.
     *
     * For a [ShieldedSpendKind.Withdrawal] the SDK's amount is gross: the asset unlock's Core fee
     * comes out of it, and [recipientCredits] is what is left, as the SDK quotes it at the current
     * protocol version. The spend commits to the debit, the pool fee and the gross amount; the
     * quote changes only if the network's protocol version does before the withdrawal is pooled.
     */
    class Planned internal constructor(
        val sdkPlan: SdkShieldedSpendPlan,
        val walletIdHex: String
    ) : ShieldedSpendPlan {
        val feeCredits: Long get() = sdkPlan.fee
        val recipientCredits: Long get() = sdkPlan.recipientAmount
        val totalDebitedCredits: Long get() = sdkPlan.totalDebited

        /**
         * Everything the payment costs on top of [recipientCredits]: [feeCredits], and for a
         * [ShieldedSpendKind.Withdrawal] the asset unlock's Core fee.
         */
        val costCredits: Long get() = totalDebitedCredits - recipientCredits

        /** By value: the SDK plan compares by value, its digest by content. */
        override fun equals(other: Any?): Boolean =
            this === other || (other is Planned && sdkPlan == other.sdkPlan && walletIdHex == other.walletIdHex)

        override fun hashCode(): Int = 31 * sdkPlan.hashCode() + walletIdHex.hashCode()

        override fun toString(): String = "Planned(<redacted>)"
    }

    /** The source's spendable notes cannot pay the amount and its fee. */
    data object InsufficientFunds : ShieldedSpendPlan

    /**
     * The [ShieldedSpendAmount.Exact] amount needs more notes than one spend can take, though the
     * source may hold it: the most one can send is the Max. Never the answer for
     * [ShieldedSpendAmount.SweepAll], which takes only as many notes as fit.
     */
    data object TooManyNotes : ShieldedSpendPlan

    /**
     * There is nothing to plan from now: the shielded runtime is not ready, or the Identity
     * Shielded account is not proved or established yet (or there is no identity).
     */
    data object Unavailable : ShieldedSpendPlan

    /** The planner was asked and failed: not known, never a zero fee. */
    data object Failed : ShieldedSpendPlan
}

/**
 * Plans a shielded spend before it is confirmed: its exact fee, what the recipient gets and the
 * Max, by the SDK's `shieldedPlanSpend` (dashpay/platform#7094, SDK 5.2.0-int07). The flat fee
 * estimate (`estimateShieldedFee`) is not a plan and must never stand in for one.
 *
 * [plan] reads only; it never throws but [kotlinx.coroutines.CancellationException]. The [plan]
 * kind is what the notes are spent on: a tip and a transfer between the wallet's own shielded
 * accounts are [ShieldedSpendKind.Transfer].
 */
interface ShieldedSpendPlanner {
    suspend fun plan(
        source: ShieldedPaySource,
        amount: ShieldedSpendAmount,
        kind: ShieldedSpendKind = ShieldedSpendKind.Transfer
    ): ShieldedSpendPlan
}

/**
 * [plan] as a [ShieldedSpendPlan.Planned] when it is the plan asked for: of [kind], whose recipient
 * gets its whole [SdkShieldedSpendPlan.amount] (positive; for a [ShieldedSpendKind.Withdrawal] that
 * less the asset unlock's Core fee), whose fee is not negative, whose debit is that amount plus the
 * fee and whose selected notes cover that debit (so the plan proves the source can pay it); for
 * [ShieldedSpendAmount.Exact] the recipient gets exactly what was asked for. Anything else is
 * [ShieldedSpendPlan.Failed]: a plan that does not add up is never shown as a fee.
 */
internal fun plannedShieldedSpendOf(
    plan: SdkShieldedSpendPlan,
    walletIdHex: String,
    requested: ShieldedSpendAmount,
    kind: ShieldedSpendKind = ShieldedSpendKind.Transfer
): ShieldedSpendPlan {
    val delivered = if (kind == ShieldedSpendKind.Withdrawal) {
        plan.recipientAmount in 1..plan.amount
    } else {
        plan.recipientAmount == plan.amount
    }
    val consistent = plan.kind == kind &&
        plan.amount > 0 &&
        plan.fee >= 0 &&
        delivered &&
        plan.amount <= Long.MAX_VALUE - plan.fee &&
        plan.totalDebited == plan.amount + plan.fee &&
        plan.noteCount > 0 &&
        plan.totalInput >= plan.totalDebited &&
        (requested !is ShieldedSpendAmount.Exact || plan.recipientAmount == requested.credits)
    return if (consistent) ShieldedSpendPlan.Planned(plan, walletIdHex) else ShieldedSpendPlan.Failed
}

/**
 * A refused plan. The SDK does not type a shortfall of the source's notes: Rust's
 * `ShieldedInsufficientBalance` and `ShieldedNoUnspentNotes` reach the host as an untyped
 * Platform-wallet error with their Display text (as for the invite claim's
 * `isNoteBelowDenominationFailure`), matched here until the SDK types them. The typed
 * `ShieldedSpendTooManyNotes` is [ShieldedSpendPlan.TooManyNotes], by its type alone. Every other
 * failure (an unsupported protocol version, an unbound account, a runtime that went away) is
 * [ShieldedSpendPlan.Failed].
 */
internal fun shieldedSpendPlanFailureOf(error: Throwable): ShieldedSpendPlan {
    if (error is DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes) return ShieldedSpendPlan.TooManyNotes
    val message = (error as? DashSdkError.PlatformWallet)?.message.orEmpty()
    return if (NOTE_SHORTFALL_MESSAGES.any { message.contains(it) }) {
        ShieldedSpendPlan.InsufficientFunds
    } else {
        ShieldedSpendPlan.Failed
    }
}

private val NOTE_SHORTFALL_MESSAGES = listOf("Insufficient shielded balance", "No unspent shielded notes available")

/**
 * How long a plan may take. Planning reads only local notes, but it waits for the shielded store,
 * which a scan can hold; past this the plan is unknown ([ShieldedSpendPlan.Failed]) and the
 * abandoned read finishes on its own.
 */
internal const val SHIELDED_SPEND_PLAN_TIMEOUT_MS = 15_000L

/**
 * The [ShieldedSpendPlanner] on the SDK's `shieldedPlanSpend`, through
 * [ShieldedBalanceService.planShieldedSpend]: a spend of the kind asked for from the source's
 * account, the account the payment from that source spends, so the SDK's plan-bound send accepts
 * the plan. The call ends in a blocking native read that cancellation cannot interrupt,
 * so it runs outside the caller's job ([boundedSdkPlatformQuery]): the caller stops waiting at
 * [timeoutMs] or when it is cancelled. Never logs an amount.
 */
class SdkShieldedSpendPlanner internal constructor(
    private val shieldedBalanceService: ShieldedBalanceService,
    private val timeoutMs: Long
) : ShieldedSpendPlanner {

    @Inject
    constructor(shieldedBalanceService: ShieldedBalanceService) :
        this(shieldedBalanceService, SHIELDED_SPEND_PLAN_TIMEOUT_MS)

    override suspend fun plan(
        source: ShieldedPaySource,
        amount: ShieldedSpendAmount,
        kind: ShieldedSpendKind
    ): ShieldedSpendPlan {
        val answer = try {
            boundedSdkPlatformQuery("planShieldedSpend", timeoutMs) {
                if (kind == ShieldedSpendKind.Withdrawal) {
                    planWithdrawal(source, amount)
                } else {
                    shieldedBalanceService.planShieldedSpend(source, sdkAmountOf(amount), kind)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val plan = if (
                amount == ShieldedSpendAmount.SweepAll &&
                e is DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange
            ) {
                // Everything the source holds is less than the least withdrawal.
                ShieldedSpendPlan.InsufficientFunds
            } else if (
                amount == ShieldedSpendAmount.SweepAll &&
                e is DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes
            ) {
                // A sweep takes only the notes that fit: there is no Max to name instead.
                ShieldedSpendPlan.Failed
            } else {
                shieldedSpendPlanFailureOf(e)
            }
            log.warn("shielded spend plan refused ({}, {}): {}", source, kind, e.javaClass.simpleName)
            return plan
        } catch (e: LinkageError) {
            // The SDK's native library could not load (an Error, not an Exception).
            log.warn("shielded spend plan: SDK native library unavailable")
            return ShieldedSpendPlan.Failed
        }
        if (answer == null) {
            log.warn("shielded spend plan ({}) did not finish within {}ms; unknown", source, timeoutMs)
            return ShieldedSpendPlan.Failed
        }
        val planned = answer.orElse(null) ?: return ShieldedSpendPlan.Unavailable
        return plannedShieldedSpendOf(planned.plan, planned.walletIdHex, amount, kind).also {
            if (it == ShieldedSpendPlan.Failed) log.warn("shielded spend plan ({}) does not add up; unknown", source)
        }
    }

    private fun sdkAmountOf(amount: ShieldedSpendAmount): SdkShieldedSpendAmount = when (amount) {
        is ShieldedSpendAmount.Exact -> SdkShieldedSpendAmount.Exact(amount.credits)
        ShieldedSpendAmount.SweepAll -> SdkShieldedSpendAmount.SweepAll
    }

    /**
     * A withdrawal to Core. The SDK plans its gross amount, which the asset unlock's Core fee comes
     * out of, so an exact amount for the recipient is planned with that fee on top. A protocol
     * version that takes no Core fee would deliver the gross: the plan is then made again for the
     * amount less what was over. There, a source that covers the amount but not the fee on top is
     * refused too, before any plan says that no fee is taken: the amount alone is then planned
     * once, and used only when it delivers exactly the amount; otherwise the shortfall stands.
     * Throws when the Core fee rate is unreadable: the plan is unknown.
     */
    private suspend fun planWithdrawal(source: ShieldedPaySource, amount: ShieldedSpendAmount): PlannedShieldedSpend? {
        val coreFeePerByte = WithdrawalCoreFeeRate.duffsPerByte()

        suspend fun planGross(gross: SdkShieldedSpendAmount) =
            shieldedBalanceService.planShieldedSpend(source, gross, ShieldedSpendKind.Withdrawal, coreFeePerByte)

        if (amount !is ShieldedSpendAmount.Exact) return planGross(sdkAmountOf(amount))
        val gross = Math.addExact(amount.credits, withdrawalCoreFeeCredits())
        val planned = try {
            planGross(SdkShieldedSpendAmount.Exact(gross))
        } catch (shortfall: Exception) {
            if (shieldedSpendPlanFailureOf(shortfall) != ShieldedSpendPlan.InsufficientFunds) throw shortfall
            val bare = try {
                planGross(sdkAmountOf(amount))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw shortfall
            }
            return bare?.takeIf { it.plan.recipientAmount == amount.credits } ?: throw shortfall
        } ?: return null
        val over = planned.plan.recipientAmount - amount.credits
        return if (over > 0 && over < gross) planGross(SdkShieldedSpendAmount.Exact(gross - over)) else planned
    }

    private companion object {
        private val log = LoggerFactory.getLogger(SdkShieldedSpendPlanner::class.java)
    }
}

/**
 * [ShieldedBalanceService.planShieldedSpend]'s answer: the SDK's [plan] of a spend from
 * [account] on the wallet [walletIdHex].
 */
class PlannedShieldedSpend(val walletIdHex: String, val account: Int, val plan: SdkShieldedSpendPlan) {
    override fun toString(): String = "PlannedShieldedSpend(<redacted>)"
}
