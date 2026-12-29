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

import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.ui.explore.nearestWithLocation
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.hypot

class MapItemsTest {
    private fun merchant(id: Int, lat: Double?, lng: Double?) = Merchant().apply {
        this.id = id
        latitude = lat
        longitude = lng
    }

    // like the map's distance: around Sydney, 0,0 is nearer than the stores in the USA
    private fun nearest(items: List<Merchant>, limit: Int) =
        nearestWithLocation(items, limit) { lat, lng -> hypot(lat + 33.9, lng - 151.2) }.map { it.id }

    private val withoutLocation = listOf(merchant(1, null, null), merchant(2, 40.0, null), merchant(3, null, -74.0))

    @Test
    fun merchantsWithoutCoordinates_takeNoStoresPlace() {
        val stores = listOf(merchant(4, 40.7, -74.0), merchant(5, 34.0, -118.2))

        assertEquals(setOf(4, 5), nearest(withoutLocation + stores, 2).toSet())
    }

    @Test
    fun theNearestStores_areKeptInOrder() {
        val stores = listOf(merchant(4, -33.0, 150.0), merchant(5, 40.7, -74.0), merchant(6, -33.8, 151.2))

        assertEquals(listOf(6, 4), nearest(stores, 2))
    }

    @Test
    fun onlyMerchantsWithoutCoordinates_leaveNothingForTheMap() {
        assertEquals(emptyList<Int>(), nearest(withoutLocation, 100))
    }
}
