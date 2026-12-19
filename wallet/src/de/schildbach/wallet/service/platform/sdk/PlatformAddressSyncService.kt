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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What [PlatformAddressSyncService] needs from the SDK, as a seam so the
 * start/stop fencing is testable on the host JVM.
 */
internal interface PlatformAddressSyncSource {
    /**
     * Whether the loop may run now: the cutover is committed, this process's
     * bind pass established the app wallet, and the live SDK runtime has
     * exactly that one wallet loaded. Never starts the SDK. Throws when the
     * cutover state cannot be read (the caller then does not start).
     */
    suspend fun ready(): Boolean

    suspend fun isRunning(): Boolean

    suspend fun start()

    /** Stop the loop of the live runtime; a no-op when no runtime is up. */
    suspend fun stop()

    /**
     * Run one pass now and return when it ends (network-bound, seconds), without stopping or
     * starting the loop. Called only while [isRunning] read true. Returns at once, running
     * nothing, when a pass (the loop's or another sync-now) is already in flight. Throws when
     * no live SDK runtime is up or the native call fails.
     */
    suspend fun syncNow()
}

private class DashSdkPlatformAddressSyncSource(
    private val sdkService: DashSdkService,
    private val sdkWalletBinder: SdkWalletBinder,
    private val dashPayConfig: DashPayConfig
) : PlatformAddressSyncSource {

    /** The live, open manager, or null. Never boots the SDK. */
    private fun liveManager() = sdkService.walletManagerOrNull()?.takeUnless { it.isClosed }

    override suspend fun ready(): Boolean {
        val cutoverCommitted = dashPayConfig.cutoverCommittedOrThrow()
        if (!cutoverCommitted || !sdkWalletBinder.bindEstablished.value) return false
        return liveManager()?.wallets?.value?.size == 1
    }

    override suspend fun isRunning(): Boolean = liveManager()?.isPlatformAddressSyncRunning() == true

    override suspend fun start() {
        checkNotNull(liveManager()) { "SDK wallet manager not running" }.startPlatformAddressSync()
    }

    override suspend fun stop() {
        liveManager()?.stopPlatformAddressSync()
    }

    /**
     * `PlatformWalletManager.syncPlatformAddressNow()` (platform#6414; JNI →
     * `platform_wallet_manager_platform_address_sync_sync_now` → Rust
     * `PlatformAddressSyncManager::sync_now`, the call iOS makes). It blocks for one whole pass
     * over every loaded wallet on a big-stack native thread, or returns at once when the pass
     * slot is taken. Per-wallet failures do not throw (they reach `syncEvents`); cancelling the
     * caller does not interrupt a pass already in native code. Without a live manager this
     * throws instead of booting the SDK, so the caller reports no pass (fail closed).
     */
    override suspend fun syncNow() {
        checkNotNull(liveManager()) { "SDK wallet manager not running" }.syncPlatformAddressNow()
    }
}

/**
 * Starts and stops the SDK's Platform-address (BLAST) balance sync loop.
 *
 * Without it the wallet only knew the Platform-address balances it wrote
 * itself (funding / transfer changesets): credits another wallet sent to one
 * of our addresses never appeared. The loop is Rust-owned; each pass queries
 * every loaded wallet's addresses incrementally, updates the wallet's
 * in-memory balances (what `ManagedPlatformWallet.addressesWithBalances()`
 * reads) and persists them through the SDK's persistence handler
 * (`platform_addresses` rows, `platform_addresses_sync_states` watermark). A
 * failed pass changes nothing: the last persisted balance stays.
 *
 * Cadence is the SDK default (15 s, Rust `DEFAULT_SYNC_INTERVAL_SECS`; the
 * Kotlin SDK exposes no setter for this loop). It runs only while the
 * blockchain service runs: [PlatformSyncService] starts it from its engine
 * kick after the bind pass and stops it with the other engines on teardown
 * and before a wallet wipe (whose SDK close also stops it natively, and whose
 * removal cascade deletes the wallet's rows and watermark).
 *
 * Not `resetPlatformAddressSyncState()`: the SDK reserves that for an
 * explicit "clear and resync" of Platform balances. A Core rescan does not
 * touch Platform-address state, and a wipe removes the wallet instead.
 *
 * Fencing: [stop] bumps [stopGeneration] before it waits for an in-flight
 * start, and a start refuses (or undoes itself) when the generation it was
 * issued under has moved, so a stop can never be overtaken by a start that
 * was decided before it.
 *
 * After a send or transfer that changes a Platform-address balance,
 * [schedulePlatformResync] asks for a pass at 0, 4 and 12 s (iOS
 * `ShieldedTransferCoordinator.schedulePlatformResync`). [syncNow] runs one
 * pass through the SDK's sync-now (`PlatformWalletManager.syncPlatformAddressNow`)
 * and never stops or starts the loop, so the new balance shows within seconds
 * instead of at the next 15 s tick.
 *
 * Sync-now fencing: the SDK's stop is cancel-only for the loop and does not
 * gate sync-now at all (a request already dispatched runs its whole pass, and
 * one dispatched after the stop runs too). So [syncNow] runs its pass outside
 * [mutex] (a pass takes seconds, and must not hold up [stop] or [startIfReady])
 * but registers it in [syncNowsInFlight] first and re-reads the generation, and
 * [stop] waits (bounded, [syncNowDrainTimeoutMs]) for the count to reach zero.
 * A sync-now decided before a stop therefore either sees the stop and runs
 * nothing, or is waited out by it.
 */
@Singleton
class PlatformAddressSyncService internal constructor(
    private val source: PlatformAddressSyncSource,
    private val stopLockTimeoutMs: Long = STOP_LOCK_TIMEOUT_MS,
    /** Where [schedulePlatformResync] runs; null (host tests' default) schedules nothing. */
    private val scope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** The requested passes' offsets from the trigger ([RESYNC_OFFSETS_MS]); ascending. */
    private val resyncOffsetsMs: List<Long> = RESYNC_OFFSETS_MS,
    /** [stop]'s bound on waiting for sync-now passes still in the SDK ([SYNC_NOW_DRAIN_TIMEOUT_MS]). */
    private val syncNowDrainTimeoutMs: Long = SYNC_NOW_DRAIN_TIMEOUT_MS,
    /** Test seam: runs in [schedulePlatformResync] between its generation read and [resyncLock]. */
    private val beforeResyncLock: () -> Unit = {}
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        sdkWalletBinder: SdkWalletBinder,
        dashPayConfig: DashPayConfig,
        applicationScope: CoroutineScope
    ) : this(
        DashSdkPlatformAddressSyncSource(sdkService, sdkWalletBinder, dashPayConfig),
        scope = applicationScope
    )

    private val log = LoggerFactory.getLogger(PlatformAddressSyncService::class.java)
    private val mutex = Mutex()
    private val generation = AtomicLong(0)

    /**
     * [syncNow] calls admitted under [mutex] whose SDK call has not returned yet. Each one
     * re-reads [generation] after registering here, so once [stop] has bumped the generation
     * the count can only fall; [stop] waits (bounded) for it to reach zero.
     */
    private val syncNowsInFlight = MutableStateFlow(0)

    /** Sample before deciding to start; pass it to [startIfReady]. */
    fun stopGeneration(): Long = generation.get()

    /**
     * Start the loop if [PlatformAddressSyncSource.ready] and no [stop] has
     * happened since [expectedStopGeneration] was sampled. Idempotent. Never
     * throws except [CancellationException]; returns whether the loop is
     * running afterwards.
     */
    suspend fun startIfReady(expectedStopGeneration: Long): Boolean = try {
        mutex.withLock {
            fun superseded() = generation.get() != expectedStopGeneration
            when {
                superseded() -> {
                    log.info("Platform address sync not started: an engine stop arrived since the start was decided")
                    false
                }
                !source.ready() -> {
                    log.info("Platform address sync not started: the SDK wallet is not bound yet")
                    false
                }
                source.isRunning() -> true
                else -> {
                    source.start()
                    if (superseded()) {
                        // The stop that moved the generation timed out on the
                        // lock and could not reach the loop started here.
                        log.info("Platform address sync start superseded by a stop; stopping it again")
                        source.stop()
                        false
                    } else {
                        log.info("Platform address sync started")
                        true
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("Platform address sync start failed; the next engine kick retries", e)
        false
    }

    /**
     * Run one pass now: iOS `PlatformAddressSyncCoordinator.syncNow()` through
     * [PlatformAddressSyncSource.syncNow], which never stops or starts the loop and returns when
     * the pass ends (or at once when one is already in flight). Returns false without asking
     * when a stop arrived since the call, the wallet is not ready, the loop is not running
     * (unlike iOS this never starts it: the loop runs only while the blockchain service does,
     * see the class KDoc), no live SDK runtime is up, or any of that cannot be read (fail
     * closed); false too when the SDK call fails. The checks run under [mutex], the pass outside
     * it, fenced by [stop] through [syncNowsInFlight] (class KDoc). Runs on [ioDispatcher];
     * never throws except [CancellationException].
     */
    suspend fun syncNow(): Boolean {
        val expectedStopGeneration = generation.get()
        return try {
            withContext(ioDispatcher) {
                val admitted = mutex.withLock {
                    val current = generation.get() == expectedStopGeneration &&
                        source.ready() &&
                        source.isRunning()
                    if (current) syncNowsInFlight.update { it + 1 }
                    current
                }
                if (!admitted) return@withContext false
                try {
                    // Re-read after registering: a stop that bumped the generation before the
                    // increment is seen here; one that bumps it later sees the count and waits.
                    if (generation.get() != expectedStopGeneration) {
                        false
                    } else {
                        source.syncNow()
                        true
                    }
                } finally {
                    syncNowsInFlight.update { it - 1 }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Platform address sync-now failed; the 15 s loop catches up ({})", safeErrorSummary(e))
            false
        }
    }

    /** Guards [resyncJob]: one scheduled resync at a time, the newest wins. */
    private val resyncLock = Any()
    private var resyncJob: Job? = null

    /**
     * After a send or transfer that changed a Platform-address balance (only a
     * submitted or may-have-gone-through outcome — never a provably unsent
     * one): [syncNow] at [resyncOffsetsMs] (0, 4, 12 s), spaced because a pass
     * in flight makes a sync-now a no-op and Platform needs a moment to index.
     * Each step waits for its pass to end before the next delay starts.
     * A newer call cancels and replaces the running schedule; [stop] (engine
     * teardown, and a wallet wipe through `stopSdkEngines`) cancels it, and a
     * schedule outlived by a stop ends at its next step. A call that a stop
     * overtook before it took [resyncLock] changes nothing: it must not cancel a
     * schedule installed after that stop.
     */
    fun schedulePlatformResync() {
        val scope = scope ?: return
        val stopGeneration = generation.get()
        beforeResyncLock()
        synchronized(resyncLock) {
            // A stop since the read above: this call is stale. Replacing the current
            // schedule (one installed after that stop) with a job that exits at its first
            // generation check would lose it.
            if (generation.get() != stopGeneration) return
            resyncJob?.cancel()
            resyncJob = scope.launch {
                var elapsedMs = 0L
                for (offsetMs in resyncOffsetsMs) {
                    delay(offsetMs - elapsedMs)
                    elapsedMs = offsetMs
                    if (generation.get() != stopGeneration) return@launch
                    syncNow()
                }
            }
        }
    }

    /**
     * Stop the loop. Best-effort and failure-contained; never throws except
     * [CancellationException]. Waits (bounded) for an in-flight start so the
     * loop it starts is stopped too; past the bound that start stops itself.
     * Cancels a scheduled resync ([schedulePlatformResync]), then waits
     * (bounded, [syncNowDrainTimeoutMs]) for [syncNow] passes still in the SDK:
     * the SDK's stop does not reach them, and nothing can interrupt a pass in
     * native code, so waiting is the only fence. Past the bound it logs a
     * warning and returns; such a pass ends on its own.
     */
    suspend fun stop() {
        generation.incrementAndGet()
        synchronized(resyncLock) {
            resyncJob?.cancel()
            resyncJob = null
        }
        try {
            val stopped = withTimeoutOrNull(stopLockTimeoutMs) { mutex.withLock { source.stop() } } != null
            if (!stopped) {
                log.warn("Platform address sync stop: a start is still in flight; it stops itself when it returns")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Platform address sync stop failed", e)
        }
        if (syncNowsInFlight.value > 0) {
            val drained = withTimeoutOrNull(syncNowDrainTimeoutMs) { syncNowsInFlight.first { it == 0 } } != null
            if (!drained) {
                log.warn(
                    "Platform address sync stop: a sync-now pass has not returned after {} ms; it ends on its own",
                    syncNowDrainTimeoutMs
                )
            }
        }
    }

    internal companion object {
        const val STOP_LOCK_TIMEOUT_MS = 10_000L

        /**
         * [stop]'s wait for sync-now passes still in the SDK. A pass is one wallet's
         * network-bound address query (seconds); bounded so a wedged one cannot hold the
         * engine teardown (`BlockchainServiceImpl.onCreate` gives a previous instance's
         * whole cleanup 15 s, and the mutex wait is short now that no pass holds it).
         */
        const val SYNC_NOW_DRAIN_TIMEOUT_MS = 5_000L

        /** [schedulePlatformResync]'s requested passes, from the trigger: iOS's 0 / 4 / 12 s. */
        val RESYNC_OFFSETS_MS = listOf(0L, 4_000L, 12_000L)
    }
}
