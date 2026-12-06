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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TxFilterUiState]: the Home filter's multi-select rules (dashwallet-ios `TransactionFilterDialog` parity). */
class TxFilterUiStateTest {
    private val gated = TxFilterGates(hasRewards = true, hasMasternode = true)

    @Test
    fun initialState_isEverythingSelected_unfiltered() {
        val state = TxFilterUiState()
        assertTrue(state.allSelected)
        assertEquals(0, state.queryMask)
        assertEquals(TxFilterCategory.ALL, state.selected)
    }

    @Test
    fun offered_hidesRewardsAndMasternodeUntilGatedIn_inSheetOrder() {
        assertEquals(
            listOf(
                TxFilterCategory.SENT, TxFilterCategory.RECEIVED, TxFilterCategory.GIFT_CARD,
                TxFilterCategory.SHIELDED_SENT, TxFilterCategory.SHIELDED_RECEIVED
            ),
            TxFilterUiState().offered
        )
        assertEquals(TxFilterCategory.entries.toList(), TxFilterUiState(gates = gated).offered)
        assertEquals(
            TxFilterCategory.MASTERNODE,
            TxFilterUiState(gates = TxFilterGates(hasMasternode = true)).offered[2]
        )
    }

    @Test
    fun everyOfferedSelected_isTheFastPath_evenWithoutTheUnofferedOnes() {
        val state = TxFilterUiState(
            selected = TxFilterCategory.ALL - TxFilterCategory.REWARDS - TxFilterCategory.MASTERNODE
        )
        assertTrue(state.allSelected)
        assertEquals("no filtering: rows without any category show", 0, state.queryMask)
        // Once Rewards is offered the same selection is no longer "All".
        val gatedIn = state.copy(gates = TxFilterGates(hasRewards = true))
        assertFalse(gatedIn.allSelected)
        assertEquals(
            TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_RECEIVED or TxDisplayCacheEntry.FLAG_GIFT_CARD or
                TxDisplayCacheEntry.FLAG_SHIELDED_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED,
            gatedIn.queryMask
        )
    }

    @Test
    fun only_selectsThatCategoryAlone_andTheMaskIsItsBit() {
        for (category in TxFilterCategory.entries) {
            val state = TxFilterUiState(gates = gated).withOnly(category)
            assertEquals(setOf(category), state.selected)
            assertEquals(category.flag, state.queryMask)
            assertFalse(state.allSelected)
        }
    }

    @Test
    fun toggle_addsAndRemoves_butNeverTheLastCheckedOfferedBox() {
        val sent = TxFilterUiState().withOnly(TxFilterCategory.SENT)
        val both = sent.withToggled(TxFilterCategory.SHIELDED_RECEIVED)
        assertEquals(setOf(TxFilterCategory.SENT, TxFilterCategory.SHIELDED_RECEIVED), both.selected)
        assertEquals(TxDisplayCacheEntry.FLAG_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, both.queryMask)
        assertEquals(sent, both.withToggled(TxFilterCategory.SHIELDED_RECEIVED))
        assertSame("the last checked box stays checked", sent, sent.withToggled(TxFilterCategory.SENT))
        // An unoffered category left selected does not count as a checked box.
        val withHidden = TxFilterUiState(selected = setOf(TxFilterCategory.SENT, TxFilterCategory.REWARDS))
        assertSame(withHidden, withHidden.withToggled(TxFilterCategory.SENT))
    }

    @Test
    fun all_checksEveryBox_theGatedOnesToo() {
        val state = TxFilterUiState(gates = gated).withOnly(TxFilterCategory.GIFT_CARD).withAll()
        assertEquals(TxFilterCategory.ALL, state.selected)
        assertTrue(state.allSelected)
        assertEquals(0, state.queryMask)
    }

    @Test
    fun uncheckingOneBoxOfAll_filtersByTheRest() {
        val state = TxFilterUiState().withToggled(TxFilterCategory.SENT)
        assertFalse(state.allSelected)
        assertEquals(
            TxDisplayCacheEntry.FLAG_RECEIVED or TxDisplayCacheEntry.FLAG_REWARDS or TxDisplayCacheEntry.FLAG_MASTERNODE or
                TxDisplayCacheEntry.FLAG_GIFT_CARD or TxDisplayCacheEntry.FLAG_SHIELDED_SENT or
                TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED,
            state.queryMask
        )
        assertEquals(4, state.selectedOffered.size)
    }

    @Test
    fun categoryFlags_areDistinctBits_andCoinJoinIsNoCategory() {
        val flags = TxFilterCategory.entries.map { it.flag }
        assertEquals(flags.size, flags.toSet().size)
        assertEquals(listOf(1, 2, 16, 32, 4, 64, 128), flags)
        assertTrue(flags.none { it == TxDisplayCacheEntry.FLAG_COINJOIN })
        assertEquals(8, TxDisplayCacheEntry.FLAG_COINJOIN)
    }

    @Test
    fun gateClosingOnTheOnlySelectedCategory_fallsBackToAll() {
        val onlyRewards = TxFilterUiState(gates = TxFilterGates(hasRewards = true)).withOnly(TxFilterCategory.REWARDS)
        val after = onlyRewards.withGates(TxFilterGates(hasRewards = false))
        assertTrue(after.allSelected)
        assertEquals(TxFilterCategory.ALL, after.selected)
        assertEquals(0, after.queryMask)
        assertEquals(TxFilterGates(), after.gates)
    }

    @Test
    fun gateClosing_keepsTheSelectionWhileAnOfferedCategoryRemains() {
        val rewardsAndSent = TxFilterUiState(gates = TxFilterGates(hasRewards = true))
            .withOnly(TxFilterCategory.REWARDS)
            .withToggled(TxFilterCategory.SENT)
        val after = rewardsAndSent.withGates(TxFilterGates(hasRewards = false))
        assertEquals(setOf(TxFilterCategory.REWARDS, TxFilterCategory.SENT), after.selected)
        assertEquals(listOf(TxFilterCategory.SENT), after.selectedOffered)
        assertFalse(after.allSelected)
        // A gate opening keeps the selection as it is.
        val opened = TxFilterUiState().withOnly(TxFilterCategory.SENT).withGates(TxFilterGates(hasMasternode = true))
        assertEquals(setOf(TxFilterCategory.SENT), opened.selected)
    }
}
