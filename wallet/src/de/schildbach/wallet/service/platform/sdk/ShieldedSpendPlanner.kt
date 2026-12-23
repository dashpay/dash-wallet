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
 * The shielded account a username payment (MO-1246) is paid from.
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
    /** [credits] for the recipient; the fee is paid on top. */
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
     * recipient, [feeCredits] is this payment's own transfer fee, and [totalDebitedCredits] leave
     * the source. For [ShieldedSpendAmount.SweepAll] [recipientCredits] is the Max, which with
     * several notes is not the balance minus one fee.
     *
     * [sdkPlan] is the SDK's own plan, a [ShieldedSpendKind.Transfer] of the source's account:
     * the send must run exactly it (`sendShieldedTip(…, plan = sdkPlan)` with its
     * [SdkShieldedSpendPlan.amount]), which the SDK refuses with `ShieldedPlanChanged` once the
     * notes or the fee moved. Build one only through [plannedShieldedSpendOf], which checks it.
     */
    class Planned internal constructor(
        val sdkPlan: SdkShieldedSpendPlan,
        val walletIdHex: String
    ) : ShieldedSpendPlan {
        val feeCredits: Long get() = sdkPlan.fee
        val recipientCredits: Long get() = sdkPlan.recipientAmount
        val totalDebitedCredits: Long get() = sdkPlan.totalDebited

        /** By value: the SDK plan compares by value, its digest by content. */
        override fun equals(other: Any?): Boolean =
            this === other || (other is Planned && sdkPlan == other.sdkPlan && walletIdHex == other.walletIdHex)

        override fun hashCode(): Int = 31 * sdkPlan.hashCode() + walletIdHex.hashCode()

        override fun toString(): String = "Planned(<redacted>)"
    }

    /** The source's spendable notes cannot pay the amount and its fee. */
    data object InsufficientFunds : ShieldedSpendPlan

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
 * [plan] reads only; it never throws but [kotlinx.coroutines.CancellationException].
 */
interface ShieldedSpendPlanner {
    suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan
}

/**
 * [plan] as a [ShieldedSpendPlan.Planned] when it is the plan asked for: a
 * [ShieldedSpendKind.Transfer] whose recipient gets its whole [SdkShieldedSpendPlan.amount]
 * (positive), whose fee is not negative, whose debit is that amount plus the fee and whose selected
 * notes cover that debit (so the plan proves the source can pay it); for
 * [ShieldedSpendAmount.Exact] its amount is exactly the one asked for. Anything else is
 * [ShieldedSpendPlan.Failed]: a plan that does not add up is never shown as a fee.
 */
internal fun plannedShieldedSpendOf(
    plan: SdkShieldedSpendPlan,
    walletIdHex: String,
    requested: ShieldedSpendAmount
): ShieldedSpendPlan {
    val consistent = plan.kind == ShieldedSpendKind.Transfer &&
        plan.amount > 0 &&
        plan.fee >= 0 &&
        plan.recipientAmount == plan.amount &&
        plan.amount <= Long.MAX_VALUE - plan.fee &&
        plan.totalDebited == plan.amount + plan.fee &&
        plan.noteCount > 0 &&
        plan.totalInput >= plan.totalDebited &&
        (requested !is ShieldedSpendAmount.Exact || plan.amount == requested.credits)
    return if (consistent) ShieldedSpendPlan.Planned(plan, walletIdHex) else ShieldedSpendPlan.Failed
}

/**
 * A refused plan. The SDK does not type a shortfall of the source's notes: Rust's
 * `ShieldedInsufficientBalance` and `ShieldedNoUnspentNotes` reach the host as an untyped
 * Platform-wallet error with their Display text (as for the invite claim's
 * `isNoteBelowDenominationFailure`), matched here until the SDK types them. Every other failure
 * (`ShieldedSpendTooManyNotes`, an unsupported protocol version, an unbound account, a runtime
 * that went away) is [ShieldedSpendPlan.Failed].
 */
internal fun shieldedSpendPlanFailureOf(error: Throwable): ShieldedSpendPlan {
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
 * [ShieldedBalanceService.planShieldedTransfer]: a [ShieldedSpendKind.Transfer] of the source's
 * account, the kind and account a tip from that source spends, so `sendShieldedTip(…, plan)`
 * accepts the plan. The call ends in a blocking native read that cancellation cannot interrupt,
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

    override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan {
        val sdkAmount = when (amount) {
            is ShieldedSpendAmount.Exact -> SdkShieldedSpendAmount.Exact(amount.credits)
            ShieldedSpendAmount.SweepAll -> SdkShieldedSpendAmount.SweepAll
        }
        val answer = try {
            boundedSdkPlatformQuery("usernamePay.planShieldedTransfer", timeoutMs) {
                shieldedBalanceService.planShieldedTransfer(source, sdkAmount)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val plan = shieldedSpendPlanFailureOf(e)
            log.warn("shielded spend plan refused ({}): {}", source, e.javaClass.simpleName)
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
        return plannedShieldedSpendOf(planned.plan, planned.walletIdHex, amount).also {
            if (it == ShieldedSpendPlan.Failed) log.warn("shielded spend plan ({}) does not add up; unknown", source)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(SdkShieldedSpendPlanner::class.java)
    }
}

/**
 * [ShieldedBalanceService.planShieldedTransfer]'s answer: the SDK's [plan] of a transfer from
 * [account] on the wallet [walletIdHex].
 */
class PlannedShieldedTransfer(val walletIdHex: String, val account: Int, val plan: SdkShieldedSpendPlan) {
    override fun toString(): String = "PlannedShieldedTransfer(<redacted>)"
}
