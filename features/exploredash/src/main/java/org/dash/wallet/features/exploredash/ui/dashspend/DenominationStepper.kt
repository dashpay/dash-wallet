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

package org.dash.wallet.features.exploredash.ui.dashspend

/** The largest order total, in USD, the purchase screen lets the user build from card amounts. */
const val MAX_ORDER_TOTAL_USD = 2500.0

/** What pressing "+" on a denomination row of the purchase screen does. */
enum class DenominationIncrease {
    /** One more card of this amount is added. */
    ALLOWED,

    /** Another amount is already chosen and the provider takes one amount per order. */
    OTHER_AMOUNT_CHOSEN,

    /** The provider's stock for this amount is used up (0 means sold out). */
    STOCK_LIMIT,

    /** The order already holds as many cards as the provider takes per order. */
    CARD_LIMIT,

    /** One more card would take the order above [MAX_ORDER_TOTAL_USD]. */
    ORDER_TOTAL_LIMIT
}

/**
 * Whether one more card of [denomination] can be added to the order.
 *
 * @param quantity cards of this amount already chosen
 * @param stock how many of this amount one order may buy, or null when the provider gives no limit
 * @param allowMultipleDenominations false where one order takes one amount (fixed-value cards)
 * @param quantities every amount chosen so far, to its number of cards
 * @param maxCardsPerOrder how many cards one order may hold, or null for no limit (CardsRelay: 1)
 */
fun denominationIncrease(
    denomination: Double,
    quantity: Int,
    stock: Int?,
    allowMultipleDenominations: Boolean,
    quantities: Map<Double, Int>,
    maxCardsPerOrder: Int?
): DenominationIncrease {
    val otherAmountChosen = quantities.any { (amount, count) -> amount != denomination && count > 0 }
    val cardCount = quantities.values.sum()
    val total = quantities.entries.sumOf { (amount, count) -> amount * count }
    return when {
        !allowMultipleDenominations && otherAmountChosen -> DenominationIncrease.OTHER_AMOUNT_CHOSEN
        // before the stock: with one card per order, "only 1 card available" would mislead
        maxCardsPerOrder != null && cardCount >= maxCardsPerOrder -> DenominationIncrease.CARD_LIMIT
        stock != null && quantity >= stock -> DenominationIncrease.STOCK_LIMIT
        // Continue needs a total under the limit, so "+" must not reach it either
        total + denomination >= MAX_ORDER_TOTAL_USD -> DenominationIncrease.ORDER_TOTAL_LIMIT
        else -> DenominationIncrease.ALLOWED
    }
}

/**
 * Whether the chosen cards fit the provider's limits: every amount within its stock, and no more
 * cards than [maxCardsPerOrder]. The "+" buttons already stop at these limits; this guards a
 * selection made before the live merchant details arrived.
 */
fun withinOrderLimits(
    quantities: Map<Double, Int>,
    stock: Map<Double, Int>,
    maxCardsPerOrder: Int?
): Boolean {
    val withinStock = quantities.all { (amount, count) -> stock[amount]?.let { count <= it } ?: true }
    val withinCardLimit = maxCardsPerOrder == null || quantities.values.sum() <= maxCardsPerOrder
    return withinStock && withinCardLimit
}
