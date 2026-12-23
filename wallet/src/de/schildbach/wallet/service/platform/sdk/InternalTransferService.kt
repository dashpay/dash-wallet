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

import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.money.Dash

/**
 * Advanced-mode "Internal Transfers" (MO-1125): move funds between the user's OWN balances
 * ([SendBalance]) under the pair matrix [internalTransferSupport]. There is no address entry:
 * the destination is always the wallet's own address for the To balance, resolved by this
 * service at send time and failing closed. Basic mode does not use this.
 *
 * Results reuse [ExternalSendResult] / [NotSentReason]. Nothing amount-, address- or
 * identity-derived is logged.
 */
interface InternalTransferService {
    /** [ExternalSendService.observeBalance]: live spendable balance of [balance]; null = unknown. */
    fun observeBalance(balance: SendBalance): Flow<Dash?>

    /**
     * Whether the user has a registered identity: the stored id alone, wherever its creation or
     * recovery stands, as for the Identity Shielded balance. Whether the wallet manages it is
     * checked by [transfer]. Null = could not tell (the UI hides Identity and Identity Shielded).
     */
    fun observeHasIdentity(): Flow<Boolean?>

    /**
     * `USE_KOTLIN_SDK_SHIELDED`, error-preserving: true/false when read (absent = false), null
     * when unreadable (unknown: treated as off for gating, never as a confirmed "off"); keeps
     * observing and never completes on a transient error.
     */
    fun observeShieldedEnabled(): Flow<Boolean?>

    /** [ExternalSendService.currentWalletIdOrNull]: captured, without suspending, at confirmation. */
    fun currentWalletIdOrNull(): String?

    /**
     * The fee of a [from] → [to] transfer, null when it cannot be known before the send (never
     * fabricated). Null out of a shielded balance: its exact fee is the [ShieldedSpendPlanner]'s.
     */
    suspend fun estimateFee(from: SendBalance, to: SendBalance): FeeEstimate?

    /**
     * The Max of a [from] → [to] transfer (the balance minus the fee paid on top), null when
     * unknown. Null out of a shielded balance: its Max is the [ShieldedSpendPlanner]'s sweep.
     */
    suspend fun maxSendable(from: SendBalance, to: SendBalance): Dash?

    /**
     * Whether a Core → Identity transfer would now build a new top-up lock for the user's own
     * identity (held to [CORE_MIN_IDENTITY_TOP_UP_DUFFS]) or resume an earlier unresolved one;
     * [CoreTopUpRoute.UNKNOWN] when it cannot be told ([ExternalSendService.coreTopUpRoute]).
     * Off the main thread; never throws (except cancellation).
     */
    suspend fun coreTopUpRoute(): CoreTopUpRoute

    /**
     * Move [amount] from [from] to the wallet's own [to] balance. The caller has ALREADY
     * authenticated and passes exactly what the user confirmed, including
     * [expectedWalletIdHex] ([currentWalletIdOrNull] at confirmation). The implementation
     * enforces [internalTransferSupport] itself, refuses unless that wallet is the bound one
     * (re-checked right before the write), and resolves the own destination after that check;
     * an unavailable destination is [NotSentReason.GENERIC] with nothing submitted. A Core
     * destination is NEVER the advertised receive address.
     *
     * Out of a shielded balance (Shielded or Identity Shielded) [plan] is required: the
     * [ShieldedSpendPlanner]'s plan of the pair's spend ([shieldedSpendKindFor]) that the user
     * confirmed, made on that same wallet and delivering [amount]. Exactly it is sent, once: when
     * it no longer holds nothing is sent ([NotSentReason.BALANCE_CHANGED]), never another amount.
     * Every other source takes no plan.
     *
     * Shielded legs block for a ~30s proof: run this on an application-scoped owner.
     */
    suspend fun transfer(
        from: SendBalance,
        to: SendBalance,
        amount: Dash,
        isMax: Boolean,
        expectedWalletIdHex: String?,
        plan: ShieldedSpendPlan.Planned? = null
    ): ExternalSendResult
}
