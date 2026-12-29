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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet_test.R
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.transactions.TransactionCategory
import org.dashfoundation.dashsdk.keywallet.DecodedTransaction
import org.dashfoundation.dashsdk.keywallet.TransactionDecoder
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.WalletTransaction
import org.dashfoundation.dashsdk.persistence.entities.TransactionEntity
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

// ── Neutral detail model (no SDK JNI types, no dashj Transaction) ─────

/**
 * A NEUTRAL, dashj-free detail view of one SDK-persisted L1 transaction —
 * the Step B1 replacement for the tx-detail sheet's dashj `Transaction`
 * lookup when the transaction exists ONLY in the SDK (post-cutover
 * receives/sends the held dashj wallet never saw — the "blank detail
 * sheet" gap).
 *
 * Every field is honestly derivable from the SDK's Room row
 * (`TransactionEntity`), its TXO rows, and the consensus decode of the
 * stored raw bytes (`TransactionDecoder`). Fields dashj derived from live
 * confidence (peer broadcast counts, confirmation depth, exchange rate at
 * send time) have NO honest SDK source and are deliberately absent.
 */
data class SdkTxDetail(
    /** DISPLAY-order (byte-reversed) txid hex — `Sha256Hash.toString()` convention. */
    val txIdDisplayHex: String,
    /** Signed net effect on the wallet in duffs (positive=received, negative=sent incl. fee). */
    val netAmountDuffs: Long,
    /**
     * Fee in duffs when honestly derivable: the SDK-recorded fee
     * (self-authored sends), else Σ(inputs) − Σ(outputs) when EVERY spent
     * input is a wallet-known TXO; null otherwise (e.g. incoming txs,
     * whose input values the wallet never tracked).
     */
    val feeDuffs: Long?,
    /** Epoch-millis of first observation (or the block timestamp), 0 when unknown. */
    val timestampMs: Long,
    /** SDK-recorded lock/confirmation knowledge (`transactions.context`). */
    val status: L1TxUiStatus,
    val direction: L1TxUiDirection,
    /** Sender-side addresses to show ("Sent from"): wallet TXO addresses of the spent inputs. */
    val inputAddresses: List<String>,
    /** Destination addresses to show ("Sent to" / "Received at"), direction-filtered. */
    val outputAddresses: List<String>,
    /** True when the decoded transaction carries at least one OP_RETURN output. */
    val hasOpReturn: Boolean,
    /**
     * True when the raw bytes could not be consensus-decoded (unexpected —
     * logged upstream); amounts/time/status above still come from the Room
     * row, but the address lists are empty and [hasOpReturn] is false.
     */
    val decodeFailed: Boolean = false,
    /**
     * The Platform-funding role of this transaction when it is a wallet-authored
     * asset lock the app-side records identify (identity upgrade / top-up /
     * invite / Platform-address or third-party shielded send). The SDK records these as INTERNAL
     * moves; classified app-side so the detail sheet renders "sent to" + the
     * kind's title instead of the "moved internally to" internal-move
     * presentation. Null for a plain move.
     */
    val assetLockKind: AssetLockKind? = null,
    /**
     * The Core → Shielded lock of a payment to an address not provably the wallet's own
     * ([AssetLockKind.isShieldSend]): its recorded recipient and lock amount, which the
     * sheet shows as "Amount locked" and To. Null for every other transaction, or when
     * the lock could not be read.
     */
    val shieldLock: ShieldLockDetail? = null,
    /**
     * True when [outputAddresses] came back empty specifically because
     * ownership of an OUTGOING output could not be resolved — a known
     * output's TXO mirror row hasn't landed yet, or the bound-wallet count
     * is ambiguous ([ownershipUnknown], both DW-1659's own guard and the
     * pre-existing #1655 case it reuses the flag from). Both are transient:
     * a reload can resolve them once the mirror write lands or the wallet
     * binding settles, unlike the permanent withholding for an undecodable
     * payment output. False (not withheld, or withheld for a reason a
     * reload cannot fix) by default.
     */
    val recipientsPendingMirror: Boolean = false,
    /**
     * The identity (base58, in full) a Core → Identity top-up of an identity not provably the
     * wallet's own pays ([AssetLockKind.isIdentitySend]): the sheet's To. Null for every other
     * transaction, or when the lock could not be read.
     */
    val identityRecipient: String? = null,
    /**
     * True when the lock's recipient ([shieldLock] / [identityRecipient]) of a payment that shows
     * one could not be read this time: unknown, not "none recorded". Transient: the feed keeps the
     * recipient it already shows and reads again on its backoff ([sdkTxDetailFeed]).
     */
    val lockRecipientUnread: Boolean = false,
    /**
     * True when the asset-lock kind could not be decided this time
     * ([AssetLockKindUnavailableException]; [assetLockKind] is then its fallback, or null):
     * unknown, not "not a lock". Transient: the feed keeps the kind and recipient it already
     * shows and reads again on its backoff ([sdkTxDetailFeed]).
     */
    val assetLockKindUnread: Boolean = false
) {
    /** True when the wallet's balance decreased (sent / internal move). */
    val isSent: Boolean get() = netAmountDuffs < 0 || direction == L1TxUiDirection.OUTGOING ||
        direction == L1TxUiDirection.INTERNAL || direction == L1TxUiDirection.COINJOIN

    /**
     * True when every displayed output pays the wallet back (internal move).
     * An identified asset-lock funding tx ([assetLockKind]) is NOT an internal
     * move for display — it funds a Platform action, so it renders "sent to".
     */
    val isInternal: Boolean get() = assetLockKind == null &&
        (direction == L1TxUiDirection.INTERNAL || direction == L1TxUiDirection.COINJOIN)
}

/**
 * How the L1 detail sheet presents a Core → Shielded payment to an address not provably
 * the wallet's own (dashwallet-ios `TxDetailModel` parity): the heading "Amount locked",
 * the lock amount (the shielded pool fee included — what was locked, not what the
 * recipient received) and the full recipient address as To.
 */
internal data class ShieldSendSheet(
    val headingRes: Int,
    val amountDuffs: Long,
    /** The full recipient address; null when the SDK recorded none (the sheet keeps its outputs). */
    val toAddress: String?
)

/**
 * [ShieldSendSheet] of this detail, or null when it is not a sent Core → Shielded payment
 * ([AssetLockKind.isShieldSend]). Without a readable lock the amount is the transaction's
 * own. Pure — host-testable.
 */
internal fun SdkTxDetail.shieldSendSheet(): ShieldSendSheet? {
    if (!isSent || assetLockKind?.isShieldSend != true) return null
    return ShieldSendSheet(
        headingRes = R.string.transaction_details_amount_locked,
        amountDuffs = shieldLock?.amountDuffs ?: kotlin.math.abs(netAmountDuffs),
        toAddress = shieldLock?.recipientAddress
    )
}

/**
 * The identity a sent Core → Identity top-up of an identity not provably the wallet's own
 * ([AssetLockKind.isIdentitySend]) pays, shown as the sheet's To (dashwallet-ios #1519
 * `TxDetailModel`), or null for every other transaction or an unreadable lock. Pure.
 */
internal fun SdkTxDetail.identitySendRecipient(): String? =
    identityRecipient?.takeIf { isSent && assetLockKind?.isIdentitySend == true }

/**
 * A minimal, default (no user-set category / no memo) [TransactionMetadata]
 * row for this SDK-only transaction, keyed by the neutral [TxId].
 *
 * This is the "insert path that takes the txid + value/type from the SDK
 * detail instead of a dashj wallet Transaction": the provider can neither
 * derive nor observe a metadata row for a tx the dashj wallet does not hold,
 * so callers hand this row in as the fallback to persist a user's edit
 * (tax category, memo) against. Its null [TransactionMetadata.taxCategory]
 * lets the sheet fall back to [TransactionMetadata.defaultTaxCategory]
 * (Income for a receive, Expense for a send) — identical to a dashj tx.
 */
fun SdkTxDetail.toDefaultMetadata(): TransactionMetadata =
    defaultSdkTxMetadata(txIdDisplayHex, netAmountDuffs, timestampMs, isSent)

/**
 * The same default row as [SdkTxDetail.toDefaultMetadata], built from the
 * list-shape record alone (no consensus decode, no TXO lookups). The sent/received
 * rule matches [SdkTxDetail.isSent].
 */
internal fun L1TxUiRecord.toDefaultMetadata(): TransactionMetadata = defaultSdkTxMetadata(
    txidHex,
    netAmountDuffs,
    timestampMs,
    isSent = netAmountDuffs < 0 || direction != L1TxUiDirection.INCOMING
)

/** The default row both [toDefaultMetadata] forms build: no memo, no user-set category. */
private fun defaultSdkTxMetadata(
    txIdDisplayHex: String,
    netAmountDuffs: Long,
    timestampMs: Long,
    isSent: Boolean
): TransactionMetadata = TransactionMetadata(
    TxId.wrap(txIdDisplayHex),
    timestampMs,
    Coin.valueOf(netAmountDuffs),
    if (isSent) TransactionCategory.Sent else TransactionCategory.Received
)

/**
 * Pure detail assembly — host-JVM unit-testable without Room or JNI.
 *
 * @param record the row's neutral list-shape (from [l1TxUiRecord]) — carries
 *   net amount, SDK-recorded fee, timestamp, status and direction.
 * @param decoded consensus decode of the stored raw bytes, or null when
 *   decoding failed (detail degrades to row-only fields).
 * @param myOutputAddresses addresses among this tx's outputs the wallet owns
 *   (its TXO rows for this txid).
 * @param inputTxoAddresses per decoded input: the spent TXO's address when
 *   the wallet owns/tracks it, else null. Parallel to `decoded.inputs`.
 * @param inputTxoValues per decoded input: the spent TXO's value in duffs
 *   when known, else null. Parallel to `decoded.inputs`.
 * @param inputTxoForeign per decoded input: true when the caller's resolved
 *   TXO is a contact's foreign mirror (the same verdict [inputTxoValues]
 *   already excludes from the fee) — its address is never shown as a sender
 *   address, not even via the decoded scriptSig hint. Defaults to "none
 *   foreign" for callers that never resolve a TXO at all. Parallel to
 *   `decoded.inputs`.
 */
internal fun buildSdkTxDetail(
    record: L1TxUiRecord,
    decoded: DecodedTransaction?,
    myOutputAddresses: Set<String>,
    inputTxoAddresses: List<String?>,
    inputTxoValues: List<Long?>,
    inputTxoForeign: List<Boolean> = emptyList(),
    // Platform-funding role when this internal move is an identified asset lock
    // (identity upgrade / top-up / invite), else null — see [SdkTxDetail.assetLockKind].
    assetLockKind: AssetLockKind? = null,
    // True when the caller could not resolve the foreign-contact TXO exclusion
    // (ambiguous/unbound SDK wallet, or the account/address read failed), in
    // which case the caller leaves [myOutputAddresses] EMPTY rather than guess —
    // unknown must not be read as "nothing to exclude" (the same principle the
    // project already applies to amounts). An OUTGOING send withholds its
    // recipient list via the check below; an INCOMING one withholds via
    // [myOutputAddresses] being empty, since its filter only ever admits a
    // provably-ours address. Either way, no foreign output is ever shown as ours.
    ownershipUnknown: Boolean = false,
    // The Core → Shielded lock of a [AssetLockKind.isShieldSend] payment, see [SdkTxDetail.shieldLock].
    shieldLock: ShieldLockDetail? = null,
    // The identity a [AssetLockKind.isIdentitySend] top-up pays, see [SdkTxDetail.identityRecipient].
    identityRecipient: String? = null,
    // The lock's recipient could not be read, see [SdkTxDetail.lockRecipientUnread].
    lockRecipientUnread: Boolean = false,
    // The asset-lock kind could not be decided, see [SdkTxDetail.assetLockKindUnread].
    assetLockKindUnread: Boolean = false
): SdkTxDetail {
    val outputs = decoded?.outputs.orEmpty()

    // Fee: the SDK-recorded fee wins; otherwise Σin−Σout ([derivedFeeDuffs]).
    val fee = record.feeDuffs ?: derivedFeeDuffs(decoded, inputTxoValues)

    val allOutputAddresses = outputs.mapNotNull { it.address }.distinct()
    // Checked for OUTGOING only, but hoisted above the `when` so
    // `recipientsPendingMirror` below can tell "withheld because a mirror
    // write is still in flight" (reload-able) apart from "withheld because
    // an output's address could never be resolved" (permanent).
    val hasUnresolvedPaymentOutput = outputs.any {
        it.address == null && it.scriptPubkey.firstOrNull() != OP_RETURN
    }
    val outputAddresses = when (record.direction) {
        L1TxUiDirection.OUTGOING -> {
            // External recipients; when every output pays the wallet back
            // (entirely-self move) fall back to all addresses — the same
            // display dashj's "moved internally to" list produces. But a
            // non-standard PAYMENT output (e.g. P2PK — Address::from_script
            // has no P2PK arm, so its address comes back null and is dropped
            // by mapNotNull above) must not be mistaken for "entirely self",
            // even when SOME OTHER output did resolve: a partially-resolved
            // `external` is just as unsafe to present as an empty one, since
            // the unresolved recipient would be silently dropped rather than
            // shown via the caller's dashj-derived fallback (which does
            // resolve P2PK) — so the unresolved check is checked first and
            // wins regardless of `external`'s size. OP_RETURN outputs are
            // excluded from that check — they are known data-only outputs,
            // not unresolved recipients.
            val external = allOutputAddresses.filter { it !in myOutputAddresses }
            when {
                hasUnresolvedPaymentOutput || ownershipUnknown -> emptyList()
                external.isNotEmpty() -> external
                else -> allOutputAddresses
            }
        }
        L1TxUiDirection.INTERNAL, L1TxUiDirection.COINJOIN -> allOutputAddresses
        // Received: only the outputs that are provably ours. No fallback —
        // showing the sender's change address as "received at" would lie.
        L1TxUiDirection.INCOMING -> allOutputAddresses.filter { it in myOutputAddresses }
    }
    val recipientsPendingMirror = record.direction == L1TxUiDirection.OUTGOING &&
        ownershipUnknown && !hasUnresolvedPaymentOutput

    // Sender addresses: shown for wallet-authored spends only (dashj detail
    // parity — a received tx shows no "from"). Wallet TXO rows are the
    // authoritative source; the decoded P2PKH scriptSig hint fills gaps for
    // our own inputs (self-authored, so the hint is our own address), and
    // is never used for INCOMING txs where it would be an unauthenticated
    // third-party claim. A known-foreign input (contact's mirror TXO) is
    // dropped outright — the hint is skipped for it too, since restoring it
    // would show a non-wallet address as if it funded this spend; the hint
    // still fills in for a genuinely unresolved input (no TXO row at all).
    val inputAddresses = if (record.direction == L1TxUiDirection.INCOMING || decoded == null) {
        emptyList()
    } else {
        decoded.inputs.mapIndexedNotNull { i, input ->
            if (inputTxoForeign.getOrNull(i) == true) null
            else inputTxoAddresses.getOrNull(i) ?: input.address
        }.distinct()
    }

    return SdkTxDetail(
        txIdDisplayHex = record.txidHex,
        netAmountDuffs = record.netAmountDuffs,
        feeDuffs = fee,
        timestampMs = record.timestampMs,
        status = record.status,
        direction = record.direction,
        inputAddresses = inputAddresses,
        outputAddresses = outputAddresses,
        hasOpReturn = outputs.any { it.scriptPubkey.firstOrNull() == OP_RETURN },
        decodeFailed = decoded == null,
        assetLockKind = assetLockKind,
        shieldLock = shieldLock?.takeIf { assetLockKind?.isShieldSend == true },
        recipientsPendingMirror = recipientsPendingMirror,
        identityRecipient = identityRecipient?.takeIf { assetLockKind?.isIdentitySend == true },
        lockRecipientUnread = lockRecipientUnread,
        assetLockKindUnread = assetLockKindUnread
    )
}

private const val OP_RETURN = 0x6a.toByte()

/**
 * Σin−Σout of [decoded], but ONLY when every input's spent value is
 * wallet-known ([inputTxoValues], parallel to `decoded.inputs`): a single
 * unknown input makes the subtraction meaningless. A negative result means
 * inconsistent data — null rather than a fabricated fee. Input TXO values are
 * known before the send confirms, so this also covers a pending send whose
 * store fee is still NULL.
 */
internal fun derivedFeeDuffs(decoded: DecodedTransaction?, inputTxoValues: List<Long?>): Long? =
    if (decoded != null && decoded.inputs.isNotEmpty() &&
        inputTxoValues.size == decoded.inputs.size && inputTxoValues.all { it != null }
    ) {
        (inputTxoValues.filterNotNull().sum() - decoded.outputs.sumOf { it.valueDuffs })
            .takeIf { it >= 0 }
    } else {
        null
    }

/**
 * The true signed wallet net of a transaction whose plain send/receive
 * history row ([cachedValue], non-zero) overrides the SDK record's direction
 * and amount in the detail sheet — so a sent amount renders the dashj way:
 * |net| as the amount, the fee shown separately.
 *
 * - A receive's cached value IS its net.
 * - A contact send's cached value is taken as the engine's signed net
 *   ([SdkTxContactResolver.signedNetsFor]: owned outputs − owned inputs, fee
 *   included). That is only usually right — a contact row written before the
 *   engine net was known holds the fee-free principal — so [SdkTxDetailProvider]
 *   uses this only when it has no walker record to read the net from.
 * - A row still holding the record's fee-included net (cached before the fee
 *   was known, and not yet corrected by [withoutCachedFee]) is the net too.
 * - Every other send is cached as its principal only
 *   ([L1TxUiRecord.sentValueWithoutFeeDuffs]): the net is −(|principal| + fee).
 *
 * The middle two used to be indistinguishable from the last only because the
 * store's fee column was always NULL; once the walker persists recovered fees
 * (D-M-01), adding the fee to them would count it twice. Pure — host-testable.
 */
internal fun detailSignedNet(cachedValue: Long, isContactRow: Boolean, record: L1TxUiRecord): Long = when {
    cachedValue > 0L -> cachedValue
    isContactRow -> cachedValue
    cachedValue == record.netAmountDuffs -> cachedValue
    else -> -(kotlin.math.abs(cachedValue) + (record.feeDuffs ?: 0L))
}

/**
 * The bound SDK wallet's record for [displayHex] through [SdkTxStoreWalker.recordFor],
 * or null when the manager is not up, no single wallet is bound, the tx is not
 * the wallet's, or the read fails. The detail sheet then uses the bound wallet's
 * accounting row ([walletStoreRecordOf]), and shows nothing when that is missing too.
 *
 * The lookup reattributes like any walk, so it can rewrite the stored net;
 * [onStoredNetsRepaired] is the walker's report of that (production:
 * [L1ShadowSyncService.storedNetsRepaired]).
 */
internal suspend fun boundWalletRecordOrNull(
    sdkService: DashSdkService,
    db: DashDatabase,
    displayHex: String,
    onStoredNetsRepaired: (Int) -> Unit
): L1TxUiRecord? = try {
    val walletId = sdkService.walletManagerOrNull()?.wallets?.value?.keys?.singleOrNull()?.let(::walletIdFromHex)
    walletId?.let {
        withContext(Dispatchers.IO) {
            SdkTxStoreWalker(db, it, onStoredNetsRepaired = onStoredNetsRepaired).recordFor(displayHex)
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
        .warn("wallet record lookup failed for {}; using the store row", displayHex, t)
    null
}

/**
 * Batch [boundWalletRecordOrNull]: one walker and one [SdkTxStoreWalker.recordsByHex]
 * pass for all of [displayHexes], keyed by lowercase display hex. Empty when the
 * manager is not up, no single wallet is bound, or the read fails. Repaired
 * stored nets go to [onStoredNetsRepaired], as in [boundWalletRecordOrNull].
 */
internal suspend fun boundWalletRecordsOrEmpty(
    sdkService: DashSdkService,
    db: DashDatabase,
    displayHexes: Collection<String>,
    onStoredNetsRepaired: (Int) -> Unit
): Map<String, L1TxUiRecord> = try {
    val walletId = sdkService.walletManagerOrNull()?.wallets?.value?.keys?.singleOrNull()?.let(::walletIdFromHex)
    walletId?.let {
        withContext(Dispatchers.IO) {
            SdkTxStoreWalker(db, it, onStoredNetsRepaired = onStoredNetsRepaired).recordsByHex(displayHexes)
        }
    } ?: emptyMap()
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
        .warn("batch wallet record lookup failed for {} txid(s); using the store rows", displayHexes.size, t)
    emptyMap()
}

/**
 * The bound SDK wallet's own view of the stored transactions [wireTxids]
 * (platform#7456, `TransactionDao.getWalletTransactions`): each shared
 * `transactions` row with THIS wallet's amount, direction and fee, which stay
 * null until Rust writes the wallet's accounting row. Only the transactions the
 * wallet has a part in come back.
 *
 * Empty when the manager is not up or not exactly one wallet is loaded (a
 * post-restore orphan not pruned yet): no wallet's figures rather than a guess
 * at which wallet's. Callers treat a missing row as unknown, never as zero.
 */
internal suspend fun boundWalletTransactions(
    sdkService: DashSdkService,
    db: DashDatabase,
    wireTxids: List<ByteArray>
): List<WalletTransaction> {
    if (wireTxids.isEmpty()) return emptyList()
    val walletId = sdkService.walletManagerOrNull()?.wallets?.value?.keys?.singleOrNull()
        ?.let(::walletIdFromHex) ?: return emptyList()
    return db.transactionDao().getWalletTransactions(walletId, wireTxids)
}

/**
 * The neutral record of [tx] as its wallet sees it, or null while Rust has not
 * written the wallet's accounting row (amount or direction unknown): unknown,
 * never a 0 amount or a guessed direction. Its fee is the wallet's own, null for
 * a payment it did not fund in full.
 */
internal fun walletStoreRecordOf(tx: WalletTransaction): L1TxUiRecord? {
    val net = tx.netAmount ?: return null
    val direction = tx.direction ?: return null
    return l1TxUiRecord(
        txidWireBytes = tx.record.txid,
        netAmountDuffs = net,
        feeDuffs = tx.fee,
        contextCode = tx.record.context,
        directionCode = direction,
        firstSeenSec = tx.record.firstSeen,
        blockTimestampSec = tx.record.blockTimestamp
    )
}

/**
 * Whether [entity] is the SDK's TXO-parent stub ([L1TxUiRecord.isStoreStub]): no
 * timestamp at all, written when an output lands before its transaction. Read from
 * the shared row, so it needs no wallet accounting.
 */
internal fun isStoreStubRow(entity: TransactionEntity): Boolean =
    entity.firstSeen <= 0L && entity.blockTimestamp <= 0

/** Display-order txid hex → 32 wire-order bytes, or null when malformed. */
internal fun displayTxIdToWireBytes(txIdDisplayHex: String): ByteArray? {
    if (txIdDisplayHex.length != 64 || !txIdDisplayHex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
        return null
    }
    return txIdDisplayHex.chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
        .reversedArray()
}

/** 36-byte TXO outpoint key: 32-byte wire txid + 4-byte little-endian vout. */
internal fun txoOutpoint(wireTxid: ByteArray, vout: Int): ByteArray =
    wireTxid + byteArrayOf(
        (vout and 0xFF).toByte(),
        ((vout ushr 8) and 0xFF).toByte(),
        ((vout ushr 16) and 0xFF).toByte(),
        ((vout ushr 24) and 0xFF).toByte()
    )

/**
 * Account ids and addresses of this wallet's watch-only DIP-15 external
 * friendship accounts — the contact's own funds, never ours (see
 * [isForeignTxo] and [txoIsForeignSql]'s KDoc, the single rule this,
 * [SdkTxContactResolver.foreignExclusionContext] and
 * [SdkTxStoreWalker.txoIsForeignSql] all apply). [load]'s
 * `myOutputAddresses` needs the same exclusion [SdkTxContactResolver.signedNetsFor]
 * already applies to its TXO sums, so a contact's mirrored TXO (persisted so
 * an outgoing payment is displayable) is never counted as this wallet's own
 * output.
 *
 * Null — not a crash — when the wallet isn't resolvable or the read fails:
 * callers must treat that as UNKNOWN, not "nothing to exclude" ([load] then
 * withholds the recipient list rather than risk showing a contact's own
 * output as ours).
 */
internal suspend fun foreignContactTxoExclusion(
    sdkService: DashSdkService,
    db: DashDatabase
): Pair<Set<Long>, Set<String>>? = try {
    val loadedWalletIds = sdkService.walletManagerOrNull()?.wallets?.value?.keys ?: emptySet()
    val walletId = loadedWalletIds.singleOrNull()?.let(::walletIdFromHex)
        ?: return null.also {
            LoggerFactory.getLogger(SdkTxDetailProvider::class.java).warn(
                "foreign-contact TXO exclusion skipped: cannot pick the bound SDK wallet " +
                    "({} loaded — post-restore orphan not pruned yet?); ownership left unknown",
                loadedWalletIds.size
            )
        }
    foreignTxoExclusionSets(db, walletId)
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
        .warn("foreign-contact TXO exclusion unavailable; ownership left unknown", t)
    null
}

/**
 * Which of [candidates] are this wallet's own tracked addresses —
 * [SdkTxStoreWalker]'s own wallet-scoped, external-account-excluded
 * `core_addresses` query ([knownWalletAddressesAmong]), resolved to this
 * bound SDK wallet. [load]'s output walk uses this to tell a not-yet-
 * persisted TXO row for an output THIS WALLET actually tracks (an in-flight
 * mirror write for, e.g., a change output — DW-1659) apart from an output
 * that genuinely pays an external party, whose absence from `txos` is
 * expected and permanent. [candidates] is this transaction's own output
 * addresses, never the whole wallet — an ordinary external payee's output
 * also has no TXO row, so the lookup runs on most outgoing detail views and
 * must stay bounded to this one transaction's candidates.
 *
 * Null — not empty — when the wallet isn't resolvable or the read fails:
 * an empty result would read as "nothing is ours", which is exactly the
 * wrong default for a guard whose job is to catch outputs that ARE ours.
 */
internal suspend fun knownWalletAddressesOrNull(
    sdkService: DashSdkService,
    db: DashDatabase,
    candidates: Collection<String>
): Set<String>? = try {
    val loadedWalletIds = sdkService.walletManagerOrNull()?.wallets?.value?.keys ?: emptySet()
    val walletId = loadedWalletIds.singleOrNull()?.let(::walletIdFromHex) ?: return null
    withContext(Dispatchers.IO) { knownWalletAddressesAmong(db, walletId, candidates) }
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
        .warn("known-wallet-address lookup failed; the TXO mirror-completeness guard is left unknown", t)
    null
}

// ── The provider ──────────────────────────────────────────────────────

/**
 * Loads an [SdkTxDetail] for a transaction the dashj wallet does NOT hold
 * (post-cutover SDK-only txs) from the SDK's Room store + a consensus
 * decode of the persisted raw bytes via the Step B1 JNI binding
 * ([TransactionDecoder], key-wallet-ffi `transaction_decode`).
 *
 * Read-only over the SDK database (same convention as
 * [DashSdkCutoverUiSource]); never constructs dashj types.
 *
 * Executable coverage for the `transaction_decode` binding itself lives in
 * the SDK's JNI crate: its 7 host-run cargo tests exercise the vendored
 * key-wallet-ffi decode path via the workspace `[patch]` (the runtime code
 * path this provider calls), plus the SDK's Kotlin `TransactionDecoderTest`
 * pinning the cross-language blob format. The vendored key-wallet-ffi tree
 * is excluded from the cargo workspace, so its own 13 unit tests do NOT
 * execute in the SDK build — do not count them as coverage. The wallet-side
 * mapping is covered here by [SdkTxDetailTest].
 */
@Singleton
class SdkTxDetailProvider internal constructor(
    private val sdkService: DashSdkService,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val assetLockKindResolver: AssetLockKindResolver,
    // Where the walkers below report the stored nets their reattribution
    // rewrote; production passes [L1ShadowSyncService.storedNetsRepaired].
    // Used only by the two defaults that build walkers.
    onStoredNetsRepaired: (Int) -> Unit = {},
    // The bound wallet's own amount, direction and fee for stored txids
    // ([boundWalletTransactions], platform#7456): the per-wallet accounting the
    // shared `transactions` row no longer exposes. A seam so host tests can
    // supply it without a Room store.
    private val walletTransactionsFor: suspend (DashDatabase, List<ByteArray>) -> List<WalletTransaction> =
        { db, wireTxids -> boundWalletTransactions(sdkService, db, wireTxids) },
    // Batch form of [walletRecordFor] for bulk metadata imports: one walker pass
    // for many txids ([SdkTxStoreWalker.recordsByHex]), keyed by lowercase display hex.
    private val walletRecordsFor: suspend (DashDatabase, Collection<String>) -> Map<String, L1TxUiRecord> =
        { db, displayHexes -> boundWalletRecordsOrEmpty(sdkService, db, displayHexes, onStoredNetsRepaired) },
    // The bound wallet's record for a txid as the history list sees it
    // ([SdkTxStoreWalker.recordFor]): reattributed, with its fee recovered.
    // Null when no wallet is bound or the tx is not the wallet's. A seam so
    // host tests can supply the record without a Room store.
    private val walletRecordFor: suspend (DashDatabase, String) -> L1TxUiRecord? =
        { db, displayHex -> boundWalletRecordOrNull(sdkService, db, displayHex, onStoredNetsRepaired) }
) : SdkTxMetadataSource {
    @Inject
    constructor(
        sdkService: DashSdkService,
        txDisplayCacheDao: TxDisplayCacheDao,
        assetLockKindResolver: AssetLockKindResolver,
        // Provider, as in [CutoverTxSeamService]: resolved on the first repair,
        // so this provider adds no start-up edge to the shadow service's graph.
        l1ShadowSyncService: javax.inject.Provider<L1ShadowSyncService>
    ) : this(
        sdkService,
        txDisplayCacheDao,
        assetLockKindResolver,
        onStoredNetsRepaired = { count -> l1ShadowSyncService.get().storedNetsRepaired(count) }
    )

    /**
     * Load the detail for [txIdDisplayHex] (display-order hex, i.e.
     * `Sha256Hash.toString()`), or null when the SDK holds no such
     * transaction, holds only its TXO-parent stub so far, or the SDK store
     * is unavailable ([presenceOf] tells these apart).
     */
    suspend fun load(txIdDisplayHex: String): SdkTxDetail? {
        val wireTxid = displayTxIdToWireBytes(txIdDisplayHex.lowercase()) ?: return null
        val db = try {
            sdkService.ensureStarted()
            sdkService.databaseOrNull() ?: return null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Throwable, not Exception: Sdk.initialize() loads the native
            // library, which throws UnsatisfiedLinkError (or
            // ExceptionInInitializerError) on ABIs the AAR does not ship
            // (only arm64-v8a + x86_64). Degrade to "no SDK detail"
            // instead of crashing the sheet.
            log.warn("SDK unavailable for tx-detail lookup of {}", txIdDisplayHex, t)
            return null
        }

        val entity = db.transactionDao().getByTxid(wireTxid) ?: return null
        // The SDK's TXO-parent stub is not the transaction yet ([L1TxUiRecord.isStoreStub]): no
        // detail rather than a fabricated "Received +0", as the history list skips it.
        if (isStoreStubRow(entity)) return null

        val decoded = try {
            TransactionDecoder.decode(
                entity.transactionData,
                toSdkNetwork(Constants.NETWORK_PARAMETERS)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Throwable, not Exception: an Exception here is unexpected for
            // SDK-persisted bytes, while a LinkageError (UnsatisfiedLinkError /
            // ExceptionInInitializerError) means the JNI library cannot load
            // on this device's ABI. Either way, degrade to the row-only
            // detail (same presentation as a decode failure) — never crash.
            log.error("consensus decode failed for SDK tx {}", txIdDisplayHex, t)
            null
        }

        val txoDao = db.txoDao()
        val myOutputAddresses = mutableSetOf<String>()
        var ownershipUnknown = false
        val inputTxos = decoded?.inputs.orEmpty().map { input ->
            txoDao.getByOutpoint(txoOutpoint(input.prevTxid, input.prevVout))
        }
        // Resolved once for both walks below: the output walk needs it to tell
        // a contact's mirrored output from ours, and the input walk needs the
        // same sets to tell a contact's mirrored INPUT from ours (DW-1658 round
        // 2 finding 2) — a foreign input must not fund derivedFeeDuffs's Σin
        // any more than a foreign output may be shown as ours.
        val exclusion = if (!decoded?.outputs.isNullOrEmpty() || inputTxos.isNotEmpty()) {
            foreignContactTxoExclusion(sdkService, db)
        } else {
            null
        }
        if (!decoded?.outputs.isNullOrEmpty()) {
            if (exclusion == null) {
                // Fail-closed for BOTH directions: without the exclusion sets, no TXO
                // row can be told apart from a contact's foreign output, so the walk
                // is skipped entirely rather than risk counting one as ours.
                // myOutputAddresses stays empty, which OUTGOING's ownershipUnknown
                // check and INCOMING's "only provably-ours" filter both already treat
                // as withholding the recipient list.
                ownershipUnknown = true
            } else {
                val (externalAccountIds, externalAddresses) = exclusion
                val outputAddressCandidates = decoded?.outputs.orEmpty().mapNotNull { it.address }.distinct()
                var knownWalletAddresses: Set<String>? = null
                var knownWalletAddressesAttempted = false
                decoded?.outputs?.forEachIndexed { index, output ->
                    val txo = txoDao.getByOutpoint(txoOutpoint(wireTxid, index))
                    if (txo == null) {
                        // A missing TXO row is ordinarily just an external payee (never
                        // mirrored at all), but when the output pays an address THIS
                        // WALLET tracks, the row is still in flight (the SDK's async
                        // mirror write for a just-broadcast change output, DW-1659) —
                        // not a real external recipient. Same completeness guard as
                        // SdkTxStoreWalker.firstUnmirroredKnownOutput, applied per-output;
                        // resolved lazily since the common case never needs it.
                        if (output.address != null && !ownershipUnknown) {
                            if (!knownWalletAddressesAttempted) {
                                knownWalletAddresses =
                                    knownWalletAddressesOrNull(sdkService, db, outputAddressCandidates)
                                knownWalletAddressesAttempted = true
                            }
                            val known = knownWalletAddresses
                            if (known == null || output.address in known) ownershipUnknown = true
                        }
                        return@forEachIndexed
                    }
                    val isForeign = isForeignTxo(
                        txo.accountId, txo.coreAddressId, txo.address, externalAccountIds, externalAddresses
                    )
                    if (!isForeign) myOutputAddresses += txo.address
                }
            }
        }

        // Per-input foreign verdict (DIP-15, the same rule the output walk
        // applies above): true when the resolved TXO is a contact's foreign
        // mirror, never for a genuinely UNRESOLVED input (no TXO row at all —
        // that one still gets its decoded scriptSig hint, below). Exclusion
        // unavailable → fail closed like the output walk: every RESOLVED
        // input is treated as foreign, since none can be told apart from it;
        // an unresolved one stays false (no TXO row to classify as foreign).
        val inputIsForeign: List<Boolean> = if (exclusion == null) {
            inputTxos.map { it != null }
        } else {
            val (externalAccountIds, externalAddresses) = exclusion
            inputTxos.map { txo ->
                txo != null && isForeignTxo(
                    txo.accountId, txo.coreAddressId, txo.address, externalAccountIds, externalAddresses
                )
            }
        }

        // Input values feeding the derived fee ([derivedFeeDuffs]): a foreign
        // input is not this wallet's coin, so it must not fund Σin — treated
        // the same as an UNRESOLVED input (null), which fails
        // derivedFeeDuffs's all-non-null precondition and leaves the fee null
        // rather than built from the contact's own money.
        val inputFeeValues: List<Long?> = inputTxos.mapIndexed { i, txo ->
            if (inputIsForeign[i]) null else txo?.amount
        }

        // The fee the history list used: the store's, or — while the store still has it
        // NULL — Σin−Σout from the wallet's input TXOs, which the walker also uses
        // (persisted, or in memory for a pending send). See [correctedRecord].
        // The wallet's own figures (platform#7456): the walker's record, else the wallet's
        // accounting row. With neither, the amount and direction are unknown: no detail
        // rather than a zero or a guessed direction.
        val walletRecord = walletRecordFor(db, txIdDisplayHex.lowercase())
        val storeRecord = walletStoreRecordFor(db, wireTxid)
        val record = correctedRecord(
            storeRecord ?: walletRecord ?: return null,
            walletRecord = walletRecord,
            cacheEntry = cacheEntryFor(txIdDisplayHex),
            derivedFee = derivedFeeDuffs(decoded, inputFeeValues)
        )

        // Classify a wallet-authored internal move as a Platform-funding asset
        // lock (upgrade / top-up / invite) so the sheet renders "sent to" + the
        // "…Fee" title instead of "moved internally to". Null for a plain move.
        // An undecidable kind is unknown, not "not a lock": its fallback (as [kindFor] gives it),
        // and the detail is read again ([SdkTxDetail.assetLockKindUnread]).
        var assetLockKindUnread = false
        var lockRecipientUnread = false
        val assetLockKind = try {
            assetLockKindResolver.kindForOrThrow(txIdDisplayHex.lowercase())
        } catch (e: AssetLockKindUnavailableException) {
            assetLockKindUnread = true
            e.fallbackKind
        }
        // A Core → Shielded payment shows its lock amount and recipient. Fail-soft: an
        // unreadable lock leaves the sheet on the transaction's own amount and outputs, or the
        // feed on the recipient it already shows ([SdkTxDetail.lockRecipientUnread]).
        val shieldLock = if (assetLockKind?.isShieldSend == true) {
            try {
                assetLockKindResolver.shieldLockDetailFor(txIdDisplayHex.lowercase())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
                    .warn("shield lock read failed ({}); the sheet shows the transaction", t.javaClass.simpleName)
                lockRecipientUnread = true
                null
            }
        } else {
            null
        }
        // A Core → Identity top-up of someone else's (or an undecided) identity shows that
        // identity as To. Fail-soft like the shield lock above.
        val identityRecipient = if (assetLockKind?.isIdentitySend == true) {
            try {
                assetLockKindResolver.identityTopUpRecipientFor(txIdDisplayHex.lowercase())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LoggerFactory.getLogger(SdkTxDetailProvider::class.java)
                    .warn("top-up recipient read failed ({}); the sheet shows the transaction", t.javaClass.simpleName)
                lockRecipientUnread = true
                null
            }
        } else {
            null
        }

        return buildSdkTxDetail(
            record = record,
            decoded = decoded,
            myOutputAddresses = myOutputAddresses,
            inputTxoAddresses = inputTxos.map { it?.address },
            inputTxoValues = inputFeeValues,
            inputTxoForeign = inputIsForeign,
            assetLockKind = assetLockKind,
            ownershipUnknown = ownershipUnknown,
            shieldLock = shieldLock,
            identityRecipient = identityRecipient,
            lockRecipientUnread = lockRecipientUnread,
            assetLockKindUnread = assetLockKindUnread
        )
    }

    /**
     * The bound wallet's record of the stored transaction [wireTxid] from its
     * accounting row ([walletStoreRecordOf]), or null when no wallet is bound, the
     * wallet has no part in it, Rust has not written the row yet, or the read fails.
     * Null is unknown: the caller falls back to the walker's record or shows nothing.
     */
    private suspend fun walletStoreRecordFor(db: DashDatabase, wireTxid: ByteArray): L1TxUiRecord? = try {
        walletTransactionsFor(db, listOf(wireTxid)).firstOrNull()?.let(::walletStoreRecordOf)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("wallet accounting read failed ({}); amount left unknown", e.javaClass.simpleName)
        null
    }

    /** The tx_display_cache row for [txIdDisplayHex], keyed by lowercase display hex. */
    private suspend fun cacheEntryFor(txIdDisplayHex: String): TxDisplayCacheEntry? =
        txDisplayCacheDao.getEntriesByIds(listOf(txIdDisplayHex.lowercase())).firstOrNull()

    /**
     * The record the history list was built from: the bound wallet's [walletRecord]
     * (its accounting row plus the walker's corrections) when there is one, else
     * [storeRecord] (that accounting row as stored, see [walletStoreRecordOf]),
     * with the tx_display_cache [cacheEntry] correction applied. [derivedFee] is the
     * Σin−Σout fee when the caller decoded the transaction, else null. Pure: the
     * caller fetches the inputs, one at a time for the detail sheet or once per
     * batch for a metadata import.
     */
    private fun correctedRecord(
        storeRecord: L1TxUiRecord,
        walletRecord: L1TxUiRecord?,
        cacheEntry: TxDisplayCacheEntry?,
        derivedFee: Long?
    ): L1TxUiRecord {
        // The fee the history list used: the store's, or — while the store still has it
        // NULL — Σin−Σout from the wallet's input TXOs, which the walker also uses
        // (persisted, or in memory for a pending send). It must be known before the
        // cached principal is turned back into a net below, or a pending send's fee is
        // read as 0 and its amount sent shows without it (D-M-01).
        // The record the history list was built from: the walker's, which starts from the
        // wallet's accounting row and corrects a misattributed one (a contact send stored INCOMING +change becomes
        // OUTGOING with the whole-wallet net) and carries the recovered fee, persisted
        // or in memory for a pending send. Reading it here keeps the sheet and the
        // list on the same net and fee (D-M-01). The bound wallet's accounting row is
        // the fallback when the walker has no record.
        val effectiveFee = walletRecord?.feeDuffs ?: storeRecord.feeDuffs ?: derivedFee
        val baseRecord = (walletRecord ?: storeRecord).copy(feeDuffs = effectiveFee)

        // The tx_display_cache row (written by CutoverUiDataService, keyed by lowercase display
        // hex) carries the FULL home-list correction — engine net AND the DashPay-contact
        // correction. For a contact send the SDK `transactions` row surfaces only the +change
        // (wrong direction: INCOMING / wrong amount), so whenever a plain send/receive cache row
        // exists it is the AUTHORITATIVE direction + amount override — not only when the SDK net
        // is 0. Absent (pre-cutover / non-SDK txs) → the SDK row stands unchanged.
        //
        // Only plain send/receive rows (iconType SENT/RECEIVED) override; INTERNAL/COINJOIN/
        // service rows keep the SDK direction. Sign convention (Bug A):
        // - INCOMING: the cached value IS the received net → use it directly.
        // - OUTGOING: the walker's own net when it has one — it IS the signed net,
        //   fee included, whatever the row holds. A cached row cannot tell a contact
        //   send's engine net (fee included) from a fallback principal (fee excluded),
        //   since both carry the contact identity. Without a walker record,
        //   [detailSignedNet] reconstructs it from the row.
        val cachedValue = cacheEntry?.valueSatoshis
        return if (
            cacheEntry != null && cachedValue != null && cachedValue != 0L &&
            (cacheEntry.iconType == TxDisplayCacheEntry.ICON_SENT ||
                cacheEntry.iconType == TxDisplayCacheEntry.ICON_RECEIVED)
        ) {
            val cachedDirection = if (cachedValue < 0) {
                L1TxUiDirection.OUTGOING
            } else {
                L1TxUiDirection.INCOMING
            }
            val net = if (cachedDirection == L1TxUiDirection.OUTGOING &&
                walletRecord != null && walletRecord.netAmountDuffs < 0L
            ) {
                walletRecord.netAmountDuffs
            } else {
                detailSignedNet(cachedValue, isContactRow = cacheEntry.contactUserId != null, baseRecord)
            }
            baseRecord.copy(netAmountDuffs = net, direction = cachedDirection)
        } else {
            baseRecord
        }
    }

    /**
     * [SdkTxMetadataSource]: the default metadata row for a tx the SDK store holds,
     * from the same corrected record the history list shows. Null for its TXO-parent
     * stub ([L1TxUiRecord.isStoreStub]), as for a tx it does not hold.
     *
     * Never starts the SDK. When it is not running there is no SDK store to consult,
     * and starting it as a side effect of a metadata lookup (for example a platform
     * metadata sync on a wallet that has not cut over) is not this method's call.
     * The tx-detail sheet starts it through [load] before it imports metadata.
     *
     * No decode, so no Σin−Σout fee. That only matters for a send with no walker
     * record and no stored fee, whose value is then short by the fee.
     */
    override suspend fun defaultMetadataFor(txId: TxId): TransactionMetadata? {
        val txIdDisplayHex = txId.toString().lowercase()
        val wireTxid = displayTxIdToWireBytes(txIdDisplayHex) ?: return null
        return try {
            val db = sdkService.databaseOrNull() ?: return null
            val entity = db.transactionDao().getByTxid(wireTxid) ?: return null
            // A TXO-parent stub is not the transaction yet: a caller's own fallback row (or none)
            // rather than a row dated 1970 with a zero value.
            if (isStoreStubRow(entity)) return null
            // No amount and direction for the wallet yet (no walker record, no accounting row):
            // the caller's fallback row rather than a zero value.
            val walletRecord = walletRecordFor(db, txIdDisplayHex)
            correctedRecord(
                walletStoreRecordFor(db, wireTxid) ?: walletRecord ?: return null,
                walletRecord = walletRecord,
                cacheEntry = cacheEntryFor(txIdDisplayHex),
                derivedFee = null
            ).toDefaultMetadata()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("SDK store lookup for metadata of {} failed", txIdDisplayHex, e)
            null
        }
    }

    /**
     * [SdkTxMetadataSource.addressesOf]: the stored transaction's decoded outputs and, for a
     * spend, its inputs' addresses (as [buildSdkTxDetail] reads them). Like
     * [defaultMetadataFor] it never starts the SDK, and it skips the detail's per-output
     * ownership lookups and record correction: a metadata read can run once per transaction.
     * For the same reason the walker is read only while the wallet's accounting row is missing.
     * Null when neither gives the direction.
     */
    override suspend fun addressesOf(txId: TxId): SdkTxAddresses? {
        val txIdDisplayHex = txId.toString().lowercase()
        val wireTxid = displayTxIdToWireBytes(txIdDisplayHex) ?: return null
        return try {
            val db = sdkService.databaseOrNull() ?: return null
            val entity = db.transactionDao().getByTxid(wireTxid) ?: return null
            if (isStoreStubRow(entity)) return null
            // Whether to read the inputs follows the wallet's direction: its accounting row's,
            // else the walker's. With neither it is unknown, so no addresses rather than a
            // received payment's sender inputs counted as ours.
            val record = walletStoreRecordFor(db, wireTxid)
                ?: walletRecordFor(db, txIdDisplayHex)
                ?: return null
            val decoded = TransactionDecoder.decode(
                entity.transactionData,
                toSdkNetwork(Constants.NETWORK_PARAMETERS)
            )
            val inputAddresses = if (record.direction == L1TxUiDirection.INCOMING) {
                emptyList()
            } else {
                val txoDao = db.txoDao()
                decoded.inputs.mapNotNull { input ->
                    txoDao.getByOutpoint(txoOutpoint(input.prevTxid, input.prevVout))?.address ?: input.address
                }.distinct()
            }
            SdkTxAddresses(inputAddresses, decoded.outputs.mapNotNull { it.address }.distinct())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Throwable, as in [load]: the decoder is native and may fail to link on this ABI.
            log.warn("SDK store address lookup for {} failed", txIdDisplayHex, t)
            null
        }
    }

    /** [SdkTxMetadataSource.presenceOf]: one indexed store read, no record correction. */
    override suspend fun presenceOf(txId: TxId): SdkTxPresence {
        val txIdDisplayHex = txId.toString().lowercase()
        val wireTxid = displayTxIdToWireBytes(txIdDisplayHex) ?: return SdkTxPresence.UNAVAILABLE
        return try {
            val db = sdkService.databaseOrNull() ?: return SdkTxPresence.UNAVAILABLE
            if (db.transactionDao().getByTxid(wireTxid) != null) SdkTxPresence.HELD else SdkTxPresence.ABSENT
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("SDK store presence lookup for {} failed", txIdDisplayHex, e)
            SdkTxPresence.UNAVAILABLE
        }
    }

    /**
     * [SdkTxMetadataSource] batch form, for a platform metadata sync that imports
     * many SDK-only transactions. Same rows as [defaultMetadataFor] per txid, but
     * the wallet records come from one [walletRecordsFor] pass and the cache rows
     * from chunked reads, so the wallet-wide walker work runs once per batch, not
     * once per txid. One indexed store read per txid remains.
     */
    override suspend fun defaultMetadataFor(txIds: Collection<TxId>): Map<TxId, TransactionMetadata> {
        if (txIds.isEmpty()) return emptyMap()
        return try {
            val db = sdkService.databaseOrNull() ?: return emptyMap()
            val txIdByHex = LinkedHashMap<String, Pair<TxId, ByteArray>>()
            for (txId in txIds) {
                val hex = txId.toString().lowercase()
                val wire = displayTxIdToWireBytes(hex) ?: continue
                txIdByHex[hex] = txId to wire
            }
            // The wallet's own rows (platform#7456), one chunk at a time. Only the
            // payload-free record is kept per txid: a row carries the serialized
            // transaction, and a restore's re-merge can batch thousands. A TXO-parent
            // stub is not the transaction yet: no metadata from it. A null record is a
            // transaction whose accounting row Rust has not written yet.
            val heldRecords = HashMap<String, L1TxUiRecord?>()
            for (chunk in txIdByHex.values.map { it.second }.chunked(CACHE_READ_CHUNK)) {
                for (tx in walletTransactionsFor(db, chunk)) {
                    if (isStoreStubRow(tx.record)) continue
                    heldRecords[displayHexOf(tx.record.txid)] = walletStoreRecordOf(tx)
                }
            }
            // In the caller's order, not the history order the read returns.
            val storeRecords = LinkedHashMap<String, L1TxUiRecord?>()
            for (hex in txIdByHex.keys) {
                if (hex in heldRecords) storeRecords[hex] = heldRecords[hex]
            }
            if (storeRecords.isEmpty()) return emptyMap()

            val walletRecords = walletRecordsFor(db, storeRecords.keys)
            val cacheEntries = storeRecords.keys.chunked(CACHE_READ_CHUNK)
                .flatMap { txDisplayCacheDao.getEntriesByIds(it) }
                .associateBy { it.rowId.lowercase() }
            // No amount and direction for the wallet yet (no walker record, no accounting
            // row): left out, so the caller keeps its own fallback row.
            storeRecords.entries.mapNotNull { (hex, storeRecord) ->
                val txId = txIdByHex[hex]?.first ?: return@mapNotNull null
                val walletRecord = walletRecords[hex]
                val base = storeRecord ?: walletRecord ?: return@mapNotNull null
                txId to correctedRecord(
                    base,
                    walletRecord = walletRecord,
                    cacheEntry = cacheEntries[hex],
                    derivedFee = null
                ).toDefaultMetadata()
            }.toMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("SDK store batch lookup for metadata of {} txid(s) failed", txIds.size, e)
            emptyMap()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkTxDetailProvider::class.java)

        /** Ids per tx_display_cache `IN (…)` read; SQLite caps bound variables at 999. */
        private const val CACHE_READ_CHUNK = 500
    }
}
