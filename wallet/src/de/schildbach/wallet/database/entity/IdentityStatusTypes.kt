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

package de.schildbach.wallet.database.entity

/*
 * The registration states the wallet stores for its DashPay identity and usernames.
 *
 * They are wallet-owned copies of the `org.dashj.platform.dashpay` enums of the same names, so
 * that the stored record, its converters and the screens that read it do not depend on the legacy
 * library. Stored values written by earlier versions must keep reading back as the same state:
 * the identity record stores each constant by NAME, and the Room converters store its position.
 * So a constant is never renamed, removed or reordered, and a new one is added at the end.
 */

/** Whether the wallet's identity is registered on Platform. */
enum class IdentityStatus {
    UNKNOWN,
    REGISTERING,
    REGISTERED,
    NOT_REGISTERED,
    RETRY
}

/** How far the registration of one username has got. [value] is the stored code. */
enum class UsernameStatus(val value: Int) {
    NOT_PRESENT(0),
    INITIAL(1),
    PREORDER_REGISTRATION_PENDING(2),
    PREORDERED(3),
    REGISTRATION_PENDING(4),
    CONFIRMED(5),
    TAKEN_ON_NETWORK(6),
    VOTING_PERIOD(7),
    LOCKED(8)
}

/** Where a contested username request stands in masternode voting. */
enum class UsernameRequestStatus {
    NONE,
    SUBMITTING,
    SUBMITTED,
    VOTING,
    APPROVED,
    LOST_VOTE,
    LOCKED
}
