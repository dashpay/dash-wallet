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

import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.RegistrationKeys
import org.dashfoundation.dashsdk.identity.SecurityLevel

/** A key every identity of this wallet should have, so that it can sign whatever the user approves. */
internal enum class OwnKeyRole(val purpose: KeyPurpose, val securityLevel: SecurityLevel) {
    /** Tokens and some documents. */
    CRITICAL(KeyPurpose.AUTHENTICATION, SecurityLevel.CRITICAL),

    /** Credit transfers and withdrawals. */
    TRANSFER(KeyPurpose.TRANSFER, SecurityLevel.CRITICAL),

    /** Contact requests; only as a pair, in this order. */
    ENCRYPTION(KeyPurpose.ENCRYPTION, SecurityLevel.MEDIUM),
    DECRYPTION(KeyPurpose.DECRYPTION, SecurityLevel.MEDIUM)
}

/** What adding one key takes from the identity's credits: about 0.00007 DASH. An estimate. */
internal const val ADDED_KEY_COST_CREDITS = 7_000_000L

/**
 * The roles no usable key fills. [ownKeyIds] are the keys this wallet's seed reproduces: a key it does not
 * hold, a disabled one or one with bounds, a budget or an expiry fills none. Empty when the keys are not
 * known, because a guess would register a second key.
 */
internal fun missingKeyRoles(snapshot: IdentityKeySnapshot, ownKeyIds: Set<Int>): List<OwnKeyRole> {
    val keys = snapshot.keys
    if (keys.isEmpty()) return emptyList()
    fun isFilled(role: OwnKeyRole) = keys.any {
        !it.disabled && !it.isLimited && it.keyId in ownKeyIds &&
            it.purposeRaw == role.purpose.ffiValue.toString() &&
            it.securityLevelRaw == role.securityLevel.ffiValue.toString()
    }
    val signing = listOf(OwnKeyRole.CRITICAL, OwnKeyRole.TRANSFER).filterNot(::isFilled)
    // As Rust looks for them: any enabled key of the purpose counts, and half a pair is left alone.
    val hasMessaging = keys.any {
        !it.disabled && it.keyType == KeyType.ECDSA_SECP256K1 &&
            it.purposeRaw in setOf(KeyPurpose.ENCRYPTION, KeyPurpose.DECRYPTION).map { p -> p.ffiValue.toString() }
    }
    return if (hasMessaging) signing else signing + listOf(OwnKeyRole.ENCRYPTION, OwnKeyRole.DECRYPTION)
}

/** The row [role] is registered as: [keyId] is also the index its private key is derived at. */
internal fun ownKeyRow(role: OwnKeyRole, keyId: Int, publicKey: ByteArray) = IdentityPubkey(
    keyId = keyId,
    keyType = KeyType.ECDSA_SECP256K1,
    purpose = role.purpose,
    securityLevel = role.securityLevel,
    pubkeyBytes = publicKey.copyOf(),
    contractBounds = when (role) {
        OwnKeyRole.CRITICAL, OwnKeyRole.TRANSFER -> null
        OwnKeyRole.ENCRYPTION, OwnKeyRole.DECRYPTION -> ContractBounds.SingleContractDocumentType(
            RegistrationKeys.DASHPAY_CONTRACT_ID,
            RegistrationKeys.DASHPAY_CONTACT_REQUEST_DOCUMENT_TYPE
        )
    }
)

/** Adds the keys an identity of this wallet lacks, in the background and without asking. */
interface MissingKeys {
    /**
     * For a request on the screen that cannot be signed without them. Returns at once. Does nothing when
     * no key is missing. While another run is going on, this one follows it.
     */
    suspend fun request(identityIdBase58: String)

    /** The same for every identity of the wallet, but not while a request of an app is open. */
    suspend fun requestAll()
}

/**
 * The `connect` and `sign` requests of apps. An app builds its request on the identity's current nonce and
 * revision, which an update of the identity's keys takes, so the update gives way to them.
 */
interface AppRequests {
    /** One is on the screen or waits to be opened. */
    val isAnyOpen: Boolean

    /** An approved one of this identity is still being sent, or its result is not known. */
    suspend fun isAnyOnItsWay(identityIdBase58: String): Boolean

    object None : AppRequests {
        override val isAnyOpen = false
        override suspend fun isAnyOnItsWay(identityIdBase58: String) = false
    }
}
