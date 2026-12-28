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
package de.schildbach.wallet.service.platform

import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.platform.sdk.PlatformAddressSyncService
import de.schildbach.wallet.service.platform.sdk.PlatformAddressSyncSource
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.payments.send.ExternalSendExecutor
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Host-JVM regression tests for the Kotlin-SDK engine RESTART contract on
 * [PlatformSynchronizationService] — the mirror image of
 * [PlatformSyncEngineTeardownTest].
 *
 * MO-995 / MO-998 (v12.0.0 QA, both networks): the SDK's L1 (SPV) engine
 * went down on a routine blockchain-service teardown and never came back
 * for the rest of the process. Symptoms: incoming transactions never
 * arrived (two Coinbase deposits lost for 2h10m on mainnet), the header
 * sat at "syncing", and Buy Credits failed with "pre-broadcast: SPV client
 * not started".
 *
 * The call-site half of that bug was in `BlockchainServiceImpl`:
 * [PlatformSyncService.resume] lived only inside `checkService()`'s
 * peergroup-start block, BELOW the `!dashjEngineMayStart` early return, so
 * post-cutover it was unreachable and the engines only ever started from
 * [PlatformSyncService.init] (once per process, from `WalletApplication`).
 * That is fixed by calling [PlatformSyncService.resume] from the
 * post-cutover branch of `BlockchainServiceImpl.onCreate` — a line in an
 * Android service, not reachable from a host-JVM test.
 *
 * What IS testable, and what the fix now depends on, is the contract
 * underneath it: **resume() must be able to bring the engines back up
 * after a teardown has taken them down, any number of times.** That is not
 * a given — [PlatformSyncService.shutdown] cancels the sync scope's
 * children, and `stopSync()` does the same on a wallet reset. Cancelling
 * the scope's `SupervisorJob` itself instead (an easy, invisible change:
 * `syncJob.cancel()` / `syncScope.cancel()` in place of
 * `cancelChildren()`) would leave every later `resume()` a silent no-op
 * and reinstate exactly the MO-995 latch one layer down, with the
 * BlockchainServiceImpl fix still in place and looking correct.
 */
class PlatformSyncEngineRestartTest {

    private val l1ShadowSyncService = mockk<L1ShadowSyncService>(relaxed = true)
    private val shieldedBalanceService = mockk<ShieldedBalanceService>(relaxed = true)
    private val identityRepository = mockk<IdentityRepository>(relaxed = true)
    private val externalSendExecutor = mockk<ExternalSendExecutor>(relaxed = true)

    /** The real start/stop fencing over a fake SDK seam (ready, not running). */
    private class FakePlatformAddressSource : PlatformAddressSyncSource {
        @Volatile var starts = 0
        @Volatile var stops = 0
        override suspend fun ready() = true
        override suspend fun isRunning() = false
        override suspend fun start() { starts++ }
        override suspend fun stop() { stops++ }
        override suspend fun syncNow() = Unit
    }
    private val platformAddressSource = FakePlatformAddressSource()
    private val platformAddressSyncService = PlatformAddressSyncService(platformAddressSource)

    private suspend fun awaitPlatformAddressStarts(expected: Int) {
        val deadline = System.currentTimeMillis() + kickTimeoutMs
        while (platformAddressSource.starts < expected && System.currentTimeMillis() < deadline) delay(20)
        org.junit.Assert.assertEquals(expected, platformAddressSource.starts)
    }

    /** The engine kick is asynchronous (`syncScope.launch { bindJob.join(); … }`). */
    private val kickTimeoutMs = 10_000L

    private fun service(
        sdkWalletBinder: SdkWalletBinder = mockk(relaxed = true)
    ) = PlatformSynchronizationService(
        platform = mockk(relaxed = true),
        platformRepo = mockk(relaxed = true),
        analytics = mockk(relaxed = true),
        config = mockk(relaxed = true),
        walletApplication = mockk(relaxed = true),
        transactionMetadataProvider = mockk(relaxed = true),
        transactionMetadataChangeCacheDao = mockk(relaxed = true),
        transactionMetadataDocumentDao = mockk(relaxed = true),
        blockchainIdentityDataDao = mockk(relaxed = true),
        dashPayProfileDao = mockk(relaxed = true),
        dashPayContactRequestDao = mockk(relaxed = true),
        dashPayConfig = mockk(relaxed = true),
        giftCardDao = mockk(relaxed = true),
        invitationsDao = mockk(relaxed = true),
        usernameRequestDao = mockk(relaxed = true),
        usernameVoteDao = mockk(relaxed = true),
        identityConfig = mockk(relaxed = true),
        topUpRepository = mockk(relaxed = true),
        identityRepository = identityRepository,
        walletDataProvider = mockk(relaxed = true),
        walletSeam = mockk(relaxed = true),
        sdkProfileQueries = mockk(relaxed = true),
        sdkTxMetadataQueries = mockk(relaxed = true),
        sdkTxMetadataPublisher = mockk(relaxed = true),
        sdkUsernameQueries = mockk(relaxed = true),
        sdkIdentityVerifyQueries = mockk(relaxed = true),
        sdkWalletBinder = sdkWalletBinder,
        nonInteractiveWalletUnlock = mockk(relaxed = true),
        l1ShadowSyncService = l1ShadowSyncService,
        shieldedBalanceService = shieldedBalanceService,
        platformAddressSyncService = platformAddressSyncService,
        cutoverUiDataService = mockk(relaxed = true),
        sdkBlockchainStateService = mockk(relaxed = true),
        cutoverTxSeamService = mockk(relaxed = true),
        shieldedTransferExecutor = mockk(relaxed = true),
        externalSendExecutor = { externalSendExecutor },
        contactRequestNotificationService = mockk(relaxed = true),
        dashPaySyncStatus = de.schildbach.wallet.service.DashPaySyncStatus(),
        shieldedHistoryRowSync = dagger.Lazy { mockk<de.schildbach.wallet.service.platform.sdk.ShieldedHistoryRowSync>(relaxed = true) },
        transparentUsernameCreation = javax.inject.Provider { mockk(relaxed = true) }
    )

    /**
     * Emulator finding 12 (docs/upgrade-memory-and-sync-plan.md §10.4): a
     * WorkManager job started a cold process, WalletApplication.onCreate ran
     * init(), the engine came up with no foreground service, and the
     * cached-app freezer suspended it nine seconds into a re-walk. init()
     * binds and starts the UI data services; only resume() — called by the
     * foreground blockchain service — starts the engine.
     */
    @Test
    fun init_doesNotStartTheL1Engine_onlyTheForegroundServiceDoes() = runBlocking {
        val service = service()
        service.init()
        kotlinx.coroutines.delay(500)
        coVerify(exactly = 0) { l1ShadowSyncService.startIfEnabled() }

        service.resume()
        coVerify(timeout = kickTimeoutMs, exactly = 1) { l1ShadowSyncService.startIfEnabled() }
    }

    @Test
    fun resume_startsTheL1Engine() = runBlocking {
        service().resume()

        coVerify(timeout = kickTimeoutMs, exactly = 1) { l1ShadowSyncService.startIfEnabled() }
        Unit
    }

    /**
     * The MO-995 / MO-998 sequence, at this layer: the engines are stopped
     * by a service teardown, then a later service start calls resume().
     * `stopSdkEngines()` is used rather than `shutdown()` so the assertion
     * holds on debug variants too (shutdown() deliberately skips the stops
     * there — see [PlatformSyncEngineTeardownTest]).
     */
    @Test
    fun resume_afterAnEngineStop_bringsTheL1EngineBackUp() = runBlocking {
        val service = service()

        service.stopSdkEngines()
        coVerify(exactly = 1) { l1ShadowSyncService.stop() }

        service.resume()

        coVerify(timeout = kickTimeoutMs, exactly = 1) { l1ShadowSyncService.startIfEnabled() }
        Unit
    }

    /**
     * A teardown that ran the full [PlatformSyncService.shutdown] path — the
     * one that cancels the sync scope's children — must not disarm resume().
     * This is the assertion that fails if the scope's job is ever cancelled
     * outright instead of its children.
     *
     * The setup matters: shutdown()'s cancel block is gated on
     * `platformSyncJob != null && identityRepository.hasBlockchainIdentity`,
     * so an identity and an armed ticker are both required or shutdown()
     * skips the cancellation entirely and the test proves nothing. Verified
     * by mutation: replacing shutdown()'s
     * `syncScope.coroutineContext.cancelChildren(…)` with
     * `syncJob.cancel(…)` fails this test and only this test.
     */
    @Test
    fun resume_afterFullShutdown_stillStartsTheL1Engine() = runBlocking {
        every { identityRepository.hasBlockchainIdentity } returns true
        val service = service()

        // Arms platformSyncJob in syncScope, so shutdown() below takes the
        // branch that cancels the scope's children.
        service.initSync(runFirstUpdateBlocking = false)
        service.shutdown()
        service.resume()

        coVerify(timeout = kickTimeoutMs, exactly = 1) { l1ShadowSyncService.startIfEnabled() }
        Unit
    }

    /**
     * Every service restart in a process gets its own kick. A single-shot
     * guard added to the kick path (or a scope that survives only the first
     * teardown) reinstates the latch after the second teardown, which is
     * precisely how MO-995 presented: the first service restart of the
     * process looked fine, later ones silently had no SPV.
     *
     * Each cycle waits for its own kick to land before the next stop. A stop
     * cancels a kick still waiting on its bind (see
     * [stopSdkEngines_cancelsAKickStillWaitingOnItsBind]), so back-to-back
     * cycles legitimately collapse into fewer starts; asserting three starts
     * without waiting raced each kick against the next cycle's stop.
     */
    @Test
    fun resume_isRearmableAcrossRepeatedStopRestartCycles() = runBlocking {
        val service = service()

        for (cycle in 1..3) {
            service.stopSdkEngines()
            service.resume()
            coVerify(timeout = kickTimeoutMs, exactly = cycle) { l1ShadowSyncService.startIfEnabled() }
        }

        coVerify(exactly = 3) { l1ShadowSyncService.stop() }
        Unit
    }

    /**
     * The other half of that contract (review 2026-09-24): a stop that lands
     * while a kick is still waiting on its bind cancels the kick, so no engine
     * is started behind a service that has just stopped its engines.
     */
    @Test
    fun stopSdkEngines_cancelsAKickStillWaitingOnItsBind() = runBlocking {
        val bind = CompletableDeferred<Unit>()
        val binder = mockk<SdkWalletBinder>(relaxed = true)
        every { binder.bindInBackground(any<suspend () -> WalletUnlock?>()) } returns bind
        val service = service(sdkWalletBinder = binder)

        service.resume()
        service.stopSdkEngines()
        bind.complete(Unit)
        delay(500)

        coVerify(exactly = 0) { l1ShadowSyncService.startIfEnabled() }
        Unit
    }

    /**
     * The pending Core → Platform External Send sweep runs at app start, not only when the
     * External Send screen opens: every kick (init from WalletApplication, resume from the
     * foreground service) starts it once its bind pass has finished — the trigger the pending
     * wallet-shield sweep uses.
     */
    @Test
    fun everyKick_startsThePendingExternalPlatformFundingSweep() = runBlocking {
        val service = service()

        service.init()
        verify(timeout = kickTimeoutMs, exactly = 1) { externalSendExecutor.resumePendingPlatformFunding() }

        service.resume()
        verify(timeout = kickTimeoutMs, exactly = 2) { externalSendExecutor.resumePendingPlatformFunding() }
        Unit
    }

    /** The sweep needs the bound wallet: nothing starts it before the kick's bind pass ends. */
    @Test
    fun pendingExternalPlatformFundingSweep_waitsForTheBindPass() = runBlocking {
        val bind = CompletableDeferred<Unit>()
        val binder = mockk<SdkWalletBinder>(relaxed = true)
        every { binder.bindInBackground(any<suspend () -> WalletUnlock?>()) } returns bind
        val service = service(sdkWalletBinder = binder)

        service.init()
        delay(500)
        verify(exactly = 0) { externalSendExecutor.resumePendingPlatformFunding() }

        bind.complete(Unit)
        verify(timeout = kickTimeoutMs, exactly = 1) { externalSendExecutor.resumePendingPlatformFunding() }
        Unit
    }

    /** A kick a stop cancelled while it waited on its bind starts no sweep either. */
    @Test
    fun stopSdkEngines_cancelsTheSweepOfAKickStillWaitingOnItsBind() = runBlocking {
        val bind = CompletableDeferred<Unit>()
        val binder = mockk<SdkWalletBinder>(relaxed = true)
        every { binder.bindInBackground(any<suspend () -> WalletUnlock?>()) } returns bind
        val service = service(sdkWalletBinder = binder)

        service.resume()
        service.stopSdkEngines()
        bind.complete(Unit)
        delay(500)

        verify(exactly = 0) { externalSendExecutor.resumePendingPlatformFunding() }
        Unit
    }

    /** A failure to reach the executor is logged; the rest of the kick still runs. */
    @Test
    fun aFailingExecutor_doesNotBreakTheKick() = runBlocking {
        every { externalSendExecutor.resumePendingPlatformFunding() } throws IllegalStateException("boom")
        val binder = mockk<SdkWalletBinder>(relaxed = true)
        val service = service(sdkWalletBinder = binder)

        service.resume()

        // The step the kick runs after the sweep.
        verify(timeout = kickTimeoutMs, exactly = 1) { binder.provisionContactAccountsInBackground(force = true) }
        Unit
    }

    /**
     * The Platform-address balance sync shares the L1 engine's lifetime: init() (a possibly
     * background process) does not start it, resume() (the foreground service) does, after the
     * bind pass, and every service restart starts it again.
     */
    @Test
    fun platformAddressSync_startsFromResumeOnly_andRestartsAfterAnEngineStop() = runBlocking {
        val service = service()

        service.init()
        delay(500)
        org.junit.Assert.assertEquals(0, platformAddressSource.starts)

        service.resume()
        awaitPlatformAddressStarts(1)

        service.stopSdkEngines()
        org.junit.Assert.assertEquals(1, platformAddressSource.stops)

        service.resume()
        awaitPlatformAddressStarts(2)
    }

    /** A stop that lands while the kick waits on its bind leaves the Platform-address loop down. */
    @Test
    fun stopSdkEngines_beforeTheBindCompletes_startsNoPlatformAddressSync() = runBlocking {
        val bind = CompletableDeferred<Unit>()
        val binder = mockk<SdkWalletBinder>(relaxed = true)
        every { binder.bindInBackground(any<suspend () -> WalletUnlock?>()) } returns bind
        val service = service(sdkWalletBinder = binder)

        service.resume()
        service.stopSdkEngines()
        bind.complete(Unit)
        delay(500)

        org.junit.Assert.assertEquals(0, platformAddressSource.starts)
    }
}
