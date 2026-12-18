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

import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel

/**
 * One registration key of a test: its row and the private key a fake key
 * call hands the store. [privateKey] is built fresh on each read, because the
 * pipelines may zero what they are handed.
 */
internal class FakeRegistrationKey(
    val keyId: Int,
    val keyType: KeyType,
    val purpose: KeyPurpose,
    val securityLevel: SecurityLevel,
    private val publicKeyBytes: ByteArray,
    private val privateKeyByte: Byte
) {
    val publicKey: ByteArray get() = publicKeyBytes.copyOf()
    val publicKeyHex: String get() = hexOf(publicKeyBytes)
    val privateKey: ByteArray get() = ByteArray(32) { privateKeyByte }

    fun row(): IdentityPubkey = IdentityPubkey(
        keyId = keyId,
        keyType = keyType,
        purpose = purpose,
        securityLevel = securityLevel,
        pubkeyBytes = publicKeyBytes.copyOf()
    )
}

/**
 * [count] own keys at key ids 0..count-1 of [keyType]; [seed] keeps the data
 * of different sets apart.
 */
internal fun fakeOwnKeys(
    count: Int = LEGACY_OWN_KEY_COUNT,
    keyType: KeyType = KeyType.ECDSA_SECP256K1,
    seed: Int = 0
): List<FakeRegistrationKey> = List(count) { keyId ->
    FakeRegistrationKey(
        keyId = keyId,
        keyType = keyType,
        purpose = KeyPurpose.AUTHENTICATION,
        securityLevel = if (keyId == 0) SecurityLevel.MASTER else SecurityLevel.HIGH,
        publicKeyBytes = ByteArray(if (keyType == KeyType.ECDSA_SECP256K1) 33 else 32) { (seed + keyId + 2).toByte() },
        privateKeyByte = (seed + keyId + 1).toByte()
    )
}

/** The DashPay pair's two ECDSA keys after [ownCount] own keys. */
internal fun fakeDashPayKeys(ownCount: Int, seed: Int = 0): List<FakeRegistrationKey> = listOf(
    KeyPurpose.ENCRYPTION,
    KeyPurpose.DECRYPTION
).mapIndexed { index, purpose ->
    FakeRegistrationKey(
        keyId = ownCount + index,
        keyType = KeyType.ECDSA_SECP256K1,
        purpose = purpose,
        securityLevel = SecurityLevel.MEDIUM,
        publicKeyBytes = ByteArray(33) { (seed + 0x40 + index).toByte() },
        privateKeyByte = (seed + 0x50 + index).toByte()
    )
}

/**
 * What a production key call does with [own] and [pair]: every private key to
 * [store], then the [PreparedRegistrationKeys] the SDK's own row builder gives.
 */
internal suspend fun fakePreparedKeys(
    identityIndex: Int,
    own: List<FakeRegistrationKey>,
    pair: List<FakeRegistrationKey>,
    store: IdentityKeyStore,
    fundingMinimumCredits: Long = 0L
): PreparedRegistrationKeys {
    (own + pair).forEach { store(it.publicKeyHex, it.privateKey) }
    val ownRows = own.map { it.row() }
    val pairRows = if (pair.isEmpty()) emptyList() else dashPayPairRows(ownRows, pair.map { it.publicKey })
    return PreparedRegistrationKeys(identityIndex, ownRows, ownRows + pairRows, fundingMinimumCredits)
}

/** What a production re-derive does for [keys]: every private key to [store]. */
internal suspend fun fakeRestore(keys: List<FakeRegistrationKey>, store: IdentityKeyStore) {
    keys.forEach { store(it.publicKeyHex, it.privateKey) }
}
