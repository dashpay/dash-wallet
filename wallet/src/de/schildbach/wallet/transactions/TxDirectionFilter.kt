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

import androidx.annotation.Keep
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionBag
import de.schildbach.wallet.transactions.WalletTransactionFilter

/**
 * The old single-choice Home filter, kept ONLY so a saved activity state written by an
 * earlier version can still be unparcelled: that version stored a value of this enum in
 * MainViewModel's SavedStateHandle (key "tx_direction"), and a restored bundle needs the
 * class to exist or it fails with a BadParcelableException before Home opens. Never
 * written; MainViewModel drops the stale key on start. Package, name and constant order
 * must stay as they were. The filter is now [TxFilterCategory] / [TxFilterUiState].
 *
 * [Keep]: no code references it any more, so R8 would strip it from a release build
 * and the restore would fail exactly as if it had been deleted. `@Keep` classes are kept
 * whole and unrenamed (`-keep @androidx.annotation.Keep class * {*;}`), the class name and
 * the constants a saved enum is restored by included: the rule ships with the androidx
 * annotation library (`META-INF/proguard/androidx-annotations.pro`), which R8 applies to
 * every release build, on top of the build's `proguard-android.txt` defaults.
 */
@Keep
@Deprecated("Kept only to read a saved state written by an earlier version; use TxFilterCategory")
enum class TxFilterType {
    RECEIVED, SENT, ALL, GIFT_CARD
}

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