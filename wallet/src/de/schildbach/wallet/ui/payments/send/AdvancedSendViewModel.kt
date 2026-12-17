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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.service.platform.sdk.DestinationParse
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.SendDestination
import de.schildbach.wallet.service.platform.sdk.detectSendDestination
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.DashPaymentIntentParser
import org.dash.wallet.common.util.Constants
import org.dash.wallet.common.services.analytics.AnalyticsService
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import javax.inject.Inject

/**
 * @property showSendToUsername Send to username is offered: the user has an identity (they can
 *   pick a contact), or any username can be paid privately ([payAnyUsername]).
 * @property payAnyUsername Platform is supported and the shielded runtime is on
 *   ([ContactPayChoiceGate]): Send to username opens the username search (MO-1245), with or
 *   without an identity; otherwise it opens the contact picker, as before.
 * @property advancedMode the Settings "Advanced mode" switch; false (Basic mode) until read.
 */
data class AdvancedSendUIState(
    val showSendToUsername: Boolean = false,
    val payAnyUsername: Boolean = false,
    val advancedMode: Boolean = false
) {
    companion object {
        /** Whether Send to username shows: with an identity, or whenever any username can be paid. */
        internal fun showsSendToUsername(hasIdentity: Boolean?, payAnyUsername: Boolean): Boolean =
            hasIdentity == true || payAnyUsername
    }
}

/** What a scanned QR code leads to on the Advanced Send tab. */
sealed class AdvancedScanAction {
    /** A DashConnect `dash-key:` / `dash-st:` code, for the Connections screen. */
    data class DashConnect(val input: String) : AdvancedScanAction()

    /**
     * A payment request the Basic Send tab handles and that is not a plain destination — a
     * BIP70 `dash:?r=` link, an AnyPay `pay:?r=` link, a serialized `DASH:-` request, or any
     * other `dash:` URI the external flow cannot use (a Bluetooth `bt=` link): [DashPaymentIntentParser] →
     * `SendCoinsActivity`, exactly as the Basic Send tab.
     */
    data class PaymentRequest(val input: String) : AdvancedScanAction()

    /**
     * Basic mode: an identity ID ([userId]), paid through the contact payment flow (SendCoins
     * with `PaymentIntent.fromUserId`) as Basic mode always did, never the external send, which
     * does not offer identities in Basic mode.
     */
    data class PayToUser(val userId: String) : AdvancedScanAction() {
        override fun toString(): String = "PayToUser(<redacted>)"
    }

    /** A destination of this network: the external send flow, pre-filled with [input]. */
    data class ExternalSend(val input: String) : AdvancedScanAction()

    /** Not usable; [wrongNetwork] = an address of another Dash network. */
    data class Error(val wrongNetwork: Boolean) : AdvancedScanAction()
}

/** The Send tab of the Advanced payments screen (Figma 6894:49688). */
@HiltViewModel
class AdvancedSendViewModel @Inject constructor(
    service: ExternalSendService,
    private val walletUIConfig: WalletUIConfig,
    private val analytics: AnalyticsService,
    private val contactPayChoiceGate: ContactPayChoiceGate
) : ViewModel() {

    companion object {
        /**
         * Route a scanned [input], in order: a DashConnect code ([isDashConnect], only when
         * [supportsConnect]); in Basic mode ([advancedMode] false) a bare identity ID → the contact
         * payment flow ([AdvancedScanAction.PayToUser]). An identity `dash:` link (Identity →
         * Specify amount) is not one: it asks to fund that identity with an amount, which the
         * contact flow would pay to a Core address without the amount, so it takes the external
         * flow, where Basic mode says it needs Advanced mode. A plain destination of this network,
         * including a `dash:` URI without `r=` ([detectSendDestination] Valid) → the external
         * flow; a wrong-network
         * one → that error; anything else the Basic Send tab's [DashPaymentIntentParser] owns
         * (`dash:`/`DASH:-` URIs and AnyPay `pay:` links that are not a plain destination, e.g.
         * BIP70 `r=` invoices) → the Basic path; everything else → invalid QR.
         */
        fun scanActionFor(
            input: String,
            network: AddressNetwork,
            supportsConnect: Boolean,
            isDashConnect: (String) -> Boolean,
            advancedMode: Boolean
        ): AdvancedScanAction {
            if (supportsConnect && isDashConnect(input)) return AdvancedScanAction.DashConnect(input)
            val parse = detectSendDestination(input, network)
            val destination = (parse as? DestinationParse.Valid)?.destination
            return when {
                !advancedMode && destination is SendDestination.Identity &&
                    !input.trim().startsWith("${Constants.DASH_SCHEME}:", ignoreCase = true) ->
                    AdvancedScanAction.PayToUser(destination.identityIdBase58)
                parse is DestinationParse.Valid -> AdvancedScanAction.ExternalSend(input)
                // Never carries `r=` (an invoice link is Invalid there), so no invoice is lost.
                parse is DestinationParse.WrongNetwork -> AdvancedScanAction.Error(wrongNetwork = true)
                isBasicPaymentRequest(input) -> AdvancedScanAction.PaymentRequest(input)
                else -> AdvancedScanAction.Error(wrongNetwork = false)
            }
        }

        /**
         * The schemes [DashPaymentIntentParser.parse] (`supportAnypayUrls = true`) handles
         * besides a bare address: `pay:` (AnyPay), `DASH:-` (serialized BIP70 request) and
         * `dash:` URIs. It decides itself (and reports its own error) for these.
         */
        private fun isBasicPaymentRequest(input: String): Boolean =
            input.startsWith("${Constants.ANYPAY_SCHEME}:") ||
                input.startsWith("${Constants.DASH_SCHEME}:", ignoreCase = true)
    }

    private val _uiState = MutableStateFlow(AdvancedSendUIState())
    val uiState: StateFlow<AdvancedSendUIState> = _uiState.asStateFlow()

    init {
        combine(service.observeHasIdentity(), flow { emit(contactPayChoiceGate.isEnabled()) }) { has, payAny ->
            has to payAny
        }
            .onEach { (has, payAny) ->
                _uiState.update {
                    it.copy(
                        showSendToUsername = AdvancedSendUIState.showsSendToUsername(has, payAny),
                        payAnyUsername = payAny
                    )
                }
            }
            .launchIn(viewModelScope)

        // A failed read emits false: Basic mode.
        walletUIConfig.observeAdvancedMode()
            .onEach { advanced -> _uiState.update { it.copy(advancedMode = advanced) } }
            .launchIn(viewModelScope)
    }

    /**
     * The Advanced mode setting as stored, for routing a scan result ([scanActionFor]). Not
     * [AdvancedSendUIState.advancedMode]: a scan result is delivered as the activity resumes, and
     * after Android recreated it behind the camera this view model may not have read the setting
     * yet, so an identity ID scanned in Advanced mode would take Basic mode's contact payment
     * flow. As the Home scan does ([awaitAdvancedMode]).
     */
    suspend fun readAdvancedMode(): Boolean =
        awaitAdvancedMode(walletUIConfig.observeAdvancedMode(), fallback = { _uiState.value.advancedMode })

    fun logEvent(event: String) {
        analytics.logEvent(event, mapOf())
    }
}
