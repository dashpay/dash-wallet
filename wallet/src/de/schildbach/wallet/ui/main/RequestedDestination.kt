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

import android.os.Bundle

/** A destination [MainActivity] is asked to open: its navigation [id] and [args]. */
internal class RequestedDestination(val id: Int, val args: Bundle?) {
    /**
     * One bundle for the saved state, so the saved-state size guard (LockScreenActivity), which
     * drops whole entries, drops the id with its arguments: an id restored without them would
     * open a contact's payment for no one.
     */
    fun toBundle(): Bundle = Bundle().apply {
        putInt(KEY_ID, id)
        putBundle(KEY_ARGS, args)
    }

    companion object {
        private const val KEY_ID = "id"
        private const val KEY_ARGS = "args"

        fun fromBundle(bundle: Bundle?): RequestedDestination? =
            bundle?.getInt(KEY_ID, 0)?.takeIf { it != 0 }?.let { RequestedDestination(it, bundle.getBundle(KEY_ARGS)) }
    }
}

/**
 * Which destination [MainActivity] opens while it is created, if any: [requested], the one its
 * intent asks for, or [restoredPending], one an earlier instance saved because the screen was
 * recreated before its cold-start retry opened it. A fresh start opens [requested]. A screen
 * recreated with its saved state ([hasSavedState]) restores its navigation stack, which already
 * holds what its intent asked for, and the system may hand back an older intent than the one it
 * handled last: only [restoredPending] opens. Except [deliveredWhileWaiting]: the intent came
 * while the screen waited for the wallet load, after its saved state, so it was never handled
 * and, the user's latest request, it opens ([restoredPending] when it asks for none).
 */
internal fun <T : Any> destinationToOpen(
    requested: T?,
    hasSavedState: Boolean,
    deliveredWhileWaiting: Boolean,
    restoredPending: T?
): T? = when {
    !hasSavedState -> requested
    deliveredWhileWaiting -> requested ?: restoredPending
    else -> restoredPending
}

/**
 * Whether the requested [destination] is already on show, so it is not stacked again: Home, the
 * start destination, which every launch asks for. A destination with arguments ([hasArgs], a
 * contact's payment) is never taken as shown: the one on show may be for someone else.
 */
internal fun requestedDestinationShown(currentDestination: Int?, destination: Int, hasArgs: Boolean): Boolean =
    currentDestination == destination && !hasArgs
