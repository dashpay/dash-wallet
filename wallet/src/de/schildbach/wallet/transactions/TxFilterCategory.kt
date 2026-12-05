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

package de.schildbach.wallet.transactions

import de.schildbach.wallet.database.entity.TxDisplayCacheEntry

/**
 * One selectable category of the Home history filter (dashwallet-ios
 * `TransactionFilterCategory`), with the [TxDisplayCacheEntry.filterFlags] bit that
 * puts a row in it. Declared in the order the filter sheet lists them.
 *
 * The filter is multi-select: a row shows when it belongs to ANY selected category,
 * and a selection covering every OFFERED category means "All", which also shows the
 * rows that fit no category (internal transfers, CoinJoin mixing groups).
 */
enum class TxFilterCategory(val flag: Int) {
    SENT(TxDisplayCacheEntry.FLAG_SENT),
    RECEIVED(TxDisplayCacheEntry.FLAG_RECEIVED),

    /** Offered only while the history holds a coinbase row ([TxFilterGates.hasRewards]). */
    REWARDS(TxDisplayCacheEntry.FLAG_REWARDS),

    /** Offered only while the history holds a masternode special tx ([TxFilterGates.hasMasternode]). */
    MASTERNODE(TxDisplayCacheEntry.FLAG_MASTERNODE),
    GIFT_CARD(TxDisplayCacheEntry.FLAG_GIFT_CARD),
    SHIELDED_SENT(TxDisplayCacheEntry.FLAG_SHIELDED_SENT),
    SHIELDED_RECEIVED(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED);

    /** Whether the sheet offers this category, given the history's [gates]. */
    fun isOffered(gates: TxFilterGates): Boolean = when (this) {
        REWARDS -> gates.hasRewards
        MASTERNODE -> gates.hasMasternode
        else -> true
    }

    companion object {
        /** Every category: the initial selection and the one "All" selects (iOS parity). */
        val ALL: Set<TxFilterCategory> = entries.toSet()
    }
}

/**
 * Whether the history holds any row of the two gated categories, so the filter sheet
 * offers their rows (dashwallet-ios `fetchFilterCategoryGates`). Unknown reads as
 * not offered: a gate only opens on an affirmative read.
 */
data class TxFilterGates(val hasRewards: Boolean = false, val hasMasternode: Boolean = false)

/**
 * The Home history filter's state: the [selected] categories and the [gates] that decide
 * which categories are offered. Kept in the ViewModel only, never persisted: every launch
 * starts with everything selected. Pure; every transition returns a new state.
 */
data class TxFilterUiState(
    val selected: Set<TxFilterCategory> = TxFilterCategory.ALL,
    val gates: TxFilterGates = TxFilterGates()
) {
    /** The categories the sheet lists, in sheet order. */
    val offered: List<TxFilterCategory>
        get() = TxFilterCategory.entries.filter { it.isOffered(gates) }

    /** The selected categories the sheet lists. */
    val selectedOffered: List<TxFilterCategory>
        get() = offered.filter { it in selected }

    /** Every offered category is selected: the "All" row is checked and every row shows. */
    val allSelected: Boolean
        get() = selected.containsAll(offered)

    /**
     * The `filterFlags` mask the history query matches ([de.schildbach.wallet.database.dao.TxDisplayCacheDao.pagingSource]):
     * 0 (no filtering, rows without any flag included) when [allSelected], otherwise the
     * union of the selected categories' bits, a row showing when it shares one.
     */
    val queryMask: Int
        get() = if (allSelected) 0 else selected.fold(0) { mask, category -> mask or category.flag }

    /**
     * New [gates] from the history. The selection is kept while at least one OFFERED
     * category is still in it; when the gate change hid every selected category (e.g.
     * "Only Rewards", then the Rewards gate closed), it falls back to All, so no state
     * shows nothing with no box checked.
     */
    fun withGates(gates: TxFilterGates): TxFilterUiState {
        val updated = copy(gates = gates)
        return if (updated.offered.any { it in selected }) updated else updated.withAll()
    }

    /** "All": every category selected, the gated ones too, so a gate opening later keeps it "All". */
    fun withAll(): TxFilterUiState = copy(selected = TxFilterCategory.ALL)

    /** "Only": [category] alone. */
    fun withOnly(category: TxFilterCategory): TxFilterUiState = copy(selected = setOf(category))

    /**
     * [category]'s checkbox toggled. The last checked offered box cannot be unchecked: the
     * state is returned unchanged rather than leaving a filter that shows nothing.
     */
    fun withToggled(category: TxFilterCategory): TxFilterUiState {
        if (category !in selected) return copy(selected = selected + category)
        val remaining = selected - category
        if (offered.none { it in remaining }) return this
        return copy(selected = remaining)
    }
}
