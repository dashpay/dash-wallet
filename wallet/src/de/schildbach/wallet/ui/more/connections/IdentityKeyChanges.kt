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

import de.schildbach.wallet.service.platform.sdk.SdkDashPayKeyProvisioning
import org.bitcoinj.core.Base58
import javax.inject.Inject
import javax.inject.Singleton

/** Tells the parts of the app that remember an identity's keys when something else changed them on Platform. */
@Singleton
class IdentityKeyChanges @Inject constructor(
    private val connections: DashConnectConfig,
    private val provisioning: SdkDashPayKeyProvisioning
) {
    suspend fun onKeysChanged(identityId: ByteArray) {
        provisioning.forget(identityId)
        connections.recordKeyChange(Base58.encode(identityId))
    }
}
