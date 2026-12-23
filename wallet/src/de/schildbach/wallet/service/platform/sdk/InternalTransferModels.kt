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

import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind

// Pure, host-testable model of the Advanced-mode "Internal Transfers" (MO-1125): moving
// funds between the user's OWN balances. No native, no Android, no I/O.

/** Whether a From → To pair of own balances can be transferred, and if not, why. */
enum class InternalTransferSupport {
    SUPPORTED,

    /** From and To are the same balance: never allowed. */
    SAME_BALANCE,

    /**
     * One side is a shielded balance (Shielded or Identity Shielded) and the shielded feature is
     * off (or unreadable).
     */
    SHIELDED_OFF,

    /**
     * One side is the Identity or the Identity Shielded balance and the user has no identity (or
     * it is unknown).
     */
    NO_IDENTITY,

    /**
     * One side is a balance Basic mode does not offer (Platform or Identity,
     * [balanceAllowedInMode]) and Advanced mode is off or not read yet. A UI-only verdict:
     * [InternalTransferService.transfer] does not read the mode.
     */
    ADVANCED_ONLY
}

/**
 * The one pair matrix of the internal transfer, enforced by the UI AND by
 * [InternalTransferService.transfer]: every pair of two different own balances is supported,
 * gated only by the shielded feature and the user's identity.
 *
 * | From \ To | Core | Shielded | Platform | Identity | Identity Shielded |
 * |---|---|---|---|---|---|
 * | Core | — | yes | yes (1) | yes | yes (4) |
 * | Shielded | yes | — | yes | yes | yes (5) |
 * | Platform | yes (2) | yes | — | yes | yes (4) |
 * | Identity | yes | yes (3) | yes | — | yes (4) |
 * | Identity Shielded | yes (6) | yes (5) | yes (6) | yes (6) | — |
 *
 * 1. The External Send's Core → Platform (`fundFromAssetLockExternal`) to the wallet's own
 *    Platform address: the fee (L1 lock reserve plus the Platform-fee margin, whose unused
 *    part lands on another own Platform address) is paid on top; an interrupted lock is
 *    resumed by the External Send's pending-funding sweep.
 * 2. The External Send's partial Platform → Core withdrawal (`withdrawCredits` with the
 *    inputs the wallet selects) to the wallet's own unadvertised Core address.
 * 3. The Type 21 self-shield (`shieldedShieldFromIdentity`, no recipient: Rust targets the
 *    wallet's own default shielded address) from the user's own identity, not the External
 *    Send's to-recipient Type 21, which refuses an own address; the fee is metered by Rust at
 *    execution.
 * 4. Into Identity Shielded (MO-1269), the shielded account of the user's identity: Core →
 *    the staged asset lock paying the identity's prepared default address; Platform → and
 *    Identity → the self-shields (`shieldedShield`, `shieldedShieldFromIdentity`) into that
 *    account.
 * 5. Between Shielded and Identity Shielded: a shielded transfer (`shieldedTransfer`) from one
 *    own account to the other's default address. It stays in the shielded pool, so it stays
 *    private.
 * 6. Out of Identity Shielded: the Shielded balance's routes (`shieldedWithdraw`,
 *    `shieldedUnshield`, `shieldedIdentityTopUpFromPool`) spending the identity account's notes.
 *
 * Identity Shielded needs both the shielded feature and an identity. The identity account the
 * SDK proved in this session is resolved at send time ([InternalTransferService.transfer]); an
 * account not proved is Not sent, never a guessed one.
 *
 * [shieldedEnabled] and [hasIdentity] are the error-preserving reads: unknown is false.
 */
fun internalTransferSupport(
    from: SendBalance,
    to: SendBalance,
    shieldedEnabled: Boolean,
    hasIdentity: Boolean
): InternalTransferSupport {
    if (from == to) return InternalTransferSupport.SAME_BALANCE
    if ((isShieldedBalance(from) || isShieldedBalance(to)) && !shieldedEnabled) {
        return InternalTransferSupport.SHIELDED_OFF
    }
    if ((needsIdentity(from) || needsIdentity(to)) && !hasIdentity) {
        return InternalTransferSupport.NO_IDENTITY
    }
    return InternalTransferSupport.SUPPORTED
}

/** Whether [balance] exists only for a user with an identity: Identity and Identity Shielded. */
internal fun needsIdentity(balance: SendBalance): Boolean =
    balance == SendBalance.IDENTITY || balance == SendBalance.IDENTITY_SHIELDED

/**
 * [balance] as the External Send's fee and Max figures know it: Identity Shielded pays and
 * receives as Shielded does (the same flat pool fees, from or into another own account).
 */
internal fun asShieldedKind(balance: SendBalance): SendBalance =
    if (balance == SendBalance.IDENTITY_SHIELDED) SendBalance.SHIELDED else balance

/** The shielded account a transfer out of [balance] spends from; null when it is not a shielded balance. */
internal fun shieldedPaySourceOf(balance: SendBalance): ShieldedPaySource? = when (balance) {
    SendBalance.SHIELDED -> ShieldedPaySource.SHIELDED
    SendBalance.IDENTITY_SHIELDED -> ShieldedPaySource.IDENTITY_SHIELDED
    SendBalance.CORE, SendBalance.PLATFORM, SendBalance.IDENTITY -> null
}

/** The shielded spend that moves money out of a shielded balance into the own [to] balance. */
internal fun shieldedSpendKindFor(to: SendBalance): ShieldedSpendKind = when (to) {
    SendBalance.CORE -> ShieldedSpendKind.Withdrawal
    SendBalance.PLATFORM -> ShieldedSpendKind.Unshield
    SendBalance.IDENTITY -> ShieldedSpendKind.IdentityTopUp
    SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED -> ShieldedSpendKind.Transfer
}

/** An ordered pair of own balances; [from] != [to] always. [toString] carries no amounts or ids. */
data class InternalTransferPair(val from: SendBalance, val to: SendBalance) {
    init {
        require(from != to) { "an internal transfer needs two different balances" }
    }

    /** The swap button (AC3): From and To exchange. */
    fun swapped(): InternalTransferPair = InternalTransferPair(to, from)

    /** Pick [balance] as From; picking the current To swaps the two (AC4). */
    fun withFrom(balance: SendBalance): InternalTransferPair = when (balance) {
        from -> this
        to -> swapped()
        else -> copy(from = balance)
    }

    /** Pick [balance] as To; picking the current From swaps the two (AC4). */
    fun withTo(balance: SendBalance): InternalTransferPair = when (balance) {
        to -> this
        from -> swapped()
        else -> copy(to = balance)
    }
}

/**
 * The pair the Internal tab opens with: From Core; To Shielded when the shielded feature is
 * on, otherwise Identity when the user has one, otherwise Platform. Basic mode
 * ([advancedMode] false) offers only Core and Shielded ([balanceAllowedInMode]), so it always
 * opens Core → Shielded (disabled while the shielded feature is off).
 */
fun defaultInternalTransferPair(
    shieldedEnabled: Boolean,
    hasIdentity: Boolean,
    advancedMode: Boolean
): InternalTransferPair =
    InternalTransferPair(
        SendBalance.CORE,
        when {
            shieldedEnabled || !advancedMode -> SendBalance.SHIELDED
            hasIdentity -> SendBalance.IDENTITY
            else -> SendBalance.PLATFORM
        }
    )
