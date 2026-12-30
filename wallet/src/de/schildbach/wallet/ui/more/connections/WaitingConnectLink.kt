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

/** A `connect` or `sign` link or scan that was taken, but whose screen cannot be opened yet. */
class ConnectLink(val uri: String, val openedFromUrl: Boolean)

/**
 * The [ConnectLink] a screen still has to open. The first one keeps its place: it holds the
 * [ConnectRequestGate], so a later one is refused, and that is said to the user.
 */
class WaitingConnectLink {
    var link: ConnectLink? = null
        private set

    /** [uri] as the waiting link, or null when another request is waiting or open. */
    fun take(uri: String, openedFromUrl: Boolean): ConnectLink? =
        ConnectLink(uri, openedFromUrl).takeIf(ConnectRequestGate::openIfAdmitted)?.also { link = it }

    /** [handOver], and whether the screen may open: not when another request's screen opened meanwhile. */
    fun open(): Boolean {
        handOver()
        return ConnectRequestGate.admits()
    }

    /** Lets the screen that opens now hold the gate itself. */
    fun handOver() {
        link?.let(ConnectRequestGate::close)
        link = null
    }

    /** No screen could be opened. */
    fun takeBack(waiting: ConnectLink) {
        if (link !== waiting && ConnectRequestGate.openIfAdmitted(waiting)) link = waiting
    }
}
