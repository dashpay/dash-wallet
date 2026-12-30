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

import dagger.Lazy
import de.schildbach.wallet.service.platform.sdk.AppRequests
import de.schildbach.wallet.ui.more.connections.ConnectRequestGate
import de.schildbach.wallet.ui.more.connections.DashConnectConfig
import javax.inject.Inject

/**
 * About as long as a link can be valid. A result that stays unknown holds the identity's keys back for this
 * long after the request was sent, not for good.
 */
private const val MAX_WAIT_MS = 60 * 60 * 1000L

class SignedAppRequests @Inject constructor(
    private val store: SignRecordStore,
    private val connections: DashConnectConfig,
    /** Lazy, because signing itself reports key changes to what asks here. */
    private val processor: Lazy<SignRequestProcessor>
) : AppRequests {
    internal var clock: () -> Long = System::currentTimeMillis

    override val isAnyOpen: Boolean get() = ConnectRequestGate.isOpen

    override suspend fun isAnyOnItsWay(identityIdBase58: String): Boolean {
        val sentAfter = clock() - MAX_WAIT_MS
        return processor.get().isBusy || store.isPending(identityIdBase58, sentAfter) ||
            connections.isAnyPending(identityIdBase58, sentAfter)
    }
}
