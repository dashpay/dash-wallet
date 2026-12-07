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

import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.SendBalance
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
 * (null) or not a finite, non-negative amount of whole duffs. Callers pass a [total] only when it
 * is an upper bound of what the send can spend ([totalIsUpperBound]), null otherwise.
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

/**
 * Whether the confirm sheet's total for a [source] → [destinationKind] send ([isMax], its [fee])
 * is an UPPER BOUND of what the send can take from the balance, so the biometric limit may be
 * checked against it ([spendRequiresPin]). Biometrics are allowed only then; a total that the
 * send can exceed requires the PIN.
 *
 * - An exact fee ([FeeEstimate.exact]): the total is what leaves.
 * - Core source, every destination: the fee is a reserve the send never exceeds.
 *   - Core → Core typed: [de.schildbach.wallet.service.platform.sdk.coreTypedPaymentFeeDuffs],
 *     the fee of spending every payable coin with change (the engine's size estimate for every
 *     input and two outputs), shown only while it is at most the send-all reserve.
 *   - Core → Core Max: the total is the confirmed amount itself; the recipient receives it minus
 *     the reserve, which the send pays out of it.
 *   - Core → Shielded / Platform / Identity: the asset lock's L1 fee is bounded by
 *     [de.schildbach.wallet.ui.shielded.assetLockMaxFeeReserve] (twice the size of a lock
 *     spending every UTXO), and the lock adds only the shield pool fee or the Platform margin,
 *     both part of the shown fee.
 * - Shielded, Platform and Identity sources: the fee is a minimum or an approximation (the
 *   Shielded fee is the single-note figure and grows with the notes spent; Platform and Identity
 *   fees are metered by Rust at execution), so the send can exceed the total: never.
 * - An unknown fee: never.
 */
internal fun totalIsUpperBound(
    source: SendBalance,
    destinationKind: SendBalance,
    isMax: Boolean,
    fee: FeeEstimate?
): Boolean {
    if (source == SendBalance.CORE && destinationKind == SendBalance.CORE && isMax) return fee != null
    if (fee == null) return false
    if (fee.exact) return true
    return when (source) {
        SendBalance.CORE -> when (destinationKind) {
            SendBalance.CORE, SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY -> true
        }
        SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY -> false
    }
}
