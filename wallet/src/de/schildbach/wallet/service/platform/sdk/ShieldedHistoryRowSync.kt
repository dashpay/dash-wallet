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
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.database.dao.ExchangeRatesDao
import de.schildbach.wallet.database.dao.ShieldedHistoryMetaDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.ShieldedHistoryBaseline
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.util.Constants
import org.bitcoinj.core.NetworkParameters
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the Home history's shielded-activity rows (`tx_display_cache` rows with
 * `source = SOURCE_SHIELDED`, see [planShieldedHistoryRowOrSkip]) in step with the SDK's
 * `shielded_activities` table for the ACTIVE wallet
 * ([ShieldedBalanceService.observeShieldedActivityOrNotReady] follows the ready
 * wallet id). Each snapshot is planned and applied with
 * [TxDisplayCacheDao.replaceShieldedRows] — L1 rows are never touched — and the
 * pager is told through [DisplayCacheRefreshBus.signalChanged].
 *
 * Fail closed:
 * - "not ready" (`null`, e.g. before bring-up or after a wipe reset) changes
 *   nothing: unknown is not empty, so existing rows stay. Only a READY wallet's
 *   real (possibly empty) list replaces them.
 * - a failed read (feed, counterparty ownership, payout txo) or write logs (no
 *   values) and keeps the rows: nothing of that pass is written. The feed is
 *   re-subscribed after [retryDelayMs], which re-emits the current snapshot and
 *   so retries the pass.
 *
 * Re-plan triggers: every activity emission, and every L1 display write
 * ([DisplayCacheRefreshBus.changes], debounced by [replanDebounceMs]) — an own
 * withdrawal's "Unshielded" row must go once its Core payout lands, which
 * changes no shielded row. Between the L1 row's insert and that debounced
 * re-plan both rows can briefly show (at most ~[replanDebounceMs] plus one
 * pass). A plan equal to the stored rows writes and signals nothing, so the
 * sync's own writes do not loop through the bus. A third trigger is the current
 * rate of the selected currency becoming available ([rateAvailability]), so rows
 * written while no rate was loaded get one without waiting for other activity.
 *
 * Fiat rate (the L1 rows' policy, `planL1DisplaySync`): a row is stamped with the
 * CURRENT rate of the selected currency ([readCurrentRate]) when it is first written
 * or, if no rate was loaded then, on the first pass that has one; once a row has a
 * rate it keeps it for good ([TxDisplayCacheDao.replaceShieldedRows] carries it over
 * in the same transaction), across re-plans and currency changes. There is no
 * historical-rate source by date, so an undated (restored) entry is stamped like any
 * other: L1 does the same for a restored transaction without a stored rate. A failed
 * rate read leaves the rate null for that pass; it never fails the pass or drops rows.
 *
 * Names and dates (MO-1248, [historyMeta]): a Sent row to an address the app recorded a private
 * payment to is "Sent to <name>" and carries the recipient's identity id, so their profile lists
 * it ([tipRecipientFor]); an undated receipt is dated by when its note was first seen, once the
 * wallet's first sync has finished ([planReceiptFirstSeen]; [syncReady] sets the wallet's
 * baseline, a re-plan trigger too, as is a new recipient record). Both key off data that
 * survives the SDK replacing a row (platform#6886): the address, the note. A row the SDK drops
 * is dropped here too: every pass replaces the shielded rows with exactly the planned set. A
 * failed metadata read or write fails the pass like any other read: nothing is written.
 *
 * Lifecycle: [start] is idempotent and once-per-process (called beside
 * [CutoverUiDataService.start]). The wallet wipe calls [stopForWalletWipe]
 * BEFORE the display cache is cleared — it cancels AND joins the collector, so
 * no write planned from the wiped wallet can land after the clear — and
 * [resumeAfterWalletWipe] once it is done.
 */
@OptIn(kotlinx.coroutines.FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Singleton
class ShieldedHistoryRowSync internal constructor(
    private val shieldedBalanceService: ShieldedBalanceService,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus,
    private val resolveString: (Int) -> String,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val retryDelayMs: Long,
    private val replanDebounceMs: Long = DEFAULT_REPLAN_DEBOUNCE_MS,
    /** The current rate of the selected currency, or null when none is loaded. May throw. */
    private val readCurrentRate: suspend () -> TxStoredRate? = { null },
    /** Whether a current rate of the selected currency is loaded; a re-plan trigger only. */
    private val rateAvailability: Flow<Boolean> = flowOf(false),
    /** The network the counterparty addresses are encoded for (route pills). */
    private val networkParameters: NetworkParameters = de.schildbach.wallet.Constants.NETWORK_PARAMETERS,
    /**
     * The app-side names and dates (MO-1248): whom a private payment paid, when a receipt's
     * note was first seen and where the wallet's first-seen dating began. Null: rows are
     * planned without them (generic "Sent", undated receipts stay undated).
     */
    private val historyMeta: ShieldedHistoryMetaDao? = null,
    /** Whether the shielded runtime's first sync pass of this session has finished; a re-plan trigger too. */
    private val syncReady: Flow<Boolean> = flowOf(false),
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Inject
    constructor(
        shieldedBalanceService: ShieldedBalanceService,
        txDisplayCacheDao: TxDisplayCacheDao,
        displayCacheRefreshBus: DisplayCacheRefreshBus,
        exchangeRatesDao: ExchangeRatesDao,
        walletUIConfig: WalletUIConfig,
        @ApplicationContext context: Context,
        shieldedHistoryMetaDao: ShieldedHistoryMetaDao
    ) : this(
        shieldedBalanceService,
        txDisplayCacheDao,
        displayCacheRefreshBus,
        { res -> context.getString(res) },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        Dispatchers.IO,
        DEFAULT_RETRY_DELAY_MS,
        readCurrentRate = {
            // The rate source the L1 rows use: the exchange_rates row of the selected
            // currency. A failed setting read throws (no fallback currency is stamped).
            val code = walletUIConfig.getPreservingErrors(WalletUIConfig.SELECTED_CURRENCY)
                ?: Constants.DEFAULT_EXCHANGE_CURRENCY
            exchangeRatesDao.getExchangeRateForCurrency(code)?.fiat
                ?.takeIf { it.isPositive }
                ?.let { TxStoredRate(it.currencyCode, it.value) }
        },
        rateAvailability = walletUIConfig.observePreservingErrors(WalletUIConfig.SELECTED_CURRENCY)
            .flatMapLatest { selected ->
                val code = selected ?: Constants.DEFAULT_EXCHANGE_CURRENCY
                exchangeRatesDao.observeAll().map { rates -> rates.any { it.currencyCode == code } }
            },
        historyMeta = shieldedHistoryMetaDao,
        syncReady = shieldedBalanceService.shieldedSyncStatus.map { it == ShieldedSyncStatus.READY }
    )

    companion object {
        private val log = LoggerFactory.getLogger(ShieldedHistoryRowSync::class.java)
        private const val DEFAULT_RETRY_DELAY_MS = 30_000L
        private const val DEFAULT_REPLAN_DEBOUNCE_MS = 2_000L

        /** Bound variables per first-seen read (SQLite caps them at 999 on older devices). */
        private const val FIRST_SEEN_READ_CHUNK = 500
    }

    private val lock = Any()

    /** The collector; written under [lock]. */
    private var job: Job? = null

    /** [start] was called (so [resumeAfterWalletWipe] restarts). Written under [lock]. */
    private var startRequested = false

    /** Set by [stopForWalletWipe] until [resumeAfterWalletWipe]. Written under [lock]. */
    private var wipeFenced = false

    /** The wallet of the last non-null snapshot the collector saw (never logged). */
    @Volatile
    private var lastSeenWalletIdHex: String? = null

    /**
     * The wiped wallet, held off after [resumeAfterWalletWipe]: the shielded
     * service's wipe reset does not clear its ready wallet id, so the resumed
     * feed can still serve the wiped wallet's activity. Its snapshots are
     * ignored until the feed reports "not ready" (the runtime was torn down —
     * a same-seed restore may then legitimately bring the same id back) or a
     * different wallet. Null = nothing held.
     */
    @Volatile
    private var heldWalletIdHex: String? = null

    /** Idempotent: launches the collector unless it runs or a wipe holds it stopped. */
    fun start() {
        synchronized(lock) {
            startRequested = true
            if (wipeFenced || job?.isActive == true) return
            job = scope.launch(ioDispatcher) { collectLoop() }
        }
    }

    /**
     * Stop the collector for a wallet wipe and WAIT until it is gone, so no
     * snapshot of the wiped wallet is written after the cache clear. Stays
     * stopped until [resumeAfterWalletWipe].
     */
    suspend fun stopForWalletWipe() {
        val running = synchronized(lock) {
            wipeFenced = true
            job.also { job = null }
        }
        running?.cancelAndJoin()
        // After the join: the collector can no longer move lastSeenWalletIdHex.
        heldWalletIdHex = lastSeenWalletIdHex
        log.info("shielded history rows: sync stopped for the wallet wipe")
    }

    /**
     * Lift [stopForWalletWipe]'s fence and restart (when [start] ran before).
     * Non-suspending so the wipe can call it from a `finally`. The restarted
     * collector writes nothing for the wiped wallet (see [heldWalletIdHex]).
     */
    fun resumeAfterWalletWipe() {
        val restart = synchronized(lock) {
            wipeFenced = false
            startRequested
        }
        if (restart) start()
    }

    private suspend fun collectLoop() {
        while (true) {
            try {
                // Re-plan on every activity emission AND after L1 display writes
                // (debounced): an own withdrawal's row must go once its Core payout
                // lands, which changes no shielded row. Our own writes tick the bus
                // too, but an unchanged plan writes nothing and signals nothing.
                val l1Changes = displayCacheRefreshBus.changes
                    .debounce(replanDebounceMs)
                    .onStart { emit(Unit) }
                // A rate becoming available re-plans so unrated rows get one; a failed
                // availability feed only stops this trigger (logged), never the sync.
                val rateChanges = rateAvailability
                    .catch { t -> log.warn("shielded history rows: rate feed failed ({})", t.javaClass.simpleName) }
                    .onStart { emit(false) }
                    .distinctUntilChanged()
                // A recipient recorded for a payment names its row ("Sent to <name>"): the
                // record is written before the send, but re-plan on it too.
                val recipientChanges = historyMeta?.observeTipRecipients()?.map { } ?: flowOf(Unit)
                // The first sync pass finishing sets the wallet's first-seen baseline.
                val readiness = syncReady.onStart { emit(false) }.distinctUntilChanged()
                combine(
                    shieldedBalanceService.observeShieldedActivityOrNotReady(),
                    l1Changes,
                    rateChanges,
                    recipientChanges,
                    readiness
                ) { snapshot, _, _, _, ready -> snapshot to ready }
                    .conflate()
                    .collect { (snapshot, ready) -> applySnapshot(snapshot, ready) }
                // The feed is not expected to complete; resubscribe after a pause if it does.
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // A failed feed OR a failed write: rows stay as they are, and the
                // resubscription after the pause re-emits the current snapshot, so a
                // write that failed while the feed is quiet is retried. No values:
                // the exception class only.
                log.warn("shielded history rows: sync pass failed ({}); keeping rows, retrying", t.javaClass.simpleName)
            }
            delay(retryDelayMs)
        }
    }

    /**
     * Apply one activity snapshot: `null` (not ready) is a no-op; a list
     * (possibly empty) replaces the shielded rows, each entry planned with its
     * counterparty ownership resolved against the snapshot's own wallet, the
     * restored own-shield duplicates dropped ([ownShieldReceivedDuplicates])
     * and the undated entries ordered by chain position ([minNotePositionOf]).
     * Returns true when the rows were written (false when nothing changed).
     * The status of each row ("Pending" / "Failed" / …) comes from its entry, so a
     * status change re-plans through the activity emission it causes.
     * A failed ownership, lock, note or own-address read ([ShieldedStoreReadException]; the
     * own-shield evidence includes the OVK-recovered outgoing notes) or a failed write
     * THROWS before anything is written (the replace is one transaction), so
     * the existing rows stay and [collectLoop] retries the pass.
     */
    internal suspend fun applySnapshot(snapshot: ShieldedActivitySnapshot?, syncReady: Boolean = false): Boolean {
        if (snapshot == null) {
            heldWalletIdHex = null
            return false
        }
        val held = heldWalletIdHex
        if (held != null) {
            if (held.equals(snapshot.walletIdHex, ignoreCase = true)) return false
            heldWalletIdHex = null
        }
        lastSeenWalletIdHex = snapshot.walletIdHex
        val ownership = shieldedBalanceService.counterpartyOwnerships(snapshot.walletIdHex, snapshot.entries)
        // Evidence reads, each only when the snapshot needs it. Each throws
        // ShieldedStoreReadException on a failed read: nothing is written and
        // the pass is retried, so a read failure never hides or deletes a row.
        val ownShieldNoteCredits = if (snapshot.entries.any { it.kindTag == ShieldedActivityKindTag.RECEIVED }) {
            shieldedBalanceService.ownShieldLockNoteCredits(snapshot.walletIdHex)
        } else {
            emptyList()
        }
        val meta = historyMeta
        // The wallet's first-seen baseline (MO-1248), set once: by the first pass after the
        // first sync finished. A failed read or write throws: nothing is written this pass.
        // No known scan position (null) is not "nothing before now" (-1): a later pass sets it.
        var baselinePosition = meta?.getBaseline(snapshot.walletIdHex)?.maxNotePosition
        val establishBaseline = meta != null && baselinePosition == null && syncReady
        val positionsByCmx = if (establishBaseline || snapshot.entries.any { it.timestampMs <= 0 }) {
            shieldedBalanceService.notePositionsByCmx(snapshot.walletIdHex)
        } else {
            emptyMap()
        }
        if (establishBaseline && meta != null) {
            // Everything up to the last scanned position is the wallet's history, a note of an
            // identity's account that is found only later included: only notes above it are
            // dated by first sight.
            val scanned = shieldedBalanceService.lastScannedNotePosition(snapshot.walletIdHex)
            if (scanned != null) {
                val position = maxOf(maxNotePositionOf(positionsByCmx), scanned)
                meta.insertBaseline(ShieldedHistoryBaseline(snapshot.walletIdHex, position, clock()))
                baselinePosition = meta.getBaseline(snapshot.walletIdHex)?.maxNotePosition ?: position
            }
        }
        // Names: whom each recorded private payment paid, by address. Dates: when each undated
        // receipt's note was first seen. Both survive the SDK replacing a row (they key off the
        // address and the note, never the entry id).
        val recipientsByAddress = if (meta != null && snapshot.entries.any(::isNameableTipSend)) {
            meta.getTipRecipients().groupBy { it.addressHex }
        } else {
            emptyMap()
        }
        val firstSeen = if (meta != null) {
            val cmxs = undatedReceiptCmxs(snapshot.entries, positionsByCmx)
            val stored = if (cmxs.isEmpty()) {
                emptyMap()
            } else {
                cmxs.chunked(FIRST_SEEN_READ_CHUNK).flatMap { meta.getFirstSeen(it) }
                    .associate { it.cmxHex to it.firstSeenMs }
            }
            planReceiptFirstSeen(snapshot.entries, positionsByCmx, baselinePosition, stored, clock())
        } else {
            ReceiptFirstSeenPlan(emptyMap(), emptyList())
        }
        // Principal evidence for entries the SDK recorded no amount for (a restored
        // send, say): the values of the notes they link. Its OVK-recovered outgoing
        // cmxs are also the own-shield evidence: only a Received whose notes the
        // wallet built can be a restored own shield, never a third-party payment.
        val noteValues = if (ownShieldNoteCredits.isNotEmpty() || snapshot.entries.any { it.amountCredits <= 0 }) {
            shieldedBalanceService.noteValuesByCmx(snapshot.walletIdHex)
        } else {
            ShieldedNoteValues.EMPTY
        }
        // The wallet's own default Orchard address, when an entry pays an Orchard address:
        // a stored send to it is a self-transfer with no row (isOwnShieldedAddressSpend).
        val ownShieldedAddress = if (snapshot.entries.any(::paysOrchardAddress)) {
            shieldedBalanceService.ownShieldedDefaultAddress(snapshot.walletIdHex)
        } else {
            null
        }
        // Its identity accounts', when a send of Shielded's may pay one: a move into Identity
        // Shielded is known by it until its receipt is recorded, and for good when it failed.
        val identityShieldedAddresses = if (snapshot.entries.any(::mayPayIdentityShielded)) {
            shieldedBalanceService.ownIdentityShieldedAddresses(snapshot.walletIdHex)
        } else {
            emptyMap()
        }
        // The receiving half of a move between the wallet's own shielded accounts is no
        // restored own shield: it never consumes a lock another receipt may be the duplicate of.
        val ownTransfers = ownShieldedAccountTransfers(snapshot.entries, ownShieldedAddress, identityShieldedAddresses)
        val ownShieldDuplicates = ownShieldReceivedDuplicates(
            snapshot.entries.filter { ownTransfers[shieldedHistoryRowId(it.accountIndex, it.id)] == null },
            ownShieldNoteCredits,
            noteValues.outgoing.keys
        )
        val plan = planShieldedHistoryRows(
            snapshot.entries,
            { ownership[shieldedHistoryRowId(it.accountIndex, it.id)] ?: CounterpartyOwnership.UNKNOWN },
            resolveString,
            ownShieldDuplicates,
            { entry -> if (entry.timestampMs <= 0) minNotePositionOf(entry, positionsByCmx) else null },
            { entry -> counterpartyDisplayAddress(entry, networkParameters) },
            noteValues,
            ownShieldedAddress,
            { entry -> firstSeen.datesByRowId[shieldedHistoryRowId(entry.accountIndex, entry.id)] },
            { entry -> tipRecipientFor(entry, recipientsByAddress) },
            identityShieldedAddresses
        )
        if (plan.skipped.isNotEmpty()) {
            // Counts only — never ids, amounts or memos.
            log.info("shielded history rows: {} planned, skipped {}", plan.rows.size, plan.skipped)
        }
        val rate = currentRateOrNull()
        currentCoroutineContext().ensureActive()
        // The first sights before the rows that show them: a row is never dated by a sight
        // that was not kept (a later pass would date it again, later).
        if (meta != null && firstSeen.toRecord.isNotEmpty()) meta.insertFirstSeen(firstSeen.toRecord)
        if (!txDisplayCacheDao.replaceShieldedRows(plan.rows, rate?.fiatCode, rate?.fiatValue)) return false
        displayCacheRefreshBus.signalChanged()
        return true
    }

    /**
     * The current rate to stamp on rows that have none, or null (no rate loaded, or
     * the read failed: rows stay unrated this pass and a later pass fills them).
     */
    private suspend fun currentRateOrNull(): TxStoredRate? = try {
        readCurrentRate()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // No values: the exception class only.
        log.warn("shielded history rows: rate read failed ({}); rows keep no rate this pass", t.javaClass.simpleName)
        null
    }
}
