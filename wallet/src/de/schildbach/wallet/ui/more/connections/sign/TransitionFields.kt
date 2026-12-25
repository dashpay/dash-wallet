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

import org.bitcoinj.core.Base58
import java.math.BigInteger

/** Where credits of a [TransitionFields.ToAddresses] go: a Platform address, as rs-dpp stores it. */
class AddressOutput(val isScriptHash: Boolean, val hash: ByteArray, val credits: BigInteger)

/** The material fields of the identity-signed kinds the SDK names but does not describe. */
sealed class TransitionFields {
    abstract val identityId: String

    /**
     * [outputScript] is null when the credits go to the masternode's registered payout address.
     * [maxCoreFee] is what the payout can cost on Core, in duffs.
     */
    class Withdrawal(
        override val identityId: String,
        val credits: BigInteger,
        val outputScript: ByteArray?,
        val maxCoreFee: Long
    ) : TransitionFields()

    class ToAddresses(override val identityId: String, val outputs: List<AddressOutput>) : TransitionFields()

    /** Who receives the shielded notes is encrypted, so the wallet cannot tell. */
    class Shield(override val identityId: String, val credits: BigInteger) : TransitionFields()

    class KeyLimits(
        override val identityId: String,
        val keyId: Long,
        val budgetCredits: BigInteger?,
        val expiresAt: BigInteger?
    ) : TransitionFields()
}

/**
 * Reads [TransitionFields] from bytes the SDK has already checked, signed or not. The layout is rs-dpp's
 * consensus encoding (bincode, big-endian, variable-length integers), which is fixed for each kind and
 * version. Anything else is null, never a guess: the sheet then relies on the decoded fields alone.
 */
internal fun transitionFields(transition: ByteArray): TransitionFields? = try {
    val reader = BincodeReader(transition)
    val kind = reader.byte()
    val version = reader.byte()
    when {
        kind == KIND_WITHDRAWAL && version <= 1 -> withdrawal(reader, version)
        kind == KIND_TO_ADDRESSES && version == 0 -> toAddresses(reader)
        // The proof and the notes follow, which say nothing the sheet can show.
        kind == KIND_SHIELD && version == 0 -> TransitionFields.Shield(reader.id(), reader.varint())
        kind == KIND_KEY_LIMITS && version == 0 -> keyLimits(reader)
        else -> null
    }
} catch (e: IllegalArgumentException) {
    null
} catch (e: ArithmeticException) {
    null
}

private const val KIND_WITHDRAWAL = 5
private const val KIND_TO_ADDRESSES = 9
private const val KIND_SHIELD = 21
private const val KIND_KEY_LIMITS = 23
private const val HASH_BYTES = 20

/** The size Platform charges the payout of a withdrawal for (`ASSET_UNLOCK_TX_SIZE`). */
private const val PAYOUT_BYTES = 190L
private const val MAX_OUTPUTS = 1_000

private fun withdrawal(reader: BincodeReader, version: Int): TransitionFields.Withdrawal {
    val identity = reader.id()
    val credits = reader.varint()
    val coreFeePerByte = reader.varint().longValueExact()
    // The pooling.
    reader.varint()
    val script = if (version == 0 || reader.option()) reader.bytes(reader.length()) else null
    reader.varint()
    reader.end()
    val maxCoreFee = Math.multiplyExact(PAYOUT_BYTES, coreFeePerByte)
    return TransitionFields.Withdrawal(identity, credits, script, maxCoreFee)
}

private fun toAddresses(reader: BincodeReader): TransitionFields.ToAddresses {
    val identity = reader.id()
    val count = reader.length()
    require(count in 1..MAX_OUTPUTS) { "Unexpected number of outputs" }
    val outputs = List(count) {
        val type = reader.byte()
        require(type <= 1) { "Unknown address type" }
        AddressOutput(type == 1, reader.bytes(HASH_BYTES), reader.varint())
    }
    reader.varint()
    reader.end()
    return TransitionFields.ToAddresses(identity, outputs)
}

private fun keyLimits(reader: BincodeReader): TransitionFields.KeyLimits {
    val identity = reader.id()
    reader.varint()
    val keyId = reader.varint().longValueExact()
    val budget = if (reader.option()) reader.varint() else null
    val expiresAt = if (reader.option()) reader.varint() else null
    reader.end()
    return TransitionFields.KeyLimits(identity, keyId, budget, expiresAt)
}

private class BincodeReader(private val bytes: ByteArray) {
    private var position = 0

    fun byte(): Int {
        require(position < bytes.size) { "Truncated" }
        return bytes[position++].toInt() and 0xff
    }

    fun bytes(size: Int): ByteArray {
        require(size >= 0 && size <= bytes.size - position) { "Truncated" }
        return bytes.copyOfRange(position, position + size).also { position += size }
    }

    fun id(): String = Base58.encode(bytes(ID_BYTES))

    /** bincode's varint: one byte up to 250, then a marker for a u16, u32 or u64. */
    fun varint(): BigInteger {
        val size = when (val first = byte()) {
            in 0..250 -> return BigInteger.valueOf(first.toLong())
            251 -> 2
            252 -> 4
            253 -> 8
            else -> throw IllegalArgumentException("Unexpected integer")
        }
        return BigInteger(1, bytes(size))
    }

    fun length(): Int = varint().let {
        require(it.bitLength() < 31) { "Unexpected length" }
        it.toInt()
    }

    fun option(): Boolean = when (byte()) {
        0 -> false
        1 -> true
        else -> throw IllegalArgumentException("Unexpected option")
    }

    /** The fee increase, key id and signature, which is empty before signing, and nothing after them. */
    fun end() {
        varint()
        varint()
        bytes(length())
        require(position == bytes.size) { "Unexpected end" }
    }

    private companion object {
        const val ID_BYTES = 32
    }
}
