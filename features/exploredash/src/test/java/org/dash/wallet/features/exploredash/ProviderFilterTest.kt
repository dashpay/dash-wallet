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

import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.ui.explore.ProviderFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFilterTest {
    private val ctx = GiftCardProviderType.CTX.name
    private val piggy = GiftCardProviderType.PiggyCards.name
    private val cardsRelay = GiftCardProviderType.CardsRelay.name
    private val offered = listOf(ctx, piggy, cardsRelay)

    @Test
    fun everyProvider_isTheEmptyFilter() {
        assertEquals("", ProviderFilter.of(offered, offered))
        assertEquals("", ProviderFilter.of(offered.reversed(), offered))
    }

    @Test
    fun anySubset_isHeldInTheOfferedOrder() {
        assertEquals("CTX,CardsRelay", ProviderFilter.of(listOf(cardsRelay, ctx), offered))
        assertEquals("CardsRelay", ProviderFilter.of(listOf(cardsRelay), offered))
        assertEquals("CTX,PiggyCards", ProviderFilter.of(listOf(piggy, ctx), offered))
        assertEquals("PiggyCards,CardsRelay", ProviderFilter.of(listOf(piggy, cardsRelay), offered))
    }

    @Test
    fun noProvider_isTheEmptyFilter() {
        assertEquals("", ProviderFilter.of(emptyList(), offered))
    }

    @Test
    fun parse_readsEveryFormerValue() {
        assertEquals(emptySet<String>(), ProviderFilter.parse(""))
        assertEquals(setOf(ctx), ProviderFilter.parse("CTX"))
        assertEquals(setOf(piggy), ProviderFilter.parse("PiggyCards"))
        assertEquals(setOf(ctx, cardsRelay), ProviderFilter.parse("CTX, CardsRelay,"))
    }

    @Test
    fun roundTrip_keepsTheSelection() {
        listOf(listOf(ctx), listOf(cardsRelay), listOf(ctx, cardsRelay), listOf(piggy, cardsRelay)).forEach {
            assertEquals(it.toSet(), ProviderFilter.parse(ProviderFilter.of(it, offered)))
        }
    }

    @Test
    fun isSelected_checksEveryOptionForTheEmptyFilter() {
        offered.forEach { assertTrue(ProviderFilter.isSelected("", it)) }
        assertTrue(ProviderFilter.isSelected("CTX,CardsRelay", cardsRelay))
        assertTrue(ProviderFilter.isSelected("CTX,CardsRelay", ctx))
        assertFalse(ProviderFilter.isSelected("CTX,CardsRelay", piggy))
    }
}
