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

package de.schildbach.wallet.ui.more.connections

import android.content.Context
import androidx.fragment.app.FragmentActivity
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import de.schildbach.wallet.ui.payments.send.externalSendRequiresPin
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.ui.LockScreenHost

/**
 * Asks for the PIN or biometrics before a `connect` or `sign` request is approved, as a payment does under
 * Advanced Security: biometrics only below the user's limit, and with Spending Confirmation off, no second
 * time on the same sheet until the wallet locks. One instance for each sheet.
 */
class ConnectAuthenticator(private val authentication: AuthenticationManager, private val config: Configuration) {
    /** The [LockScreenHost.lockCount] of the last authentication: a lock since then ends it. */
    private var authenticatedAt: Long? = null
    private var wasPinOnly = false

    /** Whether the user may go on. [alwaysPin] asks for the PIN whatever the settings and what came before. */
    suspend fun authenticate(activity: FragmentActivity, amount: Dash, alwaysPin: Boolean = false): Boolean {
        val locks = (activity as? LockScreenHost)?.lockCount
        val pinOnly = alwaysPin || externalSendRequiresPin(amount, config.biometricLimit)
        val covered = isCurrent(activity) && !alwaysPin && (wasPinOnly || !pinOnly)
        if (covered && !config.spendingConfirmationEnabled) return true
        if (authentication.authenticate(activity, pinOnly) == null) return false
        authenticatedAt = locks
        wasPinOnly = pinOnly
        return isCurrent(activity)
    }

    /** Whether the wallet has not locked, in any activity, since the user last authenticated here. */
    fun isCurrent(activity: FragmentActivity): Boolean =
        authenticatedAt != null && authenticatedAt == (activity as? LockScreenHost)?.lockCount

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun authenticationManager(): AuthenticationManager
        fun configuration(): Configuration
    }

    companion object {
        fun forSheet(context: Context): ConnectAuthenticator =
            EntryPointAccessors.fromApplication(context, Dependencies::class.java)
                .let { ConnectAuthenticator(it.authenticationManager(), it.configuration()) }
    }
}
