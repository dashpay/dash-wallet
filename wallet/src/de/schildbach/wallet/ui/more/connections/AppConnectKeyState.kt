/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import org.dashj.platform.dpp.identity.IdentityPublicKey
import org.dashj.platform.sdk.Purpose
import org.dashj.platform.sdk.KeyType
import org.dashj.platform.sdk.SecurityLevel

internal object AppConnectKeyState {
    enum class Presence { MISSING, CONFLICTING, LIVE, EXPIRED, DISABLED }
    data class KeyState(val id: Int, val authentication: Boolean, val presence: Presence)

    fun live(key: IdentityPublicKey, time: Long) =
        key.disabledAt == null && (key.expiresAt == null || key.expiresAt!! > time)

    // Limits may change through IdentityKeyLimitsUpdate without changing key ownership.
    fun sameKeyIdentity(a: IdentityPublicKey, b: IdentityPublicKey, compareId: Boolean = true) =
        (!compareId || a.id == b.id) && a.type == b.type && a.purpose == b.purpose &&
            a.securityLevel == b.securityLevel && a.data.contentEquals(b.data) && a.readOnly == b.readOnly &&
            a.contractBounds?.toJSON() == b.contractBounds?.toJSON()

    fun sameKey(a: IdentityPublicKey, b: IdentityPublicKey, compareId: Boolean = true) =
        sameKeyIdentity(a, b, compareId) && a.totalBudget == b.totalBudget && a.expiresAt == b.expiresAt

    fun inspect(expected: List<IdentityPublicKey>, actual: List<IdentityPublicKey>, time: Long) = expected.map { key ->
        val current = actual.firstOrNull { it.id == key.id }
        KeyState(key.id, key.purpose == Purpose.AUTHENTICATION, when {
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

    fun currentEncryptionKey(indexedId: Int?, candidates: List<IdentityPublicKey>, data: ByteArray, time: Long) =
        candidates.firstOrNull { it.id == indexedId && live(it, time) && it.data.contentEquals(data) &&
            it.type == KeyType.ECDSA_SECP256K1 && it.securityLevel == SecurityLevel.MEDIUM &&
            it.totalBudget == null && it.expiresAt == null }

    // Rotation 0', later rotations while on the identity, then (testnet/devnet) the pre-rotation path older wallets registered.
    fun derivableEncryptionKeys(
        purpose: Purpose,
        identityKeys: List<IdentityPublicKey>,
        includeLegacy: Boolean,
        publicKey: (ByteArray) -> ByteArray,
        rotation: (Long) -> ByteArray,
        legacy: () -> ByteArray
    ): List<ByteArray> {
        fun onIdentity(secret: ByteArray) = publicKey(secret).let { data ->
            identityKeys.any { it.purpose == purpose && it.data.contentEquals(data) }
        }
        val maxRotations = maxOf(1, identityKeys.count { it.purpose == purpose })
        val keys = mutableListOf(rotation(0))
        try {
            while (keys.size < maxRotations && onIdentity(keys.last())) {
                keys.add(rotation(keys.size.toLong()))
                if (!onIdentity(keys.last())) {
                    keys.removeAt(keys.lastIndex).fill(0)
                    break
                }
            }
            if (includeLegacy) keys.add(legacy())
            return keys
        } catch (e: Throwable) {
            keys.forEach { it.fill(0) }
            throw e
        }
    }

    fun currentDerivedEncryptionKey(
        indexedId: Int?, candidates: List<IdentityPublicKey>, derivedData: List<ByteArray>, time: Long
    ): IndexedValue<IdentityPublicKey>? = derivedData.withIndex().firstNotNullOfOrNull { (index, data) ->
        currentEncryptionKey(indexedId, candidates, data, time)?.let { IndexedValue(index, it) }
    }

    fun unrecordedKeys(actual: List<IdentityPublicKey>, recorded: List<IdentityPublicKey>,
                       belongsToApp: (IdentityPublicKey) -> Boolean): List<Int> = actual.filter { key ->
        key.purpose == Purpose.AUTHENTICATION && key.contractBounds != null && key.disabledAt == null &&
            recorded.none { sameKeyIdentity(key, it) } && belongsToApp(key)
    }.map { it.id }
}
