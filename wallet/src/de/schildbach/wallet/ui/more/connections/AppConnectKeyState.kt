/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel

internal object AppConnectKeyState {
    enum class Presence { MISSING, CONFLICTING, LIVE, EXPIRED, DISABLED }
    data class KeyState(val id: Int, val authentication: Boolean, val presence: Presence)

    fun live(key: ConnectKey, time: Long) =
        key.disabledAt == null && (key.expiresAt?.let { it > time } ?: true)

    // Limits may change through IdentityKeyLimitsUpdate without changing key ownership.
    fun sameKeyIdentity(a: ConnectKey, b: ConnectKey, compareId: Boolean = true) =
        (!compareId || a.id == b.id) && a.type == b.type && a.purpose == b.purpose &&
            a.securityLevel == b.securityLevel && a.dataEquals(b.data) && a.readOnly == b.readOnly &&
            a.bounds == b.bounds

    fun sameKey(a: ConnectKey, b: ConnectKey, compareId: Boolean = true) =
        sameKeyIdentity(a, b, compareId) && a.totalBudget == b.totalBudget && a.expiresAt == b.expiresAt

    fun inspect(expected: List<ConnectKey>, actual: List<ConnectKey>, time: Long) = expected.map { key ->
        val current = actual.firstOrNull { it.id == key.id }
        KeyState(key.id, key.purpose == KeyPurpose.AUTHENTICATION, when {
            current == null -> Presence.MISSING
            !sameKeyIdentity(current, key) -> Presence.CONFLICTING
            current.disabledAt != null -> Presence.DISABLED
            live(current, time) -> Presence.LIVE
            else -> Presence.EXPIRED
        })
    }

    fun unresolved(keys: List<KeyState>): Boolean {
        val auth = keys.filter { it.authentication }
        // Registration is atomic and IDs cannot be reused. One collision prevents the whole addition.
        if (auth.any { it.presence == Presence.CONFLICTING }) return false
        // Expiry cannot settle an unknown submission: a stale read may miss an accepted grant.
        return auth.any { it.presence == Presence.MISSING }
    }

    fun revocableIds(keys: List<KeyState>) =
        keys.filter { it.authentication && it.presence in setOf(Presence.LIVE, Presence.EXPIRED) }.map { it.id }.distinct()

    fun fenceId(keys: List<KeyState>): Int? = if (unresolved(keys))
        keys.firstOrNull { it.authentication && it.presence == Presence.MISSING }?.id else null

    /**
     * The identity's current key for an app encryption binding, when it is one this wallet derives:
     * [indexedId] is Platform's current key for the contract and purpose, [candidates] the identity's
     * keys bound to that contract with that purpose, and [derived] every public key this wallet
     * derives for the binding (all rotations found, and on testnet and devnet the pre-rotation path).
     */
    fun currentEncryptionKey(indexedId: Int?, candidates: List<ConnectKey>, derived: List<ByteArray>, time: Long) =
        candidates.firstOrNull { key -> key.id == indexedId && live(key, time) && derived.any { key.dataEquals(it) } &&
            key.type == KeyType.ECDSA_SECP256K1 && key.securityLevel == SecurityLevel.MEDIUM &&
            key.totalBudget == null && key.expiresAt == null }

    /** Enabled bound authentication keys no record holds that [belongsToApp] attributes to the app. */
    suspend fun unrecordedKeys(actual: List<ConnectKey>, recorded: List<ConnectKey>,
                               belongsToApp: suspend (ConnectKey) -> Boolean): List<Int> = actual.filter { key ->
        key.purpose == KeyPurpose.AUTHENTICATION && key.bounds != null && key.disabledAt == null &&
            recorded.none { sameKeyIdentity(key, it) }
    }.filter { belongsToApp(it) }.map { it.id }
}
