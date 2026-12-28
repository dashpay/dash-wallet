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

package de.schildbach.wallet.service.platform.sdk

import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet

internal fun txMetadataIdBytes(id: String): ByteArray {
    require(id == id.trim()) { "Invalid Platform ID" }
    return requireNotNull(decodeIdentityId(id)) { "Invalid Platform ID" }
}

/** Pin both the owner and the DIP-9 slot to the bound SDK wallet, even on empty restores. */
internal suspend fun ManagedPlatformWallet.txMetadataIdentity(owner: String): ManagedIdentityRef {
    val id = txMetadataIdBytes(owner)
    val state = checkNotNull(inMemoryIdentityStates().singleOrNull {
        !it.watched && it.identityId.contentEquals(id)
    }) { "SDK wallet does not manage the txMetadata owner" }
    val index = state.index
    check(index in 0..Int.MAX_VALUE.toLong()) { "Invalid SDK identity index" }
    return ManagedIdentityRef(state.identityId, index.toInt())
}

// This selects the root for the encrypted payload only. DocumentTransactions.create
// independently selects the signing key using the SDK wallet and its signer.
internal fun IdentityKeySnapshot.txMetadataRootIndex(identityIndex: Int): Int {
    check(identityIndex == this.identityIndex) { "SDK identity index changed" }
    fun first(purpose: KeyPurpose, level: SecurityLevel) = keys.asSequence()
        .filter { !it.disabled && it.purposeRaw == purpose.ffiValue.toString() &&
            it.securityLevelRaw == level.ffiValue.toString() }
        .minOfOrNull { it.keyId }

    val root = first(KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM)
        ?: first(KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH)
        ?: error("No enabled txMetadata derivation key")
    check(root >= 0) { "Invalid SDK key index" }
    return root
}

internal suspend fun DashSdkService.txMetadataRootIndex(identity: ManagedIdentityRef): Int =
    checkNotNull(DashSdkDashPayKeyProvisionSource(this).identityKeySnapshot(identity.identityId)) {
        "SDK identity keys are unavailable"
    }.txMetadataRootIndex(identity.registrationIndex)
