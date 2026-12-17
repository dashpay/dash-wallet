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

import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata

/**
 * Resolves a txid against the Kotlin SDK's transaction store, for the metadata
 * provider. A transaction the SDK found on its own (a DashPay one-way-contact
 * receive found by the contact backfill, any post-cutover tx) is absent from
 * the held dashj wallet, so the provider cannot derive a metadata row from a
 * dashj Transaction and would otherwise drop that tx's metadata.
 *
 * Kept narrow (no SDK or dashj types) so the provider stays host-JVM testable.
 */
interface SdkTxMetadataSource {
    /**
     * A default (no memo, no user-set category) metadata row for [txId] built
     * from the SDK's stored transaction, or null when the SDK store is not
     * open or does not hold the transaction. Must be cheap: the provider may
     * call it once per platform metadata document during a sync.
     */
    suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata?

    /**
     * [defaultMetadataFor] for many txids at once, for bulk imports such as a
     * platform metadata sync. Keyed by txid; a txid the SDK store does not hold
     * is absent. Shares one wallet pass across the batch, so the cost grows with
     * the batch size, not batch size × wallet-wide work per txid.
     */
    suspend fun defaultMetadataFor(txIds: Collection<TxId>): Map<TxId, TransactionMetadata>

    /**
     * Whether the SDK store holds [txId]. Unlike [defaultMetadataFor], which reads
     * "not held" and "could not look" both as null, this keeps them apart, for a
     * caller that may only act on a positive [SdkTxPresence.ABSENT]. Never starts
     * the SDK.
     */
    suspend fun presenceOf(txId: TxId): SdkTxPresence

    /**
     * The addresses [txId] spends from and pays to as its detail shows them (the wallet's
     * addresses of the spent inputs; the destinations, or the wallet's receiving addresses),
     * or null when the SDK store cannot serve the transaction.
     */
    suspend fun addressesOf(txId: TxId): SdkTxAddresses? = null
}

/** Answer of [SdkTxMetadataSource.addressesOf]. */
data class SdkTxAddresses(val inputAddresses: List<String>, val outputAddresses: List<String>)

/** Answer of [SdkTxMetadataSource.presenceOf]. */
enum class SdkTxPresence {
    /** The SDK store holds the transaction. */
    HELD,

    /** The SDK store is open and does not hold the transaction. */
    ABSENT,

    /** The SDK store is not open or the lookup failed: nothing is known. */
    UNAVAILABLE
}
