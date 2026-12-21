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

import android.content.Context
import androidx.annotation.DrawableRes
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.utils.SavingsFormatting

/**
 * The gift card provider rows of a merchant's details screen ("Select gift card provider").
 */
object GiftCardProviderOptions {
    /** The order of the rows, as in the design: CTX, then PiggyCards, then CardsRelay. */
    private val displayOrder = listOf(
        GiftCardProviderType.CTX.name,
        GiftCardProviderType.PiggyCards.name,
        GiftCardProviderType.CardsRelay.name
    )

    /**
     * The rows in [displayOrder]; a provider the wallet doesn't know comes last, in the order given.
     *
     * The explore sync keeps one entry per provider and merchant (for CardsRelay, the faster delivery, and the range
     * entry on a tie), so each provider has one row. The list's discount and filters and checkout's lookup
     * (GiftCardProviderDao.getProviderByMerchantId) rely on the same guarantee.
     */
    fun forDetails(providers: List<GiftCardProvider>): List<GiftCardProvider> {
        return providers.sortedBy { rank(it.provider) }
    }

    /** The row selected when the details open: the first one that can be bought from, else the first one. */
    fun defaultSelection(providers: List<GiftCardProvider>): GiftCardProvider? {
        val rows = forDetails(providers)
        return rows.firstOrNull { it.active } ?: rows.firstOrNull()
    }

    /**
     * The row to select after the open merchant's rows change (its details refresh): the user's choice
     * [currentProvider] while it can still be bought from, else [defaultSelection].
     */
    fun keepOrDefault(currentProvider: String, providers: List<GiftCardProvider>): GiftCardProvider? {
        return providers.firstOrNull { it.provider == currentProvider && it.active } ?: defaultSelection(providers)
    }

    @DrawableRes
    fun smallLogo(providerName: String): Int? {
        return when (providerName) {
            GiftCardProviderType.CTX.name -> R.drawable.ic_ctx_logo_small
            GiftCardProviderType.PiggyCards.name -> R.drawable.ic_piggy_cards_small
            GiftCardProviderType.CardsRelay.name -> R.drawable.ic_cardsrelay_small
            else -> null
        }
    }

    /**
     * The savings of [provider] as the row shows it. Savings are signed basis points, net of fees (250 = 2.5%):
     * a discount reads "-2.5%", a premium card (negative savings, priced above face value) reads "fee 2.5%",
     * as in the merchant list.
     */
    fun savingsText(context: Context, provider: GiftCardProvider): String {
        return SavingsFormatting.format(
            context = context,
            percent = provider.savingsPercentage.toDouble() / 100,
            decimals = 2,
            discountPrefix = "-"
        )
    }

    private fun rank(providerName: String): Int {
        val index = displayOrder.indexOf(providerName)
        return if (index >= 0) index else displayOrder.size
    }
}
