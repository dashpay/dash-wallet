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
package org.dash.wallet.common.data

import org.dash.wallet.common.data.entity.AddressMetadata
import org.dash.wallet.common.transactions.TxInfo

/**
 * The address marks of the wallet (a deposit address of an exchange marked Transfer Out, a
 * receive address given to an exchange marked Transfer In, a swap's addresses), which set the
 * default tax category of a transaction that spends from or pays to a marked address.
 */
class AddressMarks(marks: Collection<AddressMetadata>) {
    private val senders = marks.filter { it.isInput }.associateBy { it.address }
    private val recipients = marks.filterNot { it.isInput }.associateBy { it.address }

    val isEmpty: Boolean get() = senders.isEmpty() && recipients.isEmpty()

    /**
     * The first mark of a transaction: its spent inputs' addresses as senders, then its
     * outputs' addresses as recipients. [inputAddresses] is read only when a sender mark
     * exists: for an SDK transaction it decodes each spent output's transaction.
     */
    fun markOf(inputAddresses: () -> List<String?>, outputAddresses: () -> List<String?>): AddressMetadata? {
        if (senders.isNotEmpty()) {
            inputAddresses().firstNotNullOfOrNull { address -> address?.let(senders::get) }?.let { return it }
        }
        if (recipients.isEmpty()) return null
        return outputAddresses().firstNotNullOfOrNull { address -> address?.let(recipients::get) }
    }

    fun markOf(tx: TxInfo): AddressMetadata? =
        markOf({ tx.inputs.map { it.connectedAddress } }, { tx.outputs.map { it.address } })
}
