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

import javax.inject.Inject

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
     * The spend the SDK would build: [recipientCredits] reach the recipient, [feeCredits] is
     * this payment's own transfer fee, and [totalDebitedCredits] leave the source. For
     * [ShieldedSpendAmount.SweepAll] [recipientCredits] is the Max, which with several notes is
     * not the balance minus one fee.
     */
    data class Planned(
        val feeCredits: Long,
        val recipientCredits: Long,
        val totalDebitedCredits: Long
    ) : ShieldedSpendPlan {
        override fun toString(): String = "Planned(<redacted>)"
    }

    /** The source's spendable notes cannot pay the amount and its fee. */
    data object InsufficientFunds : ShieldedSpendPlan

    /** This build cannot plan a shielded spend (no planner binding in the SDK yet). */
    data object Unavailable : ShieldedSpendPlan

    /** The planner was asked and failed: not known, never a zero fee. */
    data object Failed : ShieldedSpendPlan
}

/**
 * Plans a shielded spend before it is confirmed: its exact fee, what the recipient gets and the
 * Max. Shaped after the SDK's `shieldedPlanSpend(walletId, kind, amount = Exact | SweepAll,
 * account)` (dashpay/platform#7094): wiring it is a new implementation of this interface, bound
 * in `PlatformSdkModule` in place of [UnavailableShieldedSpendPlanner]. The flat fee estimate
 * (`estimateShieldedFee`) is not a plan and must never stand in for one.
 *
 * [plan] reads only; it never throws but [kotlinx.coroutines.CancellationException].
 */
interface ShieldedSpendPlanner {
    suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan
}

/**
 * The planner of every SDK build the wallet uses today (5.2.0-int04 to int06), none of which
 * carries `shieldedPlanSpend` (#7094): nothing can be planned, so a username payment cannot be
 * continued and offers no Max.
 */
class UnavailableShieldedSpendPlanner @Inject constructor() : ShieldedSpendPlanner {
    override suspend fun plan(source: ShieldedPaySource, amount: ShieldedSpendAmount): ShieldedSpendPlan =
        ShieldedSpendPlan.Unavailable
}
