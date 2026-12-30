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

package de.schildbach.wallet.ui.more.connections.sign

import de.schildbach.wallet.ui.more.connections.protocol.SignOrigin
import org.dash.wallet.common.services.analytics.AnalyticsConstants.DashConnectSign
import org.dash.wallet.common.services.analytics.AnalyticsConstants.Parameter
import org.dash.wallet.common.services.analytics.AnalyticsService
import javax.inject.Inject

/**
 * What is counted about sign requests: only fixed words, never anything a request says. True and false are
 * words too, because Firebase drops a Boolean.
 */
class SignAnalytics @Inject constructor(private val analytics: AnalyticsService) {
    fun received(origin: SignOrigin) =
        log(DashConnectSign.RECEIVED, Parameter.CARRIER to if (origin == SignOrigin.LINK) "link" else "scan")

    fun shown(summary: SignSummary) = log(
        DashConnectSign.SHOWN,
        Parameter.KIND to summary.kindName,
        Parameter.DESCRIBED to summary.decodedFields.isEmpty().toString(),
        Parameter.HIGH_RISK to summary.isRisky.toString()
    )

    fun approved(toppedUp: Boolean) = log(DashConnectSign.APPROVED, Parameter.TOPPED_UP to toppedUp.toString())

    fun declined() = log(DashConnectSign.DECLINED)

    /** What came of sending an approved request, counted where it is known, whether or not a sheet is open. */
    fun result(outcome: SubmitOutcome) {
        val word = when (outcome) {
            SubmitOutcome.Confirmed -> "confirmed"
            SubmitOutcome.Pending -> "unknown"
            SubmitOutcome.Stale -> "stale"
            SubmitOutcome.InsufficientCredits -> "low_balance"
            is SubmitOutcome.Rejected -> "rejected"
            // Nothing left the phone, and the user can send it again.
            SubmitOutcome.NotSent -> return
        }
        log(DashConnectSign.RESULT, Parameter.OUTCOME to word)
    }

    /** Why a request was refused before anything was signed. */
    fun refused(end: SignEnd) {
        refusalOf(end)?.let { log(DashConnectSign.REFUSED, Parameter.REASON to it) }
    }

    private fun refusalOf(end: SignEnd): String? = when (end) {
        SignEnd.Invalid -> "invalid"
        SignEnd.Unsupported -> "unsupported"
        SignEnd.Expired, SignEnd.TooFarAhead -> "stale"
        is SignEnd.WrongNetwork -> "wrong_network"
        is SignEnd.WrongIdentity, is SignEnd.NotHeld -> "not_held"
        SignEnd.NoEligibleKey -> "no_key"
        SignEnd.Unavailable -> "read_failed"
        else -> null
    }

    private fun log(event: String, vararg parameters: Pair<Parameter, String>) =
        analytics.logEvent(event, parameters.toMap())
}
