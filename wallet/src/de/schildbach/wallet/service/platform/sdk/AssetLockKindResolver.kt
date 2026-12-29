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

import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import de.schildbach.wallet.Constants
import org.bitcoinj.core.Base58
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.evolution.AssetLockTransaction
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Platform-funding role of an L1 asset-lock transaction the wallet
 * authored. Post-cutover these are recorded by the SDK as INTERNAL moves
 * (they spend the wallet's own transparent UTXOs into an asset lock), so
 * without this classification the home-screen list and detail sheet
 * mislabel them "Internal"/"mixing" instead of the Platform action they
 * funded.
 */
enum class AssetLockKind {
    UPGRADE, TOPUP, INVITE, SHIELD,

    /**
     * A lock funding a Platform ADDRESS (`AssetLockFundingType::AssetLockAddressTopUp`):
     * the Core → Platform External Send to a third-party payee. Product decision
     * (2026-11-06): a send — sent arrow and amount, titled "Platform". A restored
     * wallet's lock that funded one of its OWN Platform addresses reads the same
     * way; the funding type cannot tell the two apart.
     */
    PLATFORM,

    /**
     * A shield lock (`AssetLockFundingType::AssetLockShieldedAddressTopUp`) whose Orchard
     * recipient is ANOTHER wallet: the Core → Shielded External Send to a third-party
     * payee (dashwallet-ios parity): a send — sent arrow, signed amount, titled "Sending"
     * until Platform consumes the lock and "Sent" after, the shortened recipient as its
     * pill. The funding type (5) cannot tell own from third-party, so this comes from the
     * lock's SDK-recorded recipient differing from the wallet's default Orchard address
     * ([classifyShieldLock]).
     */
    SHIELD_EXTERNAL,

    /**
     * A shield lock the SDK recorded no (well-formed) Orchard recipient for (a lock
     * tracked before the SDK recorded recipients, or recovered from the chain): titled
     * "Shielded transfer", signed — never "Internal Transfer", which would hide a payment
     * ([classifyShieldLock]).
     */
    SHIELD_UNDECIDED,

    /**
     * An unbound identity top-up lock (`IDENTITY_TOP_UP_NOT_BOUND`) whose recorded recipient
     * (`asset_locks.identityRecipientId`) is NOT one of the wallet's identities: the Core →
     * Identity External Send to someone else's identity (dashwallet-ios #1519): a send — sent
     * arrow, "Sending" until Platform consumes the lock and "Sent" after, the shortened identity
     * id as its pill ([classifyIdentityTopUpLock]).
     */
    TOPUP_EXTERNAL,

    /**
     * An unbound identity top-up lock whose recorded recipient cannot be told own or someone
     * else's now (the wallet's identities cannot be read): titled "Identity transfer", neither a
     * payment nor an own top-up ([classifyIdentityTopUpLock]).
     */
    TOPUP_UNDECIDED,

    /** An AssetUnlock THIS wallet's shielded pool paid out — a self-move. */
    UNSHIELD,

    /**
     * An AssetUnlock paying this wallet that this wallet's pool did not
     * author — at the Core level a plain incoming payment, and it must keep
     * receive semantics (green inbound arrow, coins-received notification).
     * It carries no source: a Platform address withdrawal, a Platform identity
     * credit withdrawal (evonode rewards included) or a foreign pool's
     * unshield, so the row is titled plain "Withdrawal" (2026-11-08). Field
     * case: a tester funded a different seed in a desktop wallet, shielded
     * there, and unshielded a piece back to this wallet — the unconditional
     * kind-7 → self-move treatment relabelled a genuine external receive.
     */
    UNSHIELD_EXTERNAL
}

/**
 * The asset-lock kind of a txid could not be decided this time: a read the
 * classification needs failed, or (for a shield lock) the wallet's default Orchard
 * address cannot be read now. Callers keep what a row already shows and try again
 * on the next pass. [fallbackKind] is what a row that shows nothing yet may be born as —
 * [AssetLockKind.SHIELD_UNDECIDED] for a known shield lock (never "Internal Transfer"),
 * null when not even that is known. Carries no txid or address.
 */
class AssetLockKindUnavailableException(
    val fallbackKind: AssetLockKind?,
    cause: Throwable? = null
) : Exception("asset-lock kind unavailable", cause)

/**
 * A Core → Shielded asset lock as the history shows it: its recorded recipient in display
 * form (null when the SDK recorded none), the lock amount (the shielded pool fee
 * included) and the max `statusRaw` over its outpoints. Address and amount: never logged.
 */
data class ShieldLockDetail(
    val recipientAddress: String?,
    val amountDuffs: Long,
    val maxStatusRaw: Int?
) {
    override fun toString(): String =
        "ShieldLockDetail(recipientRecorded=${recipientAddress != null}, status=$maxStatusRaw)"
}

/**
 * SDK `transactions.transactionTypeKind` value for an AssetUnlock — the
 * unshield/withdraw self-move. It has NO `asset_locks` row and the SDK
 * records it as an INCOMING transfer, so it is classified from the
 * transactions table rather than the funding-type table.
 */
private const val ASSET_UNLOCK_TRANSACTION_KIND = TX_TYPE_KIND_ASSET_UNLOCK

/**
 * `ShieldedActivityKind::tag` values (see [org.dashfoundation.dashsdk
 * .persistence.entities.ShieldedActivityEntity]) for the two activity kinds
 * this wallet writes when ITS OWN pool pays out to a Core address. Activity
 * rows are derived from the wallet's own notes/nullifiers, so a foreign
 * unshield writes none — their presence is the ownership evidence behind
 * [AssetLockKind.UNSHIELD] vs [AssetLockKind.UNSHIELD_EXTERNAL].
 */
private const val SHIELDED_ACTIVITY_TAG_UNSHIELD = 4
private const val SHIELDED_ACTIVITY_TAG_WITHDRAWAL = 5

/**
 * SDK `asset_locks.fundingType` values (see the DAO seam doc): the durable
 * classification the wallet falls back to when the app-side records did not
 * capture the funding txid (e.g. after a reinstall/restore).
 */
private const val FUNDING_TYPE_UPGRADE = 0
private const val FUNDING_TYPE_TOPUP_A = 1
private const val FUNDING_TYPE_TOPUP_B = 2
private const val FUNDING_TYPE_INVITATION = 3
private const val FUNDING_TYPE_PLATFORM_ADDRESS = ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP
private const val FUNDING_TYPE_SHIELD = 5

/** Table for the allocation-free hex encoders below (lowercase, the app-wide convention). */
private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/**
 * Allocation-lean lowercase hex of [bytes] in WIRE order — a table-driven
 * single pass replacing the former per-byte `"%02x".format(it)` lambda
 * (which allocated a Formatter + String per byte; measured as a top cost
 * of the 10s parity probe's full-table hex keying on large wallets).
 */
internal fun wireHexOf(bytes: ByteArray): String {
    val out = CharArray(bytes.size * 2)
    var i = 0
    for (b in bytes) {
        val v = b.toInt() and 0xff
        out[i++] = HEX_DIGITS[v ushr 4]
        out[i++] = HEX_DIGITS[v and 0x0f]
    }
    return String(out)
}

/**
 * Convert a 32-byte WIRE-order txid (e.g. [org.dashfoundation.dashsdk.wallet.TrackedAssetLock.outpointTxid])
 * to DISPLAY-order (byte-reversed) lowercase hex — the `Sha256Hash.toString()`
 * / `tx_display_cache` rowId / `ASSET_LOCK_TXID` convention the resolver keys on.
 * Table-driven reverse iteration: no `reversedArray()` copy, no per-byte format.
 */
internal fun displayHexOf(wireTxid: ByteArray): String {
    val out = CharArray(wireTxid.size * 2)
    var i = 0
    for (j in wireTxid.indices.reversed()) {
        val v = wireTxid[j].toInt() and 0xff
        out[i++] = HEX_DIGITS[v ushr 4]
        out[i++] = HEX_DIGITS[v and 0x0f]
    }
    return String(out)
}

/**
 * Parse lowercase/uppercase hex into bytes, or null when malformed. The inverse
 * of [wireHexOf]; callers reverse for display→wire conversion.
 */
internal fun hexToBytesOrNull(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(hex[2 * i], 16)
        val lo = Character.digit(hex[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/**
 * Bounded, TTL'd NEGATIVE resolution cache keyed by display txid hex — the
 * fix for the resolver N+1 on the 60s display-sync tick: a row that resolved
 * to "no match" was re-probed (Room/DataStore reads) on EVERY tick, so a
 * large wallet paid thousands of queries a minute forever. A negative entry
 * suppresses the re-probe until it is explicitly removed ([remove]/[clear] —
 * the authoring/seed and contact re-resolution busting paths) or its TTL
 * lapses (the conservative belt: even a missed busting signal self-heals in
 * [ttlMs], so a post-restore state can never be pinned wrong permanently).
 * Access-ordered LRU capped at [maxSize]. Thread-safe.
 */
internal class NegativeTxidCache(
    private val maxSize: Int = DEFAULT_MAX_SIZE,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val entries = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean =
            size > maxSize
    }

    @Synchronized
    fun isNegative(key: String): Boolean {
        val at = entries[key] ?: return false
        if (nowMs() - at > ttlMs) {
            entries.remove(key)
            return false
        }
        return true
    }

    @Synchronized
    fun markNegative(key: String) {
        entries[key] = nowMs()
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)
    }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        internal const val DEFAULT_MAX_SIZE = 2048
        internal const val DEFAULT_TTL_MS = 10 * 60_000L
    }
}

/**
 * Classifies an L1 txid as a Platform-funding asset lock the app-side
 * records already know about — the SDK's neutral L1 view cannot tell an
 * identity-funding / top-up / invite asset lock apart from a plain internal
 * move, but the wallet persisted the funding txid when it authored the spend:
 * - identity funding → [BlockchainIdentityConfig.ASSET_LOCK_TXID] (the
 *   DataStore key, stored as `Sha256Hash.toString()` = lowercase display hex);
 * - top-up → a [TopUp] row keyed by the top-up asset-lock txid;
 * - invite → an [Invitation] row carrying the funding txid.
 *
 * Each probe is a fast Room / DataStore read; a null return means "not a
 * known asset lock" (the row stays a plain internal move). A read error is
 * "undecided" ([kindForOrThrow] throws [AssetLockKindUnavailableException]),
 * so the history keeps what a row shows rather than relabelling it.
 *
 * A Core → Shielded lock (funding type 5) is told apart by whose Orchard
 * address it pays ([classifyShieldLock]): the SDK's recorded recipient
 * (`asset_locks.shieldedRecipientRaw43`, written in the same changeset as the
 * lock row, before the lock is broadcast) against the wallet's CURRENT default
 * Orchard address, read live when the row is built — the app keeps no record of
 * its own, so nothing of a wiped wallet can outlive the wipe.
 */
@Singleton
class AssetLockKindResolver internal constructor(
    private val blockchainIdentityConfig: BlockchainIdentityConfig,
    private val topUpsDao: TopUpsDao,
    private val invitationsDao: InvitationsDao,
    /**
     * The SDK lifecycle owner — the ONLY handle the resolver has on the SDK
     * Room DB ([DashSdkService.databaseOrNull]), the same accessor
     * [DashSdkCutoverUiSource] reads. Used read-only for the durable
     * asset-lock/transaction-kind probes (`assetLockDao()` / `transactionDao()`).
     * `databaseOrNull()` is a non-blocking snapshot: null before the SDK has
     * started, in which case the SDK probes are skipped and only the app-side
     * records classify the row (fail-closed to the pre-SDK behaviour).
     */
    private val sdkService: DashSdkService,
    /**
     * The default (account 0) raw Orchard address of the SDK wallet [walletId], or null
     * when it cannot be read now (the SDK manager is not up, or the wallet has no bound
     * shielded account). May throw. Never triggers an SDK bring-up.
     */
    private val defaultShieldedAddress: suspend (walletId: ByteArray) -> ByteArray? = { walletId ->
        sdkService.walletManagerOrNull()?.shieldedDefaultAddress(walletId, 0)
    },
    /** The DIP-18 HRP of this network's shielded addresses, read lazily. */
    private val shieldedDisplayHrp: () -> String = { shieldedHrp(toSdkNetwork(Constants.NETWORK_PARAMETERS)) },
    /**
     * The identity ids the SDK wallet [walletIdHex] manages (watched identities excluded), or
     * null when they cannot be read now (the SDK manager is not up or the wallet is not
     * loaded). May throw. Never triggers an SDK bring-up.
     */
    private val managedIdentityIds: suspend (walletIdHex: String) -> List<ByteArray>? = { walletIdHex ->
        sdkService.walletManagerOrNull()?.wallets?.value?.get(walletIdHex)
            ?.inMemoryIdentityStates()?.filter { !it.watched }?.map { it.identityId }
    }
) {
    @Inject
    constructor(
        blockchainIdentityConfig: BlockchainIdentityConfig,
        topUpsDao: TopUpsDao,
        invitationsDao: InvitationsDao,
        sdkService: DashSdkService
    ) : this(
        blockchainIdentityConfig,
        topUpsDao,
        invitationsDao,
        sdkService,
        defaultShieldedAddress = { walletId -> sdkService.walletManagerOrNull()?.shieldedDefaultAddress(walletId, 0) }
    )

    /**
     * Process-lifetime, in-memory seed of the asset-lock kind, keyed by the
     * DISPLAY-order (byte-reversed) lowercase txid hex. The authoring paths
     * ([SdkTransparentUsernameCreation], [SdkTransparentTopUp]) call [seed] the
     * instant the asset-lock txid becomes known — synchronously, in the same
     * turn that inserts the tx into the engine feed — so the FIRST
     * classification of a freshly created asset lock already carries the right
     * kind. Without it the DataStore/Room persist ([BlockchainIdentityConfig.
     * ASSET_LOCK_TXID] / [TopUpsDao]) races the feed: the first insert sees no
     * record and classifies the row `sent_internally` ("Internal"), then a
     * later pass re-labels it ("Upgrade") — a visible flip. Checked BEFORE the
     * DataStore/Room probes; never evicted (a few 32-byte keys per process).
     */
    private val seeded = ConcurrentHashMap<String, AssetLockKind>()

    /**
     * Bounded/TTL'd negative cache: txids the FULL probe chain (including the
     * SDK-DB probes) classified as "not a known asset lock". Without it every
     * 60s display-sync tick re-ran the DataStore + up to four Room probes per
     * internal/incoming row forever (the resolver N+1). Entries are only
     * written when the SDK DB was available (all probes actually ran) and are
     * busted by [seed] (the authoring path learning the kind) or the TTL
     * (post-restore rows that gain an app-side record later re-probe within
     * [NegativeTxidCache.DEFAULT_TTL_MS]).
     */
    private val negative = NegativeTxidCache()

    /**
     * Seed the [kind] for [displayHex] (DISPLAY-order txid hex, any case) so
     * the very first [kindFor] on it returns [kind] without waiting for the
     * DataStore/Room persist to land. Idempotent; keyed lowercase to match
     * [kindFor]'s normalization. Also busts any stale negative-cache entry
     * (belt only — [seeded] is consulted before the negative cache anyway).
     */
    fun seed(displayHex: String, kind: AssetLockKind) {
        val hex = displayHex.lowercase()
        seeded[hex] = kind
        negative.remove(hex)
    }

    /**
     * [kindForOrThrow], with an undecidable kind read as its
     * [AssetLockKindUnavailableException.fallbackKind]: null (a plain move) for a failed
     * read, [AssetLockKind.SHIELD_UNDECIDED] for a shield lock whose owner cannot be
     * told now — never the own-pool [AssetLockKind.SHIELD].
     *
     * @param txDisplayHex DISPLAY-order (byte-reversed) txid hex — the same
     *   convention `tx_display_cache` rowIds and `Sha256Hash.toString()` use.
     */
    suspend fun kindFor(txDisplayHex: String): AssetLockKind? = try {
        kindForOrThrow(txDisplayHex)
    } catch (e: AssetLockKindUnavailableException) {
        e.fallbackKind
    }

    /**
     * The asset-lock kind of [txDisplayHex], or null when it is not a known asset lock.
     * THROWS [AssetLockKindUnavailableException] when it cannot be decided now — a read
     * failed, or a shield lock's owner cannot be told yet — so a history row keeps the
     * kind it shows instead of falling back to "Internal Transfer".
     */
    suspend fun kindForOrThrow(txDisplayHex: String): AssetLockKind? {
        val hex = txDisplayHex.lowercase()
        if (hex.length != 64 || !hex.all { it.isDigit() || it in 'a'..'f' }) return null
        // In-memory seed first — the authoring path recorded the kind
        // synchronously, so this beats the DataStore/Room persist race that
        // otherwise mislabels the first insert "Internal".
        seeded[hex]?.let { return it }
        // A recent full-probe "not an asset lock" verdict: skip the DataStore
        // + Room probe chain this pass (see [negative]).
        if (negative.isNegative(hex)) return null
        return try {
            // The SDK Room DB snapshot (null until the SDK has started) — the
            // durable transaction-kind / funding-type probes read from it.
            val db = sdkService.databaseOrNull()

            // Whether the SDK has RECORDED this tx in its `transactions` ledger
            // yet (nullable Int: the typed kind, or null when the tx is absent).
            // A null here is NOT "definitely not an asset lock" — it is "the SDK
            // wallet-changeset callback has not persisted this tx yet" (a fresh
            // broadcast, or one the engine has not synced). It gates the negative
            // cache below so a still-pending classification is never pinned.
            val txKind = db?.transactionDao()?.transactionKindForDisplayTxid(hex)

            // UNSHIELD FIRST — the AssetUnlock (withdraw/unshield) has NO
            // asset_locks row and the SDK records it as an INCOMING transfer,
            // so neither the app-side records nor fundingTypeForTxid below can
            // see it. It is classified only from the transactions table — and
            // the tx shape alone cannot say WHOSE pool paid: that comes from
            // this wallet's own shielded activity (see [isOwnUnshield]).
            if (txKind == ASSET_UNLOCK_TRANSACTION_KIND) {
                return if (db != null && isOwnUnshield(db, hex)) {
                    AssetLockKind.UNSHIELD
                } else {
                    // No ownership evidence (including any read failure):
                    // fail toward the receive semantics — a self-move shown
                    // as a receive is the safer wrong, the reverse silently
                    // suppresses a genuine payment.
                    AssetLockKind.UNSHIELD_EXTERNAL
                }
            }

            // Durable: the SDK's own asset_locks funding type (null without a lock row). A read
            // that fails is unknown, not "no lock row": the app-side records and the
            // credit-account fallback below still classify, as far as they can tell
            // ([fundingTypeFailure]).
            var fundingTypeFailure: Throwable? = null
            val fundingType = try {
                db?.assetLockDao()?.fundingTypeForTxid(hex)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                fundingTypeFailure = t
                null
            }

            // An unbound identity top-up records whom it pays: someone else's identity is a
            // send, whatever the app-side records say (an External Send top-up never writes
            // them; an older build recorded one as the own top-up, D-71S4-01). A lock that
            // records no recipient, or the own identity, keeps the top-up reading below.
            if (db != null && fundingType == FUNDING_TYPE_TOPUP_B) {
                identityTopUpLockKind(db, hex)?.let { return it }
            }

            // UPGRADE — the identity-funding asset lock. Stored form is
            // Sha256Hash.toString() (lowercase display hex), so compare directly.
            val fundingTxid = blockchainIdentityConfig.get(BlockchainIdentityConfig.ASSET_LOCK_TXID)
            if (fundingTxid != null && fundingTxid.lowercase() == hex) {
                return AssetLockKind.UPGRADE
            }
            val sha = Sha256Hash.wrap(hex)
            if (topUpsDao.getByTxId(sha) != null) return AssetLockKind.TOPUP
            if (invitationsDao.loadByUsername(sha) != null) return AssetLockKind.INVITE

            // Set when a probe could not run for want of the active SDK wallet
            // id: a partial verdict, like db == null, so it is never cached.
            var walletUnknown = false
            // Durable fallback — the SDK's own asset_locks funding type (read above), for a
            // lock the app-side records never captured (e.g. after a restore).
            val fundedKind = when (fundingType) {
                FUNDING_TYPE_SHIELD -> db?.let { shieldLockKind(it, hex) }
                FUNDING_TYPE_PLATFORM_ADDRESS -> AssetLockKind.PLATFORM
                FUNDING_TYPE_INVITATION -> AssetLockKind.INVITE
                FUNDING_TYPE_TOPUP_A, FUNDING_TYPE_TOPUP_B -> AssetLockKind.TOPUP
                FUNDING_TYPE_UPGRADE -> AssetLockKind.UPGRADE
                else -> null
            }
            val creditKind = if (fundedKind == null && db != null && txKind == TX_TYPE_KIND_ASSET_LOCK) {
                // Last resort, and the one a RESTORE needs: none of the records above
                // exist for an asset lock this install did not author, so a restored
                // wallet's identity registration and top-ups read "Internal". The
                // credit output pays a key on one of the wallet's identity accounts —
                // the same evidence dashj's TxResourceMapper used (the credit key's
                // keychain), read from the SDK's own address→account derivation.
                val walletId = activeSdkWalletIdOrNull()
                if (walletId == null) {
                    walletUnknown = true
                    null
                } else {
                    creditAccountKind(db, hex, walletId)
                }
            } else {
                null
            }
            val kind = fundedKind ?: creditKind
            // The SDK's funding type is unknown ([fundingTypeFailure]): only the credit-account
            // fallback ran, and its verdict is never cached. A top-up credit cannot say whom the
            // lock pays (an unbound top-up of someone else's identity credits the wallet's own
            // top-up account too, and its recipient is read through the funding type), so it is
            // undecided, never the own "Topup Fee"; nothing classifying it is undecided too.
            fundingTypeFailure?.let { failure ->
                return when (kind) {
                    null -> throw AssetLockKindUnavailableException(null, failure)
                    AssetLockKind.TOPUP -> throw AssetLockKindUnavailableException(AssetLockKind.TOPUP_UNDECIDED, failure)
                    else -> kind
                }
            }
            // Negative-cache ONLY a verdict every probe could weigh in on: with
            // the SDK DB up AND this tx already recorded in the SDK `transactions`
            // table (txKind != null), all probes ran and null means "genuinely not
            // a known asset lock" (until seeded or TTL re-probe). Two verdicts stay
            // PARTIAL and are never cached so the next pass re-probes:
            //   • the DB is still down (db == null) — the pre-existing retry semantics;
            //   • the SDK has not recorded this tx yet (txKind == null) — its only
            //     asset-lock classification, UNSHIELD (AssetUnlock kind 7), is read
            //     from the transactions table, which the wallet-changeset callback
            //     fills asynchronously after broadcast. Unlike the SHIELD spend there
            //     is no authoring-time seed to bust a wrong pin, so caching the
            //     transient null here stuck a fresh unshield on "Received" until the
            //     TTL lapsed. A genuine external receive is upserted into the same
            //     table (a non-null Standard kind), so it still caches normally —
            //     only the not-yet-recorded window is spared, which self-limits once
            //     the SDK persists the row;
            //   • the active SDK wallet id is unknown or ambiguous (walletUnknown) —
            //     the credit-account probe was skipped, not answered.
            if (kind == null && db != null && txKind != null && !walletUnknown) {
                negative.markNegative(hex)
            }
            kind
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssetLockKindUnavailableException) {
            throw e
        } catch (t: Throwable) {
            log.warn("asset-lock kind lookup failed for {}; the kind is undecided this pass", hex, t)
            throw AssetLockKindUnavailableException(null, t)
        }
    }

    /**
     * The kind of the funding-type-5 lock [displayHex]: own shield, third-party send or
     * undecided ([classifyShieldLock]), against the wallet's default Orchard address read
     * now. Throws [AssetLockKindUnavailableException] (fallback
     * [AssetLockKind.SHIELD_UNDECIDED]) when the lock rows or that address cannot be read:
     * the owner is never guessed.
     */
    private suspend fun shieldLockKind(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String
    ): AssetLockKind {
        val walletId = activeSdkWalletIdOrNull()
            ?: throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED)
        val rows = shieldLockRows(db, displayHex, walletId)
        val recipient = rows.firstNotNullOfOrNull { it.shieldedRecipientRaw43 }
            ?: return AssetLockKind.SHIELD_UNDECIDED
        val ownDefault = try {
            defaultShieldedAddress(walletId)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED, t)
        } ?: throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED)
        return classifyShieldLock(recipient, ownDefault)
    }

    /**
     * The kind of the unbound identity top-up lock [displayHex] (funding type 2) by its recorded
     * recipient ([classifyIdentityTopUpLock]): [AssetLockKind.TOPUP_EXTERNAL] for someone else's
     * identity, [AssetLockKind.TOPUP_UNDECIDED] when the wallet's identities cannot be read now,
     * null (the own top-up reading, unchanged) for the own identity or a lock that records none.
     * The app's registered identity is checked first, so the own top-up never waits for the SDK's
     * managed list. Throws [AssetLockKindUnavailableException] (fallback
     * [AssetLockKind.TOPUP_UNDECIDED]) when the wallet cannot be named or the lock rows cannot be
     * read: the owner is never guessed.
     */
    private suspend fun identityTopUpLockKind(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String
    ): AssetLockKind? {
        val walletIdHex = sdkService.loadedWalletIds().singleOrNull()
            ?: throw AssetLockKindUnavailableException(AssetLockKind.TOPUP_UNDECIDED)
        val recipient = identityTopUpRecipient(db, displayHex, walletIdHex) ?: return null
        val appIdentity = try {
            blockchainIdentityConfig.get(BlockchainIdentityConfig.IDENTITY_ID)?.let { decodeIdentityId(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            null
        }
        if (appIdentity?.contentEquals(recipient) == true) return null
        val managed = try {
            managedIdentityIds(walletIdHex)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("managed identities unreadable; the top-up recipient is undecided ({})", t.javaClass.simpleName)
            null
        }
        return classifyIdentityTopUpLock(recipient, managed)
    }

    /**
     * The identity recorded on the unbound top-up lock [displayHex] of the SDK wallet
     * [walletIdHex] (32 bytes), or null when it records none (or a malformed one). Throws
     * [AssetLockKindUnavailableException] (fallback [AssetLockKind.TOPUP_UNDECIDED]) when the
     * rows cannot be read.
     */
    private suspend fun identityTopUpRecipient(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String,
        walletIdHex: String
    ): ByteArray? {
        val walletId = walletIdFromHex(walletIdHex)
            ?: throw AssetLockKindUnavailableException(AssetLockKind.TOPUP_UNDECIDED)
        val prefix = "$displayHex:"
        val rows = try {
            db.assetLockDao().observeByWalletAndFundingType(walletId, FUNDING_TYPE_TOPUP_B).first()
                .filter { it.outPointHex.lowercase().startsWith(prefix) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw AssetLockKindUnavailableException(AssetLockKind.TOPUP_UNDECIDED, t)
        }
        return rows.firstNotNullOfOrNull { it.identityRecipientId }?.takeIf { it.size == IDENTITY_ID_BYTES }
    }

    /**
     * The identity (base58, in full) the unbound top-up lock [txDisplayHex] records — the pill
     * and detail To of a [AssetLockKind.TOPUP_EXTERNAL] / [AssetLockKind.TOPUP_UNDECIDED] row —
     * or null when it records none. THROWS when the SDK database is not up, the wallet cannot be
     * named or the read fails: callers keep what they show. Off the main thread (a Room read).
     */
    suspend fun identityTopUpRecipientFor(txDisplayHex: String): String? {
        val hex = txDisplayHex.lowercase()
        if (hex.length != 64 || !hex.all { it.isDigit() || it in 'a'..'f' }) return null
        val db = sdkService.databaseOrNull() ?: throw IllegalStateException("SDK database not available")
        val walletIdHex = sdkService.loadedWalletIds().singleOrNull()
            ?: throw IllegalStateException("SDK wallet not named")
        return identityTopUpRecipient(db, hex, walletIdHex)?.let { Base58.encode(it) }
    }

    /**
     * The bound SDK wallet's funding-type-5 `asset_locks` rows of [displayHex] (one per
     * outpoint). Throws [AssetLockKindUnavailableException] (fallback
     * [AssetLockKind.SHIELD_UNDECIDED]) when the wallet cannot be named or the read fails.
     */
    private suspend fun shieldLockRows(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String,
        walletId: ByteArray = activeSdkWalletIdOrNull()
            ?: throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED)
    ): List<org.dashfoundation.dashsdk.persistence.entities.AssetLockEntity> {
        val prefix = "$displayHex:"
        return try {
            db.assetLockDao().observeByWalletAndFundingType(walletId, FUNDING_TYPE_SHIELD).first()
                .filter { it.outPointHex.lowercase().startsWith(prefix) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw AssetLockKindUnavailableException(AssetLockKind.SHIELD_UNDECIDED, t)
        }
    }

    /**
     * The recorded recipient (display form), lock amount and status of the Core → Shielded
     * lock [txDisplayHex] — the pill and detail sheet of a [AssetLockKind.SHIELD_EXTERNAL] /
     * [AssetLockKind.SHIELD_UNDECIDED] row. Null when the bound wallet holds no such lock
     * row. THROWS when the SDK database is not up, the wallet cannot be named or the read
     * fails: callers keep what they show. Off the main thread (a Room suspend read).
     */
    suspend fun shieldLockDetailFor(txDisplayHex: String): ShieldLockDetail? {
        val hex = txDisplayHex.lowercase()
        if (hex.length != 64 || !hex.all { it.isDigit() || it in 'a'..'f' }) return null
        val db = sdkService.databaseOrNull() ?: throw IllegalStateException("SDK database not available")
        val rows = shieldLockRows(db, hex)
        if (rows.isEmpty()) return null
        val recipient = rows.firstNotNullOfOrNull { it.shieldedRecipientRaw43 }
        return ShieldLockDetail(
            recipientAddress = recipient?.let { encodeOrchardAddress(it, shieldedDisplayHrp()) },
            amountDuffs = rows.sumOf { it.amountDuffs },
            maxStatusRaw = rows.maxOf { it.statusRaw }
        )
    }

    /**
     * The `asset_locks.statusRaw` of the lock [txDisplayHex] (DISPLAY-order hex)
     * funds — the max over its outpoints — or null when the SDK holds no lock row
     * for it (or the id is malformed). THROWS when the SDK database is not up yet
     * or the read fails: an unreadable status is never "no lock". Off the main
     * thread (a Room suspend read).
     */
    suspend fun lockStatusFor(txDisplayHex: String): Int? {
        val hex = txDisplayHex.lowercase()
        if (hex.length != 64 || !hex.all { it.isDigit() || it in 'a'..'f' }) return null
        val db = sdkService.databaseOrNull() ?: throw IllegalStateException("SDK database not available")
        return db.assetLockDao().maxStatusForTxid(hex)
    }

    /**
     * The asset-lock role implied by the accounts this asset lock's credit
     * outputs pay ([assetLockKindForCreditAccountTypes]), or null. Credit
     * outputs live in the special-tx payload, not the normal outputs, so they
     * have no TXO rows; their addresses are parsed from the stored transaction
     * and looked up in `core_addresses`, which holds every address the SDK has
     * derived and the account it belongs to. Any failure returns null — the
     * row keeps its plain label, never a wrong one.
     *
     * `core_addresses` carries no walletId, only accountId, and the SDK store
     * can hold more than one wallet (an orphan left by an earlier restore), so
     * the join is scoped to [walletId] through `accounts.walletId`: another
     * wallet's identity account must not label this wallet's row.
     */
    private suspend fun creditAccountKind(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String,
        walletId: ByteArray
    ): AssetLockKind? = try {
        val wireTxid = hexToBytesOrNull(displayHex)?.reversedArray()
        if (wireTxid == null) {
            null
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val readable = db.openHelper.readableDatabase
                val txBytes = readable.query(
                    androidx.sqlite.db.SimpleSQLiteQuery(
                        "SELECT transactionData FROM transactions WHERE txid = ?",
                        arrayOf(wireTxid)
                    )
                ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getBlob(0) else null }
                // An empty payload is the TXO-parent stub: nothing to parse yet.
                val addresses = if (txBytes == null || txBytes.isEmpty()) {
                    emptyList()
                } else {
                    assetLockCreditAddresses(txBytes, Constants.NETWORK_PARAMETERS)
                }
                if (addresses.isEmpty()) {
                    null
                } else {
                    val accountTypes = HashSet<Int>()
                    val args = ArrayList<Any?>(1 + addresses.size)
                    args.add(walletId)
                    args.addAll(addresses)
                    readable.query(
                        androidx.sqlite.db.SimpleSQLiteQuery(
                            "SELECT DISTINCT a.accountType FROM core_addresses ca " +
                                "JOIN accounts a ON a.id = ca.accountId " +
                                "WHERE a.walletId = ? " +
                                "AND ca.address IN (${addresses.joinToString(",") { "?" }})",
                            args.toTypedArray()
                        )
                    ).use { c -> while (c.moveToNext()) accountTypes += c.getInt(0) }
                    assetLockKindForCreditAccountTypes(accountTypes)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("credit-account probe failed for {}; leaving the asset lock unclassified", displayHex, t)
        null
    }

    /**
     * The SDK wallet this app is bound to, as the 32-byte id the SDK tables
     * key on, or null when it cannot be named: none loaded yet, or more than
     * one (stale leftovers of an earlier app wallet) — the same
     * `singleOrNull()` rule every bound-wallet lookup uses. A non-blocking
     * snapshot; never triggers an SDK bring-up.
     */
    private fun activeSdkWalletIdOrNull(): ByteArray? =
        sdkService.loadedWalletIds().singleOrNull()?.let { walletIdFromHex(it) }

    /**
     * Whether this AssetUnlock was authored by THIS wallet's shielded pool.
     *
     * Evidence: our own unshield/withdraw writes a `shielded_activities` row
     * (kind tag Unshield/Withdrawal) whose `counterparty` carries the Core
     * destination script — activity rows are derived from OUR notes and
     * nullifiers, so a foreign pool's unshield writes none. The probe reads
     * this tx's credited payout addresses from the `txos` mirror (raw query;
     * the AAR DAO has no per-txid select) and matches their 20-byte pubkey
     * hashes against those counterparty scripts.
     *
     * Address reuse is the theoretical false-positive (an old own-unshield to
     * an address a foreign unshield later also pays); own-unshields go to
     * fresh receive addresses, so it is accepted as negligible. Any failure
     * returns false — see the call site for the fail direction.
     */
    private suspend fun isOwnUnshield(
        db: org.dashfoundation.dashsdk.persistence.DashDatabase,
        displayHex: String
    ): Boolean = try {
        val activities = db.shieldedDao().getAllActivity()
        val payoutCounterparties = activities.asSequence()
            .filter {
                it.kindTag == SHIELDED_ACTIVITY_TAG_UNSHIELD ||
                    it.kindTag == SHIELDED_ACTIVITY_TAG_WITHDRAWAL
            }
            .map { it.counterparty }
            .filter { it.isNotEmpty() }
            .toList()
        if (payoutCounterparties.isEmpty()) {
            false
        } else {
            val wireTxid = hexToBytesOrNull(displayHex)?.reversedArray()
            val payoutAddresses = ArrayList<String>(2)
            if (wireTxid != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    db.openHelper.readableDatabase.query(
                        androidx.sqlite.db.SimpleSQLiteQuery(
                            "SELECT address FROM txos WHERE txid = ?",
                            arrayOf(wireTxid)
                        )
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            if (!cursor.isNull(0)) payoutAddresses.add(cursor.getString(0))
                        }
                    }
                }
            }
            unshieldPayoutMatchesOwnActivity(payoutAddresses, payoutCounterparties)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("own-unshield probe failed for {}; treating as external", displayHex, t)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(AssetLockKindResolver::class.java)
    }
}

/** Raw Orchard payment address length (11-byte diversifier + 32-byte pk_d). */
private const val ORCHARD_RAW_ADDRESS_BYTES = 43

/** `asset_locks.statusRaw` values after which Platform has consumed the lock (consumed / completed). */
private const val ASSET_LOCK_STATUS_CONSUMED_RAW = 4
private const val ASSET_LOCK_STATUS_COMPLETED_RAW = 6

/** Whether an asset lock's `statusRaw` says Platform consumed it (4 consumed, 6 completed). Pure. */
internal fun isShieldLockConsumed(statusRaw: Int?): Boolean =
    statusRaw == ASSET_LOCK_STATUS_CONSUMED_RAW || statusRaw == ASSET_LOCK_STATUS_COMPLETED_RAW

/**
 * The kind of a Core → Shielded lock (funding type 5) from the recipient the SDK
 * recorded for it — dashwallet-ios parity, decided when the row is built:
 * - the recipient IS the wallet's current default Orchard address [ownDefaultRaw43] →
 *   [AssetLockKind.SHIELD] ("Internal Transfer");
 * - a different well-formed recipient → [AssetLockKind.SHIELD_EXTERNAL] (a send: "Sending",
 *   then "Sent" once the lock is consumed);
 * - a malformed recipient → [AssetLockKind.SHIELD_UNDECIDED].
 * A lock with no recorded recipient is [AssetLockKind.SHIELD_UNDECIDED] at the caller.
 * Pure — host-testable. Address data: never logged.
 */
internal fun classifyShieldLock(recipientRaw43: ByteArray, ownDefaultRaw43: ByteArray): AssetLockKind = when {
    recipientRaw43.size != ORCHARD_RAW_ADDRESS_BYTES -> AssetLockKind.SHIELD_UNDECIDED
    recipientRaw43.contentEquals(ownDefaultRaw43) -> AssetLockKind.SHIELD
    else -> AssetLockKind.SHIELD_EXTERNAL
}

/** Length of a Platform identity id. */
private const val IDENTITY_ID_BYTES = 32

/**
 * The kind of an unbound identity top-up lock (funding type 2) from the identity it records
 * ([recipient], 32 bytes) and the wallet's own identity ids ([ownIdentityIds]; null when they
 * cannot be read now) — dashwallet-ios #1519 parity:
 * - one of the wallet's identities → null: the own top-up keeps its reading ([AssetLockKind.TOPUP]);
 * - another identity → [AssetLockKind.TOPUP_EXTERNAL] (a send);
 * - the wallet's identities unreadable → [AssetLockKind.TOPUP_UNDECIDED] ("Identity transfer").
 * A lock with no recorded recipient is the own reading at the caller. Pure — host-testable.
 * Identity ids: never logged.
 */
internal fun classifyIdentityTopUpLock(recipient: ByteArray, ownIdentityIds: List<ByteArray>?): AssetLockKind? = when {
    ownIdentityIds == null -> AssetLockKind.TOPUP_UNDECIDED
    ownIdentityIds.any { it.contentEquals(recipient) } -> null
    else -> AssetLockKind.TOPUP_EXTERNAL
}

/** `AccountTypeTagFFI` discriminants of the accounts an asset lock's credit output can pay. */
private const val ACCOUNT_TYPE_IDENTITY_REGISTRATION = 2
private const val ACCOUNT_TYPE_IDENTITY_TOP_UP = 3
private const val ACCOUNT_TYPE_IDENTITY_TOP_UP_NOT_BOUND = 4
private const val ACCOUNT_TYPE_IDENTITY_INVITATION = 5

/**
 * The asset-lock role for the account types its credit outputs pay — dashj's
 * keychain-type mapping (TxResourceMapper: identity funding → "Upgrade Fee",
 * top-up → "Topup Fee", invitation funding → "Invite Fee"). One lock funds one
 * role, so a mix is not expected; if it happens, registration wins, then
 * invitation, then top-up. Null when no identity account is paid (a Platform
 * address top-up, say), so the row keeps its plain label. Pure — host-testable.
 */
internal fun assetLockKindForCreditAccountTypes(accountTypes: Set<Int>): AssetLockKind? = when {
    ACCOUNT_TYPE_IDENTITY_REGISTRATION in accountTypes -> AssetLockKind.UPGRADE
    ACCOUNT_TYPE_IDENTITY_INVITATION in accountTypes -> AssetLockKind.INVITE
    ACCOUNT_TYPE_IDENTITY_TOP_UP in accountTypes ||
        ACCOUNT_TYPE_IDENTITY_TOP_UP_NOT_BOUND in accountTypes -> AssetLockKind.TOPUP
    else -> null
}

/**
 * The addresses an asset lock's payload credit outputs pay, parsed from the
 * raw transaction. Empty when [txBytes] is not an asset lock or does not parse.
 * Pure — host-testable.
 */
internal fun assetLockCreditAddresses(txBytes: ByteArray, params: NetworkParameters): List<String> = try {
    val tx = Transaction(params, txBytes)
    if (!AssetLockTransaction.isAssetLockTransaction(tx)) {
        emptyList()
    } else {
        AssetLockTransaction(tx).assetLockPayload.creditOutputs.mapNotNull { output ->
            runCatching { output.scriptPubKey.getToAddress(params).toString() }.getOrNull()
        }
    }
} catch (e: Exception) {
    emptyList()
}

/**
 * Pure core of the own-unshield evidence match: does any credited payout
 * address of the AssetUnlock hash-match a counterparty script this wallet's
 * own Unshield/Withdrawal activity recorded? Malformed addresses are
 * skipped (never matched).
 */
internal fun unshieldPayoutMatchesOwnActivity(
    payoutAddresses: List<String>,
    ownPayoutCounterparties: List<ByteArray>
): Boolean {
    for (address in payoutAddresses) {
        val hash160 = try {
            // versioned payload = [version, 20-byte hash]; checksum verified.
            org.bitcoinj.core.Base58.decodeChecked(address).copyOfRange(1, 21)
        } catch (e: Exception) {
            continue
        }
        if (hash160.size != 20) continue
        if (ownPayoutCounterparties.any { it.containsSubArray(hash160) }) return true
    }
    return false
}

/** Byte-level contains: whether [needle] occurs contiguously in this array. */
internal fun ByteArray.containsSubArray(needle: ByteArray): Boolean {
    if (needle.isEmpty() || needle.size > size) return false
    outer@ for (start in 0..size - needle.size) {
        for (j in needle.indices) {
            if (this[start + j] != needle[j]) continue@outer
        }
        return true
    }
    return false
}
