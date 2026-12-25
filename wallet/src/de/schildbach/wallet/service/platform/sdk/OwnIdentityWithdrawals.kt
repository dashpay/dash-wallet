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

/** What a Core transaction pays to one address. */
data class CoreOutput(val address: String, val duffs: Long)

/**
 * The payout of one signed withdrawal to an address of this wallet. Platform does not say which transaction
 * pays it out. The Core fee is taken from the amount or not, depending on the protocol version.
 */
data class OwnWithdrawal(val address: String, val duffs: Long, val maxCoreFee: Long) {
    fun isPaidBy(output: CoreOutput): Boolean =
        output.address == address && output.duffs in (duffs - maxCoreFee)..duffs
}

/** The signed withdrawals to this wallet, so that their payouts are not shown as payments received. */
interface OwnIdentityWithdrawals {
    suspend fun add(withdrawal: OwnWithdrawal)
    suspend fun isAnyPaidBy(outputs: Collection<CoreOutput>): Boolean
}
