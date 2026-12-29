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
package org.dash.wallet.features.exploredash.ui.explore

import org.dash.wallet.features.exploredash.data.explore.model.SearchResult

/**
 * The [limit] items of [items] nearest by [distanceTo] (latitude, longitude), nearest first. An item without
 * coordinates can't be on the map, so it is left out before the limit and takes no other item's place.
 */
internal fun nearestWithLocation(
    items: List<SearchResult>,
    limit: Int,
    distanceTo: (Double, Double) -> Double
): List<SearchResult> =
    items.mapNotNull { item ->
        val latitude = item.latitude ?: return@mapNotNull null
        val longitude = item.longitude ?: return@mapNotNull null
        item to distanceTo(latitude, longitude)
    }.sortedBy { it.second }.take(limit).map { it.first }
