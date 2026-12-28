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

import de.schildbach.wallet.database.entity.BlockchainIdentityBaseData
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.wallet.Wallet
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.BlockchainServiceConfig
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the Phase 3f production wiring: the
 * [SdkWalletBinder] eligibility decision table, single-flight /
 * idempotency semantics, partial-progress retries, and — most importantly
 * — the inertness contract: with both `USE_KOTLIN_SDK_*` flags off the
 * binder performs ZERO interactions with the SDK service, the mnemonic
 * provider, and the identity config. No native calls; [DashSdkService]
 * and [PlatformMnemonicProvider] are faked.
 */
class SdkWalletBinderTest {

    private val walletId = "cd".repeat(32)
    private val userId = Identifier.from(ByteArray(32) { 7 }).toString()
    private val words = listOf("abandon", "abandon", "about")
    private val unlock = WalletUnlock.Unencrypted

    /** Programmable [DashSdkService] fake with interaction counters. */
    private class FakeSdkService(
        var onBind: suspend (List<String>, Long?) -> String = { _, _ -> error("unexpected bind") },
        var managed: (String, ByteArray) -> Boolean = { _, _ -> false },
        var onDiscover: suspend (String, Int) -> List<ByteArray> = { _, _ -> emptyList() },
        /** Default: every key already signable (heal settled, latch allowed). */
        var onHealKeys: suspend (String, ByteArray) -> IdentityKeyHealReport = { _, _ ->
            IdentityKeyHealReport(keysChecked = 4, healthy = 4, repaired = 0, watchOnly = 0, failed = 0)
        }
    ) : DashSdkService {
        var bindCalls = 0
        var managedCalls = 0
        var discoverCalls = 0
        var healCalls = 0
        var lastBirthTime: Long? = null
        var lastStartIndex: Int? = null
        var lastIdentityId: ByteArray? = null
        var lastHealedIdentityId: ByteArray? = null
        var lastHealedWalletId: String? = null
        val totalCalls get() = bindCalls + managedCalls + discoverCalls + healCalls

        override val isStarted = false
        override suspend fun ensureStarted() = Unit
        override suspend fun stop() = Unit
        override fun sdkOrNull(): Sdk? = null
        override fun databaseOrNull(): org.dashfoundation.dashsdk.persistence.DashDatabase? = null
        override fun walletManagerOrNull(): PlatformWalletManager? = null
        override suspend fun resolveUsername(name: String): String? = null

        /** Address-window heal hooks — default success. NOT in [totalCalls]. */
        var onWiden: suspend (String) -> Boolean = { true }
        var widenCalls = 0
        override suspend fun widenAddressWindows(walletIdHex: String): Boolean {
            widenCalls++
            return onWiden(walletIdHex)
        }

        /** Address-pool backfill hook — default: nothing missing. NOT in [totalCalls]. */
        var onBackfill: suspend (String) -> AddressPoolBackfillResult? = {
            AddressPoolBackfillResult(inserted = 0, holesFilled = 0, poolsRefused = 0)
        }
        var backfillCalls = 0

        /** Runs after the pre-commit hook, before the result returns: a failure here is one after the rows committed. */
        var afterCommit: () -> Unit = {}
        override suspend fun backfillAddressPoolHoles(
            walletIdHex: String,
            beforeFillingHoles: suspend (holes: Int) -> Boolean
        ): AddressPoolBackfillResult? {
            backfillCalls++
            val result = onBackfill(walletIdHex) ?: return null
            // Like the real service: the obligation is recorded before any hole is filled.
            if (result.holesFilled > 0 && !beforeFillingHoles(result.holesFilled)) return null
            afterCommit()
            return result
        }
        var onArmRescan: suspend (String, Long?) -> Boolean = { _, _ -> true }
        var armRescanCalls = 0
        override suspend fun armSpvRescan(walletIdHex: String, birthTimeSecs: Long?): Boolean {
            armRescanCalls++
            val armed = onArmRescan(walletIdHex, birthTimeSecs)
            if (armed && persistsRewindOnArm) durableHeight = rescanTarget
            return armed
        }

        /**
         * The SDK's durable `WalletEntity.syncedHeight`. By default an arm
         * persists its rewind at once, so a test that is not about the
         * in-memory-only arm sees the debt clear right after the arm.
         */
        var durableHeight: Long? = 1_000L
        var persistsRewindOnArm = true
        var rescanTarget: Long? = 0L
        override suspend fun durableSpvSyncedHeight(walletIdHex: String): Long? = durableHeight
        override fun spvRescanTargetHeight(birthTimeSecs: Long?): Long? = rescanTarget

        override suspend fun bindAppWallet(seedWords: List<String>, birthTimeSecs: Long?): String {
            bindCalls++
            lastBirthTime = birthTimeSecs
            return onBind(seedWords, birthTimeSecs)
        }

        override suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean {
            managedCalls++
            lastIdentityId = identityId
            return managed(walletIdHex, identityId)
        }

        override suspend fun discoverIdentities(walletIdHex: String, startIndex: Int): List<ByteArray> {
            discoverCalls++
            lastStartIndex = startIndex
            return onDiscover(walletIdHex, startIndex)
        }

        override suspend fun ensureIdentityKeysSignable(
            walletIdHex: String,
            identityId: ByteArray
        ): IdentityKeyHealReport {
            healCalls++
            lastHealedWalletId = walletIdHex
            lastHealedIdentityId = identityId
            return onHealKeys(walletIdHex, identityId)
        }

        var removeCalls = 0
        val removedWallets = mutableListOf<String>()
        override suspend fun removeAppWallet(walletIdHex: String) {
            removeCalls++
            removedWallets.add(walletIdHex)
        }

        /** Loaded-wallet snapshot the orphan prune (bindLocked step 4b) scans. */
        var loadedWallets: Set<String> = emptySet()
        override fun loadedWalletIds(): Set<String> = loadedWallets

        var provisionCalls = 0
        var lastProvisionWalletId: String? = null
        var onProvision: suspend (String) -> DashPayContactProvisionReport = { _ ->
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 0, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        override suspend fun provisionDashPayContactAccounts(
            walletIdHex: String
        ): DashPayContactProvisionReport {
            provisionCalls++
            lastProvisionWalletId = walletIdHex
            return onProvision(walletIdHex)
        }

        /** The sweep-free contact fetch ([DashSdkService.discoverDashPayContactRequests]). */
        var contactFetchCalls = 0
        var onContactFetch: suspend (String, ByteArray) -> Boolean = { _, _ -> true }
        override suspend fun discoverDashPayContactRequests(walletIdHex: String, identityId: ByteArray): Boolean {
            contactFetchCalls++
            return onContactFetch(walletIdHex, identityId)
        }

        /**
         * The SDK store's contact requests ([DashSdkService.readDashPayContactRequests]);
         * default empty, matching the default empty [FakeContactRequestDirectory].
         */
        var storedContactRequests: StoredDashPayContactRequests? =
            StoredDashPayContactRequests(emptySet(), emptySet(), emptySet())
        override suspend fun readDashPayContactRequests(
            walletIdHex: String,
            ownerIdentityId: ByteArray
        ): StoredDashPayContactRequests? = storedContactRequests

        var drainCalls = 0
        var lastDrainWalletId: String? = null
        var onDrain: suspend (String) -> DashPayContactDrainReport = { _ ->
            DashPayContactDrainReport(
                bound = true, queuedBefore = 0, drainScheduled = false, queuedAfter = 0
            )
        }
        override suspend fun drainDashPayContactAccountBuilds(
            walletIdHex: String
        ): DashPayContactDrainReport {
            drainCalls++
            lastDrainWalletId = walletIdHex
            return onDrain(walletIdHex)
        }

        var pendingAccountBuilds: Int? = null
        override suspend fun dashPayPendingAccountBuilds(walletIdHex: String): Int? =
            pendingAccountBuilds

        /** Receival-coverage diagnostics served to the post-drain log line. */
        var receivalCoverage: DashPayReceivalCoverage? = null
        var receivalCoverageReads = 0
        override suspend fun readDashPayReceivalCoverage(
            walletIdHex: String,
            ownerIdentityId: ByteArray
        ): DashPayReceivalCoverage? {
            receivalCoverageReads++
            return receivalCoverage
        }

        /**
         * Backfill signals the gate reads. Default UNKNOWN → the gate can
         * prove nothing and always forces the pass, so every pre-existing
         * provisioning test keeps its original expectations.
         */
        var backfillSignals: DashPayBackfillSignals = DashPayBackfillSignals.UNKNOWN
        var backfillSignalReads = 0
        override suspend fun readDashPayBackfillSignals(
            walletIdHex: String,
            ownerIdentityId: ByteArray
        ): DashPayBackfillSignals {
            backfillSignalReads++
            return backfillSignals
        }

        var storeKeyCalls = 0
        override suspend fun storeIdentityPrivateKey(
            pubkeyHex: String,
            privateKey: ByteArray,
            walletId: ByteArray
        ) {
            storeKeyCalls++
        }
    }

    /** What Platform holds of our contact requests, read without the SDK. */
    private class FakeContactRequestDirectory(
        var onPlatform: () -> ContactRequestCounterparties = { ContactRequestCounterparties(emptySet(), emptySet()) }
    ) : PlatformContactRequestDirectory {
        var calls = 0
        override suspend fun counterparties(identityId: ByteArray): ContactRequestCounterparties {
            calls++
            return onPlatform()
        }
    }

    private class FakeMnemonicProvider(
        var onGet: suspend (WalletUnlock) -> List<String>
    ) : PlatformMnemonicProvider {
        var calls = 0
        var lastUnlock: WalletUnlock? = null
        override suspend fun getMnemonicWords(unlock: WalletUnlock): List<String> {
            calls++
            lastUnlock = unlock
            return onGet(unlock)
        }
    }

    private fun identityBase(
        creationState: IdentityCreationState = IdentityCreationState.DONE,
        userId: String? = this.userId
    ) = BlockchainIdentityBaseData(
        creationState = creationState,
        creationStateErrorMessage = null,
        username = null,
        usernameSecondary = null,
        userId = userId,
        restoring = false
    )

    private fun identityConfig(base: BlockchainIdentityBaseData): BlockchainIdentityConfig =
        mockk { coEvery { loadBase() } returns base }

    /** The saved first-sync record ([DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET]) of [dashPayConfig]. */
    @Volatile private var firstSyncRecord: String? = null

    /** Set to make the first-sync record unreadable. */
    @Volatile private var firstSyncRecordUnreadable = false

    private fun dashPayConfig(
        readsFlag: Boolean?,
        writesFlag: Boolean? = false,
        shieldedFlag: Boolean? = false,
        l1ShadowFlag: Boolean? = false
    ): DashPayConfig = mockk {
        // As in production: get() answers a failed read with "nothing stored"; only
        // getPreservingErrors() reports it.
        coEvery { get(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET) } answers {
            if (firstSyncRecordUnreadable) null else firstSyncRecord
        }
        coEvery { getPreservingErrors(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET) } answers {
            if (firstSyncRecordUnreadable) throw java.io.IOException("datastore unavailable")
            firstSyncRecord
        }
        coEvery { remove(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET) } answers {
            firstSyncRecord = null
            mockk(relaxed = true)
        }
        if (readsFlag == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) } returns readsFlag
        }
        if (writesFlag == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) } returns writesFlag
        }
        if (shieldedFlag == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) } returns shieldedFlag
        }
        if (l1ShadowFlag == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) } returns l1ShadowFlag
        }
    }

    private fun walletData(): WalletData = mockk { every { wallet } returns null }

    /**
     * A [WalletData] whose dashj wallet reports [earliestKeyCreationTimeSecs]
     * — the ONLY birth signal the binder used to read, and the one a seed
     * restore stamps with the 2015 [sentinelSecs] sentinel.
     */
    private fun walletDataWithKeyTime(earliestKeyCreationTimeSecs: Long): WalletData {
        val dashjWallet: Wallet = mockk {
            every { watchingKey.pubKeyHash } returns ByteArray(20)
            every { earliestKeyCreationTime } returns earliestKeyCreationTimeSecs
        }
        return mockk { every { wallet } returns dashjWallet }
    }

    /** The persisted wallet creation date; null = the user never chose one. */
    private fun blockchainServiceConfig(creationDateSecs: Long?): BlockchainServiceConfig =
        mockk { coEvery { getWalletCreationDate() } returns creationDateSecs }

    /**
     * A dashj wallet whose watching key hashes to a fingerprint derived
     * from [seedByte] — two wallets fingerprint equal iff their seed bytes
     * match, mirroring the deterministic seed → watching-key relationship
     * the binder's latch revalidation relies on.
     */
    private fun walletWithFingerprint(seedByte: Byte): Wallet = mockk {
        every { watchingKey.pubKeyHash } returns ByteArray(20) { seedByte }
        every { earliestKeyCreationTime } returns 0L
    }

    /** A binder whose collaborators are all in the happy-path state. */
    private fun binder(
        sdk: FakeSdkService,
        mnemonic: FakeMnemonicProvider = FakeMnemonicProvider { words },
        identity: BlockchainIdentityConfig = identityConfig(identityBase()),
        config: DashPayConfig = dashPayConfig(readsFlag = true),
        supportsPlatform: Boolean = true,
        walletData: WalletData = walletData(),
        serviceConfig: BlockchainServiceConfig = blockchainServiceConfig(null),
        now: () -> Long = { System.currentTimeMillis() },
        backfillGate: DashPayBackfillGate = DashPayBackfillGate.ALWAYS_RUN,
        backfillWatchIntervalMs: Long = 5L,
        owedRescanWatchIntervalMs: Long = 5L,
        deviceProvablyLocked: () -> Boolean = { false },
        reportNonFatal: (Throwable) -> Unit = {},
        contactRequests: PlatformContactRequestDirectory = FakeContactRequestDirectory(),
        processToken: String = "test-process",
        backfillRetryDelayMs: Long = 1L,
        scope: CoroutineScope
    ) = SdkWalletBinder(
        sdkService = sdk,
        mnemonicProvider = mnemonic,
        identityConfig = identity,
        dashPayConfig = config,
        walletData = walletData,
        blockchainServiceConfig = serviceConfig,
        scope = scope,
        supportsPlatform = { supportsPlatform },
        now = now,
        backfillGate = backfillGate,
        backfillWatchIntervalMs = backfillWatchIntervalMs,
        owedRescanWatchIntervalMs = owedRescanWatchIntervalMs,
        deviceProvablyLocked = deviceProvablyLocked,
        reportNonFatal = reportNonFatal,
        contactRequestDirectory = contactRequests,
        processToken = processToken,
        backfillRetryDelayMs = backfillRetryDelayMs
    )

    // ── Phase 1a item 4: no first bind while the device is locked ─────

    @Test
    fun firstBind_whileTheDeviceIsLocked_isDeferredWithoutScryptOrAKeystoreCall() = runBlocking {
        // The reference install's 2026-09-14 launches 1 and 2: background
        // starts with the phone locked. The pass used to derive the wallet key
        // (scrypt, seconds) and call createWallet just to be denied. Now it
        // defers up front and publishes a DEVICE_LOCKED-classifiable failure.
        var locked = true
        val sdk = FakeSdkService(onBind = { _, _ -> "ab".repeat(32) })
        val mnemonic = FakeMnemonicProvider { error("must not derive the key while locked") }
        val binder = binder(sdk, mnemonic, deviceProvablyLocked = { locked }, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(0, sdk.bindCalls)
        assertEquals(0, mnemonic.calls)
        assertTrue(binder.bindRetryPending.value)
        val failure = binder.lastBindFailure.value
        assertTrue(failure?.cause is SdkBindDeferredWhileLockedException)
        assertEquals(
            SdkBindBlocker.DEVICE_LOCKED,
            classifyBindFailure(failure!!.cause, deviceProvablyLocked = false, unlockedDenialStreak = 0, otherFailureStreak = 0)
        )

        // Unlock: the next pass (the receiver / foreground retry) binds normally.
        locked = false
        mnemonic.onGet = { words }
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)
        assertEquals(false, binder.bindRetryPending.value)
        assertNull(binder.lastBindFailure.value)
    }

    /** Scriptable [DashPayBackfillGate] with interaction counters. */
    private class FakeBackfillGate(
        var shouldRun: Boolean,
        /** Set to arm a rewind, which is what starts the post-arm watch. */
        var armed: BackfillArmed? = null,
        /** Flipped by a test to end the watch, standing in for the latch. */
        var accountedFor: Boolean = true
    ) : DashPayBackfillGate {
        var evaluateCalls = 0
        var recordCalls = 0
        var accountedForCalls = 0
        var lastWalletId: String? = null
        var lastIdentityId: ByteArray? = null
        var lastUserId: String? = null

        /**
         * Whether a note of registered builds is accepted as NEW (false
         * models the real gate's per-process loop guard muting re-builds).
         */
        var acceptRegistrations = true

        /**
         * Whether an outstanding registration flips the next [evaluate] to
         * shouldRun — the real decision core's registration branches. False
         * models the states where the gate still refuses (a watch in flight).
         */
        var reprovisionOnRegistration = true

        /** The re-sweep debt: raised by an accepted note, consumed by [recordPassOutcome]. */
        var registrationOutstanding = false

        /** Durable-coverage stand-in: true while a coverage record is "persisted". */
        var persistedCoverage = false
        var coverageInvalidations = 0

        override suspend fun evaluate(
            walletIdHex: String,
            ownerIdentityId: ByteArray,
            ownerUserId: String
        ): BackfillDecision {
            evaluateCalls++
            lastWalletId = walletIdHex
            lastIdentityId = ownerIdentityId
            lastUserId = ownerUserId
            val run = shouldRun || (reprovisionOnRegistration && registrationOutstanding)
            return BackfillDecision(
                shouldRun = run,
                reason = "test",
                armedToWrite = armed
            )
        }

        override suspend fun recordPassOutcome(
            walletIdHex: String,
            ownerIdentityId: ByteArray,
            report: DashPayContactProvisionReport
        ) {
            recordCalls++
            // Mirror the real gate: the sweep this pass just ran consumes the
            // outstanding debt, then the pass's OWN drain may re-raise it.
            registrationOutstanding = false
            noteAccountBuildsRegistered(report.built)
        }

        override suspend fun isRewindAccountedFor(): Boolean {
            accountedForCalls++
            return accountedFor
        }

        /** Account builds the binder reported as REGISTERED (drain path). */
        var registeredBuilds = 0

        override suspend fun noteAccountBuildsRegistered(built: Int): Boolean {
            registeredBuilds += built
            if (built <= 0 || !acceptRegistrations) return false
            registrationOutstanding = true
            // Mirror DashPayBackfillGateImpl's contract (proven by its own
            // tests): accepting registrations durably invalidates any
            // persisted coverage BEFORE returning.
            if (persistedCoverage) {
                persistedCoverage = false
                coverageInvalidations++
            }
            return true
        }

        override suspend fun readBackfillStatus() = DashPayBackfillStatus(
            armed = false,
            replaying = false,
            registrationOutstanding = registrationOutstanding
        )

        /** Set true to have the no-rewind conclusion succeed when the watch reaches it. */
        var concludesNoRewind: Boolean = false
        var concludeCalls = 0

        override suspend fun concludeNoRewindObserved(
            walletIdHex: String,
            ownerIdentityId: ByteArray,
            ownerUserId: String
        ): Boolean {
            concludeCalls++
            if (concludesNoRewind) accountedFor = true
            return concludesNoRewind
        }
    }

    /** SDK fake in the first-bind happy path: bind ok, discovery attaches. */
    private fun readySdk(): FakeSdkService {
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        // Not managed until a discovery scan has run.
        sdk.managed = { _, _ -> sdk.discoverCalls > 0 }
        sdk.onDiscover = { _, _ -> listOf(Identifier.from(userId).toBuffer()) }
        return sdk
    }

    // ── Inertness: the default-off contract ──────────────────────────────

    @Test
    fun bothFlagsOff_zeroInteractions() = runBlocking {
        val sdk = FakeSdkService()
        val mnemonic = FakeMnemonicProvider { error("must not be called") }
        val identity = identityConfig(identityBase())
        val binder = binder(
            sdk, mnemonic, identity,
            config = dashPayConfig(readsFlag = false, writesFlag = false),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(0, sdk.totalCalls)
        assertEquals(0, mnemonic.calls)
        coVerify(exactly = 0) { identity.loadBase() }
    }

    @Test
    fun flagReadFailure_treatedAsOff_zeroInteractions() = runBlocking {
        val sdk = FakeSdkService()
        val mnemonic = FakeMnemonicProvider { error("must not be called") }
        val binder = binder(
            sdk, mnemonic,
            config = dashPayConfig(readsFlag = null, writesFlag = null),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(0, sdk.totalCalls)
        assertEquals(0, mnemonic.calls)
    }

    @Test
    fun platformNotSupported_zeroSdkInteractions() = runBlocking {
        val sdk = FakeSdkService()
        val mnemonic = FakeMnemonicProvider { error("must not be called") }
        val binder = binder(sdk, mnemonic, supportsPlatform = false, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(0, sdk.totalCalls)
        assertEquals(0, mnemonic.calls)
    }

    @Test
    fun noPlatformIdentity_zeroSdkInteractions_unlockNeverRequested() = runBlocking {
        val sdk = FakeSdkService()
        val mnemonic = FakeMnemonicProvider { error("must not be called") }
        var unlockRequested = false
        val binder = binder(
            sdk, mnemonic,
            identity = identityConfig(identityBase(IdentityCreationState.NONE, userId = null)),
            scope = this
        )

        binder.bindIfEnabled {
            unlockRequested = true
            unlock
        }

        assertEquals(0, sdk.totalCalls)
        assertEquals(0, mnemonic.calls)
        assertTrue(!unlockRequested)
    }

    @Test
    fun noPlatformIdentity_shieldedFlagOn_bindsWallet_discoveryDeferred() = runBlocking {
        // The fresh-wallet shielded path (fund → shield → create identity
        // from the pool) needs a bound wallet BEFORE any identity exists.
        val sdk = readySdk()
        val binder = binder(
            sdk,
            identity = identityConfig(identityBase(IdentityCreationState.NONE, userId = null)),
            config = dashPayConfig(readsFlag = false, writesFlag = false, shieldedFlag = true),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls) // no id to attach — binding-only

        // Not latched: once an identity id lands, a later trigger attaches it.
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls) // wallet bind is cached in-process
    }

    @Test
    fun noPlatformIdentity_onlyShieldedFlagOn_passesTheFlagGateToo() = runBlocking {
        // The shielded flag alone must open BOTH gates (any-flag + identity)
        // or a shielded-only configuration could never bind at all.
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(
            sdk, mnemonic,
            identity = identityConfig(identityBase(IdentityCreationState.NONE, userId = null)),
            config = dashPayConfig(readsFlag = false, writesFlag = false, shieldedFlag = true),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, mnemonic.calls)
        assertEquals(1, sdk.bindCalls)
    }

    @Test
    fun noPlatformIdentity_onlyL1ShadowFlagOn_bindsWallet_discoveryDeferred() = runBlocking {
        // The read-only L1 shadow scan requires a bound wallet and must run
        // on wallets with no platform identity at all — the mainnet
        // validation configuration (shadow flag on, everything else off).
        // The shadow flag alone must open BOTH gates (any-flag + identity).
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(
            sdk, mnemonic,
            identity = identityConfig(identityBase(IdentityCreationState.NONE, userId = null)),
            config = dashPayConfig(
                readsFlag = false, writesFlag = false, shieldedFlag = false, l1ShadowFlag = true
            ),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, mnemonic.calls)
        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls) // no id to attach — binding-only
    }

    @Test
    fun orphanSdkWallets_prunedAfterBind_currentWalletKept() = runBlocking {
        // A Reset Wallet clears the app's stores but not the SDK's own
        // persistence — the manager can come up holding the OLD wallet next
        // to the new one, which nulls every singleOrNull() bound-wallet
        // lookup. The bind pass must remove the orphan and only the orphan.
        val sdk = readySdk()
        sdk.loadedWallets = setOf(walletId, "deadbeef00112233")
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(listOf("deadbeef00112233"), sdk.removedWallets)
    }

    /**
     * Pre-review, 2026-11-19. The orphan's first-sync record goes before the orphan does: the
     * same seed restored later gets the same wallet id, and must not inherit it.
     */
    @Test
    fun orphanSdkWallets_theFirstSyncRecordOfAnOrphan_isRemovedWithIt() = runBlocking {
        val sdk = readySdk()
        sdk.loadedWallets = setOf(walletId, "deadbeef00112233")
        firstSyncRecord = "deadbeef00112233"
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)

        assertNull(firstSyncRecord)
        assertEquals(listOf("deadbeef00112233"), sdk.removedWallets)
    }

    @Test
    fun theFirstSyncRecordOfTheBoundWallet_isKept() = runBlocking {
        val sdk = readySdk()
        sdk.loadedWallets = setOf(walletId, "deadbeef00112233")
        firstSyncRecord = walletId
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(walletId, firstSyncRecord)
    }

    @Test
    fun orphanSdkWallets_areKept_whileTheFirstSyncRecordCannotBeRead() = runBlocking {
        val sdk = readySdk()
        sdk.loadedWallets = setOf(walletId, "deadbeef00112233")
        firstSyncRecordUnreadable = true
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)

        assertTrue("nothing deleted: ${sdk.removedWallets}", sdk.removedWallets.isEmpty())
    }

    /**
     * thepastaclaw on #1721. A wallet with an identity latches the bind as completed, and a
     * completed bind skips the prune. A pass whose record check failed is therefore not latched:
     * the next trigger removes the orphan once the record can be read.
     */
    @Test
    fun orphanSdkWallets_areRemovedByTheNextBind_onceTheFirstSyncRecordCanBeRead() = runBlocking {
        val sdk = readySdk()
        sdk.loadedWallets = setOf(walletId, "deadbeef00112233")
        firstSyncRecordUnreadable = true
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock)
        assertTrue("nothing deleted: ${sdk.removedWallets}", sdk.removedWallets.isEmpty())

        firstSyncRecordUnreadable = false
        binder.bindIfEnabled(unlock)

        assertEquals(listOf("deadbeef00112233"), sdk.removedWallets)
    }

    // ── The happy path: bind + discover + attach ─────────────────────────

    @Test
    fun eligible_bindsWallet_discoversFromIndexZero_attachesIdentity() = runBlocking {
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)
        assertEquals(unlock, mnemonic.lastUnlock)
        assertEquals(1, sdk.discoverCalls)
        assertEquals(0, sdk.lastStartIndex)
        // No dashj wallet in the fake → unknown birth time.
        assertNull(sdk.lastBirthTime)
        // The identity probed is the one from BlockchainIdentityConfig.
        assertEquals(userId, Identifier.from(sdk.lastIdentityId!!).toString())
    }

    // ── Wallet birth time: the chosen restore date must reach the SDK ────

    /**
     * `DashWalletFactory.restoreWalletFromSeed` stamps EVERY restored seed
     * with this 2015 value ("the wallet creation time should always be the
     * oldest possible time"), so a restored wallet's own
     * `earliestKeyCreationTime` says nothing about when the wallet was
     * really created — it is a floor, not a measurement.
     */
    private val sentinelSecs = de.schildbach.wallet.Constants.EARLIEST_HD_SEED_CREATION_TIME

    /** A date a tester could pick on the restore screen: 2023-07-22. */
    private val chosenDateSecs = 1_690_000_000L

    @Test
    fun chosenRestoreDate_reachesBindAppWallet() = runBlocking {
        // The regression: a restore with a date chosen still handed the
        // resolver the 2015 sentinel (observed on mainnet as
        // "resolved birth time 1427610960 … birthHeight=239040"), because
        // the binder read only the wallet and the picked date lives in
        // BlockchainServiceConfig.
        val sdk = readySdk()
        val binder = binder(
            sdk,
            walletData = walletDataWithKeyTime(sentinelSecs),
            serviceConfig = blockchainServiceConfig(chosenDateSecs),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(chosenDateSecs, sdk.lastBirthTime)
    }

    @Test
    fun noRestoreDateChosen_keepsTheEarliestPossibleBirthTime() = runBlocking {
        // "I don't know when I created it": nothing is persisted, so the
        // binder must still hand over the earliest-possible sentinel —
        // a full scan is the correct answer here, and anything LATER
        // would risk hiding transactions.
        val sdk = readySdk()
        val binder = binder(
            sdk,
            walletData = walletDataWithKeyTime(sentinelSecs),
            serviceConfig = blockchainServiceConfig(null),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(sentinelSecs, sdk.lastBirthTime)
    }

    @Test
    fun birthTime_prefersTheChosenDateOverTheRestoreSentinel() {
        assertEquals(chosenDateSecs, sdkWalletBirthTimeSecs(chosenDateSecs, sentinelSecs))
    }

    @Test
    fun birthTime_unknownDateFallsBackToTheSentinel() {
        assertEquals(sentinelSecs, sdkWalletBirthTimeSecs(null, sentinelSecs))
    }

    @Test
    fun birthTime_aSentinelValuedConfigIsNotInformation() {
        // BlockchainServiceConfig already nulls the sentinel, but a caller
        // that passes it raw must not be treated as a real choice either.
        assertEquals(sentinelSecs, sdkWalletBirthTimeSecs(sentinelSecs, sentinelSecs))
    }

    @Test
    fun birthTime_neverSkipsPastARealWalletKeyTime() {
        // Restore-from-backup: the protobuf carries a genuine key creation
        // time (2020). A later user-entered date must NOT move the scan
        // start forward past it — that would silently hide 2020-2023
        // transactions. The earliest real signal wins.
        val realKeyTimeSecs = 1_580_000_000L // 2020-01-26
        assertEquals(realKeyTimeSecs, sdkWalletBirthTimeSecs(chosenDateSecs, realKeyTimeSecs))
    }

    @Test
    fun birthTime_chosenDateWinsWhenItIsEarlierThanTheWalletKeyTime() {
        val realKeyTimeSecs = 1_700_000_000L // 2023-11-14
        assertEquals(chosenDateSecs, sdkWalletBirthTimeSecs(chosenDateSecs, realKeyTimeSecs))
    }

    @Test
    fun birthTime_noWalletAndNoDateStaysUnknown() {
        // Unknown => bindAppWallet maps null to birthHeight 0 (genesis).
        assertNull(sdkWalletBirthTimeSecs(null, null))
    }

    @Test
    fun writesFlagAloneIsSufficient() = runBlocking {
        val sdk = readySdk()
        val binder = binder(
            sdk,
            config = dashPayConfig(readsFlag = false, writesFlag = true),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
    }

    @Test
    fun successLatch_secondCallIsNoOp() = runBlocking {
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock)
        val callsAfterFirst = sdk.totalCalls
        binder.bindIfEnabled(unlock)

        assertEquals(callsAfterFirst, sdk.totalCalls)
        assertEquals(1, mnemonic.calls)
    }

    @Test
    fun resetForWalletRecreation_clearsTheLatch_andTheNextPassRebindsFromTheSeed() = runBlocking {
        // The shadow-recovery hook: after removeAppWallet destroyed the SDK
        // wallet, the reset must force the next pass through the FULL
        // first-bind path (seed hand-off + createWallet + discovery) rather
        // than latching on the stale bound id.
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var identityAttached = false // removeWallet's cascade detaches it
        sdk.managed = { _, _ -> identityAttached }
        sdk.onDiscover = { _, _ ->
            identityAttached = true
            listOf(Identifier.from(userId).toBuffer())
        }
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)

        identityAttached = false // the wallet (and its identity rows) got removed
        binder.resetForWalletRecreation()
        binder.bindIfEnabled(unlock)

        assertEquals(2, sdk.bindCalls) // re-bound: the seed was re-requested…
        assertEquals(2, mnemonic.calls)
        assertEquals(2, sdk.discoverCalls) // …and discovery re-ran on the fresh wallet

        // And the re-bound state latches again.
        binder.bindIfEnabled(unlock)
        assertEquals(2, sdk.bindCalls)
    }

    // ── In-process wallet replacement (Reset Wallet → restore, no restart) ─

    @Test
    fun isBoundWalletStale_truthTable() {
        // Same fingerprint (a restore of the SAME phrase): latch stays.
        assertTrue(!isBoundWalletStale("aa", "aa"))
        // Different wallet loaded: stale — the live S21 incident.
        assertTrue(isBoundWalletStale("aa", "bb"))
        // Latched without a fingerprintable wallet, one is loaded now:
        // cannot prove the latch covers it — stale (one idempotent rebind).
        assertTrue(isBoundWalletStale(null, "bb"))
        // No fingerprintable wallet right now: no evidence of replacement.
        assertTrue(!isBoundWalletStale("aa", null))
        assertTrue(!isBoundWalletStale(null, null))
    }

    @Test
    fun walletReplacedInProcess_invalidatesTheLatch_fullRebindPrunesTheOldSdkWallet() = runBlocking {
        // The live S21 incident (02:28–02:35): Reset Wallet →
        // restore-from-seed WITHOUT a process restart. The latch must not
        // keep the previous wallet's binding — the next trigger must run
        // the full bind pass against the NEW wallet, whose orphan prune
        // removes the old deterministic SDK wallet.
        val oldSdkWalletId = "ab".repeat(32)
        val sdk = FakeSdkService()
        var currentSdkWalletId = oldSdkWalletId
        sdk.onBind = { _, _ -> currentSdkWalletId }
        sdk.managed = { _, _ -> sdk.discoverCalls > 0 }
        sdk.onDiscover = { _, _ -> listOf(Identifier.from(userId).toBuffer()) }
        val mnemonic = FakeMnemonicProvider { words }
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, mnemonic, walletData = walletData, scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock) // latched for wallet A
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)

        // Reset Wallet + restore of a DIFFERENT phrase, same process: the
        // app wallet object is replaced; the SDK still holds the old wallet.
        currentWallet = walletWithFingerprint(2)
        currentSdkWalletId = walletId
        sdk.loadedWallets = setOf(oldSdkWalletId, walletId)

        binder.bindIfEnabled(unlock) // trigger revalidates → full rebind
        assertEquals(2, sdk.bindCalls) // seed re-requested from the NEW wallet…
        assertEquals(2, mnemonic.calls)
        assertEquals(listOf(oldSdkWalletId), sdk.removedWallets) // …old binding pruned as orphan

        // And the NEW binding latches again.
        binder.bindIfEnabled(unlock)
        assertEquals(2, sdk.bindCalls)
    }

    @Test
    fun sameWalletRestoredInProcess_keepsTheLatch_noSpuriousRebind() = runBlocking {
        // Restore of the SAME phrase re-derives the SAME deterministic SDK
        // wallet id — the existing binding stays valid, no seed re-request.
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider { words }
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, mnemonic, walletData = walletData, scope = this)

        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)

        currentWallet = walletWithFingerprint(1) // new instance, same seed
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)
    }

    @Test
    fun walletMomentarilyUnloaded_keepsTheLatch() = runBlocking {
        // No wallet loaded is NOT evidence of a replacement — the latch
        // survives and the next trigger (wallet back) re-checks.
        val sdk = readySdk()
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, walletData = walletData, scope = this)

        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)

        currentWallet = null
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls) // still latched

        currentWallet = walletWithFingerprint(1)
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls) // same wallet — still latched
    }

    // ── walletBindConfirmations: the post-wipe release signal ─────────

    @Test
    fun bindConfirmations_countOnlyPassesConfirmedAgainstTheLoadedAppWallet() = runBlocking {
        val sdk = readySdk()
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, walletData = walletData, scope = this)

        binder.bindIfEnabled(unlock)
        assertEquals("a fresh bind from the loaded wallet confirms", 1L, binder.walletBindConfirmations.value)
        binder.bindIfEnabled(unlock)
        assertEquals("a latched pass for the same wallet confirms", 2L, binder.walletBindConfirmations.value)

        // A wipe whose SDK clear failed before the latch reset: the app wallet
        // is gone, the wiped wallet's id is still latched. Passes now must not
        // confirm — the pipeline would read the wiped wallet back.
        currentWallet = null
        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)
        assertEquals(2L, binder.walletBindConfirmations.value)
    }

    @Test
    fun bindConfirmations_staleLatch_differentSeedConfirmsOnlyAfterTheRebind() = runBlocking {
        val oldSdkWalletId = "ab".repeat(32)
        val sdk = FakeSdkService()
        var currentSdkWalletId = oldSdkWalletId
        sdk.onBind = { _, _ -> currentSdkWalletId }
        sdk.managed = { _, _ -> sdk.discoverCalls > 0 }
        sdk.onDiscover = { _, _ -> listOf(Identifier.from(userId).toBuffer()) }
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, walletData = walletData, scope = this)
        binder.bindIfEnabled(unlock)
        val atWipe = binder.walletBindConfirmations.value

        // The latch was never reset; the next wallet is a different seed.
        currentWallet = walletWithFingerprint(2)
        currentSdkWalletId = walletId
        sdk.loadedWallets = setOf(oldSdkWalletId, walletId)
        binder.bindIfEnabled(unlock)

        assertEquals(2, sdk.bindCalls) // revalidation forced the full rebind…
        assertEquals(listOf(oldSdkWalletId), sdk.removedWallets) // …which pruned the wiped wallet
        assertEquals(atWipe + 1, binder.walletBindConfirmations.value)
    }

    @Test
    fun bindConfirmations_staleLatch_sameSeedRestoreConfirmsWithoutARebind() = runBlocking {
        // Same phrase restored: the latched SDK wallet IS the restored wallet's,
        // so the latched pass must still release a post-wipe hold.
        val sdk = readySdk()
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, walletData = walletData, scope = this)
        binder.bindIfEnabled(unlock)
        currentWallet = null // wiped
        binder.bindIfEnabled(unlock)
        val atWipe = binder.walletBindConfirmations.value

        currentWallet = walletWithFingerprint(1) // restored, same seed
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)
        assertEquals(atWipe + 1, binder.walletBindConfirmations.value)
    }

    @Test
    fun bindConfirmations_publishedEvenWhenDiscoveryThrowsAfterTheBind() = runBlocking {
        // The wallet is bound (and matches the loaded app wallet) before
        // discovery runs; a discovery network error must not withhold the
        // confirmation a post-wipe pipeline hold is waiting on.
        val sdk = readySdk()
        sdk.onDiscover = { _, _ -> throw java.io.IOException("network down") }
        val walletData: WalletData = mockk { every { wallet } returns walletWithFingerprint(1) }
        val binder = binder(sdk, walletData = walletData, scope = this)

        binder.bindIfEnabled(unlock) // never throws; the failure is logged inside

        assertEquals(1, sdk.bindCalls)
        assertEquals(1L, binder.walletBindConfirmations.value)
    }

    @Test
    fun identityAlreadyManaged_skipsDiscovery_andLatches() = runBlocking {
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> true }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls)
        assertEquals(1, sdk.managedCalls)
    }

    @Test
    fun identityNotYetRegistered_bindsWalletOnly_retriesAttachNextCall() = runBlocking {
        // Identity creation in flight: creationState != NONE but no id yet.
        val sdk = readySdk()
        val binder = binder(
            sdk,
            identity = identityConfig(
                identityBase(IdentityCreationState.IDENTITY_REGISTERING, userId = null)
            ),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls)

        // Not latched: once the id lands a later trigger completes the attach.
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls) // wallet bind is cached
    }

    @Test
    fun malformedStoredIdentityId_bindsWalletOnly_noThrow() = runBlocking {
        val sdk = readySdk()
        val binder = binder(
            sdk,
            identity = identityConfig(identityBase(userId = "not-base58!!")),
            scope = this
        )

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls)
    }

    @Test
    fun discoveryDoesNotFindIdentity_latches_noEndlessRescan() = runBlocking {
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false } // never becomes managed
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)

        // The deterministic scan ran once; not repeated in-process.
        assertEquals(1, sdk.discoverCalls)
    }

    // ── Failure containment + partial-progress retry ─────────────────────

    @Test
    fun nullUnlock_skipsQuietly_retriesNextCall() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled { null }
        assertEquals(0, sdk.totalCalls)

        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.bindCalls)
    }

    @Test
    fun mnemonicFailure_swallowed_noBind() = runBlocking {
        val sdk = readySdk()
        val mnemonic = FakeMnemonicProvider {
            throw MnemonicBridgeException(MnemonicBridgeException.Reason.BAD_ENCRYPTION_KEY)
        }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock) // must not throw

        assertEquals(0, sdk.bindCalls)
    }

    @Test
    fun bindFailure_swallowed_retriedOnNextCall() = runBlocking {
        val sdk = readySdk()
        var failFirst = true
        sdk.onBind = { _, _ ->
            if (failFirst) {
                failFirst = false
                throw RuntimeException("SDK bootstrap failed")
            }
            walletId
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock) // must not throw
        assertEquals(1, sdk.bindCalls)
        assertEquals(0, sdk.discoverCalls)

        binder.bindIfEnabled(unlock)
        assertEquals(2, sdk.bindCalls)
        assertEquals(1, sdk.discoverCalls)
    }

    @Test
    fun discoveryFailure_swallowed_retryReusesBoundWallet_withoutSeedHandOff() = runBlocking {
        val sdk = readySdk()
        var failDiscovery = true
        sdk.onDiscover = { _, _ ->
            if (failDiscovery) {
                failDiscovery = false
                throw RuntimeException("network error")
            }
            listOf(Identifier.from(userId).toBuffer())
        }
        // managed only after a SUCCESSFUL scan (the second one).
        sdk.managed = { _, _ -> sdk.discoverCalls >= 2 && !failDiscovery }
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock) // discovery throws; swallowed
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)

        binder.bindIfEnabled(unlock) // retries discovery only
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls) // the seed is NOT re-requested
        assertEquals(2, sdk.discoverCalls)
    }

    // ── the missing-mnemonic wedge (already-exists recovery incident) ─────

    /** The live error text from discoverIdentities on a phrase-less wallet. */
    private val missingMnemonicError =
        RuntimeException("mnemonic resolver: no mnemonic stored for the supplied wallet_id")

    @Test
    fun isMissingMnemonicError_matchesTheLiveMessage_directAndInTheCauseChain() {
        assertTrue(isMissingMnemonicError(missingMnemonicError))
        assertTrue(isMissingMnemonicError(RuntimeException("wrapped", missingMnemonicError)))
        assertTrue(!isMissingMnemonicError(RuntimeException("network error")))
        assertTrue(!isMissingMnemonicError(RuntimeException("no private key stored for abc")))
    }

    @Test
    fun discoveryMissingMnemonic_retryable_nextPassRunsTheFullBind_andHeals() = runBlocking {
        // The permanent-wedge incident: a bound wallet with no stored phrase.
        // The first pass fails at discovery; the binder must NOT keep the
        // cached bound id (retrying discovery can never succeed) — the next
        // trigger re-runs the FULL bind, whose already-exists recovery
        // re-stores the phrase, and then discovery proceeds.
        val sdk = FakeSdkService()
        var mnemonicStored = false
        sdk.onBind = { _, _ ->
            // The FIRST bind returned the id WITHOUT persisting the phrase
            // (the incident); a RE-bind lands in bindAppWallet's
            // already-exists recovery, which re-stores it.
            if (sdk.bindCalls > 1) mnemonicStored = true
            walletId
        }
        var identityAttached = false // only a SUCCESSFUL scan attaches it
        sdk.onDiscover = { _, _ ->
            if (!mnemonicStored) throw missingMnemonicError
            identityAttached = true
            listOf(Identifier.from(userId).toBuffer())
        }
        sdk.managed = { _, _ -> identityAttached }
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        binder.bindIfEnabled(unlock) // pass 1: bind, then discovery throws
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, sdk.discoverCalls)

        binder.bindIfEnabled(unlock) // pass 2: FULL rebind (re-store) + discovery
        assertEquals(2, sdk.bindCalls) // the cached bound id was dropped…
        assertEquals(2, mnemonic.calls) // …and the seed re-requested for the re-store
        assertEquals(2, sdk.discoverCalls)
        assertEquals(1, sdk.healCalls)

        binder.bindIfEnabled(unlock) // pass 3: healed state latches
        assertEquals(2, sdk.bindCalls)
    }

    @Test
    fun healMissingMnemonic_alsoTriggersTheFullRebind() = runBlocking {
        // Same wedge surfacing from the key heal (it derives via the
        // resolver too) on an already-managed identity.
        val sdk = FakeSdkService()
        var mnemonicStored = false
        sdk.onBind = { _, _ ->
            if (sdk.bindCalls > 1) mnemonicStored = true // re-bind recovery re-stores
            walletId
        }
        sdk.managed = { _, _ -> true }
        sdk.onHealKeys = { _, _ ->
            if (!mnemonicStored) throw missingMnemonicError
            IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 4, watchOnly = 0, failed = 0)
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock) // heal throws; swallowed
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, sdk.healCalls)

        binder.bindIfEnabled(unlock) // full rebind re-stores, heal succeeds, latches
        assertEquals(2, sdk.bindCalls)
        assertEquals(2, sdk.healCalls)

        binder.bindIfEnabled(unlock)
        assertEquals(2, sdk.bindCalls) // latched
    }

    @Test
    fun identityConfigFailure_swallowed_zeroSdkInteractions() = runBlocking {
        val sdk = FakeSdkService()
        val identity: BlockchainIdentityConfig = mockk {
            coEvery { loadBase() } throws IllegalStateException("datastore unavailable")
        }
        val binder = binder(sdk, identity = identity, scope = this)

        binder.bindIfEnabled(unlock) // must not throw

        assertEquals(0, sdk.totalCalls)
    }

    // ── Phase 3f-b: key healing after attach ─────────────────────────────

    @Test
    fun afterDiscoveryAttach_healsAppIdentityKeys_onBoundWallet() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.healCalls)
        assertEquals(walletId, sdk.lastHealedWalletId)
        assertEquals(userId, Identifier.from(sdk.lastHealedIdentityId!!).toString())
    }

    @Test
    fun alreadyManaged_butKeysNotHealed_retriesHealNextCall_withoutRescan() = runBlocking {
        // The live-observed state: identity attached by an earlier pass,
        // but the private-key store is empty and the first heal fails
        // transiently (expired Keystore auth window).
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> true }
        sdk.onHealKeys = { _, _ ->
            if (sdk.healCalls == 1) {
                IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 0, watchOnly = 0, failed = 4)
            } else {
                IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 4, watchOnly = 0, failed = 0)
            }
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock) // heal fails transiently → not latched
        binder.bindIfEnabled(unlock) // heal repairs → latched
        binder.bindIfEnabled(unlock) // no-op at the latch

        assertEquals(2, sdk.healCalls)
        assertEquals(1, sdk.bindCalls) // wallet bind cached across retries
        assertEquals(0, sdk.discoverCalls) // heal retry never re-scans
    }

    @Test
    fun healThrow_swallowed_notLatched_retriedNextCall() = runBlocking {
        val sdk = readySdk()
        sdk.onHealKeys = { _, _ ->
            if (sdk.healCalls == 1) throw RuntimeException("Room read failed")
            IdentityKeyHealReport(keysChecked = 4, healthy = 4, repaired = 0, watchOnly = 0, failed = 0)
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock) // must not throw
        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)

        assertEquals(2, sdk.healCalls)
        assertEquals(1, sdk.discoverCalls)
    }

    @Test
    fun watchOnlyKeys_areSettled_latches_noEndlessHealRetry() = runBlocking {
        // Deterministic outcome (keys not derivable from this seed):
        // retrying cannot improve it, so the binder must latch.
        val sdk = readySdk()
        sdk.onHealKeys = { _, _ ->
            IdentityKeyHealReport(keysChecked = 4, healthy = 3, repaired = 0, watchOnly = 1, failed = 0)
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.healCalls)
    }

    @Test
    fun zeroPersistedKeyRows_notSettled_healRetriedNextCall() = runBlocking {
        // Key rows may still be landing via the persistence bridge.
        val sdk = readySdk()
        sdk.onHealKeys = { _, _ ->
            IdentityKeyHealReport(keysChecked = 0, healthy = 0, repaired = 0, watchOnly = 0, failed = 0)
        }
        val binder = binder(sdk, scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindIfEnabled(unlock)

        assertEquals(2, sdk.healCalls)
        assertEquals(1, sdk.discoverCalls) // identity stays managed; only the heal reruns
    }

    // ── Single-flight + background variant ───────────────────────────────

    @Test
    fun concurrentCalls_singleFlight_bindRunsOnce() = runBlocking {
        val sdk = readySdk()
        val baseBind = sdk.onBind
        sdk.onBind = { w, b ->
            delay(50) // hold the mutex so the second caller queues behind
            baseBind(w, b)
        }
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, scope = this)

        val first = launch { binder.bindIfEnabled(unlock) }
        val second = launch { binder.bindIfEnabled(unlock) }
        first.join()
        second.join()

        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)
        assertEquals(1, sdk.discoverCalls)
    }

    @Test
    fun bindInBackground_runsTheSamePass_andNeverThrowsIntoCaller() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)

        binder.bindInBackground(unlock).join()

        assertEquals(1, sdk.bindCalls)
        assertEquals(1, sdk.discoverCalls)
    }

    @Test
    fun bindInBackground_lazyProvider_notInvokedWhenIneligible() = runBlocking {
        val sdk = FakeSdkService()
        var unlockRequested = false
        val binder = binder(
            sdk,
            config = dashPayConfig(readsFlag = false, writesFlag = false),
            scope = this
        )

        binder.bindInBackground {
            unlockRequested = true
            unlock
        }.join()

        assertEquals(0, sdk.totalCalls)
        assertTrue(!unlockRequested)
    }

    // ── DIP-15 friend-chain provisioning (contact-payment capture) ───────
    //
    // The gap `scratchpad/txdiff/FINDINGS.md` found: the app keeps DashPay
    // contacts on dashj and never drives the SDK's contact-sync path, so the
    // bound SDK L1 wallet derives NO m/9'/coin'/15' friend chains and misses
    // contact/username payments. The binder drives the (already-published)
    // SDK provisioning under the SAME eligibility gate as bind.

    @Test
    fun provisioning_flagsOff_noSdkCall() = runBlocking {
        val sdk = readySdk()
        val binder = binder(
            sdk,
            config = dashPayConfig(readsFlag = false, writesFlag = false),
            scope = this
        )
        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun provisioning_platformNotSupported_noSdkCall() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, supportsPlatform = false, scope = this)
        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun provisioning_notBoundYet_noSdkCall() = runBlocking {
        // Flags on, but no bind pass has produced a bound wallet id — there
        // is nothing to provision (a later bind trigger will, then this).
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)
        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun provisioning_boundButNoIdentity_noSdkCall() = runBlocking {
        // The shielded-only path binds a wallet before any identity exists;
        // with no identity there are no contacts / friend chains to build.
        val sdk = readySdk()
        val binder = binder(
            sdk,
            identity = identityConfig(identityBase(IdentityCreationState.NONE, userId = null)),
            config = dashPayConfig(readsFlag = false, writesFlag = false, shieldedFlag = true),
            scope = this
        )
        binder.bindIfEnabled(unlock) // binds the wallet, no identity attach
        assertEquals(1, sdk.bindCalls)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun provisioning_eligibleAndBound_callsSdkWithTheBoundWalletId() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock) // establishes the bound wallet id
        assertEquals(walletId, sdk.lastHealedWalletId) // sanity: bind completed

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.provisionCalls)
        assertEquals(walletId, sdk.lastProvisionWalletId)
    }

    @Test
    fun provisioning_nonForced_throttledWithinWindow_forcedBypasses() = runBlocking {
        val sdk = readySdk()
        var clock = 10_000_000L
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = false) // first pass runs
        assertEquals(1, sdk.provisionCalls)

        clock += 30_000L // inside the 60 s floor
        binder.provisionContactAccountsIfEnabled(force = false) // throttled → skipped
        assertEquals(1, sdk.provisionCalls)

        binder.provisionContactAccountsIfEnabled(force = true) // forced bypasses the floor
        assertEquals(2, sdk.provisionCalls)

        clock += 70_000L // past the floor since the last pass
        binder.provisionContactAccountsIfEnabled(force = false) // runs again
        assertEquals(3, sdk.provisionCalls)
    }

    @Test
    fun provisioning_singleFlight_concurrentCallsRunOnce() = runBlocking {
        val sdk = readySdk()
        sdk.onProvision = { _ ->
            delay(50) // hold the single-flight slot so the second caller drops
            DashPayContactProvisionReport(bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false)
        }
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock)

        val a = launch { binder.provisionContactAccountsIfEnabled(force = true) }
        val b = launch { binder.provisionContactAccountsIfEnabled(force = true) }
        a.join()
        b.join()

        assertEquals(1, sdk.provisionCalls)
    }

    @Test
    fun contactDiscovery_completedOnlyByASweepThatSyncedAnIdentityWithoutErrors() = runBlocking {
        val sdk = readySdk()
        var report = DashPayContactProvisionReport(
            bound = true, syncSuccess = 0, syncErrors = 0, pendingBefore = 0, drainScheduled = false
        )
        sdk.onProvision = { _ -> report }
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock)
        assertFalse("no sweep yet", binder.contactDiscoveryCompleted(walletId))

        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("no identity synced", binder.contactDiscoveryCompleted(walletId))

        report = report.copy(syncSuccess = 1, syncErrors = 1)
        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("an identity's sweep failed", binder.contactDiscoveryCompleted(walletId))

        report = report.copy(syncSuccess = 1, syncErrors = 0)
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertFalse("another wallet", binder.contactDiscoveryCompleted("ff".repeat(32)))

        binder.resetForWalletRecreation()
        assertFalse("the re-created wallet's store starts empty", binder.contactDiscoveryCompleted(walletId))
    }

    @Test
    fun contactDiscovery_aSweepThatStartedBeforeAWalletRecreation_doesNotMarkTheNewStore() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock)
        sdk.onProvision = { _ ->
            // The wallet is re-created while the sweep is answering for the old store.
            binder.resetForWalletRecreation()
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.provisionCalls)
        assertFalse(binder.contactDiscoveryCompleted(walletId))
    }

    // ── Contact discovery when the backfill gate skips the sweep (PR #1608 review, round 12) ──

    /**
     * Backfill coverage already recorded (an upgraded wallet, or a recovery
     * restarted after its backfill finished): the gate skips the sweep on
     * every pass, the drain registers nothing new, so no sweep ever runs in
     * this process.
     */
    private fun coveredGate() = FakeBackfillGate(shouldRun = false).apply { persistedCoverage = true }

    @Test
    fun contactDiscovery_gateSkipsTheSweep_confirmedByAFetchWithoutTheSweep() = runBlocking {
        val sdk = readySdk()
        var fetchedFor: Pair<String, ByteArray>? = null
        sdk.onContactFetch = { wallet, identity ->
            fetchedFor = wallet to identity
            true
        }
        val gate = coveredGate()
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertEquals("no sweep, so no rewind", 0, sdk.provisionCalls)
        assertEquals(1, sdk.contactFetchCalls)
        assertEquals(walletId, fetchedFor?.first)
        assertTrue(Identifier.from(userId).toBuffer().contentEquals(fetchedFor?.second))
        assertEquals("the drain still runs, after the fetch", 1, sdk.drainCalls)
        assertTrue("coverage untouched", gate.persistedCoverage)

        // Once confirmed, later passes do not fetch again.
        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(1, sdk.contactFetchCalls)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun contactDiscovery_gateSkipsTheSweep_aFailedFetch_failsClosed_andTheNextPassRetries() = runBlocking {
        val sdk = readySdk()
        var outcome: () -> Boolean = { throw IllegalStateException("Platform unreachable") }
        sdk.onContactFetch = { _, _ -> outcome() }
        val binder = binder(sdk, backfillGate = coveredGate(), scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("the fetch threw", binder.contactDiscoveryCompleted(walletId))
        assertEquals("the drain still runs", 1, sdk.drainCalls)

        outcome = { false }
        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("the wallet or identity was not loaded", binder.contactDiscoveryCompleted(walletId))

        outcome = { true }
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertEquals(3, sdk.contactFetchCalls)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun contactDiscovery_gateSkipsTheSweep_aFetchAnsweringForARecreatedWallet_isIgnored() = runBlocking {
        val sdk = readySdk()
        val binder = binder(sdk, backfillGate = coveredGate(), scope = this)
        binder.bindIfEnabled(unlock)
        sdk.onContactFetch = { _, _ ->
            binder.resetForWalletRecreation()
            true
        }

        binder.provisionContactAccountsIfEnabled(force = true)

        assertFalse(binder.contactDiscoveryCompleted(walletId))
    }

    @Test
    fun recoveredWallet_existingCoverage_noHistoryMarker_drainRegistersNothing_paidHistoryBecomesKnown() = runBlocking {
        // The round-12 blocker end to end: backfill coverage already recorded,
        // no paid-history marker, a drain that registers nothing, every contact
        // account registered and covered and the scan through the tip. The
        // only missing piece was discovery, which only a sweep confirmed — and
        // the gate never lets one run — so contact payments were refused forever.
        val sdk = readySdk()
        val binder = binder(sdk, backfillGate = coveredGate(), scope = this)
        binder.bindIfEnabled(unlock)
        val contactHex = "ab".repeat(32)
        fun uncovered(walletId: String) = de.schildbach.wallet.service.platform.sdk.contactHistoryUncoveredBecause(
            discoveryCompleted = binder.contactDiscoveryCompleted(walletId),
            sentRequestContacts = setOf(contactHex),
            sentRequestFloors = mapOf(contactHex to 1_500L),
            birthHeight = 1_000L,
            receivalAccounts = listOf(contactHex to 0),
            coverSet = mapOf((contactHex to 0) to 999L)
        )
        val chain = object : ContactPaymentChainView {
            override fun walletId(): String = walletId
            override suspend fun scanState(walletId: String) =
                ContactChainScanState(tipHeight = 2_000L, processedHeight = 2_000L, scanSettled = true)
            override suspend fun contactHistoryUncoveredBecause(walletId: String, ourUserId: String) =
                uncovered(walletId)
            override fun paysAddress(address: org.bitcoinj.core.Address): Boolean = false
        }
        val params = org.bitcoinj.params.TestNet3Params.get()
        val pool = List(2) { org.bitcoinj.core.Address.fromKey(params, org.bitcoinj.core.ECKey()) }
        val reference = 0x1234
        val paid = PaidContactAddressStore(file = null)
        val provider = ContactPaymentAddressProvider(
            cutoverCommitted = { true },
            sdkAccountReader = { _, _ ->
                SdkContactSendingAccount(
                    incomingRequestFound = true,
                    paymentChannelBroken = false,
                    externalAccountReference = reference,
                    addresses = pool.mapIndexed { i, a -> SdkContactPoolAddress(a.toBase58(), i, i == 0, poolTypeTag = 2) }
                )
            },
            dashjNextAddress = { _, _ -> null },
            dashjMarkUsed = { _, _, _ -> null },
            params = params,
            paidAddresses = paid,
            chain = chain
        )
        val target = ContactPaymentTarget(userId, Identifier.from(ByteArray(32) { 2 }).toString(), reference)
        assertEquals("the SDK's contact discovery has not finished", uncovered(walletId))
        assertNull(provider.nextAddress(target))

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(0, sdk.provisionCalls)
        assertNull(uncovered(walletId))
        assertEquals(pool[1], provider.nextAddress(target)?.address)
        assertTrue(paid.paidHistoryKnown(walletId))
    }

    // ── Discovery checked against Platform (PR #1608 review, round 13) ──

    private val contactA = "ab".repeat(32)
    private val contactB = "bc".repeat(32)

    /** Platform: we sent a request to A, and received one from A and one from B. */
    private fun platformWithContacts() = FakeContactRequestDirectory {
        ContactRequestCounterparties(sentTo = setOf(contactA), receivedFrom = setOf(contactA, contactB))
    }

    /**
     * What the SDK's fetch leaves in its store: the received requests always;
     * the sent one only when [sentFetchFails] is false. The SDK returns
     * normally either way — `sync_contact_requests` reports a failed SENT
     * fetch only in a `ContactSyncReport` the pinned Kotlin SDK does not expose.
     */
    private fun FakeSdkService.ingest(sentFetchFails: Boolean) {
        storedContactRequests = StoredDashPayContactRequests(
            outgoing = if (sentFetchFails) emptySet() else setOf(contactA),
            incoming = setOf(contactA, contactB),
            ignored = emptySet()
        )
    }

    @Test
    fun contactDiscovery_aSweepWhoseSentFetchFailed_isNotConfirmed_untilTheStoreHoldsEveryRequest() = runBlocking {
        val sdk = readySdk()
        sdk.storedContactRequests = StoredDashPayContactRequests(emptySet(), emptySet(), emptySet())
        var sentFetchFails = true
        sdk.onProvision = { _ ->
            sdk.ingest(sentFetchFails)
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        val platform = platformWithContacts()
        val binder = binder(sdk, contactRequests = platform, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("the sweep answered, but the sent request is missing", binder.contactDiscoveryCompleted(walletId))

        sentFetchFails = false
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertEquals(2, platform.calls)

        // Confirmed: later sweeps do not read Platform again.
        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals(2, platform.calls)
        assertEquals(3, sdk.provisionCalls)
    }

    @Test
    fun contactDiscovery_gateSkipsTheSweep_aFetchWhoseSentHalfFailed_isNotConfirmed() = runBlocking {
        val sdk = readySdk()
        sdk.storedContactRequests = StoredDashPayContactRequests(emptySet(), emptySet(), emptySet())
        var sentFetchFails = true
        sdk.onContactFetch = { _, _ ->
            sdk.ingest(sentFetchFails)
            true
        }
        val binder = binder(sdk, backfillGate = coveredGate(), contactRequests = platformWithContacts(), scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse(binder.contactDiscoveryCompleted(walletId))

        sentFetchFails = false
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertEquals(2, sdk.contactFetchCalls)
        assertEquals("no sweep, so no rewind", 0, sdk.provisionCalls)
    }

    @Test
    fun contactDiscovery_aReceivedRequestMissingFromTheStore_isNotConfirmed_unlessItsSenderIsIgnored() = runBlocking {
        val sdk = readySdk()
        sdk.storedContactRequests = StoredDashPayContactRequests(
            outgoing = setOf(contactA), incoming = setOf(contactA), ignored = emptySet()
        )
        sdk.onProvision = { _ ->
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        val binder = binder(sdk, contactRequests = platformWithContacts(), scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse("B's request is not stored", binder.contactDiscoveryCompleted(walletId))

        // The SDK does not store an ignored sender's requests.
        sdk.storedContactRequests = sdk.storedContactRequests?.copy(ignored = setOf(contactB))
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
    }

    @Test
    fun contactDiscovery_platformOrStoreUnreadable_failsClosed_andTheSweepStillRuns() = runBlocking {
        val sdk = readySdk()
        sdk.onProvision = { _ ->
            sdk.ingest(sentFetchFails = false)
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        var platformAnswer: () -> ContactRequestCounterparties = { throw IllegalStateException("DAPI unreachable") }
        val platform = FakeContactRequestDirectory { platformAnswer() }
        val binder = binder(sdk, contactRequests = platform, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals("the sweep still runs", 1, sdk.provisionCalls)
        assertFalse(binder.contactDiscoveryCompleted(walletId))

        platformAnswer = { ContactRequestCounterparties(setOf(contactA), setOf(contactA, contactB)) }
        sdk.onProvision = { _ ->
            sdk.storedContactRequests = null // the SDK's store cannot be read
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        binder.provisionContactAccountsIfEnabled(force = true)
        assertFalse(binder.contactDiscoveryCompleted(walletId))

        sdk.onProvision = { _ ->
            sdk.ingest(sentFetchFails = false)
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
    }

    @Test
    fun contactDiscovery_withoutAPlatformDirectory_isNeverConfirmed() = runBlocking {
        val sdk = readySdk()
        sdk.onProvision = { _ ->
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        val binder = binder(sdk, contactRequests = PlatformContactRequestDirectory.UNAVAILABLE, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.provisionCalls)
        assertFalse(binder.contactDiscoveryCompleted(walletId))
    }

    @Test
    fun recoveredWallet_receivedDiscoverySucceeds_sentDiscoveryFails_contactPaymentsStayRefused() = runBlocking {
        // The round-13 blocker end to end. After a recovery the SDK's fetch
        // ingests the received requests but its fetch of the SENT ones fails,
        // and it still returns normally. The store then lists neither the
        // request we sent to A nor A's receiving account, so the coverage
        // check — which only asks for an account per stored sent request —
        // passed without that account, and A's earlier payments to us could
        // be missing from the SDK's transaction store.
        val sdk = readySdk()
        sdk.storedContactRequests = StoredDashPayContactRequests(emptySet(), emptySet(), emptySet())
        var sentFetchFails = true
        sdk.onContactFetch = { _, _ ->
            sdk.ingest(sentFetchFails)
            true
        }
        val binder = binder(sdk, backfillGate = coveredGate(), contactRequests = platformWithContacts(), scope = this)
        binder.bindIfEnabled(unlock)
        var receivalAccounts = emptyList<Pair<String, Int>>()
        var coverSet = emptyMap<Pair<String, Int>, Long>()
        fun uncovered(walletId: String) = de.schildbach.wallet.service.platform.sdk.contactHistoryUncoveredBecause(
            discoveryCompleted = binder.contactDiscoveryCompleted(walletId),
            sentRequestContacts = sdk.storedContactRequests?.outgoing.orEmpty(),
            sentRequestFloors = mapOf(contactA to 1_500L, contactB to 1_500L),
            birthHeight = 1_000L,
            receivalAccounts = receivalAccounts,
            coverSet = coverSet
        )
        val chain = object : ContactPaymentChainView {
            override fun walletId(): String = walletId
            override suspend fun scanState(walletId: String) =
                ContactChainScanState(tipHeight = 2_000L, processedHeight = 2_000L, scanSettled = true)
            override suspend fun contactHistoryUncoveredBecause(walletId: String, ourUserId: String) =
                uncovered(walletId)
            override fun paysAddress(address: org.bitcoinj.core.Address): Boolean = false
        }
        val params = org.bitcoinj.params.TestNet3Params.get()
        val pool = List(2) { org.bitcoinj.core.Address.fromKey(params, org.bitcoinj.core.ECKey()) }
        val reference = 0x1234
        val paid = PaidContactAddressStore(file = null)
        val provider = ContactPaymentAddressProvider(
            cutoverCommitted = { true },
            sdkAccountReader = { _, _ ->
                SdkContactSendingAccount(
                    incomingRequestFound = true,
                    paymentChannelBroken = false,
                    externalAccountReference = reference,
                    addresses = pool.mapIndexed { i, a -> SdkContactPoolAddress(a.toBase58(), i, i == 0, poolTypeTag = 2) }
                )
            },
            dashjNextAddress = { _, _ -> null },
            dashjMarkUsed = { _, _, _ -> null },
            params = params,
            paidAddresses = paid,
            chain = chain
        )
        val target = ContactPaymentTarget(userId, Identifier.from(ByteArray(32) { 2 }).toString(), reference)

        binder.provisionContactAccountsIfEnabled(force = true)
        assertEquals("the SDK's contact discovery has not finished", uncovered(walletId))
        assertNull(provider.nextAddress(target))
        assertFalse(paid.paidHistoryKnown(walletId))

        // A later pass fetches the sent request too: discovery is confirmed,
        // and coverage now asks for A's receiving account.
        sentFetchFails = false
        binder.provisionContactAccountsIfEnabled(force = true)
        assertTrue(binder.contactDiscoveryCompleted(walletId))
        assertEquals("1 contact(s) we sent a request to have no receiving account registered", uncovered(walletId))
        assertNull(provider.nextAddress(target))

        // Registered and backfilled from before its request: known.
        receivalAccounts = listOf(contactA to 0)
        coverSet = mapOf((contactA to 0) to 999L)
        assertNull(uncovered(walletId))
        assertEquals(pool[1], provider.nextAddress(target)?.address)
        assertTrue(paid.paidHistoryKnown(walletId))
    }

    @Test
    fun contactDiscoveryUnverifiedBecause_comparesBothDirections() {
        val onPlatform = ContactRequestCounterparties(sentTo = setOf(contactA), receivedFrom = setOf(contactA, contactB))
        val complete = StoredDashPayContactRequests(setOf(contactA), setOf(contactA, contactB), emptySet())
        assertNull(contactDiscoveryUnverifiedBecause(onPlatform, complete))
        assertNull(
            "extra local rows are fine (sent since Platform was read)",
            contactDiscoveryUnverifiedBecause(onPlatform, complete.copy(outgoing = setOf(contactA, contactB)))
        )
        assertEquals(
            "1 sent request(s) on Platform missing from the SDK's store",
            contactDiscoveryUnverifiedBecause(onPlatform, complete.copy(outgoing = emptySet()))
        )
        assertEquals(
            "1 sent request(s) and 1 received request(s) on Platform missing from the SDK's store",
            contactDiscoveryUnverifiedBecause(onPlatform, complete.copy(outgoing = emptySet(), incoming = setOf(contactA)))
        )
        assertNull(
            "an ignored sender's request is not stored",
            contactDiscoveryUnverifiedBecause(onPlatform, complete.copy(incoming = setOf(contactA), ignored = setOf(contactB)))
        )
    }

    // ── DIP-15 coreHeight-backfill gate wiring ──────────────────────────

    @Test
    fun provisioning_backfillGateSaysSkip_doesNotTouchTheSdkSweep() = runBlocking {
        // The tester-facing fix: once the backfill has provably completed,
        // the pass (and with it the SDK's synced_height rewind) is skipped
        // entirely, so the initial sync can finally finish.
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, gate.evaluateCalls)
        assertEquals(0, sdk.provisionCalls)
        assertEquals(0, gate.recordCalls)
    }

    @Test
    fun provisioning_backfillGateSaysSkip_stillDrainsTheDeferredAccountBuilds() = runBlocking {
        // The queue and the sweep are separate concerns: the gate skips the
        // SWEEP because it rewinds the SPV synced height, but a contact's
        // account build left queued keeps that contact's receiving addresses
        // out of the watched script set, so their payments never match a
        // filter and the balance stays short. Observed live: 182 builds
        // deferred, 176 accounts registered, and no drain after the first
        // session because every later launch took this skip path.
        val sdk = readySdk()
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(
                bound = true, queuedBefore = 182, drainScheduled = true, queuedAfter = 6
            )
        }
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
        assertEquals(walletId, sdk.lastDrainWalletId)
        // The 176 registrations owe the SDK's rescan reconcile a second look
        // IN THIS CYCLE (the restored-wallet fix): exactly one follow-up sweep.
        assertEquals(1, sdk.provisionCalls)
    }

    @Test
    fun provisioning_backfillGateSaysSkip_drainsEvenWhenTheQueueIsEmpty() = runBlocking {
        // The live S21 log showed the gate's SKIPPING REWIND line and then
        // NOTHING from the drain, which reads identically whether the drain
        // was unwired or merely found an empty queue (deferredContactBuilds=0
        // on that device — it was the latter). The pass must run, and say so,
        // regardless of what it finds.
        val sdk = readySdk()
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(
                bound = true, queuedBefore = 0, drainScheduled = false, queuedAfter = 0
            )
        }
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
        assertEquals(walletId, sdk.lastDrainWalletId)
    }

    @Test
    fun drainReport_saysQueuedOnEveryOutcome_soAnAbsentLineMeansTheDrainDidNotRun() {
        val empty = describeContactDrain(
            DashPayContactDrainReport(
                bound = true, queuedBefore = 0, drainScheduled = false, queuedAfter = 0
            )
        )
        val unbound = describeContactDrain(
            DashPayContactDrainReport(
                bound = false, queuedBefore = 0, drainScheduled = false, queuedAfter = 0
            )
        )
        val worked = describeContactDrain(
            DashPayContactDrainReport(
                bound = true, queuedBefore = 182, drainScheduled = true, queuedAfter = 6
            )
        )
        // The grep a tester's log is read with.
        assertTrue(empty.contains("queued="))
        assertTrue(unbound.contains("queued="))
        assertTrue(worked.contains("queued=182"))
        assertTrue(worked.contains("built=176"))
        assertTrue(worked.contains("stillQueued=6"))
        // And the three outcomes must not read alike.
        assertEquals(3, setOf(empty, unbound, worked).size)
    }

    @Test
    fun provisioning_drainFailure_isContainedLikeTheRestOfThePass() = runBlocking {
        val sdk = readySdk()
        sdk.onDrain = { _ -> error("keystore unavailable") }
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
    }

    // ── post-drain follow-up sweep + durable invalidation (restored-wallet
    //    dark-contact fix) ─────────────────────────────────────────────────
    //
    // Field root cause: provisionDashPayContactAccounts runs the SDK sweep
    // (whose rescan reconcile rewinds for the receival accounts that exist AT
    // THAT MOMENT) and only THEN the drain that REGISTERS those accounts. On
    // the first post-restore pass the reconcile sees zero accounts and
    // backfills nothing; the accounts appear seconds later on a path that
    // never rewinds — and on gate-skip launches the standalone drain
    // registered accounts nothing ever swept for. The fix: a drain that
    // registered NEW accounts durably invalidates the gate's coverage (so a
    // crash self-heals next launch) and buys AT MOST ONE follow-up sweep in
    // the same provisioning cycle.

    @Test
    fun gateSkip_drainRegistersAccounts_runsExactlyOneFollowUpSweep() = runBlocking {
        val sdk = readySdk()
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(bound = true, queuedBefore = 29, drainScheduled = true, queuedAfter = 0)
        }
        // The follow-up pass's own drain "builds" again (the SDK re-enqueues
        // per sweep) — the cycle must STILL stop after one follow-up.
        sdk.onProvision = { _ ->
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0,
                pendingBefore = 29, drainScheduled = true, pendingAfter = 0
            )
        }
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
        assertEquals(1, sdk.provisionCalls) // the follow-up sweep — and ONLY one
        assertEquals(1, gate.recordCalls) // accounted to the gate like any pass
    }

    @Test
    fun gateSkip_drainRegistersNothing_noFollowUpSweep() = runBlocking {
        val sdk = readySdk() // default onDrain: queued=0, built=0
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
        assertEquals(0, sdk.provisionCalls)
        assertEquals(1, gate.evaluateCalls) // not even a follow-up consultation
    }

    @Test
    fun gateSkip_reBuildsMutedByTheLoopGuard_noFollowUpSweep() = runBlocking {
        // The gate's per-process cap says these 29 "builds" are RE-builds of
        // already-swept accounts. A follow-up sweep for them would be the
        // rewind→sweep→re-build livelock the cap exists to end.
        val sdk = readySdk()
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(bound = true, queuedBefore = 29, drainScheduled = true, queuedAfter = 0)
        }
        val gate = FakeBackfillGate(shouldRun = false)
        gate.acceptRegistrations = false
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.drainCalls)
        assertEquals(0, sdk.provisionCalls)
    }

    @Test
    fun gateSkip_gateStillRefusesAfterTheDrain_noSweep_debtStaysRecorded() = runBlocking {
        // A watch in flight must not be interrupted even by fresh
        // registrations (re-lowering the floor mid-climb is the livelock the
        // gate exists to prevent). The binder asks the gate again and accepts
        // the refusal — the debt survives (durably + in-memory) for a later
        // consultation.
        val sdk = readySdk()
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(bound = true, queuedBefore = 29, drainScheduled = true, queuedAfter = 0)
        }
        val gate = FakeBackfillGate(shouldRun = false)
        gate.reprovisionOnRegistration = false
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(2, gate.evaluateCalls) // the follow-up WAS offered to the gate
        assertEquals(0, sdk.provisionCalls) // …and its refusal respected
        assertTrue(gate.registrationOutstanding) // the debt is still on record
    }

    @Test
    fun runPath_passDrainRegistersAccounts_runsOneFollowUpSweepSameCycle() = runBlocking {
        // The first-post-restore pass: the sweep reconciles against ZERO
        // receival accounts; its own step-2 drain registers 29 seconds later.
        // The same cycle must sweep once more so the rescan reconcile sees
        // them — the field wallet instead needed a manual restart.
        val sdk = readySdk()
        sdk.onProvision = { _ ->
            if (sdk.provisionCalls == 1) {
                DashPayContactProvisionReport(
                    bound = true, syncSuccess = 1, syncErrors = 0,
                    pendingBefore = 29, drainScheduled = true, pendingAfter = 0 // built 29
                )
            } else {
                DashPayContactProvisionReport(
                    bound = true, syncSuccess = 1, syncErrors = 0,
                    pendingBefore = 0, drainScheduled = false // follow-up: steady
                )
            }
        }
        val gate = FakeBackfillGate(shouldRun = true)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(2, sdk.provisionCalls) // primary + exactly one follow-up
        assertEquals(2, gate.recordCalls) // both passes accounted to the gate
    }

    @Test
    fun runPath_everyPassBuilds_atMostOneFollowUpPerCycle() = runBlocking {
        val sdk = readySdk()
        sdk.onProvision = { _ ->
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0,
                pendingBefore = 29, drainScheduled = true, pendingAfter = 0
            )
        }
        val gate = FakeBackfillGate(shouldRun = true)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(2, sdk.provisionCalls) // never a third in one cycle
    }

    @Test
    fun gateSkip_invalidationLandsBeforeTheFollowUpSweep() = runBlocking {
        // Requirement: the durable coverage invalidation must be ON RECORD
        // BEFORE the follow-up sweep runs, so a crash between drain and sweep
        // self-heals on the next launch. The fake gate invalidates inside
        // noteAccountBuildsRegistered exactly like DashPayBackfillGateImpl
        // (proven by that class's own tests); this proves the binder
        // sequences drain → note → sweep, never sweep first.
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = false)
        gate.persistedCoverage = true
        var coverageStillPersistedAtSweep: Boolean? = null
        sdk.onDrain = { _ ->
            DashPayContactDrainReport(bound = true, queuedBefore = 29, drainScheduled = true, queuedAfter = 0)
        }
        sdk.onProvision = { _ ->
            coverageStillPersistedAtSweep = gate.persistedCoverage
            DashPayContactProvisionReport(
                bound = true, syncSuccess = 1, syncErrors = 0, pendingBefore = 0, drainScheduled = false
            )
        }
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, gate.coverageInvalidations)
        assertEquals(false, coverageStillPersistedAtSweep)
    }

    @Test
    fun runPath_invalidationLandsBeforeTheFollowUpSweep() = runBlocking {
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = true)
        gate.persistedCoverage = true
        val coverageAtSweep = mutableListOf<Boolean>()
        sdk.onProvision = { _ ->
            coverageAtSweep.add(gate.persistedCoverage)
            if (sdk.provisionCalls == 1) {
                DashPayContactProvisionReport(
                    bound = true, syncSuccess = 1, syncErrors = 0,
                    pendingBefore = 29, drainScheduled = true, pendingAfter = 0
                )
            } else {
                DashPayContactProvisionReport(
                    bound = true, syncSuccess = 1, syncErrors = 0,
                    pendingBefore = 0, drainScheduled = false
                )
            }
        }
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        // The primary sweep ran before anything was known (coverage still
        // recorded); the pass's registrations then invalidated it, and the
        // follow-up sweep observed the already-cleared state.
        assertEquals(listOf(true, false), coverageAtSweep)
        assertEquals(1, gate.coverageInvalidations)
    }

    // ── post-drain dark-contact diagnostics ──────────────────────────────

    @Test
    fun gateSkip_drain_readsReceivalCoverageDiagnostics() = runBlocking {
        val sdk = readySdk()
        sdk.receivalCoverage = DashPayReceivalCoverage(
            establishedContacts = 61, receivalAccounts = 32, darkContacts = 29,
            darkContactIdSample = listOf("9darkContactIdA", "9darkContactIdB")
        )
        val gate = FakeBackfillGate(shouldRun = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.receivalCoverageReads)
    }

    @Test
    fun runPath_sweepPassAlsoReadsReceivalCoverageDiagnostics() = runBlocking {
        val sdk = readySdk() // default report: nothing built, no follow-up
        val gate = FakeBackfillGate(shouldRun = true)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        // One drain (inside the pass) → one diagnostics line.
        assertEquals(1, sdk.receivalCoverageReads)
    }

    @Test
    fun provisioning_backfillGateSaysRun_leavesTheDrainToTheSweepPass() = runBlocking {
        // provisionDashPayContactAccounts already schedules and observes the
        // drain as its step 2 — the skip path is the only one that needed its
        // own, so a permitted pass must not drain twice.
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = true)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.provisionCalls)
        assertEquals(0, sdk.drainCalls)
    }

    @Test
    fun provisioning_backfillGateSaysRun_provisionsAndReportsTheOutcomeBack() = runBlocking {
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = true)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        assertEquals(1, sdk.provisionCalls)
        assertEquals(1, gate.recordCalls)
        assertEquals(walletId, gate.lastWalletId)
        assertEquals(userId, gate.lastUserId)
        assertEquals(
            Identifier.from(userId).toBuffer().toList(),
            gate.lastIdentityId?.toList()
        )
    }

    @Test
    fun provisioning_armedRewind_keepsPollingUntilTheGateAccountsForIt() = runBlocking {
        // The livelock this closes: the armed rewind is only provable while
        // the synced height sits below the armed target, and the gate is
        // otherwise consulted only when a provisioning trigger fires — in the
        // field, ~32 min later, long after the window shut. So every launch
        // re-ran the whole rescan. The watch keeps looking until it latches.
        val sdk = readySdk()
        val gate = FakeBackfillGate(
            shouldRun = true,
            armed = BackfillArmed(targetHeight = 2_352_092L, contactFingerprint = "fp"),
            accountedFor = false
        )
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        val evaluatesAfterPass = gate.evaluateCalls

        // The rewind has not landed yet: the watch must keep polling.
        delay(40)
        assertTrue(
            "the watch should re-consult the gate while the rewind is unaccounted for",
            gate.evaluateCalls > evaluatesAfterPass
        )

        // The latch lands; the watch must stop consulting.
        gate.accountedFor = true
        delay(20)
        val evaluatesAtLatch = gate.evaluateCalls
        delay(40)
        assertEquals(
            "the watch should stop once the rewind is accounted for",
            evaluatesAtLatch,
            gate.evaluateCalls
        )
    }

    @Test
    fun provisioning_armedRewindThatNeverLands_concludesNoRewindAndStops() = runBlocking {
        // The wallet that needs no backfill at all. Nothing is ever accounted
        // for, so without a conclusion the watch would spin out its whole
        // budget and every later launch would re-provision forever. The
        // conclusion may only be reached after the quiet-observation window.
        val sdk = readySdk()
        val gate = FakeBackfillGate(
            shouldRun = true,
            armed = BackfillArmed(targetHeight = 1_529_377L, contactFingerprint = "fp"),
            accountedFor = false
        )
        gate.concludesNoRewind = true
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)

        // Before the window elapses the watch must NOT conclude.
        delay(15)
        assertEquals(
            "must not conclude before the quiet-observation window elapses",
            0,
            gate.concludeCalls
        )

        delay(60)
        assertTrue("should have concluded once the window elapsed", gate.concludeCalls >= 1)
        val evaluatesAtConclusion = gate.evaluateCalls
        delay(40)
        assertEquals(
            "the watch should stop once the no-rewind conclusion is recorded",
            evaluatesAtConclusion,
            gate.evaluateCalls
        )
    }

    @Test
    fun provisioning_noRewindArmed_startsNoWatch() = runBlocking {
        // A pass that armed nothing has nothing to observe, so the poll must
        // not run at all — it would be pure battery cost on a healthy wallet.
        val sdk = readySdk()
        val gate = FakeBackfillGate(shouldRun = true, armed = null, accountedFor = false)
        val binder = binder(sdk, backfillGate = gate, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsIfEnabled(force = true)
        val evaluatesAfterPass = gate.evaluateCalls

        delay(40)
        assertEquals(evaluatesAfterPass, gate.evaluateCalls)
        assertEquals(0, gate.accountedForCalls)
    }

    @Test
    fun provisioning_background_neverThrowsIntoCaller_andRunsThePass() = runBlocking {
        val sdk = readySdk()
        sdk.onProvision = { _ -> throw RuntimeException("DashPay sweep failed") }
        val binder = binder(sdk, scope = this)
        binder.bindIfEnabled(unlock)

        binder.provisionContactAccountsInBackground(force = true).join() // must not throw

        assertEquals(1, sdk.provisionCalls)
    }

    // -- Step 4c: one-shot address-window heal ------------------------------

    /** The owed-rescan flag as the store holds it; [healConfig] reads and writes it. */
    private var owedRescan: Boolean? = null

    /** The recovery reset's mandatory owed-rewind flag as the store holds it; [healConfig] reads and writes it. */
    private var owedRecoveryRescan: Boolean? = null

    /** The armed-but-unconfirmed owed rewind record as the store holds it; [healConfig] reads and writes it. */
    private var owedRescanArmed: String? = null

    /** The address-pool backfill's pending-rescan token as the store holds it; [healConfig] reads and writes it. */
    private var poolHolesRescanPending: String? = null

    /** A config whose gap-widened version (and owed-rescan flag) behave like the real store. */
    private fun healConfig(recordedVersion: Int? = null): Pair<DashPayConfig, () -> Int?> {
        var recorded: Int? = recordedVersion
        val config = dashPayConfig(readsFlag = true)
        coEvery { config.get(DashPayConfig.SDK_GAP_WIDENED_VERSION) } answers { recorded }
        coEvery {
            config.set(DashPayConfig.SDK_GAP_WIDENED_VERSION, any())
        } answers { recorded = secondArg() }
        coEvery { config.get(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED) } answers { owedRescan }
        coEvery { config.set(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED, any()) } answers { owedRescan = secondArg() }
        coEvery { config.remove(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED) } answers { owedRescan = null }
        coEvery { config.get(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) } answers { owedRecoveryRescan }
        coEvery {
            config.set(DashPayConfig.SDK_RECOVERY_RESCAN_OWED, any())
        } answers { owedRecoveryRescan = secondArg() }
        coEvery { config.remove(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) } answers { owedRecoveryRescan = null }
        coEvery { config.get(DashPayConfig.SDK_OWED_RESCAN_ARMED) } answers { owedRescanArmed }
        coEvery { config.set(DashPayConfig.SDK_OWED_RESCAN_ARMED, any()) } answers { owedRescanArmed = secondArg() }
        coEvery { config.remove(DashPayConfig.SDK_OWED_RESCAN_ARMED) } answers { owedRescanArmed = null }
        coEvery { config.get(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING) } answers { poolHolesRescanPending }
        coEvery {
            config.set(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING, any())
        } answers { poolHolesRescanPending = secondArg() }
        coEvery {
            config.remove(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING)
        } answers { poolHolesRescanPending = null }
        coEvery { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) } returns Unit
        coEvery { config.remove(DashPayConfig.DASHPAY_BACKFILL_COMPLETED_THROUGH) } returns Unit
        coEvery { config.remove(DashPayConfig.DASHPAY_BACKFILL_CONTACT_FINGERPRINT) } returns Unit
        coEvery { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERAGE_OBSERVED) } returns Unit
        return config to { recorded }
    }

    // -- Step 4c: address-pool hole backfill --------------------------------

    private fun holes(filled: Int) = AddressPoolBackfillResult(
        inserted = filled, holesFilled = filled, poolsRefused = 0
    )

    @Test
    fun backfill_fillingHoles_owesTheRescanOnlyAfterTheWalletReloads() = runBlocking {
        // Field case, 2026-10-10: the widened window was never persisted, so
        // a reloaded pool lacked internal index 637 and missed change iOS
        // sent there. The backfill writes the rows, but they reach the engine
        // only on its next load: a rescan in this process would scan the
        // same holed pool.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { holes(85) }
        binder(sdk, config = config, processToken = "first", scope = this).bindIfEnabled(unlock)

        assertEquals(1, sdk.backfillCalls)
        assertEquals("first", poolHolesRescanPending)
        assertEquals("no rescan against the pool still loaded without the rows", 0, sdk.armRescanCalls)
        assertNull(owedRescan)

        // Another pass in the SAME process finds the rows in place but the
        // engine still holds the holed pool: still no rescan.
        sdk.onBackfill = { holes(0) }
        binder(sdk, config = config, processToken = "first", scope = this).bindIfEnabled(unlock)
        assertEquals(0, sdk.armRescanCalls)
        assertEquals("first", poolHolesRescanPending)

        // The next process loads the healed pool: now the rewind to birth is
        // owed and armed, once.
        binder(sdk, config = config, processToken = "second", scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertNull(poolHolesRescanPending)
        assertNull("the armed rewind persisted, so the debt is paid", owedRescan)

        binder(sdk, config = config, processToken = "third", scope = this).bindIfEnabled(unlock)
        assertEquals("paid once", 1, sdk.armRescanCalls)
    }

    @Test
    fun backfill_holesFoundAgainAfterAReload_keepsTheRescanWaiting() = runBlocking {
        // A pool that is still missing rows in the next process (the inserts
        // failed to land) must not be rescanned yet: the rescan would miss
        // the same payments again and then be considered paid.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { holes(85) }
        binder(sdk, config = config, processToken = "first", scope = this).bindIfEnabled(unlock)
        binder(sdk, config = config, processToken = "second", scope = this).bindIfEnabled(unlock)

        assertEquals(0, sdk.armRescanCalls)
        assertEquals("second", poolHolesRescanPending)
    }

    @Test
    fun backfill_widenedTailOnly_owesNoRescan() = runBlocking {
        // Rows above the highest stored index are the window the engine
        // derived in memory this session; persisting them recovers nothing.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { AddressPoolBackfillResult(inserted = 970, holesFilled = 0, poolsRefused = 0) }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)

        assertEquals(1, sdk.backfillCalls)
        assertEquals(0, sdk.armRescanCalls)
        assertNull(poolHolesRescanPending)
    }

    @Test
    fun backfill_failure_neverFailsTheBindOrHoldsTheScan() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { throw IllegalStateException("database closed") }
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.widenCalls)
        assertEquals(1, sdk.backfillCalls)
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertNull(poolHolesRescanPending)
    }

    @Test
    fun backfill_runsWhenTheScanGateWidens() = runBlocking {
        // The scan gate can widen before any bind pass; the rows it derives
        // need persisting just the same.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { holes(3) }
        val binder = binder(sdk, config = config, processToken = "first", scope = this)

        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.widenCalls)
        assertEquals(1, sdk.backfillCalls)
        assertEquals("first", poolHolesRescanPending)
        assertEquals(0, sdk.armRescanCalls)
    }

    @Test
    fun backfill_failureAfterTheRowsCommitted_keepsTheRescanOwed() = runBlocking {
        // Review finding: the token used to be written only after the rows
        // were committed. A failure in between left the holes filled with no
        // rescan owed, and a filled hole can never be found again.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { holes(85) }
        sdk.afterCommit = { throw IllegalStateException("process died after the commit") }
        binder(sdk, config = config, processToken = "first", scope = this).bindIfEnabled(unlock)
        assertEquals("owed before the rows were written", "first", poolHolesRescanPending)

        // The next process finds no holes left, and still pays the rescan.
        sdk.afterCommit = {}
        sdk.onBackfill = { holes(0) }
        binder(sdk, config = config, processToken = "second", scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertNull(poolHolesRescanPending)
    }

    @Test
    fun backfill_obligationCannotBeRecorded_leavesTheHolesUnfilled() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        coEvery { config.set(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING, any()) } throws
            java.io.IOException("datastore write failed")
        var committed = false
        sdk.afterCommit = { committed = true }
        sdk.onBackfill = { holes(85) }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)

        assertFalse("no hole is filled without its rescan owed", committed)
        assertNull(poolHolesRescanPending)
        assertEquals(0, sdk.armRescanCalls)
    }

    @Test
    fun backfill_walletRecreation_dropsTheOldWalletsRescanToken() = runBlocking {
        // Review finding: the token outlived a wallet re-creation in the same
        // process, and the next process rewound the fresh wallet to birth a
        // second time.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { holes(85) }
        val binder = binder(sdk, config = config, processToken = "first", scope = this)
        binder.bindIfEnabled(unlock)
        assertEquals("first", poolHolesRescanPending)

        binder.resetForWalletRecreation()
        assertNull(poolHolesRescanPending)

        sdk.onBackfill = { holes(0) }
        binder(sdk, config = config, processToken = "second", scope = this).bindIfEnabled(unlock)
        assertEquals(0, sdk.armRescanCalls)
    }

    /** Polls until [condition] holds; the backfill retry runs on the binder's scope. */
    private suspend fun awaitUntil(condition: () -> Boolean) {
        kotlinx.coroutines.withTimeout(5_000) { while (!condition()) delay(1) }
    }

    private fun pending(pools: Int) = AddressPoolBackfillResult(
        inserted = 0, holesFilled = 0, poolsRefused = 0, poolsPending = pools
    )

    @Test
    fun backfill_poolsNotStoredYet_retriesInThisProcessUntilTheyAre() = runBlocking {
        // A wallet created in this process: right after the widening, the SDK
        // has not yet written its accounts' initial rows, so the backfill has
        // nothing to extend. Without a retry the window stays unpersisted
        // until the next launch finds it as holes and owes a needless rescan.
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val passes = ArrayDeque(listOf(pending(6), pending(2)))
        sdk.onBackfill = {
            passes.removeFirstOrNull() ?: AddressPoolBackfillResult(inserted = 1170, holesFilled = 0, poolsRefused = 0)
        }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)

        awaitUntil { sdk.backfillCalls == 3 }
        delay(20)
        assertEquals("stops once every pool is stored", 3, sdk.backfillCalls)
        assertEquals("rows the engine already holds owe no rescan", 0, sdk.armRescanCalls)
        assertNull(poolHolesRescanPending)
    }

    @Test
    fun backfill_poolsNeverStored_retriesAreBounded() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { pending(6) }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)

        val bound = 1 + SdkWalletBinder.ADDRESS_POOL_BACKFILL_RETRY_ATTEMPTS
        awaitUntil { sdk.backfillCalls == bound }
        delay(20)
        assertEquals(bound, sdk.backfillCalls)
    }

    @Test
    fun backfill_retry_stopsWhenTheWalletIsRecreated() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        sdk.onBackfill = { pending(6) }
        val binder = binder(sdk, config = config, backfillRetryDelayMs = 50L, scope = this)
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.backfillCalls)

        binder.resetForWalletRecreation()
        delay(200)
        assertEquals("the retry found the wallet no longer widened and stopped", 1, sdk.backfillCalls)
    }

    @Test
    fun bind_widensAddressWindowsEveryBind_andHealsOnce() = runBlocking {
        val sdk = readySdk()
        val (config, recordedVersion) = healConfig()
        val binder = binder(sdk, config = config, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.widenCalls)
        // The heal is retroactive on its own: the SPV watermark rewind is
        // armed directly (identity-less wallets never run the DashPay gate).
        assertEquals(1, sdk.armRescanCalls)
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
        // Coverage invalidated so the backfill gate's next consult rewinds
        // and re-matches history against the widened script set.
        coVerify(exactly = 1) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }
        coVerify(exactly = 1) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COMPLETED_THROUGH) }
        coVerify(exactly = 1) { config.remove(DashPayConfig.DASHPAY_BACKFILL_CONTACT_FINGERPRINT) }
        coVerify(exactly = 1) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERAGE_OBSERVED) }

        // The recorded version latches the HEAL across launches — a fresh
        // binder (same config store) must not arm a second rewind — but the
        // widening itself runs again: the Rust side keeps the gap limit in
        // memory only, so the next process is back at 30/100 without it
        // (plan §39.10, the kill-test fund loss).
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(2, sdk.widenCalls)
        assertEquals(1, sdk.armRescanCalls)
        coVerify(exactly = 1) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }
    }

    @Test
    fun bind_failedWiden_recordsNothing_retriesNextPass() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, recordedVersion) = healConfig()
        val binder = binder(sdk, config = config, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.widenCalls)
        // Nothing recorded, coverage untouched — a rewind without widened
        // windows would burn a full re-scan for nothing.
        assertNull(recordedVersion())
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COMPLETED_THROUGH) }
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_CONTACT_FINGERPRINT) }
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERAGE_OBSERVED) }

        // Retried on the next LAUNCH (the in-process `completed` latch
        // skips re-binding until then — a fresh binder models the restart);
        // succeeds and records the version this time.
        sdk.onWiden = { true }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(2, sdk.widenCalls)
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
        // The heal's own rewind to birth pays the debt the failure recorded.
        assertEquals(1, sdk.armRescanCalls)
        assertNull(owedRescan)
    }

    /**
     * THE KILL-TEST CASE (plan §39.10): an install that healed long ago
     * restarts mid-scan, or re-creates its SDK wallet. The heal must not
     * re-run, but the windows must be re-applied — before this change the
     * resumed scan ran at the Rust defaults and lost funds.
     */
    @Test
    fun bind_alreadyHealed_stillWidensTheWindows_butNeverRearmsTheHeal() = runBlocking {
        val sdk = readySdk()
        val (config, recordedVersion) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)

        binder.bindIfEnabled(unlock)

        assertEquals(1, sdk.widenCalls)
        assertEquals(0, sdk.armRescanCalls)
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }
        coVerify(exactly = 0) { config.set(DashPayConfig.SDK_GAP_WIDENED_VERSION, any()) }
    }

    /**
     * Review, 2026-09-27 (CodeRabbit): on a wallet that healed long ago, a
     * failed widening let that session scan at the default windows, and the
     * next launch's successful widening skipped the heal — nothing ever
     * re-scanned the blocks that session covered. The failure now leaves a
     * persisted debt that the next successful widening pays by arming the
     * rescan, exactly once.
     */
    @Test
    fun bind_alreadyHealed_failedWiden_owesARescan_paidByTheNextSuccessfulWiden() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, recordedVersion) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)

        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.widenCalls)
        assertEquals("nothing to arm while the windows are still narrow", 0, sdk.armRescanCalls)
        assertEquals(true, owedRescan)

        // Next launch: the widening succeeds and the debt is paid.
        sdk.onWiden = { true }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertNull(owedRescan)
        // The heal itself is not re-run: version and coverage untouched.
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }

        // Paid once: a third launch arms nothing.
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
    }

    @Test
    fun bind_alreadyHealed_owedRescanArmFails_keepsTheDebtForTheNextLaunch() = runBlocking {
        val sdk = readySdk()
        sdk.onArmRescan = { _, _ -> false }
        owedRescan = true
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)

        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertEquals("a failed arm must not clear the debt", true, owedRescan)

        sdk.onArmRescan = { _, _ -> true }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(2, sdk.armRescanCalls)
        assertNull(owedRescan)
    }

    /**
     * Review, 2026-09-29: a failed widening whose rescan debt cannot be
     * persisted leaves nothing durable. The scan must not advance at the
     * default windows: the scan gate holds the SPV start until a retry either
     * widens the windows or records the debt.
     */
    /**
     * Review, 2026-10-01: a backup-recovered wallet's reset runs in the
     * blockchain service's onCreate, before any bind, so it cannot arm the
     * SDK rescan directly. It owes it durably; the next bind's successful
     * widening pays it and only then clears it.
     */
    @Test
    fun recoveryReset_owesTheRescanToTheNextBind_beforeAnyWidening() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)

        assertTrue(binder.oweSpvRescanForReset())
        assertEquals(true, owedRecoveryRescan)
        assertNull("the widening owes nothing", owedRescan)
        assertEquals("nothing bound yet: paid by the bind or the scan gate", 0, sdk.armRescanCalls)

        binder.bindIfEnabled(unlock)
        assertEquals("the bind paid the debt", 1, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertNull(owedRescan)
    }

    @Test
    fun recoveryReset_keepsTheDebt_whenTheBindsArmFails() = runBlocking {
        val sdk = readySdk()
        sdk.onArmRescan = { _, _ -> false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)

        assertTrue(binder.oweSpvRescanForReset())
        binder.bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertEquals("a failed arm keeps the debt for the next bind", true, owedRecoveryRescan)
        assertFalse("and holds the scan", binder.ensureScanMayAdvance(walletId))
    }

    @Test
    fun recoveryReset_paysAtOnce_whenThisProcessAlreadyWidenedTheBoundWallet() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)
        assertEquals("no debt, no arm", 0, sdk.armRescanCalls)

        assertTrue(binder.oweSpvRescanForReset())
        assertEquals(1, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertNull(owedRescan)
    }

    /**
     * Review, 2026-10-02: the application's background bind can complete and
     * widen before the blockchain service performs the recovery reset. When
     * the immediate arm then fails, the reset must not report success, and
     * the latched bind and the scan gate must still repay the debt before the
     * scan resumes from the old watermark.
     */
    @Test
    fun recoveryReset_afterACompletedBind_failedImmediateArm_holdsTheScanUntilRepaid() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)
        assertTrue("the bind widened", binder.ensureScanMayAdvance(walletId))
        assertEquals(0, sdk.armRescanCalls)

        sdk.onArmRescan = { _, _ -> false }
        assertFalse("a failed immediate arm keeps the reset pending", binder.oweSpvRescanForReset())
        assertEquals(1, sdk.armRescanCalls)
        assertEquals(true, owedRecoveryRescan)

        assertFalse("the scan may not resume from the old watermark", binder.ensureScanMayAdvance(walletId))
        assertEquals(2, sdk.armRescanCalls)
        binder.bindIfEnabled(unlock)
        assertEquals("the latched bind retried the arm", 3, sdk.armRescanCalls)
        assertEquals(true, owedRecoveryRescan)

        // The arm recovers: the next resume repays the debt and may advance.
        sdk.onArmRescan = { _, _ -> true }
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(4, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertNull("wide windows: nothing owed to a later widening", owedRescan)
        assertTrue("paid once, open after", binder.ensureScanMayAdvance(walletId))
        assertEquals(4, sdk.armRescanCalls)
    }

    @Test
    fun recoveryReset_afterACompletedBind_failedImmediateArm_latchedBindRepays() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)

        sdk.onArmRescan = { _, _ -> false }
        assertFalse(binder.oweSpvRescanForReset())

        sdk.onArmRescan = { _, _ -> true }
        binder.bindIfEnabled(unlock)
        assertEquals("the completed fast path repaid", 2, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("nothing left to repay", 2, sdk.armRescanCalls)
    }

    /** A failed widening's best-effort debt alone still lets the scan advance at narrow windows, unarmed. */
    @Test
    fun scanGate_atNarrowWindowsWithOnlyTheWideningDebt_advancesWithoutArming() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)
        assertEquals(true, owedRescan)

        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("left to the next successful widening", 0, sdk.armRescanCalls)
        assertEquals(true, owedRescan)
    }

    /**
     * Review, 2026-10-02 (second pass): a recovery reset's rewind is
     * mandatory. When the widening failed, recording the shared widening
     * debt let the scan resume from the old watermark with no rewind armed.
     * The gate now arms it at the default windows before the scan may
     * advance, and keeps the widening's debt for a later, wider rescan.
     */
    @Test
    fun scanGate_atNarrowWindowsWithRecoveryDebt_armsBeforeAdvancing_andKeepsTheWideningDebt() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.oweSpvRescanForReset())
        assertEquals(0, sdk.armRescanCalls)

        // The first scan start comes before any bind: the gate's own
        // widening fails, and it arms the rewind before letting the scan go.
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("armed before advancing", 1, sdk.armRescanCalls)
        assertNull("the mandatory rewind is paid", owedRecoveryRescan)
        assertEquals("a wider rescan is still owed", true, owedRescan)
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("paid once", 1, sdk.armRescanCalls)
    }

    @Test
    fun bind_failedWidening_armsTheRecoveryRewindAtTheDefaultWindows() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.oweSpvRescanForReset())

        binder.bindIfEnabled(unlock)
        assertEquals("the bind's widening step armed it", 1, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertEquals(true, owedRescan)
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.armRescanCalls)
    }

    @Test
    fun scanGate_atNarrowWindowsWithRecoveryDebt_holds_whenTheArmFails() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        sdk.onArmRescan = { _, _ -> false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)
        assertTrue(binder.oweSpvRescanForReset())

        assertFalse("held: the recovery rewind is not armed", binder.ensureScanMayAdvance(walletId))
        assertEquals(true, owedRecoveryRescan)
        binder.bindIfEnabled(unlock)
        assertEquals(true, owedRecoveryRescan)
        assertFalse(binder.ensureScanMayAdvance(walletId))

        sdk.onArmRescan = { _, _ -> true }
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertNull(owedRecoveryRescan)
        assertEquals(true, owedRescan)
    }

    @Test
    fun recoveryRewindAtNarrowWindows_laterSuccessfulWidening_stillRescans() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.oweSpvRescanForReset())
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("the recovery rewind, at the default windows", 1, sdk.armRescanCalls)
        assertEquals(true, owedRescan)

        // Next launch: the widening succeeds, and the widening's debt arms
        // a second rewind with the wider script set.
        sdk.onWiden = { true }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(2, sdk.armRescanCalls)
        assertNull(owedRescan)
        assertNull(owedRecoveryRescan)
    }

    @Test
    fun recoveryReset_reportsFailure_whenTheDebtCannotBeRecorded() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        coEvery {
            config.set(DashPayConfig.SDK_RECOVERY_RESCAN_OWED, any())
        } throws IllegalStateException("datastore write failed")
        val binder = binder(sdk, config = config, scope = this)

        assertFalse(binder.oweSpvRescanForReset())
        assertEquals(0, sdk.armRescanCalls)
    }

    @Test
    fun scanGate_holdsTheScan_whenAFailedWideningsDebtCannotBeRecorded() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        var debtWritesFail = true
        coEvery { config.set(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED, any()) } answers {
            if (debtWritesFail) throw IllegalStateException("datastore write failed")
            owedRescan = secondArg()
        }
        val binder = binder(sdk, config = config, scope = this)

        binder.bindIfEnabled(unlock)
        assertNull("the debt was not recorded", owedRescan)

        assertFalse("held: narrow windows and no durable debt", binder.ensureScanMayAdvance(walletId))
        assertEquals("the gate retried the widening", 2, sdk.widenCalls)

        // The store recovers: the retry records the debt and the scan may advance.
        debtWritesFail = false
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(true, owedRescan)
        assertTrue("stays open", binder.ensureScanMayAdvance(walletId))
    }

    @Test
    fun scanGate_opens_whenTheWideningRetrySucceeds() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        coEvery {
            config.set(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED, any())
        } throws IllegalStateException("datastore write failed")
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)

        sdk.onWiden = { true }
        assertTrue("wide windows: nothing can be missed, no debt needed", binder.ensureScanMayAdvance(walletId))
    }

    @Test
    fun scanGate_isOpen_whenTheDebtWasRecorded() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        binder.bindIfEnabled(unlock)
        assertEquals(true, owedRescan)

        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("no retry needed", 1, sdk.widenCalls)
    }

    /**
     * Review, 2026-09-29: a start that comes before any bind pass in this
     * process (a shield's ensureSpvRunning, say) must not scan at the default
     * windows. The gate widens the loaded wallet itself; widening needs no seed.
     */
    @Test
    fun scanGate_widensTheWindowsItself_beforeAnyBindPass() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)

        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("the gate widened", 1, sdk.widenCalls)
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals("once per process", 1, sdk.widenCalls)
    }

    /**
     * Review, 2026-09-29: a start that arrives while a bind pass is still
     * widening waits for that outcome, instead of passing an open gate and
     * scanning before the widening lands.
     */
    @Test
    fun scanGate_waitsForAWideningInProgress() = runBlocking {
        val sdk = readySdk()
        val wideningGate = CompletableDeferred<Unit>()
        var wideningEntered = false
        sdk.onWiden = {
            wideningEntered = true
            wideningGate.await()
            true
        }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)

        val bind = launch { binder.bindIfEnabled(unlock) }
        withTimeout(5_000) { while (!wideningEntered) delay(10) }

        val gate = async { binder.ensureScanMayAdvance(walletId) }
        delay(100)
        assertFalse("the gate waits while the bind is widening", gate.isCompleted)

        wideningGate.complete(Unit)
        assertTrue(gate.await())
        assertEquals("it used the bind's widening, not its own", 1, sdk.widenCalls)
        bind.join()
    }

    /** A re-created SDK wallet is back at the default windows: the gate widens it again. */
    @Test
    fun scanGate_widensAgainAfterWalletRecreation() = runBlocking {
        val sdk = readySdk()
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.ensureScanMayAdvance(walletId))

        binder.resetForWalletRecreation()

        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(2, sdk.widenCalls)
    }

    @Test
    fun bind_widenThrows_alsoOwesARescan() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { throw IllegalStateException("ffi failure") }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)

        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(true, owedRescan)
    }

    @Test
    fun bind_failedRescanArm_recordsNothing_retriesNextLaunch() = runBlocking {
        // Widening alone is not the heal: without the watermark rewind the
        // wider windows are only prospective. A failed arm must leave the
        // version unrecorded so the next launch retries the whole step.
        val sdk = readySdk()
        sdk.onArmRescan = { _, _ -> false }
        val (config, recordedVersion) = healConfig()
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)

        assertEquals(1, sdk.widenCalls)
        assertEquals(1, sdk.armRescanCalls)
        assertNull(recordedVersion())
        coVerify(exactly = 0) { config.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR) }

        sdk.onArmRescan = { _, _ -> true }
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(2, sdk.armRescanCalls)
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
    }

    // ── Owed rewinds stay owed until the SDK persisted them (review, 2026-10-02) ──

    /**
     * The SDK's arm only rewinds its in-memory checkpoint. A process killed
     * after a successful arm but before the filter loop persisted progress
     * must find the recovery debt still owed and arm again; the debt clears
     * only once the durable watermark shows the rewind.
     */
    @Test
    fun recoveryRewind_armedButNotPersisted_survivesProcessDeath_andIsRearmed() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = 900_000L
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val first = binder(sdk, config = config, scope = this)
        assertTrue(first.oweSpvRescanForReset())

        assertTrue(first.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.armRescanCalls)
        assertEquals("armed, not yet durable: still owed", true, owedRecoveryRescan)
        assertTrue(owedRescanArmed != null)
        // The same process neither re-arms (restarting the replay and the
        // balance-persist hold) nor clears.
        first.bindIfEnabled(unlock)
        assertTrue(first.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.armRescanCalls)
        assertEquals(true, owedRecoveryRescan)

        // Process death before the SDK persisted anything: a new binder over
        // the same store arms again before the scan may advance.
        val second = binder(sdk, config = config, scope = this)
        assertTrue(second.ensureScanMayAdvance(walletId))
        assertEquals("re-armed after the death", 2, sdk.armRescanCalls)
        assertEquals(true, owedRecoveryRescan)

        // The filter loop consumes the rewind and persists replay progress
        // below the old watermark; another death after that resumes the
        // replay from there, so the next start clears the debt without arming.
        sdk.durableHeight = 5_000L
        val third = binder(sdk, config = config, scope = this)
        assertTrue(third.ensureScanMayAdvance(walletId))
        assertEquals(2, sdk.armRescanCalls)
        assertNull(owedRecoveryRescan)
        assertNull(owedRescanArmed)
        assertTrue(binder(sdk, config = config, scope = this).ensureScanMayAdvance(walletId))
        assertEquals("paid", 2, sdk.armRescanCalls)
        coroutineContext.cancelChildren()
    }

    /**
     * Settings → Rescan Blockchain (review, PR #1617): the reset owes the
     * rewind instead of only arming it in memory, so an engine stop or a
     * process death before the SDK persists it cannot lose the replay that
     * the cleared rescan databases need. Both the immediate arm and the
     * re-arm after the death start from the creation date the user picked.
     */
    @Test
    fun blockchainRescan_armedAtThePickedDate_survivesDeathBeforeItPersists() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = 900_000L
        val armedBirthTimes = mutableListOf<Long?>()
        sdk.onArmRescan = { _, birthTimeSecs -> armedBirthTimes += birthTimeSecs; true }
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        fun start() = binder(
            sdk,
            config = config,
            walletData = walletDataWithKeyTime(sentinelSecs),
            serviceConfig = blockchainServiceConfig(chosenDateSecs),
            scope = this
        )
        val first = start()
        first.bindIfEnabled(unlock)
        assertTrue("the bind widened", first.ensureScanMayAdvance(walletId))
        assertEquals(0, sdk.armRescanCalls)

        assertTrue(first.oweSpvRescanForReset())
        assertEquals("widened in this process: armed at once", listOf<Long?>(chosenDateSecs), armedBirthTimes)
        assertEquals("armed, not yet durable: still owed", true, owedRecoveryRescan)
        assertTrue(first.ensureScanMayAdvance(walletId))
        assertEquals("the same process does not restart the replay", 1, sdk.armRescanCalls)

        // The service stops and the process dies before the filter loop
        // persisted the rewind: the next start arms it again before scanning.
        val second = start()
        assertTrue(second.ensureScanMayAdvance(walletId))
        assertEquals(listOf<Long?>(chosenDateSecs, chosenDateSecs), armedBirthTimes)
        assertEquals(true, owedRecoveryRescan)
        coroutineContext.cancelChildren()
    }

    /** The heal's own rewind is owed the same way: its recorded version must not strand it. */
    @Test
    fun healRewind_armedButNotPersisted_isRearmedAfterDeath_andClearsOnceTheWatchSeesItDurable() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = 900_000L
        val (config, recordedVersion) = healConfig()

        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals(1, sdk.armRescanCalls)
        assertEquals(SdkWalletBinder.GAP_WIDEN_HEAL_VERSION, recordedVersion())
        assertEquals("the heal's rewind is owed until durable", true, owedRescan)

        // Death before persistence: the healed version suppresses the heal,
        // but the debt still re-arms the rewind.
        val second = binder(sdk, config = config, scope = this)
        second.bindIfEnabled(unlock)
        assertEquals(2, sdk.armRescanCalls)
        assertEquals(true, owedRescan)

        // The SDK persists the rewound watermark; this process's watch sees it.
        sdk.durableHeight = 0L
        withTimeout(5_000) { while (owedRescan != null) delay(10) }
        assertNull(owedRescanArmed)
        binder(sdk, config = config, scope = this).bindIfEnabled(unlock)
        assertEquals("paid", 2, sdk.armRescanCalls)
        coroutineContext.cancelChildren()
    }

    /** A widening debt at narrow windows is not paid by a narrow arm, even once that arm is durable. */
    @Test
    fun narrowRecoveryArm_onceDurable_clearsOnlyTheRecoveryDebt() = runBlocking {
        val sdk = readySdk()
        sdk.onWiden = { false }
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = 900_000L
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.oweSpvRescanForReset())
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.armRescanCalls)

        sdk.durableHeight = 40_000L
        withTimeout(5_000) { while (owedRecoveryRescan != null) delay(10) }
        assertEquals("a wider rescan is still owed", true, owedRescan)
        coroutineContext.cancelChildren()
    }

    /** A new recovery reset after an arm discards that arm: the rewind must follow the reset. */
    @Test
    fun recoveryReset_afterAnUnconfirmedArm_armsAgain() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = 900_000L
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val binder = binder(sdk, config = config, scope = this)
        assertTrue(binder.oweSpvRescanForReset())
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(1, sdk.armRescanCalls)

        assertTrue(binder.oweSpvRescanForReset())
        assertTrue(binder.ensureScanMayAdvance(walletId))
        assertEquals(2, sdk.armRescanCalls)
        coroutineContext.cancelChildren()
    }

    /**
     * Only durable confirmation clears the recovery debt (review, PR #1576):
     * arms that never confirm keep it owed, every start arms it again (so the
     * scan never advances unarmed), and past the threshold each process
     * reports it once instead of giving it up.
     */
    @Test
    fun owedRewind_thatNeverConfirms_staysOwedReArmedAndReportedPastTheThreshold() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = null
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        val reports = mutableListOf<Throwable>()
        // No post-arm watch during the test: each start is one process, and
        // its settle check at the gate is what is under test.
        fun start() = binder(
            sdk,
            config = config,
            owedRescanWatchIntervalMs = 60_000L,
            reportNonFatal = { reports += it },
            scope = this
        )
        assertTrue(start().oweSpvRescanForReset())

        repeat(SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT) {
            assertTrue(start().ensureScanMayAdvance(walletId))
            assertEquals(true, owedRecoveryRescan)
        }
        assertEquals(SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT, sdk.armRescanCalls)
        assertTrue("not reported up to the threshold", reports.isEmpty())

        // The next start: still owed, armed again, reported once.
        val pastThreshold = start()
        assertTrue(pastThreshold.ensureScanMayAdvance(walletId))
        assertEquals("re-armed, not given up", SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT + 1, sdk.armRescanCalls)
        assertEquals(true, owedRecoveryRescan)
        assertEquals(
            SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT + 1,
            requireNotNull(ArmedOwedRescan.decode(owedRescanArmed)).arms
        )
        assertEquals(1, reports.size)
        assertTrue(reports.single() is UnconfirmedOwedRescanException)

        // Same process: no second arm, no second report.
        assertTrue(pastThreshold.ensureScanMayAdvance(walletId))
        assertEquals(SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT + 1, sdk.armRescanCalls)
        assertEquals(1, reports.size)

        // A later process reports again, and the debt is still owed.
        assertTrue(start().ensureScanMayAdvance(walletId))
        assertEquals(SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT + 2, sdk.armRescanCalls)
        assertEquals(2, reports.size)
        assertEquals(true, owedRecoveryRescan)

        // Durable confirmation is what finally clears it, without another arm.
        sdk.durableHeight = 0L
        assertTrue(start().ensureScanMayAdvance(walletId))
        assertNull(owedRecoveryRescan)
        assertNull(owedRescanArmed)
        assertEquals(SdkWalletBinder.OWED_RESCAN_ARMS_BEFORE_REPORT + 2, sdk.armRescanCalls)
        coroutineContext.cancelChildren()
    }

    /** A failed arm holds the scan: an owed debt never advances unarmed. */
    @Test
    fun owedRewind_whoseArmFails_holdsTheScanAndStaysOwed() = runBlocking {
        val sdk = readySdk()
        sdk.persistsRewindOnArm = false
        sdk.durableHeight = null
        val (config, _) = healConfig(recordedVersion = SdkWalletBinder.GAP_WIDEN_HEAL_VERSION)
        assertTrue(binder(sdk, config = config, scope = this).oweSpvRescanForReset())
        sdk.onArmRescan = { _, _ -> false }

        assertFalse(binder(sdk, config = config, scope = this).ensureScanMayAdvance(walletId))
        assertEquals(true, owedRecoveryRescan)
        coroutineContext.cancelChildren()
    }

    @Test
    fun saturatingIncrement_neverWraps() {
        assertEquals(1, SdkWalletBinder.saturatingIncrement(0))
        assertEquals(Int.MAX_VALUE, SdkWalletBinder.saturatingIncrement(Int.MAX_VALUE - 1))
        assertEquals(Int.MAX_VALUE, SdkWalletBinder.saturatingIncrement(Int.MAX_VALUE))
    }

    @Test
    fun armedOwedRescan_roundTripsAndRejectsMalformedRecords() {
        val armed = ArmedOwedRescan(walletId, preArmHeight = 900L, targetHeight = null, wide = true, arms = 3)
        assertEquals(armed, ArmedOwedRescan.decode(armed.encode()))
        assertNull(ArmedOwedRescan.decode(null))
        assertNull(ArmedOwedRescan.decode("garbage"))
        assertNull(ArmedOwedRescan.decode("|1|2|true|1"))
        assertTrue(armed.isConfirmedBy(899L))
        assertFalse("a climb past the pre-arm height is not proof", armed.isConfirmedBy(901L))
        assertFalse(armed.isConfirmedBy(900L))
        assertTrue(armed.copy(targetHeight = 100L).isConfirmedBy(100L))
    }

    // ── Bounded identity-discovery retry (restore safety net) ────────────

    @Test
    fun discoveryRetry_inertBeforeAnyBind() = runBlocking {
        // No bind pass has handed the seed to the SDK — the signer cannot be
        // attached, so the retry must not touch the SDK at all.
        val sdk = FakeSdkService()
        val binder = binder(sdk, scope = this)

        binder.maybeRetryIdentityDiscovery()

        assertEquals(0, sdk.totalCalls)
    }

    @Test
    fun discoveryRetry_recoversARegistrationTimeFailure() = runBlocking {
        // The field restore: registration-time discovery failed (signer not
        // attached), the bind pass's own scan found nothing and LATCHED, and
        // nothing ever retried — 44 minutes of no contact sync. The bounded
        // retry must re-run the scan on later platform-sync passes and stop
        // once the identity attaches.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var attachAfterCalls = Int.MAX_VALUE // signer gap: scans find nothing yet
        sdk.managed = { _, _ -> sdk.discoverCalls >= attachAfterCalls }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)
        val callsAfterBind = sdk.discoverCalls
        assertEquals(1, callsAfterBind) // the bind pass's own (failed) scan

        // Retry 1 fires immediately; the identity is still not found.
        binder.maybeRetryIdentityDiscovery()
        assertEquals(callsAfterBind + 1, sdk.discoverCalls)

        // Inside the backoff window: no new scan.
        binder.maybeRetryIdentityDiscovery()
        assertEquals(callsAfterBind + 1, sdk.discoverCalls)

        // Window elapsed AND the signer gap has healed: the next scan attaches
        // and the keys are healed like the bind pass would.
        clock += SdkWalletBinder.DISCOVERY_RETRY_BASE_DELAY_MS
        attachAfterCalls = sdk.discoverCalls + 1
        binder.maybeRetryIdentityDiscovery()
        assertEquals(callsAfterBind + 2, sdk.discoverCalls)
        assertEquals(1, sdk.healCalls)

        // Settled: no further scans, ever.
        clock += 60 * 60_000L
        binder.maybeRetryIdentityDiscovery()
        assertEquals(callsAfterBind + 2, sdk.discoverCalls)
    }

    @Test
    fun discoveryRetry_boundedAndStopsAfterMaxAttempts() = runBlocking {
        // A genuinely-absent identity (deterministic scan miss) must stop
        // costing Platform queries: the attempt cap is the permanent stop.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)
        val callsAfterBind = sdk.discoverCalls

        repeat(SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS + 3) {
            binder.maybeRetryIdentityDiscovery()
            clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        }

        assertEquals(
            callsAfterBind + SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS,
            sdk.discoverCalls
        )
    }

    @Test
    fun discoveryRetry_throwingScanCountsAsAnAttemptAndRetries() = runBlocking {
        // A thrown scan (SDK restarting, network) is contained, counts toward
        // the bound, and the next window retries.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)
        val callsAfterBind = sdk.discoverCalls

        sdk.onDiscover = { _, _ -> error("SDK wallet not loaded") }
        binder.maybeRetryIdentityDiscovery() // attempt 1: throws, contained
        assertEquals(callsAfterBind + 1, sdk.discoverCalls)

        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        binder.maybeRetryIdentityDiscovery() // attempt 2 still fires
        assertEquals(callsAfterBind + 2, sdk.discoverCalls)
    }

    // ── One more scan for a write only the SDK can make ──────────────────

    /** Binds, then lets the bounded retry use up every attempt without finding the identity. */
    private suspend fun exhaustDiscoveryRetry(binder: SdkWalletBinder, advance: (Long) -> Unit) {
        binder.bindIfEnabled(unlock)
        repeat(SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS) {
            binder.maybeRetryIdentityDiscovery()
            advance(SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS)
        }
    }

    @Test
    fun exhaustedDiscoveryRetry_scansOnceMore_whenARefusedSdkOnlyWriteAsks() = runBlocking {
        // An outage longer than the retry's backoff: the retry gave up, and nothing else in the
        // process looks for the identity again. A write with no legacy writer to fall back on
        // would then be refused until the app restarts.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        exhaustDiscoveryRetry(binder) { clock += it }
        val exhausted = sdk.discoverCalls

        // Exhausted: sync passes no longer scan, however long they wait.
        clock += 60 * 60_000L
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted, sdk.discoverCalls)

        // The refused write asks: the next sync pass scans again.
        assertTrue(binder.rearmIdentityDiscovery())
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted + 1, sdk.discoverCalls)

        // One scan, not a new cycle of eight.
        clock += 60 * 60_000L
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted + 1, sdk.discoverCalls)
    }

    @Test
    fun aReArmedScan_attachesTheIdentity_onceTheOutageIsOver() = runBlocking {
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var reachable = false
        sdk.managed = { _, _ -> reachable && sdk.discoverCalls > SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS + 1 }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        exhaustDiscoveryRetry(binder) { clock += it }

        reachable = true
        assertTrue(binder.rearmIdentityDiscovery())
        assertTrue("the re-armed scan attached the identity", binder.maybeRetryIdentityDiscovery())
        assertEquals(1, sdk.healCalls)

        // Settled: asking again grants nothing.
        assertFalse(binder.rearmIdentityDiscovery())
    }

    @Test
    fun aReArmedScan_stillWaitsForTheBackoffWindow() = runBlocking {
        // A refused write must not turn the bounded retry into a scan per write.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)
        repeat(SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS) { attempt ->
            binder.maybeRetryIdentityDiscovery()
            // the clock stops at the last attempt, inside the window it set
            if (attempt < SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS - 1) {
                clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
            }
        }
        val exhausted = sdk.discoverCalls

        assertTrue(binder.rearmIdentityDiscovery())
        binder.maybeRetryIdentityDiscovery()
        assertEquals("inside the window the last attempt set", exhausted, sdk.discoverCalls)

        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted + 1, sdk.discoverCalls)

        // Again exhausted, and again inside the new window: a second request buys one scan,
        // and only after that window.
        assertTrue(binder.rearmIdentityDiscovery())
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted + 1, sdk.discoverCalls)
    }

    @Test
    fun reArmingDiscovery_changesNothing_whileAttemptsAreLeft() = runBlocking {
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)

        // Before any bind, and with every attempt still ahead.
        assertFalse(binder.rearmIdentityDiscovery())
        binder.bindIfEnabled(unlock)
        assertFalse(binder.rearmIdentityDiscovery())

        // The bound is unchanged: eight attempts, then none.
        val callsAfterBind = sdk.discoverCalls
        repeat(SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS + 3) { attempt ->
            binder.maybeRetryIdentityDiscovery()
            if (attempt < SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS - 1) assertFalse(binder.rearmIdentityDiscovery())
            clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        }
        assertEquals(callsAfterBind + SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS, sdk.discoverCalls)
    }

    // ── The retry answers for one bound wallet ───────────────────────────

    @Test
    fun aRecreatedSdkWallet_getsItsIdentityLookedForAgain_afterTheOldOneWasSettled() = runBlocking {
        // The retry saw the identity managed and settled. Then the SDK wallet's rows were
        // destroyed and re-created: "managed" was true of the old rows only. Kept, the stale
        // "settled" stopped every later scan, and a write with no legacy writer stayed refused.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> true }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)
        binder.maybeRetryIdentityDiscovery() // managed: settled
        assertFalse(binder.rearmIdentityDiscovery())

        binder.resetForWalletRecreation()
        sdk.managed = { _, _ -> false } // the re-created rows do not hold the identity yet
        binder.bindIfEnabled(unlock)
        val afterRebind = sdk.discoverCalls

        binder.maybeRetryIdentityDiscovery()
        assertEquals("the retry scans for the re-created wallet", afterRebind + 1, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aReplacedWallet_getsTheFullRetryBudget_notWhatTheOldWalletLeft() = runBlocking {
        // Reset Wallet, then a restore of another phrase, in one process. The old wallet used
        // up the retry; the new one must not start exhausted.
        var clock = 0L
        val sdk = FakeSdkService()
        var currentSdkWalletId = "ab".repeat(32)
        sdk.onBind = { _, _ -> currentSdkWalletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        var currentWallet: Wallet? = walletWithFingerprint(1)
        val walletData: WalletData = mockk { every { wallet } answers { currentWallet } }
        val binder = binder(sdk, walletData = walletData, now = { clock }, scope = this)
        exhaustDiscoveryRetry(binder) { clock += it }
        val exhausted = sdk.discoverCalls
        binder.maybeRetryIdentityDiscovery()
        assertEquals(exhausted, sdk.discoverCalls)

        currentWallet = walletWithFingerprint(2)
        currentSdkWalletId = walletId
        binder.bindIfEnabled(unlock) // revalidates: a full bind against the new wallet
        val afterRebind = sdk.discoverCalls

        repeat(SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS + 2) {
            binder.maybeRetryIdentityDiscovery()
            clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        }
        assertEquals(afterRebind + SdkWalletBinder.DISCOVERY_RETRY_MAX_ATTEMPTS, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aReloadedWalletManager_startsTheRetryOver() = runBlocking {
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        exhaustDiscoveryRetry(binder) { clock += it }

        binder.resetForRuntimeReload()
        binder.bindIfEnabled(unlock)
        val afterRebind = sdk.discoverCalls

        binder.maybeRetryIdentityDiscovery()
        assertEquals(afterRebind + 1, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    // ── The retry and the bind latch, the lock, and a request made under it ──

    @Test
    fun aRetryThatAttachesTheIdentity_butCannotStoreItsKeys_leavesTheNextBindToHealThem() = runBlocking {
        // The bind's own scan missed and latched. A later retry attaches the identity while the
        // device is locked: its keys cannot be stored. A latched bind pass heals nothing, so the
        // identity was managed and could sign nothing until the next process start.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var attached = false
        sdk.managed = { _, _ -> attached }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock) // scan misses: latched
        assertEquals(0, sdk.healCalls)

        sdk.onDiscover = { _, _ -> attached = true; emptyList() }
        sdk.onHealKeys = { _, _ ->
            IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 0, watchOnly = 0, failed = 4)
        }
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        assertTrue("the retry attached the identity", binder.maybeRetryIdentityDiscovery())
        assertEquals(1, sdk.healCalls)

        // The device is unlocked again: the next bind trigger stores the keys.
        sdk.onHealKeys = { _, _ ->
            IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 4, watchOnly = 0, failed = 0)
        }
        binder.bindIfEnabled(unlock)
        assertEquals("the bind pass ran the heal again", 2, sdk.healCalls)

        // Healed: latched again, a further trigger does nothing.
        binder.bindIfEnabled(unlock)
        assertEquals(2, sdk.healCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aRetryCancelledWhileStoringTheKeys_leavesTheNextBindToHealThem() = runBlocking {
        // Platform sync shuts down while the retry is storing the attached identity's keys. The
        // cancellation skips whatever comes after the heal, so the latch has to be down before it.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var attached = false
        sdk.managed = { _, _ -> attached }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock) // scan misses: latched

        sdk.onDiscover = { _, _ -> attached = true; emptyList() }
        val healing = CompletableDeferred<Unit>()
        sdk.onHealKeys = { _, _ ->
            healing.complete(Unit)
            awaitCancellation()
        }
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        val retry = launch(Dispatchers.Default) { binder.maybeRetryIdentityDiscovery() }
        healing.await()
        retry.cancelAndJoin()
        assertEquals(1, sdk.healCalls)

        sdk.onHealKeys = { _, _ ->
            IdentityKeyHealReport(keysChecked = 4, healthy = 0, repaired = 4, watchOnly = 0, failed = 0)
        }
        binder.bindIfEnabled(unlock)
        assertEquals("the bind pass ran the heal", 2, sdk.healCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aRetryCancelledInItsScan_afterTheIdentityWasAttached_leavesTheNextBindToHealIt() = runBlocking {
        // The scan attached the identity natively and was cancelled before it returned. The
        // next retry pass would see "managed" and stand down without a heal.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var attached = false
        sdk.managed = { _, _ -> attached }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock) // scan misses: latched

        val scanning = CompletableDeferred<Unit>()
        sdk.onDiscover = { _, _ ->
            attached = true
            scanning.complete(Unit)
            awaitCancellation()
        }
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        val retry = launch(Dispatchers.Default) { binder.maybeRetryIdentityDiscovery() }
        scanning.await()
        retry.cancelAndJoin()
        assertEquals(0, sdk.healCalls)

        binder.bindIfEnabled(unlock)
        assertEquals("the bind pass healed the attached identity", 1, sdk.healCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aRetryWhoseScanFindsNothing_keepsTheBindLatched() = runBlocking {
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock) // scan misses: latched
        val bindsBefore = sdk.bindCalls
        val scansBefore = sdk.discoverCalls

        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        binder.maybeRetryIdentityDiscovery()
        assertEquals(scansBefore + 1, sdk.discoverCalls)

        binder.bindIfEnabled(unlock)
        assertEquals("a miss changes nothing for the bind pass", bindsBefore, sdk.bindCalls)
        assertEquals(scansBefore + 1, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aRetryThatAttachesTheIdentity_andStoresItsKeys_keepsTheBindLatched() = runBlocking {
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        var attached = false
        sdk.managed = { _, _ -> attached }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)

        sdk.onDiscover = { _, _ -> attached = true; emptyList() }
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        assertTrue(binder.maybeRetryIdentityDiscovery())
        assertEquals(1, sdk.healCalls)

        val bindsBefore = sdk.bindCalls
        binder.bindIfEnabled(unlock)
        assertEquals("nothing is left to heal: the latched pass does not run again", 1, sdk.healCalls)
        assertEquals(bindsBefore, sdk.bindCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aReArmRequestMadeWhileTheLockIsHeld_isKeptForTheNextSyncPass() = runBlocking {
        // A publication starts a bind pass and is refused a moment later, so its request for
        // another scan arrives while the lock is taken. Dropped, as it used to be, the same
        // thing happens at every later publication and no scan ever follows.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        exhaustDiscoveryRetry(binder) { clock += it }
        assertTrue(binder.rearmIdentityDiscovery())

        // The re-armed scan is in flight and holds the lock.
        val scanning = CompletableDeferred<Unit>()
        val mayFinish = CompletableDeferred<Unit>()
        sdk.onDiscover = { _, _ ->
            scanning.complete(Unit)
            mayFinish.await()
            emptyList()
        }
        val scan = launch(Dispatchers.Default) { binder.maybeRetryIdentityDiscovery() }
        scanning.await()
        assertFalse("not granted now: the lock is taken", binder.rearmIdentityDiscovery())
        mayFinish.complete(Unit)
        scan.join()
        val scans = sdk.discoverCalls

        // Exhausted again, but the request was kept: the next pass after the window scans.
        sdk.onDiscover = { _, _ -> emptyList() }
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        binder.maybeRetryIdentityDiscovery()
        assertEquals(scans + 1, sdk.discoverCalls)

        // One request, one scan.
        clock += SdkWalletBinder.DISCOVERY_RETRY_MAX_DELAY_MS
        binder.maybeRetryIdentityDiscovery()
        assertEquals(scans + 1, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun anAnswerAboutTheOldWallet_isNotWrittenOverAResetForItsReplacement() = runBlocking {
        // The retry asks whether the bound wallet manages the identity. While that question is
        // out, the wallet's rows are destroyed and the binder is reset for their re-creation.
        // Written after the reset, the old wallet's "managed" would settle the retry for the
        // new rows and stop every later scan and re-arm.
        var clock = 0L
        val sdk = FakeSdkService()
        sdk.onBind = { _, _ -> walletId }
        sdk.managed = { _, _ -> false }
        sdk.onDiscover = { _, _ -> emptyList() }
        val binder = binder(sdk, now = { clock }, scope = this)
        binder.bindIfEnabled(unlock)

        var reset: Job? = null
        sdk.managed = { _, _ ->
            // The reset arrives while the retry's question is out, and gets as long as it needs
            // to finish first if nothing holds it back.
            reset = launch(Dispatchers.Default) { binder.resetForWalletRecreation() }
            runBlocking { withTimeoutOrNull(500) { reset?.join() } }
            true // the old rows did hold the identity
        }
        binder.maybeRetryIdentityDiscovery()
        reset?.join()

        sdk.managed = { _, _ -> false } // the re-created rows do not hold it yet
        binder.bindIfEnabled(unlock)
        val afterRebind = sdk.discoverCalls
        binder.maybeRetryIdentityDiscovery()
        assertEquals("the retry scans for the re-created wallet", afterRebind + 1, sdk.discoverCalls)
        coroutineContext.cancelChildren()
    }

    // ── Binding for a write only the SDK can make ────────────────────────

    @Test
    fun withEveryFlagOff_onlyAnSdkOnlyWriteBindsTheWallet() = runBlocking {
        // A non-store build with every Kotlin-SDK flag turned off: no ordinary trigger binds.
        // The verification-link publication has no other client, so its trigger must.
        val sdk = FakeSdkService(onBind = { _, _ -> walletId })
        val mnemonic = FakeMnemonicProvider { words }
        val binder = binder(sdk, mnemonic, config = dashPayConfig(readsFlag = false), scope = this)

        binder.bindIfEnabled(unlock)
        binder.bindInBackground(unlock).join()
        assertEquals("ordinary triggers stay inert with the flags off", 0, sdk.totalCalls)
        assertEquals(0, mnemonic.calls)

        binder.bindForSdkOnlyWriteInBackground(unlock).join()
        assertEquals(1, sdk.bindCalls)
        assertEquals(1, mnemonic.calls)
        coroutineContext.cancelChildren()
    }

    @Test
    fun anSdkOnlyWrite_stillDoesNotBind_aWalletWithoutAnIdentity_orAnUnsupportedDevice() = runBlocking {
        // Only the flag check is skipped: the other eligibility checks hold.
        val noIdentity = FakeSdkService(onBind = { _, _ -> walletId })
        binder(
            noIdentity,
            identity = identityConfig(identityBase(creationState = IdentityCreationState.NONE, userId = null)),
            config = dashPayConfig(readsFlag = false),
            scope = this
        ).bindForSdkOnlyWriteInBackground(unlock).join()
        assertEquals(0, noIdentity.bindCalls)

        val unsupported = FakeSdkService(onBind = { _, _ -> walletId })
        binder(
            unsupported,
            config = dashPayConfig(readsFlag = false),
            supportsPlatform = false,
            scope = this
        ).bindForSdkOnlyWriteInBackground(unlock).join()
        assertEquals(0, unsupported.bindCalls)
        coroutineContext.cancelChildren()
    }
}
