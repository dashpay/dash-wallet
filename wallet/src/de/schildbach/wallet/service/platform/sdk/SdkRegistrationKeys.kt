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
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager

// ── Registration keys of a new identity (SDK 5.2.0-int05) ─────────────
//
// From int05 the SDK, not the wallet, decides a new identity's own keys:
// `IdentityRegistration.newIdentityKeys` returns the set Rust picks for the
// protocol version the network proves (how many keys, and each key's type,
// purpose, security level and path; ML-DSA-65 keys where the network admits
// them). The wallet registers those rows as they come and appends only the
// optional DashPay ENCRYPTION/DECRYPTION pair at the next free key id
// (`RegistrationKeys.buildRegistrationRows` / `dashPayFirstKeyId`).
//
// From int07 that pair is the classical one, for networks without the key
// exchange contract only: from protocol version 16 Rust's own keys already
// include the two keys for key exchanges (contract-bound to the key exchange
// contract's `keyExchange` type), Rust refuses a registration carrying the
// pair (`NewIdentityClassicalDashPayKeys`), and the set says which applies
// (`NewIdentityKeySet.takesClassicalDashPayKeys`).

/**
 * Persists one registration key's private key under the hex of the key's data
 * as it is registered: the `WalletStorage` entry the Keystore signer finds it
 * by. Throws on failure.
 */
typealias IdentityKeyStore = suspend (pubkeyHex: String, privateKey: ByteArray) -> Unit

/**
 * The public half of a new identity's registration, once every private key in
 * it has been stored: [ownRows] (the identity's own keys, Rust's rows
 * unchanged), [rows] (the rows to register: [ownRows] plus the classical
 * DashPay pair when it was asked for and the network takes it) and Rust's [fundingMinimumCredits] for [ownRows]
 * alone ([org.dashfoundation.dashsdk.identity.NewIdentityKeySet.fundingMinimumCredits]:
 * it does not cover the DashPay pair). Holds no private key.
 */
class PreparedRegistrationKeys internal constructor(
    val identityIndex: Int,
    ownRows: List<IdentityPubkey>,
    rows: List<IdentityPubkey>,
    val fundingMinimumCredits: Long
) {
    val ownRows: List<IdentityPubkey> = ownRows.toList()
    val rows: List<IdentityPubkey> = rows.toList()

    init {
        require(identityIndex >= 0) { "identityIndex must be non-negative, got $identityIndex" }
        require(this.ownRows.isNotEmpty()) { "a new identity registers at least one key of its own" }
        require(this.rows.size >= this.ownRows.size && this.rows.subList(0, this.ownRows.size) == this.ownRows) {
            "the registration rows must start with the identity's own rows"
        }
        require(fundingMinimumCredits >= 0) { "fundingMinimumCredits must be non-negative" }
    }

    override fun toString(): String =
        "PreparedRegistrationKeys(identityIndex=$identityIndex, ownRows=${ownRows.size}, rows=${rows.size}, " +
            "fundingMinimumCredits=$fundingMinimumCredits)"
}

/**
 * Whether [fundingDuffs] covers Rust's [minimumCredits] for the keys a
 * registration carries ([CREDITS_PER_DUFF] credits to the duff; the minimum
 * is rounded up to whole duffs, as the SDK's KDoc says to read it). Compared
 * in duffs, so it cannot overflow.
 */
internal fun duffsCoverMinimumCredits(fundingDuffs: Long, minimumCredits: Long): Boolean {
    if (minimumCredits <= 0) return true
    val minimumDuffs = (minimumCredits - 1) / CREDITS_PER_DUFF + 1
    return fundingDuffs >= minimumDuffs
}

internal fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/**
 * The DashPay pair's rows after [ownRows] (key ids `ownRows.size` and
 * `ownRows.size + 1`), by the SDK's own [RegistrationKeys.buildRegistrationRows].
 */
internal fun dashPayPairRows(ownRows: List<IdentityPubkey>, dashPayPublicKeys: List<ByteArray>): List<IdentityPubkey> {
    require(dashPayPublicKeys.size == RegistrationKeys.DASHPAY_KEY_COUNT) {
        "expected ${RegistrationKeys.DASHPAY_KEY_COUNT} DashPay public keys, got ${dashPayPublicKeys.size}"
    }
    return RegistrationKeys.buildRegistrationRows(ownRows, dashPayPublicKeys).drop(ownRows.size)
}

// ── The key layout builds before int05 committed ──────────────────────

/** The number of own keys every registration committed before int05 (key ids 0..3). */
internal const val LEGACY_OWN_KEY_COUNT = 4

/**
 * The own rows every wallet build before SDK 5.2.0-int05 registered, from
 * int04's `RegistrationKeys` role table: four ECDSA secp256k1 keys at key ids
 * 0..3 of the identity slot, keyId 0 AUTHENTICATION/MASTER, 1
 * AUTHENTICATION/CRITICAL, 2 AUTHENTICATION/HIGH, 3 TRANSFER/CRITICAL, no
 * contract bounds. [publicKeys] are the ECDSA keys at key ids 0..3 in order.
 *
 * Needed only to resume an asset lock such a build tracked: that lock was
 * funded for exactly these rows, and int05's `newIdentityKeys` may now pick
 * another set.
 */
internal fun legacyOwnRegistrationRows(publicKeys: List<ByteArray>): List<IdentityPubkey> {
    require(publicKeys.size == LEGACY_OWN_KEY_COUNT) {
        "expected $LEGACY_OWN_KEY_COUNT legacy public keys, got ${publicKeys.size}"
    }
    val roles = listOf(
        KeyPurpose.AUTHENTICATION to SecurityLevel.MASTER,
        KeyPurpose.AUTHENTICATION to SecurityLevel.CRITICAL,
        KeyPurpose.AUTHENTICATION to SecurityLevel.HIGH,
        KeyPurpose.TRANSFER to SecurityLevel.CRITICAL
    )
    return publicKeys.mapIndexed { keyId, publicKey ->
        IdentityPubkey(
            keyId = keyId,
            keyType = KeyType.ECDSA_SECP256K1,
            purpose = roles[keyId].first,
            securityLevel = roles[keyId].second,
            pubkeyBytes = publicKey.copyOf()
        )
    }
}

// ── Committed-rows codec ──────────────────────────────────────────────

/**
 * Encodes the own rows an asset-lock registration committed to, for the
 * durable record a resume reads back ([decodeCommittedRegistrationRows]).
 * Rows without contract bounds are written as before int07, `v1;` then one
 * `keyId,keyType,purpose,securityLevel,readOnly,dataHex` entry per row
 * (discriminants as the SDK's `ffiValue`s, `readOnly` as 0/1), separated by
 * `|`, so a record reads the same in every build. A set with a contract-bound
 * row (from protocol version 16 Rust binds the two key exchange keys to the
 * key exchange contract) is written as `v2;`, each entry followed by a
 * seventh field for its bounds: `-` for none, `c:<contractIdHex>`,
 * `d:<contractIdHex>:<utf8DocumentTypeHex>` or `g:<contractGroupIdHex>`.
 * Public data only, and plain text so the codec runs on the host JVM too.
 * Refuses rows with usage limits (which Rust's own rows never have), so a row
 * is never stored in a form that reads back as a different key.
 */
internal fun encodeCommittedRegistrationRows(rows: List<IdentityPubkey>): String {
    require(rows.isNotEmpty()) { "no committed rows to record" }
    val withBounds = rows.any { it.contractBounds != null }
    val prefix = if (withBounds) COMMITTED_ROWS_PREFIX_V2 else COMMITTED_ROWS_PREFIX
    return prefix + rows.joinToString(ROW_SEPARATOR) { row ->
        require(!row.hasLimits) { "committed row ${row.keyId} carries limits the record cannot hold" }
        val fields = listOf(
            row.keyId,
            row.keyType.ffiValue,
            row.purpose.ffiValue,
            row.securityLevel.ffiValue,
            if (row.readOnly) 1 else 0,
            hexOf(row.pubkeyBytes)
        ).map { it.toString() }
        val bounds = if (withBounds) listOf(encodeContractBounds(row.contractBounds)) else emptyList()
        (fields + bounds).joinToString(FIELD_SEPARATOR)
    }
}

/**
 * Decodes [encodeCommittedRegistrationRows]'s output, `v1` or `v2`. Strict: an
 * unknown version, a wrong field count, a number that does not parse, an
 * unknown key type, purpose or security level, malformed hex, malformed
 * bounds, duplicate key ids or no rows all throw, because a record that cannot
 * be read is not an absent one.
 */
internal fun decodeCommittedRegistrationRows(encoded: String): List<IdentityPubkey> {
    val (body, fieldCount) = when {
        encoded.startsWith(COMMITTED_ROWS_PREFIX) -> encoded.removePrefix(COMMITTED_ROWS_PREFIX) to 6
        encoded.startsWith(COMMITTED_ROWS_PREFIX_V2) -> encoded.removePrefix(COMMITTED_ROWS_PREFIX_V2) to 7
        else -> throw IllegalArgumentException("unknown committed-rows version")
    }
    require(body.isNotEmpty()) { "committed-rows record holds no rows" }
    val rows = body.split(ROW_SEPARATOR).map { entry ->
        val fields = entry.split(FIELD_SEPARATOR)
        require(fields.size == fieldCount) { "malformed committed row" }
        val keyType = strictInt(fields[1]).let { value ->
            requireNotNull(KeyType.entries.firstOrNull { it.ffiValue == value }) { "unknown key type $value" }
        }
        val purpose = strictInt(fields[2]).let { value ->
            requireNotNull(KeyPurpose.entries.firstOrNull { it.ffiValue == value }) { "unknown purpose $value" }
        }
        val securityLevel = strictInt(fields[3]).let { value ->
            requireNotNull(SecurityLevel.entries.firstOrNull { it.ffiValue == value }) {
                "unknown security level $value"
            }
        }
        val readOnly = when (fields[4]) {
            "0" -> false
            "1" -> true
            else -> throw IllegalArgumentException("malformed readOnly flag")
        }
        IdentityPubkey(
            keyId = strictInt(fields[0]),
            keyType = keyType,
            purpose = purpose,
            securityLevel = securityLevel,
            pubkeyBytes = strictHexBytes(fields[5]),
            readOnly = readOnly,
            contractBounds = if (fieldCount == 7) decodeContractBounds(fields[6]) else null
        )
    }
    require(rows.map { it.keyId }.toSet().size == rows.size) { "committed-rows record repeats a key id" }
    return rows
}

private fun encodeContractBounds(bounds: ContractBounds?): String = when (bounds) {
    null -> BOUNDS_NONE
    is ContractBounds.SingleContract -> "c$BOUNDS_SEPARATOR${hexOf(bounds.contractId)}"
    is ContractBounds.SingleContractDocumentType ->
        "d$BOUNDS_SEPARATOR${hexOf(bounds.contractId)}$BOUNDS_SEPARATOR" +
            hexOf(bounds.documentTypeName.toByteArray(Charsets.UTF_8))
    is ContractBounds.ContractGroup -> "g$BOUNDS_SEPARATOR${hexOf(bounds.contractGroupId)}"
}

private fun decodeContractBounds(field: String): ContractBounds? {
    if (field == BOUNDS_NONE) return null
    val parts = field.split(BOUNDS_SEPARATOR)
    return when (parts.first()) {
        "c" -> {
            require(parts.size == 2) { "malformed contract bounds" }
            ContractBounds.SingleContract(strictId(parts[1]))
        }
        "d" -> {
            require(parts.size == 3) { "malformed contract bounds" }
            ContractBounds.SingleContractDocumentType(strictId(parts[1]), strictUtf8(strictHexBytes(parts[2])))
        }
        "g" -> {
            require(parts.size == 2) { "malformed contract bounds" }
            ContractBounds.ContractGroup(strictId(parts[1]))
        }
        else -> throw IllegalArgumentException("unknown contract bounds kind")
    }
}

private fun strictId(hex: String): ByteArray =
    strictHexBytes(hex).also { require(it.size == CONTRACT_ID_SIZE) { "malformed contract bounds id" } }

private fun strictUtf8(bytes: ByteArray): String = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes))
        .toString()
} catch (e: java.nio.charset.CharacterCodingException) {
    throw IllegalArgumentException("malformed contract bounds document type", e)
}

private const val COMMITTED_ROWS_PREFIX = "v1;"
private const val COMMITTED_ROWS_PREFIX_V2 = "v2;"
private const val ROW_SEPARATOR = "|"
private const val FIELD_SEPARATOR = ","
private const val BOUNDS_SEPARATOR = ":"
private const val BOUNDS_NONE = "-"
private const val CONTRACT_ID_SIZE = 32

private fun strictInt(field: String): Int {
    require(field.isNotEmpty() && field.all { it in '0'..'9' }) { "malformed number" }
    return field.toInt()
}

private fun strictHexBytes(hex: String): ByteArray {
    require(hex.isNotEmpty() && hex.length % 2 == 0) { "malformed key data" }
    return ByteArray(hex.length / 2) { i ->
        val high = Character.digit(hex[2 * i], 16)
        val low = Character.digit(hex[2 * i + 1], 16)
        require(high >= 0 && low >= 0) { "malformed key data" }
        ((high shl 4) or low).toByte()
    }
}

// ── Production SDK calls (need libdash_sdk) ───────────────────────────

/**
 * The keys a new identity at [identityIndex] registers, port of the key half
 * of Swift's `prePersistIdentityKeysForRegistration(identityIndex:)` as
 * `IdentityRegistration.newIdentityKeys` describes it: Rust's own keys, each
 * private key passed to [store] under its `publicKeyHex` inside the set's
 * `use {}` (which zeroes them when it closes), then, when
 * [includeDashPayKeys] and the set takes it
 * ([org.dashfoundation.dashsdk.identity.NewIdentityKeySet.takesClassicalDashPayKeys],
 * Rust's answer for the protocol version the keys were derived at: false from
 * version 16, where the own keys already carry the key exchange keys and Rust
 * refuses the pair), the classical DashPay ENCRYPTION/DECRYPTION pair at
 * [RegistrationKeys.dashPayFirstKeyId]: the ECDSA keys at those key ids of the
 * same slot ([RegistrationKeys.DASHPAY_KEY_TYPE] at `(identityIndex, keyId)`),
 * from `previewRegistrationKeySet`, stored the same way.
 *
 * Nothing is sent. Throws whatever the SDK or [store] throws; every private
 * key it handled is zeroed on every exit.
 */
internal suspend fun deriveNewRegistrationKeys(
    manager: PlatformWalletManager,
    walletHandle: Long,
    identityIndex: Int,
    includeDashPayKeys: Boolean,
    store: IdentityKeyStore
): PreparedRegistrationKeys {
    val registration = manager.identityRegistration
    return registration.newIdentityKeys(walletHandle, manager.mnemonicResolverHandle, identityIndex).use { set ->
        check(set.identityIndex == identityIndex) {
            "new identity keys are for slot ${set.identityIndex}, expected $identityIndex"
        }
        check(set.size > 0) { "the SDK returned no keys for a new identity" }
        for (key in set.keys) store(key.publicKeyHex, key.privateKey)
        val ownRows = set.registrationRows()
        // Rust's answer, never inferred from the keys: where it is false a
        // registration carrying the pair is refused.
        val pairRows = if (includeDashPayKeys && set.takesClassicalDashPayKeys) {
            val firstKeyId = RegistrationKeys.dashPayFirstKeyId(ownRows)
            val previews = registration.previewRegistrationKeySet(
                walletHandle = walletHandle,
                mnemonicResolverHandle = manager.mnemonicResolverHandle,
                identityIndex = identityIndex,
                count = firstKeyId + RegistrationKeys.DASHPAY_KEY_COUNT
            )
            try {
                check(previews.size == firstKeyId + RegistrationKeys.DASHPAY_KEY_COUNT) {
                    "expected ${firstKeyId + RegistrationKeys.DASHPAY_KEY_COUNT} ECDSA keys, got ${previews.size}"
                }
                val pair = previews.subList(firstKeyId, firstKeyId + RegistrationKeys.DASHPAY_KEY_COUNT)
                check(pair.all { it.identityIndex == identityIndex }) { "DashPay keys derived for another slot" }
                for (key in pair) store(key.publicKeyHex, key.privateKey)
                dashPayPairRows(ownRows, pair.map { it.publicKey })
            } finally {
                previews.forEach { it.privateKey.fill(0) }
            }
        } else {
            emptyList()
        }
        PreparedRegistrationKeys(identityIndex, ownRows, ownRows + pairRows, set.fundingMinimumCredits)
    }
}

/**
 * Re-derives the private key of every row in [rows] (each by its own key type,
 * at `(identityIndex, keyId)`, with the row's data as the expected data, so
 * Rust hands back a key only when it is that row's key) and passes it to
 * [store] under the row's data hex. For a registration whose rows are already
 * fixed: a resume of a tracked asset lock, or a retry that must re-store its
 * keys. Throws when a row cannot be reproduced from this wallet's seed.
 */
internal suspend fun rederiveRegistrationKeys(
    manager: PlatformWalletManager,
    walletId: ByteArray,
    identityIndex: Int,
    rows: List<IdentityPubkey>,
    store: IdentityKeyStore
) {
    for (row in rows) {
        val (privateKey, publicKey) = manager.deriveIdentityKeyPair(
            walletId = walletId,
            keyType = row.keyType,
            identityIndex = identityIndex,
            keyIndex = row.keyId,
            expectedPublicKeyData = row.pubkeyBytes
        )
        try {
            check(publicKey.contentEquals(row.pubkeyBytes)) {
                "slot $identityIndex does not reproduce registration key #${row.keyId}"
            }
            store(hexOf(row.pubkeyBytes), privateKey)
        } finally {
            privateKey.fill(0)
        }
    }
}

/**
 * The own rows a pre-int05 build committed for [identityIndex]
 * ([legacyOwnRegistrationRows]), each private key passed to [store]. The four
 * ECDSA keys come from `previewRegistrationKeySet` at key ids 0..3, the same
 * derive those builds used.
 */
internal suspend fun deriveLegacyRegistrationKeys(
    manager: PlatformWalletManager,
    walletHandle: Long,
    identityIndex: Int,
    store: IdentityKeyStore
): List<IdentityPubkey> {
    val previews = manager.identityRegistration.previewRegistrationKeySet(
        walletHandle = walletHandle,
        mnemonicResolverHandle = manager.mnemonicResolverHandle,
        identityIndex = identityIndex,
        count = LEGACY_OWN_KEY_COUNT
    )
    try {
        check(previews.size == LEGACY_OWN_KEY_COUNT) {
            "expected $LEGACY_OWN_KEY_COUNT legacy keys, got ${previews.size}"
        }
        check(previews.all { it.identityIndex == identityIndex }) { "legacy keys derived for another slot" }
        for (key in previews) store(key.publicKeyHex, key.privateKey)
        return legacyOwnRegistrationRows(previews.map { it.publicKey })
    } finally {
        previews.forEach { it.privateKey.fill(0) }
    }
}
