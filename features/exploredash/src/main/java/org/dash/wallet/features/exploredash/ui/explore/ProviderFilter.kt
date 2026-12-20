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

/**
 * The gift card provider filter of the merchant list ([FilterOptions.provider]): the provider
 * names the user selected, comma separated, for example "CTX,CardsRelay". Empty means every
 * provider. `MerchantDao` matches each name against `gift_card_providers.provider`.
 */
object ProviderFilter {
    /** The providers [filter] selects; empty when it selects every provider. */
    fun parse(filter: String): Set<String> = filter.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

    /**
     * The filter for the [selected] providers out of the [offered] ones. Selecting every offered
     * provider gives the empty filter, so providers added to the data later stay visible.
     * Selecting none also gives the empty filter: the caller then filters on Dash payment instead.
     */
    fun of(selected: Collection<String>, offered: Collection<String>): String {
        val chosen = offered.filter { it in selected }
        return if (chosen.size == offered.size) "" else chosen.joinToString(",")
    }

    /** Whether [provider]'s option starts checked for [filter]. */
    fun isSelected(filter: String, provider: String): Boolean {
        val providers = parse(filter)
        return providers.isEmpty() || provider in providers
    }
}
