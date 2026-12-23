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

import org.dash.wallet.features.exploredash.ui.dashspend.DenominationIncrease
import org.dash.wallet.features.exploredash.ui.dashspend.denominationIncrease
import org.dash.wallet.features.exploredash.ui.dashspend.withinOrderLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "+" rule of the purchase screen's denomination rows, and the limits checked on Continue. */
class DenominationStepperTest {
    // Mock Number on staging: $50 is listed with stock 0
    private val stock = mapOf(10.0 to 3, 25.0 to 2, 50.0 to 0, 100.0 to 3)

    private fun increase(
        denomination: Double,
        quantities: Map<Double, Int>,
        maxCardsPerOrder: Int?,
        allowMultipleDenominations: Boolean = false,
        stock: Map<Double, Int> = this.stock
    ) = denominationIncrease(
        denomination = denomination,
        quantity = quantities[denomination] ?: 0,
        stock = stock[denomination],
        allowMultipleDenominations = allowMultipleDenominations,
        quantities = quantities,
        maxCardsPerOrder = maxCardsPerOrder
    )

    @Test
    fun `a sold-out denomination cannot be chosen`() {
        assertEquals(DenominationIncrease.STOCK_LIMIT, increase(50.0, emptyMap(), maxCardsPerOrder = 1))
        assertEquals(DenominationIncrease.STOCK_LIMIT, increase(50.0, emptyMap(), maxCardsPerOrder = null))
    }

    @Test
    fun `CardsRelay takes one card per order`() {
        assertEquals(DenominationIncrease.ALLOWED, increase(10.0, emptyMap(), maxCardsPerOrder = 1))
        // a second card of the same amount: the one-card message, not "only 3 cards available"
        assertEquals(DenominationIncrease.CARD_LIMIT, increase(10.0, mapOf(10.0 to 1), maxCardsPerOrder = 1))
        // nor a second amount
        assertEquals(
            DenominationIncrease.OTHER_AMOUNT_CHOSEN,
            increase(25.0, mapOf(10.0 to 1), maxCardsPerOrder = 1)
        )
    }

    @Test
    fun `without a card limit the stock limits each amount, as for CTX and PiggyCards`() {
        assertEquals(DenominationIncrease.ALLOWED, increase(25.0, mapOf(25.0 to 1), maxCardsPerOrder = null))
        assertEquals(DenominationIncrease.STOCK_LIMIT, increase(25.0, mapOf(25.0 to 2), maxCardsPerOrder = null))
        assertEquals(
            DenominationIncrease.OTHER_AMOUNT_CHOSEN,
            increase(25.0, mapOf(10.0 to 1), maxCardsPerOrder = null)
        )
        // no stock given: no limit but the order total, which must stay under $2,500 as Continue requires
        assertEquals(
            DenominationIncrease.ALLOWED,
            increase(100.0, mapOf(100.0 to 23), maxCardsPerOrder = null, stock = emptyMap())
        )
        assertEquals(
            DenominationIncrease.ORDER_TOTAL_LIMIT,
            increase(100.0, mapOf(100.0 to 24), maxCardsPerOrder = null, stock = emptyMap())
        )
    }

    @Test
    fun `flexible multiple amounts can be combined when the provider allows it`() {
        assertEquals(
            DenominationIncrease.ALLOWED,
            increase(25.0, mapOf(10.0 to 1), maxCardsPerOrder = null, allowMultipleDenominations = true)
        )
    }

    @Test
    fun `continue needs every amount within stock and the card limit`() {
        assertTrue(withinOrderLimits(mapOf(10.0 to 1), stock, maxCardsPerOrder = 1))
        assertFalse(withinOrderLimits(mapOf(10.0 to 2), stock, maxCardsPerOrder = 1))
        assertFalse(withinOrderLimits(mapOf(50.0 to 1), stock, maxCardsPerOrder = 1))
        // CTX and PiggyCards: only the stock
        assertTrue(withinOrderLimits(mapOf(10.0 to 3), stock, maxCardsPerOrder = null))
        assertFalse(withinOrderLimits(mapOf(25.0 to 3), stock, maxCardsPerOrder = null))
        assertTrue(withinOrderLimits(mapOf(20.0 to 4), emptyMap(), maxCardsPerOrder = null))
    }
}
