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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.ui.payments.send.AdvancedScanAction
import de.schildbach.wallet.ui.payments.send.AdvancedSendViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.payments.parsers.AddressNetwork

/** Where a QR scanned from the Home "Scan QR" shortcut goes. */
sealed class HomeScanRoute {
    /** The legacy Home handling: DashConnect, then `StringInputParser` (BIP70, sweep, raw tx, Core address). */
    object Legacy : HomeScanRoute()

    /**
     * A destination of this network (Core, Platform, Shielded, identity), pre-filled. In Basic
     * mode the external send flow refuses a Platform address or identity and says why.
     */
    data class ExternalSend(val input: String) : HomeScanRoute()

    /** An address of another Dash network. */
    object WrongNetwork : HomeScanRoute()

    /** Basic mode: an identity ID, paid through the contact payment flow as Basic mode always did. */
    data class PayToUser(val userId: String) : HomeScanRoute() {
        override fun toString(): String = "PayToUser(<redacted>)"
    }
}

/**
 * Routes a Home scan, in both modes, as the payments Send tab does
 * ([AdvancedSendViewModel.scanActionFor]): in Basic mode ([advancedMode] false, also while the
 * setting is unknown) an identity ID goes to the contact payment flow; plain destinations go
 * to the external send flow, a
 * wrong-network address shows that error, and everything else (DashConnect, BIP70/AnyPay
 * requests, private keys, raw transactions, unrecognised input) keeps the legacy path, which
 * reports its own errors.
 */
fun homeScanRoute(
    input: String,
    advancedMode: Boolean,
    network: AddressNetwork,
    supportsConnect: Boolean,
    isDashConnect: (String) -> Boolean
): HomeScanRoute {
    return when (
        val action = AdvancedSendViewModel.scanActionFor(input, network, supportsConnect, isDashConnect, advancedMode)
    ) {
        is AdvancedScanAction.PayToUser -> HomeScanRoute.PayToUser(action.userId)
        is AdvancedScanAction.ExternalSend -> HomeScanRoute.ExternalSend(action.input)
        is AdvancedScanAction.Error -> if (action.wrongNetwork) HomeScanRoute.WrongNetwork else HomeScanRoute.Legacy
        is AdvancedScanAction.DashConnect, is AdvancedScanAction.PaymentRequest -> HomeScanRoute.Legacy
    }
}

/** How long a Home scan waits for the Advanced mode setting's first read before using the fallback. */
internal const val ADVANCED_MODE_READ_TIMEOUT_MS = 2_000L

/**
 * The Advanced mode setting for routing a Home scan: the first value [setting] emits, not a
 * cached state that may still hold its initial `false`.
 *
 * A scan result is delivered as MainActivity resumes. When Android destroyed MainActivity
 * behind the camera, that resume is a new activity with a new MainViewModel whose
 * `advancedMode` has not read the setting yet. An identity ID scanned in Advanced mode would
 * then go to Basic mode's contact payment flow, not to External Send (12.1.0 feedback showed
 * the recreation, then the same QR routed correctly on the next scan). A read that has not
 * landed within [timeoutMs] gives [fallback], the cached state.
 */
suspend fun awaitAdvancedMode(
    setting: Flow<Boolean>,
    fallback: () -> Boolean,
    timeoutMs: Long = ADVANCED_MODE_READ_TIMEOUT_MS
): Boolean = withTimeoutOrNull(timeoutMs) { setting.first() } ?: fallback()
