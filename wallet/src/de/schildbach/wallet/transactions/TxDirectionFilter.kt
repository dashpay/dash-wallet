/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.transactions

import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionBag
import de.schildbach.wallet.transactions.WalletTransactionFilter

/**
 * The direction a dashj transaction is matched on by [TxDirectionFilter]: the
 * per-transaction sent/received test the dashj-era display-cache writer uses for the
 * row's [de.schildbach.wallet.database.entity.TxDisplayCacheEntry.FLAG_SENT] /
 * [de.schildbach.wallet.database.entity.TxDisplayCacheEntry.FLAG_RECEIVED] bits. The
 * Home filter itself is the category set of [TxFilterCategory].
 */
enum class TxDirection {
    RECEIVED, SENT, ALL
}

class TxDirectionFilter(
    val direction: TxDirection,
    private val bag: TransactionBag
): WalletTransactionFilter {
    override fun matches(tx: Transaction): Boolean {
        if (direction == TxDirection.ALL) {
            return true
        }

        val isSent = tx.getValue(bag).signum() < 0
        val isInternal = tx.purpose == Transaction.Purpose.KEY_ROTATION

        return !isInternal && ((direction == TxDirection.SENT && isSent) ||
                               (direction == TxDirection.RECEIVED && !isSent))
    }
}