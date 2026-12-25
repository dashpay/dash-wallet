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

    /** As [refused], while no sheet is there to say it. */
    val isUnsaid: Flow<Boolean> = combine(_refused, sheets) { refused, sheets -> refused && sheets == 0 }

    internal fun onSheetShown() = sheets.update { it + 1 }

    internal fun onSheetGone() = sheets.update { it - 1 }

    /** Whether a new request may be opened. A refused one is announced. */
    fun admits(): Boolean = synchronized(lock) {
        (holder == null).also { if (!it) _refused.value = true }
    }

    /** Refuses a request that came while the first one is still being prepared for its sheet. */
    fun refuse() {
        _refused.value = true
    }

    fun open(owner: Any) = synchronized(lock) { holder = owner }

    /** [open] for a request that is prepared before its sheet shows, unless [admits] refuses it. */
    fun openIfAdmitted(owner: Any): Boolean = synchronized(lock) { admits().also { if (it) holder = owner } }

    /** Does nothing when another request was opened since. */
    fun close(owner: Any) = synchronized(lock) {
        if (holder === owner) {
            holder = null
            _refused.value = false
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
