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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update

/**
 * One `connect` or `sign` request at a time: while one is open, another one is not taken. The open sheet
 * says so, or a toast when no sheet is on the screen. One process has one screen for them, so this is
 * process-wide.
 */
object ConnectRequestGate {
    private val lock = Any()
    private var holder: Any? = null
    private val _refused = MutableStateFlow(false)

    /** Another request was not taken, and nothing has said so yet. */
    val refused: StateFlow<Boolean> = _refused.asStateFlow()

    private val sheets = MutableStateFlow(0)

    /** A sheet was there to say it. Without that, closing the request must not take the notice away. */
    private var isSaid = false

    /** As [refused], while no sheet is there to say it. */
    val isUnsaid: Flow<Boolean> = combine(_refused, sheets) { refused, sheets -> refused && sheets == 0 }

    /** Whether a request is open or waits to be opened. */
    val isOpen: Boolean get() = synchronized(lock) { holder != null }

    internal fun onSheetShown() = synchronized(lock) {
        sheets.update { it + 1 }
        isSaid = _refused.value
    }

    internal fun onSheetGone() = sheets.update { it - 1 }

    /** Whether a new request may be opened. A refused one is announced. */
    fun admits(): Boolean = synchronized(lock) {
        (holder == null).also { if (!it) refuse() }
    }

    /** Refuses a request that came while the first one is still being prepared for its sheet. */
    fun refuse() = synchronized(lock) {
        isSaid = sheets.value > 0
        _refused.value = true
    }

    fun open(owner: Any) = synchronized(lock) { holder = owner }

    /** [open] for a request that is prepared before its sheet shows, unless [admits] refuses it. */
    fun openIfAdmitted(owner: Any): Boolean = synchronized(lock) { admits().also { if (it) holder = owner } }

    /** Does nothing when another request was opened since. */
    fun close(owner: Any) = synchronized(lock) {
        if (holder === owner) {
            holder = null
            if (isSaid) _refused.value = false
        }
    }

    fun onRefusalShown() {
        _refused.value = false
    }

    internal fun resetForTest() = synchronized(lock) {
        holder = null
        _refused.value = false
        sheets.value = 0
    }
}

/** For the sheet of an open request: whether it has to say that another one was not taken. */
@Composable
internal fun anotherRequestArrived(): Boolean {
    DisposableEffect(Unit) {
        ConnectRequestGate.onSheetShown()
        onDispose { ConnectRequestGate.onSheetGone() }
    }
    return ConnectRequestGate.refused.collectAsState().value
}
