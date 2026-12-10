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

import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.Lazy
import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.OwedUnconfirmedTxRemoval
import de.schildbach.wallet.data.UnconfirmedTxRemovalConfig
import de.schildbach.wallet.database.dao.InstantSendLockDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.payments.PendingDirectPaymentVerifier
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.util.get
import org.slf4j.LoggerFactory
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** What a block explorer says about a transaction. */
enum class ExplorerTxStatus {
    /** The explorer has it, in its mempool or in a block. */
    KNOWN,

    /** The explorer answered and does not have it. */
    UNKNOWN,

    /** No usable answer: unreachable, an error, or no explorer for this network. */
    UNAVAILABLE
}

/** Asks a block explorer whether it has a transaction. Never throws, except cancellation. */
fun interface TransactionExplorer {
    suspend fun lookup(txIdHex: String): ExplorerTxStatus
}

/**
 * The network's Insight API: 200 means it has the transaction, 404 that it does not. Anything
 * else, a transport failure included, is [ExplorerTxStatus.UNAVAILABLE], never a guess.
 */
class InsightTransactionExplorer @Inject constructor() : TransactionExplorer {
    override suspend fun lookup(txIdHex: String): ExplorerTxStatus {
        val base = when (Constants.NETWORK_PARAMETERS.id) {
            NetworkParameters.ID_MAINNET -> "https://insight.dash.org/insight-api/tx/"
            NetworkParameters.ID_TESTNET -> "https://insight.testnet.networks.dash.org/insight-api/tx/"
            else -> return ExplorerTxStatus.UNAVAILABLE
        }
        return try {
            org.dash.wallet.common.util.Constants.HTTP_CLIENT.get(base + txIdHex).use { response -> insightTxStatus(response.code) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Type only: the message of a transport failure carries the URL, and with it the txid.
            log.warn("explorer lookup failed ({})", e.javaClass.simpleName)
            ExplorerTxStatus.UNAVAILABLE
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(InsightTransactionExplorer::class.java)
    }
}

/** How an Insight `GET /tx/<txid>` status code reads. Pure. */
internal fun insightTxStatus(httpCode: Int): ExplorerTxStatus = when (httpCode) {
    200 -> ExplorerTxStatus.KNOWN
    404 -> ExplorerTxStatus.UNKNOWN
    else -> ExplorerTxStatus.UNAVAILABLE
}

/** The answer to a removal the user asked for. Only [RECORDED] changed anything. */
enum class UnconfirmedTxRemovalRequest {
    /** The removal is recorded; a Rescan Blockchain (or, failing that, the next start) applies it. */
    RECORDED,

    /** The wallet does not hold it as an unconfirmed payment of its own (any more). */
    NOT_ELIGIBLE,

    /** A block explorer has the transaction: it is on the network and stays. */
    ON_NETWORK,

    /** No block explorer could be asked, so nothing proves it is not on the network. */
    EXPLORER_UNAVAILABLE,

    /** The wallet's own state could not be read or the removal could not be recorded. */
    FAILED
}

/**
 * Runs before the SDK loads its wallets: applies every owed removal that has not reached the SDK
 * store yet (see `UnconfirmedTxRemoval.kt` for why it has to happen here).
 *
 * The transactions of a chain go children first: a transaction is excised only once no other
 * owed transaction still in the store spends one of its outputs. Deleting a parent first would
 * take the coin its child spends with it, and a child with no output of its own in this wallet
 * would then no longer be recognisable as the wallet's.
 *
 * Fail closed throughout: an owed-removals store or a lock table that cannot be read deletes
 * nothing, every deletion happens in one SQL transaction so a failure part-way deletes nothing
 * either, and a removal whose progress could not be recorded afterwards stays owed for the next
 * start, which finds its rows gone or kept again and records that. A transaction that gained a block meanwhile, or that something
 * not being removed spends, or that the app has recorded an InstantSend lock for, is kept and its
 * removal dropped. Never throws except cancellation,
 * so it cannot stop the SDK from starting.
 */
internal suspend fun applyOwedUnconfirmedTxRemovals(
    config: UnconfirmedTxRemovalConfig,
    db: SupportSQLiteDatabase,
    /**
     * Which of the given transactions (display hex) the app has recorded an InstantSend lock
     * for. Asked right before the rows go: a removal recorded before its transaction locked must
     * not delete a payment that has happened. The SDK never writes that lock into its own row on
     * Android, so the app's table is the only place it shows.
     */
    instantSendLocked: suspend (List<String>) -> List<String>
) {
    val log = LoggerFactory.getLogger("de.schildbach.wallet.service.platform.sdk.UnconfirmedTxRemoval")
    var pending = try {
        config.getAllOrThrow().filterNot { it.excised }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("owed transaction removals could not be read; removing nothing", e)
        return
    }
    try {
        if (pending.isEmpty()) return
        val owed = pending
        // A lookup that fails ends here below: nothing is deleted, all of it stays owed.
        val locked = instantSendLocked(pending.map { it.txIdHex }).toSet()
        val outcomes = LinkedHashMap<OwedUnconfirmedTxRemoval, UnconfirmedTxExcision?>()
        // Every pass in one SQL transaction: a failure part-way rolls the whole chain back, so a
        // child is never gone while the dead parent whose coin it spent is still there unspent.
        db.beginTransaction()
        try {
            while (pending.isNotEmpty()) {
                val ready = pending.filter { removal ->
                    val others = pending.filter { it !== removal && it.walletIdHex == removal.walletIdHex }
                        .map { it.txIdHex }.toSet()
                    others.isEmpty() || spendersOf(db, removal).none { it in others }
                }
                if (ready.isEmpty()) {
                    // unreachable: transactions cannot spend one another in a circle
                    log.error("{} owed transaction removal(s) depend on one another; leaving them", pending.size)
                    break
                }
                for (removal in ready) {
                    if (removal.txIdHex in locked) {
                        outcomes[removal] = null
                        continue
                    }
                    val walletId = requireNotNull(walletIdFromHex(removal.walletIdHex)) { "malformed wallet id" }
                    val wireTxid = requireNotNull(wireTxidBytesOrNull(removal.txIdHex)) { "malformed transaction id" }
                    outcomes[removal] = exciseUnconfirmedTransaction(db, walletId, wireTxid)
                }
                pending = pending - ready.toSet()
            }
            // Something not being removed spends one of them (it arrived after the removal was
            // asked for): that one stays, and with it the coin it spends; deleting the rest would
            // hand that coin, maybe dead, back to coin selection. All or nothing, so nothing.
            if (outcomes.values.none { it == UnconfirmedTxExcision.KEPT_SPENT_BY_ANOTHER }) {
                db.setTransactionSuccessful()
            }
        } finally {
            db.endTransaction()
        }
        if (outcomes.values.any { it == UnconfirmedTxExcision.KEPT_SPENT_BY_ANOTHER }) {
            // In one write: a process death part-way must never leave part of a chain owed.
            config.removeAll(owed)
            log.info("{} owed transaction removal(s) dropped: something not removed spends one of them", owed.size)
            return
        }
        // Recorded only once the rows are committed. A write that fails here leaves the rest
        // owed: the next start finds those rows gone (ALREADY_GONE) or kept again, and records it.
        for ((removal, outcome) in outcomes) {
            when (outcome) {
                null -> {
                    config.remove(removal)
                    log.info("transaction {} is InstantSend-locked; kept, its removal is dropped", removal.txIdHex)
                }
                UnconfirmedTxExcision.EXCISED, UnconfirmedTxExcision.ALREADY_GONE -> {
                    config.markExcised(removal)
                    log.info("unconfirmed transaction {} removed from the SDK store ({})", removal.txIdHex, outcome)
                }
                UnconfirmedTxExcision.KEPT_CONFIRMED,
                UnconfirmedTxExcision.KEPT_NOT_THIS_WALLET,
                UnconfirmedTxExcision.KEPT_SPENT_BY_ANOTHER -> {
                    config.remove(removal)
                    log.info("transaction {} kept, its removal is dropped ({})", removal.txIdHex, outcome)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("could not apply the owed transaction removals; they stay owed", e)
    }
}

/** The transactions the store has as spending an output of [removal]'s transaction, as display hex. */
private fun spendersOf(db: SupportSQLiteDatabase, removal: OwedUnconfirmedTxRemoval): List<String> {
    val walletId = requireNotNull(walletIdFromHex(removal.walletIdHex)) { "malformed wallet id" }
    val wireTxid = requireNotNull(wireTxidBytesOrNull(removal.txIdHex)) { "malformed transaction id" }
    return walletSpendersOf(db, walletId, wireTxid).map(::displayTxidHex)
}

/**
 * "Remove if Not on Network" for an unconfirmed transaction of this wallet and the chain of dead
 * transactions it belongs to (`UnconfirmedTxRemoval.kt`).
 *
 * A payment the network never accepted keeps the coins it spent out of reach, and when it was
 * made through a payment request it blocks every further payment
 * ([PendingDirectPaymentVerifier.hasUnprotectedPendingPayment]) for as long as it has neither an
 * InstantSend lock nor a block. Removing it frees both.
 *
 * In three steps, each safe to repeat and each leaving the next one owed across a process death:
 * 1. [request] checks that the wallet holds it unconfirmed and that a block explorer does not have
 *    it, then records the removal ([UnconfirmedTxRemovalConfig]). Nothing is deleted yet.
 * 2. [applyOwedUnconfirmedTxRemovals] deletes its rows from the SDK store while no engine holds
 *    them: right away, in the in-place reload the blockchain service runs for the Remove button
 *    ([applyNow]), or, should the process die first, before the wallets load at the next start.
 * 3. [finishOwed] then settles the app's own records and arms a filter rescan from before the
 *    transaction was first seen, which restores it should it be in a block after all.
 *
 * Not removed: the copy the frozen dashj wallet may hold, and the transaction's metadata (memo,
 * service, gift card). If the payment does reach the network later, ordinary sync brings it back
 * and that metadata still applies.
 */
@Singleton
class UnconfirmedTxRemovalService @Inject constructor(
    private val sdkService: DashSdkService,
    private val config: UnconfirmedTxRemovalConfig,
    private val instantSendLockDao: InstantSendLockDao,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val pendingPaymentVerifier: Lazy<PendingDirectPaymentVerifier>,
    private val cutoverCoordinator: CutoverCoordinator,
    private val explorer: TransactionExplorer,
    private val walletBinder: Lazy<SdkWalletBinder>,
    private val scanner: Lazy<L1ShadowSyncService>,
    private val dashPayConfig: DashPayConfig,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus
) {
    private val requestMutex = Mutex()
    private val finishMutex = Mutex()

    /** One transaction of a removal: what is recorded for it. */
    private class Member(val txId: String, val firstSeenSecs: Long)

    /** What the wallet's own state says about a removal of [txId]: the wallet, and the store to read. */
    private class Candidate(
        val walletIdHex: String,
        val walletId: ByteArray,
        val store: SupportSQLiteDatabase,
        val member: Member
    )

    /** A chain could not be collected, with the answer to give. */
    private class RefusedException(val answer: UnconfirmedTxRemovalRequest) : Exception()

    /**
     * Whether the removal can be offered for [txIdHex] right now: the SDK owns L1, the wallet
     * holds it as an unconfirmed transaction of a removable kind, and no removal of it is owed
     * already. False whenever any of that cannot be read. Does not ask the explorer.
     */
    suspend fun isOffered(txIdHex: String): Boolean = try {
        candidateOrNull(normalized(txIdHex)) != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not tell whether a transaction can be removed; not offering it", e)
        false
    }

    /**
     * Records the removal of [txIdHex] if it qualifies and a block explorer does not have it,
     * together with the rest of its chain ([collectChain]). The wallet's state is read again
     * after the explorer answered, since that wait can be long enough for a block to arrive or
     * for the wallet to be replaced; what changed in between is caught once more when the rows
     * are deleted ([exciseUnconfirmedTransaction]).
     */
    suspend fun request(txIdHex: String): UnconfirmedTxRemovalRequest = requestMutex.withLock {
        val txId = normalized(txIdHex)
        try {
            val before = candidateOrNull(txId) ?: return@withLock UnconfirmedTxRemovalRequest.NOT_ELIGIBLE
            when (explorer.lookup(txId)) {
                ExplorerTxStatus.KNOWN -> return@withLock UnconfirmedTxRemovalRequest.ON_NETWORK
                ExplorerTxStatus.UNAVAILABLE -> return@withLock UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE
                ExplorerTxStatus.UNKNOWN -> Unit
            }
            val chain = collectChain(before)
            val now = candidateOrNull(txId)
            if (now == null || now.walletIdHex != before.walletIdHex) {
                return@withLock UnconfirmedTxRemovalRequest.NOT_ELIGIBLE
            }
            config.addAll(chain.map { OwedUnconfirmedTxRemoval(now.walletIdHex, it.txId, it.firstSeenSecs) })
            log.info(
                "removal of unconfirmed transaction {} recorded with {} dependent transaction(s); " +
                    "it is applied now by the blockchain service, or at the next start",
                txId,
                chain.size - 1
            )
            UnconfirmedTxRemovalRequest.RECORDED
        } catch (e: CancellationException) {
            throw e
        } catch (e: RefusedException) {
            e.answer
        } catch (e: Exception) {
            log.error("could not record the removal of an unconfirmed transaction", e)
            UnconfirmedTxRemovalRequest.FAILED
        }
    }

    /**
     * Everything that has to go with [picked], which the explorer has already said the network
     * does not have:
     * - going up, each unconfirmed transaction that created a coin a member spends, when the
     *   explorer does not have it either. One the explorer knows is alive: it stays, and so does
     *   everything above it;
     * - going down, every transaction that spends a coin a member created. With its input gone it
     *   can never confirm, and left behind it would keep [exciseUnconfirmedTransaction] from
     *   deleting the member. The explorer is asked all the same: one it knows contradicts the
     *   answer given for its parent, and the whole removal is refused.
     *
     * Every member must qualify by itself ([unconfirmedTxRemovalEligibility]); a chain that
     * reaches one that does not (an asset lock funded by a dead coin, say) is refused rather than
     * half removed.
     *
     * @throws RefusedException when the chain cannot be removed as a whole
     */
    private suspend fun collectChain(picked: Candidate): List<Member> {
        val members = LinkedHashMap<String, Member>().apply { put(picked.member.txId, picked.member) }
        val alive = HashSet<String>()
        val queue = ArrayDeque(listOf(picked.member.txId))
        while (queue.isNotEmpty()) {
            val current = requireNotNull(wireTxidBytesOrNull(queue.removeFirst()))
            val (parents, children) = withContext(Dispatchers.IO) {
                walletParentsOf(picked.store, picked.walletId, current).map(::displayTxidHex) to
                    walletSpendersOf(picked.store, picked.walletId, current).map(::displayTxidHex)
            }
            for (parent in parents) {
                if (parent in members || parent in alive) continue
                // A confirmed parent is the ordinary case: the coin is real and simply becomes unspent.
                val (eligibility, member) = assess(picked.store, picked.walletId, parent)
                if (member == null && mayStayBehind(eligibility)) continue
                // An unconfirmed one the explorer knows is alive and stays, whatever its kind. One
                // the explorer does not know must go with the child, so it must qualify for that.
                when (explorer.lookup(parent)) {
                    ExplorerTxStatus.KNOWN -> alive += parent
                    ExplorerTxStatus.UNAVAILABLE ->
                        throw RefusedException(UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE)
                    ExplorerTxStatus.UNKNOWN -> {
                        if (member == null) throw RefusedException(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE)
                        members[parent] = member
                        queue += parent
                    }
                }
            }
            for (child in children) {
                if (child in members) continue
                val member = memberOrNull(picked, child)
                    ?: throw RefusedException(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE)
                when (explorer.lookup(child)) {
                    ExplorerTxStatus.KNOWN -> throw RefusedException(UnconfirmedTxRemovalRequest.ON_NETWORK)
                    ExplorerTxStatus.UNAVAILABLE ->
                        throw RefusedException(UnconfirmedTxRemovalRequest.EXPLORER_UNAVAILABLE)
                    ExplorerTxStatus.UNKNOWN -> {
                        members[child] = member
                        queue += child
                    }
                }
            }
            if (members.size > MAX_CHAIN) {
                log.warn("an unconfirmed transaction's chain is longer than {}; not removing it", MAX_CHAIN)
                throw RefusedException(UnconfirmedTxRemovalRequest.NOT_ELIGIBLE)
            }
        }
        return members.values.toList()
    }

    /**
     * Applies what is owed without a process restart, for a caller that has stopped the SDK
     * engines and starts them again afterwards (the blockchain service's
     * `ACTION_APPLY_TX_REMOVALS`, sent by the Remove button): the SDK wallet manager is reloaded
     * from the database ([DashSdkService.reloadWalletManager]), which deletes the owed rows while
     * no engine holds them. The caller then runs [finishOwed].
     *
     * Never throws except cancellation: what could not be applied stays owed and is applied at
     * the next process start instead.
     */
    suspend fun applyNow() {
        try {
            val reloaded = sdkService.reloadWalletManager()
            log.info("removal: SDK wallet manager {}", if (reloaded) "reloaded" else "not running, nothing reloaded")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("could not reload the SDK wallets for the removal; owed removals stay owed", e)
        } finally {
            // Also after a failed or cancelled reload, which may have torn the runtime down: what
            // the binder and the payment watch know about the old manager is stale either way, and
            // both resets only make the next pass do what a fresh process does.
            withContext(NonCancellable) {
                walletBinder.get().resetForRuntimeReload()
                pendingPaymentVerifier.get().forgetEngineReservations()
            }
        }
    }

    /**
     * Whether a removal is owed whose rows are still in the SDK store: the blockchain service then
     * applies it with a reload ([applyNow]) rather than only finishing what was applied. True
     * when the owed removals cannot be read, so the reload, which is safe to run, is not skipped.
     */
    suspend fun hasUnapplied(): Boolean = try {
        config.getAllOrThrow().any { !it.excised }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not read the owed transaction removals; applying them to be safe", e)
        true
    }

    /**
     * Suspends until no removal of [txIdHex] is owed any more (it was finished, or dropped
     * because the transaction confirmed meanwhile: [isGone] tells which) and returns true. Returns
     * false at once when the owed removals cannot be read: that never reads as finished.
     */
    suspend fun awaitFinished(txIdHex: String): Boolean {
        val txId = normalized(txIdHex)
        return try {
            config.observeAllOrThrow().first { owed -> owed.none { it.txIdHex == txId } }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not read the owed removals while waiting for one to finish", e)
            false
        }
    }

    /**
     * Whether the SDK store no longer has [txIdHex]: after [awaitFinished], what tells a removal
     * that happened from one dropped because the transaction confirmed or locked meanwhile. False
     * when that cannot be read.
     */
    suspend fun isGone(txIdHex: String): Boolean = try {
        val wireTxid = wireTxidBytesOrNull(normalized(txIdHex))
        val db = sdkService.databaseOrNull()
        wireTxid != null && db != null && withContext(Dispatchers.IO) {
            readUnconfirmedTxRemovalRow(db.openHelper.readableDatabase, wireTxid) == null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not tell whether a removed transaction is gone", e)
        false
    }

    /**
     * Finishes every removal whose rows are already gone from the SDK store: the history row is
     * deleted, a rescan from the wallet's birth durably owed and the pending-payment record
     * durably settled, in that order, and only then is the removal forgotten. A step that cannot be done leaves the removal owed; the
     * next call starts over, and every step is safe to repeat. Never throws except cancellation.
     */
    suspend fun finishOwed() = finishMutex.withLock {
        try {
            if (config.getAllOrThrow().isEmpty()) return@withLock
            // Start-up deletes the rows of what is still owed before the wallets load: let it
            // run first, so a removal it applies now is finished in this same call.
            sdkService.ensureStarted()
            val excised = config.getAllOrThrow().filter { it.excised }
            if (excised.isEmpty()) return@withLock
            val loaded = sdkService.loadedWalletIds().map { it.lowercase(Locale.ROOT) }
            for (removal in excised) {
                // Only for the wallet that is loaded now: another wallet's removal waits for it.
                if (removal.walletIdHex !in loaded) continue
                finish(removal)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("could not finish the owed transaction removals; they stay owed", e)
        }
    }

    private suspend fun finish(removal: OwedUnconfirmedTxRemoval) {
        // The history row first, under the row-write lock: an SDK display pass that read the
        // row before the reload re-reads under that lock and finds it gone, and every pass after
        // the reload reads an engine that no longer has the transaction.
        displayCacheRefreshBus.rowWrites.withLock { txDisplayCacheDao.deleteByIds(listOf(removal.txIdHex)) }
        // The safety net that restores a removed transaction that is in a block after all: a
        // rescan from the wallet's birth, owed durably, the debt the binder keeps until the rewind
        // has reached disk ([SdkWalletBinder.oweSpvRescanForReset]). One already owed (a Rescan
        // Blockchain's) covers it. Owed as a first scan, as a Rescan Blockchain is
        // ([L1ShadowSyncService.forgetFirstSyncDoneThenOweRescan]): the removed transaction's
        // inputs read unspent again, so every send waits for the rescan; if the first-sync record
        // cannot be removed, nothing is owed and the removal stays owed.
        if (!fullRescanOwed() &&
            !scanner.get().forgetFirstSyncDoneThenOweRescan("transaction removal") {
                walletBinder.get().oweSpvRescanForReset()
            }
        ) {
            log.warn("the recovery rescan for removed transaction {} could not be owed yet", removal.txIdHex)
            return
        }
        // An InstantSend lock that the app recorded after the last check before the deletion:
        // the payment has happened. Its pending record stays, and the watch settles it as paid
        // on that lock; the rescan above restores the transaction once it is mined.
        if (instantSendLockDao.getLockedTxIds(listOf(removal.txIdHex)).isNotEmpty()) {
            config.remove(removal)
            log.warn("removed transaction {} is InstantSend-locked; its pending payment is kept", removal.txIdHex)
            return
        }
        // Likewise one the engines, started again after the reload, have found anew (in a block,
        // say) before this ran: it is not gone, and the watch settles its record on that evidence.
        if (presentInStoreOrThrow(removal.txIdHex)) {
            config.remove(removal)
            log.warn("removed transaction {} is back in the SDK store; its pending payment is kept", removal.txIdHex)
            return
        }
        // Last, as it is the step that can be left half done: a record whose removal did not
        // land is retried by the verifier itself, and this removal is forgotten at the next call
        // (the next start) once it has.
        if (!pendingPaymentVerifier.get().discardRemovedByUser(Sha256Hash.wrap(removal.txIdHex))) {
            log.warn("the pending payment of removed transaction {} is not settled yet", removal.txIdHex)
            return
        }
        config.remove(removal)
        log.info("removal of unconfirmed transaction {} finished", removal.txIdHex)
    }

    /**
     * Whether the SDK store has [txIdHex] again. Strict: an unreadable store throws, so the
     * removal stays owed rather than reading as either answer.
     */
    private suspend fun presentInStoreOrThrow(txIdHex: String): Boolean {
        val wireTxid = requireNotNull(wireTxidBytesOrNull(normalized(txIdHex))) { "malformed transaction id" }
        val db = checkNotNull(sdkService.databaseOrNull()) { "the SDK database is not open" }
        return withContext(Dispatchers.IO) {
            readUnconfirmedTxRemovalRow(db.openHelper.readableDatabase, wireTxid) != null
        }
    }

    /**
     * Whether a Rescan Blockchain's rewind to the wallet's birth is owed
     * ([DashPayConfig.SDK_RECOVERY_RESCAN_OWED]). An unreadable flag reads as not owed, so the
     * removal owes the rescan itself: owing it twice is only slower.
     */
    private suspend fun fullRescanOwed(): Boolean = try {
        dashPayConfig.getPreservingErrors(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("could not read whether a full rescan is owed; arming the removal's own rescan", e)
        false
    }

    /** [txId] as the transaction a removal is asked for, or null when it cannot be. Throws on an unreadable state. */
    private suspend fun candidateOrNull(txId: String): Candidate? {
        if (!cutoverCoordinator.sdkOwnsL1Flow().first()) return null
        val db = sdkService.databaseOrNull() ?: return null
        val walletIdHex = sdkService.loadedWalletIds().singleOrNull()?.lowercase(Locale.ROOT) ?: return null
        val walletId = walletIdFromHex(walletIdHex) ?: return null
        if (config.getAllOrThrow().any { it.walletIdHex == walletIdHex && it.txIdHex == txId }) return null
        val store = withContext(Dispatchers.IO) { db.openHelper.readableDatabase }
        val member = eligibleMemberOrNull(store, walletId, txId) ?: return null
        return Candidate(walletIdHex, walletId, store, member)
    }

    /** [txId] as a member of [picked]'s chain when it qualifies for removal by itself, else null. */
    private suspend fun memberOrNull(picked: Candidate, txId: String): Member? =
        eligibleMemberOrNull(picked.store, picked.walletId, txId)

    private suspend fun eligibleMemberOrNull(store: SupportSQLiteDatabase, walletId: ByteArray, txId: String): Member? =
        assess(store, walletId, txId).let { (eligibility, member) ->
            member.takeIf { eligibility == UnconfirmedTxRemovalEligibility.ELIGIBLE }
        }

    /** [txId]'s eligibility, and its member when it is eligible. */
    private suspend fun assess(
        store: SupportSQLiteDatabase,
        walletId: ByteArray,
        txId: String
    ): Pair<UnconfirmedTxRemovalEligibility, Member?> {
        val wireTxid = wireTxidBytesOrNull(txId) ?: return UnconfirmedTxRemovalEligibility.NOT_FOUND to null
        val locked = instantSendLockDao.getLockedTxIds(listOf(txId)).isNotEmpty()
        return withContext(Dispatchers.IO) {
            val row = readUnconfirmedTxRemovalRow(store, wireTxid)
            val touchesWallet = row != null && countWalletCoinsTouchedBy(store, walletId, wireTxid) > 0
            val eligibility = unconfirmedTxRemovalEligibility(row, locked, touchesWallet)
            eligibility to row?.takeIf { eligibility == UnconfirmedTxRemovalEligibility.ELIGIBLE }
                ?.let { Member(txId, it.firstSeenSecs) }
        }
    }

    /**
     * Whether a parent of a transaction being removed may stay behind: it is final (in a block,
     * or locked), so the coin it created is real and simply becomes unspent again. An unconfirmed
     * parent that cannot be removed with its child may be just as dead, and leaving it would hand
     * its coin back to coin selection.
     */
    private fun mayStayBehind(eligibility: UnconfirmedTxRemovalEligibility): Boolean =
        eligibility == UnconfirmedTxRemovalEligibility.CONFIRMED || eligibility == UnconfirmedTxRemovalEligibility.NOT_FOUND

    private fun normalized(txIdHex: String) = txIdHex.lowercase(Locale.ROOT)

    private companion object {
        private val log = LoggerFactory.getLogger(UnconfirmedTxRemovalService::class.java)

        /** More transactions than any real chain of unconfirmed wallet payments; bounds the explorer calls. */
        private const val MAX_CHAIN = 25
    }
}
