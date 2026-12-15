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

/**
 * Whether [MainActivity] opens the destination its intent asks for ([hasDestination]) while it
 * is created. A fresh start opens it. A screen recreated with its saved state ([hasSavedState])
 * restores its navigation stack, which already holds that destination, so it is not opened
 * again, except:
 *  - [deliveredWhileWaiting]: the intent came while the screen waited for the wallet load,
 *    after its saved state, so it was never handled;
 *  - [destinationPending]: the screen was recreated before its cold-start retry opened the
 *    destination, so the restored stack does not have it.
 */
internal fun opensRequestedDestination(
    hasDestination: Boolean,
    hasSavedState: Boolean,
    deliveredWhileWaiting: Boolean,
    destinationPending: Boolean
): Boolean {
    val restoring = hasSavedState && !deliveredWhileWaiting
    return hasDestination && (!restoring || destinationPending)
}

/**
 * Whether the requested [destination] is already on show, so it is not stacked again: Home, the
 * start destination, which every launch asks for. A destination with arguments ([hasArgs], a
 * contact's payment) is never taken as shown: the one on show may be for someone else.
 */
internal fun requestedDestinationShown(currentDestination: Int?, destination: Int, hasArgs: Boolean): Boolean =
    currentDestination == destination && !hasArgs
