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

package de.schildbach.wallet.ui.payments

import org.dash.wallet.common.money.Dash
import java.math.BigDecimal

/** Decimal places of a duff in DASH. */
private const val DUFF_DECIMALS = 8

/**
 * Whether a spend of [total] must be authorized with the PIN (biometrics refused): Basic Send's
 * rule (`SendCoinsViewModel.allowBiometric`, `PaymentProtocolFragment`) — biometrics only while
 * what leaves the wallet is BELOW the user's biometric limit ([biometricLimitDash], DASH, the
 * `Configuration.biometricLimit` setting).
 *
 * Fails closed: the PIN is required at or above the limit, when [total] is unknown (a fee that
 * cannot be known before the send may push it over the limit), and when the limit is unreadable
 * (null) or not a finite, non-negative amount of whole duffs.
 */
internal fun spendRequiresPin(total: Dash?, biometricLimitDash: Float?): Boolean {
    if (total == null || biometricLimitDash == null) return true
    val limitDuffs = try {
        BigDecimal(biometricLimitDash.toString()).movePointRight(DUFF_DECIMALS).longValueExact()
    } catch (e: NumberFormatException) {
        return true
    } catch (e: ArithmeticException) {
        return true
    }
    if (limitDuffs < 0) return true
    return total.duffs >= limitDuffs
}

/**
 * [readLimit] (the biometric limit setting), null when it cannot be read: a broken preference
 * must require the PIN ([spendRequiresPin]), never fall back to a default limit.
 */
internal inline fun biometricLimitOrNull(readLimit: () -> Float): Float? = try {
    readLimit()
} catch (e: RuntimeException) {
    null
}
