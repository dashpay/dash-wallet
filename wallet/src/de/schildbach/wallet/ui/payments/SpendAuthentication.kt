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

import androidx.fragment.app.FragmentActivity
import org.dash.wallet.common.services.AuthenticationManager

/**
 * The Confirm handoff of every Advanced payment (External Send, Internal Transfer): authenticate
 * with the PIN, never biometrics, and run [submit] once only when that succeeds; a cancelled or
 * failed authentication (null) submits nothing.
 *
 * Always the PIN: Basic Send allows biometrics below the user's biometric limit, but an Advanced
 * payment has no enforceable upper bound on the debit. Every fee shown is an estimate (even a
 * Core reserve depends on the inputs the send selects later), and nothing caps the send at the
 * approved total, so no total can be checked against that limit.
 */
internal suspend fun authenticateThenSubmit(
    authManager: AuthenticationManager,
    activity: FragmentActivity,
    submit: () -> Unit
) {
    if (authManager.authenticate(activity, pinOnly = true) != null) submit()
}
