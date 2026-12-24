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
import org.dashfoundation.dashsdk.wallet.ShieldedIdentityBalance
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview

/**
 * The Identity Shielded balance (MO-1242): the shielded account of the user's own identity,
 * where payments to their username land. It is separate from the wallet's Shielded balance
 * (account 0): an ordinary shielded send cannot spend its notes.
 */
sealed interface IdentityShieldedBalance {
    /** No identity is stored, and no unspent notes of one are held: there is no such balance. */
    data object None : IdentityShieldedBalance

    /**
     * The balance is not known: the shielded runtime is not ready, the identity's notes are held
     * but its id is not stored (a rescan cleared it), the account is not proved or its ledger not
     * established yet, or a read failed. Not zero.
     */
    data object Unknown : IdentityShieldedBalance

    /** The identity account's spendable balance. */
    data class Known(val balance: Dash) : IdentityShieldedBalance {
        override fun toString(): String = "Known(<redacted>)"
    }
}

/**
 * [read] as the wallet shows it. Only [ShieldedIdentityBalance.Available] is an amount;
 * [ShieldedIdentityBalance.Unverified] and [ShieldedIdentityBalance.Unavailable] are unknown,
 * never zero, and so is a credit count that does not fit a signed `Long` (the SDK reads a `u64`).
 */
internal fun identityShieldedBalanceOf(read: ShieldedIdentityBalance): IdentityShieldedBalance = when (read) {
    is ShieldedIdentityBalance.Available ->
        if (read.credits >= 0) IdentityShieldedBalance.Known(creditsToDash(read.credits)) else IdentityShieldedBalance.Unknown
    is ShieldedIdentityBalance.Unavailable -> IdentityShieldedBalance.Unknown
    ShieldedIdentityBalance.Unverified -> IdentityShieldedBalance.Unknown
}

/**
 * An identity's prepared shielded address ([ShieldedBalanceService.prepareIdentityShieldedAddress]):
 * the raw 43-byte Orchard [address] of the identity's own account on the SDK wallet
 * [walletIdHex]. Address data: never log it.
 */
class PreparedIdentityShieldedAddress(val walletIdHex: String, address: ByteArray) {
    private val bytes = address.copyOf()

    /** A copy of the raw address. */
    val address: ByteArray get() = bytes.copyOf()

    override fun toString(): String = "PreparedIdentityShieldedAddress(<redacted>)"
}

/**
 * The SDK's review of a shielded payment to a contact's username
 * ([ShieldedBalanceService.reviewShieldedTip]), made on the SDK wallet [walletIdHex] from
 * [source] (the SDK compares the recipient with what is on file for that source): whom the name
 * pays now and whether an earlier payment to it is unresolved ([review]). In memory only.
 * Recipient data: never log it.
 */
class ContactTipReview(val walletIdHex: String, val review: ShieldedTipReview, val source: ShieldedPaySource) {
    override fun toString(): String = "ContactTipReview($source, unresolved=${review.unresolved})"
}
