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

package org.dash.wallet.common.ui.enter_amount

import androidx.compose.ui.unit.dp
import org.dash.wallet.common.ui.components.Size
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The keypad's keys follow the height the page gets: Figma's 50 dp where the page has the room the
 * design assumes, down to 40 dp on a short page, so the panel stays near
 * [NUMERIC_KEYPAD_PAGE_SHARE] of the page.
 */
class NumericKeyHeightTest {
    /** An amount page with a primary button, as AmountEntryPage lays it out. */
    private val withButton = numericKeypadChromeHeight(bottomSlotHeight = 20.dp + Size.Large.minHeight)

    @Test
    fun `the panel besides its keys matches the design`() {
        // 20 top + 16 bottom + 3 × 10 row gaps + 20 gap + 48 button.
        assertEquals(134.dp, withButton)
        assertEquals(66.dp, numericKeypadChromeHeight(bottomSlotHeight = 0.dp))
    }

    @Test
    fun `a page with the design's room keeps 50 dp keys`() {
        // 912 dp screen − status bar, home indicator and the payments header.
        assertEquals(NUMERIC_KEY_HEIGHT, numericKeyHeightFor(754.dp, withButton))
        assertEquals(NUMERIC_KEY_HEIGHT, numericKeyHeightFor(1200.dp, withButton))
    }

    @Test
    fun `a short page gets smaller keys, never under 40 dp`() {
        // 780 dp screen with a 3-button navigation bar under the payments header.
        assertEquals(NUMERIC_KEY_MIN_HEIGHT, numericKeyHeightFor(598.dp, withButton))
        assertEquals(NUMERIC_KEY_MIN_HEIGHT, numericKeyHeightFor(300.dp, withButton))
        // In between: (680 × 0.45 − 134) / 4 = 43 dp.
        assertEquals(43.dp.value, numericKeyHeightFor(680.dp, withButton).value, 0.01f)
    }
}
