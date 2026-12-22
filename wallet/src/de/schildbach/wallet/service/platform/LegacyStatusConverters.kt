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

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.database.entity.IdentityStatus
import de.schildbach.wallet.database.entity.UsernameRequestStatus
import de.schildbach.wallet.database.entity.UsernameStatus
import org.dashj.platform.dashpay.IdentityStatus as LegacyIdentityStatus
import org.dashj.platform.dashpay.UsernameRequestStatus as LegacyUsernameRequestStatus
import org.dashj.platform.dashpay.UsernameStatus as LegacyUsernameStatus

/*
 * Conversions between the wallet-owned status enums and the legacy `org.dashj.platform.dashpay`
 * ones, for the places that still read or fill a legacy `BlockchainIdentity`. Each mapping names
 * every constant, so it does not depend on either enum's order and stops compiling if the legacy
 * library gains a constant. This file goes away with the legacy `BlockchainIdentity`.
 */

/** The wallet-owned state for a legacy identity status. */
fun LegacyIdentityStatus.toWallet(): IdentityStatus = when (this) {
    LegacyIdentityStatus.UNKNOWN -> IdentityStatus.UNKNOWN
    LegacyIdentityStatus.REGISTERING -> IdentityStatus.REGISTERING
    LegacyIdentityStatus.REGISTERED -> IdentityStatus.REGISTERED
    LegacyIdentityStatus.NOT_REGISTERED -> IdentityStatus.NOT_REGISTERED
    LegacyIdentityStatus.RETRY -> IdentityStatus.RETRY
}

/** The legacy identity status for a wallet-owned state. */
fun IdentityStatus.toLegacy(): LegacyIdentityStatus = when (this) {
    IdentityStatus.UNKNOWN -> LegacyIdentityStatus.UNKNOWN
    IdentityStatus.REGISTERING -> LegacyIdentityStatus.REGISTERING
    IdentityStatus.REGISTERED -> LegacyIdentityStatus.REGISTERED
    IdentityStatus.NOT_REGISTERED -> LegacyIdentityStatus.NOT_REGISTERED
    IdentityStatus.RETRY -> LegacyIdentityStatus.RETRY
}

/** The wallet-owned state for a legacy username status. */
fun LegacyUsernameStatus.toWallet(): UsernameStatus = when (this) {
    LegacyUsernameStatus.NOT_PRESENT -> UsernameStatus.NOT_PRESENT
    LegacyUsernameStatus.INITIAL -> UsernameStatus.INITIAL
    LegacyUsernameStatus.PREORDER_REGISTRATION_PENDING -> UsernameStatus.PREORDER_REGISTRATION_PENDING
    LegacyUsernameStatus.PREORDERED -> UsernameStatus.PREORDERED
    LegacyUsernameStatus.REGISTRATION_PENDING -> UsernameStatus.REGISTRATION_PENDING
    LegacyUsernameStatus.CONFIRMED -> UsernameStatus.CONFIRMED
    LegacyUsernameStatus.TAKEN_ON_NETWORK -> UsernameStatus.TAKEN_ON_NETWORK
    LegacyUsernameStatus.VOTING_PERIOD -> UsernameStatus.VOTING_PERIOD
    LegacyUsernameStatus.LOCKED -> UsernameStatus.LOCKED
}

/** The legacy username status for a wallet-owned state. */
fun UsernameStatus.toLegacy(): LegacyUsernameStatus = when (this) {
    UsernameStatus.NOT_PRESENT -> LegacyUsernameStatus.NOT_PRESENT
    UsernameStatus.INITIAL -> LegacyUsernameStatus.INITIAL
    UsernameStatus.PREORDER_REGISTRATION_PENDING -> LegacyUsernameStatus.PREORDER_REGISTRATION_PENDING
    UsernameStatus.PREORDERED -> LegacyUsernameStatus.PREORDERED
    UsernameStatus.REGISTRATION_PENDING -> LegacyUsernameStatus.REGISTRATION_PENDING
    UsernameStatus.CONFIRMED -> LegacyUsernameStatus.CONFIRMED
    UsernameStatus.TAKEN_ON_NETWORK -> LegacyUsernameStatus.TAKEN_ON_NETWORK
    UsernameStatus.VOTING_PERIOD -> LegacyUsernameStatus.VOTING_PERIOD
    UsernameStatus.LOCKED -> LegacyUsernameStatus.LOCKED
}

/** The wallet-owned state for a legacy username request status. */
fun LegacyUsernameRequestStatus.toWallet(): UsernameRequestStatus = when (this) {
    LegacyUsernameRequestStatus.NONE -> UsernameRequestStatus.NONE
    LegacyUsernameRequestStatus.SUBMITTING -> UsernameRequestStatus.SUBMITTING
    LegacyUsernameRequestStatus.SUBMITTED -> UsernameRequestStatus.SUBMITTED
    LegacyUsernameRequestStatus.VOTING -> UsernameRequestStatus.VOTING
    LegacyUsernameRequestStatus.APPROVED -> UsernameRequestStatus.APPROVED
    LegacyUsernameRequestStatus.LOST_VOTE -> UsernameRequestStatus.LOST_VOTE
    LegacyUsernameRequestStatus.LOCKED -> UsernameRequestStatus.LOCKED
}

/** The legacy username request status for a wallet-owned state. */
fun UsernameRequestStatus.toLegacy(): LegacyUsernameRequestStatus = when (this) {
    UsernameRequestStatus.NONE -> LegacyUsernameRequestStatus.NONE
    UsernameRequestStatus.SUBMITTING -> LegacyUsernameRequestStatus.SUBMITTING
    UsernameRequestStatus.SUBMITTED -> LegacyUsernameRequestStatus.SUBMITTED
    UsernameRequestStatus.VOTING -> LegacyUsernameRequestStatus.VOTING
    UsernameRequestStatus.APPROVED -> LegacyUsernameRequestStatus.APPROVED
    UsernameRequestStatus.LOST_VOTE -> LegacyUsernameRequestStatus.LOST_VOTE
    UsernameRequestStatus.LOCKED -> LegacyUsernameRequestStatus.LOCKED
}
