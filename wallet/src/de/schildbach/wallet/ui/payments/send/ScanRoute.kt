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


package de.schildbach.wallet.ui.payments.send

import de.schildbach.wallet.service.platform.sdk.DestinationParse
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.balanceKindOf
import de.schildbach.wallet.service.platform.sdk.detectSendDestination
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.payments.parsers.AddressNetwork

/**
 * Where a QR scanned outside the payments Send tab goes: the Home "Scan QR" shortcut and the
 * quick scan (`SendCoinsQrActivity`: the lock screen's Scan to Send, the launcher shortcut and
 * the home-screen widget). Each host decides how to open the route.
 */
sealed class ScanRoute {
    /** The legacy handling: `StringInputParser` (BIP70/AnyPay, a contact's QR, sweep, raw tx). */
    object Legacy : ScanRoute()

    /** A DashConnect `dash-key:` / `dash-st:` / `dashpay://` code, for the Connections screen. */
    data class DashConnect(val input: String) : ScanRoute()

    /**
     * A destination of this network (Core, Platform, Shielded, identity), pre-filled. In Basic
     * mode the external send flow refuses a Platform address or identity and says why.
     */
    data class ExternalSend(val input: String) : ScanRoute()

    /** An address of another Dash network. */
    object WrongNetwork : ScanRoute()

    /**
     * A DashConnect code while DashConnect is off (before the cutover, or a build without it): an
     * unrecognised QR code, refused before the legacy parser could take an address out of it.
     */
    object UnsupportedConnect : ScanRoute()

    /** Basic mode: an identity ID, paid through the contact payment flow as Basic mode always did. */
    data class PayToUser(val userId: String) : ScanRoute() {
        override fun toString(): String = "PayToUser(<redacted>)"
    }
}

/**
 * Routes a scan, in both modes, as the payments Send tab does
 * ([AdvancedSendViewModel.scanActionFor]): a DashConnect code goes to Connections; in Basic mode
 * ([advancedMode] false, also while the setting is unknown) an identity ID goes to the contact
 * payment flow; plain destinations go to the external send flow, a wrong-network address shows
 * that error, and
 * everything else (BIP70/AnyPay requests, a contact's QR, private keys, raw transactions,
 * unrecognised input) keeps the legacy path, which reports its own errors. A DashConnect code is
 * recognised whether or not DashConnect is on ([supportsConnect]): while it is off it is
 * [ScanRoute.UnsupportedConnect], never the legacy path.
 */
fun scanRoute(
    input: String,
    advancedMode: Boolean,
    network: AddressNetwork,
    supportsConnect: Boolean,
    isDashConnect: (String) -> Boolean
): ScanRoute = if (!supportsConnect && isDashConnect(input)) ScanRoute.UnsupportedConnect else when (
    val action = AdvancedSendViewModel.scanActionFor(input, network, supportsConnect, isDashConnect, advancedMode)
) {
    is AdvancedScanAction.DashConnect -> ScanRoute.DashConnect(action.input)
    is AdvancedScanAction.PayToUser -> ScanRoute.PayToUser(action.userId)
    is AdvancedScanAction.ExternalSend -> ScanRoute.ExternalSend(action.input)
    is AdvancedScanAction.Error -> if (action.wrongNetwork) ScanRoute.WrongNetwork else ScanRoute.Legacy
    is AdvancedScanAction.PaymentRequest -> ScanRoute.Legacy
}

/**
 * Whether the quick scan opens [ScanRoute.ExternalSend]'s [input] in the quick send, kept
 * unlocked with Basic mode's sources and the balances hidden until the PIN: a Core or Shielded
 * destination. A Platform address or identity (Advanced mode's) opens External Send in the main
 * screen instead, behind its lock screen, so nothing of Platform or identities shows before the
 * PIN.
 */
fun opensInQuickSend(input: String, network: AddressNetwork): Boolean =
    (detectSendDestination(input, network) as? DestinationParse.Valid)?.destination
        ?.let { balanceKindOf(it) } in setOf(SendBalance.CORE, SendBalance.SHIELDED)

/** How long a scan waits for the Advanced mode setting's first read before using the fallback. */
internal const val ADVANCED_MODE_READ_TIMEOUT_MS = 2_000L

/**
 * The Advanced mode setting for routing a scan ([scanRoute]): the first value [setting] emits, not a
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
