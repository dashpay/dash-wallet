/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.identity.IdentityPublicKey
import org.dashj.platform.dpp.identity.SingleContractBounds
import org.dashj.platform.sdk.Purpose
import org.dashj.platform.sdk.KeyType
import org.dashj.platform.sdk.SecurityLevel
import java.nio.ByteBuffer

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

    class DerivedEncryptionKey(val secret: ByteArray, val publicKey: ByteArray)

    // Rotation 0', later rotations while on the identity, then (testnet/devnet) the pre-rotation path older wallets registered.
    fun derivableEncryptionKeys(
        purpose: Purpose,
        identityKeys: List<IdentityPublicKey>,
        includeLegacy: Boolean,
        publicKey: (ByteArray) -> ByteArray,
        rotation: (Long) -> ByteArray,
        legacy: () -> ByteArray
    ): List<DerivedEncryptionKey> {
        val sameKind = identityKeys.filter { it.purpose == purpose }
        val onIdentity = sameKind.mapTo(HashSet()) { ByteBuffer.wrap(it.data) }
        val maxRotations = maxOf(1, sameKind.size)
        val keys = mutableListOf<DerivedEncryptionKey>()
        fun derive(secret: ByteArray) = try {
            DerivedEncryptionKey(secret, publicKey(secret))
        } catch (e: Throwable) {
            secret.fill(0)
            throw e
        }
        try {
            keys.add(derive(rotation(0)))
            while (keys.size < maxRotations && ByteBuffer.wrap(keys.last().publicKey) in onIdentity) {
                val next = derive(rotation(keys.size.toLong()))
                if (ByteBuffer.wrap(next.publicKey) !in onIdentity) {
                    next.secret.fill(0)
                    break
                }
                keys.add(next)
            }
            if (includeLegacy) keys.add(derive(legacy()))
            return keys
        } catch (e: Throwable) {
            keys.forEach { it.secret.fill(0) }
            throw e
        }
    }

    fun currentDerivedEncryptionKey(
        indexedId: Int?, candidates: List<IdentityPublicKey>, derived: List<DerivedEncryptionKey>, time: Long
    ): IndexedValue<IdentityPublicKey>? = derived.withIndex().firstNotNullOfOrNull { (index, key) ->
        currentEncryptionKey(indexedId, candidates, key.publicKey, time)?.let { IndexedValue(index, it) }
    }

    // The proved index can still name a key that was disabled after the grant was confirmed.
    fun stillCurrentEncryptionKey(indexedId: Int?, key: IdentityPublicKey, identityKeys: List<IdentityPublicKey>, time: Long) =
        indexedId == key.id && identityKeys.any { sameKeyIdentity(it, key) && live(it, time) }

    // A retried approval keeps the encryption slots its saved response was prepared with.
    fun recordsEncryptionBinding(recorded: List<IdentityPublicKey>?, contractId: Identifier, purpose: Purpose) =
        recorded == null || recorded.any {
            it.purpose == purpose && (it.contractBounds as? SingleContractBounds)?.identifier == contractId
        }

    fun unrecordedKeys(actual: List<IdentityPublicKey>, recorded: List<IdentityPublicKey>,
                       belongsToApp: (IdentityPublicKey) -> Boolean): List<Int> = actual.filter { key ->
        key.purpose == Purpose.AUTHENTICATION && key.contractBounds != null && key.disabledAt == null &&
            recorded.none { sameKeyIdentity(key, it) } && belongsToApp(key)
    }.map { it.id }
}
