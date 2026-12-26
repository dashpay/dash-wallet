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

package org.dash.wallet.features.exploredash

import org.dash.wallet.features.exploredash.utils.SavingsFormatting
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavingsFormattingTest {
    @Test
    fun onlyACostAboveTheCardsValue_isAFee() {
        assertTrue(SavingsFormatting.isFee(-9.2))
        assertFalse(SavingsFormatting.isFee(2.5))
        assertFalse(SavingsFormatting.isFee(0.0))
    }

    @Test
    fun aFeeThatRoundsToZero_isNotAFee() {
        // 1 - 0.1 * 3 / 0.3 in floating point is a hair below zero
        assertFalse(SavingsFormatting.isFee((1.0 - 0.1 * 3 / 0.3) * 100))
        assertFalse(SavingsFormatting.isFee(-0.004))
        assertTrue(SavingsFormatting.isFee(-0.01))
    }
}
