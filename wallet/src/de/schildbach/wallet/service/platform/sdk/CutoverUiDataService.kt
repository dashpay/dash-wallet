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

import android.content.Context
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.dao.ExchangeRatesDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.dao.TxGroupCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.entity.TxGroupCacheEntry
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet_test.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Coin
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.PresentableTxMetadata
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.services.NotificationService
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

// ── Neutral display model (no SDK JNI types, no dashj Transaction) ────

/**
 * Lock/confirmation knowledge of one L1 transaction as the Kotlin SDK's
 * Rust core recorded it — the `transactions.context` column
 * (0=mempool, 1=instantSend, 2=inBlock, 3=inChainLockedBlock).
 */
enum class L1TxUiStatus { PENDING, INSTANT_LOCKED, IN_BLOCK, CHAINLOCKED }

/** The SDK's `transactions.direction` column (0..3), with a sign fallback. */
enum class L1TxUiDirection { INCOMING, OUTGOING, INTERNAL, COINJOIN }

/**
 * One wallet-relevant L1 transaction in a NEUTRAL display shape — the
 * post-cutover replacement for reading dashj `Transaction`s on the home
 * screen. Deliberately primitive-only so UI code never sees an SDK JNI
 * type and nothing here can be mistaken for a dashj object.
 */
data class L1TxUiRecord(
    /** DISPLAY-order (byte-reversed) txid hex — dashj's `Sha256Hash.toString()` convention. */
    val txidHex: String,
    /** Signed net effect on the wallet in duffs (positive=received, negative=sent incl. fee). */
    val netAmountDuffs: Long,
    /** Fee in duffs when the SDK knows it (self-authored sends), else null. */
    val feeDuffs: Long?,
    /** Epoch-millis of first observation (or the block timestamp), 0 when unknown. */
    val timestampMs: Long,
    val status: L1TxUiStatus,
    val direction: L1TxUiDirection,
    /**
     * Epoch-millis of the containing block's header time, 0 while the tx is
     * unconfirmed (or for a stub row). Kept apart from [timestampMs] so a
     * planner can tell a block-backed time from a first-sighting time.
     */
    val blockTimestampMs: Long = 0L,
    /**
     * The SDK's `transactions.transactionTypeKind` (Rust `TransactionType`
     * discriminant, e.g. [TX_TYPE_KIND_COINBASE]); [TX_TYPE_KIND_UNKNOWN] when
     * not populated or not known to the producing feed.
     */
    val transactionTypeKind: Int = TX_TYPE_KIND_UNKNOWN
) {
    /**
     * The value a history row shows: a send WITHOUT its fee, as dashj's
     * `TransactionRowView.fromTransaction` has always rendered one (its
     * `removeFee`: `value.add(fee)` whenever the value is negative). Applies to
     * every sent shape — Sent, Internal and the asset-lock "…Fee"/Invitation
     * rows alike — so a wallet shows the same figure whichever engine wrote the
     * row (D-M-01: an upgraded wallet kept dashj's fee-free −0.03 Invitation
     * while a restore of the same phrase showed −0.03000241). [netAmountDuffs]
     * unchanged when the fee is unknown or the value is not negative.
     */
    val sentValueWithoutFeeDuffs: Long
        get() = if (netAmountDuffs < 0L && feeDuffs != null) netAmountDuffs + feeDuffs else netAmountDuffs

    /** A coinbase payout: shown as "Mining Reward", as the dashj path does. */
    val isCoinbase: Boolean get() = transactionTypeKind == TX_TYPE_KIND_COINBASE

    /**
     * A masternode special transaction: provider registration, registrar update, service
     * update or revocation (dashwallet-ios `isMasternodeTransaction`).
     */
    val isMasternodeSpecialTx: Boolean get() = transactionTypeKind in TX_TYPE_KINDS_MASTERNODE

    /**
     * The SDK's TXO-parent STUB, not a transaction yet. When an output lands
     * before its transaction, the SDK writes `TransactionEntity(txid,
     * ByteArray(0))` so the TXO foreign key holds: context 0, direction 0,
     * net 0, and BOTH timestamps 0. Every real record has a non-zero time
     * (the SDK stamps `firstSeen` with the block time, or with "now" when it
     * has neither), so a zero [timestampMs] identifies the stub exactly.
     */
    val isStoreStub: Boolean get() = timestampMs == 0L
}

/**
 * Map the SDK `transactions` row's raw columns to the neutral record.
 * Pure — host-JVM unit-testable without the SDK entity class.
 * Unknown context codes read as [L1TxUiStatus.PENDING] (never claim a
 * lock the SDK didn't record); unknown direction codes fall back to the
 * net-amount sign.
 */
fun l1TxUiRecord(
    txidWireBytes: ByteArray,
    netAmountDuffs: Long,
    feeDuffs: Long?,
    contextCode: Int,
    directionCode: Int,
    firstSeenSec: Long,
    blockTimestampSec: Int,
    transactionTypeKind: Int = TX_TYPE_KIND_UNKNOWN
): L1TxUiRecord {
    val status = when (contextCode) {
        1 -> L1TxUiStatus.INSTANT_LOCKED
        2 -> L1TxUiStatus.IN_BLOCK
        3 -> L1TxUiStatus.CHAINLOCKED
        else -> L1TxUiStatus.PENDING
    }
    val direction = when (directionCode) {
        0 -> L1TxUiDirection.INCOMING
        // NOTE (investigated 2026-07-31, decision: leave as-is): 2-participant
        // CoinJoin mixing rounds (testnet-only — mainnet pools require >=3
        // participants) come through as Outgoing/net=0 because the SDK's Rust
        // classifier requires >=3 inputs AND outputs to tag CoinJoin, so they
        // display as "Sent 0" instead of v11.9's "Mixing". Accepted testnet
        // cosmetic; the parity diagnostic's BALANCE_MATCH (purple) state covers
        // the corresponding tx-count deltas.
        1 -> L1TxUiDirection.OUTGOING
        2 -> L1TxUiDirection.INTERNAL
        3 -> L1TxUiDirection.COINJOIN
        else -> if (netAmountDuffs >= 0) L1TxUiDirection.INCOMING else L1TxUiDirection.OUTGOING
    }
    val timestampMs = when {
        firstSeenSec > 0 -> firstSeenSec * 1000L
        blockTimestampSec > 0 -> blockTimestampSec * 1000L
        else -> 0L
    }
    return L1TxUiRecord(
        txidHex = displayHexOf(txidWireBytes),
        netAmountDuffs = netAmountDuffs,
        feeDuffs = feeDuffs,
        timestampMs = timestampMs,
        status = status,
        direction = direction,
        blockTimestampMs = if (blockTimestampSec > 0) blockTimestampSec * 1000L else 0L,
        transactionTypeKind = transactionTypeKind
    )
}

// ── Pure row planning (record → display-cache row fields) ─────────────

/**
 * How one [L1TxUiRecord] should render as a home-screen row — resource
 * IDs unresolved so the mapping stays pure/testable. Mirrors the dashj
 * [de.schildbach.wallet.ui.transactions.TxResourceMapper] rules the
 * pre-cutover pipeline applies:
 * - outgoing: title "Sending" until any lock/confirmation, then "Sent";
 *   list value excludes the fee (dashj's removeFee rule);
 * - incoming: title "Received"; secondary status "Processing" until any
 *   lock/confirmation (dashj shows no secondary status once IS-locked);
 * - internal/coinjoin: title "Internal".
 */
internal data class L1TxRowPlan(
    val rowId: String,
    val titleRes: Int,
    /** Secondary status resource, or -1 for none. */
    val statusRes: Int,
    val iconType: Int,
    val iconBgType: Int,
    val filterFlags: Int,
    val valueDuffs: Long,
    val timestampMs: Long,
    val isIncoming: Boolean,
    /** Route pill resource ("Transparent → Shielded", …), or null for none. */
    val routeLabelRes: Int? = null,
    /** Route pill text that wins over [routeLabelRes]: a Core → Shielded send's shortened recipient. */
    val routeLabelText: String? = null,
    /** An own-balance move: the amount renders without a sign ([valueDuffs] keeps its sign). */
    val signless: Boolean = false
)

internal fun planL1TxRow(
    record: L1TxUiRecord,
    assetLockKind: AssetLockKind? = null,
    contact: ResolvedTxContact? = null,
    contactSignedNet: Long? = null,
    lockPending: Boolean = false,
    lockStatusRaw: Int? = null,
    shieldRecipientAddress: String? = null
): L1TxRowPlan {
    val shape = planL1TxRowShape(
        record, assetLockKind, contact, contactSignedNet, lockPending, lockStatusRaw, shieldRecipientAddress
    )
    val flags = l1CategoryFlags(
        shape.filterFlags,
        record,
        assetLockKind,
        contactShaped = contact != null && contactSignedNet != null
    )
    return if (flags == shape.filterFlags) shape else shape.copy(filterFlags = flags)
}

/**
 * The SDK record's Home filter categories applied to [flags] (dashwallet-ios
 * `categories(of:)` parity). Decided by what the record and its asset-lock [kind] prove;
 * anything else returns [flags] unchanged (the plain Sent/Received shapes, a record whose
 * `transactionTypeKind` is not known yet, an asset lock whose kind was not resolved this
 * pass, a contact-shaped row), so a row is never re-flagged from missing evidence:
 * - a coinbase: Rewards only (never Received);
 * - a masternode special tx (ProRegTx, ProUpServTx, ProUpRegTx, ProUpRevTx): Masternode only;
 * - a proven plain internal transfer ([isProvenPlainInternal]): no movement category at
 *   all, so it shows only under "All". This repairs a self-payment the dashj writer cached
 *   with Sent before the cutover; the SDK row shape already writes 0 for one;
 * - the own Core → Shielded shield ([AssetLockKind.SHIELD]): Shielded sent only (iOS: an
 *   own pool move is `.moved`, which adds no Sent);
 * - a Core → Shielded payment to someone else or to an owner the app cannot tell
 *   ([AssetLockKind.isShieldSend]): Shielded sent AND Sent (iOS: a shielded transfer whose
 *   direction is sent);
 * - the own Shielded → Core withdrawal payout ([AssetLockKind.UNSHIELD]): Shielded received
 *   only (iOS carves a shielded withdrawal receipt out of Received);
 * - an AssetUnlock this wallet's pool did not author ([AssetLockKind.UNSHIELD_EXTERNAL]):
 *   Received only. It carries no source (a Platform withdrawal looks the same), and iOS
 *   counts only the app's own withdrawals as Shielded received.
 * Only the movement bits ([TxDisplayCacheEntry.MOVEMENT_CATEGORY_FLAGS]) are replaced: the
 * gift-card and CoinJoin bits stay. Idempotent. Pure.
 *
 * [contactShaped]: the row is, or may be, a DashPay contact payment, whose Sent/Received
 * comes from the engine's signed net rather than from the record's direction (see
 * [planL1TxRowShape]). Such a row is never cleared as an internal transfer.
 */
internal fun l1CategoryFlags(flags: Int, record: L1TxUiRecord, kind: AssetLockKind?, contactShaped: Boolean): Int {
    val categories = when {
        record.isCoinbase -> TxDisplayCacheEntry.FLAG_REWARDS
        record.isMasternodeSpecialTx -> TxDisplayCacheEntry.FLAG_MASTERNODE
        isProvenPlainInternal(record, kind, contactShaped) -> 0
        // A kind counts only on the direction its row shape applies it to: a lock
        // (shield) is never INCOMING, an AssetUnlock (unshield) is always INCOMING.
        record.direction == L1TxUiDirection.INCOMING -> when (kind) {
            AssetLockKind.UNSHIELD -> TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED
            AssetLockKind.UNSHIELD_EXTERNAL -> TxDisplayCacheEntry.FLAG_RECEIVED
            else -> return flags
        }
        else -> when (kind) {
            AssetLockKind.SHIELD -> TxDisplayCacheEntry.FLAG_SHIELDED_SENT
            AssetLockKind.SHIELD_EXTERNAL, AssetLockKind.SHIELD_UNDECIDED ->
                TxDisplayCacheEntry.FLAG_SHIELDED_SENT or TxDisplayCacheEntry.FLAG_SENT
            else -> return flags
        }
    }
    return TxDisplayCacheEntry.withExclusiveCategories(flags, categories)
}

/**
 * The `transactionTypeKind`s a plain internal transfer can have: a Standard transaction or a
 * CoinJoin round. Anything else (an asset lock or unlock, the not-yet-populated sentinel, a
 * kind this app does not know) is not proof of a plain self-move.
 */
private val TX_TYPE_KINDS_PLAIN_INTERNAL: Set<Int> = setOf(TX_TYPE_KIND_STANDARD, TX_TYPE_KIND_COINJOIN)

/**
 * Whether [record] is PROVEN to be a plain internal transfer: the case where
 * [planL1TxRowShape] renders "Internal" with no filter category (an INTERNAL/COINJOIN
 * direction, no asset-lock [kind], not a contact-shaped row), narrowed by the record's
 * type kind. The shape takes a null [kind] as "plain"; here a null kind is not enough,
 * because an asset lock or unlock whose kind was not resolved this pass also arrives with a
 * null kind and must keep its Sent. So the type kind must be known and one of
 * [TX_TYPE_KINDS_PLAIN_INTERNAL]; an unknown type kind (the per-account event feed) proves
 * nothing. Coinbase and masternode records never get here ([l1CategoryFlags] decides them
 * first). Pure.
 */
internal fun isProvenPlainInternal(record: L1TxUiRecord, kind: AssetLockKind?, contactShaped: Boolean): Boolean =
    !contactShaped &&
        kind == null &&
        (record.direction == L1TxUiDirection.INTERNAL || record.direction == L1TxUiDirection.COINJOIN) &&
        record.transactionTypeKind in TX_TYPE_KINDS_PLAIN_INTERNAL

/**
 * [existing] with [l1CategoryFlags] applied to its filter flags; [existing] itself when nothing
 * changes. [contactShaped] as in [l1CategoryFlags]: pass true when this pass resolved a contact
 * for the txid or the cached row already carries one.
 */
internal fun withL1CategoryFlags(
    existing: TxDisplayCacheEntry,
    record: L1TxUiRecord,
    kind: AssetLockKind?,
    contactShaped: Boolean
): TxDisplayCacheEntry {
    val flags = l1CategoryFlags(existing.filterFlags, record, kind, contactShaped)
    return if (flags == existing.filterFlags) existing else existing.copy(filterFlags = flags)
}

/** The row shape of [planL1TxRow], before its filter categories ([l1CategoryFlags]). */
private fun planL1TxRowShape(
    record: L1TxUiRecord,
    // The Platform-funding role of an INTERNAL/COINJOIN- or OUTGOING-recorded
    // asset lock, resolved app-side before this pure planner runs (null for a
    // plain move). When present, the row renders as a SENT "…Fee" instead of
    // "Internal"/"Sent".
    assetLockKind: AssetLockKind? = null,
    // The DashPay contact this row pays to / receives from (IDENTITY only, from the
    // DIP-15 friendship match). Direction/amount do NOT come from the contact or the
    // SDK record's net (both unreliable for friendship txs) — they come from
    // [contactSignedNet].
    contact: ResolvedTxContact? = null,
    // The engine's AUTHORITATIVE signed wallet net for this tx (`net_amount` =
    // Σin−Σout over resolved wallet inputs/outputs), captured at event ingest by
    // [CutoverUiDataService] and threaded here. Negative = a send, positive = a
    // receive; its magnitude IS the display amount (fee/change already netted out).
    // Null when the engine net has not been observed for this txid (e.g. a
    // snapshot-only tx no event ever fired for) — the contact row then falls back to
    // the SDK record's own direction/value.
    contactSignedNet: Long? = null,
    // Whether the asset lock of [assetLockKind] is still in flight (`asset_locks.statusRaw`
    // 1…3, [isAssetLockInFlight]): the row then shows "Pending". Ignored for the
    // AssetUnlock kinds, which have no lock.
    lockPending: Boolean = false,
    // The funding lock's `statusRaw` (null = no lock row or not read): a Core → Shielded
    // send ([AssetLockKind.SHIELD_EXTERNAL]) reads "Sent" once Platform consumed it.
    lockStatusRaw: Int? = null,
    // The recorded recipient (display form) of a Core → Shielded send
    // ([AssetLockKind.isShieldSend]): its shortened form is the row's pill.
    shieldRecipientAddress: String? = null
): L1TxRowPlan {
    // A contact row's direction and amount are authored from the engine's own signed
    // wallet net — the SDK record's direction/netAmount columns are wrong for a
    // friendship send (they surface the wallet's +change output, not the −payment),
    // and the DIP-15 issued-address match proved unreliable on-device. A negative net
    // is a SEND (sent icon/flags, "Sending"/"Sent"); a positive net is a RECEIVE. The
    // signed net IS the value. When no engine net is known, fall through to the plain
    // direction planner (the contact IDENTITY is still stamped by the caller).
    if (contact != null && contactSignedNet != null) {
        return if (contactSignedNet < 0) {
            L1TxRowPlan(
                rowId = record.txidHex,
                titleRes = if (record.status == L1TxUiStatus.PENDING) {
                    R.string.transaction_row_status_sending
                } else {
                    R.string.transaction_row_status_sent
                },
                statusRes = -1,
                iconType = TxDisplayCacheEntry.ICON_SENT,
                iconBgType = TxDisplayCacheEntry.BG_SENT,
                filterFlags = TxDisplayCacheEntry.FLAG_SENT,
                valueDuffs = contactSignedNet,
                timestampMs = record.timestampMs,
                isIncoming = false
            )
        } else {
            L1TxRowPlan(
                rowId = record.txidHex,
                titleRes = R.string.transaction_row_status_received,
                statusRes = if (record.status == L1TxUiStatus.PENDING) {
                    R.string.transaction_row_status_processing
                } else {
                    -1
                },
                iconType = TxDisplayCacheEntry.ICON_RECEIVED,
                iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
                filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED,
                valueDuffs = contactSignedNet,
                timestampMs = record.timestampMs,
                isIncoming = true
            )
        }
    }
    return when (record.direction) {
    L1TxUiDirection.OUTGOING -> if (assetLockKind != null && assetLockKind.appliesToOutgoing) {
        // An asset lock stored, or corrected by the store walker, as the OUTGOING
        // spend it is: net −(burn + fee), since the credit burn has no address
        // and leaves the wallet (dashpay/platform#4412). Same title, icon and
        // flags as the INTERNAL asset-lock branch above, so the row reads alike
        // whichever shape the store persisted; the value keeps this direction's
        // fee-excluded rule (the burn — the credits funded), as dashj showed it.
        L1TxRowPlan(
            rowId = record.txidHex,
            titleRes = assetLockRowTitleRes(assetLockKind, lockStatusRaw),
            statusRes = assetLockStatusRes(assetLockKind, lockPending),
            iconType = if (assetLockKind.isPoolTransfer) {
                TxDisplayCacheEntry.ICON_INTERNAL
            } else {
                TxDisplayCacheEntry.ICON_SENT
            },
            iconBgType = TxDisplayCacheEntry.BG_SENT,
            filterFlags = TxDisplayCacheEntry.FLAG_SENT,
            valueDuffs = record.netAmountDuffs + (record.feeDuffs ?: 0L),
            timestampMs = record.timestampMs,
            isIncoming = false,
            routeLabelRes = assetLockKind.routeLabelRes,
            routeLabelText = shieldRecipientAddress?.takeIf { assetLockKind.isShieldSend }?.let(::shortenForRow),
            signless = assetLockKind.isPoolTransfer
        )
    } else L1TxRowPlan(
        rowId = record.txidHex,
        titleRes = if (record.status == L1TxUiStatus.PENDING) {
            R.string.transaction_row_status_sending
        } else {
            R.string.transaction_row_status_sent
        },
        statusRes = -1,
        iconType = TxDisplayCacheEntry.ICON_SENT,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        filterFlags = TxDisplayCacheEntry.FLAG_SENT,
        valueDuffs = record.sentValueWithoutFeeDuffs,
        timestampMs = record.timestampMs,
        isIncoming = false
    )
    L1TxUiDirection.INTERNAL, L1TxUiDirection.COINJOIN -> if (assetLockKind != null) {
        // A Platform-funding asset lock the SDK recorded as an internal move —
        // render it as the SENT Platform action it funded, not "Internal".
        // The shield/unshield pair are pool self-transfers, not payments, so
        // per the product spec they carry the INTERNAL (double-arrows)
        // transfer icon; the fee-like kinds keep the sent arrow. The shape carries
        // FLAG_SENT; [l1CategoryFlags] then gives the shield kinds their Shielded categories.
        L1TxRowPlan(
            rowId = record.txidHex,
            titleRes = assetLockRowTitleRes(assetLockKind, lockStatusRaw),
            statusRes = assetLockStatusRes(assetLockKind, lockPending),
            iconType = if (assetLockKind.isPoolTransfer) {
                TxDisplayCacheEntry.ICON_INTERNAL
            } else {
                TxDisplayCacheEntry.ICON_SENT
            },
            iconBgType = TxDisplayCacheEntry.BG_SENT,
            filterFlags = TxDisplayCacheEntry.FLAG_SENT,
            valueDuffs = record.sentValueWithoutFeeDuffs,
            timestampMs = record.timestampMs,
            isIncoming = false,
            routeLabelRes = assetLockKind.routeLabelRes,
            routeLabelText = shieldRecipientAddress?.takeIf { assetLockKind.isShieldSend }?.let(::shortenForRow),
            signless = assetLockKind.isPoolTransfer
        )
    } else L1TxRowPlan(
        rowId = record.txidHex,
        titleRes = R.string.transaction_row_status_sent_internally,
        statusRes = -1,
        iconType = TxDisplayCacheEntry.ICON_INTERNAL,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        filterFlags = 0,
        valueDuffs = record.sentValueWithoutFeeDuffs,
        timestampMs = record.timestampMs,
        isIncoming = false
    )
    L1TxUiDirection.INCOMING -> if (assetLockKind == AssetLockKind.UNSHIELD_EXTERNAL) {
        // A FOREIGN pool's AssetUnlock paying this wallet: at the Core level
        // a plain incoming payment, so it keeps full receive semantics —
        // green inbound arrow, Received bucket, coins-received notification —
        // under the "Unshielded" label (product decision: label by what the
        // transaction IS, arrow by whose money moved).
        L1TxRowPlan(
            rowId = record.txidHex,
            titleRes = assetLockTitleRes(assetLockKind),
            statusRes = if (record.status == L1TxUiStatus.PENDING) {
                R.string.transaction_row_status_processing
            } else {
                -1
            },
            iconType = TxDisplayCacheEntry.ICON_RECEIVED,
            iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED,
            valueDuffs = record.netAmountDuffs,
            timestampMs = record.timestampMs,
            isIncoming = true
        )
    } else if (assetLockKind == AssetLockKind.UNSHIELD) {
        // The unshield/withdraw (AssetUnlock) returns pool funds to the
        // transparent wallet — the SDK records it INCOMING, but it is a
        // self-move, not an external receive. Relabel it "Unshielded" and
        // mark it NON-incoming so it never triggers the coins-received
        // notification (planL1DisplaySync's notify guard is keyed on
        // isIncoming). Per the product spec the row carries the INTERNAL
        // (double-arrows) transfer treatment — same icon+background as the
        // "Internal"/shield rows — while keeping its positive value. The shape
        // carries FLAG_RECEIVED; [l1CategoryFlags] turns it into Shielded received
        // (dashwallet-ios carves an own withdrawal receipt out of Received).
        L1TxRowPlan(
            rowId = record.txidHex,
            titleRes = assetLockRowTitleRes(assetLockKind),
            statusRes = if (record.status == L1TxUiStatus.PENDING) {
                R.string.transaction_row_status_processing
            } else {
                -1
            },
            iconType = TxDisplayCacheEntry.ICON_INTERNAL,
            iconBgType = TxDisplayCacheEntry.BG_SENT,
            filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED,
            valueDuffs = record.netAmountDuffs,
            timestampMs = record.timestampMs,
            isIncoming = false,
            routeLabelRes = assetLockKind.routeLabelRes,
            signless = true
        )
    } else L1TxRowPlan(
        rowId = record.txidHex,
        // dashj parity (TxResourceMapper): every coinbase reads "Mining Reward" —
        // neither path can tell a masternode payout from a miner's.
        titleRes = if (record.isCoinbase) {
            R.string.transaction_row_status_mining_reward
        } else {
            R.string.transaction_row_status_received
        },
        statusRes = if (record.status == L1TxUiStatus.PENDING) {
            R.string.transaction_row_status_processing
        } else {
            -1
        },
        iconType = TxDisplayCacheEntry.ICON_RECEIVED,
        iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
        filterFlags = TxDisplayCacheEntry.FLAG_RECEIVED,
        valueDuffs = record.netAmountDuffs,
        timestampMs = record.timestampMs,
        isIncoming = true
    )
    }
}

/**
 * The shield/unshield pair moves value between the wallet and its own
 * shielded pool — a self-transfer, not a payment — so both list rows render
 * the INTERNAL (double-arrows) transfer icon instead of the sent/received
 * arrows (product spec; the fee-like kinds keep the sent arrow). A shield to
 * ANOTHER wallet ([AssetLockKind.SHIELD_EXTERNAL]) is a payment, not a pool
 * transfer, so it keeps the sent arrow.
 */
internal val AssetLockKind.isPoolTransfer: Boolean
    get() = this == AssetLockKind.SHIELD || this == AssetLockKind.UNSHIELD

/**
 * A Core → Shielded lock that pays an address not provably the wallet's own: proven
 * someone else's ([AssetLockKind.SHIELD_EXTERNAL]) or of an owner the app cannot tell
 * ([AssetLockKind.SHIELD_UNDECIDED]). A payment, never "Internal Transfer": signed, the
 * sent arrow, the shortened recipient as its pill.
 */
internal val AssetLockKind.isShieldSend: Boolean
    get() = this == AssetLockKind.SHIELD_EXTERNAL || this == AssetLockKind.SHIELD_UNDECIDED

/**
 * The HOME ROW title of an asset-lock kind (dashwallet-ios parity): the two
 * own-pool moves read "Internal Transfer" — their route pill
 * ([routeLabelRes]) names the direction — a Core → Shielded payment "Sending"
 * until Platform consumed its lock ([lockStatusRaw], [isShieldLockConsumed]) and
 * "Sent" after, every other kind its [assetLockTitleRes]. The detail sheet keeps
 * [assetLockTitleRes].
 */
internal fun assetLockRowTitleRes(kind: AssetLockKind, lockStatusRaw: Int? = null): Int = when {
    kind.isPoolTransfer -> R.string.transaction_row_internal_transfer
    kind == AssetLockKind.SHIELD_EXTERNAL -> if (isShieldLockConsumed(lockStatusRaw)) {
        R.string.transaction_row_status_sent
    } else {
        R.string.transaction_row_status_sending
    }
    else -> assetLockTitleRes(kind)
}

/**
 * The route pill of an asset-lock kind's row: the own shield "Transparent →
 * Shielded", the own unshield payout "Shielded → Transparent", none otherwise.
 * (A CoinJoin-funded shield cannot be told apart in the record, so it reads
 * "Transparent → Shielded" too.)
 */
internal val AssetLockKind.routeLabelRes: Int?
    get() = when (this) {
        AssetLockKind.SHIELD -> R.string.transaction_route_transparent_to_shielded
        AssetLockKind.UNSHIELD -> R.string.transaction_route_shielded_to_transparent
        // A Core → Shielded payment shows its shortened recipient
        // ([L1TxRowPlan.routeLabelText]); "Shielded" only when none was recorded.
        AssetLockKind.SHIELD_EXTERNAL, AssetLockKind.SHIELD_UNDECIDED -> R.string.transaction_route_shielded
        else -> null
    }

/**
 * Whether [this] kind is funded by an asset lock (`asset_locks` row): every kind
 * but the AssetUnlock payouts. Only these carry a lock status
 * ([isAssetLockInFlight]).
 */
internal val AssetLockKind.hasFundingLock: Boolean
    get() = this != AssetLockKind.UNSHIELD && this != AssetLockKind.UNSHIELD_EXTERNAL

/**
 * Whether an asset lock's `statusRaw` (the max over the txid's outpoints) says it
 * is still in flight — 1…3: broadcast, InstantSend/ChainLock proof, being
 * consumed on Platform (dashwallet-ios `Transaction` parity). 0 (built, not yet
 * broadcast), 4/6 (consumed / completed), 5 (unknown outcome) and no lock row are
 * not shown as pending. Pure.
 */
internal fun isAssetLockInFlight(statusRaw: Int?): Boolean = statusRaw != null && statusRaw in 1..3

/**
 * The secondary status of an asset-lock funding row: "Pending" while its lock is in
 * flight — except a Core → Shielded payment to someone else, whose "Sending" title says it.
 */
private fun assetLockStatusRes(kind: AssetLockKind, lockPending: Boolean): Int =
    if (lockPending && kind.hasFundingLock && kind != AssetLockKind.SHIELD_EXTERNAL) {
        R.string.transaction_row_status_pending
    } else {
        -1
    }

/**
 * The kinds an OUTGOING asset lock can carry: the Platform-funding ones (the
 * Platform-address send included), the shield (a lock into the wallet's own
 * pool, kept on its transfer treatment) and the third-party shielded send. The
 * unshield pair are AssetUnlocks, recorded INCOMING, never an outgoing lock.
 */
internal val AssetLockKind.appliesToOutgoing: Boolean
    get() = this == AssetLockKind.UPGRADE || this == AssetLockKind.TOPUP ||
        this == AssetLockKind.INVITE || this == AssetLockKind.SHIELD ||
        this == AssetLockKind.PLATFORM || this == AssetLockKind.SHIELD_EXTERNAL ||
        this == AssetLockKind.SHIELD_UNDECIDED

/**
 * Whether the display pass asks the asset-lock resolver about an OUTGOING
 * record: only when the SDK typed it an AssetLock. A plain send never pays the
 * probe. Pure — host-testable.
 */
internal fun probesOutgoingAssetLockKind(record: L1TxUiRecord): Boolean =
    record.direction == L1TxUiDirection.OUTGOING && record.transactionTypeKind == TX_TYPE_KIND_ASSET_LOCK

/** The list/detail title string for a Platform-funding asset-lock kind. */
internal fun assetLockTitleRes(kind: AssetLockKind): Int = when (kind) {
    AssetLockKind.UPGRADE -> R.string.dashpay_upgrade_fee
    AssetLockKind.TOPUP -> R.string.dashpay_topup_fee
    // Brian's exact wording: the L1 non-private invite reads "Invitation"
    // (NOT the "Invite Fee" used elsewhere), the shield-in "Shielded", the
    // unshield/withdraw "Unshielded".
    AssetLockKind.INVITE -> R.string.transaction_row_invitation
    AssetLockKind.SHIELD -> R.string.transaction_row_shielded
    // Core → Platform-address send: a payment, so the sent arrow, titled "Platform".
    AssetLockKind.PLATFORM -> R.string.transaction_row_platform
    // Core → third-party shielded-address send: a payment like PLATFORM (sent
    // arrow — not a pool transfer), titled by its destination like PLATFORM.
    AssetLockKind.SHIELD_EXTERNAL -> R.string.transaction_row_shielded
    // A Core → Shielded lock whose recipient's owner the app cannot tell (dashwallet-ios
    // "Shielded transfer"): neither a payment nor an own transfer.
    AssetLockKind.SHIELD_UNDECIDED -> R.string.transaction_row_shielded_transfer
    AssetLockKind.UNSHIELD -> R.string.transaction_row_unshielded
    // Every AssetUnlock without evidence that THIS wallet's pool authored it.
    // A received AssetUnlock carries no source, so it may be a Platform address
    // withdrawal (sendable via Advanced External Send, Platform → Core), a
    // Platform identity credit withdrawal (evonode reward withdrawals included)
    // or a foreign shielded pool's unshield. "Unshielded" mislabels the first
    // two, so the row reads plain "Withdrawal" (user decision, 2026-11-08,
    // replacing "Unshielded Withdrawal" of 2026-09-30); the arrow still
    // carries the receive.
    AssetLockKind.UNSHIELD_EXTERNAL -> R.string.transaction_row_withdrawal
}

/**
 * Whether this group-cache row means "this tx is rendered as part of a MULTI-tx
 * group row" — a dashj-era CoinJoin/CrowdNode set whose display rowId is the
 * GROUP id, not the txid. Those rows are never planned/updated from an SDK
 * record (the SDK knows individual transactions, not dashj's grouping).
 *
 * ROOT CAUSE FIX (verified on-device, S22): this used to be written as
 * `groupId != txId`, which is WRONG for a plain single-tx wrapper — its
 * [TxGroupCacheEntry.groupId] is the txid in BASE58
 * ([de.schildbach.wallet.transactions.TransactionWrapperHelper.wrapTransactions],
 * `txId.toStringBase58()`) while [TxGroupCacheEntry.txId] and the display rowId
 * are the lowercase HEX txid. Every ordinary send/receive that went through a
 * dashj cache rebuild therefore looked "grouped" and was silently EXCLUDED from
 * every SDK sync pass, so a dashj misread (value 0 → green RECEIVED icon titled
 * "Sending", stuck "Processing") could never be corrected. The wrapper TYPE is
 * the exact, id-format-independent signal: [TxGroupCacheEntry.TYPE_SINGLE] is by
 * definition one tx = one row keyed by that tx's hex id.
 */
internal val TxGroupCacheEntry.isMultiTxGroupRow: Boolean
    get() = wrapperType != TxGroupCacheEntry.TYPE_SINGLE

// ── Pure display-cache sync planning ──────────────────────────────────

/**
 * What one post-cutover sync pass should do to the display cache:
 * - [inserts]: rows for SDK transactions the cache has never displayed —
 *   the "invisible receive" fix (a tx the held dashj wallet never saw).
 * - [updates]: SURGICAL fixes to existing dashj-era rows whose live
 *   status dashj can no longer learn — the "stuck Sending" fix. Only the
 *   title/status strings change; value, metadata, contact and service
 *   fields are preserved, and time is only ever moved back to the block
 *   time ([redatedFromBlock]).
 * - [notifyIncoming]: freshly-discovered incoming transactions (subset of
 *   [inserts]) the user should get a coins-received notification for.
 */
internal data class L1DisplaySyncPlan(
    val inserts: List<TxDisplayCacheEntry>,
    val updates: List<TxDisplayCacheEntry>,
    /** (display txid, received duffs) per newly-discovered incoming tx. */
    val notifyIncoming: List<Pair<String, Long>>
)

/** Only notify receives first seen within this window (guards against re-notifying history after a cache wipe). */
internal const val L1_NOTIFY_RECENCY_WINDOW_MS = 24L * 60 * 60 * 1000

/**
 * How far a cached row's time may sit AFTER its block's header time before
 * [redatedFromBlock] treats it as wrong. A header may lag real time by about
 * an hour (it need only beat the median of the previous 11 blocks), so a tx
 * first seen just before it was mined can legitimately read up to that much
 * later than its block. Three hours clears that with margin, while a row a
 * restore stamped "now" for a tx mined days or years ago is far outside it.
 */
internal const val L1_BLOCK_TIME_SKEW_TOLERANCE_MS = 3L * 60 * 60 * 1000

/**
 * [entry] with the fee dropped from its value, when it was cached WITH it
 * (D-M-01). Rows authored while the store's fee column was NULL hold the
 * fee-included net; once the fee is known
 * ([L1TxUiRecord.sentValueWithoutFeeDuffs]) they take the fee-free value every
 * other row shows. It is the only value edit a service-tagged, swap,
 * asset-lock or "Internal" row ever takes, so it fires on the exact
 * fee-included figure alone: a row holding anything else (dashj's own fee-free
 * value on an upgraded wallet, a contact amount, a swap's own amount) is left as
 * it is. Contact rows are excluded outright: their value comes from the engine's
 * signed net, not this record. Idempotent — the corrected value no longer
 * equals the net. Returns [entry] itself when nothing changes. Pure —
 * host-testable.
 */
internal fun withoutCachedFee(
    entry: TxDisplayCacheEntry,
    record: L1TxUiRecord,
    contact: ResolvedTxContact?
): TxDisplayCacheEntry =
    if (contact == null && entry.contactUserId == null &&
        record.sentValueWithoutFeeDuffs != record.netAmountDuffs &&
        entry.valueSatoshis == record.netAmountDuffs
    ) {
        entry.copy(valueSatoshis = record.sentValueWithoutFeeDuffs)
    } else {
        entry
    }

/**
 * [entry], a gift-card row, with the amount of the send [record] proves it is.
 * A gift card purchase is always a send, but a row the dashj-side writer
 * ([de.schildbach.wallet.service.TxDisplayCacheService]) wrote for an SDK-built
 * payment can say otherwise: the held dashj wallet never saw a coin received
 * after the cutover, so with the input unrecognised it reports the change output
 * as money received, "Processing" for good (dashpay/dash-wallet#1745: a 0.3546
 * purchase shown as + 33.98163), and with only some inputs recognised a debit
 * that is too small. That writer no longer writes rows after the cutover
 * ([de.schildbach.wallet.service.dashjMayWriteDisplayRows]); this repairs the
 * rows it already wrote.
 *
 * The value follows a definitive OUTGOING record with a negative net on every
 * pass, as a plain row's does, so a net the store walker corrects later still
 * reaches the row. A row cached as a receipt also loses its secondary status
 * and moves to the sent filter bucket. The event feed's per-account records
 * are not definitive ([definitiveRecord] false). The title, icon and gift-card
 * flag stay the row's own. Idempotent. Returns [entry] itself when nothing
 * changes. Pure, host-testable.
 */
internal fun giftCardRowFromRecord(
    entry: TxDisplayCacheEntry,
    record: L1TxUiRecord,
    definitiveRecord: Boolean
): TxDisplayCacheEntry {
    if (!definitiveRecord || record.direction != L1TxUiDirection.OUTGOING || record.netAmountDuffs >= 0L) {
        return entry
    }
    // Zero too: dashj renders a value that is not negative as received, "Processing".
    val cachedAsReceipt = entry.valueSatoshis >= 0L
    // While the store walker has not recovered the fee, the record's sent value is
    // the net with the fee still in it. A row that is already a send keeps its
    // fee-free amount until the fee is known; a receipt is corrected regardless,
    // and the next pass with the fee settles the amount.
    if (!cachedAsReceipt && record.feeDuffs == null) return entry
    if (!cachedAsReceipt && entry.valueSatoshis == record.sentValueWithoutFeeDuffs) return entry
    return entry.copy(
        valueSatoshis = record.sentValueWithoutFeeDuffs,
        // A send carries no secondary status.
        statusText = if (cachedAsReceipt) "" else entry.statusText,
        filterFlags = if (cachedAsReceipt) {
            (entry.filterFlags and TxDisplayCacheEntry.FLAG_RECEIVED.inv()) or TxDisplayCacheEntry.FLAG_SENT
        } else {
            entry.filterFlags
        }
    )
}

/**
 * A transaction's stored historical exchange rate: [fiatValue] of [fiatCode] per
 * DASH. [timestampMs] is the transaction's time in the metadata table (0 when not
 * read); only the mixing group rate pass uses it, to find a group's latest member.
 */
internal data class TxStoredRate(val fiatCode: String, val fiatValue: Long, val timestampMs: Long = 0)

/**
 * The stored [rate] string of [currencyCode] as a [TxStoredRate], or null when
 * it is not a usable rate (yet).
 *
 * The metadata table holds three forms of a rate:
 *
 * 1. A decimal string ("28.15", always with a decimal point): what most writers
 *    store.
 * 2. The fiat value in its smallest unit, digits only ("2815000000"): what
 *    [de.schildbach.wallet.service.WalletTransactionMetadataProvider]'s
 *    transaction sync stored in older versions. Recognised by its form.
 * 3. Form 2 after a trip through Platform. It was published as the number
 *    2815000000 and is restored as "2.815E9": a decimal by its form, and
 *    100,000,000 times the real rate. Only its size tells it from form 1, so it
 *    is judged against [currentFiatValue], the current rate of the same
 *    currency: a real historical rate has never been near
 *    [SMALLEST_UNIT_RATE_MIN_RATIO] times the current one (DASH has moved by a
 *    few thousand times in its whole history), and form 3 is always far above
 *    it. Above that ratio the value is divided back.
 *
 * Form 3 is a whole number of smallest units written by `Double.toString`:
 * "28.0" or "2.815E9", never "28.00". So a decimal with a fraction ("28.15") and
 * a whole one in any other spelling ("28.00", what the local writers store) are
 * form 1 by their form and are used as they are, with or without a quote. A
 * whole number spelled that way ("28.0", "2.815E9", "2.5E7") is form 1 or 3
 * and cannot be judged without [currentFiatValue] (rates not loaded, as during
 * a restore, or a currency no longer quoted). It is then not used: null, and
 * the row keeps the rate it has until a pass that has the quote. Using it
 * unjudged would show billions per DASH for form 3.
 *
 * All arithmetic is in [java.math.BigDecimal]: form 3 of a rate above about 922
 * does not fit a fiat amount, so it must be divided back before it becomes one.
 * Pure.
 */
internal fun storedRateOrNull(currencyCode: String, rate: String, currentFiatValue: Long?): TxStoredRate? {
    if (rate.isEmpty()) return null
    val perFiat = java.math.BigDecimal.valueOf(SMALLEST_UNIT_PER_FIAT)
    val units = if (rate.all { it in '0'..'9' }) {
        java.math.BigDecimal(rate)
    } else {
        val value = try {
            java.math.BigDecimal(rate)
        } catch (e: NumberFormatException) {
            return null
        }
        val asDecimal = value.multiply(perFiat)
        val ambiguous = value.stripTrailingZeros().scale() <= 0 &&
            (rate.endsWith(".0") || rate.contains('E', ignoreCase = true))
        if (!ambiguous) {
            asDecimal
        } else {
            if (currentFiatValue == null || currentFiatValue <= 0L) return null
            val limit = java.math.BigDecimal.valueOf(currentFiatValue)
                .multiply(java.math.BigDecimal.valueOf(SMALLEST_UNIT_RATE_MIN_RATIO))
            if (asDecimal > limit) asDecimal.divide(perFiat) else asDecimal
        }
    }.setScale(0, java.math.RoundingMode.DOWN)
    if (units.signum() <= 0 || units > java.math.BigDecimal.valueOf(Long.MAX_VALUE)) return null
    return TxStoredRate(currencyCode, units.longValueExact())
}

/** A stored decimal rate more than this many times the current one was published in the smallest unit. */
internal const val SMALLEST_UNIT_RATE_MIN_RATIO = 100_000L

/** Smallest units per unit of fiat (eight decimals), the factor such a rate is off by. */
internal const val SMALLEST_UNIT_PER_FIAT = 100_000_000L

/**
 * [entry] with the transaction's [stored] historical exchange rate, when there
 * is one and the row holds another or none. The metadata table is the source of
 * a transaction's historical rate (recorded when it was sent or received, or
 * restored from Platform); the rate this writer can stamp by itself is only the
 * rate of the day it first saw the row. Applied on every pass, so a rate that
 * arrives after its row converges on the next one. Returns [entry] itself when
 * nothing changes. Pure, host-testable.
 */
internal fun withStoredRate(entry: TxDisplayCacheEntry, stored: TxStoredRate?): TxDisplayCacheEntry =
    if (stored == null ||
        (entry.exchangeRateFiatCode == stored.fiatCode && entry.exchangeRateFiatValue == stored.fiatValue)
    ) {
        entry
    } else {
        entry.copy(exchangeRateFiatCode = stored.fiatCode, exchangeRateFiatValue = stored.fiatValue)
    }

/**
 * The historical exchange rate each mixing group row takes, by group row id: the
 * stored rate of the group's LATEST transaction that has one. [members] are the
 * memberships of the groups to look at. A transaction inside a group has no row
 * of its own, so its rate can only show through the group row.
 *
 * "Latest" is by the transaction's time in the metadata table
 * ([TxStoredRate.timestampMs]), not by sort order: a member found in a later pass
 * is appended after the existing ones whatever its age, so the highest sort order
 * is not the newest transaction. Sort order only breaks a tie. A group with no
 * rated member keeps the rate it has, and a group whose row is not cached or
 * already holds that rate is not returned. Pure.
 */
internal fun planGroupRateUpdates(
    members: List<TxGroupCacheEntry>,
    storedRateByTxid: Map<String, TxStoredRate>,
    groupRowById: Map<String, TxDisplayCacheEntry>
): Map<String, TxStoredRate> = members.groupBy { it.groupId }.mapNotNull { (groupId, groupMembers) ->
    val latest = groupMembers.mapNotNull { m -> storedRateByTxid[m.txId]?.let { m to it } }
        .maxWithOrNull(compareBy({ it.second.timestampMs }, { it.first.sortOrder }))
        ?: return@mapNotNull null
    val row = groupRowById[groupId] ?: return@mapNotNull null
    if (withStoredRate(row, latest.second) === row) null else groupId to latest.second
}.toMap()

/**
 * The planned [inserts] carrying the memo, service tag and custom icon of
 * [metadataNow]: the presentable metadata of exactly these rows, read again right
 * before the write. The read returns only transactions that have some, so a row
 * absent from it has none now, and takes none: a memo cleared since the plan was
 * made must not come back with the insert. Pure.
 */
internal fun insertsWithCurrentMetadata(
    inserts: List<TxDisplayCacheEntry>,
    metadataNow: Map<String, PresentableTxMetadata>
): List<TxDisplayCacheEntry> = inserts.map { entry ->
    val meta = metadataNow[entry.rowId]
    val current = entry.copy(
        comment = meta?.memo ?: "",
        service = meta?.service,
        customIconId = meta?.customIconId?.toString()
    )
    if (current == entry) entry else current
}

/**
 * The planned [updates] whose row is still what the pass read: [readByRowId] is
 * the row each update was planned from, [currentByRowId] the row as it is now.
 * An update is a whole-row upsert, so one planned from a row that has changed
 * since (a memo saved, a decoration applied, the row deleted) would undo that
 * change. It is dropped, and the next pass plans it again from the new row.
 * Pure, host-testable.
 */
internal fun updatesOfUnchangedRows(
    updates: List<TxDisplayCacheEntry>,
    readByRowId: Map<String, TxDisplayCacheEntry>,
    currentByRowId: Map<String, TxDisplayCacheEntry>
): List<TxDisplayCacheEntry> = updates.filter { currentByRowId[it.rowId] == readByRowId[it.rowId] }

/**
 * [existing] with its time moved back to [record]'s block time when the cached
 * time is impossible: LATER than the block that contains the tx, by more than
 * [L1_BLOCK_TIME_SKEW_TOLERANCE_MS]. A tx can be seen before it is mined, never
 * long after, so such a time was never a sighting; it is a placeholder "now"
 * (a stub row inserted during a restore, before [planL1DisplaySync] skipped
 * stubs). Moving the time EARLIER only, and only to a block time, leaves every
 * genuine first-sighting time alone, including a tx that sat in the mempool for
 * days before it was mined. Returns [existing] itself when nothing changes.
 * Pure — host-testable.
 */
internal fun redatedFromBlock(existing: TxDisplayCacheEntry, record: L1TxUiRecord): TxDisplayCacheEntry {
    val blockMs = record.blockTimestampMs
    if (blockMs <= 0L || existing.time - blockMs <= L1_BLOCK_TIME_SKEW_TOLERANCE_MS) return existing
    return existing.copy(time = blockMs)
}

/**
 * Pure sync-pass planner. Rules:
 * - Transactions living inside a multi-tx group row ([groupedTxIds]) are
 *   never touched — group rows are dashj-era history.
 * - Unknown rowIds become full inserts rendered purely from the SDK
 *   record; incoming inserts within the recency window also notify.
 * - Existing rows are updated ONLY to reflect lock knowledge dashj is
 *   blind to post-cutover, and only when the row is a plain send/receive
 *   (no gift card, no swap, no error, not CoinJoin):
 *   - title "Sending" → "Sent" once the SDK saw any lock/confirmation;
 *   - secondary "Processing" cleared once the tx is locked OR in a block
 *     (dashj never shows "Processing" for a BUILDING tx — see
 *     [de.schildbach.wallet.ui.transactions.TxResourceMapper]);
 *   - secondary "Confirming" cleared only once INSTANT_LOCKED or
 *     CHAINLOCKED (dashj keeps it while building unlocked <6 confs).
 *   A row whose only extra semantics is a metadata-supplied `service`
 *   classification still takes these status edges (its title/status ARE
 *   the plain pending texts) but none of the value/rate/shape re-stamps.
 * - SDK store stubs ([L1TxUiRecord.isStoreStub]) are skipped outright.
 * - Every existing row, the never-touch ones included, takes
 *   [redatedFromBlock]: a time later than the tx's own block is reset to it.
 * - A non-contact sent row holding exactly the fee-included net takes the
 *   fee-free value ([L1TxUiRecord.sentValueWithoutFeeDuffs]) once the fee is
 *   known ([withoutCachedFee]) — service-tagged, swap and gift-card rows
 *   included.
 * - A gift-card row takes the value of a definitive OUTGOING record, and one
 *   cached as a receipt also the empty status and the sent filter bucket
 *   ([giftCardRowFromRecord]). Its "Processing" clears once the tx is locked or
 *   in a block, its "Confirming" once it is locked.
 * Everything else is left byte-identical.
 */
internal fun planL1DisplaySync(
    records: List<L1TxUiRecord>,
    existingByRowId: Map<String, TxDisplayCacheEntry>,
    groupedTxIds: Set<String>,
    resolve: (Int) -> String,
    nowMs: Long,
    notifyWindowMs: Long = L1_NOTIFY_RECENCY_WINDOW_MS,
    // Current exchange rate to stamp on FRESH INCOMING inserts, mirroring
    // BlockchainServiceImpl.onCoinsReceived. Both null when the rate is
    // unavailable (or for non-incoming inserts) — the row then carries no
    // historical rate, exactly as before this fix.
    incomingFiatCode: String? = null,
    incomingFiatValue: Long? = null,
    // Platform-funding role per (INTERNAL/COINJOIN, or OUTGOING AssetLock) txid,
    // resolved app-side before this pure planner runs — turns the mislabelled
    // "Internal"/"Sent" row into the SENT "…Fee" it funded. Empty = no known
    // asset locks.
    kindByTxid: Map<String, AssetLockKind> = emptyMap(),
    // Resolved DashPay contact per txid, from the dashj DIP-15 resolver run
    // app-side before this pure planner runs — stamps the avatar/username on
    // the row's avatar/username. Empty = no contact attribution.
    contactByTxid: Map<String, ResolvedTxContact> = emptyMap(),
    // The engine's authoritative signed wallet net per txid, captured at event
    // ingest — the source of truth for a contact row's direction and amount (the SDK
    // record's own columns are wrong for a friendship send). Absent for a txid whose
    // engine net was never observed; the contact row then keeps the SDK record's
    // direction/value (and, once a row is cached correctly, is never regressed —
    // the re-plan only fires when an authoritative net is present).
    signedNetByTxid: Map<String, Long> = emptyMap(),
    // Presentable tx metadata per txid (memo / service / custom icon), read app-side
    // before this pure planner runs — the SAME join the dashj-era builder applies
    // ([de.schildbach.wallet.service.TxDisplayCacheService]'s renderEntry), so a row
    // whose metadata already exists at build time (platform metadata synced before
    // the L1 scan reached the tx) is born decorated instead of waiting for a
    // metadata-change emission. Decoration only — never direction/value. Empty = no
    // metadata known (rows insert bare, as before).
    metadataByTxid: Map<String, PresentableTxMetadata> = emptyMap(),
    // The stored historical exchange rate per txid, read app-side from the metadata
    // table before this pure planner runs. It wins over the current rate on an
    // insert and replaces a different rate on any existing row, the never-touch
    // rows included: a rate is not part of a row's shape ([withStoredRate]).
    // Empty = no stored rates known (rows keep the current-rate rules).
    storedRateByTxid: Map<String, TxStoredRate> = emptyMap(),
    // Whether [records] came from the SDK's persisted `transactions` table (the Room
    // SNAPSHOT feed) — one wallet-wide row per txid, and therefore DEFINITIVE for a
    // plain row's direction/amount. False for the engine's instant tx feed, whose
    // Detected events are PER-ACCOUNT: one multi-account self-spend emits both an
    // OUTGOING and an INCOMING event for the same txid, so a single event record's
    // plain direction must never re-shape an EXISTING row. Inserts and the surgical
    // status/kind/contact edges still apply to both feeds — as does the INTERNAL
    // re-shape: an INTERNAL-direction record (either the SDK's own classification or
    // the event pipeline's proved sibling-pair reshape, see
    // [CutoverUiDataService.seenEventDirections]) corrects a plain cached row to the
    // internal/transfer shape regardless of feed.
    restampFromDefinitiveRecord: Boolean = true,
    // The asset-lock `statusRaw` per funding-lock txid (the max over its outpoints;
    // null = no lock row), read app-side before this pure planner runs. A txid is
    // present only when its read SUCCEEDED: a kind row whose status is absent keeps
    // the status text it has (an unreadable status is never "not pending").
    lockStatusByTxid: Map<String, Int?> = emptyMap(),
    // The recorded recipient (display form; null = none recorded) per Core → Shielded send
    // txid ([AssetLockKind.isShieldSend]), read app-side before this pure planner runs. A
    // txid is present only when its read SUCCEEDED: a row whose recipient is absent keeps
    // the pill it shows.
    shieldRecipientByTxid: Map<String, String?> = emptyMap(),
    // Txids proved NOT to be self-transfers (an output pays outside the wallet),
    // read app-side before this pure planner runs. A cached "Internal" row for one
    // of them is a send the old both-siblings rule mislabelled, and a definitive
    // OUTGOING record re-stamps it like a plain row (a service-tagged one too).
    // Empty = no proof read.
    provenSendTxids: Set<String> = emptySet()
): L1DisplaySyncPlan {
    val inserts = mutableListOf<TxDisplayCacheEntry>()
    val updates = mutableListOf<TxDisplayCacheEntry>()
    val notify = mutableListOf<Pair<String, Long>>()

    // The three PLAIN direction titles. A cached row carrying one of them was
    // classified by its writer as an ordinary send/receive, so the SDK record may
    // re-author its whole display shape. Any other title means richer semantics
    // the SDK record cannot reproduce — "Internal", the CoinJoin family
    // ("Mixing"/"Create denominations"/"Mixing fee"/"Combine dust"), the
    // Platform asset-lock family ("Shielded"/"Unshielded"/"Upgrade Fee"/
    // "Invitation"/"Topup Fee"), masternode registration/update, "Mining reward"
    // and the gift-card/error labels — and is never re-stamped by the plain path.
    val plainDirectionTitles = setOf(
        resolve(R.string.transaction_row_status_sending),
        resolve(R.string.transaction_row_status_sent),
        resolve(R.string.transaction_row_status_received)
    )

    for (record in records) {
        if (record.txidHex in groupedTxIds) continue
        // A stub carries nothing displayable (net 0, no direction, no time). Rendering
        // it inserted a "Received 0" row stamped NOW, and the real record later fixed
        // that row's value and title but never its time, so a restore dated history it
        // scanned as "today". Skip it; the real record reaches this planner on a later
        // pass (the periodic full walk re-reads every TXO's transaction).
        if (record.isStoreStub) continue
        val contact = contactByTxid[record.txidHex]
        val contactSignedNet = signedNetByTxid[record.txidHex]
        val plan = planL1TxRow(
            record,
            kindByTxid[record.txidHex],
            contact,
            contactSignedNet,
            lockPending = isAssetLockInFlight(lockStatusByTxid[record.txidHex]),
            lockStatusRaw = lockStatusByTxid[record.txidHex],
            shieldRecipientAddress = shieldRecipientByTxid[record.txidHex]
        )
        val existing = existingByRowId[record.txidHex]

        if (existing == null) {
            // Build-time metadata join (renderEntry parity): memo, service and the
            // custom (merchant/service) icon. The direction shape above stays the
            // record's — metadata never drives value or direction.
            val meta = metadataByTxid[record.txidHex]
            val storedRate = storedRateByTxid[record.txidHex]
            inserts += TxDisplayCacheEntry(
                rowId = plan.rowId,
                title = resolve(plan.titleRes),
                valueSatoshis = plan.valueDuffs,
                iconType = plan.iconType,
                iconBgType = plan.iconBgType,
                statusText = if (plan.statusRes != -1) resolve(plan.statusRes) else "",
                comment = meta?.memo ?: "",
                transactionAmount = 1,
                time = if (plan.timestampMs > 0) plan.timestampMs else nowMs,
                hasErrors = false,
                service = meta?.service,
                // Stamp the current fiat rate on every fresh SDK-discovered row,
                // mirroring BlockchainServiceImpl.onCoinsReceived — the held dashj
                // wallet never sees these SDK-only txs, so nothing else records
                // their rate. Bug C: the SDK send path never sets tx.exchangeRate,
                // so an OUTGOING insert previously carried no rate → the row showed
                // fiat "not available". The tx happens "now", so the current rate
                // is the correct historical rate for both directions (and internal
                // moves). Both fields stay null only when the rate is unavailable.
                exchangeRateFiatCode = storedRate?.fiatCode ?: incomingFiatCode,
                exchangeRateFiatValue = storedRate?.fiatValue ?: incomingFiatValue,
                // Stamp the DIP-15 contact so the row shows the contact avatar
                // (the adapter renders it only when contact != null / the entry
                // carries a contactUsername+contactUserId). Null-safe: an
                // un-attributed SDK row keeps the direction icon, as before.
                contactUsername = contact?.username,
                contactDisplayName = contact?.displayName,
                contactAvatarUrl = contact?.avatarUrl,
                contactUserId = contact?.userId,
                filterFlags = plan.filterFlags,
                customIconId = meta?.customIconId?.toString(),
                routeLabel = plan.routeLabelText ?: plan.routeLabelRes?.let(resolve),
                signless = plan.signless
            )
            if (plan.isIncoming && record.netAmountDuffs > 0 &&
                record.timestampMs >= nowMs - notifyWindowMs
            ) {
                notify += record.txidHex to record.netAmountDuffs
            }
            continue
        }

        // Surgical status refresh of a dashj-era row. Never touch rows
        // with richer semantics than a plain send/receive.
        //
        // A DEX swap row is one of those: its title/icon come from the `swap_orders`
        // record ([de.schildbach.wallet.service.planSwapRowDecorations]) and the SDK
        // record cannot reproduce them. `swapStatus` is checked rather than `service`
        // because the service column alone is not proof: a rebuild that raced an
        // unpopulated metadata map leaves a swap row plainly rendered with service
        // null, and the definitive re-stamp below would then re-title it "Sending" —
        // permanently for a Maya drain, whose SDK `context` never leaves the mempool
        // (verified on-device, 2026-08-07 Maya field test). The swap reconciler
        // restores swapStatus on the next display-cache write signal, so this guard
        // then holds the row stable instead of flip-flopping once per sync pass.
        //
        // The one edit EVERY row takes, the never-touch rows included: a time that is
        // impossible for the record's block (see [redatedFromBlock]).
        // Every existing row also takes its filter categories from the record
        // ([l1CategoryFlags]): flags only, and only what the record and its resolved kind
        // prove. This is how rows cached before the categories existed (schema < 25) or
        // authored by the per-account event feed (no type kind) get them, and how a
        // self-payment the dashj writer cached with Sent before the cutover loses it (a
        // proven plain internal transfer fits no category). A contact row, resolved this
        // pass or already attributed, is never cleared as internal: its direction is the
        // engine's signed net, not the record's. An undecided kind never reaches this loop
        // (its txid is left out of the pass).
        val redated = withL1CategoryFlags(
            redatedFromBlock(existing, record),
            record,
            kindByTxid[record.txidHex],
            contactShaped = contact != null || existing.contactUserId != null || existing.contactUsername != null
        )
        if (existing.hasErrors || existing.swapStatus != null ||
            (existing.filterFlags and TxDisplayCacheEntry.FLAG_GIFT_CARD) != 0 ||
            (existing.filterFlags and TxDisplayCacheEntry.FLAG_COINJOIN) != 0
        ) {
            // Swap and gift-card rows are sends too, so they also take the fee-only
            // value fix ([withoutCachedFee]) — their title/icon/status stay theirs.
            // A gift-card row also takes the amount of a definitive OUTGOING record
            // ([giftCardRowFromRecord]).
            // Error and CoinJoin rows take nothing else.
            val kept = if (existing.hasErrors || (existing.filterFlags and TxDisplayCacheEntry.FLAG_COINJOIN) != 0) {
                redated
            } else if (existing.swapStatus == null) {
                val row = giftCardRowFromRecord(
                    withoutCachedFee(redated, record, contact), record, restampFromDefinitiveRecord
                )
                // A gift-card row can carry a pending status too (the store recorded it
                // as incoming, a row decorated while pending, or one dashj cached
                // before the cutover). It settles like a plain row's: "Processing" on a
                // lock or a block, "Confirming" on a lock only. The title, value and
                // flags stay the row's.
                val lockedNow = record.status == L1TxUiStatus.INSTANT_LOCKED ||
                    record.status == L1TxUiStatus.CHAINLOCKED
                val settled = lockedNow || record.status == L1TxUiStatus.IN_BLOCK
                val clears = (settled && row.statusText == resolve(R.string.transaction_row_status_processing)) ||
                    (lockedNow && row.statusText == resolve(R.string.transaction_row_status_confirming))
                if (clears && row.statusText.isNotEmpty()) row.copy(statusText = "") else row
            } else {
                withoutCachedFee(redated, record, contact)
            }
            val rated = withStoredRate(kept, storedRateByTxid[record.txidHex])
            if (rated != existing) updates += rated
            continue
        }
        // A service-CLASSIFIED row is only half-rich. The service column is a
        // metadata tag (build-time join above, or the late-metadata decoration in
        // [de.schildbach.wallet.service.planMetadataRowDecorations]) that drives
        // click-through and the merchant icon — its title/status still read
        // "Sending"/"Processing" and must keep transitioning, or a row classified
        // while pending sticks there past its lock (the metadata tag is not an
        // alternate status feed the way `swap_orders` is). So such a row takes
        // ONLY the two surgical status edges below; every value/rate/shape
        // re-stamp further down stays off it — same as before the guard split.
        val serviceClassified = existing.service != null

        var updated = redated
        if (existing.title == resolve(R.string.transaction_row_status_sending) &&
            plan.titleRes == R.string.transaction_row_status_sent
        ) {
            updated = updated.copy(title = resolve(plan.titleRes))
        }
        val locked = record.status == L1TxUiStatus.INSTANT_LOCKED ||
            record.status == L1TxUiStatus.CHAINLOCKED
        // "Processing" also clears on a plain block confirmation: dashj's
        // TxResourceMapper only shows "Processing" while confidence is
        // PENDING — a BUILDING (in-block) tx shows "Confirming" or nothing.
        // Without this, a dropped islock event leaves an incoming row
        // "Processing" until a CHAINLOCK context lands (~1 extra block,
        // unbounded if chainlocks stall). "Confirming" still clears only on
        // a lock, matching dashj (BUILDING <6 confs unlocked keeps it).
        val confirmed = locked || record.status == L1TxUiStatus.IN_BLOCK
        if (updated.statusText.isNotEmpty() &&
            ((confirmed && updated.statusText == resolve(R.string.transaction_row_status_processing)) ||
                (locked && updated.statusText == resolve(R.string.transaction_row_status_confirming)))
        ) {
            updated = updated.copy(statusText = "")
        }
        // Ahead of the service exit so a merchant send converges too.
        updated = withoutCachedFee(updated, record, contact)
        // So is the stored historical rate. The current-rate stamp further down only
        // fills a row that still has none.
        updated = withStoredRate(updated, storedRateByTxid[record.txidHex])
        if (serviceClassified) {
            // Status transitions only (see the guard split above) — except a
            // row whose DIRECTION the definitive record contradicts: a send
            // shown as "Received" (the change sibling authored it) or as a
            // proved-mislabelled "Internal" ([provenSendTxids]), a send carrying
            // one account's amount, and a self-transfer still shown as a send.
            // The service tag is decoration; it says nothing of direction or amount.
            val serviceSendMisread = restampFromDefinitiveRecord &&
                record.direction == L1TxUiDirection.OUTGOING &&
                record.netAmountDuffs != 0L &&
                kindByTxid[record.txidHex] == null &&
                contact == null &&
                updated.contactUserId == null &&
                (
                    updated.title == resolve(R.string.transaction_row_status_received) ||
                        (
                            record.txidHex in provenSendTxids &&
                                updated.title == resolve(R.string.transaction_row_status_sent_internally)
                            )
                    )
            if (serviceSendMisread) {
                // A row cached as "Received", or holding a positive amount (an
                // "Internal" row a partial two-account pair net wrote), has the wrong
                // sign for a send, so it takes the record's amount at once. An
                // "Internal" row holding a debit keeps it until the fee is known, as
                // a send row does below (and [giftCardRowFromRecord]).
                val cachedAsReceipt = updated.title == resolve(R.string.transaction_row_status_received) ||
                    updated.valueSatoshis > 0L
                updated = updated.copy(
                    title = resolve(plan.titleRes),
                    iconType = plan.iconType,
                    iconBgType = plan.iconBgType,
                    filterFlags = plan.filterFlags,
                    valueSatoshis = if (cachedAsReceipt || record.feeDuffs != null) {
                        plan.valueDuffs
                    } else {
                        updated.valueSatoshis
                    },
                    statusText = if (plan.statusRes != -1) resolve(plan.statusRes) else ""
                )
            } else if (restampFromDefinitiveRecord &&
                record.direction == L1TxUiDirection.OUTGOING &&
                record.netAmountDuffs < 0L &&
                // A row that is already a send keeps its fee-free amount until
                // the walker knows the fee (as [giftCardRowFromRecord] does).
                record.feeDuffs != null &&
                kindByTxid[record.txidHex] == null &&
                contact == null &&
                updated.contactUserId == null &&
                (
                    updated.title == resolve(R.string.transaction_row_status_sending) ||
                        updated.title == resolve(R.string.transaction_row_status_sent)
                    ) &&
                (
                    updated.valueSatoshis != record.sentValueWithoutFeeDuffs ||
                        updated.iconType == TxDisplayCacheEntry.ICON_RECEIVED ||
                        (updated.filterFlags and TxDisplayCacheEntry.FLAG_RECEIVED) != 0
                    )
            ) {
                // A send the first per-account event authored with that account's
                // slice (a coin from a DashPay receiving account, its change in
                // another account) takes the wallet-wide amount. One that event drew
                // as a receipt also takes the send's icon and the Sent filter; a
                // merchant icon and every other filter flag stay the row's.
                val drawnAsReceipt = updated.iconType == TxDisplayCacheEntry.ICON_RECEIVED
                updated = updated.copy(
                    valueSatoshis = record.sentValueWithoutFeeDuffs,
                    iconType = if (drawnAsReceipt) plan.iconType else updated.iconType,
                    iconBgType = if (drawnAsReceipt) plan.iconBgType else updated.iconBgType,
                    filterFlags = if ((updated.filterFlags and TxDisplayCacheEntry.FLAG_RECEIVED) != 0) {
                        (updated.filterFlags and TxDisplayCacheEntry.FLAG_RECEIVED.inv()) or
                            TxDisplayCacheEntry.FLAG_SENT
                    } else {
                        updated.filterFlags
                    }
                )
            } else if (record.direction == L1TxUiDirection.INTERNAL &&
                kindByTxid[record.txidHex] == null &&
                contact == null &&
                updated.contactUserId == null
            ) {
                // A self-transfer — the walker's fee-only send ([feeOnlySendAsInternal])
                // or a proved sibling pair — takes the same "Internal" shape as an
                // untagged row (the re-shape below, which this exit skips), so
                // history agrees with the detail screen and the CSV export. The
                // service tag stays. Any net: a pair from two or more spending
                // accounts can combine to a positive one. The amount changes only
                // from a negative net with a known fee, as in the repairs beside
                // it; a positive pair net is partial, so the cached amount stays
                // until the store's record supplies the wallet-wide one.
                if (updated.title in plainDirectionTitles) {
                    updated = updated.copy(
                        title = resolve(plan.titleRes),
                        iconType = plan.iconType,
                        iconBgType = plan.iconBgType,
                        filterFlags = plan.filterFlags,
                        valueSatoshis = if (record.feeDuffs != null && record.netAmountDuffs < 0L) {
                            plan.valueDuffs
                        } else {
                            updated.valueSatoshis
                        },
                        statusText = ""
                    )
                } else if (restampFromDefinitiveRecord &&
                    record.netAmountDuffs < 0L &&
                    record.feeDuffs != null &&
                    updated.title == resolve(R.string.transaction_row_status_sent_internally) &&
                    updated.valueSatoshis != plan.valueDuffs
                ) {
                    updated = updated.copy(valueSatoshis = plan.valueDuffs)
                }
            }
            if (updated != existing) updates += updated
            continue
        }

        // Re-stamp degenerate carried-over / pre-block rows. A dashj-era or
        // event-born row can carry value=0 (attribution not yet written) or a
        // null historical rate; once the SDK record has strictly better data,
        // refresh ONLY those degenerate fields. Idempotent — a row that already
        // has a value/rate is never rewritten, so user memo/contact/service and
        // the tax category (a separate table) are all preserved via copy().
        if (updated.valueSatoshis == 0L && plan.valueDuffs != 0L) {
            // A zero-value row may also carry the wrong direction/label, so
            // refresh the whole display shape from the plan (title/icon/flags).
            updated = updated.copy(
                valueSatoshis = plan.valueDuffs,
                iconType = plan.iconType,
                iconBgType = plan.iconBgType,
                filterFlags = plan.filterFlags,
                title = resolve(plan.titleRes)
            )
        }
        if (updated.exchangeRateFiatCode == null && incomingFiatValue != null) {
            // Stamp the current rate (same current-rate semantics the insert
            // path uses) — the SDK send path never records tx.exchangeRate, so
            // nothing else fills the rate for these SDK-only rows.
            updated = updated.copy(
                exchangeRateFiatCode = incomingFiatCode,
                exchangeRateFiatValue = incomingFiatValue
            )
        }
        // Re-stamp an already-cached row's DISPLAY SHAPE once its Platform-funding
        // kind is known. Covers (a) the "Internal" → "…Fee" relabel race (the
        // ASSET_LOCK_TXID persist races the first tx-feed insert, so the asset-lock
        // row is usually cached as "Internal" before resolveAssetLockKind can
        // classify it — the ~60s re-resolve lands the UPGRADE label here); (b) an
        // unshield cached "Received" before its UNSHIELD classification resolved;
        // and (c) rows cached under an older kind treatment (e.g. shield/unshield
        // rows stamped with sent/received arrows before the transfer-icon spec).
        // Only title/icon/background/filter are touched — value, time, rate, memo
        // and contact fields are preserved via copy(). Idempotent: once the shape
        // matches the plan, nothing is written. The never-touch guards above
        // already excluded service/gift-card/error/CoinJoin rows, and kindByTxid
        // is only populated for INTERNAL/COINJOIN/INCOMING self-moves and for
        // OUTGOING records the SDK typed an AssetLock. (d) is that last case: a
        // restored asset lock the store walker corrected to OUTGOING, cached
        // "Sent" before its kind resolved. Its value is definitive too — the
        // plain-row re-stamp below, which would otherwise keep it current, skips
        // kind rows — so a snapshot record also carries the value over.
        val kind = kindByTxid[record.txidHex]
        if (kind != null) {
            // A Core → Shielded payment whose lock status was not read this pass keeps its
            // "Sending"/"Sent" (an unreadable status is never "not consumed").
            val desiredTitle = if (kind == AssetLockKind.SHIELD_EXTERNAL &&
                record.txidHex !in lockStatusByTxid &&
                (
                    updated.title == resolve(R.string.transaction_row_status_sending) ||
                        updated.title == resolve(R.string.transaction_row_status_sent)
                    )
            ) {
                updated.title
            } else {
                resolve(plan.titleRes)
            }
            val desiredValue = if (restampFromDefinitiveRecord &&
                record.direction == L1TxUiDirection.OUTGOING &&
                record.netAmountDuffs != 0L
            ) {
                plan.valueDuffs
            } else {
                updated.valueSatoshis
            }
            // A Core → Shielded payment whose recipient was not read this pass keeps its pill.
            val desiredRoute = if (kind.isShieldSend && record.txidHex !in shieldRecipientByTxid &&
                updated.routeLabel != null
            ) {
                updated.routeLabel
            } else {
                plan.routeLabelText ?: plan.routeLabelRes?.let(resolve)
            }
            // The lock's "Pending" follows its status, but only when this pass READ
            // it: an unreadable status keeps what the row shows. The AssetUnlock
            // kinds have no lock; their "Processing" follows the surgical rules above.
            val desiredStatus = if (kind.hasFundingLock && record.txidHex in lockStatusByTxid) {
                if (plan.statusRes != -1) resolve(plan.statusRes) else ""
            } else {
                updated.statusText
            }
            if (updated.title != desiredTitle ||
                updated.iconType != plan.iconType ||
                updated.iconBgType != plan.iconBgType ||
                updated.filterFlags != plan.filterFlags ||
                updated.valueSatoshis != desiredValue ||
                updated.routeLabel != desiredRoute ||
                updated.signless != plan.signless ||
                updated.statusText != desiredStatus
            ) {
                updated = updated.copy(
                    title = desiredTitle,
                    iconType = plan.iconType,
                    iconBgType = plan.iconBgType,
                    filterFlags = plan.filterFlags,
                    valueSatoshis = desiredValue,
                    routeLabel = desiredRoute,
                    signless = plan.signless,
                    statusText = desiredStatus
                )
            }
        }
        // Re-shape a PLAIN cached row into an INTERNAL (self-transfer) row once the
        // record is known INTERNAL. The SDK classifies PER ACCOUNT, so one
        // wallet-internal tx (e.g. an account sweep) emits BOTH an outgoing and an
        // incoming event for the same txid, and whichever landed first authored the
        // row as "Sending"/"Received" — observed live as "Received +0.5" rows (and a
        // coins-received notification) for money that never left the wallet. When the
        // sibling pair is proved a self-transfer ([CutoverUiDataService.handleTxEvent]
        // reshapes the record to INTERNAL with the combined net) — or when the SDK's own
        // definitive record says INTERNAL — the cached plain row is corrected to the
        // internal/transfer shape. The row's own TIME is deliberately preserved (the
        // second event must not restamp the first sighting's timestamp), as are memo,
        // rate and every other non-display column. Carve-outs: asset-lock kinds
        // (their own re-stamp above owns the shape), contact rows (attribution means
        // it was a payment, not a self-move), rows with richer-than-plain titles, and
        // the service/gift-card/error/CoinJoin rows already `continue`d above.
        // Idempotent: once the row reads "Internal" its title is no longer plain and
        // this block never fires again.
        if (record.direction == L1TxUiDirection.INTERNAL &&
            kindByTxid[record.txidHex] == null &&
            contact == null &&
            updated.contactUserId == null &&
            updated.title in plainDirectionTitles
        ) {
            updated = updated.copy(
                title = resolve(plan.titleRes),
                iconType = plan.iconType,
                iconBgType = plan.iconBgType,
                filterFlags = plan.filterFlags,
                valueSatoshis = plan.valueDuffs,
                statusText = ""
            )
        } else if (restampFromDefinitiveRecord &&
            record.direction == L1TxUiDirection.INTERNAL &&
            record.netAmountDuffs < 0L &&
            record.feeDuffs != null &&
            kindByTxid[record.txidHex] == null &&
            contact == null &&
            updated.contactUserId == null &&
            updated.title == resolve(R.string.transaction_row_status_sent_internally) &&
            updated.valueSatoshis != plan.valueDuffs
        ) {
            // An "Internal" row takes the store's wallet-wide amount. The event
            // pipeline's combined net (first OUTGOING + first INCOMING) is short
            // for a self-transfer that spent from two or more accounts: a second
            // OUTGOING sibling is indistinguishable from a re-emit. Fee known
            // only, so a settled fee-free row never flips to the fee-included net.
            updated = updated.copy(valueSatoshis = plan.valueDuffs)
        }
        // Re-stamp a PLAIN (non-contact, non-asset-lock) row whose cached display shape
        // DISAGREES with the SDK's definitive record. Post-cutover the SDK's
        // `transactions` row (direction + netAmount + context) is the source of truth for
        // an ordinary send/receive, and the dashj-side writers can only MISREAD an
        // SDK-authored send: with the funding inputs unconnected dashj values it at net 0,
        // which `TransactionRowView.fromTransaction` renders as a GREEN RECEIVED icon
        // titled "Sending" and stuck on "Processing" (verified on-device: a confirmed
        // −0.9645 max-send). The older repairs only covered rows carrying a contact
        // identity (or a value-0 row); a plain send fell through both, so nothing ever
        // corrected it. Carve-outs, all preserved:
        //  - service/gift-card/error/CoinJoin rows already `continue`d above;
        //  - asset-lock kinds (Shielded/Unshielded/Upgrade Fee/Invitation/Topup Fee) are
        //    excluded by kindByTxid and by [plainDirectionTitles];
        //  - contact rows are excluded here (they need the ENGINE's signed net — the SDK
        //    record's own net is the wrong +change for a friendship send) and handled by
        //    the authoritative re-plan below; the cached contact columns are checked too,
        //    so a pass whose contact resolution transiently failed still cannot regress an
        //    already-attributed row;
        //  - INTERNAL/COINJOIN records and zero-net records are not "definitive" (a
        //    2-participant testnet mixing round arrives as Outgoing/net=0), so a row is
        //    never re-labelled from one of those;
        //  - memo, exchange rate, time, transactionAmount, service and contact columns are
        //    untouched (copy() of the derived display fields only).
        // Idempotent: once the row equals the plan nothing is written, so a settled row
        // produces no update on any later pass.
        val definitiveRecord = restampFromDefinitiveRecord &&
            kindByTxid[record.txidHex] == null &&
            contact == null &&
            updated.contactUserId == null &&
            updated.contactUsername == null &&
            record.netAmountDuffs != 0L &&
            (record.direction == L1TxUiDirection.OUTGOING || record.direction == L1TxUiDirection.INCOMING)
        // The one "Internal" row this re-stamp may touch: a send the old
        // both-siblings rule labelled a self-transfer, proved by [provenSendTxids].
        val mislabelledInternal = record.direction == L1TxUiDirection.OUTGOING &&
            record.txidHex in provenSendTxids &&
            updated.title == resolve(R.string.transaction_row_status_sent_internally)
        if (definitiveRecord && (updated.title in plainDirectionTitles || mislabelledInternal)) {
            if (updated.iconType != plan.iconType ||
                updated.iconBgType != plan.iconBgType ||
                updated.filterFlags != plan.filterFlags ||
                updated.valueSatoshis != plan.valueDuffs
            ) {
                // A send carries no secondary status (OUTGOING plan.statusRes == -1), so
                // this clears the stale "Processing" a mislabelled RECEIVED row had
                // stamped. The one status the plan may NOT clear is "Confirming" on an
                // unlocked tx: dashj keeps it while BUILDING under 6 confirmations, and
                // the surgical rule above already owns that transition.
                val desiredStatus = if (plan.statusRes != -1) resolve(plan.statusRes) else ""
                val keepConfirming = !locked &&
                    updated.statusText == resolve(R.string.transaction_row_status_confirming)
                updated = updated.copy(
                    title = resolve(plan.titleRes),
                    iconType = plan.iconType,
                    iconBgType = plan.iconBgType,
                    filterFlags = plan.filterFlags,
                    valueSatoshis = plan.valueDuffs,
                    statusText = if (keepConfirming) updated.statusText else desiredStatus
                )
            }
        }
        // A coinbase cached as plain "Received" — before records carried their kind,
        // or by the dashj-side writer — takes its "Mining Reward" title. Title only:
        // the shape (receive arrow, value) is already right. Idempotent, since the
        // relabelled title is no longer "Received".
        if (record.isCoinbase && contact == null && updated.contactUserId == null &&
            updated.title == resolve(R.string.transaction_row_status_received)
        ) {
            updated = updated.copy(title = resolve(R.string.transaction_row_status_mining_reward))
        }
        if (contact != null) {
            // Always attach the contact IDENTITY the insert could not (identity/
            // contacts load after the SDK feed, so the first insert is cached
            // un-attributed). Cheap, idempotent, touches only derived fields.
            if (updated.contactUserId != contact.userId ||
                updated.contactUsername != contact.username ||
                updated.contactAvatarUrl != contact.avatarUrl ||
                updated.contactDisplayName != contact.displayName
            ) {
                updated = updated.copy(
                    contactUsername = contact.username,
                    contactDisplayName = contact.displayName,
                    contactAvatarUrl = contact.avatarUrl,
                    contactUserId = contact.userId
                )
            }
            // Re-plan a cached contact row's DIRECTION/AMOUNT/STATUS only when an
            // authoritative engine net is known ([contactSignedNet] present). A row
            // cached wrong (received / +change / stuck "Processing") — from before
            // the engine net was observed, or from an upgraded install — is corrected
            // to the send/receive shape derived from that net. Fully idempotent (once
            // corrected every field equals the plan). Gating on the authoritative net
            // is deliberate: without it we must NOT touch direction/amount, or a
            // snapshot pass (whose SDK net is the wrong +change) would REGRESS an
            // already-correct cached row. The never-touch guards above already
            // excluded service/gift-card/error/CoinJoin rows.
            if (contactSignedNet != null) {
                val desiredTitle = resolve(plan.titleRes)
                val desiredStatus = if (plan.statusRes != -1) resolve(plan.statusRes) else ""
                if (updated.iconType != plan.iconType ||
                    updated.iconBgType != plan.iconBgType ||
                    updated.filterFlags != plan.filterFlags ||
                    updated.valueSatoshis != plan.valueDuffs ||
                    updated.title != desiredTitle ||
                    updated.statusText != desiredStatus
                ) {
                    updated = updated.copy(
                        title = desiredTitle,
                        iconType = plan.iconType,
                        iconBgType = plan.iconBgType,
                        filterFlags = plan.filterFlags,
                        // A send shows the fee-excluded sent value and no "Processing"
                        // (OUTGOING plan.statusRes == -1, clearing the stale text a
                        // mislabelled received row had stamped).
                        valueSatoshis = plan.valueDuffs,
                        statusText = desiredStatus
                    )
                }
            }
        }
        if (updated != existing) updates += updated
    }
    return L1DisplaySyncPlan(inserts, updates, notify)
}

// ── Engine-event → record / row-update mapping (instant receive) ──────

/**
 * Lift a [L1TxEvent.Detected] engine event into the SAME neutral record
 * shape the Room snapshot pipeline produces, so one planner
 * ([planL1DisplaySync]) serves both feeds and dedup is structural: the
 * event-born row and the later Room-born row share the txid rowId, so the
 * second sighting is an update, never a duplicate. First-seen is stamped
 * `nowMs` — the event IS the first sighting. Pure — host-testable.
 */
internal fun l1TxUiRecordFromEvent(event: L1TxEvent.Detected, nowMs: Long): L1TxUiRecord =
    l1TxUiRecord(
        // The event carries display-order hex; the record factory takes
        // wire-order bytes — round-trip through the shared mapping so the
        // status/direction/rowId conventions stay single-sourced.
        txidWireBytes = event.txidHex
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            .reversedArray(),
        netAmountDuffs = event.netAmountDuffs,
        feeDuffs = event.feeDuffs,
        contextCode = event.contextCode,
        directionCode = event.directionCode,
        firstSeenSec = nowMs / 1000,
        blockTimestampSec = 0
    )

/**
 * The pre-block IS-lock row refresh for one [L1TxEvent.InstantLocked]:
 * the same two surgical edges [planL1DisplaySync]'s update path applies
 * once the Room row reports a lock — title "Sending" → "Sent", secondary
 * "Processing"/"Confirming" cleared — but driven directly by the engine
 * event, so the flip happens the moment the IS lock lands instead of on
 * the next Room emission. The event carries only a txid (no direction),
 * so the row itself tells us which edges apply. Same never-touch guards
 * as the planner: rows with richer semantics (swap, error, CoinJoin) are
 * left byte-identical, a gift-card row takes the status edge only (its
 * title is its own), while a metadata-supplied `service`
 * classification alone does NOT opt a row out — its title/status are the
 * plain pending texts and these are exactly the two edges that must keep
 * firing on it. Returns null when nothing changes. Pure — host-testable.
 */
internal fun planL1InstantLockRowUpdate(
    existing: TxDisplayCacheEntry,
    resolve: (Int) -> String
): TxDisplayCacheEntry? {
    // Same never-touch set as [planL1DisplaySync]'s update path, swap rows included
    // (their title comes from `swap_orders`, not from a lock). `service` is
    // deliberately absent: a serviced row still takes the status edges (see the
    // planner's guard split).
    if (existing.hasErrors || existing.swapStatus != null ||
        (existing.filterFlags and TxDisplayCacheEntry.FLAG_COINJOIN) != 0
    ) {
        return null
    }
    // A gift-card row keeps its own title; only its pending status settles on the
    // lock, as in [planL1DisplaySync]'s gift-card branch.
    val giftCard = (existing.filterFlags and TxDisplayCacheEntry.FLAG_GIFT_CARD) != 0
    var updated = existing
    if (!giftCard && updated.title == resolve(R.string.transaction_row_status_sending)) {
        updated = updated.copy(title = resolve(R.string.transaction_row_status_sent))
    }
    if (updated.statusText.isNotEmpty() &&
        (updated.statusText == resolve(R.string.transaction_row_status_processing) ||
            updated.statusText == resolve(R.string.transaction_row_status_confirming))
    ) {
        updated = updated.copy(statusText = "")
    }
    return updated.takeIf { it != existing }
}

// ── Historical CoinJoin mixing grouping (display-only) ────────────────

/**
 * The rowId/groupId prefix of a per-day mixing group — the SAME convention the
 * dashj-era wrapper uses ([de.schildbach.wallet.transactions.coinjoin.CoinJoinMixingTxSet]:
 * `id = "coinjoin_$groupDate"`, ISO yyyy-MM-dd), so both writers converge on ONE
 * row per day instead of duplicating groups.
 */
internal const val MIXING_GROUP_ROWID_PREFIX = "coinjoin_"

/**
 * Whether one SDK record is a HISTORICAL CoinJoin mixing transaction that
 * belongs in the per-day "Mixing" group row (mixing itself was removed from
 * the app — these can only be pre-existing wallet history):
 *  - direction [L1TxUiDirection.COINJOIN] — the SDK's Rust classifier
 *    affirmatively tagged a mixing round;
 *  - direction [L1TxUiDirection.INTERNAL] whose txid CREATED at least one TXO
 *    on a CoinJoin account ([coinJoinFundedTxids], from the SDK `accounts`
 *    table, `accountType == 1`) — denomination creation / collateral /
 *    combine-dust, which the SDK records as plain internal moves.
 *
 * Deliberately mirrors the dashj classifier's exclusions
 * (`CoinJoinTransactionType.None`/`Send` → not grouped): a tx that only SPENDS
 * mixed funds creates no CoinJoin-account TXO and keeps its individual row.
 * Callers must additionally exclude asset-lock-funding records (`kindByTxid`) —
 * a shield funded from the CoinJoin account may return change TO it.
 */
internal fun isHistoricalMixingRecord(
    record: L1TxUiRecord,
    coinJoinFundedTxids: Set<String>
): Boolean = record.direction == L1TxUiDirection.COINJOIN ||
    (record.direction == L1TxUiDirection.INTERNAL && record.txidHex in coinJoinFundedTxids)

/** The per-day mixing group rowId for one record (system-zone local date, dashj parity). */
internal fun mixingGroupIdFor(
    record: L1TxUiRecord,
    zoneId: java.time.ZoneId,
    nowMs: Long
): String {
    val date = java.time.Instant
        .ofEpochMilli(if (record.timestampMs > 0) record.timestampMs else nowMs)
        .atZone(zoneId)
        .toLocalDate()
    return "$MIXING_GROUP_ROWID_PREFIX$date"
}

/**
 * One planned per-day "Mixing" group update: the upserted display row plus the
 * NEW member txids to append to the group cache (oldest-first — the caller
 * assigns [TxGroupCacheEntry.sortOrder] continuing from the existing members).
 */
internal data class MixingGroupUpdate(
    val groupId: String,
    /** ISO yyyy-MM-dd, for [TxGroupCacheEntry.groupDate]. */
    val groupDateIso: String,
    /** New member txids (display hex), oldest-first. */
    val newMemberTxids: List<String>,
    val row: TxDisplayCacheEntry
)

/**
 * Pure planner: collapse [newMixingRecords] (already classified by
 * [isHistoricalMixingRecord] and known NOT to be in any group yet) into
 * per-day "Mixing" group rows, merging INCREMENTALLY over [existingRowByGroupId]
 * — an engine-event pass may carry a single record, so the existing row's
 * value/count are extended rather than recomputed. Mirrors the dashj-era
 * rendering ([de.schildbach.wallet.ui.transactions.TransactionRowView.fromTransactionWrapper]
 * for a `CoinJoinMixingTxSet`): "Mixing Transactions" title, CoinJoin group
 * icon on the sent background, [TxDisplayCacheEntry.FLAG_COINJOIN] (visible
 * under the ALL filter only, like pre-removal), value = Σ member nets.
 * A pre-existing row's memo and historical rate are preserved.
 */
internal fun planMixingGroupUpdates(
    newMixingRecords: List<L1TxUiRecord>,
    existingRowByGroupId: Map<String, TxDisplayCacheEntry>,
    mixingTitle: String,
    zoneId: java.time.ZoneId,
    nowMs: Long
): List<MixingGroupUpdate> {
    if (newMixingRecords.isEmpty()) return emptyList()
    return newMixingRecords
        .groupBy { mixingGroupIdFor(it, zoneId, nowMs) }
        .map { (groupId, members) ->
            val existing = existingRowByGroupId[groupId]
            val ordered = members
                .distinctBy { it.txidHex }
                .sortedBy { if (it.timestampMs > 0) it.timestampMs else nowMs }
            val newestMs = ordered.maxOf { if (it.timestampMs > 0) it.timestampMs else nowMs }
            MixingGroupUpdate(
                groupId = groupId,
                groupDateIso = groupId.removePrefix(MIXING_GROUP_ROWID_PREFIX),
                newMemberTxids = ordered.map { it.txidHex },
                row = TxDisplayCacheEntry(
                    rowId = groupId,
                    title = mixingTitle,
                    valueSatoshis = (existing?.valueSatoshis ?: 0L) + ordered.sumOf { it.netAmountDuffs },
                    iconType = TxDisplayCacheEntry.ICON_COINJOIN,
                    iconBgType = TxDisplayCacheEntry.BG_SENT,
                    statusText = "",
                    comment = existing?.comment ?: "",
                    transactionAmount = (existing?.transactionAmount ?: 0) + ordered.size,
                    time = maxOf(existing?.time ?: 0L, newestMs),
                    hasErrors = false,
                    service = null,
                    exchangeRateFiatCode = existing?.exchangeRateFiatCode,
                    exchangeRateFiatValue = existing?.exchangeRateFiatValue,
                    contactUsername = null,
                    contactDisplayName = null,
                    contactAvatarUrl = null,
                    contactUserId = null,
                    filterFlags = TxDisplayCacheEntry.FLAG_COINJOIN
                )
            )
        }
}

/**
 * The re-summed value and member count of one per-day "Mixing" group row, or
 * null when [existing] needs no write.
 *
 * [planMixingGroupUpdates] adds a member's net ONCE, when it is first
 * grouped; the member is skipped by every later pass. During a restore a round
 * is often grouped while its record still carries the born income-only net,
 * and the record is corrected only later (by the engine — rust-dashcore#979 —
 * or by [recomputeCoinJoinRecordNet]), so the group row kept the stale sum
 * (measured on two testnet wallets, A and B: +1.86 and +4.78 DASH shown where the
 * true sums were −0.085 and −0.012). This re-derives the row from its members
 * as they are NOW:
 *  - value = Σ current net of every member ([presentNetSumDuffs]);
 *  - count = [memberCount], every `tx_group_cache` member of the group.
 *
 * Only when the SDK store holds a current net for EVERY member
 * ([presentMemberCount] == [memberCount]). A member the store does not hold
 * has an UNKNOWN net, not a zero one: dashj-era groups share these group ids,
 * so a cached total built from the dashj wallet (say −300 = −100 + −200) must
 * not be cut to the −100 of the one member the store happens to hold. Such a
 * group — including one with no member in the store yet (a store still
 * filling, or a dashj-era group the store never saw) — keeps its cached value
 * and count until the missing records arrive.
 *
 * Only `coinjoin_<date>` rows are touched, and only their value and count —
 * title, memo, rate, time and flags are the other writers' business.
 * Pure — host-testable.
 */
internal fun planMixingGroupResum(
    existing: TxDisplayCacheEntry,
    memberCount: Int,
    presentMemberCount: Int,
    presentNetSumDuffs: Long
): MixingGroupResum? {
    if (!existing.rowId.startsWith(MIXING_GROUP_ROWID_PREFIX)) return null
    if (presentMemberCount <= 0 || presentMemberCount != memberCount) return null
    if (existing.valueSatoshis == presentNetSumDuffs && existing.transactionAmount == memberCount) return null
    return MixingGroupResum(existing.rowId, presentNetSumDuffs, memberCount)
}

/**
 * The member nets the "Mixing" group re-sum ([planMixingGroupResum]) may use,
 * keyed by display hex, from the store's served [records]. An SDK store stub
 * ([L1TxUiRecord.isStoreStub]) is left OUT, exactly like a txid the store does
 * not hold: its zero net is a placeholder, not the member's value, so counting
 * it as present would let a partial sum pass the all-members-present guard
 * (a cached −300 = −100 + −200 cut to −100 by one real member and one stub).
 * The group keeps its cached total until the stub becomes a real record.
 * Pure — host-testable.
 */
internal fun mixingMemberNets(records: Collection<L1TxUiRecord>): Map<String, Long> =
    records.asSequence()
        .filterNot { it.isStoreStub }
        .associate { it.txidHex to it.netAmountDuffs }

/** One planned group-row rewrite from [planMixingGroupResum]. */
internal data class MixingGroupResum(
    val groupId: String,
    val valueSatoshis: Long,
    val transactionAmount: Int
)

/**
 * One group's member nets as read OFF the tx-feed collector, plus the group
 * row as it stood when the read began ([rowValueAtStart]/[rowCountAtStart]).
 * The collector applies it ([planMixingGroupResum]) only if the row and the
 * member count still match — otherwise the group changed under the read and
 * is re-summed again.
 */
internal data class MixingGroupTally(
    val groupId: String,
    val rowValueAtStart: Long,
    val rowCountAtStart: Int,
    val memberCount: Int,
    val presentMemberCount: Int,
    val presentNetSumDuffs: Long
)

/**
 * The "Mixing" group re-sums still to run, coalesced by group id: a group
 * requested any number of times before its re-sum starts is re-summed once.
 * A group requested again WHILE its re-sum runs (it was already taken) is
 * queued once more — a correction to a member the running read has already
 * passed must not be lost — so a burst of corrections costs at most one
 * extra pass, never one pass per correction. FIFO; thread-safe (the tx-feed
 * collector enqueues, the re-sum worker takes).
 */
internal class MixingResumQueue {
    private val lock = Any()
    private val pending = LinkedHashSet<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Queue [groupIds]; one already waiting is not queued twice. */
    fun enqueue(groupIds: Collection<String>) {
        if (groupIds.isEmpty()) return
        val added = synchronized(lock) { groupIds.count { pending.add(it) } > 0 }
        if (added) wake.trySend(Unit)
    }

    /** The oldest waiting group id, without waiting; null when none is queued. */
    fun poll(): String? = synchronized(lock) {
        val oldest = pending.firstOrNull()
        if (oldest != null) pending.remove(oldest)
        oldest
    }

    /** The oldest waiting group id, suspending until one is queued. */
    suspend fun take(): String {
        while (true) {
            poll()?.let { return it }
            wake.receive()
        }
    }
}

/** Which figure [overlayBalanceChoice] put on screen. */
internal enum class OverlayBalanceSource(val logName: String) {
    /** The SDK has not published yet this launch; the dashj wallet's own balance. */
    DASHJ("dashj"),

    /** The live SDK balance — the figure the parity check compares. */
    SDK("sdk"),

    /** The SDK is still scanning; the last-known figure held under "Syncing balance". */
    LAST_KNOWN("lastKnown")
}

/**
 * The display choice behind [CutoverUiDataService.overlayTotalBalance], with the
 * source it came from: dashj until the SDK publishes, the live SDK figure once it
 * is synced, the positive last-known figure while it is still scanning, otherwise
 * the live SDK figure. Pure — host-testable.
 */
internal fun overlayBalanceChoice(
    sdk: Coin?,
    synced: Boolean,
    lastKnown: Coin?,
    dashj: Coin
): Pair<Coin, OverlayBalanceSource> = when {
    sdk == null -> dashj to OverlayBalanceSource.DASHJ
    synced -> sdk to OverlayBalanceSource.SDK
    lastKnown != null && lastKnown.isPositive -> lastKnown to OverlayBalanceSource.LAST_KNOWN
    else -> sdk to OverlayBalanceSource.SDK
}

// ── Seam tx snapshot (post-cutover WalletDataProvider reads) ──────────

/**
 * Everything the wallet-data seam ([de.schildbach.wallet.data.WalletDataAdapter])
 * needs to serve neutral `TxInfo` reads from the SDK's L1 store post-cutover.
 * Neutral/primitive-only, like [L1TxUiRecord]; the dashj-typed conversion
 * happens at the seam ([de.schildbach.wallet.transactions.SdkTxInfoBuilder]).
 *
 * SCALABILITY CONTRACT (the ~100k-tx crash-loop fix): the production source
 * NEVER materializes the whole wallet into one of these. [walletRecords]
 * carries only the BOUNDED delta of this emission (the priming recent tail,
 * then new/changed rows), and completeness is served LAZILY through the
 * closure members — point lookups and on-demand paged enumeration straight
 * from the store, zero retained state. Test fixtures keep passing complete
 * little lists and get equivalent semantics from the defaults.
 *
 * @param walletRecords the wallet-relevant records OF THIS EMISSION — a
 *        bounded delta in production (never the whole table); fixtures pass
 *        the full set.
 * @param payloadByTxid raw serialized transaction bytes for any SDK-known
 *        transaction, keyed by DISPLAY-order txid hex — the lookup that
 *        resolves an input's connected output. CONTRACT: consumers may only
 *        `get`/`containsKey` — the production source backs this with a LAZY
 *        per-txid Room lookup + small LRU ([DashSdkCutoverUiSource]) instead
 *        of materializing every payload per emission (the multi-day-sync OOM
 *        fix), so iteration/`size` see an empty view there. Test fixtures
 *        keep passing plain maps.
 * @param mineOutpoints wallet-owned outputs as "txidHex:vout" keys (the SDK
 *        TXO set — the same output universe dashj's `isMine` covers,
 *        parity-proven by the shadow harness). CONTRACT: consumers may only
 *        call `contains` — the production source backs this with a lazy
 *        per-outpoint indexed EXISTS, so iteration/`size` see an empty view.
 * @param spenderByOutpoint "txidHex:vout" → display txid hex of the tx
 *        spending that output. CONTRACT: `get`/`containsKey` only — lazy
 *        per-outpoint lookup in production.
 * @param recordByTxid point lookup of ONE wallet-relevant record by display
 *        txid hex, FRESH from the store in production (used by the seam's
 *        lazy TxInfo map and the `spentBy` depth-1 resolution). Default:
 *        linear probe of [walletRecords] (fixtures).
 * @param allWalletRecords ON-DEMAND enumeration of every wallet-relevant
 *        record — paged at the query level in production and transient
 *        (invoked only by the seam's rare `values`/`keys` reads, never on
 *        the per-second pipeline path). Default: [walletRecords].
 */
class SdkSeamTxSnapshot(
    val walletRecords: List<L1TxUiRecord>,
    val payloadByTxid: Map<String, ByteArray>,
    val mineOutpoints: Set<String>,
    val spenderByOutpoint: Map<String, String>,
    val recordByTxid: (String) -> L1TxUiRecord? = { txid -> walletRecords.firstOrNull { it.txidHex == txid } },
    val allWalletRecords: () -> List<L1TxUiRecord> = { walletRecords }
)

// ── Source seam ───────────────────────────────────────────────────────

/**
 * Seam over the Kotlin SDK's L1 read surface for the post-cutover UI —
 * the same Room stores the [L1ShadowSyncService] parity queries read
 * ([DashSdkL1ShadowSource]), lifted into reactive flows so the home
 * screen updates the moment the SDK's SPV loop lands a change.
 */
interface CutoverUiSource {
    /** Same contract as [SdkL1SendSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * Emits whenever the Room `txos` mirror of the wallet changes, so the
     * header updates the moment the SPV loop lands a change. A TRIGGER only,
     * with no figure: the collector takes the one native-ledger read itself
     * ([currentBalanceSplitDuffs]). The mirror must never VALUE the balance:
     * it legitimately carries rows that are NOT this wallet's money (the
     * DIP-15 `dashpayExternalAccount` outputs of a payment TO a contact — see
     * [txoIsForeignSql]), so a SQL SUM over it is a second, wrong truth that
     * dueled the native reads in the header (observed live: 1.69998912 ↔
     * 1.00000000 once a minute after a sent contact payment).
     */
    fun observeBalanceChanges(walletIdHex: String): Flow<Unit>

    /**
     * ONE-SHOT authoritative total balance in duffs read straight from the
     * SDK wallet's NATIVE ledger (`ManagedPlatformWallet.balance()` =
     * confirmed + unconfirmed) — the SAME read [L1ShadowSyncService.sdkBalanceDuffs]
     * uses. Unlike a sum over the Room `txos` table,
     * this reflects a self-send's native debit IMMEDIATELY: on a spend the
     * SDK debits its native ledger at once, but the spent-TXO marks are not
     * written to Room until the block/IS-lock lands, so a Room re-read would
     * return the STALE pre-send sum. The balance pipeline reads
     * [currentBalanceSplitDuffs] instead, so the displayed total and confirmed
     * balance come from the same native snapshot.
     */
    suspend fun currentTotalDuffs(walletIdHex: String): Long

    /**
     * ONE-SHOT native-ledger balance SPLIT (confirmed vs unconfirmed) in
     * duffs, from `ManagedPlatformWallet.balance()`. `confirmed` counts
     * outputs that are in a block OR InstantSend-locked (the SDK ledger's
     * `WalletCoreBalance.confirmed`) — exactly the funds the asset-lock
     * funding selection accepts (`is_confirmed || is_instantlocked`, rust-dashcore
     * `transaction_builder.rs`), i.e. what can be shielded right now (an IS-lock
     * yields an InstantAssetLockProof at 0 block confirmations). `unconfirmed`
     * is mature mempool not yet confirmed/IS-locked — NOT shieldable until a
     * block or islock lands, so the shielded screen shows it as "pending".
     */
    suspend fun currentBalanceSplitDuffs(walletIdHex: String): SdkBalanceSplitDuffs

    /**
     * ONE-SHOT post-cutover MAX-SENDABLE display figure in duffs
     * ([pooledSpendableDuffs] over the manager's per-account balance
     * snapshot): the spendable sum over exactly the accounts the pooled
     * `ALL_SPENDABLE` drain funds — BIP44 + BIP32 + every DashPay
     * receival account, delivered in ONE transaction ([SdkL1SendService],
     * v41int19 dashpay/platform#4329) before the drain's own fee. The
     * wallet-wide total overstates this whenever the CoinJoin account
     * holds funds the pooled drain deliberately excludes. Null when
     * unavailable (no snapshot / no BIP44 row) — the caller falls back to
     * the wallet-wide total. Default null: sources without account-level
     * balances.
     */
    suspend fun currentMaxSendableDuffs(walletIdHex: String): Long? = null

    /**
     * ONE-SHOT count of the wallet's UNSPENT transaction outputs — the SDK
     * analogue of dashj's `calculateAllSpendCandidates(false, false).size`
     * that [org.dash.wallet.common.WalletDataProvider.spendableUtxoCount]
     * is contracted to return, i.e. the cardinality of the same output set
     * whose amounts the total balance sums.
     *
     * Null when unavailable. Default null: sources without a TXO store.
     */
    suspend fun currentSpendableUtxoCount(walletIdHex: String): Int? = null

    /**
     * The wallet's NEXT UNUSED BIP-44 external (receive) address, base58, read
     * straight from the ENGINE over the FFI
     * (`core_wallet_next_receive_address` →
     * `ManagedCoreWallet.nextReceiveAddress`) — deliberately NOT from the SDK's
     * Room `core_addresses` mirror. The mirror is a persistence PROJECTION the
     * engine writes behind itself (`onPersistAccountAddressPoolEntry`), so it
     * lags every used-marker by a persistence pass; the engine's own used-set is
     * the only thing that answers "which address has nobody paid yet" at the
     * instant the Receive screen asks.
     *
     * This is the post-cutover replacement for dashj's
     * `currentReceiveAddress()`. Post-cutover the dashj wallet is HELD, so its
     * key chain never sees the chain and its "current" pointer sits wherever the
     * restore left it — index 0 on a fresh restore, i.e. an address the wallet
     * has ALREADY been paid on (SR-03/D-003: the Receive screen re-served the
     * funded address after Reset Wallet + restore). The engine's pointer, fed by
     * the SPV scan's used-set, skips that range.
     *
     * Synchronous by construction: the FFI call needs no coroutine and the
     * manager handle is available without suspending, which is what lets the
     * non-suspending [de.schildbach.wallet.WalletApplication.currentReceiveAddress]
     * overlay serve an engine-authoritative answer rather than a cached one. It
     * DOES take the engine's wallet-manager write lock, so callers must be off
     * the main thread — see [CutoverUiDataService.sdkReceiveAddressLiveOrNull].
     *
     * Null when unavailable (SDK not started, wallet not loaded, no BIP-44
     * account yet, FFI error) — "unknown", never a wrong address; the caller
     * falls back. Default null: sources without a core wallet (test fixtures).
     */
    fun nextReceiveAddressOrNull(walletIdHex: String, accountIndex: Int = 0): String? = null

    /**
     * The wallet's NEXT UNUSED BIP-44 INTERNAL (change) address, base58, read
     * from the engine over the FFI (`core_wallet_next_change_address` →
     * `ManagedCoreWallet.nextChangeAddress`).
     *
     * The internal chain exists precisely because it is NEVER handed to a payer,
     * which is what makes it the right destination for moving our OWN money: a
     * self-transfer's whole point is that nobody can link it to the user.
     * Paying one to [nextReceiveAddressOrNull] would do the opposite — that
     * address is the one the Receive screen is advertising, so a counterparty
     * who was handed the QR and simply did not pay it can watch it and learn the
     * transfer and its amount.
     *
     * Same null contract, same threading contract and same blocking behaviour as
     * [nextReceiveAddressOrNull]. Default null: sources without a core wallet.
     */
    fun nextChangeAddressOrNull(walletIdHex: String, accountIndex: Int = 0): String? = null

    /**
     * ONE-SHOT count of the wallet's own transaction RECORDS — the distinct
     * txids the wallet's TXOs fund or spend, i.e. the cardinality of the set
     * [observeWalletTxRecords] / [forEachWalletTxRecordPage] enumerate. This
     * is the SDK-side number the display cache's completeness check measures
     * itself against post-cutover ([de.schildbach.wallet.service.decideCacheRebuild]).
     *
     * Null when unavailable. Default null: sources without a TXO store.
     */
    suspend fun currentWalletRecordCount(walletIdHex: String): Int? = null

    /**
     * The subset of [txidHexes] (display-order txid hex) that CREATED at least
     * one TXO on a CoinJoin account (`accounts.accountType == 1`, the FFI
     * `AccountTypeTagFFI::CoinJoin` tag space — see
     * [de.schildbach.wallet.service.platform.sdk.ACCOUNT_TYPE_TAG_COIN_JOIN]).
     * Used by the historical-mixing display grouping to classify
     * INTERNAL-direction records ([isHistoricalMixingRecord]) — deliberately
     * txid-side only (funded TXOs), never spendingTxid, so a tx that merely
     * SPENDS mixed funds is not classified as mixing (dashj
     * `CoinJoinTransactionType.Send` parity). Default empty: sources without
     * account-level data (test fixtures).
     */
    suspend fun coinJoinFundedTxids(
        walletIdHex: String,
        txidHexes: Collection<String>
    ): Set<String> = emptySet()

    /**
     * The CURRENT net (duffs) of each of [txidHexes] (display-order hex) as the
     * store serves its record right now — the same reattributed record the
     * change feed and the reconcile walk emit — keyed by display hex. A txid
     * the store does not hold, or holds only as a TXO-parent stub
     * ([L1TxUiRecord.isStoreStub], see [mixingMemberNets]), is absent from the
     * map. Used by the per-day
     * "Mixing" group re-sum ([planMixingGroupResum]) to re-derive a group
     * row's value from its members. Callers pass bounded batches. Default
     * empty: sources without a store (test fixtures) — every group then reads
     * as "no member present" and is left untouched.
     *
     * A correction these reads persist is NOT reported on
     * [observeCorrectedRecordTxids]: the returned nets already carry it, and
     * the re-sum that asked is the one consumer of that signal — reporting it
     * would only queue the same group again.
     */
    suspend fun recordNetsFor(
        walletIdHex: String,
        txidHexes: Collection<String>
    ): Map<String, Long> = emptyMap()

    /**
     * Display-hex txids whose STORED record the app just corrected in place
     * ([SdkTxStoreWalker]'s durable write-back) — hot, lossy (a dropped batch
     * is converged by the next full reconcile walk). The pipeline re-sums the
     * "Mixing" group rows holding any of them. Default: never emits.
     */
    fun observeCorrectedRecordTxids(): Flow<Set<String>> = emptyFlow()

    /**
     * Display-hex txids of [walletIdHex]'s asset locks whose status (`statusRaw`,
     * the max over each txid's outpoints) changed since the previous emission — the
     * trigger that keeps a funding row's "Pending" live: a lock's status moves
     * without touching the transaction tables the record feed watches. The first
     * read only primes (its rows are planned by the record feed). Default: never
     * emits.
     */
    fun observeAssetLockStatusChanges(walletIdHex: String): Flow<Set<String>> = emptyFlow()

    /**
     * Fresh records for [txidHexes] (display hex) as the store serves them now; a
     * txid the store does not hold is absent. Bounded by the caller. Default empty.
     */
    suspend fun recordsFor(walletIdHex: String, txidHexes: Collection<String>): List<L1TxUiRecord> = emptyList()

    /**
     * Live wallet-relevant transaction records, neutral shape, in BOUNDED
     * batches. Each emission is a page of new/changed records (production:
     * an initial recent-tail prime, then watermark-driven deltas via
     * [SdkTxStoreWalker] — never the whole table); fixtures may emit their
     * full little record set. Whole-wallet convergence is NOT this flow's
     * job — that is [forEachWalletTxRecordPage], which the pipeline runs on
     * its 60s reconcile ticker.
     */
    fun observeWalletTxRecords(walletIdHex: String): Flow<List<L1TxUiRecord>>

    /**
     * FULL reconcile walk over every wallet-relevant record, delivered as
     * bounded pages — the periodic (ticker/re-resolve) convergence pass.
     * Production pages the store with a bounded keyset window and throttles
     * between pages ([SdkTxStoreWalker.walkAll]) so an arbitrarily large
     * wallet can never exhaust memory or starve the process. Default:
     * one page holding the current record flow's latest emission (fixtures).
     */
    suspend fun forEachWalletTxRecordPage(
        walletIdHex: String,
        onPage: suspend (List<L1TxUiRecord>) -> Unit
    ) {
        val records = observeWalletTxRecords(walletIdHex).firstOrNull() ?: return
        if (records.isNotEmpty()) onPage(records)
    }

    /**
     * Live [SdkSeamTxSnapshot]s for the post-cutover seam reads
     * ([de.schildbach.wallet.service.platform.sdk.CutoverTxSeamService]).
     * Same bounded-delta contract as [observeWalletTxRecords]: the FIRST
     * emission primes (recent tail), later emissions carry only new/changed
     * records; complete/point reads go through the snapshot's lazy members.
     */
    fun observeSeamTxSnapshots(walletIdHex: String): Flow<SdkSeamTxSnapshot>
}

/**
 * Native-ledger balance split in duffs. `confirmed` = outputs in a block OR
 * InstantSend-locked (immediately shieldable — the asset-lock funding selection
 * accepts `is_confirmed || is_instantlocked`); `unconfirmed` = mature mempool not
 * yet confirmed/IS-locked (not shieldable until a block or islock lands).
 */
data class SdkBalanceSplitDuffs(val confirmed: Long, val unconfirmed: Long) {
    val total: Long get() = confirmed + unconfirmed
}

/**
 * One observation of the SDK's deferred contact-account-build queue: the
 * queued [count], the [drainState] it was read under, and how many
 * CONSECUTIVE refreshes (beyond the one that first saw it) have returned that
 * same count as evidence of a stuck queue ([unchangedReads], saturated at
 * [deferredBuildsSettledReads]). Built by [nextDeferredBuildObservation];
 * input to [deferredBuildsSettled].
 */
internal data class DeferredBuildObservation(
    val count: Int = 0,
    val unchangedReads: Int = 0,
    val drainState: AccountBuildDrainState = AccountBuildDrainState.RAN
)

/**
 * Whether the deferred contact-account-build queue counts as SETTLED — the
 * gate on persisting [org.dash.wallet.common.data.WalletUIConfig.LAST_TOTAL_BALANCE]
 * and the account-build term of the user-facing "still syncing" signal:
 *
 * - drained ([count] == 0) — provably nothing pending, settled immediately;
 * - PINNED — the same non-zero count observed across
 *   [deferredBuildsSettledReads] consecutive refreshes in which the drain
 *   could have moved it. Some queue entries never complete (the SDK
 *   re-queues them on every drain pass without ever marking them broken —
 *   observed live: a sender key-purpose mismatch the drain can never
 *   resolve), and the app cannot see WHY an entry is queued. A count that has
 *   stopped moving is the only available evidence that the queue is stuck
 *   rather than draining — and on such a wallet a bare `count == 0` gate
 *   would block the persist FOREVER, freezing the launch seed on a stale
 *   figure (the very staleness the gate exists to prevent).
 *
 * A count still MOVING (each refresh differs from the last) is an active
 * drain: every completed build can add previously-unmatched receives to the
 * total, so the figure is still provably incomplete and must not be
 * persisted.
 *
 * A count that CANNOT move is not evidence of anything, which is what
 * [drainState] adds: while the drain is blocked by the locked device
 * ([AccountBuildDrainState.BLOCKED_DEVICE_LOCKED]) the queue never settles —
 * QA phone 2 (12.0.0-qa28, restore) "settled" 212 such builds and showed
 * 35.54 DASH as final, 1.856 DASH short of the contact payments those builds
 * would match. Before any drain has run
 * ([AccountBuildDrainState.NOT_ATTEMPTED]) it takes a much longer pin. Both
 * are bounded — see [AccountBuildDrainTracker] and
 * [DEFERRED_BUILDS_UNDRAINED_SETTLED_READS]. Pure — host-testable.
 */
internal fun deferredBuildsSettled(
    count: Int,
    unchangedReads: Int,
    drainState: AccountBuildDrainState = AccountBuildDrainState.RAN
): Boolean = count == 0 || unchangedReads >= deferredBuildsSettledReads(drainState)

/**
 * Consecutive unchanged refreshes (at the balance pipeline's
 * [CutoverUiDataService.REFRESH_INTERVAL_MS] cadence) after which a non-zero
 * deferred-build count reads as PINNED — ~3 minutes: several SDK drain passes
 * fit in the window, so a queue that was genuinely draining would have moved.
 */
internal const val DEFERRED_BUILDS_SETTLED_READS = 3

/**
 * The pin for a queue no drain has touched yet this process
 * ([AccountBuildDrainState.NOT_ATTEMPTED]), counted only in refreshes taken
 * while the L1 scan is caught up — ~1 hour of caught-up time. On a restore
 * the SDK queues the builds during the scan, the app recovers the identity
 * after it and drains only once its first contact sync has finished: QA phone
 * 2 sat 2.5 h with 211 untouched builds, "pinned" them two minutes in, and
 * persisted a seed 1.856 DASH short when the scan finished. The first drain
 * came 28 minutes after the scan caught up (a 230-contact first sync). The
 * pin stays as the backstop for a wallet whose app never drains.
 */
internal const val DEFERRED_BUILDS_UNDRAINED_SETTLED_READS = 60

/** How many evidence-bearing unchanged reads pin a non-zero queue under [drainState]. */
internal fun deferredBuildsSettledReads(drainState: AccountBuildDrainState): Int = when (drainState) {
    AccountBuildDrainState.RAN -> DEFERRED_BUILDS_SETTLED_READS
    AccountBuildDrainState.NOT_ATTEMPTED -> DEFERRED_BUILDS_UNDRAINED_SETTLED_READS
    AccountBuildDrainState.BLOCKED_DEVICE_LOCKED -> Int.MAX_VALUE
}

/**
 * The next [DeferredBuildObservation] after one refresh read [count] queued
 * builds under [drainState]. A new count or a new drain state starts a fresh
 * streak: evidence gathered while the drain could not run says nothing about
 * whether it is stuck once it can. An unchanged read adds to the streak only
 * when it IS evidence — always after a drain has run, never while the drain is
 * blocked by the locked device, and before the first drain only while the
 * scan is caught up ([l1Synced]). Pure — host-testable.
 */
internal fun nextDeferredBuildObservation(
    previous: DeferredBuildObservation,
    count: Int,
    drainState: AccountBuildDrainState,
    l1Synced: Boolean
): DeferredBuildObservation {
    if (count != previous.count || drainState != previous.drainState) {
        return DeferredBuildObservation(count = count, drainState = drainState)
    }
    val evidence = when (drainState) {
        AccountBuildDrainState.RAN -> true
        AccountBuildDrainState.NOT_ATTEMPTED -> l1Synced
        AccountBuildDrainState.BLOCKED_DEVICE_LOCKED -> false
    }
    if (!evidence) return previous
    // Saturating: only the threshold crossing matters, and an unbounded
    // counter would eventually overflow on a long session.
    return previous.copy(
        unchangedReads = (previous.unchangedReads + 1).coerceAtMost(deferredBuildsSettledReads(drainState))
    )
}

/**
 * Production [CutoverUiSource]: the live SDK Room DB, reactive.
 *
 * @param onStoredNetsRepaired handed to every [SdkTxStoreWalker] this source
 *        builds: called when the walker's reattribution write-back changed
 *        stored nets. Every source that walks the store must pass
 *        [L1ShadowSyncService.storedNetsRepaired]; only one that never walks
 *        it may leave the no-op.
 */
internal class DashSdkCutoverUiSource(
    private val service: DashSdkService,
    private val onStoredNetsRepaired: (Int) -> Unit
) : CutoverUiSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    private suspend fun database(): org.dashfoundation.dashsdk.persistence.DashDatabase {
        service.ensureStarted()
        return checkNotNull(service.databaseOrNull()) {
            "SDK database missing after ensureStarted()"
        }
    }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override fun observeBalanceChanges(walletIdHex: String): Flow<Unit> = flow {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        val db = database()
        // Any txos-table change (Room re-emits the count on every
        // invalidation, value-changed or not). No figure is read here: the
        // balance pipeline's one collector reads the SDK's NATIVE ledger
        // itself, so a failed read cannot swallow the trigger and each change
        // costs one read. The old SQL SUM over the mirror (`WHERE isSpent = 0`)
        // was a second truth, and a wrong one: the mirror carries watch-only
        // DIP-15 contact-payment outputs ([txoIsForeignSql] — the CONTACT's
        // money, `isSpent` frozen at 0 until THEY spend it), so after a sent
        // contact payment the sum counted the payment as still ours and
        // dueled the native reads in the header (observed live on S22 testnet
        // 11.10.73: 169998912 ↔ 100000000 duffs, alternating publications
        // once a minute).
        emitAll(db.txoDao().countByWallet(walletId).map { })
    }

    override suspend fun currentTotalDuffs(walletIdHex: String): Long =
        currentBalanceSplitDuffs(walletIdHex).total

    /**
     * See [CutoverUiSource.nextReceiveAddressOrNull]. Engine-only: the wallet
     * manager handle is read WITHOUT [DashSdkService.ensureStarted] (this is a
     * non-suspending call), so it simply answers null while the SDK is not up —
     * post-cutover it always is, because the pipelines that consume this have
     * already started it.
     *
     * [ManagedPlatformWallet.coreWallet] hands out an owned handle, so it is
     * closed with `use` exactly like every other core-wallet call site
     * (`widenAddressWindows`, `CoreSendAllNative`).
     */
    override fun nextReceiveAddressOrNull(walletIdHex: String, accountIndex: Int): String? {
        val manager = service.walletManagerOrNull() ?: return null
        val wallet = manager.wallets.value[walletIdHex] ?: return null
        return try {
            wallet.coreWallet().use { core -> core.nextReceiveAddress(accountIndex) }
                .takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Never propagate: every caller treats null as "keep the previous /
            // fall back to dashj", which is always safe; throwing here would
            // take down the balance refresh this rides on.
            log.warn(
                "engine next-receive-address read failed for account {} on {}…: {}",
                accountIndex, walletIdHex.take(8), e.message
            )
            null
        }
    }

    /** See [CutoverUiSource.nextChangeAddressOrNull]. Same discipline as the receive read. */
    override fun nextChangeAddressOrNull(walletIdHex: String, accountIndex: Int): String? {
        val manager = service.walletManagerOrNull() ?: return null
        val wallet = manager.wallets.value[walletIdHex] ?: return null
        return try {
            wallet.coreWallet().use { core -> core.nextChangeAddress(accountIndex) }
                .takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.warn(
                "engine next-change-address read failed for account {} on {}…: {}",
                accountIndex, walletIdHex.take(8), e.message
            )
            null
        }
    }

    override suspend fun currentSpendableUtxoCount(walletIdHex: String): Int? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery(
                    // COUNT over the wallet's OWN unspent outputs — the same set
                    // whose amounts the native balance() total sums, which is the
                    // invariant dashj's calculateAllSpendCandidates /
                    // getBalance(ESTIMATED) pair has, and what
                    // WalletDataProvider.spendableUtxoCount is contracted to.
                    // Watch-only DIP-15 contact-payment rows are excluded
                    // ([txoIsForeignSql]): they are the CONTACT's money, dashj
                    // never counted them as spend candidates, and their isSpent
                    // stays 0 forever from this wallet's point of view — without
                    // the exclusion the count overstated by one per sent contact
                    // payment (and the shielded max-fee reserve sized itself from
                    // that count).
                    "SELECT COUNT(*) FROM txos t WHERE t.walletId = ? AND t.isSpent = 0 " +
                        "AND NOT (${txoIsForeignSql("t")})",
                    arrayOf<Any?>(walletId)
                )
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        }
    }

    override suspend fun currentWalletRecordCount(walletIdHex: String): Int? {
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery(
                    // Wallet membership is the TXO join and the record set is the
                    // UNION of funded and spent txids — the SAME convention
                    // observeWalletTxRecords/SdkTxStoreWalker enumerate, so this
                    // number and the rows the pipeline writes describe one set.
                    // Foreign (watch-only contact-payment) rows grant no
                    // membership, mirroring the walker ([txoIsForeignSql]) —
                    // without the same exclusion here, a contact's own later
                    // spend of a payment we sent would count as a record the
                    // display cache can never hold, and the completeness check
                    // (decideCacheRebuild) would demand reconciles forever.
                    "SELECT COUNT(*) FROM (" +
                        "SELECT t.txid AS x FROM txos t WHERE t.walletId = ? AND t.txid IS NOT NULL " +
                        "AND NOT (${txoIsForeignSql("t")}) " +
                        "UNION " +
                        "SELECT t2.spendingTxid AS x FROM txos t2 WHERE t2.walletId = ? " +
                        "AND t2.spendingTxid IS NOT NULL AND NOT (${txoIsForeignSql("t2")}))",
                    arrayOf<Any?>(walletId, walletId)
                )
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
        }
    }

    override suspend fun currentMaxSendableDuffs(walletIdHex: String): Long? {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        // The same per-account snapshot (and the same parse) the send
        // path's drain floor reads (PlatformWalletManager.accountBalances →
        // pooledSpendableDuffs); null on a missing/malformed snapshot and
        // the service then falls back to the wallet-wide total.
        return pooledSpendableDuffs(manager().accountBalances(walletId))
    }

    override suspend fun currentBalanceSplitDuffs(walletIdHex: String): SdkBalanceSplitDuffs {
        // Native ledger read — the SAME accessor L1ShadowSyncService.sdkBalanceDuffs
        // uses. A self-send debits this immediately; the Room `txos` table lags.
        val wallet = checkNotNull(manager().wallets.value[walletIdHex]) {
            "SDK wallet not loaded for native balance read"
        }
        val balance = wallet.balance()
        return SdkBalanceSplitDuffs(confirmed = balance.confirmed, unconfirmed = balance.unconfirmed)
    }

    override suspend fun coinJoinFundedTxids(
        walletIdHex: String,
        txidHexes: Collection<String>
    ): Set<String> {
        if (txidHexes.isEmpty()) return emptySet()
        val walletId = walletIdFromHex(walletIdHex) ?: return emptySet()
        val wireTxids = txidHexes.mapNotNull { hexToBytesOrNull(it.lowercase())?.reversedArray() }
        if (wireTxids.isEmpty()) return emptySet()
        val db = database()
        val out = HashSet<String>()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            for (chunk in wireTxids.chunked(TXID_IN_CHUNK)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val args = ArrayList<Any?>(1 + chunk.size)
                args.add(walletId)
                args.addAll(chunk)
                db.openHelper.readableDatabase.query(
                    androidx.sqlite.db.SimpleSQLiteQuery(
                        // Same txos→core_addresses→accounts join discipline as
                        // SdkAssetLockFundingPreflight (accountId can be NULL on
                        // the TXO row itself, so route through the address).
                        // accountType 1 = AccountTypeTagFFI::CoinJoin
                        // (ACCOUNT_TYPE_TAG_COIN_JOIN). txid-side ONLY: a tx that
                        // merely spends CoinJoin TXOs is not mixing.
                        "SELECT DISTINCT t.txid FROM txos t " +
                            "JOIN core_addresses ca ON ca.address = t.address " +
                            "JOIN accounts a ON a.id = ca.accountId " +
                            "WHERE t.walletId = ? " +
                            "AND a.accountType = $ACCOUNT_TYPE_TAG_COIN_JOIN " +
                            "AND t.txid IN ($placeholders)",
                        args.toTypedArray()
                    )
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (!cursor.isNull(0)) out += displayHexOf(cursor.getBlob(0))
                    }
                }
            }
        }
        return out
    }

    /**
     * Txid batches every walker this source builds reports as durably corrected
     * ([SdkTxStoreWalker]'s `onCorrectionsPersisted`). Hot and lossy by design:
     * a burst past the buffer drops its oldest batches, and the pipeline's next
     * full reconcile walk re-sums every group anyway.
     */
    private val correctedRecordTxids = MutableSharedFlow<Set<String>>(
        extraBufferCapacity = CORRECTED_TXIDS_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * A walker over [walletId]. [reportCorrections] false is for the mixing
     * re-sum's own member reads ([recordNetsFor]): the corrections they persist
     * are already in the nets they return, so signalling them would only
     * re-queue the group being re-summed — one extra full-group pass per
     * corrected page.
     *
     * Every walker, [reportCorrections] or not, reports changed stored nets to
     * [onStoredNetsRepaired]: the re-sum's write moves the same column the
     * parity breakdown compares.
     */
    private fun walker(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        walletId: ByteArray,
        reportCorrections: Boolean = true
    ) = SdkTxStoreWalker(
        db,
        walletId,
        onStoredNetsRepaired = onStoredNetsRepaired,
        onCorrectionsPersisted = if (reportCorrections) ({ correctedRecordTxids.tryEmit(it) }) else null
    )

    override fun observeCorrectedRecordTxids(): Flow<Set<String>> = correctedRecordTxids

    override fun observeAssetLockStatusChanges(walletIdHex: String): Flow<Set<String>> = flow {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        var previous: Map<String, Int>? = null
        database().assetLockDao().observeByWallet(walletId).collect { locks ->
            val current = HashMap<String, Int>()
            for (lock in locks) {
                val txid = lock.outPointHex.substringBefore(':').lowercase()
                if (txid.length != 64) continue
                current.merge(txid, lock.statusRaw, ::maxOf)
            }
            val before = previous
            previous = current
            if (before != null) {
                val changed = current.filterTo(HashMap()) { (txid, status) -> before[txid] != status }.keys
                if (changed.isNotEmpty()) emit(changed)
            }
        }
    }

    override suspend fun recordsFor(walletIdHex: String, txidHexes: Collection<String>): List<L1TxUiRecord> {
        if (txidHexes.isEmpty()) return emptyList()
        val walletId = walletIdFromHex(walletIdHex) ?: return emptyList()
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            walker(db, walletId, reportCorrections = false).recordsFor(txidHexes)
        }
    }

    override suspend fun recordNetsFor(
        walletIdHex: String,
        txidHexes: Collection<String>
    ): Map<String, Long> {
        if (txidHexes.isEmpty()) return emptyMap()
        val walletId = walletIdFromHex(walletIdHex) ?: return emptyMap()
        val db = database()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            mixingMemberNets(walker(db, walletId, reportCorrections = false).recordsFor(txidHexes))
        }
    }

    override fun observeWalletTxRecords(walletIdHex: String): Flow<List<L1TxUiRecord>> = flow {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        val db = database()
        // Wallet membership is the TXO join (tx rows are not wallet-scoped;
        // this app binds a single wallet) — the same convention the parity
        // probe's distinct count uses.
        //
        // SCALABILITY FIX (the ~100k-tx crash-loop): the previous "bounded"
        // revision still re-queried EVERY wallet TXO ref and EVERY
        // wallet-relevant transaction row per sampled trigger — O(wallet)
        // per second, growing as sync filled the table until the OS killed
        // the process before first frame. This flow is now strictly
        // INCREMENTAL: the two tables only TRIGGER (cheap COUNT flows
        // re-emitted per invalidation), a sampled trigger first runs the
        // walker's O(1)-class fingerprint (an unchanged store is confirmed
        // and skipped without touching a row), and a changed store drains
        // only NEW rows past the keyset watermark plus a bounded recent-tail
        // status refresh — never the whole table. Whole-wallet convergence
        // is [forEachWalletTxRecordPage] (the pipeline's 60s reconcile).
        val walker = walker(db, walletId)
        walker.primeWatermarks()
        // Initial bounded emission: the recent tail, so recent statuses are
        // fresh long before the first full reconcile walk finishes.
        walker.tailRecords().takeIf { it.isNotEmpty() }?.let { emit(it) }
        emitAll(
            snapshotTriggers(db, walletId)
                .sampleLatest(SNAPSHOT_SAMPLE_MS)
                .transform { walker.drainChanges { page -> if (page.isNotEmpty()) emit(page) } }
        )
    }

    override suspend fun forEachWalletTxRecordPage(
        walletIdHex: String,
        onPage: suspend (List<L1TxUiRecord>) -> Unit
    ) {
        val walletId = requireNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }
        // A fresh walker per walk: keyset-paged (bounded window), throttled
        // between pages, cooperative — an arbitrarily large table walks in
        // O(page) memory and never blocks the pipeline's event lane (the
        // service interleaves these pages with engine events).
        walker(database(), walletId).walkAll(onPage)
    }

    override fun observeSeamTxSnapshots(walletIdHex: String): Flow<SdkSeamTxSnapshot> = flow {
        val walletIdHexLower = walletIdHex.lowercase()
        val walletId = requireNotNull(walletIdFromHex(walletIdHexLower)) { "malformed SDK wallet id" }
        val db = database()
        // Same incremental discipline as observeWalletTxRecords (see there):
        // the FIRST emission primes the seam with the bounded recent tail,
        // later emissions carry only new/changed records. Completeness is
        // served through the snapshot's LAZY members — per-txid payload
        // lookup (small LRU; payload bytes are immutable so entries never go
        // stale), per-outpoint indexed EXISTS/lookup, per-txid fresh record
        // reads, and an on-demand paged enumeration for the rare full reads.
        // Nothing O(wallet) is ever built on the per-second path.
        val walker = walker(db, walletId)
        walker.primeWatermarks()
        emit(seamSnapshot(db, walker, walker.tailRecords()))
        emitAll(
            snapshotTriggers(db, walletId)
                .sampleLatest(SNAPSHOT_SAMPLE_MS)
                .transform {
                    walker.drainChanges { page ->
                        if (page.isNotEmpty()) emit(seamSnapshot(db, walker, page))
                    }
                }
        )
    }

    private fun seamSnapshot(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        walker: SdkTxStoreWalker,
        page: List<L1TxUiRecord>
    ): SdkSeamTxSnapshot = SdkSeamTxSnapshot(
        walletRecords = page,
        payloadByTxid = LazyPayloadMap { displayHex -> loadPayload(db, displayHex) },
        mineOutpoints = LazyOutpointSet(walker),
        spenderByOutpoint = LazySpenderMap(walker),
        recordByTxid = { displayHex -> walker.recordFor(displayHex) },
        allWalletRecords = { walker.allRecordsNow() }
    )

    /**
     * Re-emits on every `txos`/`transactions` table invalidation (Room count
     * flows re-run per invalidation whether or not the value changed — that
     * non-dedup is load-bearing: a context-only UPDATE keeps the count but
     * must still refresh the snapshot for the status/confidence consumers).
     */
    private fun snapshotTriggers(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        walletId: ByteArray
    ): Flow<Unit> =
        combine(
            db.txoDao().countByWallet(walletId),
            db.transactionDao().count(),
            // pending_inputs: the outpoints an in-flight local spend RESERVED at
            // broadcast — the walker's display-side spent evidence pre-confirm
            // ([SdkTxStoreWalker]'s pending aggregates). A reservation landing
            // after the spender's tx row was already drained changes neither of
            // the two tables above, so without this trigger the corrected shape
            // would wait for the 60s reconcile.
            db.documentDao().countPendingInputs()
        ) { _, _, _ -> }

    /**
     * Contains-only view over the wallet's TXO outpoint set — one indexed
     * EXISTS per probe, zero retained state. See the
     * [SdkSeamTxSnapshot.mineOutpoints] contract (consumers only ever use
     * `in`; iteration/`size` see an empty view).
     */
    private class LazyOutpointSet(private val walker: SdkTxStoreWalker) : Set<String> by emptySet() {
        override fun contains(element: String): Boolean {
            val (txidHex, vout) = splitOutpointKey(element) ?: return false
            return walker.isMineOutpoint(txidHex, vout)
        }
    }

    /**
     * Get-only view over "txidHex:vout" → spender display txid hex — one
     * indexed lookup per probe. See the [SdkSeamTxSnapshot.spenderByOutpoint]
     * contract (consumers only ever `get`/`containsKey`).
     */
    private class LazySpenderMap(private val walker: SdkTxStoreWalker) : Map<String, String> by emptyMap() {
        override fun get(key: String): String? {
            val (txidHex, vout) = splitOutpointKey(key) ?: return null
            return walker.spenderOf(txidHex, vout)
        }

        override fun containsKey(key: String): Boolean = get(key) != null
    }

    /**
     * Read-only get/containsKey view over the lazy per-txid payload loader —
     * see the [SdkSeamTxSnapshot.payloadByTxid] contract (consumers only ever
     * `get`; iteration sees an empty view).
     */
    private class LazyPayloadMap(
        private val lookup: (String) -> ByteArray?
    ) : Map<String, ByteArray> by emptyMap() {
        override fun get(key: String): ByteArray? = lookup(key)
        override fun containsKey(key: String): Boolean = lookup(key) != null
    }

    /**
     * LRU over lazily-loaded raw payload bytes, keyed by display txid hex.
     * Payload bytes for a txid are immutable, so entries never go stale; a
     * cached null ("tx not in the SDK store") CAN heal — the loader re-probes
     * once the entry is evicted, and the seam builder's dashj fallback covers
     * the interim, same as the old snapshot-miss behavior.
     */
    private val payloadLru = object : LinkedHashMap<String, ByteArray?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray?>): Boolean =
            size > PAYLOAD_LRU_MAX
    }

    private fun loadPayload(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String
    ): ByteArray? {
        synchronized(payloadLru) {
            if (payloadLru.containsKey(displayHex)) return payloadLru[displayHex]
        }
        val wireTxid = hexToBytesOrNull(displayHex.lowercase())?.reversedArray() ?: return null
        val payload = try {
            db.openHelper.readableDatabase.query(
                androidx.sqlite.db.SimpleSQLiteQuery(
                    "SELECT transactionData FROM transactions WHERE txid = ? LIMIT 1",
                    arrayOf<Any?>(wireTxid)
                )
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getBlob(0) else null
            }
        } catch (t: Throwable) {
            log.warn("lazy payload lookup failed for {}; seam falls back to dashj", displayHex, t)
            return null
        }
        synchronized(payloadLru) { payloadLru[displayHex] = payload }
        return payload
    }

    private companion object {
        private val log = LoggerFactory.getLogger(DashSdkCutoverUiSource::class.java)

        /**
         * Change-drain sample period: during a heavy sync the SDK store
         * changes many times a second; one drain per second bounds the query
         * cadence while conflation guarantees the FINAL state always lands.
         * A drain is NOT a rebuild — an unchanged store costs one fingerprint
         * ([SdkTxStoreWalker.drainChanges]) and a changed one costs O(delta),
         * never O(wallet).
         */
        const val SNAPSHOT_SAMPLE_MS = 1_000L

        /** Chunk size for raw `txid IN (…)` queries (SQLite's variable cap is 999). */
        const val TXID_IN_CHUNK = 500

        /** Buffered correction batches before the oldest are dropped (see [correctedRecordTxids]). */
        const val CORRECTED_TXIDS_BUFFER = 64

        /**
         * [payloadLru] cap — sized to the walker's page window
         * ([SdkTxStoreWalker.PAGE_TXO_ROWS]) so one page's worth of lazily
         * resolved payloads always fits without thrashing (~a few hundred KB
         * at typical payload sizes), instead of the old fixed 256 that a
         * large wallet's seam reads churned through.
         */
        const val PAYLOAD_LRU_MAX = SdkTxStoreWalker.PAGE_TXO_ROWS

        /** Split a "txidHex:vout" outpoint key, null when malformed. */
        fun splitOutpointKey(key: String): Pair<String, Int>? {
            val sep = key.lastIndexOf(':')
            if (sep <= 0 || sep == key.length - 1) return null
            val vout = key.substring(sep + 1).toIntOrNull() ?: return null
            return key.substring(0, sep) to vout
        }
    }
}

/**
 * Emit the first upstream value immediately, then at most one value per
 * [periodMs] — always the LATEST (conflated). The debounce for the Room
 * trigger→snapshot pipelines: bursts of store writes coalesce into one
 * rebuild per period, and the final state is never dropped.
 */
private fun <T> Flow<T>.sampleLatest(periodMs: Long): Flow<T> =
    conflate().transform { value ->
        emit(value)
        delay(periodMs)
    }

// ── The service ───────────────────────────────────────────────────────

/**
 * Phase 5d follow-up: POST-CUTOVER UI DATA SOURCE. Once the cutover is
 * COMMITTED (persisted state CUT_OVER/SETTLED — the SAME predicate the
 * send path's [SdkL1SendService.cutoverCommitted] evaluates, observed
 * reactively here), the dashj wallet is held/frozen at its cutover
 * height, so every dashj-fed home-screen surface goes stale:
 * - the balance header freezes (live bug: an SDK-received tx never moved it),
 * - the tx list never learns of SDK-side receives (live bug: "L1ParityDiff
 *   … sdk-only" tx invisible in the UI),
 * - a send stays "Sending" forever (dashj never sees the IS-lock),
 * - the coins-received notification (a dashj wallet listener) never fires.
 *
 * This service closes that gap from the SDK's own L1 view WITHOUT
 * mirroring: it never constructs dashj Transactions and never leaks SDK
 * JNI types. It feeds the EXISTING neutral seams —
 * - the total-balance flow behind
 *   [org.dash.wallet.common.WalletDataProvider.observeTotalBalance]
 *   (every consumer switches at once via [overlayTotalBalance]), and
 * - the Room display cache the tx list pages from ([TxDisplayCacheDao] —
 *   `tx_display_cache` rows ARE the app's neutral display model;
 *   Room invalidation refreshes the pager automatically),
 * plus a coins-received notification for freshly-discovered receives.
 *
 * ## Instant receives (the wait-for-block gap fix)
 *
 * The Room snapshot flow alone only surfaces a receive once the engine's
 * persistence pass lands the rows — observed live as receives appearing
 * only after a BLOCK confirmed them. The tx pipeline therefore also
 * consumes the engine's per-transaction events
 * ([L1ShadowSyncService.txEvents]: `TransactionDetected` /
 * `TransactionInstantLocked`, emitted by the dash-spv mempool tracker at
 * first sighting): a detected incoming tx is inserted as a PENDING row
 * (and notified) immediately, and the IS lock flips the row's state the
 * moment it lands — both pre-block. Every event runs through the same
 * planner keyed by txid, so the later Room/block sighting of the same tx
 * updates the SAME row (no double-appearance, no re-notification).
 *
 * ## Pre-cutover: provably inert
 *
 * [cutoverUiActive] is false for every install until a deliberate cutover
 * commit, so [sdkTotalBalance] stays null (→ [overlayTotalBalance] passes
 * dashj values through unchanged) and no pipeline, SDK call or Room write
 * ever runs. A rollback (CUT_OVER → DUAL_RUNNING) cancels the pipelines
 * and clears the balance override on the next DataStore emission.
 *
 * ## Self-authored sends
 *
 * Nothing commits a self-authored SDK send into the dashj wallet once the
 * cutover is committed: the engine's `TransactionDetected` for the send
 * inserts its "Sending" display row here, and THIS service flips it to
 * "Sent" when the SDK records the IS-lock — the UI does not depend on
 * dashj confidence.
 */
@Singleton
class CutoverUiDataService internal constructor(
    private val source: CutoverUiSource,
    private val dashPayConfig: DashPayConfig,
    private val scope: CoroutineScope,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val txGroupCacheDao: TxGroupCacheDao,
    private val walletUIConfig: WalletUIConfig,
    /**
     * Fired immediately after every display-cache write/update so the reactive readers
     * (home Paging + contact-detail merge) force-refresh even when Room's InvalidationTracker
     * misses the change. Fire-and-forget — never blocks the sync pipeline.
     */
    private val displayCacheRefreshBus: DisplayCacheRefreshBus = DisplayCacheRefreshBus(),
    /**
     * Current-rate source for stamping fresh SDK-discovered receives, the same
     * DAO BlockchainServiceImpl.onCoinsReceived reads. Nullable/default-null so
     * the snapshot-only test constructor (which asserts no rate) needs no rate DB.
     */
    private val exchangeRatesDao: ExchangeRatesDao? = null,
    private val resolveString: (Int) -> String,
    private val notifyCoinsReceived: (Long) -> Unit,
    /**
     * Classifies an INTERNAL/COINJOIN row's txid as a Platform-funding asset
     * lock (identity upgrade / top-up / invite) so the list renders the SENT
     * "…Fee" label instead of "Internal". A fast Room/DataStore probe; returns
     * null for a plain internal move, and THROWS [AssetLockKindUnavailableException]
     * when the kind cannot be decided now (the row then keeps what it shows).
     * Default null-returning for the snapshot tests (which assert plain
     * send/receive behaviour only).
     */
    private val resolveAssetLockKind: suspend (String) -> AssetLockKind? = { null },
    /**
     * The `statusRaw` of the asset lock funding one display txid (the max over its
     * outpoints), null when it has no lock row; THROWS when the status cannot be
     * read (a failed read is never "no lock"). Drives a funding row's "Pending"
     * ([isAssetLockInFlight]). Null = not wired (the snapshot tests): lock rows keep
     * their status text.
     */
    private val resolveAssetLockStatus: (suspend (String) -> Int?)? = null,
    /**
     * The recorded recipient (display form; null when none was recorded) of the
     * Core → Shielded lock funding one display txid, for the pill of a
     * [AssetLockKind.SHIELD_EXTERNAL] / [AssetLockKind.SHIELD_UNDECIDED] row; THROWS when it
     * cannot be read (the row keeps its pill). Null = not wired (the snapshot tests).
     */
    private val resolveShieldRecipient: (suspend (String) -> String?)? = null,
    /**
     * Resolves the DashPay contact for one L1 txid via the dashj DIP-15
     * resolver ([SdkTxContactResolver]) — the SDK's neutral L1 view is not
     * friendship-keychain aware, so without this a payment to/from a contact
     * renders with the plain direction icon (and a send can render as a
     * RECEIVED row). Returns null for a plain non-contact tx (unchanged
     * behaviour). Default null-returning for the snapshot tests.
     */
    private val resolveContact: suspend (String) -> ResolvedTxContact? = { null },
    /**
     * Busts the contact resolver's NEGATIVE cache when
     * [requestContactReResolution] fires — without this a "no friendship
     * match" verdict cached pre-restore would suppress the very re-resolution
     * the signal exists to trigger. Default no-op for the snapshot tests.
     */
    private val clearContactResolutionCaches: () -> Unit = {},
    /**
     * The RESTART-SAFE signed wallet net per txid, derived from the SDK's persisted
     * TXO table ([SdkTxContactResolver.signedNetsFor], watch-only external friendship
     * TXOs excluded) — the PREFERRED authoritative direction/amount source for a
     * CONTACT row once its tx is confirmed/IS-locked (spent-TXO marks guaranteed
     * written; also covers an already-confirmed send after restart, for which no
     * [L1TxEvent.Detected] re-fires and [engineNetByTxid] is empty). Still-pending
     * txs use the live engine net only. Default empty for the snapshot tests.
     */
    private val resolveWalletNets: suspend (Set<String>) -> Map<String, Long> = { emptyMap() },
    /**
     * Whether this wallet's own (foreign-excluded) TXOs are involved in the
     * given txid at all ([SdkTxContactResolver.ownedInvolvementFor]): the
     * gate that keeps a CONTACT's own spend of coins we merely watch (DIP-15
     * external friendship account) from being ingested as OUR outgoing event
     * — see [handleTxEvent]'s negative-event validation. `false` = definitive
     * not-our-money, `null` = mirror can't answer yet. Default null (tests
     * without a mirror keep the pre-existing trust-the-event behavior).
     */
    private val resolveOwnedInvolvement: suspend (String) -> Boolean? = { null },
    /**
     * Whether a txid is a SELF-TRANSFER — every output pays this wallet's own
     * addresses ([SdkTxContactResolver.selfTransferProofFor]). The proof an
     * INTERNAL row needs: the engine's per-account events show both directions
     * for a send whose input and change sit in different accounts too.
     * `null` = can't tell yet. Default null (tests without a store).
     */
    private val resolveSelfTransfer: suspend (String) -> Boolean? = { null },
    /**
     * Presentable tx metadata (memo / service / custom icon) for the given display-hex
     * txids, from the app's `transaction_metadata` table — the store
     * [de.schildbach.wallet.service.WalletTransactionMetadataProvider] maintains and
     * platform metadata sync merges into. Joined onto the rows a sync pass INSERTS
     * ([planL1DisplaySync]'s `metadataByTxid`) so a row planned AFTER its metadata
     * arrived (restored device: platform sync done, L1 scan still walking) is born
     * with its memo instead of never learning it. Default empty for the snapshot tests.
     */
    private val resolveMetadata: suspend (Collection<String>) -> Map<String, PresentableTxMetadata> =
        { emptyMap() },
    /**
     * The stored historical exchange rate per display txid, from the metadata
     * table ([planL1DisplaySync]'s `storedRateByTxid`). Read for every record of a
     * pass, not only the inserts: a rate restored from Platform can arrive after
     * its row. Default empty for the snapshot tests.
     */
    private val resolveStoredRates: suspend (Collection<String>) -> Map<String, TxStoredRate> =
        { emptyMap() },
    /**
     * The engine's instant tx feed ([L1ShadowSyncService.txEvents]) —
     * mempool detections and IS locks, consumed by [txPipeline] ahead of
     * the Room snapshot so receives render pre-block. Empty by default
     * (tests that only exercise the snapshot path need no events).
     */
    private val txEvents: Flow<L1TxEvent> = emptyFlow(),
    /**
     * Whether the engine's wallet-event tap behind [txEvents] is live
     * ([L1ShadowSyncService.isTapActive]) — observability only: when the
     * cutover is committed but the tap never started (the tap is gated on
     * USE_KOTLIN_SDK_L1_SHADOW while this service gates on CUTOVER_STATE),
     * instant receives silently degrade to the Room-snapshot cadence, and
     * [runPipelines] logs the mismatch once per process. Default true so
     * the fake-fed test constructor never warns.
     */
    private val isTxFeedTapActive: () -> Boolean = { true },
    /**
     * Whether the SDK L1 scan has caught up — the gate that decides whether
     * [overlayTotalBalance] publishes the LIVE SDK figure or holds the
     * last-known one, and whether [updateSdkBalance] is allowed to persist
     * [WalletUIConfig.LAST_TOTAL_BALANCE]. Fed from
     * [de.schildbach.wallet.service.L1SyncStatusService.sdkScanCaughtUp] —
     * literally the same flow the home header's blinking "Syncing balance"
     * label reads, so the label and the displayed figure cannot drift apart.
     * Defaults to a constant `true` so the fake-fed tests keep exercising
     * the live/persisting path.
     */
    private val l1Synced: Flow<Boolean> = flowOf(true),
    /**
     * Whether the engine's block/tx pipeline PROVABLY trails the header tip
     * ([de.schildbach.wallet.service.platform.sdk.ShadowSyncProgress.blockPipelineLagging]),
     * fed from [de.schildbach.wallet.service.L1SyncStatusService.sdkPipelineLagging].
     *
     * This veto used to sit INSIDE [l1Synced]'s predicate. On 2026-09-21 the
     * display predicate adopted iOS's aggregate rule and dropped it — iOS never
     * had it, and in the dash-spv final-partial-batch stall it pinned "Syncing
     * balance" on forever. It survives HERE, on the one decision where being
     * wrong is expensive: the DURABLE seed. A wrong displayed figure corrects
     * itself on the next tick; a wrong persisted one is the 48.86 DASH that
     * seeded every later launch. Defaults to `false` (not lagging) so the
     * fake-fed tests keep exercising the persisting path.
     */
    private val pipelineLagging: Flow<Boolean> = flowOf(false),
    /**
     * Whether an APP-ARMED SPV rescan/replay was armed recently
     * ([DashSdkService.spvRescanArmedWithin] over
     * [RESCAN_ARM_PERSIST_HOLD_MS]) — the second guard on persisting
     * [WalletUIConfig.LAST_TOTAL_BALANCE]: the app KNOWS it armed a
     * replay (heal v2's widen+rescan, the reset-blockchain rescan), and
     * between arming and the engine's progress reflecting the rewind the
     * [l1Synced] gate still reads true, exactly the window the field
     * incident persisted a partial figure in. Display publishing is NOT
     * gated on this — only the durable last-known seed is. Default false
     * for the fake-fed tests.
     */
    private val rescanRecentlyArmed: () -> Boolean = { false },
    /**
     * How many DashPay contact ACCOUNT BUILDS the SDK still has queued for
     * the given wallet — the receive-side DIP-15 accounts whose addresses are
     * not in the watched script set until they are registered, so any payment
     * a contact already sent us is still unmatched and the balance is short by
     * it. Null = unknown (never treated as "none pending"); 0 = the queue is
     * provably drained. Read on the balance pipeline's own cadence, and the
     * gate on persisting [WalletUIConfig.LAST_TOTAL_BALANCE] — via
     * [deferredBuildsSettled], NOT a bare `== 0`: some builds are queued
     * FOREVER (the SDK retries entries it can never complete — e.g. a sender
     * key-purpose mismatch — without ever marking them broken), and the app
     * cannot see WHY an entry is queued, so a count that has stopped MOVING
     * is the only stuck-vs-draining signal available (see
     * [refreshDeferredContactBuilds]). Default null-returning: the fake-fed
     * tests have no SDK queue.
     */
    private val deferredContactBuildCount: suspend (String) -> Int? = { null },
    /**
     * Whether the drain that would empty [deferredContactBuildCount]'s queue
     * has run, has not been attempted yet, or is held up by the locked device
     * ([DashSdkService.dashPayAccountBuildDrainState]) — what decides whether
     * a count that is not moving counts as stuck ([nextDeferredBuildObservation]).
     * Read alongside the count. Default [AccountBuildDrainState.RAN]: the
     * plain pinned-count rule, for the fake-fed tests.
     */
    private val accountBuildDrainState: (String) -> AccountBuildDrainState =
        { AccountBuildDrainState.RAN },
    /**
     * The DIP-15 contact-backfill bookkeeping ([DashPayBackfillGate.readBackfillStatus]) —
     * the THIRD guard on persisting [WalletUIConfig.LAST_TOTAL_BALANCE].
     *
     * The two existing guards both read "fine" in the exact window the field
     * incident persisted a wrong figure in (11.10.86 mainnet, 17:23:58:
     * `l1Synced=true rescanArmedHold=false deferredContactBuilds=0
     * persistedAsLastKnown=true`, value 0.43841654 — the bip44-only total,
     * short by the 0.11095834 of DashPay receiving funds). All three were
     * true only because the process had just started: the durable watermark
     * was still at the pre-rewind tip, no app-armed rescan had happened (the
     * rewind is SDK-driven), and the SDK's account-build queue reads empty
     * until the first sweep refills it. What WAS knowable at that instant is
     * that the gate held an unaccounted armed marker from the previous
     * process — i.e. a contact backfill was owed and had never been proven
     * complete, so the ledger could not yet be whole.
     *
     * Cannot deadlock a wallet without DashPay: the gate only ever writes a
     * marker for a wallet that has an identity AND contacts, so
     * [DashPayBackfillStatus.SETTLED] is the answer for everyone else. Nor
     * can it hold forever on one that does: the armed marker resolves into a
     * watch and then into recorded coverage (or is concluded away by the
     * post-arm watch), and a fresh launch re-provisions.
     */
    private val dashPayBackfillStatus: suspend () -> DashPayBackfillStatus =
        { DashPayBackfillStatus.SETTLED },
    /**
     * Publishes the DashPay-side sync terms this service already observes —
     * the account-build queue and the backfill bookkeeping — to the
     * user-facing "still syncing" signal ([de.schildbach.wallet.service.DashPaySyncStatus]).
     * `buildsHeldByLockedDevice` says the unsettled builds are waiting on a
     * device unlock, which the signal's time ceiling does not count against;
     * `buildsAwaitingFirstDrain` says no drain has touched them yet this
     * process, which runs the signal's longer pre-first-drain ceiling.
     * Pure fan-out; no behaviour of this service depends on it. Default no-op
     * for the fake-fed tests.
     */
    private val publishDashPaySyncTerms: (
        buildsSettled: Boolean,
        backfillSettled: Boolean,
        buildsHeldByLockedDevice: Boolean,
        buildsAwaitingFirstDrain: Boolean
    ) -> Unit = { _, _, _, _ -> },
    /**
     * PERSIST one engine-reported IS lock (display-hex txid, observation
     * epoch-millis) into the APP-OWNED `instant_send_locks` table
     * ([de.schildbach.wallet.database.dao.InstantSendLockDao]) — the SDK's own
     * mirror never records the lock (`txos.isInstantLocked` is dead and
     * `transactions.context` goes 0→3 without passing 1), so this is the only
     * RESTART-SAFE IS-lock evidence readers can join against: the asset-lock
     * funding preflight counts these txids as final, and
     * [loadPersistedInstantLocks] lets any later display pass apply a lock
     * whose event raced (or predated) the row insert. Default no-op for the
     * snapshot-only tests.
     */
    private val persistInstantLock: suspend (String, Long) -> Unit = { _, _ -> },
    /**
     * The subset of the given display-hex txids with a PERSISTED IS lock —
     * the read side of [persistInstantLock], consulted by [syncDisplayCache]
     * to lift a still-PENDING record to INSTANT_LOCKED before planning (the
     * mirror itself never reports the lock). Default empty for the
     * snapshot-only tests.
     */
    private val loadPersistedInstantLocks: suspend (Collection<String>) -> Set<String> = { emptySet() },
    /**
     * MO-995: re-arm a FAILED [SdkWalletBinder] pass while [awaitBoundWallet]
     * is stuck waiting — [SdkBindRetryService.maybeRetry], which self-gates
     * on a pending bind failure and its own capped backoff, so calling it on
     * every 5 s poll is cheap and correct. Without this the wait loop only
     * ever OBSERVED the bound state and a single keystore-denied bind pass
     * stranded the pipelines (and the user's sync engine) forever. Default
     * no-op for the fake-fed tests.
     */
    private val retryBind: suspend () -> Unit = {},
    /**
     * [SdkWalletBinder.walletBindConfirmations]: after a wipe whose SDK clear
     * left the wiped wallet loaded, the pipeline waits for a confirmation past
     * the value [resumeAfterWalletWipe] recorded. Default: never advances.
     */
    private val walletBindConfirmations: StateFlow<Long> = MutableStateFlow(0L),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val refreshIntervalMs: Long = REFRESH_INTERVAL_MS,
    private val walletBindRetryMs: Long = WALLET_BIND_RETRY_MS,
    private val txFeedRetryMs: Long = TX_FEED_RETRY_MS,
    /**
     * Grace before the FIRST full reconcile walk of an activation. Startup
     * must be O(visible): the home screen renders from the persisted display
     * cache and the change feed's bounded recent tail immediately, while the
     * whole-wallet convergence walk — O(wallet), even paged — waits out the
     * launch-critical window instead of competing with first frame (the
     * ~100k-tx crash-loop started life as exactly that competition).
     */
    private val reconcileInitialDelayMs: Long = RECONCILE_INITIAL_DELAY_MS,
    /**
     * Whether an activity of the app is in the foreground
     * ([de.schildbach.wallet.AppForegroundMonitor.isForeground]). The 60s
     * reconcile ticker walks only while it is true: the walk converges a list
     * nobody sees otherwise, and on a large wallet (38,440 records, 35-292 s
     * per walk) it kept a cached process busy until the system killed it for
     * excessive CPU (12.0.2 report, 2026-11-28). Requested walks run either
     * way. Default true: the fake-fed tests model an app on screen.
     */
    private val appInForeground: StateFlow<Boolean> = MutableStateFlow(true),
    /**
     * Where [refreshReceiveAddress] runs its blocking receive-address read. The
     * refresh lanes publish everything else on [scope]'s dispatcher; a fixed
     * [kotlinx.coroutines.Dispatchers.IO] here put one real-thread hop in the
     * middle of every refresh, so a virtual-time test could assert before the
     * refresh it had just triggered finished (and read the one before it).
     * The live read ([sdkReceiveAddressLiveOrNull]) keeps its own IO hop: it
     * blocks waiting for the binding and must never run on the caller's thread.
     */
    /**
     * Called after a balance is saved as the last-known one: it is the installed wallet's, so
     * a mark left by a failed removal on install ([Configuration.markStoredBalanceUntrusted])
     * is cleared. Default no-op for the snapshot tests.
     */
    private val onLastKnownBalanceSaved: () -> Unit = {},
    /**
     * False while the stored last-known balance may be the previous wallet's: it could not be
     * removed when this wallet was installed ([Configuration.isStoredBalanceUntrusted]). It is
     * then not read as this wallet's. Default trusted for the snapshot tests.
     */
    private val lastKnownBalanceTrusted: () -> Boolean = { true },
    private val receiveRefreshDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        sdkService: DashSdkService,
        dashPayConfig: DashPayConfig,
        scope: CoroutineScope,
        txDisplayCacheDao: TxDisplayCacheDao,
        txGroupCacheDao: TxGroupCacheDao,
        walletUIConfig: WalletUIConfig,
        displayCacheRefreshBus: DisplayCacheRefreshBus,
        exchangeRatesDao: ExchangeRatesDao,
        configuration: Configuration,
        notificationService: NotificationService,
        l1ShadowSyncService: L1ShadowSyncService,
        l1SyncStatusService: de.schildbach.wallet.service.L1SyncStatusService,
        assetLockKindResolver: AssetLockKindResolver,
        sdkTxContactResolver: SdkTxContactResolver,
        transactionMetadataDao: de.schildbach.wallet.database.dao.TransactionMetadataDao,
        instantSendLockDao: de.schildbach.wallet.database.dao.InstantSendLockDao,
        dashPayBackfillGate: DashPayBackfillGate,
        dashPaySyncStatus: de.schildbach.wallet.service.DashPaySyncStatus,
        sdkBindRetryService: SdkBindRetryService,
        sdkWalletBinder: SdkWalletBinder
    ) : this(
        source = DashSdkCutoverUiSource(sdkService, l1ShadowSyncService::storedNetsRepaired),
        appInForeground = de.schildbach.wallet.AppForegroundMonitor.isForeground,
        dashPayConfig = dashPayConfig,
        scope = scope,
        txDisplayCacheDao = txDisplayCacheDao,
        txGroupCacheDao = txGroupCacheDao,
        walletUIConfig = walletUIConfig,
        displayCacheRefreshBus = displayCacheRefreshBus,
        exchangeRatesDao = exchangeRatesDao,
        // The throwing form: an undecidable kind keeps what the row shows (see syncDisplayCache).
        resolveAssetLockKind = { txDisplayHex -> assetLockKindResolver.kindForOrThrow(txDisplayHex) },
        resolveAssetLockStatus = { txDisplayHex -> assetLockKindResolver.lockStatusFor(txDisplayHex) },
        resolveShieldRecipient = { txDisplayHex ->
            assetLockKindResolver.shieldLockDetailFor(txDisplayHex)?.recipientAddress
        },
        resolveContact = { txDisplayHex -> sdkTxContactResolver.contactFor(txDisplayHex) },
        resolveWalletNets = { txids -> sdkTxContactResolver.signedNetsFor(txids) },
        resolveOwnedInvolvement = { txid -> sdkTxContactResolver.ownedInvolvementFor(txid) },
        resolveSelfTransfer = { txid -> sdkTxContactResolver.selfTransferProofFor(txid) },
        resolveMetadata = { txids ->
            // Chunked: SQLite's IN-clause variable cap is 999. Keys go out as
            // display-hex (TxId.toString round-trips the same hex).
            txids.map { hex -> TxId.wrap(hex) }
                .chunked(500)
                .flatMap { chunk -> transactionMetadataDao.loadPresentableMetadata(chunk).entries }
                .associate { (id, meta) -> id.toString() to meta }
        },
        resolveStoredRates = { txids ->
            val rows = txids.map { hex -> TxId.wrap(hex) }
                .chunked(500)
                .flatMap { chunk -> transactionMetadataDao.loadHistoricalRates(chunk) }
            // The current rate of each currency the stored rates are in: a rate that
            // went through Platform in the smallest unit is recognised by its size
            // against it (storedRateOrNull). One lookup per currency.
            val currentByCode = rows.map { it.currencyCode }.distinct().associateWith { code ->
                try {
                    exchangeRatesDao.getRateSync(code)?.fiat?.value
                } catch (e: Exception) {
                    null
                }
            }
            rows.mapNotNull { row ->
                storedRateOrNull(row.currencyCode, row.rate, currentByCode[row.currencyCode])
                    ?.let { row.txId.toString() to it.copy(timestampMs = row.timestamp) }
            }.toMap()
        },
        clearContactResolutionCaches = { sdkTxContactResolver.clearNegativeCache() },
        txEvents = l1ShadowSyncService.txEvents,
        isTxFeedTapActive = { l1ShadowSyncService.isTapActive },
        // THE SAME SOURCE as the home header's blinking "Syncing balance"
        // label (both read L1SyncStatusService) — see [l1Synced]. Previously
        // this was a second hand-copied `synced || scanCaughtUpToTip`
        // expression that had to be kept in lockstep by hand.
        l1Synced = l1SyncStatusService.sdkScanCaughtUp,
        // The pipeline-lag veto that used to live INSIDE sdkScanCaughtUp,
        // now applied to the durable seed only — see [pipelineLagging].
        pipelineLagging = l1SyncStatusService.sdkPipelineLagging,
        retryBind = { sdkBindRetryService.maybeRetry("cutover-ui bound-wallet wait") },
        walletBindConfirmations = sdkWalletBinder.walletBindConfirmations,
        rescanRecentlyArmed = { sdkService.spvRescanArmedWithin(RESCAN_ARM_PERSIST_HOLD_MS) },
        deferredContactBuildCount = { walletIdHex -> sdkService.dashPayPendingAccountBuilds(walletIdHex) },
        accountBuildDrainState = { walletIdHex -> sdkService.dashPayAccountBuildDrainState(walletIdHex) },
        dashPayBackfillStatus = { dashPayBackfillGate.readBackfillStatus() },
        publishDashPaySyncTerms = { buildsSettled, backfillSettled, heldByLockedDevice, awaitingFirstDrain ->
            dashPaySyncStatus.setAccountBuildsSettled(buildsSettled, heldByLockedDevice, awaitingFirstDrain)
            dashPaySyncStatus.setBackfillSettled(backfillSettled)
        },
        persistInstantLock = { txidHex, lockedAtMs ->
            instantSendLockDao.insert(
                de.schildbach.wallet.database.entity.InstantSendLockEntry(txidHex, lockedAtMs)
            )
            // Opportunistic retention prune — locks are only needed for the
            // pre-block window (the mirror records finality once the block
            // lands); the table stays a handful of rows.
            instantSendLockDao.deleteOlderThan(lockedAtMs - IS_LOCK_RETENTION_MS)
        },
        loadPersistedInstantLocks = { txids ->
            // Chunked: SQLite's IN-clause variable cap is 999.
            txids.chunked(500).flatMapTo(mutableSetOf()) { instantSendLockDao.getLockedTxIds(it) }
        },
        resolveString = { resId -> context.getString(resId) },
        onLastKnownBalanceSaved = { configuration.clearStoredBalanceUntrusted() },
        lastKnownBalanceTrusted = { !configuration.isStoredBalanceUntrusted },
        notifyCoinsReceived = { duffs ->
            notificationService.showNotification(
                "sdk_coins_received",
                context.getString(
                    R.string.notification_coins_received_msg,
                    configuration.format.format(Coin.valueOf(duffs)).toString()
                ),
                null,
                null,
                MainActivity.createIntent(context),
                Constants.NOTIFICATION_CHANNEL_ID_TRANSACTIONS
            )
        }
    )

    private val started = AtomicBoolean(false)

    /**
     * The engine's AUTHORITATIVE signed wallet net per txid (`net_amount` =
     * Σin−Σout over resolved wallet inputs/outputs), captured from each
     * [L1TxEvent.Detected] at ingest. This is the ONLY reliable direction/amount
     * signal for a DashPay contact tx: the SDK's persisted `transactions` row
     * carries the WRONG net for a friendship send (it surfaces the wallet's own
     * +change output, e.g. +3.83, instead of the −0.1 payment), and the DIP-15
     * issued-address match proved unreliable on-device. The contact-row planner
     * reads this map (threaded via [planL1DisplaySync]'s `signedNetByTxid`) to author
     * the send/receive shape and value. Only ever touched from [txPipeline]'s single
     * sequential collector (both feeds funnel through it), so a plain map is safe;
     * capped eldest-evicted so a long-lived process cannot grow it unboundedly.
     */
    private val engineNetByTxid =
        object : LinkedHashMap<String, Long>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean =
                size > SEEN_TX_DIRECTIONS_MAX
        }

    /**
     * Once-per-process coins-received belt over the structural (row
     * already exists) dedup: the display row is the primary guard, but a
     * dashj-side cache rebuild can briefly drop event-born rows, and this
     * set keeps even that window from re-notifying an already-announced
     * txid. Only ever touched from [txPipeline]'s sequential collector.
     * Capped at [SEEN_TX_DIRECTIONS_MAX] (eldest evicted) like the sibling
     * maps, so a very large multi-day restore cannot grow it unboundedly;
     * an evicted txid is >1000 notifications old, far outside any realistic
     * re-notification window (the structural row guard still covers it).
     */
    private val notifiedTxIds: MutableSet<String> = boundedSet(SEEN_TX_DIRECTIONS_MAX)

    /**
     * Txids [resolveSelfTransfer] proved to be self-transfers, so a snapshot
     * pass doesn't probe their "Internal" rows again. A payload never changes,
     * so the verdict holds. Same cap and collector as [notifiedTxIds].
     */
    private val provenSelfTransferTxids: MutableSet<String> = boundedSet(SEEN_TX_DIRECTIONS_MAX)

    /**
     * Once-per-process latch for the "contact tx has no authoritative signed net"
     * WARN in [syncDisplayCache] — the pass retries every tick, so without the
     * latch an unresolvable tx would log every 60 s. Only ever touched from
     * [txPipeline]'s sequential collector. Capped like [notifiedTxIds]
     * (worst case after eviction: one repeated WARN per >1000-tx window).
     */
    private val noNetWarnedTxids: MutableSet<String> = boundedSet(SEEN_TX_DIRECTIONS_MAX)

    /**
     * Once-per-process latch for the "mixing group has members the SDK store
     * does not hold" INFO in [applyMixingGroupResum] — the re-sum repeats every
     * reconcile walk. Keyed by group id; only touched from [txPipeline]'s
     * sequential collector.
     */
    private val mixingResumMissingLogged: MutableSet<String> = boundedSet(SEEN_TX_DIRECTIONS_MAX)

    /**
     * Txids whose rows are TERMINAL for resolution purposes — CHAINLOCKED and
     * contact-ATTRIBUTED with an authoritative signed net applied (or verified
     * consistent). The 60s sync pass skips contact/asset-lock/net re-resolution
     * for them (the resolver N+1 fix): a settled, attributed, net-verified row
     * has nothing left to learn. Cleared whenever a contact re-resolution is
     * requested ([requestContactReResolution]) so the post-restore flow
     * re-verifies everything. Only touched from [txPipeline]'s sequential
     * collector (the request itself only flips [reResolveRequested]).
     * Bounded, eldest-evicted (an evicted txid merely re-verifies — idempotent).
     */
    private val terminalResolvedTxids: MutableSet<String> = boundedSet(TERMINAL_RESOLVED_MAX)

    /**
     * Set by [requestContactReResolution] (any thread), consumed at the top of
     * the next [syncDisplayCache] pass (the sequential collector) to clear
     * [terminalResolvedTxids] — the negative caches themselves are cleared
     * synchronously in the request (they are thread-safe).
     */
    private val reResolveRequested = AtomicBoolean(false)

    /**
     * Per-direction engine nets seen per txid across [L1TxEvent.Detected]
     * events — the multi-account detector. The engine classifies PER
     * ACCOUNT, so a tx touching two accounts of this wallet emits BOTH an
     * OUTGOING and an INCOMING Detected for the same txid: a self-transfer
     * (an account sweep, a spend from account A paying account B), or a send
     * whose input and change sit in different accounts (spending a coin from
     * a DashPay receiving account returns the change to the standard account).
     * The moment this map holds both directions for a txid, [handleTxEvent]
     * acts ORDER-INDEPENDENTLY:
     * - outgoing-first: the incoming sibling never notifies;
     * - incoming-first: the coins-received notification — DEFERRED by
     *   [SELF_SPEND_NOTIFY_GRACE_MS] for exactly this reason
     *   ([pendingNotifyJobs]) — is cancelled before it fires;
     * - the row becomes "Internal", with the combined net, only when
     *   [resolveSelfTransfer] proves every output pays this wallet; otherwise
     *   the SDK store's wallet-wide record re-stamps it on the next snapshot
     *   pass (see [syncDisplayCache]).
     * The per-direction NETS are kept (not just membership) so the row can
     * display the tx's true wallet-wide net (out + in: ≈ −fee for a
     * self-transfer) instead of one account's partial view — the "Received
     * +0.5 that never left the wallet" live bug.
     * Insertion-ordered and capped ([SEEN_TX_DIRECTIONS_MAX], eldest
     * evicted) so a long-lived process cannot grow it unboundedly. Only ever
     * touched from [txPipeline]'s sequential collector.
     */
    private val seenEventDirections =
        object : LinkedHashMap<String, MutableMap<L1TxUiDirection, Long>>() {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, MutableMap<L1TxUiDirection, Long>>
            ): Boolean = size > SEEN_TX_DIRECTIONS_MAX
        }

    /**
     * The first fee any sibling event of a txid carried, next to
     * [seenEventDirections]: only the OUTGOING sibling knows the fee, so the
     * combined INTERNAL record would otherwise keep it or lose it depending on
     * which sibling arrived last — rendering the same self-transfer as 0 in one
     * order and −fee in the other (D-M-01). Same cap and collector as
     * [seenEventDirections].
     */
    private val seenEventFees =
        object : LinkedHashMap<String, Long>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean =
                size > SEEN_TX_DIRECTIONS_MAX
        }

    /**
     * Deferred coins-received notifications per txid ([scheduleDeferredCoinsReceivedNotify]).
     * An engine-event-born incoming insert notifies only after
     * [SELF_SPEND_NOTIFY_GRACE_MS], so an OUTGOING sibling event landing
     * within the grace (the engine emits the pair back-to-back while
     * processing one tx) cancels the job — otherwise the user gets a
     * "coins received" push for their own internal transfer, which cannot
     * be retracted once shown. Snapshot-born notifications (SDK-discovered
     * history, wallet-wide records) stay immediate. Map mutations happen
     * only on [txPipeline]'s sequential collector; the launched job itself
     * touches no shared state (cancellation is the only interaction).
     * Every unfinished job stays in the map — cancellation leaves it in
     * place, and only completed jobs are pruned — so [clearWipedWalletTxState]
     * can join them all; the prune bounds it to the jobs of one grace window.
     */
    private val pendingNotifyJobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    /** Once-per-process latch for the [runPipelines] tap-mismatch WARN (FIX: silent gate mismatch). */
    private val tapGapWarned = AtomicBoolean(false)

    /**
     * On-demand contact RE-RESOLUTION requests ([requestContactReResolution]) —
     * merged with the periodic ticker into [txPipeline]'s snapshot feed, so a
     * request simply re-runs the NORMAL idempotent sync/plan pass
     * ([syncDisplayCache]) over the latest SDK records with FRESH contact
     * resolution. Post-restore, display rows are planned while the DIP-15
     * friendship keychains are still being recovered, so [resolveContact]
     * returns null and the rows are cached with contactUsername=NULL; once
     * contacts/keychains are (re)established this signal closes that gap
     * immediately instead of waiting for the next ticker tick. replay=0 +
     * buffer 1 + DROP_OLDEST: requests coalesce (every pass re-reads full
     * state), tryEmit never suspends/fails, and pre-cutover (no collector)
     * signals are dropped — provably inert. [requestFullReconcile] shares
     * this signal but must NOT be dropped that way; it also latches
     * [fullReconcilePending], which the collector replays on subscription.
     */
    private val contactReResolveRequests = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Ask the cutover UI pipeline to re-run its sync/plan pass with fresh
     * DashPay contact resolution — call after contacts / friendship keychains
     * are (re)established (PlatformSyncService's addedContact path, which the
     * post-restore RestoreIdentityWorker→initSync(true) flow also runs
     * through). Fire-and-forget, non-suspending, idempotent (the pass only
     * writes rows whose planned fields actually differ) and inert pre-cutover.
     */
    fun requestContactReResolution() {
        // Bust every negative/terminal cache FIRST so the re-run pass genuinely
        // re-resolves (a stale "no match" cached while friendship keychains were
        // still being recovered must never survive this signal).
        clearContactResolutionCaches()
        reResolveRequested.set(true)
        contactReResolveRequests.tryEmit(Unit)
    }

    /**
     * Ask for one full reconcile walk over every SDK record NOW, without
     * busting the contact-resolution caches — the remedy the display cache's
     * completeness check applies when it finds rows missing post-cutover
     * ([de.schildbach.wallet.service.TxDisplayCacheService]). Same idempotent
     * pass the 60s ticker runs, so an unnecessary request costs one walk.
     * Fire-and-forget and non-suspending. A request made while no pipeline
     * collects is kept pending ([fullReconcilePending]) and walked as soon as
     * one does, instead of being dropped.
     */
    fun requestFullReconcile() {
        // Latch BEFORE the emit: a collector that subscribes in between
        // replays the latch (onSubscription in [txPipeline]); one already
        // subscribed takes the emit. Either way the request is seen, at worst
        // twice — which the reconcile lane's coalescing folds into one extra
        // idempotent walk.
        synchronized(wipeFenceLock) {
            // Dropped mid-wipe (Review on #1588): it belongs to the wiped
            // wallet, and a latch set after the stop's clear would replay into
            // the next wallet's pipeline. Under the lock with the fence, so a
            // request is either latched before the stop sets the fence (and
            // then cleared by the stop) or sees the fence — never in between.
            if (wipeFenced) return
            fullReconcilePending.set(true)
        }
        contactReResolveRequests.tryEmit(Unit)
    }

    /**
     * A [requestFullReconcile] no collector has consumed yet (Review on
     * #1579). The shared signal is replay=0, so a request made while
     * [txPipeline] is not collecting — before the wallet binds, during the
     * pipeline's error-retry backoff, or before a restart's pipeline starts
     * at all — was silently dropped, and the MO-1054 rescan's kept rows then
     * waited for the first reconcile tick (10 s after activation) plus the
     * walk. Set by the request, replayed into the reconcile lane when the
     * collector subscribes, cleared by EVERY reconcile the collector handles
     * (any walk that starts after the request covers it — the coalescing
     * guarantees a mid-walk request still gets a full walk), and cleared on
     * cutover deactivation (the wallet wipe path: a wiped wallet's request
     * must not carry over to the next wallet's activation). Pre-cutover no
     * collector ever consumes it, and it is harmless there: at worst one
     * extra idempotent walk when the cutover later commits.
     *
     * Not a replay=1 signal on purpose: that would re-deliver a stale,
     * already-walked request to every re-collection after the retry loop.
     * [requestContactReResolution] deliberately does not latch — its
     * "inert pre-cutover" contract is unchanged.
     */
    private val fullReconcilePending = AtomicBoolean(false)

    /**
     * The SDK's own wallet-relevant record count
     * ([CutoverUiSource.currentWalletRecordCount]), or null when the tx
     * pipeline is not running (pre-cutover / not yet bound) or the read
     * failed — "unknown", never zero, so a caller can tell the two apart.
     */
    suspend fun sdkWalletRecordCount(): Int? {
        val walletIdHex = activeWalletIdHex ?: return null
        return try {
            source.currentWalletRecordCount(walletIdHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK wallet record-count read failed", t)
            null
        }
    }

    private val _sdkTotalBalance = MutableStateFlow<Coin?>(null)

    /**
     * The SDK's live total L1 balance, or null while the cutover UI feed
     * is inactive (pre-cutover, rolled back, or no data yet).
     */
    val sdkTotalBalance: StateFlow<Coin?> = _sdkTotalBalance.asStateFlow()

    private val _sdkConfirmedBalance = MutableStateFlow<Coin?>(null)

    /**
     * The SDK's live CONFIRMED L1 balance (in-a-block OR InstantSend-locked),
     * or null while the cutover UI feed is inactive. This is the subset the
     * asset-lock funding selection will actually spend (`is_confirmed ||
     * is_instantlocked`), so the shielded-transfer screen uses it as the
     * transferable/Max limit; the total − confirmed remainder is the
     * still-"pending" (mature-but-unconfirmed) portion. Moves in lockstep with
     * [sdkTotalBalance] (both come from one `balance()` read in [refreshNativeSplit]).
     */
    val sdkConfirmedBalance: StateFlow<Coin?> = _sdkConfirmedBalance.asStateFlow()

    private val _sdkMaxSendable = MutableStateFlow<Coin?>(null)

    /**
     * The SDK's live MAX-SENDABLE figure ([CutoverUiSource.currentMaxSendableDuffs]:
     * the pooled `ALL_SPENDABLE` spendable sum — BIP44 + BIP32 + every
     * DashPay receival account, what the ONE-transaction pooled drain
     * actually delivers, gross of the drain fee; CoinJoin excluded), or
     * null while the cutover UI feed is inactive OR the account-level
     * snapshot is unavailable (in which case [overlayMaxSendableBalance]
     * falls back to [sdkTotalBalance]). Refreshed after each native split
     * read ([refreshSpendFigures]).
     */
    val sdkMaxSendable: StateFlow<Coin?> = _sdkMaxSendable.asStateFlow()

    /** Synchronous read for [de.schildbach.wallet.WalletApplication.getWalletBalance]. */
    fun sdkBalanceOrNull(): Coin? = _sdkTotalBalance.value

    private val _cutoverActive = MutableStateFlow(false)

    /**
     * Whether the cutover is COMMITTED and this service's SDK pipelines are
     * therefore the source of truth for the home screen — the EXPLICIT
     * answer to "are we post-cutover?".
     *
     * It exists because callers used to infer it from `sdkBalanceOrNull()
     * != null` / `sdkTotalBalance != null`. That happens to be equivalent
     * today only because the balance flows are pinned to null pre-cutover;
     * it is not what those flows MEAN, and it would silently change meaning
     * the first time a balance is published for any other reason. Read from
     * the same [cutoverUiActive] gate that starts the pipelines.
     */
    val cutoverActive: StateFlow<Boolean> = _cutoverActive.asStateFlow()

    /** Synchronous [cutoverActive] read for non-reactive call sites. */
    fun isCutoverActive(): Boolean = _cutoverActive.value

    /**
     * Revoke engine ownership of the key chain: binding FIRST, flag LAST, both
     * in ONE critical section.
     *
     * Order and atomicity both matter, and publishing the flag first was a hole.
     * [sdkReceiveAddressOrNull] serves the cache on the generation alone, so
     * between a bare `_cutoverActive = false` and the unbind the synchronous
     * overlay still handed out the RETIRED generation's address, while a live
     * reader that had already seen the flag fell through to dashj — the same
     * address, from the other direction. Taking the lock makes the pair
     * indivisible for every reader that takes it ([beginReceiveRead], the cache
     * accessor, the completion gate).
     *
     * This says nothing about [observedCutoverOwnership]: that is the PERSISTED
     * gate's answer, and only the gate collector may move it. A pipeline that
     * stops while the gate still says CUT_OVER (a wipe fence, a stale-wallet
     * hold) must leave committed ownership standing, or the receive refusal
     * would fall through to dashj precisely while nothing may answer.
     */
    private fun revokeReceiveOwnership() = synchronized(receiveAddressLock) {
        unbindReceiveAddressWallet()
        _cutoverActive.value = false
    }

    /**
     * Whether this service currently has engine ownership APPLIED — i.e.
     * whether there is anything for [revokeReceiveOwnership] to take away.
     *
     * Both halves, in one critical section, because either one alone still
     * authorizes a read: the flag is what [beginReceiveRead] and
     * [receiveBindingStillCurrent] consult, and the binding is what the cached
     * address is stamped against. This is the state [start]'s deactivation
     * collector deduplicates on, in place of the emitted Boolean — see the
     * comment there for why an edge-triggered dedupe could diverge from it and
     * suppress a genuine rollback.
     *
     * Read ONLY from inside [ownershipDecisionMutex] (i.e. from
     * [revokeReceiveOwnershipIfStillDashjOwned]). Outside it the answer is a
     * guess about a decision that may be half-made: a grant that has already
     * read CUT_OVER but not yet published [_cutoverActive] reads as "nothing
     * applied", and a rollback filtered out on that answer is discarded instead
     * of waiting for the grant it would have to undo.
     */
    private fun receiveOwnershipApplied(): Boolean = synchronized(receiveAddressLock) {
        _cutoverActive.value || activeWalletIdHex != null
    }

    /**
     * Serializes the ownership DECISION — the grant in [start]'s gated collector
     * against the revocation in its independent deactivation collector — and
     * makes each decision from a persisted-state read taken while it is held.
     *
     * The two collectors observe the same key but are deliberately SEPARATE (see
     * [start]), so until this existed nothing ordered them against each other.
     * Observing an emitted `false` and applying it are not one step: the
     * collector is resumed on [scope]'s dispatcher, and in that gap a CUT_OVER
     * can commit, the gated collector pass its own fresh-state check, publish
     * [_cutoverActive] and bind the pipeline. The stale `false` then landed on
     * the NEW binding and tore it down — and because that collector is
     * deactivation-only, the `true` that followed it did nothing, while the
     * gated collector had already consumed its own `true` and was parked on the
     * running job. Nothing re-granted: [beginReceiveRead] refuses every ticker
     * and tx-event refresh while the flag is false, so live receive and
     * self-transfer reads waited and failed until the next activation trigger or
     * a process restart. Revoking EARLY is safe; revoking LATE is not.
     *
     * Holding this across the read is what makes "older" decidable without a
     * version stamp the DataStore does not give us: whichever decision runs
     * second also READ second, so it decides on the newer state, and an
     * observation that has been overtaken can no longer undo what overtook it.
     *
     * It is held only across that read and the flag write — never across a
     * pipeline run or a blocking engine call — so the deactivation collector
     * keeps the independence it exists for: a [runPipelines] parked in an
     * uncancellable FFI read still cannot delay a revocation.
     */
    private val ownershipDecisionMutex = Mutex()

    /**
     * Apply an observed deactivation unless the persisted state has moved on
     * since: a `false` older than the activation now in force is stale, and
     * applying it would revoke a binding the gated collector just granted.
     * See [ownershipDecisionMutex].
     *
     * BOTH filters live under the mutex, the cheap one first:
     *
     * - nothing APPLIED → nothing to revoke, and no authoritative read is owed.
     *   This is what the deleted `distinctUntilChanged` used to buy, without the
     *   dedupe state that could diverge from the applied decision;
     * - applied, but the state has moved on → the observation was overtaken.
     *
     * The applied-state filter CANNOT sit in the collector, outside the mutex.
     * A grant that has read CUT_OVER and not yet published [_cutoverActive] is
     * invisible to it: starting from unapplied ownership, a rollback committing
     * in that window reads "nothing applied", is discarded, and the grant then
     * publishes and binds with no eager revocation left anywhere. The gated
     * collector would still see that rollback, but `collectLatest` must JOIN a
     * pipeline parked in an uncancellable FFI read before its deactivation
     * action can run — which is the whole reason this collector exists. Taking
     * the mutex first turns that window into a WAIT: the grant completes, and
     * the decision is then made against ownership that is actually applied.
     */
    private suspend fun revokeReceiveOwnershipIfStillDashjOwned() =
        ownershipDecisionMutex.withLock {
            if (!receiveOwnershipApplied()) return@withLock
            if (cutoverUiActive().first()) {
                log.info("a dashj-ownership observation was overtaken by a newer cutover; ownership stands")
                return@withLock
            }
            revokeReceiveOwnership()
        }

    /**
     * Publish engine ownership for a pipeline about to start, deciding on a
     * state read taken under [ownershipDecisionMutex] so that a deactivation
     * observed BEFORE this grant cannot be applied after it. Returns whether
     * ownership was granted.
     */
    private suspend fun grantReceiveOwnershipIfStillCommitted(): Boolean =
        ownershipDecisionMutex.withLock {
            if (!cutoverUiActive().first()) return@withLock false
            _cutoverActive.value = true
            true
        }

    /**
     * The last AUTHORITATIVE ownership observation of the persisted
     * [DashPayConfig.CUTOVER_STATE] — TRI-STATE, and the three states are not
     * interchangeable:
     *
     * - `true`  — observed: the ENGINE owns the key chain;
     * - `false` — observed: DASHJ owns it;
     * - `null`  — UNKNOWN: never observed yet, or the state could not be read.
     *
     * The distinction is the whole point. This is fed from
     * [cutoverOwnershipCommitted], which has no fail-open `catch`, precisely so
     * a failed read cannot be recorded as `false`: a `false` here is what
     * authorises [de.schildbach.wallet.WalletApplication.decideLiveReceiveAddress]
     * to serve the HELD dashj chain's frozen address, and "we could not read the
     * state" is not a licence to do that. The GATE's own feed ([cutoverUiActive])
     * keeps its fail-open `catch` for the pipeline, which must not START on a
     * state it could not read — the opposite failure direction, which is why the
     * two feeds are separate collectors over the same key.
     *
     * Deliberately NOT [_cutoverActive], which is the pipeline's flag and stays
     * false until the pipeline has bound.
     */
    @Volatile
    private var observedCutoverOwnership: Boolean? = null

    /**
     * Whether the cutover is COMMITTED — whether the ENGINE, not dashj, owns the
     * key chain — answered from authoritative state rather than from the
     * pipeline flag.
     *
     * [isCutoverActive] cannot answer this, and using it for the post-cutover
     * receive refusal was the SR-03 defect in another costume: on startup with a
     * persisted CUT_OVER the flag is false until the gated collector has bound
     * and published, so a receive or integration request landing in that window
     * got null from the SDK, passed the refusal, and fell through to the HELD
     * dashj wallet's frozen — already-paid — address.
     *
     * Resolution order:
     * - the pipeline flag when it is already true (the engine is demonstrably
     *   serving; nothing more authoritative is needed and it costs nothing);
     * - an OBSERVED `true` from [observedCutoverOwnership] — the startup window
     *   this exists for, where the persisted state says CUT_OVER and the
     *   pipeline has not published yet;
     * - otherwise a bounded blocking read of the persisted state;
     * - and FAIL CLOSED (owned) if even that cannot be resolved. Unknown
     *   ownership answered as "dashj" is how the frozen address gets served;
     *   answered as "engine" it costs a retry on a screen.
     *
     * ## Why a REMEMBERED `false` is not an answer
     *
     * Only the fail-CLOSED direction may be served from memory. A remembered
     * `false` is the one answer that authorises the dashj fallback, and it can
     * be out of date in exactly the way that matters: the service starts on
     * DUAL_RUNNING, observes `false`, the cutover then COMMITS, and the gate
     * collector has not been resumed yet. Short-circuiting on that `false`
     * returns "dashj owns the chain" for a wallet whose key chain the engine has
     * already taken over — a cold-cache receive read then falls through to the
     * held dashj chain's frozen address, which is SR-03 itself. So the
     * dashj-authorising answer always comes from the persisted state, and the
     * memory is only allowed to skip work in the direction that cannot cause it.
     * The read it costs is a DataStore hit served from memory after the first
     * one, on a path that is already blocking in the FFI.
     *
     * BLOCKS (a DataStore read) unless the engine's ownership is already
     * established — off-main callers only, which every caller of this already is.
     */
    @JvmOverloads
    fun cutoverOwnershipCommittedBlocking(timeoutMs: Long = OWNERSHIP_WAIT_MS): Boolean =
        cutoverOwnershipCommittedOrNullBlocking(timeoutMs) ?: true

    /**
     * [cutoverOwnershipCommittedBlocking] for a caller that can wait and ask again: null, not
     * "committed", when the persisted state cannot be read or is not resolved within
     * [timeoutMs]. BLOCKS likewise; off-main callers only.
     */
    @JvmOverloads
    fun cutoverOwnershipCommittedOrNullBlocking(timeoutMs: Long = OWNERSHIP_WAIT_MS): Boolean? {
        if (_cutoverActive.value) return true
        if (observedCutoverOwnership == true) return true
        return try {
            val resolved = runBlocking {
                withTimeoutOrNull(timeoutMs) { cutoverOwnershipCommitted().first() }
            }
            if (resolved == null) {
                log.warn("cutover ownership unresolved after {}ms; failing closed", timeoutMs)
            }
            resolved
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("the persisted cutover state could not be read; failing closed", t)
            null
        }
    }


    private val _sdkSpendableUtxoCount = MutableStateFlow<Int?>(null)

    /**
     * The SDK's live UNSPENT-output COUNT
     * ([CutoverUiSource.currentSpendableUtxoCount]), or null while the
     * cutover UI feed is inactive / the read is unavailable. Refreshed after
     * each native balance split read ([refreshSpendFigures]), so the count
     * follows the balance it is used with.
     */
    val sdkSpendableUtxoCount: StateFlow<Int?> = _sdkSpendableUtxoCount.asStateFlow()

    /**
     * Synchronous cutover overlay for
     * [de.schildbach.wallet.WalletApplication.spendableUtxoCount], or null
     * to keep the dashj value.
     *
     * ## Why this needed an overlay at all
     *
     * Unlike the balance, this count was never overlaid, so post-cutover it
     * reported the HELD dashj wallet's frozen UTXO set. Its only consumer is
     * the shielded max-fee reserve
     * ([de.schildbach.wallet.ui.shielded.assetLockMaxFeeReserve]), which
     * sizes the reserve at ~148 bytes per input: a stale count under-reserves
     * (the max-shield retry fails again) or over-reserves (the user cannot
     * shield their full balance).
     *
     * ## Why it does NOT hold a last-known value like the balance does
     *
     * The balance holds because a climbing mid-scan partial reads as FUND
     * LOSS to the user. This number is never displayed, so that reason does
     * not apply — but the mid-scan partial is still an UNDER-count, and
     * under-reserving is the failing direction (over-reserving merely leaves
     * a little more transparent, which the change output returns).
     *
     * So instead of holding a persisted last-known count (which would need a
     * new pref and could over-reserve indefinitely after a genuine
     * consolidation), the overlay simply does not engage until the SDK scan
     * has caught up — the SAME [_l1Synced] gate the balance hold uses. Until
     * then the dashj count passes through, which on an upgrade IS the real
     * pre-cutover count (a sound over-estimate) and on a fresh restore is 0
     * exactly as today, where there is nothing to shield anyway because the
     * shielded funding gate is closed for the whole of that window.
     */
    fun sdkSpendableUtxoCountOrNull(): Int? =
        _sdkSpendableUtxoCount.value?.takeIf { _l1Synced.value }

    /**
     * One cached engine address together with the binding GENERATION it was
     * read under. The generation is what makes the cache wallet-SAFE: an
     * address is only ever served, or published, while the binding it came from
     * is still the current one.
     */
    private data class ReceiveAddressSnapshot(val generation: Long, val address: String)

    /**
     * An engine address together with the binding GENERATION it was read under,
     * so a caller that cannot consume it immediately can re-validate the binding
     * at the last possible moment — see
     * [sdkUnadvertisedAddressLiveBlockingWithBinding].
     */
    data class BoundEngineAddress(val address: String, val generation: Long)

    /** Guards [receiveAddressGeneration], [activeWalletIdHex] and [cachedReceiveAddress]. */
    private val receiveAddressLock = Any()

    /**
     * Bumped on EVERY binding change — each bind and each unbind.
     *
     * It exists because the engine read is BLOCKING and cannot be cancelled: a
     * live read captures the wallet id, blocks in the FFI, and by the time it
     * returns the binding may be gone. Checking the active flag again on the way
     * out is not enough — that is still check-then-act, and it cannot tell a
     * surviving binding from a DIFFERENT one that activated in the meantime.
     * A monotonic generation can.
     */
    private var receiveAddressGeneration = 0L

    /** The cached engine address, stamped with the generation that produced it. */
    private var cachedReceiveAddress: ReceiveAddressSnapshot? = null

    /**
     * Whether the newest read this binding has ACCEPTED (the one that last moved
     * [lastPublishedReceiveTicket]) actually got an answer out of the engine.
     *
     * The cache alone cannot say that, and the difference is the whole contract
     * split between the two kinds of caller. A failed read deliberately HOLDS
     * the cache — the synchronous overlay ([sdkReceiveAddressOrNull]) must keep
     * serving the last engine address, because its only alternative is the held
     * dashj chain's frozen, possibly already-paid pointer. But a LIVE caller
     * asked for the engine's answer AS OF NOW, and it has somewhere safe to go
     * when there isn't one: [de.schildbach.wallet.WalletApplication
     * .decideLiveReceiveAddress] refuses the dashj fallback post-cutover and
     * raises [org.dash.wallet.common.services.ReceiveAddressUnavailableException],
     * which the Receive UI surfaces as a retry. Answering it from the hold made
     * that fail-closed handling unreachable: cache A, let a payment land on A,
     * let both the event refresh and the next live read fail, and the live read
     * still returned A — so the paid QR stayed on screen.
     *
     * It is written under the SAME ticket fence as the address, never beside it:
     * a success flag that an older completion could set after a newer read had
     * failed would re-authorise exactly the address the fence just rejected.
     */
    private var latestReceiveReadRevalidated = false

    /**
     * What a completed receive read answers: the address this binding has
     * ACCEPTED, and whether the newest accepted read REVALIDATED it against the
     * engine. See [latestReceiveReadRevalidated].
     */
    private data class ReceiveReadAnswer(val address: String?, val revalidated: Boolean)

    /**
     * Ticket stamped on each engine read AT THE READ, and the highest ticket
     * that has already published.
     *
     * The generation tells two wallet BINDINGS apart; it says nothing about the
     * order of two reads within ONE binding. Both the ticker/event refresh and a
     * live read can be in flight at once: a refresh can take address A, pause
     * before publishing, a live read can then publish the engine's newer B, and
     * the released refresh would overwrite B with the stale A — putting an
     * ALREADY-USED address back on the Receive screen until the next successful
     * refresh. A read may therefore publish only if no later read has published
     * first.
     *
     * WHERE the ticket is taken is as load-bearing as the fence itself: see
     * [receiveEngineReadLock].
     */
    private var receiveReadTicket = 0L
    private var lastPublishedReceiveTicket = 0L

    /**
     * Serializes ENGINE RECEIVE READS, so that ticket order IS snapshot order.
     *
     * The fence above orders publications by ticket, which is only sound if a
     * higher ticket means a NEWER engine snapshot. Allocating the ticket before
     * dispatching the read does not establish that, and the inversion it allows
     * is not theoretical: the refresh took its ticket and then suspended at
     * `withContext(Dispatchers.IO)` while its read was queued; a live read took
     * the NEXT ticket, read address A and published it; the engine then advanced
     * to B; and the queued refresh finally read — obtaining the NEWER B under
     * the OLDER ticket, which the fence then rejected. The already-used A stayed
     * in the cache and was handed back to the refresh's own caller. Plain thread
     * scheduling between the ticket and either FFI call does the same.
     *
     * So the stamp and the snapshot are taken together, under this lock: reads
     * queue here in the order they will read, and the ticket each one carries is
     * the position it actually read in. This costs no real concurrency — the
     * engine takes its wallet-manager WRITE lock for these reads, so they are
     * already serialized inside the FFI; what changes is only that the queue is
     * ordered where we can observe it.
     *
     * NOT [receiveAddressLock], and strictly OUTSIDE it: that lock guards the
     * binding state that an unbind/rollback must be able to take at once, and it
     * is never held across the FFI. The only permitted order is
     * [receiveEngineReadLock] → [receiveAddressLock], and the publication
     * ([completeReceiveRead]) happens after this lock has been released — which
     * is exactly why the ticket fence is still needed.
     */
    private val receiveEngineReadLock = Any()

    /**
     * Test barrier between an ordered engine read and its publication, no-op in
     * production.
     *
     * That window is real — the serializing lock above is released before
     * [completeReceiveRead] runs, which is the whole reason the ticket fence
     * exists — but it is sub-microsecond and unreachable from a test through any
     * other seam, because parking inside the fake FFI read now parks the lock
     * with it. Two regression tests pin behaviour that only happens inside it.
     */
    @VisibleForTesting
    internal var liveReceivePublishBarrier: () -> Unit = {}

    /**
     * [beginReceiveRead], but WAITING briefly for the binding when the cutover is
     * active and no wallet is bound yet.
     *
     * That window — cutover flag on, `awaitBoundWallet` not yet resolved — is the
     * dominant reason a live read comes back empty, and an empty answer sends the
     * caller to the held dashj chain's frozen address, i.e. straight back into
     * SR-03. Waiting is the honest response: the wallet genuinely has no address
     * it can safely advertise until the engine binds, and these accessors are
     * contractually off-main, so a short wait costs a spinner rather than a wrong
     * address. Pre-cutover it never waits, because dashj owns the chain and
     * answers immediately.
     */
    private fun beginReceiveReadAwaitingBinding(
        timeoutMs: Long = BINDING_WAIT_MS
    ): Pair<Long, String>? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        // Resolved ONCE per call (the blocking read below is a DataStore hit, not
        // something to repeat every poll); a rollback during the wait is not
        // missed, because it bumps the generation and the read is rejected on the
        // way out — it only costs the remainder of the wait.
        var cutoverOwned: Boolean? = null
        while (true) {
            beginReceiveRead()?.let { return it }
            // Not bound. Only worth waiting while the ENGINE owns the key chain;
            // otherwise dashj is the rightful owner and the caller should use it.
            // Asked of the COMMITTED ownership rather than [_cutoverActive]: on
            // startup with a persisted CUT_OVER the pipeline flag is still false,
            // and giving up there is exactly the window that drops the caller
            // onto the held dashj chain's frozen address.
            val owned = cutoverOwned ?: cutoverOwnershipCommittedBlocking().also { cutoverOwned = it }
            if (!owned) return null
            if (System.nanoTime() >= deadline) {
                log.warn("no SDK wallet bound after {}ms; the caller must fail closed", timeoutMs)
                return null
            }
            try {
                Thread.sleep(BINDING_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    /**
     * Take the BINDING — the wallet id and the generation it is current under —
     * or null when nothing is bound. Called before the blocking FFI read; the
     * lock is never held across it.
     *
     * Deliberately does NOT stamp the read's ticket. The ticket orders
     * SNAPSHOTS, and this runs an unbounded scheduling gap (and, for the
     * refresh, a `withContext` dispatch) before the snapshot is taken — see
     * [receiveEngineReadLock], which is where the stamp belongs.
     */
    private fun beginReceiveRead(): Pair<Long, String>? = synchronized(receiveAddressLock) {
        if (!_cutoverActive.value) return null
        val walletIdHex = activeWalletIdHex ?: return null
        Pair(receiveAddressGeneration, walletIdHex)
    }

    /**
     * Run [read] — one blocking engine address read — as the next one in line,
     * returning the ticket it read under together with its answer.
     *
     * The ticket is stamped INSIDE the serialized section, so the order of the
     * tickets is the order of the snapshots and [completeReceiveRead]'s fence
     * can rely on it. See [receiveEngineReadLock] for why nothing weaker works.
     */
    private fun readReceiveAddressOrdered(read: () -> String?): Pair<Long, String?> =
        synchronized(receiveEngineReadLock) {
            val ticket = synchronized(receiveAddressLock) { ++receiveReadTicket }
            Pair(ticket, read())
        }

    /**
     * Publish [address] for the read identified by [generation]/[ticket], and
     * return what that read should answer — together with whether that answer
     * is a REVALIDATION or merely the HOLD ([latestReceiveReadRevalidated]).
     *
     * Rejects two classes of stale result: a different BINDING (the wallet was
     * wiped or rolled back while we blocked) and an OUT-OF-ORDER publication
     * (a later read already published). Must be called under
     * [receiveAddressLock].
     */
    private fun completeReceiveRead(generation: Long, ticket: Long, address: String?): ReceiveReadAnswer {
        if (generation != receiveAddressGeneration) return ReceiveReadAnswer(null, revalidated = false)
        if (ticket > lastPublishedReceiveTicket) {
            // The fence advances for EVERY completed read, not only a successful
            // one, because what it records is COMPLETION ORDER — and a failed
            // read completes just as definitively as a successful one. Advancing
            // it on success alone left a cold-cache hole: read 1 takes A and
            // parks in the FFI, a payment lands on A, read 2 finds the engine
            // unavailable and publishes nothing, and read 1 then arrives and
            // publishes A — putting an address the chain has already paid on the
            // Receive screen, after a newer read had established that the engine
            // was no longer answering.
            lastPublishedReceiveTicket = ticket
            // Under the SAME fence as the address, and for the same reason: the
            // newest ACCEPTED read is the one that decides whether what the
            // cache holds has been revalidated, so an older completion arriving
            // after a newer FAILED read must not reinstate a success.
            latestReceiveReadRevalidated = address != null
            if (address != null) {
                cachedReceiveAddress = ReceiveAddressSnapshot(generation, address)
            }
            // A FAILED read still HOLDS whatever the cache has: clearing it would
            // send the synchronous overlay back to the frozen dashj address,
            // which is the defect. It simply does not get to publish — and it
            // marks the hold as UNREVALIDATED, so a live caller fails closed
            // instead of being answered from it.
        }
        // Answer from the CACHE, never from this read's own result. Rejecting an
        // out-of-order publication is only half the job: an older read that
        // handed its own stale address back to its caller would still put an
        // already-used address on the Receive screen, because
        // [de.schildbach.wallet.WalletApplication]'s live accessors return a
        // non-null result unchanged. After the gate the cache holds the newest
        // address this binding ACCEPTED, so every caller — including one whose
        // own read lost the ordering — gets that, and a rejected read with
        // nothing cached answers nothing rather than smuggling its own result
        // past the fence.
        val held = cachedReceiveAddress?.takeIf { it.generation == generation }?.address
        return ReceiveReadAnswer(held, revalidated = held != null && latestReceiveReadRevalidated)
    }

    /**
     * Bind the SDK wallet the receive-address reads answer for, invalidating
     * anything the previous binding cached or has in flight. Idempotent: a
     * re-bind to the SAME id (the tx pipeline re-announces it) does not bump the
     * generation, so it cannot needlessly discard a legitimate in-flight read.
     */
    private fun bindReceiveAddressWallet(walletIdHex: String) = synchronized(receiveAddressLock) {
        if (activeWalletIdHex == walletIdHex) return@synchronized
        activeWalletIdHex = walletIdHex
        receiveAddressGeneration++
        cachedReceiveAddress = null
        latestReceiveReadRevalidated = false
        lastPublishedReceiveTicket = receiveReadTicket
    }

    /**
     * Drop the binding: the cutover rolled back, or Reset Wallet wiped the
     * wallet in place (`WalletApplicationExt.clearDatabasesInner` →
     * `cutoverCoordinator.resetForWalletWipe()`, which deliberately does NOT
     * restart the process). Everything the old binding cached is discarded and
     * every read still in flight under it is invalidated by the bump.
     */
    private fun unbindReceiveAddressWallet() = synchronized(receiveAddressLock) {
        activeWalletIdHex = null
        receiveAddressGeneration++
        cachedReceiveAddress = null
        latestReceiveReadRevalidated = false
        // Every read issued so far is now stale; the generation already rejects
        // them, and this keeps the ticket floor consistent for the next binding.
        lastPublishedReceiveTicket = receiveReadTicket
    }

    /**
     * Synchronous, NON-BLOCKING cutover overlay for
     * [de.schildbach.wallet.WalletApplication.currentReceiveAddress] /
     * [de.schildbach.wallet.WalletApplication.freshReceiveAddress], or null to
     * keep the dashj address.
     *
     * ## Why an overlay was needed (SR-03 / D-003)
     *
     * Post-cutover the dashj wallet is HELD: it never sees a block, so its
     * receive key chain's "current" pointer stays wherever the restore left it —
     * index 0 on a fresh restore. The Receive screen therefore re-served the
     * very address the wallet had already been funded on, and `freshReceiveAddress()`
     * walked forward from the same index-0 base through the used range instead
     * of skipping it. That is a correctness defect (a payer sees a reused
     * address) and a privacy one (address reuse links payments).
     *
     * The engine's own pointer is derived from the SPV scan's used-set, so it
     * skips every address the chain has already paid. This overlay serves that.
     *
     * ## Why it serves the CACHE and not a live FFI read
     *
     * The FFI read takes the engine's wallet-manager WRITE lock, and this
     * accessor is reachable from the main thread (widgets, loaders, Java call
     * sites with no coroutine). The cache is refreshed by the very event that
     * can invalidate it, so its staleness window is the gap between an engine tx
     * event and the next line of [refreshNativeSplit] — sub-millisecond in
     * practice. Off-main callers that want the guarantee rather than the
     * practice use [sdkReceiveAddressLiveOrNull].
     *
     * ## Why the generation check is not optional
     *
     * WALLET ISOLATION. Reset Wallet clears the cutover state in-process, so
     * this service can outlive the wallet the cache was filled from. Serving a
     * stale entry to the NEXT wallet would put the erased wallet's address on
     * the Receive screen — [de.schildbach.wallet.WalletApplication] validates
     * the address's NETWORK, not which seed owns it, so nothing downstream would
     * catch it and payments would land somewhere the current wallet cannot
     * spend. The stamp makes that unrepresentable.
     *
     * ## Why there is no [_l1Synced] gate
     *
     * Unlike the UTXO count, holding back here has no safe direction: the dashj
     * fallback post-cutover is a KNOWN-WRONG address (index 0 of a restored,
     * frozen chain), not a sound over-estimate. A mid-scan engine answer can
     * still be an address the scan has not yet found a payment for, but it is
     * the engine's honest best answer and it converges as the scan advances —
     * strictly better than serving an address we can already see on chain.
     */
    fun sdkReceiveAddressOrNull(): String? = synchronized(receiveAddressLock) {
        cachedReceiveAddress?.takeIf { it.generation == receiveAddressGeneration }?.address
    }

    /**
     * LIVE engine read of the next unused receive address, bypassing the cache —
     * for callers that are already off the main thread and want the engine's
     * answer as of THIS instant (the Receive screen, the buy/sell integrations'
     * deposit address). NOT a self-transfer destination — those must never be
     * paid to an advertised address and draw from
     * [sdkUnadvertisedAddressLiveBlockingOrNull] instead. Publishes what it reads, so
     * the cache the synchronous [sdkReceiveAddressOrNull] serves is refreshed as
     * a side effect.
     *
     * BLOCKS on the FFI (it takes the engine's wallet-manager write lock), hence
     * [Dispatchers.IO].
     *
     * Null when the cutover is not active, or when the newest ACCEPTED read did
     * not reach the engine — warm cache or cold. The cache is still HELD on a
     * failure (that is what keeps the synchronous overlay off the frozen dashj
     * pointer, and `postCutover_failedEngineReadHoldsTheLastAddress` pins it),
     * but this caller asked for a LIVE answer and must not be handed the hold as
     * though it were one: [de.schildbach.wallet.WalletApplication
     * .decideLiveReceiveAddress] refuses the dashj fallback post-cutover and
     * raises
     * [org.dash.wallet.common.services.ReceiveAddressUnavailableException]
     * instead, which is the retry the Receive screen shows rather than leaving a
     * QR up that the chain may already have paid. See
     * [latestReceiveReadRevalidated]. It never returns a GUESSED address either:
     * every value it yields came from the engine.
     */
    suspend fun sdkReceiveAddressLiveOrNull(): String? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            sdkReceiveAddressLiveBlockingOrNull()
        }

    /**
     * The engine's next unused INTERNAL (change) address — a destination for the
     * user's OWN money that has never been advertised to anyone.
     *
     * ## Why this is separate from the receive address
     *
     * Post-cutover `fresh` and `current` receive addresses coincide (the engine
     * tracks USED, not ISSUED), so serving the unshield withdrawal from the
     * receive chain would pay it to the exact address the Receive screen is
     * advertising. A counterparty handed that QR who simply never pays it can
     * watch the address and learn the withdrawal and its amount — which is the
     * one thing shielding exists to prevent. The internal chain is never handed
     * out, so it restores the separation dashj had (advertised = an issued
     * current key, self-transfer = a newly issued key).
     *
     * ## Why it is not cached
     *
     * Unlike the receive address there is no screen to keep warm: every caller
     * consumes this immediately at spend time, so a cache would buy nothing.
     * NOT caching does not buy anything either: it does not keep two successive
     * self-transfers apart, because nothing is reserved and both therefore draw
     * the same next-unused address anyway (see the residual below). An earlier
     * version of this comment offered that separation as the reason not to
     * cache and was wrong.
     *
     * ## KNOWN RESIDUAL — this is NOT an isolation guarantee
     *
     * The address is taken with `next_change_address`, which returns the next
     * UNUSED internal address without issuing or reserving it, and that is the
     * SAME allocator the engine's own change selection draws from. So while an
     * internal address C stays unused, an ordinary payment and a self-transfer
     * can both select C — and the payment's RECIPIENT can see their change
     * output and link the later self-transfer to it. That is cross-operation
     * linkage, visible to a counterparty; an earlier version of this comment
     * claimed the only collision was between two of the user's own transfers and
     * was wrong.
     *
     * What this destination does buy is avoiding the EASIER attack: the engine's
     * receive chain would hand self-transfers the very address the Receive screen
     * is advertising, which anyone holding an unpaid QR can watch.
     *
     * ## How long the collision window actually is
     *
     * Longer than the build. The engine marks an internal address USED when it
     * OBSERVES the spending transaction on the network, not when a builder
     * picks it, so C stays drawable by the engine's own change selection until
     * the self-transfer has been broadcast AND seen. For the unshield that is
     * MINUTES rather than seconds, because the withdrawal runs through the
     * platform withdrawal queue. Two numbers, carrying very different weight:
     *
     * - MEASURED, ONE SAMPLE: 91 seconds from submit to the spending output
     *   being visible to a testnet `dashd` (first confirmation at 2 min 13 s).
     *   One unshield, on one emulator, against testnet, on this head — a
     *   single observation, not a distribution, so read it as the order of
     *   magnitude and nothing more. From the QA disposable-wallet device run
     *   of 2026-10-05, `pr1570-disposable-wallet-verification.md`.
     * - STATED UPPER BOUND: ~10 minutes. That is the app's own user-facing
     *   promise (the `ProvingOverlay` parameter KDoc in
     *   `ui/shielded/ShieldedTransferScreen.kt`, and the confirm sheet's "Up
     *   to 10 minutes to spend"), not a measurement of what the queue does.
     *   An earlier version of this comment quoted it as the window's actual
     *   length, which overstated it.
     *
     * Either figure leaves the window open long enough to matter, and the
     * overlay is dismissable — its Hide button leaves the spend running on
     * the app scope and hands the user back a working wallet, so sending an
     * ordinary payment mid-withdrawal is an expected thing to do, and an
     * ordinary payment is exactly the builder that can draw C. The other two
     * callers, the paper-wallet sweep
     * ([de.schildbach.wallet.ui.payments.SweepWalletFragment]) and the
     * post-upgrade CoinJoin combine ([CoinJoinFundsMigrationService]), broadcast
     * within seconds, so their windows are short. The unshield's is not.
     *
     * ## What the SDK would have to give us
     *
     * An allocation mechanism that competing change builders honour. The pinned
     * AAR does not expose one (`dashSdkVersion` in the root `build.gradle` —
     * `0.1.0-v42int27-SNAPSHOT` at the time of writing; re-read it rather than
     * trusting this number). Two things qualify that, both checked against the
     * pinned artifacts:
     *
     * - A change address can be PINNED, just not RESERVED.
     *   `CoreTransactionBuilder.setChangeAddress$sdk_release(String)` is
     *   present in the AAR's bytecode and bound through
     *   `WalletManagerNative.coreTxBuilderSetChangeAddress` to the exported FFI
     *   symbol `core_wallet_tx_builder_set_change_address`; [CoreSendAllNative]
     *   is the in-tree precedent for reaching an SDK-`internal` `$sdk_release`
     *   member from Java. But it only names a change output on ONE build — it
     *   does not take the address out of the pool, so a concurrent builder can
     *   still draw the same one. Whether a pinned address even wins over the
     *   pool draw is a Rust-side detail NOT verified here; read key-wallet's
     *   transaction builder before relying on it.
     * - Upstream already HAS the reservation primitive, on the RECEIVE side.
     *   Verified in key-wallet at `rust-dashcore@f3dc260`:
     *   `AddressState::{Available, Reserved { at }, Used }`
     *   (`address_pool.rs:222`), `AddressPool::next_unused_and_reserve` (`:649`),
     *   `release_reservation` (`:690`), `sweep_expired_reservations` (`:713`),
     *   and `next_unused` (`:580`) gates on `is_available()`, so it ALREADY
     *   skips `Reserved` — a reservation would compose with the engine's own
     *   change selection with no change to the selector. The receive-side trio
     *   is on `ManagedCoreFundsAccount` (`managed_core_funds_account.rs:1077`,
     *   `:1112`, `:1137`); there is NO change-side counterpart. That revision is
     *   not proven to be the one THIS AAR was built from, so confirm line
     *   numbers against the build revision before quoting them. What is verified
     *   against the pinned artifact is the gap: none of it is exported from
     *   `libdash_sdk_jni.so`. Its entire
     *   address-pool surface is read-only (`address_pool_get_*`,
     *   `managed_*_get_*_address_pool`) plus `core_wallet_next_change_address` /
     *   `core_wallet_next_receive_address` — no `*_and_reserve`, no release, no
     *   sweep, and no internal-chain (change) counterpart of the receive-side
     *   trio. (The `releaseReservation` that the SDK DOES expose reserves UTXOs
     *   for a pending spend, not addresses.)
     *
     * So closing this needs an upstream change — bridge the receive-side
     * reservation to FFI and give the internal chain its own — or a maintainer
     * decision to accept the residual. Filed upstream as dashpay/platform#5276;
     * this codebase currently takes the latter course deliberately, because the
     * alternatives are worse: the engine's RECEIVE chain is the advertised QR,
     * and the held dashj chain hands back an address the wallet has ALREADY been
     * paid on (that is SR-03, the defect this file exists to fix).
     *
     * Generation-validated exactly like [sdkReceiveAddressLiveBlockingOrNull]:
     * an answer produced for a binding that has since been wiped is discarded
     * rather than returned. BLOCKS on the FFI — off-main only.
     */
    fun sdkUnadvertisedAddressLiveBlockingOrNull(): String? =
        sdkUnadvertisedAddressLiveBlockingWithBinding()?.address

    /**
     * [sdkUnadvertisedAddressLiveBlockingOrNull] keeping the BINDING IDENTITY the
     * answer was produced under, for a caller that still has a decision to make
     * before it can use the address.
     *
     * [de.schildbach.wallet.WalletApplication.unadvertisedDestinationLive] is
     * that caller: it must also decide whether the engine owns the chain at all.
     * Validating the generation here and then reading ownership separately left a
     * gap wide enough for a Reset Wallet — wallet A's address validated, A wiped,
     * wallet B activated, ownership read as true, and B's self-transfer paid to
     * an address only the ERASED wallet can spend. The generation travels with
     * the address so that caller can re-check it ([receiveBindingStillCurrent])
     * after everything else it needs, as late as it possibly can.
     */
    fun sdkUnadvertisedAddressLiveBlockingWithBinding(): BoundEngineAddress? {
        // Takes the binding exactly like the receive reads, but no ticket and no
        // publication: there is no cache on this side, so the order of two of
        // these cannot matter and they need not queue behind one another.
        val (generation, walletIdHex) = beginReceiveReadAwaitingBinding() ?: return null
        val address = source.nextChangeAddressOrNull(walletIdHex)
        return synchronized(receiveAddressLock) {
            // The wallet was wiped or rolled back while we were blocked: this
            // address belongs to a wallet that is no longer current, and paying
            // our own funds to it would send them somewhere the CURRENT wallet
            // cannot spend. Answer nothing; the caller falls back to dashj.
            if (address == null || generation != receiveAddressGeneration) {
                null
            } else {
                BoundEngineAddress(address, generation)
            }
        }
    }

    /**
     * Whether [generation] is STILL the binding the engine is serving — i.e.
     * whether an address read under it may still be used.
     *
     * Both halves are required and both are read in one critical section: a
     * generation that is still current under a cutover that has since rolled
     * back belongs to dashj again, and a live cutover over a bumped generation
     * belongs to a DIFFERENT wallet.
     */
    fun receiveBindingStillCurrent(generation: Long): Boolean = synchronized(receiveAddressLock) {
        _cutoverActive.value && generation == receiveAddressGeneration
    }

    /**
     * [sdkReceiveAddressLiveOrNull] without the coroutine — the whole read is
     * synchronous (the FFI call needs no suspension), so the two Java accessors
     * it backs ([de.schildbach.wallet.WalletApplication.currentReceiveAddressLive]
     * and [de.schildbach.wallet.WalletApplication.freshReceiveAddressLive]),
     * which are contracted off-main already, can use it directly instead of
     * bridging into `runBlocking`.
     *
     * This is the ADVERTISED address — what a payer is given. A self-transfer
     * destination never comes from here; it draws from
     * [sdkUnadvertisedAddressLiveBlockingOrNull] instead.
     *
     * BLOCKS on the engine's wallet-manager write lock — off-main only.
     */
    fun sdkReceiveAddressLiveBlockingOrNull(): String? {
        // Capture the binding and its generation together, then read OUTSIDE the
        // lock — holding it across a blocking FFI call would make every
        // deactivation wait on the engine's wallet-manager lock.
        val (generation, walletIdHex) = beginReceiveReadAwaitingBinding() ?: return null
        // The ticket is stamped WITH the snapshot, not here: ordering that is
        // established before the read says nothing about which read saw the
        // newer engine state ([receiveEngineReadLock]).
        val (ticket, address) = readReceiveAddressOrdered {
            source.nextReceiveAddressOrNull(walletIdHex)
        }
        liveReceivePublishBarrier()
        // A failed read leaves the last known value in place rather than clearing
        // it (an empty cache sends the synchronous overlay back to the frozen
        // dashj address); a stale binding or an out-of-order result is rejected —
        // see [completeReceiveRead].
        //
        // But the HOLD is for the overlay, not for this caller: a live read that
        // could not be revalidated answers NOTHING, so
        // [de.schildbach.wallet.WalletApplication.decideLiveReceiveAddress]
        // reaches its unavailable path instead of accepting a held address as a
        // successful revalidation ([latestReceiveReadRevalidated]).
        return synchronized(receiveAddressLock) {
            val answer = completeReceiveRead(generation, ticket, address)
            answer.address?.takeIf { answer.revalidated }
        }
    }

    /**
     * Whether the SDK's L1 scan has caught up. Mirrors EXACTLY the predicate
     * behind the home header's blinking "Syncing balance" label
     * ([de.schildbach.wallet.service.sdkL1ScanCaughtUp], which the label and
     * this hold now BOTH read) so the label and the displayed figure
     * flip in the same instant — a "Syncing balance" label over a live,
     * climbing figure (or a settled figure with the label still blinking)
     * would be worse than either state alone.
     */
    private val _l1Synced = MutableStateFlow(false)

    /**
     * Latest [pipelineLagging] reading. Read ONLY by the durable-seed
     * decision in [updateSdkBalance]; the display hold ([overlayTotalBalance])
     * and [_l1Synced] deliberately ignore it — see [pipelineLagging].
     */
    private val _pipelineLagging = MutableStateFlow(false)

    /**
     * The last figure actually written to [WalletUIConfig.LAST_TOTAL_BALANCE]
     * this session, so the seed write can be logged ONCE per distinct value —
     * the publication line is change-gated on the displayed figure and the
     * ticker re-persists silently, so without this the write is invisible.
     */
    private var lastPersistedDuffs: Long? = null

    /**
     * The LAST KNOWN total balance ([WalletUIConfig.LAST_TOTAL_BALANCE], the
     * same fast-startup seed the dashj
     * [WalletBalanceObserver][de.schildbach.wallet.transactions.WalletBalanceObserver]
     * maintains), read at pipeline start — before any SDK figure is
     * published — or null when the key has never been written (first ever
     * run). This is what the header shows while the from-scratch
     * compact-filter scan is still running; see [overlayTotalBalance].
     *
     * It then FOLLOWS every figure [updateSdkBalance] persists to that key.
     * The engine also reads as not synced whenever it is stopped and
     * restarted in a running process, and the header falls back to this value
     * each time — so left at the launch read it showed the pre-send balance
     * again after a send or a shield (12.0.1-beta field report: a wallet
     * shielded down to 781 duffs showed its launch 11.03225474 DASH at every
     * engine stop). Only a figure that passed the persist conditions gets
     * here, so a mid-scan partial still cannot replace it.
     */
    private val _lastKnownTotalBalance = MutableStateFlow<Coin?>(null)

    /**
     * Known-unresolved DashPay contact account builds ([deferredContactBuildCount])
     * plus how many consecutive refreshes have observed that same count,
     * refreshed on the balance cadence. count 0 means "provably none queued";
     * an unknown/failed read leaves the previous observation rather than
     * claiming zero. The unchanged-read streak is what lets
     * [deferredBuildsSettled] tell a PERMANENTLY STUCK queue (count pinned,
     * never drains) from an actively draining one (count moving); the drain
     * state read with it ([accountBuildDrainState]) tells both from a queue
     * that cannot move yet.
     */
    private val _deferredContactBuilds = MutableStateFlow(DeferredBuildObservation())

    /**
     * The cutover-aware total-balance feed:
     * [de.schildbach.wallet.WalletApplication.observeTotalBalance] wraps
     * its dashj [WalletBalanceObserver][de.schildbach.wallet.transactions.WalletBalanceObserver]
     * flow with this. Pre-cutover the SDK side is permanently null, so
     * dashj values pass through unchanged (flags-off regression safety);
     * post-cutover the SDK balance wins as soon as it exists.
     *
     * ## Mid-scan: the LAST KNOWN figure, not the climbing partial
     *
     * On this build every wallet — UPGRADES included — cuts over on first
     * launch, and the SDK then does a from-scratch compact-filter scan
     * (5-20 min). Publishing the live SDK figure through that window makes
     * the header start near zero and climb, which on an upgrade reads as
     * FUND LOSS. So while [_l1Synced] is false the header holds the
     * last-known figure and the blinking "Syncing balance" label carries the
     * "this is not live yet" meaning; the live SDK figure takes over the
     * moment the scan catches up.
     *
     * Two deliberate fallbacks to the live figure:
     * - no last-known value at all (first ever run — nothing to hold), and
     * - a non-positive last-known value (a wallet that was empty last launch
     *   has no balance to "lose", and holding 0 over freshly-discovered
     *   funds would be the one case where the hold is the alarming state).
     */
    @JvmOverloads
    fun overlayTotalBalance(dashjBalance: Flow<Coin>, feed: String = "total"): Flow<Coin> =
        combine(
            _sdkTotalBalance,
            _l1Synced,
            _lastKnownTotalBalance,
            dashjBalance
        ) { sdk, synced, lastKnown, dashj -> overlayBalanceChoice(sdk, synced, lastKnown, dashj) }
            .distinctUntilChanged()
            // What the header actually SHOWS, and why. The published/persisted lines
            // record what the SDK computed, not which of the three figures the overlay
            // put on screen, so a field report could not show what the user saw (field
            // report, 2026-10-04: a balance compared against another wallet, with no way
            // to tell a live SDK figure from a held seed or the dashj diagnostic's).
            // Logs on a change of value or source only; each subscriber logs its own.
            .onEach { (value, source) ->
                log.info("displayed balance ({}): {} duffs from {}", feed, value.value, source.logName)
            }
            .map { it.first }

    /**
     * The cutover-aware MAX-SENDABLE feed for the send screen
     * ([de.schildbach.wallet.WalletApplication.observeMaxOutputBalance]).
     * Pre-cutover both SDK sides are permanently null, so the dashj
     * max-output value passes through unchanged (byte-identical).
     * Post-cutover the account-aware max-sendable figure wins — the
     * wallet-wide total counts CoinJoin funds the pooled `ALL_SPENDABLE`
     * drain deliberately excludes, so the total would overstate the true
     * Max whenever mixed funds exist — with the wallet-wide total as the
     * fallback whenever the account-level snapshot is unavailable (never
     * a frozen dashj 0).
     */
    fun overlayMaxSendableBalance(dashjBalance: Flow<Coin>): Flow<Coin> =
        combine(_sdkMaxSendable, _sdkTotalBalance, dashjBalance) { maxSendable, total, dashj ->
            maxSendable ?: total ?: dashj
        }

    /**
     * The UI cutover gate: persisted [DashPayConfig.CUTOVER_STATE] mapped
     * through the SAME predicate as [SdkL1SendService.cutoverCommitted]
     * (`!dashjEngineMayStart`), observed reactively. Fails closed (dashj)
     * on any read error.
     */
    internal fun cutoverUiActive(): Flow<Boolean> =
        cutoverOwnershipCommitted()
            .catch { e ->
                log.warn("failed to read the cutover state; UI stays on dashj", e)
                emit(false)
            }

    /**
     * [cutoverUiActive] WITHOUT the fail-open catch.
     *
     * The two consumers need opposite failure directions. The pipeline GATE must
     * not start the SDK on a state it could not read, so it treats an error as
     * "dashj". The receive refusal ([cutoverOwnershipCommittedBlocking]) must not
     * report "dashj owns the chain" on a state it could not read, because that
     * answer serves the held chain's frozen address. So the error reaches that
     * caller, which fails closed on it.
     *
     * ## Why [DashPayConfig.observePreservingErrors] and not `observe`
     *
     * `observe` is served from [org.dash.wallet.common.data.BaseConfig.data],
     * which CATCHES IOException and emits `emptyPreferences()`. An unreadable
     * preferences file therefore arrived here as a MISSING key, which
     * [CutoverState.fromStored] maps to DUAL_RUNNING, which this maps to
     * `false` — "dashj owns the key chain". That is the one answer that
     * authorises [de.schildbach.wallet.WalletApplication.decideLiveReceiveAddress]
     * to serve the held dashj chain's frozen, possibly already-funded address,
     * and it was being produced by a read that never succeeded: on a cold start
     * with CUT_OVER persisted, no binding and nothing remembered,
     * [cutoverOwnershipCommittedBlocking] accepted that `false` and its
     * fail-closed handler was never reached. The error-preserving read keeps a
     * genuinely ABSENT key (`null` → DUAL_RUNNING, a real answer) apart from a
     * FAILED one (a throw), so only the former can authorise dashj.
     */
    private fun cutoverOwnershipCommitted(): Flow<Boolean> =
        dashPayConfig.observePreservingErrors(DashPayConfig.CUTOVER_STATE)
            .map { stored -> !dashjEngineMayStart(CutoverState.fromStored(stored)) }

    /**
     * [cutoverUiActive] as the INDEPENDENT DEACTIVATION collector subscribes to
     * it, and as nothing else does.
     *
     * A named subscription, not a wrapper for its own sake. [start] opens THREE
     * subscriptions to the one [DashPayConfig.CUTOVER_STATE] key — this one, the
     * ownership feed and [cutoverPipelineGateFeed] — and they behave very
     * differently: this one can never be parked, the gated one can be parked for
     * the whole of an uncancellable FFI read. A test that wants to stage a late
     * deactivation, or a reset the pipeline gate never sees, has to hand a
     * different feed to ONE of them. Without a name, the only thing telling them
     * apart at the config seam is the order they happen to subscribe in, so
     * reordering these launches silently re-pointed such a test at the wrong
     * collector and it went on passing while covering nothing (it did).
     *
     * So: keep these three frames on the stack, and keep the names. They are
     * the seam the tests route by, and
     * `CutoverUiDataServiceTest.RoutedCutoverConfig.assertWired` fails loudly if
     * one of them stops arriving.
     */
    private fun cutoverDeactivationFeed(): Flow<Boolean> = cutoverUiActive()

    /**
     * [cutoverOwnershipCommitted] as the OWNERSHIP FEED subscribes to it, as
     * distinct from the authoritative point read
     * [cutoverOwnershipCommittedBlocking] performs over the same flow.
     * See [cutoverDeactivationFeed] for why this subscription has a name.
     */
    private fun cutoverOwnershipFeed(): Flow<Boolean> = cutoverOwnershipCommitted()

    /**
     * [cutoverUiActive] as the GATED PIPELINE collector subscribes to it,
     * deduplicated (the restart on [stopGeneration] is combined in by [start]).
     * See [cutoverDeactivationFeed] for why this subscription has a name.
     */
    private fun cutoverPipelineGateFeed(): Flow<Boolean> =
        cutoverUiActive().distinctUntilChanged()

    /**
     * Idempotent once-per-process start (call site:
     * [de.schildbach.wallet.service.platform.PlatformSynchronizationService]'s
     * SDK-engine kick, alongside [L1ShadowSyncService.startIfEnabled]).
     * Everything after the gate is contained — a pipeline failure logs,
     * clears the balance override and leaves dashj-fed UI in place.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        // OWNERSHIP first, in its OWN collector. `collectLatest` below cancels
        // the previous pipeline run and JOINS it before running the replacement
        // action, and `refreshNativeSplit` blocks in an uncancellable FFI read —
        // so a parked read delays that replacement arbitrarily. Invalidating the
        // binding from inside it therefore left the retired wallet's address
        // authorized for the whole of that window: the cache still matched its
        // generation and live reads still passed the active gate.
        //
        // This collector depends on nothing that can be parked, so a rollback or
        // an in-place wallet wipe revokes ownership at once. The generation bump
        // is what invalidates the reads already in flight.
        //
        // DEACTIVATION ONLY. Activation stays with the gated collector below,
        // which publishes [_cutoverActive] = true only once the wipe fence and
        // the stale-wiped-wallet hold have cleared: a `true` that outran those
        // would advertise SDK ownership while no pipeline is running, and the
        // wipe's whole point is that nothing answers for the wiped wallet. The
        // asymmetry is deliberate — revoking early is always safe, granting
        // early is not.
        //
        // Revoking LATE is not safe either, and nothing here orders this
        // collector against the gated one, so the revocation is applied through
        // [revokeReceiveOwnershipIfStillDashjOwned] — which decides under
        // [ownershipDecisionMutex] and so cannot undo a newer activation.
        //
        // DEDUPLICATED ON THE OWNERSHIP THIS SERVICE HAS APPLIED, never on the
        // emitted Boolean. A `distinctUntilChanged` here recorded the value
        // DELIVERED, which is not the decision APPLIED: an initial `false` can
        // be delivered after CUT_OVER has committed, the authoritative reread
        // then correctly leaves ownership standing — and the dedupe state is
        // nonetheless `false`. If the intervening `true` is conflated away while
        // this collector is descheduled (the preferences feed conflates, and
        // re-delivers equal values, which is the only reason a dedupe was
        // wanted at all), the NEXT `false` — a genuine rollback — is suppressed
        // as a repeat, and nothing revokes eagerly. The gated collector sees it,
        // but must join a pipeline parked in an uncancellable FFI read first,
        // and until it does the retired generation and its cached address stay
        // authorized. [ownershipDecisionMutex] does not help: it orders a grant
        // against a revocation that RUNS, not against one that was deduped away.
        //
        // The applied state cannot drift from itself, and it is also a STRICTER
        // filter than the Boolean edge in the steady state: while ownership is
        // revoked the feed emits `false` and there is nothing to revoke, and
        // while it is granted the feed emits `true`, which this collector
        // ignores — so the authoritative reread runs only for a `false` that
        // could actually change something.
        //
        // That filter lives INSIDE [revokeReceiveOwnershipIfStillDashjOwned],
        // under [ownershipDecisionMutex], and EVERY `false` is handed to it.
        // Filtering here, outside the mutex, reintroduced the same class of bug
        // one level down: ownership a grant is in the middle of applying — it
        // has read CUT_OVER but not yet published [_cutoverActive] — reads as
        // "nothing applied", so a rollback committing in that window was
        // discarded rather than waited out, and the grant then published and
        // bound with nothing left to revoke it eagerly. The decision to no-op
        // belongs where the decision to grant is serialized.
        scope.launch {
            cutoverDeactivationFeed()
                .collect { active ->
                    if (!active) revokeReceiveOwnershipIfStillDashjOwned()
                }
        }
        // The ownership FEED, deliberately a separate collector over the same
        // key. It reads [cutoverOwnershipCommitted] — the gate's flow WITHOUT the
        // fail-open `catch` — because the two consumers need opposite failure
        // directions, and sharing one feed gave the receive refusal the gate's:
        // a state that could not be read arrived here as `false`, i.e. "dashj
        // owns the key chain", which is the one answer that authorises serving
        // the held dashj chain's frozen address. An unreadable state is recorded
        // as UNKNOWN instead, and [cutoverOwnershipCommittedBlocking] then
        // resolves it authoritatively (and fails closed if it cannot).
        scope.launch {
            cutoverOwnershipFeed()
                .catch { e ->
                    if (e is CancellationException) throw e
                    log.warn("the cutover state feed failed; ownership is UNKNOWN, not dashj", e)
                    observedCutoverOwnership = null
                }
                .collect { owned -> observedCutoverOwnership = owned }
        }
        scope.launch {
            // [stopGeneration] re-runs the block after a wipe stop even when the
            // gate itself never changes: DataStore emissions conflate, so the
            // wipe's DUAL_RUNNING can be skipped if the next wallet's CUT_OVER
            // lands first — and a distinct-only gate would then never restart.
            combine(cutoverPipelineGateFeed(), stopGeneration) { active, _ -> active }
                .collectLatest { active ->
                    if (!active) {
                        revokeReceiveOwnership()
                        resetForInactivePipeline()
                        return@collectLatest
                    }
                    coroutineScope {
                        while (true) {
                            // Registered under [pipelineMutex] so [stopForWalletWipe]
                            // either cancels this job or runs first — and then the
                            // wipe fence (or the persisted reset) keeps it stopped.
                            var heldForBindPass: Long? = null
                            val job = pipelineMutex.withLock {
                                if (wipeFenced) return@withLock null
                                heldForBindPass = staleWipedWalletHold()
                                if (heldForBindPass != null) return@withLock null
                                // The fresh-state check AND the grant, under
                                // [ownershipDecisionMutex]: a `false` the
                                // deactivation collector observed before this
                                // read must not be applied after it.
                                if (!grantReceiveOwnershipIfStillCommitted()) return@withLock null
                                launch {
                                    log.info("cutover committed — serving home-screen data from the SDK")
                                    try {
                                        runPipelines()
                                    } catch (t: Throwable) {
                                        if (t is CancellationException) throw t
                                        log.error("cutover UI pipelines failed; balance override cleared", t)
                                        clearSdkBalanceOverrides()
                                        unbindReceiveAddressWallet()
                                    }
                                }.also { pipelineJob = it }
                            }
                            if (job != null) {
                                job.join()
                                return@coroutineScope
                            }
                            revokeReceiveOwnership()
                            // Mid-wipe: [resumeAfterWalletWipe] re-runs this block.
                            if (wipeFenced) return@coroutineScope
                            val passes = heldForBindPass
                            if (passes != null) {
                                // The wiped wallet is still loaded: wait for the next
                                // one's bind, driving the bind retry as [awaitBoundWallet] does.
                                while (walletBindConfirmations.value <= passes) {
                                    try {
                                        retryBind()
                                    } catch (t: Throwable) {
                                        if (t is CancellationException) throw t
                                        // Same belt as [awaitBoundWallet]: a throw here would end
                                        // the once-per-process gate collector for good.
                                        log.warn("bind retry consultation failed; the post-wipe hold continues", t)
                                    }
                                    withTimeoutOrNull(walletBindRetryMs) {
                                        walletBindConfirmations.first { it > passes }
                                    }
                                }
                                continue
                            }
                            // Stopped by a wipe, and the gate has not caught up:
                            // wait on a fresh read for the next wallet's commit.
                            cutoverUiActive().firstOrNull { it } ?: return@coroutineScope
                        }
                    }
                }
        }
    }

    /**
     * Stop the SDK pipelines for a wallet wipe and WAIT until they are gone.
     *
     * The gate alone is not enough: [CutoverCoordinator.resetForWalletWipe]
     * only persists DUAL_RUNNING, and [start]'s collectLatest cancels
     * [runPipelines] whenever that DataStore emission arrives — nothing
     * waits for it. A reconcile walk or change-feed pass still holding the
     * wiped wallet's pages could then write them into tx_display_cache /
     * tx_group_cache AFTER the wipe cleared them. Returning from here means
     * no pipeline coroutine is left to write, and no deferred coins-received
     * push for the wiped wallet is left to fire ([clearWipedWalletTxState]).
     *
     * The pipeline stays stopped until [resumeAfterWalletWipe] — which the
     * wipe calls once the caches are cleared, whether or not the cutover
     * reset persisted. After that the gate re-reads the persisted state:
     * DUAL_RUNNING (the reset landed) waits for the next wallet's commit;
     * CUT_OVER (the reset failed, so no commit will ever change the value)
     * restarts at once, for whichever wallet binds next.
     */
    suspend fun stopForWalletWipe() {
        pipelineMutex.withLock {
            synchronized(wipeFenceLock) { wipeFenced = true }
            pipelineJob?.cancelAndJoin()
            pipelineJob = null
            resetForInactivePipeline()
            clearWipedWalletTxState()
            stopGeneration.update { it + 1 }
        }
        log.info("SDK UI pipelines stopped for the wallet wipe")
    }

    /**
     * Stop only the balance writer for a wallet wipe, and wait for it. Reset
     * Wallet calls this BEFORE it clears wallet_ui: a balance waiting behind a
     * slow save would otherwise be written after the clear and shown by the
     * next wallet.
     *
     * It does not wait for the rest of the pipeline, which can sit in a
     * blocking engine read; [stopForWalletWipe] still stops and joins all of
     * it later. It raises the same fence, so no pipeline started from here on
     * gets a writer. [resumeAfterWalletWipe] lifts it, and the pipeline it
     * restarts has a new one.
     */
    suspend fun stopBalanceSavesForWalletWipe() {
        val writer = synchronized(wipeFenceLock) {
            wipeFenced = true
            balanceSaveJob.also { balanceSaveJob = null }
        }
        writer?.cancelAndJoin()
        log.info("SDK balance saves stopped for the wallet wipe")
    }

    /**
     * Lift [stopForWalletWipe]'s fence and re-arm the gate. Non-suspending so
     * the wipe can call it from a `finally`: a wipe that fails or is cancelled
     * after the stop must not leave the pipeline dead for the next wallet.
     */
    fun resumeAfterWalletWipe() {
        confirmationsAtWipe = walletBindConfirmations.value
        synchronized(wipeFenceLock) { wipeFenced = false }
        stopGeneration.update { it + 1 }
        log.info("SDK UI pipelines re-armed after the wallet wipe")
    }

    /** Bumped by the wipe stop/resume so [start]'s gate re-evaluates. */
    private val stopGeneration = MutableStateFlow(0)

    /**
     * Set by [stopForWalletWipe] until [resumeAfterWalletWipe]: no relaunch,
     * and no [requestFullReconcile] latch, mid-wipe. Written under
     * [wipeFenceLock]; volatile for the gate's lock-free reads.
     */
    @Volatile
    private var wipeFenced = false

    /** Makes [requestFullReconcile]'s fence check and latch atomic against the wipe stop. */
    private val wipeFenceLock = Any()

    /** The running pipeline's balance writer ([balancePipeline]). Guarded by [wipeFenceLock]. */
    private var balanceSaveJob: Job? = null

    /**
     * [walletBindConfirmations] when the last wipe resumed, until the gate has
     * checked for a wallet that wipe failed to remove. Null = nothing to check.
     */
    @Volatile
    private var confirmationsAtWipe: Long? = null

    /**
     * The double failure: the cutover reset AND the SDK wallet clear
     * ([L1ShadowSyncService.clearForWalletWipe], which contains its own
     * failures) both failed, so the resumed pipeline would find the WIPED
     * wallet still loaded and re-write its rows into the caches just cleared.
     * No next wallet can exist before the wipe finishes, so any wallet the SDK
     * still reports here is the wiped one. Returns the confirmation count to
     * wait past, or null to proceed.
     *
     * The wait ends with a bind confirmed against the NEXT app wallet — not
     * just any pass: a clear that failed early also skipped the binder latch
     * reset, so a pass before the next wallet exists would still report the
     * wiped wallet bound. A different seed fails the fingerprint check, so its
     * confirmation comes from a full rebind that prunes the orphan (or leaves
     * two loaded, which [awaitBoundWallet] never binds); the same seed
     * re-derives the same id, whose rows then genuinely belong to it.
     * Caller holds [pipelineMutex].
     */
    private suspend fun staleWipedWalletHold(): Long? {
        val passes = confirmationsAtWipe ?: return null
        if (walletBindConfirmations.value > passes) {
            confirmationsAtWipe = null
            return null
        }
        val stale = try {
            source.boundWalletIdOrNull()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("post-wipe SDK wallet check failed; holding the pipeline for the next bind", t)
            return passes
        }
        if (stale == null) {
            confirmationsAtWipe = null
            return null
        }
        log.warn(
            "SDK wallet {}… survived the wallet wipe; the UI pipeline waits for the next " +
                "wallet's bind instead of re-writing its rows into the cleared caches",
            stale.take(8)
        )
        return passes
    }

    /**
     * Everything a stopped pipeline must not leave behind: the SDK overrides
     * for dashj-fed UI, a [fullReconcilePending] walk — it belongs to the
     * wallet whose pipeline just stopped (a wipe resets the cutover state) —
     * and the engine receive address together with the wallet it was read from.
     */
    private fun resetForInactivePipeline() {
        fullReconcilePending.set(false)
        clearSdkBalanceOverrides()
        // A rollback puts dashj back in charge of the key chain, so the engine
        // address must stop being served — and the bound id must go with it, or
        // a live read could still answer from the wallet the rollback, or
        // [stopForWalletWipe], just abandoned. The generation bump invalidates
        // the reads already parked in the FFI under the old binding.
        //
        // On the ROLLBACK path [start]'s eager ownership collector has normally
        // revoked already and this is a redundant second bump (harmless: the
        // generation only has to DIFFER). It is kept because [stopForWalletWipe]
        // reaches here too, and that path must not depend on the gate: the wipe
        // calls it right after `resetForWalletWipe()`, before the DataStore
        // emission is guaranteed to have arrived — and when the cutover reset
        // FAILED the state stays CUT_OVER, so the eager collector never fires
        // at all. This is the deterministic revocation for the wiped wallet.
        unbindReceiveAddressWallet()
    }

    /**
     * The wiped wallet's per-txid state, which must not carry over to the next
     * wallet: its deferred coins-received pushes ([pendingNotifyJobs] run on
     * the service [scope], outside [pipelineJob], so the join alone leaves
     * them armed to fire after the wipe), and the dedup/classification maps
     * keyed by its txids (nets and directions are THIS wallet's view of a tx).
     * Those are only touched from [txPipeline]'s sequential collector, so this
     * is safe only once [pipelineJob] has been joined (caller holds
     * [pipelineMutex] after the join). The jobs are joined, not just
     * cancelled: one already past its grace and inside [notifyCoinsReceived]
     * finishes that call before the wipe proceeds.
     */
    private suspend fun clearWipedWalletTxState() {
        val jobs = pendingNotifyJobs.values.toList()
        jobs.forEach { it.cancel() }
        jobs.joinAll()
        pendingNotifyJobs.clear()
        notifiedTxIds.clear()
        noNetWarnedTxids.clear()
        terminalResolvedTxids.clear()
        seenEventDirections.clear()
        seenEventFees.clear()
        engineNetByTxid.clear()
        provenSelfTransferTxids.clear()
    }

    private fun clearSdkBalanceOverrides() {
        _sdkTotalBalance.value = null
        _sdkConfirmedBalance.value = null
        _sdkMaxSendable.value = null
        _sdkSpendableUtxoCount.value = null
    }

    /** Guards [pipelineJob]'s start-vs-[stopForWalletWipe] handoff. */
    private val pipelineMutex = Mutex()

    /**
     * The [runPipelines] job the gate last launched (possibly already
     * finished — cancelling a completed job is a no-op).
     */
    @Volatile
    private var pipelineJob: Job? = null

    private suspend fun runPipelines() = coroutineScope {
        val walletIdHex = awaitBoundWallet()
        // Bind the id here rather than only in [txPipeline]: the receive-address
        // live read ([sdkReceiveAddressLiveOrNull]) is reachable from the UI the
        // moment the cutover is active, i.e. potentially before the tx pipeline's
        // first line runs. Same value, published sooner.
        bindReceiveAddressWallet(walletIdHex)
        // Observability: the instant-receive tap is gated on
        // USE_KOTLIN_SDK_L1_SHADOW ([L1ShadowSyncService.startIfEnabled])
        // while THIS service gates on CUTOVER_STATE. A committed cutover
        // with the shadow flag off (or the shadow not yet started — a
        // startup race makes this a best-effort hint, not a hard error)
        // silently degrades receives to block cadence; say so once.
        if (!isTxFeedTapActive() && tapGapWarned.compareAndSet(false, true)) {
            log.warn(
                "cutover UI active but the engine wallet-event tap is not running " +
                    "(USE_KOTLIN_SDK_L1_SHADOW off, or L1ShadowSyncService not started) — " +
                    "instant receives degrade to the Room-snapshot/block cadence"
            )
        }
        // FIRST: the scan-caught-up gate the balance publication depends on,
        // so [balancePipeline]'s very first read already sees the right value.
        launch {
            l1Synced
                .distinctUntilChanged()
                .catch { e -> log.error("SDK L1 sync-state feed failed; balance stays held", e) }
                .collect { synced ->
                    _l1Synced.value = synced
                    // EDGE LOG. The publication line below only prints when the
                    // balance VALUE changes, so a wallet whose figure settled
                    // before the scan caught up flips to synced with no line at
                    // all — twice on 2026-09-21 the display decision had to be
                    // inferred rather than read. One line per flip, regardless.
                    log.info(
                        "SDK L1 display predicate -> l1Synced={} | published={} duffs pipelineLagging={} " +
                            "lastKnown={} (the header's 'Syncing balance' label and the balance hold " +
                            "both follow this)",
                        synced, _sdkTotalBalance.value?.value ?: "none", _pipelineLagging.value,
                        _lastKnownTotalBalance.value?.value ?: "none"
                    )
                }
        }
        launch {
            pipelineLagging
                .distinctUntilChanged()
                // Fail SAFE for the seed: a dead feed reads as lagging, so the
                // durable figure is withheld rather than persisted blind.
                .catch { e ->
                    log.error("SDK pipeline-lag feed failed; the launch seed stays unpersisted", e)
                    emit(true)
                }
                .collect { lagging ->
                    _pipelineLagging.value = lagging
                    log.info(
                        "SDK L1 block pipeline -> lagging={} (gates the durable seed only; l1Synced={})",
                        lagging, _l1Synced.value
                    )
                }
        }
        launch { balancePipeline(walletIdHex) }
        launch { txPipeline(walletIdHex) }
    }

    /**
     * The SDK bind (SdkWalletBinder) can lag app start — poll until bound.
     * [CutoverUiSource.boundWalletIdOrNull] is `singleOrNull()` over the loaded
     * wallets, so it is ALSO null while more than one wallet is loaded (the
     * post-reset/restore orphan window, until the binder's orphan prune runs) —
     * that state used to park the ENTIRE cutover UI pipeline with zero log
     * output; now it says so once a minute.
     *
     * MO-995: each poll also CONSULTS the bind retry machinery ([retryBind])
     * — this loop runs exactly while the cutover holds dashj but no SDK
     * wallet is bound, which is the stranded no-engine state a single failed
     * (keystore-denied) bind pass used to leave behind forever. The retry
     * service applies its own capped backoff, so the 5 s poll cadence never
     * hammers the keystore.
     */
    private suspend fun awaitBoundWallet(): String {
        var attempts = 0
        while (true) {
            val id = try {
                source.boundWalletIdOrNull()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("SDK wallet lookup failed; retrying in {}ms", walletBindRetryMs, t)
                null
            }
            if (id != null) return id
            try {
                retryBind()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Belt over the retry service's own never-throws contract:
                // this wait loop must survive anything the retry does.
                log.warn("bind retry consultation failed; the wait loop continues", t)
            }
            if (attempts++ % 12 == 0) {
                log.warn(
                    "cutover UI pipelines waiting for a SINGLE bound SDK wallet (none, or more than " +
                        "one loaded — post-reset orphan not pruned yet, or a failed bind pending " +
                        "retry?); retrying every {}ms",
                    walletBindRetryMs
                )
            }
            delay(walletBindRetryMs)
        }
    }

    private suspend fun balancePipeline(walletIdHex: String) = coroutineScope {
        // Read the LAST KNOWN balance BEFORE the first SDK figure is published:
        // it is what the header shows for the whole mid-scan window (see
        // [overlayTotalBalance]). A read failure simply leaves it null, which
        // degrades to the pre-fix behaviour (the live figure) rather than
        // freezing the header on a value we could not read.
        _lastKnownTotalBalance.value = runCatching {
            if (!lastKnownBalanceTrusted()) {
                log.info("the stored last-known balance may be the previous wallet's; not using it")
                null
            } else {
                walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE)?.let(Coin::valueOf)
            }
        }.onFailure { log.warn("failed to read LAST_TOTAL_BALANCE", it) }.getOrNull()

        // BEFORE the first figure is published: whether the wallet still has
        // contact accounts waiting to be built, which decides whether that
        // figure may be persisted as the next launch's last-known balance.
        refreshDeferredContactBuilds(walletIdHex)

        // The max-sendable and UTXO-count reads follow every balance reading,
        // in their OWN collector: the per-account snapshot can wait on the
        // engine's wallet lock, and inside the balance collector that wait
        // held up the next balance reading ([refreshSpendFigures]). Conflated:
        // readings that arrive during a slow read are served by one re-read.
        val spendFiguresDue = Channel<Unit>(Channel.CONFLATED)
        launch {
            for (due in spendFiguresDue) refreshSpendFigures(walletIdHex)
        }

        // Saving the balance gets ONE writer of its own ([saveBalance]).
        // A reading is judged fit to save when it is taken ([updateSdkBalance])
        // and only the storage write waits here, so a slow write no longer
        // keeps the next reading from being taken and judged while the engine
        // is still synced. One writer keeps the writes in order; conflated,
        // because a newer figure fit to save replaces an older one not yet
        // written.
        val balanceSaves = Channel<Long>(Channel.CONFLATED)
        // Registered and started under the wipe fence's lock, so Reset Wallet
        // either stops this writer or it never starts
        // ([stopBalanceSavesForWalletWipe]).
        val balanceWriter = launch(start = CoroutineStart.LAZY) {
            for (duffs in balanceSaves) saveBalance(duffs)
        }
        val writerAllowed = synchronized(wipeFenceLock) {
            if (!wipeFenced) balanceSaveJob = balanceWriter
            !wipeFenced
        }
        if (writerAllowed) balanceWriter.start() else balanceWriter.cancel()

        // Seed the confirmed/total split once up front so the shielded screen's
        // Max (confirmed) and pending (total − confirmed) are populated before
        // the first tx event or ticker tick.
        try {
            refreshNativeSplit(walletIdHex, balanceSaves)
            spendFiguresDue.trySend(Unit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("initial SDK balance split read failed", t)
        }
        // Belt-and-suspenders (Bug D). The Room-TRIGGERED source
        // (observeBalanceChanges — native balance() re-read per `txos`
        // invalidation) only fires on Room invalidation. A SELF-AUTHORED send
        // settles by a Rust-side spent-TXO write that does NOT re-fire that
        // Room flow, so after a max-send the balance override could stay stale
        // (non-zero) even though the ledger already reads 0. Keep the
        // Room-triggered source AND additionally re-read a one-shot snapshot
        // on each engine tx event (a self-spend emits Detected) and each
        // ticker tick — guaranteeing a re-read after a spend regardless of
        // Room invalidation. All three lanes read the SAME native balance().
        launch {
            ticker().collect { refreshDeferredContactBuilds(walletIdHex) }
        }
        // ONE collector for all three, so balance readings are taken and
        // published strictly one after another. The Room-triggered source is
        // used as a trigger only (its figure is the same native read): with
        // its own collector, two publications could interleave and an older
        // reading be saved as the last-known balance, or become the header's
        // fallback, after a newer one ([updateSdkBalance], [saveBalance]).
        // The receive-address read blocks in the FFI, so it gets its own
        // collector: parked, it must not hold up a balance reading
        // ([refreshReceiveAddress]). The ticker emits at once, which is the
        // initial read. Its triggers go through a conflated channel: while a
        // read is parked [txEvents] must still be drained, because its
        // producer drops an event for EVERY subscriber once one of them stops
        // taking them. One re-read serves whatever arrived meanwhile.
        val receiveAddressDue = Channel<Unit>(Channel.CONFLATED)
        launch {
            merge(txEvents.map { }, ticker()).collect { receiveAddressDue.trySend(Unit) }
        }
        launch {
            for (due in receiveAddressDue) {
                try {
                    refreshReceiveAddress()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    log.warn("engine receive-address re-read failed", t)
                }
            }
        }
        // The balance triggers take the same conflated handoff as the address
        // lane, for the same reason: a reading stuck on the native read or the
        // balance save must not stop [txEvents] being drained. A trigger that
        // arrives during a reading is served by one more reading after it.
        val balanceDue = Channel<Unit>(Channel.CONFLATED)
        launch {
            // NOT deduplicated: every Room change is a reason to read again,
            // including the retry after a failed read.
            val roomTrigger = source.observeBalanceChanges(walletIdHex)
                .catch { e -> log.error("SDK balance flow failed; Room-triggered balance re-reads stop", e) }
            merge(roomTrigger, txEvents.map { }, ticker()).collect { balanceDue.trySend(Unit) }
        }
        launch {
            for (due in balanceDue) {
                try {
                    // Re-read the SDK's NATIVE ledger split, NOT the Room txos sum:
                    // a self-send debits the native ledger at once but the spent-TXO
                    // marks land in Room only on block/IS-lock, so a Room sum
                    // would return the stale pre-send sum. The native read
                    // reaches 0 immediately after a max send. On error this throws and
                    // the catch keeps the prior override values (never zeroes the
                    // header on a transient read failure).
                    refreshNativeSplit(walletIdHex, balanceSaves)
                    spendFiguresDue.trySend(Unit)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    log.warn("SDK balance snapshot re-read failed", t)
                }
            }
        }
    }

    /**
     * Re-read the queued DashPay contact account builds. An unknown result
     * (no probe wired, SDK down, read failed) leaves the last observation
     * alone — claiming zero would unlock the balance persist on no evidence,
     * and counting it as an unchanged read would advance the settled streak
     * on no evidence. The drain state is read with it: an unchanged count
     * only counts as stuck while the drain could have moved it
     * ([nextDeferredBuildObservation]).
     */
    private suspend fun refreshDeferredContactBuilds(walletIdHex: String) {
        val drainState = try {
            accountBuildDrainState(walletIdHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Fail open: the plain pinned-count rule, as before the drain
            // state existed.
            log.warn("contact-account-build drain state read failed", t)
            AccountBuildDrainState.RAN
        }
        val previous = _deferredContactBuilds.value
        val pending = try {
            deferredContactBuildCount(walletIdHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("deferred contact-account-build count read failed", t)
            null
        }
        if (pending == null) {
            // Unknown count: keep the observation — but not a drain state the
            // tracker has moved on from, or a lock hold could outlive the
            // tracker's own unlock grace while the count is unreadable.
            if (drainState != previous.drainState) {
                _deferredContactBuilds.value = previous.copy(drainState = drainState, unchangedReads = 0)
            }
            return
        }
        val next = nextDeferredBuildObservation(previous, pending, drainState, _l1Synced.value)
        _deferredContactBuilds.value = next
        val settled = deferredBuildsSettled(next.count, next.unchangedReads, next.drainState)
        if (previous.count != pending) {
            log.info(
                "deferred DashPay contact account builds: {} (was {}, drain {}) — the balance {} be " +
                    "persisted as the next launch's last-known figure",
                pending, previous.count, drainState, if (settled) "may" else "will NOT"
            )
        } else if (pending != 0 && previous.drainState != drainState) {
            log.info(
                "deferred DashPay contact account builds: {} still queued, drain {} (was {}) — {}",
                pending, drainState, previous.drainState,
                when (drainState) {
                    AccountBuildDrainState.BLOCKED_DEVICE_LOCKED ->
                        "the drain resumes once the device is unlocked; until then the balance " +
                            "stays not-final and is not persisted"
                    else -> "re-checking whether the queue is still moving"
                }
            )
        } else if (pending != 0 && settled &&
            !deferredBuildsSettled(previous.count, previous.unchangedReads, previous.drainState)
        ) {
            // The Joel shape: entries the SDK re-queues forever (it cannot mark
            // them broken, and the app cannot see why they are queued). A count
            // that has stopped moving while the drain could run is settled —
            // blocking the persist any longer would freeze the launch seed on a
            // stale figure for good.
            log.info(
                "deferred DashPay contact account builds pinned at {} across {} consecutive " +
                    "reads (drain {}) — treating the queue as settled (stuck, not draining); " +
                    "the balance may be persisted as the next launch's last-known figure",
                pending, next.unchangedReads, drainState
            )
        }
    }

    /**
     * Re-read the SDK's native ledger once and publish BOTH the total
     * (confirmed+unconfirmed → [sdkTotalBalance], the home header) and the
     * confirmed-only feed ([sdkConfirmedBalance], the shielded Max). One
     * `balance()` read keeps the two in lockstep.
     */
    private suspend fun refreshNativeSplit(walletIdHex: String, balanceSaves: SendChannel<Long>) {
        val split = source.currentBalanceSplitDuffs(walletIdHex)
        _sdkConfirmedBalance.value = Coin.valueOf(split.confirmed)
        updateSdkBalance(split.total, balanceSaves)
    }

    /**
     * Re-read the max-sendable figure and the UTXO count. Runs after every
     * successful [refreshNativeSplit], in its own collector
     * ([balancePipeline]), so a slow read here cannot delay a balance reading.
     */
    private suspend fun refreshSpendFigures(walletIdHex: String) {
        // Contained separately: a failed/unavailable account-level read drops
        // the override to null so overlayMaxSendableBalance falls back to
        // the wallet-wide total rather than freezing a stale max.
        try {
            _sdkMaxSendable.value = source.currentMaxSendableDuffs(walletIdHex)?.let(Coin::valueOf)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK max-sendable read failed; falling back to the wallet-wide total", t)
            _sdkMaxSendable.value = null
        }
        // The UTXO COUNT is read after the split it follows (the shielded
        // max-fee reserve sizes itself from the count while shielding the
        // balance). Contained the
        // same way: a failed read drops to null so the overlay falls back to
        // dashj rather than freezing a stale count.
        try {
            _sdkSpendableUtxoCount.value = source.currentSpendableUtxoCount(walletIdHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("SDK spendable-UTXO-count read failed; falling back to the dashj count", t)
            _sdkSpendableUtxoCount.value = null
        }
    }

    /**
     * Re-read the engine's next receive address into the overlay cache. Runs
     * in its OWN collector ([balancePipeline]), not inside
     * [refreshNativeSplit]: this read blocks in the FFI, and while it was part
     * of the balance refresh a parked one kept every later balance reading
     * from being published or saved.
     */
    private suspend fun refreshReceiveAddress() {
        // The RECEIVE ADDRESS rides the tx-event and ticker cadence for a reason
        // of its own: the only thing that moves the engine's pointer is a receive
        // landing on the current address, and that is precisely an engine tx
        // event. Unlike the balance-side reads, a failed one
        // HOLDS the last known address instead of dropping to null: null sends
        // the overlay back to the frozen dashj index-0 address, which is the
        // defect ([sdkReceiveAddressOrNull]), whereas a slightly stale engine
        // address is at worst one the engine has not yet marked used.
        // Same ticketed read/publish pair as the live accessor, and for the same
        // two reasons: this read blocks in the FFI too, so the binding may be gone
        // by the time it returns, AND a live read may have published a newer
        // address meanwhile — which this one must not overwrite with its older
        // answer ([completeReceiveRead]).
        val begun = beginReceiveRead()
        if (begun != null) {
            val (generation, boundWalletIdHex) = begun
            // The ticket is taken on the thread that performs the read and under
            // the read lock — NOT here. Taking it before this dispatch is what
            // let a queued refresh obtain a NEWER snapshot under an OLDER ticket
            // and then be rejected by its own fence ([receiveEngineReadLock]).
            val (ticket, nextReceive) = kotlinx.coroutines.withContext(receiveRefreshDispatcher) {
                readReceiveAddressOrdered { source.nextReceiveAddressOrNull(boundWalletIdHex) }
            }
            // The CACHE answer, not the revalidation verdict: this read feeds the
            // synchronous overlay, which is exactly the caller the hold exists
            // for ([latestReceiveReadRevalidated]).
            val served = synchronized(receiveAddressLock) {
                completeReceiveRead(generation, ticket, nextReceive).address
            }
            if (served == null && nextReceive == null) {
                log.info("engine next-receive-address unavailable; the Receive screen stays on dashj")
            }
        }
    }

    private suspend fun updateSdkBalance(duffs: Long, balanceSaves: SendChannel<Long>) {
        val previous = _sdkTotalBalance.value
        val synced = _l1Synced.value
        val backfillStatus = dashPayBackfillStatus()
        // A rewind-driven REPLAY publishes garbage on the way through. The
        // engine re-matches the rewound range and re-applies TXOs as it goes,
        // so the running total passes through values that were never real:
        // 11.10.86 published 819859264 duffs at 17:24:48 — 8.198 DASH, 15x the
        // true 0.54937488 — three seconds after the backfill watch latched at
        // 17:24:11, and it was back to 77858888 three seconds later. Hold the
        // last published figure while a latched replay is climbing.
        //
        // Deliberately narrow, so this can never freeze a real balance:
        // - only while the scan is NOT caught up AND the gate has an OBSERVED
        //   rewind in flight (a latched watch, not a mere armed marker);
        // - only once something HAS been published, so the first figure of a
        //   session always lands (holding it would leave the header on dashj);
        // - and the very next publication after the watch clears — the
        //   coverage write — goes through, which on the replay's own TXO churn
        //   is sub-second, not a ticker interval away.
        if (previous != null && !synced && backfillStatus.replaying) {
            if (previous.value != duffs) {
                log.info(
                    "SDK balance {} duffs SUPPRESSED (mid-replay: l1Synced=false and a DashPay " +
                        "backfill rewind is in flight); holding the last published {} duffs",
                    duffs, previous.value
                )
            }
            return
        }
        _sdkTotalBalance.value = Coin.valueOf(duffs)
        // Keep the fast-startup seed fresh (same key the dashj
        // WalletBalanceObserver maintains) — but ONLY once the scan has
        // caught up. Persisting a mid-scan PARTIAL compounds: it poisons the
        // very "last known" figure the next launch seeds and holds
        // ([overlayTotalBalance]), so a single interrupted scan would make
        // every later launch open on a wrong (too low) balance.
        // (`synced` and `backfillStatus` were read at the top of this function
        // — the mid-replay display hold needs them before anything publishes.)
        // …and a caught-up scan is not on its own evidence that the figure is
        // WHOLE. While DashPay contact account builds are still DRAINING
        // ([_deferredContactBuilds]) the contacts' receiving addresses are not
        // in the watched script set, so payments they sent us have not been
        // matched yet and the total is understated by exactly those. Persisting
        // it seeds every later launch with a figure known to be short. But a
        // bare `count == 0` gate is NOT the right test: some queue entries are
        // permanently stuck (the SDK retries them forever without marking them
        // broken), and on such a wallet a zero-only gate would block the
        // persist for the wallet's whole life — the launch seed would freeze
        // on a stale figure, the exact staleness this gate exists to prevent.
        // So the gate is SETTLED-ness ([deferredBuildsSettled]): drained, or
        // pinned at the same non-zero count long enough to prove nothing is
        // moving — counted only while the drain could have moved it, so a
        // queue held up by the locked device never reads as settled.
        val deferredBuilds = _deferredContactBuilds.value
        // …and an app-armed rescan/replay in flight makes the figure
        // untrustworthy even while the caught-up gate still reads true —
        // the engine takes up to a filter-loop tick to reflect the armed
        // watermark rewind, after which !synced takes over the hold. The
        // window only guards the DURABLE seed; display publishing above is
        // unaffected (see [rescanRecentlyArmed]).
        val armedRescanHold = rescanRecentlyArmed()
        // …and a DIP-15 contact backfill that is owed or in flight means the
        // ledger has not yet matched the payments those contacts' receiving
        // addresses will find, so this figure is short by exactly them. This
        // is the guard that would have caught the field incident; see
        // [dashPayBackfillStatus].
        val buildsSettled = deferredBuildsSettled(
            deferredBuilds.count, deferredBuilds.unchangedReads, deferredBuilds.drainState
        )
        val buildsHeldByLockedDevice = !buildsSettled &&
            deferredBuilds.drainState == AccountBuildDrainState.BLOCKED_DEVICE_LOCKED
        // …and builds no drain has touched yet (the restore shape) hold the
        // indicator under its longer pre-first-drain ceiling; once the first
        // drain runs this drops and a fresh ordinary ceiling starts.
        val buildsAwaitingFirstDrain = !buildsSettled &&
            deferredBuilds.drainState == AccountBuildDrainState.NOT_ATTEMPTED
        // Fan the two DashPay terms out to the user-facing sync signal — same
        // cadence, same readings.
        //
        // The indicator gets `!ledgerIncomplete`, NOT `settled`. `settled`
        // also requires the gate's ARMED marker to be absent, and that marker
        // is permanent on a healthy wallet whose coverage is already correct
        // (the gate can only clear it by observing a rewind, and it refuses to
        // record coverage while any received contact predates the height) — so
        // gating the indicator on it pinned "Syncing balance" on forever
        // (S21, 11.10.87). The DURABLE seed below still uses the strict test,
        // where the cost of being wrong is a persisted figure that poisons
        // every later launch; its armed term carries its own deadline.
        publishDashPaySyncTerms(
            buildsSettled, !backfillStatus.ledgerIncomplete, buildsHeldByLockedDevice, buildsAwaitingFirstDrain
        )
        // …and the block/tx pipeline must have DRAINED. This is the veto that
        // left the display predicate on 2026-09-21 (see [pipelineLagging]):
        // "synced" above now means what iOS means by it, which can be true
        // while matched blocks are still being processed — and a partial
        // figure written HERE seeds every later launch. So the seed alone
        // still waits. An unknown cursor never reads as lagging, so this
        // cannot pin the seed on a wallet genuinely at the tip.
        val lagging = _pipelineLagging.value
        val persist = synced && !lagging && !armedRescanHold && backfillStatus.settled && buildsSettled
        // One line per published figure (changes only — the ticker republishes
        // the same value every REFRESH_INTERVAL_MS). Carries what decides what
        // the user actually SEES: while !synced the header holds the last-known
        // figure instead of this one ([overlayTotalBalance]).
        if (previous?.value != duffs) {
            log.info(
                "SDK balance published: {} duffs (was {}) | l1Synced={} pipelineLagging={} " +
                    "rescanArmedHold={} dashPayBackfill(armed={},replaying={}) " +
                    "deferredContactBuilds={} (unchangedReads={}, drain {}) persistedAsLastKnown={} lastKnown={}",
                duffs, previous?.value ?: "none", synced, lagging, armedRescanHold,
                backfillStatus.armed, backfillStatus.replaying, deferredBuilds.count,
                deferredBuilds.unchangedReads, deferredBuilds.drainState, persist,
                _lastKnownTotalBalance.value?.value ?: "none"
            )
        }
        if (!persist) return
        // Judged fit to save NOW, on the conditions read above; the storage
        // write itself is the balance writer's ([saveBalance]), so this collector
        // can take the next reading without waiting for it.
        balanceSaves.trySend(duffs)
    }

    /**
     * Write a figure [updateSdkBalance] judged fit to save as the last-known balance,
     * then make it the header's fallback. Only [balancePipeline]'s one balance
     * writer calls this, so the writes land in the order they were handed
     * over and the write and the fallback update below cannot interleave with
     * another one.
     */
    private suspend fun saveBalance(duffs: Long) {
        try {
            walletUIConfig.set(WalletUIConfig.LAST_TOTAL_BALANCE, duffs)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("failed to persist LAST_TOTAL_BALANCE", t)
            return
        }
        onLastKnownBalanceSaved()
        // The figure just saved as the last-known balance is also what the
        // header must fall back to for the rest of THIS process; see
        // [_lastKnownTotalBalance]. Only after the write succeeded, so the
        // two never disagree. A zero lands here too: the overlay ignores a
        // non-positive value and shows the live figure.
        val previousLastKnown = _lastKnownTotalBalance.value
        _lastKnownTotalBalance.value = Coin.valueOf(duffs)
        // EDGE LOG: once per distinct value written, not per tick. The
        // publication line in [updateSdkBalance] is gated on the DISPLAYED figure changing,
        // and the ticker re-runs this write every interval, so a save that
        // lands only after the pipeline drains — with the figure long
        // settled — used to leave no trace at all.
        if (lastPersistedDuffs != duffs) {
            lastPersistedDuffs = duffs
            log.info(
                "SDK balance PERSISTED as the launch seed: {} duffs (was {})",
                duffs, previousLastKnown?.value ?: "none"
            )
        }
    }

    /** One unit of tx-feed work, so all feeds share ONE sequential collector. */
    private sealed class TxFeedAction {
        data class Snapshot(val records: List<L1TxUiRecord>) : TxFeedAction()
        data class EngineEvent(val event: L1TxEvent) : TxFeedAction()

        /**
         * Request for a FULL paged reconcile walk. [requested] is true for an
         * explicit request (completeness check / contact re-resolution), false
         * for the 60s ticker — only for the log line.
         */
        data class Reconcile(val requested: Boolean) : TxFeedAction()

        /** Queue a re-sum of these per-day "Mixing" group rows from their members' current nets. */
        data class ResumMixingGroups(val groupIds: Collection<String>) : TxFeedAction()

        /** These stored records were just corrected in place — re-sum any "Mixing" group holding one. */
        data class RecordsCorrected(val txids: Set<String>) : TxFeedAction()

        /** These asset locks changed status — re-plan their rows ("Pending" follows the lock). */
        data class AssetLocksChanged(val txids: Set<String>) : TxFeedAction()

        /**
         * A group's member nets, read off the collector by the re-sum worker,
         * to be checked and written ON the collector. [applied] is completed
         * once handled, so the worker starts its next read only after this
         * write (or this re-queue) has landed.
         */
        class ApplyMixingGroupResum(
            val tally: MixingGroupTally,
            val applied: CompletableDeferred<Unit>
        ) : TxFeedAction()
    }

    /**
     * The bound SDK wallet id for the whole run of the pipelines — set by
     * [runPipelines] as soon as [awaitBoundWallet] resolves, re-set (to the same
     * value) by [txPipeline], and cleared when the cutover goes inactive.
     *
     * Read by the historical-mixing classification probe in [syncDisplayCache]
     * ([CutoverUiSource.coinJoinFundedTxids] is wallet-scoped) and by the
     * receive-address live read ([sdkReceiveAddressLiveOrNull]) — the latter
     * from arbitrary UI coroutines, which is what the [Volatile] is for.
     */
    @Volatile
    private var activeWalletIdHex: String? = null

    /**
     * The tx-list feed for the bound wallet: one sequential collector over
     * the change feed, the reconcile lane and the engine's instant events
     * (see the comment below). Re-collects after a failure; returns only if
     * every upstream completes, and is cancelled with [runPipelines] when the
     * cutover deactivates. A [requestFullReconcile] made while it was not
     * collecting ([fullReconcilePending]) walks as soon as it subscribes.
     */
    private suspend fun txPipeline(walletIdHex: String) {
        bindReceiveAddressWallet(walletIdHex)
        // Four feeds, one sequential collector (merge never runs two
        // actions concurrently — that serial execution is what makes the
        // insert/notify dedup race-free):
        // - the Room CHANGE feed — bounded incremental pages of new/changed
        //   records (the production source fingerprints and drains deltas,
        //   never the whole table — the ~100k-tx crash-loop fix);
        // - the RECONCILE lane — the periodic ticker and explicit contact
        //   re-resolution requests trigger a FULL walk, but as bounded pages
        //   produced by a CHILD coroutine and funneled back through this
        //   same collector ([reconcilePages]), so a walk over an arbitrarily
        //   large wallet interleaves with — never blocks — engine events,
        //   and the 60s-ticker convergence semantics (a concurrent dashj-side
        //   cache rebuild can never permanently drop SDK rows) are preserved;
        // - the engine's instant tx events — the FAST feed: a mempool
        //   receive renders (and notifies) the moment the engine sees the
        //   tx, and an IS lock flips the row before any block confirms it;
        // - the store's in-place record corrections — re-sum the per-day
        //   "Mixing" group rows holding a corrected member (a complete
        //   reconcile walk re-sums every such group as well). A re-sum reads
        //   every member of a group, which can be thousands of records, so
        //   the reads run in a CHILD coroutine ([runMixingResumWorker]) and
        //   only the final, membership-checked write comes back through this
        //   collector ([applyMixingGroupResum]) — engine events are never
        //   held behind a large group. Requests are coalesced by group id
        //   ([MixingResumQueue]).
        //
        // Never dies silently: one upstream exception terminates the WHOLE
        // merged flow, so a single .catch would leave the tx list frozen
        // until the cutover state flaps — instead the collection is
        // re-entered after a backoff, the same never-dies discipline as
        // the tap ([L1ShadowSyncService.tapWalletEvents]).
        while (currentCoroutineContext().isActive) {
            try {
                coroutineScope {
                    // Unbuffered: each page emission suspends the walker until
                    // the sequential collector has processed it — natural
                    // backpressure, and events slot in between pages. Carries
                    // the walk's pages, then its per-group mixing re-sums.
                    val reconcilePages = MutableSharedFlow<TxFeedAction>()
                    var reconcileJob: kotlinx.coroutines.Job? = null
                    val reconcileAgain = AtomicBoolean(false)
                    // Whether a request (not the ticker) is among the walks
                    // coalesced into [reconcileAgain] — for the log line only.
                    val reconcileAgainRequested = AtomicBoolean(false)
                    // The mixing-group re-sum: requests queue here (coalesced
                    // by group id); the worker reads member nets off this
                    // collector and sends each group's tally back to be
                    // applied ON it.
                    val resumQueue = MixingResumQueue()
                    val resumApplies = Channel<TxFeedAction>()
                    val resumWorker = launch {
                        runMixingResumWorker(resumQueue) { resumApplies.send(it) }
                    }
                    merge(
                        source.observeWalletTxRecords(walletIdHex)
                            .map { TxFeedAction.Snapshot(it) as TxFeedAction },
                        reconcilePages,
                        merge(
                            reconcileTicker().map { false },
                            // Replay a request made while nothing collected. Checked
                            // AFTER the subscription is live, so no request can fall
                            // between the check and the subscribe.
                            contactReResolveRequests.onSubscription {
                                if (fullReconcilePending.get()) emit(Unit)
                            }.map { true }
                        ).map { TxFeedAction.Reconcile(requested = it) as TxFeedAction },
                        txEvents.map { TxFeedAction.EngineEvent(it) },
                        source.observeCorrectedRecordTxids().map { TxFeedAction.RecordsCorrected(it) },
                        // A lost trigger only delays the status to the next reconcile walk.
                        source.observeAssetLockStatusChanges(walletIdHex)
                            .catch { t ->
                                if (t is CancellationException) throw t
                                log.warn("asset-lock status feed failed ({}); statuses follow the reconcile walk", t.javaClass.simpleName)
                            }
                            .map { TxFeedAction.AssetLocksChanged(it) },
                        resumApplies.receiveAsFlow()
                    ).collect { action ->
                        when (action) {
                            is TxFeedAction.Snapshot -> syncDisplayCache(action.records)
                            is TxFeedAction.EngineEvent -> handleTxEvent(action.event)
                            is TxFeedAction.ResumMixingGroups -> resumQueue.enqueue(action.groupIds)
                            is TxFeedAction.RecordsCorrected -> resumMixingGroupsHolding(action.txids, resumQueue)
                            is TxFeedAction.AssetLocksChanged -> replanAssetLockRows(walletIdHex, action.txids)
                            is TxFeedAction.ApplyMixingGroupResum -> try {
                                applyMixingGroupResum(action.tally, resumQueue)
                            } finally {
                                action.applied.complete(Unit)
                            }
                            is TxFeedAction.Reconcile -> {
                                // A TICKER tick is dropped if the app left the
                                // foreground while it waited in the merged feed
                                // behind other actions: the ticker only gates when
                                // a tick is produced, not when it is handled.
                                // Requested walks still run in the background.
                                if (!action.requested && !appInForeground.value) {
                                    return@collect
                                }
                                // A TICKER tick landing mid-walk is dropped: the walk
                                // in flight is the convergence it asks for, and the
                                // next tick follows. Queuing one more walk behind it
                                // ran walks back to back on a wallet whose walk is
                                // longer than the tick (35-292 s against 60 s on a
                                // 38,440-record wallet, 12.0.2 report).
                                if (reconcileJob?.isActive == true && !action.requested) {
                                    return@collect
                                }
                                // Whatever triggered this, the walk it starts (or
                                // the one more it queues) covers a pending request.
                                fullReconcilePending.set(false)
                                // Coalesce: a request landing mid-walk re-runs ONE
                                // more full walk when the current one finishes (a
                                // re-resolution request must still see a complete
                                // pass over freshly-busted caches).
                                if (reconcileJob?.isActive == true) {
                                    reconcileAgain.set(true)
                                    if (action.requested) {
                                        reconcileAgainRequested.set(true)
                                        log.info("full reconcile walk requested mid-walk; one more walk follows it")
                                    }
                                } else {
                                    reconcileJob = launch {
                                        var requested = action.requested
                                        do {
                                            reconcileAgain.set(false)
                                            val walk = reconcileWalkCount.incrementAndGet()
                                            if (requested) log.info("full reconcile walk #{} started (requested)", walk)
                                            val startedMs = System.currentTimeMillis()
                                            var pages = 0
                                            var records = 0
                                            try {
                                                source.forEachWalletTxRecordPage(walletIdHex) { page ->
                                                    pages++
                                                    records += page.size
                                                    reconcilePages.emit(TxFeedAction.Snapshot(page))
                                                }
                                                // The walk is COMPLETE: every member record has been
                                                // served as the store holds it now (and any correction
                                                // persisted). Re-sum every mixing group from those
                                                // current nets — the convergence point for a member
                                                // corrected after it was grouped (engine #979 or the
                                                // walker's own re-net). Queued for the re-sum worker,
                                                // which reads off the collector.
                                                val mixingGroupIds = txGroupCacheDao.getCoinJoinGroupIds()
                                                if (mixingGroupIds.isNotEmpty()) {
                                                    reconcilePages.emit(TxFeedAction.ResumMixingGroups(mixingGroupIds))
                                                    // Once per walk: a rate stored after its group
                                                    // was built reaches the group row. Here, in the
                                                    // walk's own job and one group at a time, so the
                                                    // collector keeps serving live events and no more
                                                    // than one group's members are held at once. The
                                                    // write is a targeted update under the row lock.
                                                    for (groupId in mixingGroupIds) {
                                                        reconcileMixingGroupRatesSafely(listOf(groupId))
                                                    }
                                                }
                                                logReconcileWalk(
                                                    walk, requested, records, pages,
                                                    System.currentTimeMillis() - startedMs
                                                )
                                            } catch (t: Throwable) {
                                                if (t is CancellationException) throw t
                                                log.warn(
                                                    "full reconcile walk failed; the next ticker tick retries",
                                                    t
                                                )
                                            }
                                            requested = reconcileAgainRequested.getAndSet(false)
                                        } while (reconcileAgain.get())
                                    }
                                }
                            }
                        }
                    }
                    // Every feed completed: the worker would otherwise keep
                    // this scope open waiting for requests that cannot come.
                    resumWorker.cancel()
                }
                return // all upstream feeds completed normally
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.error("SDK tx feed failed; re-collecting in {}ms", txFeedRetryMs, t)
                delay(txFeedRetryMs)
            }
        }
    }

    /**
     * Apply one engine tx event ahead of Room persistence:
     * - [L1TxEvent.Detected] → the SAME planner pass as a snapshot, fed a
     *   single event-built record. Row absent → PENDING insert (+ a
     *   grace-deferred coins-received notification for a fresh incoming
     *   tx); row present (Room got there first, or a re-emit) → at most a
     *   surgical status update — never a duplicate row, never a second
     *   notification.
     *   Multi-account classification, ORDER-INDEPENDENT: the moment BOTH
     *   directions of one txid have been seen ([seenEventDirections]) the
     *   coins-received notification is suppressed (outgoing-first) or its
     *   deferred job cancelled (incoming-first — see [pendingNotifyJobs]),
     *   and, when [resolveSelfTransfer] proves every output pays this
     *   wallet, the record is reshaped to INTERNAL with the COMBINED net
     *   (out + in ≈ −fee): the "Internal" transfer shape, keeping the row's
     *   own timestamp. Otherwise the record stays per-account and the SDK
     *   store's wallet-wide record re-stamps the row on the next snapshot.
     * - [L1TxEvent.InstantLocked] → persist the lock (restart-safe — see
     *   [persistInstantLock]) then [planL1InstantLockRowUpdate] on the
     *   existing row (grouped dashj-era rows excluded, mirroring the
     *   planner). Row absent → the persisted lock lifts the later insert.
     */
    /**
     * Give the mixing group rows [groupIds] the stored historical rate of their
     * latest rated transaction ([planGroupRateUpdates]). A grouped transaction has
     * no row of its own and the sync pass skips it, so nothing else carries its
     * rate; a group the SDK created has none at all. The two rate columns are
     * written as a targeted update under the row-write lock, for the groups whose
     * membership is still what was read.
     *
     * A snapshot page calls this for the groups it extended. Every group is looked
     * at once per full reconcile walk, when the walk is complete and one group per
     * call, which is how a rate stored later reaches a group.
     */
    private suspend fun reconcileMixingGroupRates(groupIds: Collection<String>) {
        // Read outside the row-write lock, which live receive, InstantSend and
        // decoration writes share: a group can hold thousands of members.
        val members = groupIds.distinct().flatMap { txGroupCacheDao.getGroupEntries(it) }
        if (members.isEmpty()) return
        val rates = resolveStoredRates(members.map { it.txId })
        if (rates.isEmpty()) return
        val readCountByGroup = members.groupingBy { it.groupId }.eachCount()
        val changed = displayCacheRefreshBus.rowWrites.withLock {
            // Validated under the lock group extension takes: a group that gained a
            // member since the read is left for the next pass, as the choice of its
            // latest member was made without it and would overwrite a newer rate.
            // One count query per group, not per member: the lock is held.
            val unchangedGroups = readCountByGroup.filter { (groupId, readCount) ->
                txGroupCacheDao.countGroupMembers(groupId) == readCount
            }.keys
            val unchanged = members.filter { it.groupId in unchangedGroups }
                .takeIf { it.isNotEmpty() } ?: return@withLock 0
            val rows = unchanged.map { it.groupId }.distinct().chunked(500)
                .flatMap { txDisplayCacheDao.getEntriesByIds(it) }
                .associateBy { it.rowId }
            planGroupRateUpdates(unchanged, rates, rows).onEach { (groupId, rate) ->
                txDisplayCacheDao.updateExchangeRate(groupId, rate.fiatCode, rate.fiatValue)
            }.size
        }
        if (changed > 0) {
            displayCacheRefreshBus.signalChanged()
            log.info("mixing group rate reconcile: {} group row(s) took their latest transaction's rate", changed)
        }
    }

    /** [reconcileMixingGroupRates], fail-soft: a group keeps its rate and the next pass retries. */
    private suspend fun reconcileMixingGroupRatesSafely(groupIds: Collection<String>) {
        try {
            reconcileMixingGroupRates(groupIds)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("mixing group rate reconcile failed; retried on the next pass", t)
        }
    }

    /**
     * Re-plan the rows of the asset locks whose status just changed, so a funding
     * row's "Pending" appears and clears with the lock. Fail-soft: a failed read
     * leaves the rows to the next reconcile walk.
     */
    private suspend fun replanAssetLockRows(walletIdHex: String, txids: Set<String>) {
        val records = try {
            txids.chunked(500).flatMap { source.recordsFor(walletIdHex, it) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("asset-lock row re-plan read failed ({}); the reconcile walk follows", t.javaClass.simpleName)
            return
        }
        syncDisplayCache(records)
    }

    private suspend fun handleTxEvent(event: L1TxEvent) {
        when (event) {
            is L1TxEvent.Detected -> {
                log.info(
                    "engine detected tx {} pre-block (context={}, net={} duffs) — syncing display row now",
                    event.txidHex, event.contextCode, event.netAmountDuffs
                )
                var record = l1TxUiRecordFromEvent(event, nowMs())
                // NEGATIVE-EVENT VALIDATION (verified live, S21 testnet 11.10.74):
                // Detected events are PER-ACCOUNT and carry NO account identity, so
                // an OUTGOING event may not be OUR money moving at all — it fires
                // identically when a CONTACT spends coins we merely watch on the
                // DIP-15 external friendship account. Observed: the contact's
                // pooled max-send both PAID us 0.5 (its true shape, store record
                // +49999660 INCOMING) and spent the 0.2 we had previously paid
                // them; the engine emitted a −0.2 OUTGOING sibling, negative-wins
                // captured it as the authoritative net, the pair misclassified as
                // self-spend INTERNAL, and the row rendered "Sent −0.2" for money
                // we RECEIVED. Validate every negative event against the
                // foreign-excluded TXO mirror before letting it participate:
                //  - no owned involvement at all → the tx never touched our money
                //    (a contact spending watched coins to anyone) — drop the event
                //    entirely, authoring NO row (unchecked, this shape authors a
                //    phantom "Sent" row for a tx that isn't ours);
                //  - owned involvement with a POSITIVE store net → we net-gained:
                //    the negative sibling is watch-only noise on a genuine receive
                //    — drop it, letting the incoming sibling author "Received"
                //    with its true amount (and keeping its notification);
                //  - owned involvement with a negative/unknown net → a genuine
                //    send or self-spend — proceed unchanged (the sender-side
                //    friendship flow and INTERNAL classification are untouched:
                //    their funding-account spend always has owned involvement and
                //    a negative store net).
                // `null` involvement = the mirror hasn't persisted the tx yet;
                // one short retry, then fail open to the pre-existing behavior
                // (a wrong shape then self-heals at the next confirmed-net pass —
                // see syncDisplayCache's TXO-net precedence).
                if (event.netAmountDuffs < 0) {
                    var involvement = resolveOwnedInvolvement(record.txidHex)
                    if (involvement == null) {
                        delay(NEGATIVE_EVENT_MIRROR_RETRY_MS)
                        involvement = resolveOwnedInvolvement(record.txidHex)
                    }
                    if (involvement == false) {
                        log.info(
                            "engine OUTGOING event for {} ({} duffs) has NO owned-TXO involvement — " +
                                "a contact spent coins this wallet only watches; event dropped, no row",
                            record.txidHex, event.netAmountDuffs
                        )
                        return
                    }
                    if (involvement == true) {
                        val storeNet = resolveWalletNets(setOf(record.txidHex))[record.txidHex]
                        if (storeNet != null && storeNet > 0) {
                            log.info(
                                "engine OUTGOING event for {} ({} duffs) contradicts the " +
                                    "foreign-excluded store net (+{} duffs) — watch-only spend " +
                                    "noise on a genuine receive; event dropped",
                                record.txidHex, event.netAmountDuffs, storeNet
                            )
                            return
                        }
                    }
                }
                // Capture the engine's authoritative signed wallet net for this txid
                // — the source of truth for a contact row's direction/amount, since
                // the SDK's persisted `transactions.netAmount` is wrong for a
                // friendship send. Keyed by display txid to match the planner.
                //
                // NEGATIVE WINS on same-txid sibling events (verified on-device, S22
                // sender): the engine emits one Detected per affected account, and a
                // self-authored friendship send touches BOTH the funding account
                // (OUTGOING, net = change − inputs = −(amount+fee) — the display-true
                // net) AND the watch-only external friendship account (INCOMING,
                // net = +amount — the CONTACT's money, not ours). Last-write-wins let
                // the +amount sibling clobber the correct negative net and the row
                // rendered as RECEIVED +0.05. Keeping the minimum keeps the funding
                // account's net regardless of event order; genuine receives only ever
                // see one positive event, so they are unaffected. Negative events
                // reaching this point have passed the owned-involvement validation
                // above, so a contact's watch-only spend can no longer poison the
                // minimum.
                val priorNet = engineNetByTxid[record.txidHex]
                if (priorNet == null || event.netAmountDuffs < priorNet) {
                    engineNetByTxid[record.txidHex] = event.netAmountDuffs
                }
                // Record this direction's net. BOTH directions seen for one txid
                // = the tx touched two accounts of this wallet (the engine emits
                // one Detected per affected ACCOUNT — see [seenEventDirections]):
                // a self-transfer, OR a send whose input and change sit in
                // different accounts (spending a DashPay-received coin returns
                // the change to the standard account).
                val siblingNets = seenEventDirections.getOrPut(record.txidHex) { mutableMapOf() }
                if (record.direction == L1TxUiDirection.INCOMING ||
                    record.direction == L1TxUiDirection.OUTGOING
                ) {
                    // A re-emit of the same direction keeps the FIRST net (the
                    // engine's original per-account figure).
                    siblingNets.putIfAbsent(record.direction, event.netAmountDuffs)
                }
                event.feeDuffs?.let { seenEventFees.putIfAbsent(record.txidHex, it) }
                val outgoingNet = siblingNets[L1TxUiDirection.OUTGOING]
                val incomingNet = siblingNets[L1TxUiDirection.INCOMING]
                if (outgoingNet != null && incomingNet != null) {
                    // The incoming sibling is this wallet's own coins coming
                    // back (change, or a self-transfer), never a receive.
                    // Suppress the notification in BOTH orders — claim the
                    // once-per-process slot (outgoing-first: the incoming
                    // sibling never schedules) and cancel any deferred job the
                    // incoming-first sibling already scheduled (the grace in
                    // [scheduleDeferredCoinsReceivedNotify] exists for exactly
                    // this moment).
                    // Cancelled in place, not removed: a job already inside
                    // the callback must still be joined by a wipe.
                    pendingNotifyJobs[record.txidHex]?.cancel()
                    if (notifiedTxIds.add(record.txidHex)) {
                        log.info(
                            "tx {} touched both directions of this wallet — " +
                                "suppressing the coins-received notification",
                            record.txidHex
                        )
                    }
                    if (record.direction != L1TxUiDirection.INTERNAL) {
                        // The COMBINED wallet net (out + in, ≈ −fee) — complete
                        // only for a two-account tx: a second account of the
                        // same direction is indistinguishable from a re-emit.
                        // The store's record corrects a short one on the next
                        // snapshot pass (planL1DisplaySync's "Internal" amount).
                        val combinedNet = outgoingNet + incomingNet
                        if (proveSelfTransfer(record.txidHex) == true) {
                            // Re-shape to INTERNAL: the planner inserts an
                            // "Internal" row, or corrects the plain
                            // "Sending"/"Received" row the first sibling
                            // authored — keeping the row's own timestamp (see
                            // planL1DisplaySync's INTERNAL re-shape).
                            log.info(
                                "tx {} classified INTERNAL (outgoing {} + incoming {} = {} duffs)",
                                record.txidHex, outgoingNet, incomingNet, combinedNet
                            )
                            record = record.copy(
                                direction = L1TxUiDirection.INTERNAL,
                                netAmountDuffs = combinedNet,
                                // Whichever sibling carried it — see [seenEventFees].
                                feeDuffs = record.feeDuffs ?: seenEventFees[record.txidHex]
                            )
                        } else {
                            // A send whose input and change sit in different
                            // accounts, or a self-transfer not provable yet. The
                            // per-account record stays per-account: the SDK
                            // store's wallet-wide record re-stamps the row on
                            // the next snapshot pass (a self-transfer by its
                            // net == −fee, see [feeOnlySendAsInternal]).
                            log.info(
                                "tx {} touched two accounts but is not a proved self-transfer " +
                                    "(outgoing {} + incoming {} = {} duffs) — left to the store's record",
                                record.txidHex, outgoingNet, incomingNet, combinedNet
                            )
                        }
                    }
                }
                syncDisplayCache(listOf(record), fromEngineEvent = true)
            }
            is L1TxEvent.InstantLocked -> applyInstantLock(event.txidHex)
        }
    }

    /**
     * [resolveSelfTransfer] with one short retry when the store can't answer
     * yet (the raw tx may land a moment after the engine event), as the
     * negative-event validation does for owned involvement.
     */
    private suspend fun proveSelfTransfer(txidHex: String): Boolean? {
        resolveSelfTransfer(txidHex)?.let { return it }
        delay(NEGATIVE_EVENT_MIRROR_RETRY_MS)
        return resolveSelfTransfer(txidHex)
    }

    private suspend fun applyInstantLock(txidHex: String) {
        // PERSIST the lock FIRST, unconditionally — before any of the display
        // early-returns below. The engine's IS-lock event is otherwise
        // ephemeral (the SDK mirror never records it: `txos.isInstantLocked`
        // is dead and `transactions.context` skips 1), and this write is what
        // (a) lets the asset-lock funding preflight count the coins as final
        // and (b) lets a LATER display pass apply the lock when this event
        // arrived before the row existed (the observed live miss: locked in
        // 3s, row stuck "Processing" until the block). Survives restart.
        try {
            persistInstantLock(txidHex, nowMs())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error("IS-lock persist failed for {} — readers stay blind to this lock", txidHex, t)
        }
        try {
            val grouped = txGroupCacheDao.getGroupsForTxIds(listOf(txidHex))
                .any { it.isMultiTxGroupRow }
            if (grouped) return
            // Read and write under the row-write lock, so a memo or decoration saved
            // in between is not overwritten by the row read here.
            val flipped = displayCacheRefreshBus.rowWrites.withLock {
                val existing = txDisplayCacheDao.getEntriesByIds(listOf(txidHex)).firstOrNull()
                if (existing == null) {
                    // No row yet (the lock event beat the Detected/snapshot
                    // insert). Not a miss anymore: the insert pass consults the
                    // just-persisted lock (syncDisplayCache's status lift) and is
                    // born without "Processing".
                    log.info("engine IS lock for {} — no display row yet; persisted for the insert pass", txidHex)
                    return@withLock false
                }
                val updated = planL1InstantLockRowUpdate(existing, resolveString) ?: return@withLock false
                txDisplayCacheDao.insertAll(listOf(updated))
                true
            }
            if (!flipped) return
            // Force the reactive readers to refresh even if Room's tracker misses the flip.
            displayCacheRefreshBus.signalChanged()
            log.info("engine IS lock for {} — display row flipped pre-block", txidHex)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error("IS-lock display refresh failed for {}", txidHex, t)
        }
    }

    /**
     * Schedule one engine-event-born coins-received push after
     * [SELF_SPEND_NOTIFY_GRACE_MS]. Called only from [txPipeline]'s
     * sequential collector (which also owns the map and the cancellation in
     * [handleTxEvent]); the launched job touches no shared state — it either
     * fires or gets cancelled by the txid's OUTGOING sibling event. The
     * txid's [notifiedTxIds] slot was already claimed by the caller, so no
     * later pass can double-schedule.
     */
    private fun scheduleDeferredCoinsReceivedNotify(txidHex: String, duffs: Long) {
        // Opportunistic cleanup of fired/cancelled jobs (map mutations stay
        // on the sequential collector — the jobs themselves never touch it).
        pendingNotifyJobs.entries.removeAll { it.value.isCompleted }
        log.info(
            "engine-detected receive {} ({} duffs) — notifying in {}ms unless an outgoing " +
                "sibling classifies it internal",
            txidHex, duffs, SELF_SPEND_NOTIFY_GRACE_MS
        )
        pendingNotifyJobs[txidHex] = scope.launch {
            delay(SELF_SPEND_NOTIFY_GRACE_MS)
            runCatching { notifyCoinsReceived(duffs) }
                .onFailure { log.warn("coins-received notification failed for {}", txidHex, it) }
        }
    }

    /**
     * The mixing-group re-sum worker: re-derives each per-day "Mixing" group
     * row [queue] hands it from its members' CURRENT nets
     * ([planMixingGroupResum]) — the convergence pass for a member whose record
     * was corrected after it was grouped.
     *
     * Runs as a CHILD of [txPipeline], not on its sequential collector: a
     * group can hold thousands of members, and reading them all inside one
     * collector action held every live transaction and InstantLock event
     * behind the whole group. Here only the reads run, one group at a time;
     * each group's result goes to [deliver] (the collector's lane) and is
     * written by [applyMixingGroupResum] ON the collector, which re-checks the
     * group's membership first. The worker waits for that write before it
     * reads the next group.
     *
     * Bounded: per group, ⌈members / [MIXING_RESUM_PAGE]⌉ keyset reads of
     * `tx_group_cache` plus as many chunked record reads
     * ([CutoverUiSource.recordNetsFor]); at most one page of txids is held at a
     * time, never a group's (let alone the wallet's) whole member list.
     * Fail-soft per group: the next reconcile walk retries.
     */
    private suspend fun runMixingResumWorker(
        queue: MixingResumQueue,
        deliver: suspend (TxFeedAction) -> Unit
    ) {
        while (true) {
            val groupId = queue.take()
            val tally = try {
                tallyMixingGroup(groupId)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("mixing group {} re-sum failed; the next reconcile walk retries", groupId, t)
                null
            } ?: continue
            val applied = CompletableDeferred<Unit>()
            deliver(TxFeedAction.ApplyMixingGroupResum(tally, applied))
            applied.await()
        }
    }

    /**
     * Read every member net of [groupId] (see [runMixingResumWorker]). Null when
     * the group is not a CoinJoin group, its row is gone, or no wallet is bound.
     */
    private suspend fun tallyMixingGroup(groupId: String): MixingGroupTally? {
        if (!groupId.startsWith(MIXING_GROUP_ROWID_PREFIX)) return null
        val walletIdHex = activeWalletIdHex ?: return null
        val existing = txDisplayCacheDao.getEntriesByIds(listOf(groupId)).firstOrNull() ?: return null
        var memberCount = 0
        var presentCount = 0
        var presentSum = 0L
        var after = ""
        while (true) {
            val page = txGroupCacheDao.getGroupMemberTxIdsAfter(groupId, after, MIXING_RESUM_PAGE)
            if (page.isEmpty()) break
            memberCount += page.size
            val nets = source.recordNetsFor(walletIdHex, page)
            for (txid in page) {
                val net = nets[txid] ?: continue
                presentCount++
                presentSum += net
            }
            after = page.last()
            if (page.size < MIXING_RESUM_PAGE) break
        }
        return MixingGroupTally(
            groupId = groupId,
            rowValueAtStart = existing.valueSatoshis,
            rowCountAtStart = existing.transactionAmount,
            memberCount = memberCount,
            presentMemberCount = presentCount,
            presentNetSumDuffs = presentSum
        )
    }

    /**
     * Write one group's re-sum ([tally], read off the collector by
     * [runMixingResumWorker]). Runs on [txPipeline]'s sequential collector, so
     * it never interleaves with a [syncDisplayCache] pass extending the same
     * group. The tally is applied only if the group is as it was when the read
     * began — the row's value and count unchanged and the same number of
     * members. A group that changed meanwhile (a pass grouped new members into
     * it) is queued on [queue] again, so it is re-read rather than overwritten
     * with a sum that misses the new members. Writes only a row whose value or
     * count differs, and only those two columns. Fail-soft: the next reconcile
     * walk retries.
     */
    private suspend fun applyMixingGroupResum(tally: MixingGroupTally, queue: MixingResumQueue) {
        val groupId = tally.groupId
        try {
            val existing = txDisplayCacheDao.getEntriesByIds(listOf(groupId)).firstOrNull() ?: return
            if (existing.valueSatoshis != tally.rowValueAtStart ||
                existing.transactionAmount != tally.rowCountAtStart ||
                txGroupCacheDao.countGroupMembers(groupId) != tally.memberCount
            ) {
                log.info("mixing group {} changed while its members were read; re-summing it again", groupId)
                queue.enqueue(listOf(groupId))
                return
            }
            val missing = tally.memberCount - tally.presentMemberCount
            if (missing > 0 && mixingResumMissingLogged.add(groupId)) {
                log.info(
                    "mixing group {}: {} of {} member(s) are not in the SDK store — the group " +
                        "row keeps its cached value until they arrive",
                    groupId, missing, tally.memberCount
                )
            }
            val plan = planMixingGroupResum(
                existing,
                tally.memberCount,
                tally.presentMemberCount,
                tally.presentNetSumDuffs
            ) ?: return
            txDisplayCacheDao.updateGroupValueAndCount(plan.groupId, plan.valueSatoshis, plan.transactionAmount)
            displayCacheRefreshBus.signalChanged()
            log.info(
                "mixing group {} re-summed from its members' current nets: value {} → {} duffs, " +
                    "count {} → {}",
                groupId, existing.valueSatoshis, plan.valueSatoshis,
                existing.transactionAmount, plan.transactionAmount
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("mixing group {} re-sum failed; the next reconcile walk retries", groupId, t)
        }
    }

    /**
     * Queue a re-sum of every CoinJoin group holding one of [txids] — the store
     * just corrected those records in place. A txid in no group (the common
     * case: not a grouped mixing member) costs one indexed lookup.
     */
    private suspend fun resumMixingGroupsHolding(txids: Set<String>, queue: MixingResumQueue) {
        if (txids.isEmpty()) return
        val groupIds = try {
            txids.toList().chunked(500)
                .flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                .filter { it.wrapperType == TxGroupCacheEntry.TYPE_COINJOIN }
                .mapTo(LinkedHashSet()) { it.groupId }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("group lookup for {} corrected record(s) failed; the next reconcile walk re-sums", txids.size, t)
            return
        }
        queue.enqueue(groupIds)
    }

    private fun ticker(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(refreshIntervalMs)
        }
    }

    /** Full reconcile walks started by this service — the `#n` in their log lines. */
    private val reconcileWalkCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** Record count of the last logged ticker walk; -1 before the first. */
    @Volatile
    private var lastLoggedTickerWalkRecords = -1

    /**
     * One line per finished walk, so a QA log shows whether the reconcile ran
     * and what it covered — before this a successful walk logged nothing, and
     * "never ran" read the same as "ran fine" (D-M-01 §5). Requested walks
     * always log; the 60s ticker logs its first walk, any walk whose record
     * count moved, and any walk that took [SLOW_WALK_LOG_MS] or longer, so a
     * settled wallet does not log once a minute forever but a field log still
     * shows a wallet whose walks are what keeps the process busy.
     */
    private fun logReconcileWalk(walk: Int, requested: Boolean, records: Int, pages: Int, elapsedMs: Long) {
        if (requested || records != lastLoggedTickerWalkRecords || elapsedMs >= SLOW_WALK_LOG_MS) {
            log.info(
                "full reconcile walk #{} ({}) finished: {} records over {} pages in {}ms",
                walk, if (requested) "requested" else "ticker", records, pages, elapsedMs
            )
        }
        if (!requested) lastLoggedTickerWalkRecords = records
    }

    /**
     * The reconcile lane's ticker: DELAY-FIRST, unlike [ticker] — the first
     * full walk waits out [reconcileInitialDelayMs] (see there) and the
     * change feed alone carries the launch window; thereafter one walk per
     * [refreshIntervalMs] preserves the 60s convergence semantics while the
     * app is in the foreground ([appInForeground]). In the background a tick
     * waits until the app returns, so the first walk after that runs at once.
     */
    private fun reconcileTicker(): Flow<Unit> = flow {
        delay(reconcileInitialDelayMs)
        while (true) {
            appInForeground.first { it }
            emit(Unit)
            delay(refreshIntervalMs)
        }
    }

    /**
     * @param fromEngineEvent true when [records] were lifted from the engine's instant
     *        PER-ACCOUNT tx feed rather than the SDK's persisted (wallet-wide, definitive)
     *        `transactions` snapshot — see [planL1DisplaySync]'s
     *        `restampFromDefinitiveRecord`.
     */
    private suspend fun syncDisplayCache(
        records: List<L1TxUiRecord>,
        fromEngineEvent: Boolean = false
    ) {
        if (records.isEmpty()) return
        try {
            // A contact re-resolution request voids every terminal-skip verdict:
            // the post-restore flow must re-resolve rows we previously deemed
            // settled (the negative caches were already busted in the request).
            if (reResolveRequested.compareAndSet(true, false)) {
                terminalResolvedTxids.clear()
            }
            // LIFT still-PENDING records whose IS lock is already PERSISTED
            // ([persistInstantLock]) to INSTANT_LOCKED before planning. The
            // mirror itself never reports the lock (`transactions.context`
            // goes 0→3 without passing 1 and `txos.isInstantLocked` is dead),
            // so without this a record whose InstantLocked event raced the row
            // insert — or a record re-read after a process restart — plans as
            // PENDING and the row shows/keeps "Processing" until the block
            // (observed live: locked in 3s, label stuck ~2.5min). Fail-soft:
            // a failed read simply lifts nothing this pass.
            @Suppress("NAME_SHADOWING")
            val records = run {
                val pendingTxids = records.filter { it.status == L1TxUiStatus.PENDING }.map { it.txidHex }
                if (pendingTxids.isEmpty()) return@run records
                val locked = try {
                    loadPersistedInstantLocks(pendingTxids)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    log.warn("persisted IS-lock read failed; pending statuses unlifted this pass", t)
                    emptySet()
                }
                if (locked.isEmpty()) {
                    records
                } else {
                    records.map {
                        if (it.status == L1TxUiStatus.PENDING && it.txidHex in locked) {
                            it.copy(status = L1TxUiStatus.INSTANT_LOCKED)
                        } else {
                            it
                        }
                    }
                }
            }
            val txids = records.map { it.txidHex }
            // Chunked: SQLite's IN-clause variable cap is 999.
            val grouped = mutableSetOf<String>()
            val existing = mutableMapOf<String, TxDisplayCacheEntry>()
            for (chunk in txids.chunked(500)) {
                txGroupCacheDao.getGroupsForTxIds(chunk)
                    .filter { it.isMultiTxGroupRow }
                    .forEach { grouped += it.txId }
                txDisplayCacheDao.getEntriesByIds(chunk).forEach { existing[it.rowId] = it }
            }

            // Read the current fiat rate once per pass to stamp on any fresh
            // incoming inserts, the same way BlockchainServiceImpl.onCoinsReceived
            // does (getRateSync of the selected currency). Guarded so a null/absent
            // or unparseable rate simply leaves the row's rate null.
            val fiat = runCatching {
                exchangeRatesDao
                    ?.getRateSync(walletUIConfig.getExchangeCurrencyCodeBlocking())
                    ?.fiat
            }.getOrNull()

            // Classify INTERNAL/COINJOIN rows as Platform-funding asset locks so
            // the mislabelled "Internal" row renders the SENT "…Fee" it funded.
            // Only these directions, and OUTGOING records the SDK typed an
            // AssetLock, can be asset-lock funding — a fast app-side
            // Room/DataStore probe per candidate, never blocking the pipeline.
            val kindByTxid = mutableMapOf<String, AssetLockKind>()
            // Txids whose kind could not be decided this pass while their row already
            // shows one: left out of the whole pass (planner, mixing groups, contacts),
            // so the row keeps its title, pill and sign — never relabelled "Internal
            // Transfer" from a failed read — and the next pass tries again.
            val kindUndecided = HashSet<String>()

            // [resolveAssetLockKind], with an undecidable kind ([AssetLockKindUnavailableException])
            // read as "keep the existing row" or, for a row not shown yet, as its fallback
            // kind (a shield lock is born "Shielded transfer", never "Internal Transfer").
            suspend fun probeKind(txidHex: String): AssetLockKind? = try {
                resolveAssetLockKind(txidHex)
            } catch (e: AssetLockKindUnavailableException) {
                if (txidHex in existing) {
                    kindUndecided += txidHex
                    null
                } else {
                    e.fallbackKind
                }
            }

            for (record in records) {
                if (record.txidHex in grouped) continue
                // Terminal rows (CHAINLOCKED + attributed + net-verified — see
                // [terminalResolvedTxids]) have nothing left to learn: skip
                // every resolver probe for them.
                if (record.txidHex in terminalResolvedTxids) continue
                when (record.direction) {
                    L1TxUiDirection.INTERNAL, L1TxUiDirection.COINJOIN ->
                        probeKind(record.txidHex)?.let { kindByTxid[record.txidHex] = it }
                    L1TxUiDirection.INCOMING ->
                        // The unshield/withdraw (AssetUnlock, transactionTypeKind
                        // == 7) is recorded INCOMING. Our OWN pool's payout is a
                        // self-move (relabel "Unshielded", suppress the
                        // coins-received notification); a FOREIGN pool's payout
                        // keeps receive semantics under the same label. Both
                        // classifications are accepted here; a plain external
                        // receive stays "Received" (the resolver returns null).
                        when (val kind = probeKind(record.txidHex)) {
                            AssetLockKind.UNSHIELD,
                            AssetLockKind.UNSHIELD_EXTERNAL -> kindByTxid[record.txidHex] = kind
                            else -> {}
                        }
                    L1TxUiDirection.OUTGOING ->
                        // A restored identity registration, top-up or invite lock
                        // the store walker corrected from INTERNAL/net-0 to the
                        // OUTGOING −(burn + fee) it is. Typed AssetLock only, so a
                        // plain send pays no probe.
                        if (probesOutgoingAssetLockKind(record)) {
                            probeKind(record.txidHex)
                                ?.takeIf { it.appliesToOutgoing }
                                ?.let { kindByTxid[record.txidHex] = it }
                        }
                    else -> {}
                }
            }
            if (kindUndecided.isNotEmpty()) {
                log.info("{} history row(s) keep their asset-lock kind this pass (undecided)", kindUndecided.size)
                grouped += kindUndecided
            }

            // The funding locks' status ("Pending" while in flight). Fail-soft per txid:
            // a failed read leaves the txid out, and its row keeps the status it shows.
            val lockStatusByTxid = HashMap<String, Int?>()
            val readLockStatus = resolveAssetLockStatus
            if (readLockStatus != null) {
                for ((txid, kind) in kindByTxid) {
                    if (!kind.hasFundingLock) continue
                    try {
                        lockStatusByTxid[txid] = readLockStatus(txid)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        log.warn("asset-lock status read failed ({}); the row keeps its status", t.javaClass.simpleName)
                    }
                }
            }

            // The recorded recipient of each Core → Shielded send row (its pill). Fail-soft
            // per txid: a failed read leaves the txid out, and its row keeps its pill.
            val shieldRecipientByTxid = HashMap<String, String?>()
            val readShieldRecipient = resolveShieldRecipient
            if (readShieldRecipient != null) {
                for ((txid, kind) in kindByTxid) {
                    if (!kind.isShieldSend) continue
                    try {
                        shieldRecipientByTxid[txid] = readShieldRecipient(txid)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        log.warn("shield recipient read failed ({}); the row keeps its pill", t.javaClass.simpleName)
                    }
                }
            }

            // ── Historical CoinJoin mixing → per-day "Mixing" group rows ──
            // Wallets that mixed before the CoinJoin feature was removed still
            // hold those transactions, and a restored (post-cutover) dashj
            // wallet never sees them — so without this every historical mixing
            // round rendered as its own scattered "Internal" row. Collapse
            // SDK-discovered mixing txs into the SAME per-day group rows the
            // dashj pipeline builds ("coinjoin_<date>" / TYPE_COINJOIN), so
            // both writers converge on one "Mixing Transactions" row per day.
            // DISPLAY-ONLY — no mixing functionality is involved. Asset-lock-
            // funding records are excluded (a shield funded from the CoinJoin
            // account may return change to it); records already grouped by the
            // dashj rebuild are excluded via [grouped].
            val mixingCandidates = records.filter {
                it.txidHex !in grouped && it.txidHex !in kindByTxid &&
                    (it.direction == L1TxUiDirection.COINJOIN || it.direction == L1TxUiDirection.INTERNAL)
            }
            if (mixingCandidates.isNotEmpty()) {
                val internalTxids = mixingCandidates
                    .filter { it.direction == L1TxUiDirection.INTERNAL }
                    .map { it.txidHex }
                val coinJoinFunded = when {
                    internalTxids.isEmpty() -> emptySet()
                    else -> {
                        val boundWalletId = activeWalletIdHex
                        if (boundWalletId == null) {
                            emptySet()
                        } else {
                            try {
                                source.coinJoinFundedTxids(boundWalletId, internalTxids)
                            } catch (t: Throwable) {
                                if (t is CancellationException) throw t
                                log.warn(
                                    "CoinJoin-account classification probe failed; " +
                                        "internal rows stay ungrouped this pass",
                                    t
                                )
                                emptySet()
                            }
                        }
                    }
                }
                val mixingRecords = mixingCandidates.filter { isHistoricalMixingRecord(it, coinJoinFunded) }
                if (mixingRecords.isNotEmpty()) {
                    val zone = java.time.ZoneId.systemDefault()
                    val groupIds = mixingRecords.map { mixingGroupIdFor(it, zone, nowMs()) }.distinct()
                    // Read, plan and write under the row-write lock: the group upsert
                    // writes whole rows, so a memo saved on a group row in between
                    // would be undone by the row read here.
                    val groupUpdates = displayCacheRefreshBus.rowWrites.withLock {
                        // Memberships were read at the start of the pass. The upgrade
                        // launch seeds groups from dashj under this same lock, so read
                        // them again here: a transaction grouped meanwhile is not added
                        // a second time (that would double its value in the row and
                        // move it behind the group's first member).
                        val groupedMeanwhile = mixingRecords.map { it.txidHex }.chunked(500)
                            .flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                            .filter { it.isMultiTxGroupRow }
                            .mapTo(HashSet()) { it.txId }
                        grouped += groupedMeanwhile
                        val ungrouped = mixingRecords.filter { it.txidHex !in groupedMeanwhile }
                        if (ungrouped.isEmpty()) return@withLock emptyList()
                        val existingGroupRows = groupIds.chunked(500)
                            .flatMap { txDisplayCacheDao.getEntriesByIds(it) }
                            .associateBy { it.rowId }
                        val planned = planMixingGroupUpdates(
                            ungrouped,
                            existingGroupRows,
                            resolveString(R.string.coinjoin_mixing_transactions),
                            zone,
                            nowMs()
                        )
                        val groupEntries = mutableListOf<TxGroupCacheEntry>()
                        for (update in planned) {
                            // Continue sortOrder after any existing members (e.g. a
                            // dashj-era group for the same day gaining SDK-only txs).
                            val startOrder = txGroupCacheDao.getGroupEntries(update.groupId).size
                            update.newMemberTxids.forEachIndexed { index, txid ->
                                groupEntries += TxGroupCacheEntry(
                                    groupId = update.groupId,
                                    txId = txid,
                                    wrapperType = TxGroupCacheEntry.TYPE_COINJOIN,
                                    groupDate = update.groupDateIso,
                                    sortOrder = startOrder + index
                                )
                            }
                        }
                        // ONE transaction: memberships (later passes must see these
                        // txids as grouped), the group row in, the scattered individual
                        // member rows out. A membership committed without its group
                        // row would hide the transaction from every later pass.
                        txDisplayCacheDao.upsertGroupRowsWithMemberships(
                            memberships = groupEntries,
                            rows = planned.map { it.row },
                            removeRowIds = planned.flatMap { it.newMemberTxids }
                        )
                        planned
                    }
                    // For the rest of this pass mixing members behave like any
                    // other grouped tx: the contact loop and the planner skip them.
                    grouped += groupUpdates.flatMap { it.newMemberTxids }
                    if (groupUpdates.isNotEmpty()) {
                        displayCacheRefreshBus.signalChanged()
                        log.info(
                            "historical mixing display grouping: {} tx(s) collapsed into {} per-day group row(s)",
                            groupUpdates.sumOf { it.newMemberTxids.size }, groupUpdates.size
                        )
                        // The groups this pass extended take the rate of their latest
                        // rated transaction now; every group does when a walk completes.
                        reconcileMixingGroupRatesSafely(groupUpdates.map { it.groupId })
                    }
                }
            }

            // Resolve the DIP-15 DashPay contact per row so the list shows the
            // contact avatar (and the SENT badge for a send the SDK marked
            // INCOMING) instead of a bare direction icon — the SDK L1 view is not
            // friendship-keychain aware. A fast app-side probe (held-wallet lookup
            // + the dashj resolver + one Room read), positive-cached in the
            // resolver so an already-attributed row is not re-walked each tick.
            // Asset-lock funding rows are Platform self-moves, never contact
            // payments, so they are skipped. Fail-soft: a null keeps the plain row.
            val contactByTxid = mutableMapOf<String, ResolvedTxContact>()
            for (record in records) {
                if (record.txidHex in grouped || record.txidHex in kindByTxid) continue
                if (record.txidHex in terminalResolvedTxids) continue
                // Live DIP-15 resolution first; when it fails (post-restore the
                // friendship keychains lag behind — identity not loaded yet, tx not
                // yet in the SDK store, keychain not re-provisioned) fall back to the
                // contact identity STAMPED ON THE CACHED ROW: a row that already
                // carries contactUserId is proof of attribution (a tx's contact never
                // changes), and without this fallback the whole authoritative-contact
                // re-plan below was silently skipped after a restore/restart — the
                // verified on-device hole that left dashj's fee-only −260 rewrite of
                // a −0.4 contact send uncorrected for minutes.
                val contact = resolveContact(record.txidHex)
                    ?: existing[record.txidHex]?.let { row ->
                        val userId = row.contactUserId
                        val username = row.contactUsername
                        if (userId != null && username != null) {
                            ResolvedTxContact(
                                username = username,
                                displayName = row.contactDisplayName,
                                avatarUrl = row.contactAvatarUrl,
                                userId = userId
                            )
                        } else {
                            null
                        }
                    }
                contact?.let { contactByTxid[record.txidHex] = it }
            }

            // Authoritative signed wallet net per CONTACT txid — the source of truth
            // for its direction/amount (the SDK record's own net is wrong for a
            // friendship send). Two sources, picked per tx by CONFIRMATION state:
            // - CONFIRMED/IS-locked tx → the RESTART-SAFE TXO-derived net (spent-TXO
            //   marks are guaranteed written by then, and signedNetsFor excludes the
            //   watch-only external friendship account, so it is immune to the
            //   +payment pollution a stale engine event could carry). This also
            //   re-corrects rows after an app restart, when the engine map is empty.
            // - Still-PENDING tx → the LIVE engine net only (pre-lock the TXO table
            //   may hold the +change output while the spent marks are missing, so a
            //   TXO net computed now could read POSITIVE for a send — never trust it
            //   before the lock/block lands).
            // Non-contact rows are never given a net (planL1TxRow only consults it
            // when a contact is present), so they are unaffected. A contact tx with
            // NO resolvable net is logged (once per txid per process): its cached
            // direction/amount cannot be verified or corrected this pass.
            val signedNetByTxid = HashMap<String, Long>()
            val statusByTxid = records.associate { it.txidHex to it.status }
            val confirmedContactTxids = contactByTxid.keys.filterTo(mutableSetOf()) {
                statusByTxid[it] != L1TxUiStatus.PENDING
            }
            if (confirmedContactTxids.isNotEmpty()) {
                resolveWalletNets(confirmedContactTxids)
                    .forEach { (txid, net) -> signedNetByTxid[txid] = net }
            }
            for (txid in contactByTxid.keys) {
                val txoNet = signedNetByTxid[txid] // TXO-derived (confirmed txs only)
                val liveNet = engineNetByTxid[txid]
                when {
                    // Both known → the CONFIRMED TXO-derived net wins outright.
                    // It is only ever computed for confirmed/IS-locked txs (spent
                    // marks guaranteed written, watch-only foreign rows excluded),
                    // so it is direction-true for BOTH shapes the live net can get
                    // wrong: a stale +payment engine sibling on a send, AND a
                    // watch-only −spend sibling on a receive (verified live, S21
                    // 11.10.74: minOf here kept a contact's −0.2 watch-only spend
                    // over the true +0.5 receive net, pinning the poisoned row for
                    // the whole process lifetime).
                    txoNet != null -> { /* already stored */ }
                    liveNet != null -> signedNetByTxid[txid] = liveNet
                    else -> if (noNetWarnedTxids.add(txid)) {
                        log.warn(
                            "contact tx {} has no authoritative signed net (no TXO-derived net, no " +
                                "live engine event) — cached row (value={} duffs, iconType={}) cannot " +
                                "be verified or corrected this pass; will keep retrying",
                            txid, existing[txid]?.valueSatoshis, existing[txid]?.iconType
                        )
                    }
                }
            }

            // Presentable metadata for the rows this pass will INSERT — the build-time
            // join. Existing rows are deliberately excluded: their late-arriving
            // metadata is decorated by the metadata-change observer
            // ([TxDisplayCacheService]), which works off the display row by txid.
            // Fail-soft: a failed read inserts the rows bare, and that same observer
            // (every launch re-emits the full metadata map) converges them.
            val insertTxids = records.mapNotNull { r ->
                r.txidHex.takeIf { it !in grouped && it !in existing }
            }
            val metadataByTxid = if (insertTxids.isEmpty()) {
                emptyMap()
            } else {
                try {
                    resolveMetadata(insertTxids)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    log.warn("presentable metadata read failed; rows insert undecorated this pass", t)
                    emptyMap()
                }
            }

            // Fail-soft like the metadata read: without the stored rates the rows keep
            // the current-rate rules this pass, and the next pass reads again.
            val storedRateByTxid = try {
                resolveStoredRates(records.mapNotNull { r -> r.txidHex.takeIf { it !in grouped } })
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("stored exchange rate read failed; rows keep their rates this pass", t)
                emptyMap()
            }

            // Sends the old both-siblings rule labelled "Internal" (it took any
            // two-account tx for a self-transfer). Definitive feed only; never
            // contact or asset-lock rows, nor grouped ones. A self-transfer the
            // event path could not prove in time needs nothing here: the walker
            // serves an OUTGOING record whose net is exactly −fee as INTERNAL
            // ([feeOnlySendAsInternal]), which re-shapes its plain row.
            // - A cached "Internal" row with an OUTGOING record is asked
            //   [resolveSelfTransfer]: disproved, it is re-stamped as the send it
            //   is ([provenSendTxids]); proved, it is not asked again
            //   ([provenSelfTransferTxids]); unanswered, nothing changes and the
            //   next pass asks again.
            val provenSendTxids = HashSet<String>()
            if (!fromEngineEvent) {
                val internalTitle = resolveString(R.string.transaction_row_status_sent_internally)
                for (record in records) {
                    val txid = record.txidHex
                    if (record.direction != L1TxUiDirection.OUTGOING ||
                        txid in grouped || kindByTxid[txid] != null || txid in contactByTxid
                    ) {
                        continue
                    }
                    val row = existing[txid] ?: continue
                    if (row.contactUserId != null || row.title != internalTitle ||
                        txid in provenSelfTransferTxids
                    ) {
                        continue
                    }
                    when (resolveSelfTransfer(txid)) {
                        true -> provenSelfTransferTxids += txid
                        false -> {
                            log.info(
                                "tx {} shown as Internal pays outside this wallet — re-stamping it as a send",
                                txid
                            )
                            provenSendTxids += txid
                        }
                        null -> Unit
                    }
                }
            }
            val plan = planL1DisplaySync(
                records, existing, grouped, resolveString, nowMs(),
                incomingFiatCode = fiat?.currencyCode,
                incomingFiatValue = fiat?.value,
                kindByTxid = kindByTxid,
                contactByTxid = contactByTxid,
                signedNetByTxid = signedNetByTxid,
                metadataByTxid = metadataByTxid,
                storedRateByTxid = storedRateByTxid,
                restampFromDefinitiveRecord = !fromEngineEvent,
                lockStatusByTxid = lockStatusByTxid,
                shieldRecipientByTxid = shieldRecipientByTxid,
                provenSendTxids = provenSendTxids
            )
            // Rows whose planned update was left for the next pass (see below).
            var skippedRowIds: Set<String> = emptySet()
            if (plan.inserts.isNotEmpty() || plan.updates.isNotEmpty()) {
                // The updates were planned from rows read at the start of this pass. A
                // memo, service tag or decoration may have been saved since, and an
                // update is a whole-row upsert, so under the row-write lock each row is
                // read again and one that changed is left for the next pass.
                var insertedCount = 0
                var insertedRowIds: Set<String> = emptySet()
                val updates = displayCacheRefreshBus.rowWrites.withLock {
                    val current = HashMap<String, TxDisplayCacheEntry>(plan.updates.size)
                    for (chunk in (plan.updates + plan.inserts).map { it.rowId }.chunked(500)) {
                        txDisplayCacheDao.getEntriesByIds(chunk).forEach { current[it.rowId] = it }
                    }
                    // An insert is an upsert too: a row that appeared since the read
                    // (the upgrade launch seeds the history from dashj) is not replaced.
                    // Nor is a row inserted for a transaction that became a member of a
                    // mixing group since the pass read the memberships (the same seed):
                    // its group row already stands for it.
                    val groupedMeanwhile = plan.inserts.map { it.rowId }.chunked(500)
                        .flatMap { txGroupCacheDao.getGroupsForTxIds(it) }
                        .filter { it.isMultiTxGroupRow }
                        .mapTo(HashSet()) { it.txId }
                    val insertsAsPlanned = plan.inserts.filter { it.rowId !in current && it.rowId !in groupedMeanwhile }
                    // The memo and service tag as they are NOW. The plan joined the
                    // metadata read before this pass suspended; a memo saved since
                    // found no row to decorate, and nothing delivers it again. Read
                    // under the lock, an edit either is in this read or finds the row.
                    // Null when the read fails: nothing is inserted then. A row written
                    // with the planned metadata would keep it, as later passes do not
                    // decorate a row that exists; left out, the next reconcile walk
                    // inserts it. A transaction absent from a read that succeeded has
                    // no memo, service tag or icon now (one cleared since the plan
                    // included).
                    val metadataNow = if (insertsAsPlanned.isEmpty()) {
                        null
                    } else {
                        try {
                            resolveMetadata(insertsAsPlanned.map { it.rowId })
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            log.warn("presentable metadata re-read failed; inserts left for the next pass", t)
                            null
                        }
                    }
                    val inserts = if (metadataNow == null) {
                        emptyList()
                    } else {
                        insertsWithCurrentMetadata(insertsAsPlanned, metadataNow)
                    }
                    insertedCount = inserts.size
                    insertedRowIds = inserts.mapTo(HashSet()) { it.rowId }
                    updatesOfUnchangedRows(plan.updates, existing, current).also { unchanged ->
                        if (inserts.isNotEmpty() || unchanged.isNotEmpty()) {
                            txDisplayCacheDao.insertAll(inserts + unchanged)
                        }
                    }
                }
                if (updates.size != plan.updates.size || insertedCount != plan.inserts.size) {
                    // Updates left for the next pass, and inserts dropped because their
                    // row had appeared: neither wrote this pass's plan.
                    val written = updates.mapTo(HashSet(insertedRowIds)) { it.rowId }
                    skippedRowIds = (plan.updates + plan.inserts)
                        .mapNotNullTo(HashSet()) { it.rowId.takeIf { id -> id !in written } }
                }
                if (insertedCount > 0 || updates.isNotEmpty()) {
                    // Force the reactive readers to refresh even if Room's tracker misses the write.
                    displayCacheRefreshBus.signalChanged()
                }
                log.info(
                    "cutover UI display sync: {} SDK records → {} inserts, {} status updates ({} left for the " +
                        "next pass, changed since read)",
                    records.size, insertedCount, updates.size,
                    plan.updates.size - updates.size + plan.inserts.size - insertedCount
                )
            }
            for ((txidHex, duffs) in plan.notifyIncoming) {
                if (!notifiedTxIds.add(txidHex)) continue // once per txid per process
                if (fromEngineEvent) {
                    // The engine's Detected events are PER-ACCOUNT: a wallet-
                    // internal tx (account sweep) emits an OUTGOING sibling for
                    // the same txid moments before/after this incoming one.
                    // Defer the push through a short grace so the sibling can
                    // cancel it ([handleTxEvent]) — a shown notification for
                    // the user's own funds cannot be retracted. The row itself
                    // already rendered instantly; only the push waits.
                    scheduleDeferredCoinsReceivedNotify(txidHex, duffs)
                } else {
                    log.info("SDK-discovered receive {} ({} duffs) — notifying", txidHex, duffs)
                    runCatching { notifyCoinsReceived(duffs) }
                        .onFailure { log.warn("coins-received notification failed for {}", txidHex, it) }
                }
            }

            // Mark rows now TERMINAL for resolution: CHAINLOCKED, contact-
            // attributed AND direction/amount verified against an authoritative
            // signed net this pass (the re-plan block just ran for them, so the
            // cached row equals the plan). Later passes skip their resolver
            // probes entirely; requestContactReResolution clears the set.
            for (record in records) {
                if (record.status != L1TxUiStatus.CHAINLOCKED) continue
                if (record.txidHex !in contactByTxid) continue
                // Its correction was not written this pass, so the cached row does
                // not equal the plan yet: the next pass must resolve it again.
                if (record.txidHex in skippedRowIds) continue
                if (signedNetByTxid.containsKey(record.txidHex)) {
                    terminalResolvedTxids += record.txidHex
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.error("cutover UI display sync pass failed", t)
        }
    }

    companion object {
        /**
         * How long a LIVE receive-address read waits for the SDK wallet to bind
         * before giving up and letting the caller fail closed. Covers a normal
         * post-cutover bind (sub-second once the engine is up) and a retrying one,
         * without leaving a screen apparently hung.
         */
        internal const val BINDING_WAIT_MS = 5_000L

        /** Poll granularity for [BINDING_WAIT_MS]. */
        internal const val BINDING_POLL_MS = 50L

        /**
         * How long [cutoverOwnershipCommittedBlocking] waits on the persisted
         * cutover state before failing closed. Only ever paid before the gate
         * collector's first emission, against a DataStore read that is served
         * from memory after the first one — generous enough that a slow cold
         * read resolves rather than guesses.
         */
        internal const val OWNERSHIP_WAIT_MS = 2_000L

        internal const val REFRESH_INTERVAL_MS = 60_000L

        /**
         * How long after an app-armed SPV rescan the last-known-balance
         * persist stays held ([rescanRecentlyArmed]). Sized to cover the
         * arm→engine-reflects latency with margin (the watermark rewind
         * lands on a filter-loop tick — 9–60s observed in the field), after
         * which the ordinary not-caught-up gate carries the hold for the
         * replay's whole duration. Over-holding only delays refreshing the
         * launch seed; under-holding re-opens the partial-persist window.
         */
        internal const val RESCAN_ARM_PERSIST_HOLD_MS = 5 * 60_000L

        /**
         * One retry's grace for the TXO mirror to persist a just-detected tx
         * before a NEGATIVE engine event is accepted at face value (see
         * [handleTxEvent]'s owned-involvement validation). Only negative
         * events with an unanswered probe ever wait, and only once.
         */
        internal const val NEGATIVE_EVENT_MIRROR_RETRY_MS = 400L

        /** Group members read per keyset page by [tallyMixingGroup] (also its record-read batch). */
        internal const val MIXING_RESUM_PAGE = 500

        /** Grace before an activation's first full reconcile walk — see [reconcileInitialDelayMs]. */
        internal const val RECONCILE_INITIAL_DELAY_MS = 10_000L

        /** A ticker walk this slow is always logged — see [logReconcileWalk]. */
        internal const val SLOW_WALK_LOG_MS = 10_000L
        internal const val WALLET_BIND_RETRY_MS = 5_000L
        /** Backoff before re-collecting the merged tx feed after an exception. */
        internal const val TX_FEED_RETRY_MS = 5_000L
        /** [seenEventDirections] cap — eldest-evicted; ~64 chars/txid keeps this a few KB. */
        internal const val SEEN_TX_DIRECTIONS_MAX = 1_000

        /**
         * Grace before an engine-event-born coins-received push fires
         * ([scheduleDeferredCoinsReceivedNotify]) — long enough for the
         * OUTGOING sibling of a wallet-internal tx to arrive and cancel it
         * (the engine emits the per-account pair back-to-back while
         * processing one tx, so the real gap is milliseconds), short enough
         * that a genuine receive's push still feels immediate. The display
         * row itself never waits.
         */
        internal const val SELF_SPEND_NOTIFY_GRACE_MS = 2_000L

        /** [terminalResolvedTxids] cap — eldest-evicted (an evicted row just re-verifies, idempotent). */
        internal const val TERMINAL_RESOLVED_MAX = 4_096

        /**
         * Retention for persisted IS locks ([persistInstantLock]) — locks are
         * only NEEDED for the pre-block window (~minutes; the mirror records
         * finality itself once the block lands), so 7 days is deep margin for
         * a chainlock stall while keeping the table a handful of rows.
         */
        internal const val IS_LOCK_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        /** Insertion-ordered set that evicts its eldest entry beyond [maxSize]. */
        private fun boundedSet(maxSize: Int): MutableSet<String> =
            java.util.Collections.newSetFromMap(
                object : LinkedHashMap<String, Boolean>() {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
                        size > maxSize
                }
            )

        private val log = LoggerFactory.getLogger(CutoverUiDataService::class.java)
    }
}
