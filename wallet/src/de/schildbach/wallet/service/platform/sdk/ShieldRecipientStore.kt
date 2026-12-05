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

import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig

/** Raw Orchard payment address length (11-byte diversifier + 32-byte pk_d). */
private const val ORCHARD_RAW_ADDRESS_BYTES = 43

/** `asset_locks.statusRaw` values after which Platform has consumed the lock (consumed / completed). */
private const val ASSET_LOCK_STATUS_CONSUMED_RAW = 4
private const val ASSET_LOCK_STATUS_COMPLETED_RAW = 6

/** Whether an asset lock's `statusRaw` says Platform consumed it (4 consumed, 6 completed). Pure. */
internal fun isShieldLockConsumed(statusRaw: Int?): Boolean =
    statusRaw == ASSET_LOCK_STATUS_CONSUMED_RAW || statusRaw == ASSET_LOCK_STATUS_COMPLETED_RAW

/**
 * What the app knows about the owner of a Core → Shielded asset lock's recipient
 * (`AssetLockFundingType::AssetLockShieldedAddressTopUp`, funding type 5): the funding
 * type cannot tell a lock into the wallet's own pool from a payment to someone else's
 * Orchard address, so the app keeps its own evidence.
 *
 * Hex values are lowercase: recipients and own addresses are the raw 43 Orchard bytes,
 * lock txids are DISPLAY-order. Address data: never logged, never in [toString].
 */
internal data class ShieldRecipientRecord(
    /** Recipients a Core → Shielded External Send paid (written before the lock was built). */
    val externalRecipients: Set<String> = emptySet(),
    /** Display txids of the locks those sends built. */
    val externalLockTxids: Set<String> = emptySet(),
    /** The wallet's own Orchard addresses the app has derived (its default address). */
    val ownAddresses: Set<String> = emptySet(),
    /** A Core → Shielded External Send is inside its SDK call right now (or was killed there). */
    val externalSendInFlight: Boolean = false
) {
    override fun toString(): String =
        "ShieldRecipientRecord(external=${externalRecipients.size}, lockTxids=${externalLockTxids.size}, " +
            "own=${ownAddresses.size}, inFlight=$externalSendInFlight)"

    companion object {
        /**
         * Validate the stored sets: a malformed entry is a corrupt record, never "absent", so
         * the caller fails closed (the history row keeps the kind it shows).
         */
        fun decode(
            externalRecipients: Set<String>?,
            externalLockTxids: Set<String>?,
            ownAddresses: Set<String>?,
            externalSendInFlight: Boolean?
        ): ShieldRecipientRecord {
            val recipients = externalRecipients.orEmpty()
            val txids = externalLockTxids.orEmpty()
            val own = ownAddresses.orEmpty()
            check(recipients.all { isLowerHex(it, ORCHARD_RAW_ADDRESS_BYTES * 2) }) { "malformed external shield recipient" }
            check(txids.all { isLowerHex(it, 64) }) { "malformed external shield lock txid" }
            check(own.all { isLowerHex(it, ORCHARD_RAW_ADDRESS_BYTES * 2) }) { "malformed own shielded address" }
            return ShieldRecipientRecord(recipients, txids, own, externalSendInFlight == true)
        }

        private fun isLowerHex(value: String, length: Int): Boolean =
            value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/**
 * Durable evidence of whose Orchard address a Core → Shielded asset lock pays — the
 * classification [AssetLockKindResolver] reads for funding type 5 (see [classifyShieldLock]).
 * Every call throws when the store cannot be read or written; [read] also throws on a
 * malformed record. A wallet wipe clears it.
 */
internal interface ShieldRecipientStore {
    suspend fun read(): ShieldRecipientRecord

    /**
     * Before a Core → Shielded External Send hands its lock to the SDK: in ONE durable
     * transaction, record [recipientRaw43] as a third party's address and mark the send in
     * flight. Returns only once durable; the send must not start when this throws.
     */
    suspend fun beginExternalSend(recipientRaw43: ByteArray)

    /**
     * After the SDK call returned (any outcome): in one transaction, record the lock it
     * built ([lockTxDisplayHex], null when it cannot be named) and clear the in-flight mark.
     */
    suspend fun endExternalSend(lockTxDisplayHex: String?)

    /** Record [raw43] as one of the wallet's own Orchard addresses (idempotent). */
    suspend fun recordOwnAddress(raw43: ByteArray)
}

/**
 * The Core → Shielded lock's kind from its recorded recipient and the app's evidence —
 * dashwallet-ios `ShieldedTxLookup` parity, with the app record standing in for
 * `is_own_shielded_address` (no Kotlin binding):
 * - the recipient is a known own address → [AssetLockKind.SHIELD] (own wins, as on iOS);
 * - the lock txid or its recipient is recorded as an External Send's → [AssetLockKind.SHIELD_EXTERNAL];
 * - any other recorded recipient → [AssetLockKind.SHIELD_UNDECIDED] (never guessed external
 *   from inequality: an own address with another diversifier would be mislabelled) — or null,
 *   "cannot decide now", while the app knows none of its own addresses yet;
 * - no recorded recipient → SHIELD (a lock tracked before the SDK recorded recipients, iOS's
 *   "Internal Transfer" reading), except while an External Send is in flight and the lock is
 *   not consumed: the SDK writes the recipient after the lock row, and that window must not
 *   read as an internal transfer → SHIELD_UNDECIDED.
 * Pure — host-testable.
 */
internal fun classifyShieldLock(
    lockTxDisplayHex: String,
    recipientRaw43: ByteArray?,
    maxStatusRaw: Int?,
    record: ShieldRecipientRecord
): AssetLockKind? {
    val recipientHex = recipientRaw43?.let { raw ->
        if (raw.size != ORCHARD_RAW_ADDRESS_BYTES) return AssetLockKind.SHIELD_UNDECIDED
        wireHexOf(raw)
    }
    if (recipientHex != null && recipientHex in record.ownAddresses) return AssetLockKind.SHIELD
    if (lockTxDisplayHex.lowercase() in record.externalLockTxids) return AssetLockKind.SHIELD_EXTERNAL
    if (recipientHex != null) {
        if (recipientHex in record.externalRecipients) return AssetLockKind.SHIELD_EXTERNAL
        return if (record.ownAddresses.isEmpty()) null else AssetLockKind.SHIELD_UNDECIDED
    }
    return if (record.externalSendInFlight && !isShieldLockConsumed(maxStatusRaw)) {
        AssetLockKind.SHIELD_UNDECIDED
    } else {
        AssetLockKind.SHIELD
    }
}

/**
 * [ShieldRecipientStore] over [DashPayConfig.EXTERNAL_SHIELD_RECIPIENTS],
 * [DashPayConfig.EXTERNAL_SHIELD_LOCK_TXIDS], [DashPayConfig.EXTERNAL_SHIELD_SEND_IN_FLIGHT]
 * and [DashPayConfig.OWN_SHIELDED_ADDRESSES]; a wallet wipe clears them (DashPayConfig's
 * default `clearAll`).
 */
internal class DashPayConfigShieldRecipientStore(private val config: DashPayConfig) : ShieldRecipientStore {
    override suspend fun read(): ShieldRecipientRecord = ShieldRecipientRecord.decode(
        config.getPreservingErrors(DashPayConfig.EXTERNAL_SHIELD_RECIPIENTS),
        config.getPreservingErrors(DashPayConfig.EXTERNAL_SHIELD_LOCK_TXIDS),
        config.getPreservingErrors(DashPayConfig.OWN_SHIELDED_ADDRESSES),
        config.getPreservingErrors(DashPayConfig.EXTERNAL_SHIELD_SEND_IN_FLIGHT)
    )

    override suspend fun beginExternalSend(recipientRaw43: ByteArray) {
        require(recipientRaw43.size == ORCHARD_RAW_ADDRESS_BYTES) { "not a raw Orchard address" }
        val hex = wireHexOf(recipientRaw43)
        config.editPreferences { prefs ->
            prefs[DashPayConfig.EXTERNAL_SHIELD_RECIPIENTS] =
                prefs[DashPayConfig.EXTERNAL_SHIELD_RECIPIENTS].orEmpty() + hex
            prefs[DashPayConfig.EXTERNAL_SHIELD_SEND_IN_FLIGHT] = true
        }
    }

    override suspend fun endExternalSend(lockTxDisplayHex: String?) {
        val txid = lockTxDisplayHex?.lowercase()?.takeIf { hex ->
            hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }
        }
        config.editPreferences { prefs ->
            if (txid != null) {
                prefs[DashPayConfig.EXTERNAL_SHIELD_LOCK_TXIDS] =
                    prefs[DashPayConfig.EXTERNAL_SHIELD_LOCK_TXIDS].orEmpty() + txid
            }
            prefs.remove(DashPayConfig.EXTERNAL_SHIELD_SEND_IN_FLIGHT)
        }
    }

    override suspend fun recordOwnAddress(raw43: ByteArray) {
        require(raw43.size == ORCHARD_RAW_ADDRESS_BYTES) { "not a raw Orchard address" }
        val hex = wireHexOf(raw43)
        // Read first: the address is recorded on every bring-up, and an unchanged set
        // needs no DataStore write.
        if (hex in config.getPreservingErrors(DashPayConfig.OWN_SHIELDED_ADDRESSES).orEmpty()) return
        config.editPreferences { prefs ->
            prefs[DashPayConfig.OWN_SHIELDED_ADDRESSES] = prefs[DashPayConfig.OWN_SHIELDED_ADDRESSES].orEmpty() + hex
        }
    }
}

/** In-memory [ShieldRecipientStore]: the host-test default, holding nothing. */
internal class InMemoryShieldRecipientStore(
    @Volatile var record: ShieldRecipientRecord = ShieldRecipientRecord(),
    /** When set, every call throws it (a store that cannot be read or written). */
    @Volatile var failure: Throwable? = null
) : ShieldRecipientStore {
    override suspend fun read(): ShieldRecipientRecord {
        failure?.let { throw it }
        return record
    }

    override suspend fun beginExternalSend(recipientRaw43: ByteArray) {
        failure?.let { throw it }
        record = record.copy(
            externalRecipients = record.externalRecipients + wireHexOf(recipientRaw43),
            externalSendInFlight = true
        )
    }

    override suspend fun endExternalSend(lockTxDisplayHex: String?) {
        failure?.let { throw it }
        record = record.copy(
            externalLockTxids = record.externalLockTxids + listOfNotNull(lockTxDisplayHex?.lowercase()),
            externalSendInFlight = false
        )
    }

    override suspend fun recordOwnAddress(raw43: ByteArray) {
        failure?.let { throw it }
        record = record.copy(ownAddresses = record.ownAddresses + wireHexOf(raw43))
    }
}
