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
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.util.CrashReporter
import de.schildbach.wallet.util.NativeLogBridge
import org.dash.wallet.common.data.BlockchainServiceConfig
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import android.app.KeyguardManager
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The birth time (Unix SECONDS) to hand [DashSdkService.bindAppWallet],
 * which maps it to the SDK `birthHeight` via [BirthHeightResolver].
 *
 * ## Why the dashj wallet alone is not the answer
 *
 * [org.bitcoinj.wallet.Wallet.getEarliestKeyCreationTime] is NOT a real
 * birth time for a seed restore: `DashWalletFactory.restoreWalletFromSeed`
 * deliberately stamps every restored seed with
 * [Constants.EARLIEST_HD_SEED_CREATION_TIME] ("always the oldest possible
 * time", 2015-03-29) so dashj can never miss history. The wallet birth
 * date the user picks on the restore screen is persisted SEPARATELY, in
 * [BlockchainServiceConfig.getWalletCreationDate] — which is exactly what
 * dashj's own fresh-store checkpointing reads
 * (`BlockchainServiceImpl`: `serviceConfig.getWalletCreationDate() ?:
 * wallet.earliestKeyCreationTime`). Reading only the wallet therefore
 * handed the resolver the 2015 sentinel on EVERY restore, i.e. a full
 * mainnet chain scan no matter which date was chosen.
 *
 * ## Rule: the earliest REAL signal, sentinel as the floor
 *
 * A value only carries information when it is strictly later than the
 * sentinel — [BlockchainServiceConfig.getWalletCreationDate] already
 * nulls the sentinel itself, and the wallet's time is filtered the same
 * way here (the rule [de.schildbach.wallet.ui.more.ToolsViewModel] uses).
 * Of the informative values we take the MINIMUM, not a precedence order:
 * a wallet restored from a protobuf backup carries a genuine key
 * creation time, and a later user-entered date must never be allowed to
 * skip past it. When neither is informative — the "user does not know
 * the date" path — we fall back to the raw wallet time, i.e. the 2015
 * sentinel, which resolves to the earliest possible HD-wallet height.
 * Scanning too early only costs time; scanning too late hides funds.
 */
internal fun sdkWalletBirthTimeSecs(
    configuredCreationDateSecs: Long?,
    walletEarliestKeyCreationTimeSecs: Long?
): Long? {
    val sentinel = Constants.EARLIEST_HD_SEED_CREATION_TIME
    val informative = listOfNotNull(
        configuredCreationDateSecs,
        walletEarliestKeyCreationTimeSecs
    ).filter { it > sentinel }
    return informative.minOrNull() ?: walletEarliestKeyCreationTimeSecs
}

/**
 * The NON-INTERACTIVE wallet-unlock recipe shared by every background
 * binding trigger — originally inlined at
 * [de.schildbach.wallet.service.platform.PlatformSynchronizationService.init],
 * extracted so the shadow-state recovery path
 * ([de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
 * .recoverByRecreatingWallet]) reuses the exact same recipe instead of
 * duplicating it.
 *
 * Recovers the wallet-crypter key the same way the platform sync loops do
 * ([PlatformRepo.getWalletEncryptionKey] — the SecurityGuard-stored
 * password, scrypt-derived, NO user prompt ever). Returns null when no
 * unlock is obtainable right now (wallet not loaded, or the password
 * retrieval failed) — callers treat that as "skip this pass, retry on the
 * next trigger". The [WalletUnlock] trust model holds: this class asserts
 * the user already authorized background platform work by setting up
 * DashPay (the same assertion the pre-extraction call sites made).
 */
@Singleton
class NonInteractiveWalletUnlock @Inject constructor(
    private val walletData: WalletData,
    private val platformRepo: PlatformRepo
) {
    /**
     * The current unlock proof, or null when unavailable. Potentially
     * expensive (scrypt key derivation) — call from a background
     * dispatcher only, and only after cheap eligibility gates have passed
     * (the [SdkWalletBinder.bindInBackground] lazy-provider contract).
     */
    suspend fun unlockOrNull(): WalletUnlock? {
        val wallet = walletData.wallet
        return when {
            wallet == null -> null
            !wallet.isEncrypted -> WalletUnlock.Unencrypted
            else -> platformRepo.getWalletEncryptionKey()?.let { WalletUnlock.EncryptionKey(it) }
        }
    }
}

/**
 * Message fragment of the SDK's mnemonic-resolver failure when a bound
 * wallet has no phrase in the Keystore-backed `WalletStorage`
 * (`DashSdkError… "mnemonic resolver: no mnemonic stored for the supplied
 * wallet_id"`, observed live from [DashSdkService.discoverIdentities]).
 * Hit when an earlier bind pass died between `createWallet` and the
 * phrase persist (locked/dozing Keystore) — message-matched until the SDK
 * exposes a typed resolver error.
 */
internal const val NO_MNEMONIC_STORED_MESSAGE = "no mnemonic stored"

/**
 * Whether [t] (or a cause within a bounded chain walk) is the
 * missing-mnemonic resolver failure — pure, host-testable.
 */
internal fun isMissingMnemonicError(t: Throwable): Boolean {
    var current: Throwable? = t
    repeat(8) {
        val cause = current ?: return false
        if (cause.message?.contains(NO_MNEMONIC_STORED_MESSAGE) == true) return true
        current = cause.cause
    }
    return false
}

/**
 * Whether the binder's bound/latched state belongs to a DIFFERENT app
 * wallet than the one currently loaded — the pure decision behind
 * [SdkWalletBinder]'s per-trigger latch revalidation (the
 * [ShadowResetDecider]-style pure-core + thin-wiring pattern).
 *
 * Live incident (S21, Reset Wallet → restore-from-seed WITHOUT a process
 * restart): the success latch kept the PREVIOUS wallet's SDK binding, so
 * every bound-wallet consumer (L1 shadow parity, shielded runtime, DashPay
 * writes) kept comparing/operating against the OLD deterministic wallet id
 * — an error class no shadow reset can fix (the parity decider hard-reset
 * in vain) and that only a manual app restart used to clear.
 *
 * [latchedFingerprint] is the app-wallet fingerprint captured when the
 * bind pass handed the seed to the SDK; [currentFingerprint] is the
 * fingerprint of the wallet loaded right now. Stale means: the current
 * wallet is fingerprintable AND it differs from what was latched —
 * including a latch captured while no wallet was fingerprintable
 * (`latchedFingerprint == null`), which cannot prove it covers the current
 * wallet. A currently-unfingerprintable wallet (`currentFingerprint ==
 * null`, e.g. momentarily unloaded) keeps the latch: there is no evidence
 * of a replacement, and the next trigger re-checks anyway.
 */
internal fun isBoundWalletStale(latchedFingerprint: String?, currentFingerprint: String?): Boolean =
    currentFingerprint != null && latchedFingerprint != currentFingerprint

/**
 * One line describing a deferred-contact-account drain pass, for EVERY
 * outcome including the two that do no work.
 *
 * Silence is not an acceptable outcome here. wallet.log is the only artifact a
 * remote tester can send back and its appender is INFO+, so a drain that
 * logged the empty and unbound cases at debug read exactly like a drain that
 * was never wired — which is what the first field report of this fix could not
 * distinguish. Every line therefore carries `queued=`, so its presence proves
 * the pass ran and its absence proves it did not.
 */
internal fun describeContactDrain(report: DashPayContactDrainReport): String = when {
    !report.bound -> "queued=n/a — SDK wallet not loaded yet, nothing attempted"
    report.queuedBefore == 0 -> "queued=0 built=0 stillQueued=0 — nothing deferred"
    else -> "queued=${report.queuedBefore} built=${report.built} " +
        "stillQueued=${report.queuedAfter} (blocked or still draining), " +
        "drainScheduled=${report.drainScheduled}"
}

/**
 * Phase 3f production wiring (`docs/kotlin-sdk-migration-plan.md`): make
 * the Kotlin-SDK wallet binding ([DashSdkService.bindAppWallet]) and
 * identity discovery ([DashSdkService.discoverIdentities]) actually happen
 * for platform users, so the flag-gated read/write paths (Phases 3c–3e)
 * become live-testable — with both flags OFF (the default) this class is
 * provably inert.
 *
 * ## What one successful pass establishes
 *
 * 1. The app's BIP39 seed is bound into the SDK
 *    ([DashSdkService.bindAppWallet] — idempotent, phrase persisted in the
 *    SDK's Keystore-backed `WalletStorage`), and
 * 2. the app's EXISTING on-chain identity (id from
 *    [BlockchainIdentityConfig], registered by dashj at identity index 0)
 *    is attached to that wallet's Rust `IdentityManager` via the DIP-9
 *    gap-limit discovery scan — after which
 *    [DashSdkService.isIdentityManaged] is true, `dashpay.syncState(id)`
 *    is non-null, and the [SdkDashPayWrites] preflight can pass; and
 * 3. the identity's PRIVATE keys are derived from the seed and stored in
 *    the SDK's Keystore-backed key store
 *    ([DashSdkService.ensureIdentityKeysSignable], Phase 3f-b) so the FFI
 *    signer can actually sign — discovery alone leaves this store empty
 *    when its auto-derive hits an expired Keystore auth window ("no
 *    private key stored for <pubkeyHex>" observed live on-device).
 *
 * ## Eligibility gate (checked in order, cheapest first)
 *
 * 1. One of [DashPayConfig.USE_KOTLIN_SDK_DPNS_READS],
 *    [DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES],
 *    [DashPayConfig.USE_KOTLIN_SDK_SHIELDED] or
 *    [DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW] is ON (re-read every
 *    call; all OFF → return before touching the SDK, the mnemonic
 *    provider, or the identity config — the inertness contract).
 * 2. [Constants.SUPPORTS_PLATFORM] (64-bit builds only).
 * 3. The app actually has (or is creating) a platform identity
 *    ([BlockchainIdentityConfig.loadBase] reports `creationState != NONE`
 *    or a stored identity id) — OR `USE_KOTLIN_SDK_SHIELDED` /
 *    `USE_KOTLIN_SDK_L1_SHADOW` is ON: shielding and the shielded-funded
 *    username creation need a bound wallet BEFORE the first identity
 *    exists, and the read-only L1 shadow scan must run on wallets with
 *    no platform identity at all, so those wallets bind too
 *    (binding-only; identity discovery defers until an id is stored).
 *
 * ## Trust model / seed hygiene
 *
 * The binder NEVER prompts and never touches `SecurityGuard`: call sites
 * pass a [WalletUnlock] (or a lazy provider of one) proving the user
 * already authorized seed access — the same contract as
 * [PlatformMnemonicProvider]. The unlock provider is invoked only AFTER
 * the eligibility gate passes (so the scrypt key derivation some
 * providers perform is never paid while the flags are off), the decrypted
 * words go straight to [DashSdkService.bindAppWallet], and no reference
 * outlives the call. Nothing seed-derived is ever logged.
 *
 * ## Concurrency / failure contract
 *
 * - **Single-flight**: a [Mutex] serializes passes; concurrent callers
 *   wait, then see the success latch and no-op.
 * - **Idempotent**: after a fully successful pass (wallet bound AND
 *   identity attached, or bound with provably nothing to attach) every
 *   later call returns at the latch. Partial progress is kept — if the
 *   bind succeeded but discovery failed (network), the next call retries
 *   discovery WITHOUT re-requesting the seed.
 * - **Never throws** (except [CancellationException]): binding is
 *   opportunistic; any failure is logged and swallowed so the calling
 *   flow (platform sync start, a DashPay broadcast) is never broken by
 *   it. dashj behavior is unchanged either way — the SDK write preflight
 *   simply keeps reporting "not bound / not managed" and falls back.
 *
 * Call sites (Phase 3f):
 * - [de.schildbach.wallet.service.platform.PlatformSynchronizationService.init]
 *   — platform work already starts here and the wallet encryption key is
 *   obtainable non-interactively (`PlatformRepo.getWalletEncryptionKey`).
 * - [de.schildbach.wallet.service.platform.PlatformDocumentBroadcastService]
 *   — the DashPay writes already hold the decrypt key; an opportunistic
 *   background (re)bind there heals a failed startup bind so the NEXT
 *   write can take the SDK path.
 */
@Singleton
class SdkWalletBinder internal constructor(
    private val sdkService: DashSdkService,
    private val mnemonicProvider: PlatformMnemonicProvider,
    private val identityConfig: BlockchainIdentityConfig,
    private val dashPayConfig: DashPayConfig,
    private val walletData: WalletData,
    // Holds the wallet creation date the user picks on the restore screen
    // (and in Settings → Rescan). See [sdkWalletBirthTimeSecs] for why the
    // dashj wallet's own earliestKeyCreationTime cannot answer this.
    private val blockchainServiceConfig: BlockchainServiceConfig,
    private val scope: CoroutineScope,
    private val supportsPlatform: () -> Boolean,
    // Injectable clock so the friend-chain provisioning throttle is
    // deterministically testable on the host JVM. Production uses wall time.
    private val now: () -> Long = { System.currentTimeMillis() },
    // Stops the DIP-15 coreHeight backfill re-firing on every launch; see
    // [DashPayBackfillGate]. Defaults to the pre-feature always-run
    // behaviour so unrelated call sites and tests are provably unaffected.
    private val backfillGate: DashPayBackfillGate = DashPayBackfillGate.ALWAYS_RUN,
    // Injectable so the post-arm rewind watch is testable on the host JVM
    // without a minute of real time per poll. Production uses the constant.
    private val backfillWatchIntervalMs: Long = BACKFILL_WATCH_INTERVAL_MS,
    // Same, for the watch that confirms an armed owed rewind became durable.
    private val owedRescanWatchIntervalMs: Long = OWED_RESCAN_WATCH_INTERVAL_MS,
    /**
     * `KeyguardManager.isDeviceLocked`. A FIRST bind (no SDK wallet yet)
     * needs the lock-bound master alias, which Keystore2 refuses while this
     * is true — so the pass is deferred up front as
     * [SdkBindDeferredWhileLockedException] instead of paying scrypt and a
     * keystore round trip to be denied (docs/upgrade-memory-and-sync-plan.md,
     * Phase 1a item 4). Unknowable reads as unlocked: attempt, and let the
     * keystore answer.
     */
    private val deviceProvablyLocked: () -> Boolean = { false },
    // Where an owed rescan that keeps going unconfirmed is reported as a
    // non-fatal (see [reportUnconfirmedOwedRescan]). Never throws.
    private val reportNonFatal: (Throwable) -> Unit = {},
    /**
     * What Platform holds of our contact requests, read without the SDK: the
     * SDK's contact discovery is confirmed only once its store holds all of
     * it ([recordVerifiedContactDiscovery]). The default verifies nothing, so
     * discovery is never confirmed without one.
     */
    private val contactRequestDirectory: PlatformContactRequestDirectory = PlatformContactRequestDirectory.UNAVAILABLE,
    // Identifies this process to [healAddressPoolHoles]. Injectable so a test
    // can stand in for a later process with a fresh binder.
    private val processToken: String = PROCESS_TOKEN,
    // Spacing of [retryAddressPoolBackfill]; injectable for the host JVM.
    private val backfillRetryDelayMs: Long = ADDRESS_POOL_BACKFILL_RETRY_DELAY_MS
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        sdkService: DashSdkService,
        mnemonicProvider: PlatformMnemonicProvider,
        identityConfig: BlockchainIdentityConfig,
        dashPayConfig: DashPayConfig,
        walletData: WalletData,
        blockchainServiceConfig: BlockchainServiceConfig,
        scope: CoroutineScope,
        backfillGate: DashPayBackfillGate,
        contactRequestDirectory: DashjPlatformContactRequestDirectory
    ) : this(
        sdkService = sdkService,
        mnemonicProvider = mnemonicProvider,
        identityConfig = identityConfig,
        dashPayConfig = dashPayConfig,
        walletData = walletData,
        blockchainServiceConfig = blockchainServiceConfig,
        scope = scope,
        supportsPlatform = { Constants.SUPPORTS_PLATFORM },
        backfillGate = backfillGate,
        deviceProvablyLocked = {
            try {
                context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
            } catch (t: Throwable) {
                false
            }
        },
        reportNonFatal = { t ->
            try {
                CrashReporter.saveBackgroundTrace(t, context.packageManager.getPackageInfo(context.packageName, 0))
            } catch (e: Throwable) {
                log.warn("could not save the background trace", e)
            }
        },
        contactRequestDirectory = contactRequestDirectory
    )

    /** Serializes passes — the single-flight guarantee. */
    private val mutex = Mutex()

    /** Bound SDK wallet id (hex); survives a failed discovery so the retry skips the seed hand-off. */
    @Volatile
    private var boundWalletIdHex: String? = null

    /**
     * Fingerprint of the APP wallet whose seed the bind pass handed to the
     * SDK (captured next to [boundWalletIdHex], cleared with it). The SDK
     * wallet id is a deterministic function of the seed, so this records
     * WHICH wallet the bound id (and the [completed] latch) belong to —
     * see [currentWalletFingerprint] for what the fingerprint is and
     * [isBoundWalletStale] for how it is compared.
     */
    @Volatile
    private var boundWalletFingerprint: String? = null

    /**
     * Success latch: wallet bound, identity attached AND its keys healed
     * to a settled state (or provably nothing to attach). Deliberately NOT
     * set while a transient key-heal failure is outstanding, so the next
     * trigger retries the heal (cheap: bind + discovery are both skipped).
     *
     * Only valid FOR THE WALLET fingerprinted in [boundWalletFingerprint]:
     * every pass revalidates it against the currently-loaded app wallet
     * ([revalidateBoundWallet]) before honoring it, because the app can
     * replace its wallet IN-PROCESS (Reset Wallet → restore-from-seed) and
     * a latch surviving that replacement pins every SDK consumer to the
     * WRONG deterministic wallet id (observed live on the S21).
     */
    @Volatile
    private var completed = false

    /**
     * MO-995: whether the last bind pass that ATTEMPTED to establish the
     * SDK wallet FAILED, leaving no bound wallet — i.e. a retry is owed.
     *
     * The field-observed outage class: the SDK's `createWallet` dies inside
     * the Android keystore (`UserNotAuthenticatedException` from a
     * `setUnlockedDeviceRequired` key — Keystore2 believing the device is
     * locked, sometimes falsely), the SDK rolls its wallet back cleanly, and
     * the binder used to stay failed FOREVER (every trigger is opportunistic
     * and nothing re-armed one), while a fresh-wallet cutover commit held
     * dashj — leaving the user with NO sync engine at all.
     *
     * True only while `boundWalletIdHex == null` after a pass that threw;
     * cleared the moment any pass leaves the wallet bound. Consumed by
     * [SdkBindRetryService] (backoff-capped re-invocation + the
     * device-unlock heal) and surfaced by
     * [de.schildbach.wallet.service.L1SyncStatusService] so the Network
     * Monitor can say "wallet setup retrying" instead of the dead
     * "Not started".
     */
    private val _bindRetryPending = MutableStateFlow(false)
    val bindRetryPending: StateFlow<Boolean> = _bindRetryPending.asStateFlow()

    /**
     * The most recent failed pass while a retry is pending, null once the
     * wallet is bound. [SdkBindRetryService] classifies it into an
     * [SdkBindBlocker] (device locked / keystore problem / other) and
     * surfaces that to the user, since a failed bind no longer falls back
     * to dashj.
     */
    private val _lastBindFailure = MutableStateFlow<SdkBindFailure?>(null)
    val lastBindFailure: StateFlow<SdkBindFailure?> = _lastBindFailure.asStateFlow()

    /**
     * True once a pass in THIS process has left the app wallet bound.
     *
     * Deliberately distinct from [lastBindFailure] being null, which is also
     * true before the first pass of a fresh process. Consumers that write a
     * durable "nothing is blocking the bind" record need to tell those two
     * apart, or a restart silently republishes a stale blocker.
     */
    private val _bindEstablished = MutableStateFlow(false)
    val bindEstablished: StateFlow<Boolean> = _bindEstablished.asStateFlow()

    /**
     * Bind passes that ended with the bound SDK wallet CONFIRMED against the
     * app wallet loaded right now: an app wallet is loaded and its
     * fingerprint is the one the binding was made from — so a fresh bind,
     * a revalidated rebind after an in-process replacement, AND a latched
     * pass for a same-seed restore all count, while a pass with no app
     * wallet loaded never does.
     *
     * [CutoverUiDataService] waits on it after a wipe whose SDK clear left
     * the wiped wallet loaded. That clear may also have skipped the latch
     * reset, so "a pass ran" proves nothing: a pass between the wipe and the
     * next wallet would still find the wiped wallet's id latched. Only a
     * confirmation against the NEXT app wallet says which SDK wallet the
     * pipeline may read.
     */
    private val _walletBindConfirmations = MutableStateFlow(0L)
    val walletBindConfirmations: StateFlow<Long> = _walletBindConfirmations.asStateFlow()

    /** Bumps [walletBindConfirmations] if the binding matches the loaded app wallet. Caller holds [mutex]. */
    private fun noteBindConfirmedForCurrentWallet() {
        if (boundWalletIdHex == null) return
        val current = currentWalletFingerprint() ?: return
        if (boundWalletFingerprint != current) return
        _walletBindConfirmations.update { it + 1 }
    }

    /**
     * CONSECUTIVE bind passes that attempted and failed without leaving a
     * bound wallet — reported by [SdkBindRetryService] on every failed retry
     * (there is no engine fallback to drive any more). Reset to 0 by any
     * pass that leaves the wallet bound. Passes SKIPPED by the eligibility gate
     * (flags off, no unlock available) count neither way — they carry no
     * evidence about the keystore.
     */
    @Volatile
    private var consecutiveBindFailuresCount = 0
    internal val consecutiveBindFailures: Int get() = consecutiveBindFailuresCount

    /**
     * Record one attempted pass's outcome for the MO-995 retry machinery.
     * Failed = the pass threw AND left no bound wallet; any pass that
     * leaves [boundWalletIdHex] set is a success for this signal even if a
     * LATER stage (discovery/key heal) failed — those have their own
     * retries and do not strand the L1 engine.
     */
    private fun noteBindOutcome(failed: Boolean, cause: Throwable? = null) {
        if (failed) {
            consecutiveBindFailuresCount++
            _bindRetryPending.value = true
            _bindEstablished.value = false
            _lastBindFailure.value = SdkBindFailure(
                cause = cause ?: IllegalStateException("bind pass left no bound SDK wallet"),
                consecutiveFailures = consecutiveBindFailuresCount,
                atMs = now()
            )
            log.warn(
                "SDK wallet bind still not established ({} consecutive failed pass(es)); " +
                    "a bind retry is pending",
                consecutiveBindFailuresCount
            )
        } else {
            if (_bindRetryPending.value || consecutiveBindFailuresCount > 0) {
                log.info(
                    "SDK wallet bind established after {} failed pass(es); retry pressure cleared",
                    consecutiveBindFailuresCount
                )
            }
            consecutiveBindFailuresCount = 0
            _bindRetryPending.value = false
            _lastBindFailure.value = null
            _bindEstablished.value = true
            markBindEverSucceeded()
        }
    }

    /**
     * MO-995: durable evidence that this install's Keystore can actually serve
     * the SDK bind. The UPGRADE cutover seam refuses to hand L1 to the SDK until
     * this is set, so a device whose Keystore denies the lock-bound master alias
     * (HONOR PTP-N49, walletB) stays on dashj instead of being left with no L1
     * engine at all.
     *
     * WRITTEN FROM THE SUCCESS SIGNAL, NOT FROM THE BIND CALL. It first lived
     * inside `bindAppWallet(...).also { }`, which only runs when a NEW SDK
     * wallet is created — so on every launch that took the "app wallet already
     * bound" path the marker was never written and the seam declined forever.
     * Caught on the emulator: launch 2 of a clean run still logged "bind has
     * never succeeded" while the L1 engine was demonstrably running.
     *
     * Best-effort and idempotent: a failed write only delays the next launch's
     * commit, and re-writing true is free.
     */
    private fun markBindEverSucceeded() {
        scope.launch {
            runCatching { dashPayConfig.set(DashPayConfig.SDK_BIND_EVER_SUCCEEDED, true) }
                .onFailure { t ->
                    if (t is CancellationException) throw t
                    log.warn("failed to persist the SDK bind-success marker", t)
                }
        }
    }

    /**
     * Single-flights the DIP-15 friend-chain provisioning pass. Distinct
     * from the bind [mutex]: provisioning does its own network I/O (a
     * DashPay sweep) and must neither block nor be blocked by a bind pass.
     */
    private val provisioning = AtomicBoolean(false)

    /** Single-flight guard for [watchArmedBackfillRewind]. */
    private val backfillWatchRunning = AtomicBoolean(false)

    /**
     * Wall-clock of the last provisioning pass — throttles the non-forced
     * heartbeat trigger (the 15 s contact ticker) so it doesn't drive a
     * network DashPay sweep every tick. Forced passes (bind completion, a
     * freshly established contact) ignore it.
     */
    @Volatile
    private var lastProvisionAtMs = 0L

    /**
     * The SDK wallet whose contact requests were fetched from Platform, in
     * this process, completely ([contactDiscoveryCompleted]) — by a DashPay
     * sweep or, when the backfill gate skips the sweep, by the fetch alone
     * ([confirmContactDiscoveryWithoutSweep]) — and checked against Platform
     * ([recordVerifiedContactDiscovery]). Cleared with the bound wallet on a
     * re-creation ([resetForWalletRecreation]). Written under [discoveryLock].
     */
    @Volatile
    private var contactDiscoveryWalletIdHex: String? = null

    /**
     * Bumped by [resetForWalletRecreation]: a fetch that started before a
     * re-creation answered for the destroyed wallet's store, so it must not
     * mark the re-created one (same deterministic id) discovered. Under
     * [discoveryLock].
     */
    private var contactStoreGeneration = 0L
    private val discoveryLock = Any()

    /**
     * Whether contact discovery has finished for SDK wallet [walletIdHex] in
     * this process: the SDK fetched our contact requests from Platform, and
     * its store then held every request, sent and received, that Platform
     * held just before the fetch ([recordVerifiedContactDiscovery]) — the
     * universe of the wallet's DIP-15 accounts. Before that the store can be
     * empty or partial (a restore, a bring-up that timed out, a sweep whose
     * fetch of the sent requests failed although it returned normally), and
     * a partial store vouches for nothing ([ContactPaymentAddressProvider]'s
     * recovery barrier, PR #1608 review, rounds 11 and 13).
     */
    fun contactDiscoveryCompleted(walletIdHex: String): Boolean = contactDiscoveryWalletIdHex == walletIdHex

    /** The [contactStoreGeneration] a fetch starts in, for [markContactDiscoveryCompleted]. */
    private fun contactStoreGeneration(): Long = synchronized(discoveryLock) { contactStoreGeneration }

    /**
     * Record that a fetch begun in [generation] completed discovery for
     * [walletIdHex] — unless the wallet was re-created since. Returns whether
     * it was recorded.
     */
    private fun markContactDiscoveryCompleted(walletIdHex: String, generation: Long): Boolean =
        synchronized(discoveryLock) {
            if (generation != contactStoreGeneration) return false
            contactDiscoveryWalletIdHex = walletIdHex
            true
        }

    /**
     * Forget everything a bind established in memory, after the SDK wallet manager was replaced
     * in place ([DashSdkService.reloadWalletManager]). The reloaded wallet is the same one, from
     * the same rows, but it comes up as after a process start: at the default address windows,
     * with no rewind armed, and with nothing bound to this binder's latches. The next binding
     * trigger therefore runs the pass a fresh process runs. Nothing durable is touched: the owed
     * rescans stay owed and are armed again by that pass.
     *
     * Serialized under the binder [mutex], so a pass in flight against the old manager finishes
     * or fails before the latches clear.
     */
    internal suspend fun resetForRuntimeReload() {
        mutex.withLock {
            log.info("binder state reset: the SDK wallet manager was reloaded, the next trigger binds again")
            boundWalletIdHex = null
            boundWalletFingerprint = null
            completed = false
            synchronized(discoveryLock) {
                contactStoreGeneration++
                contactDiscoveryWalletIdHex = null
            }
            widenedWalletIdHex = null
            debtRecordedWalletIdHex = null
            owedRescanArmedInProcess = null
            resetDiscoveryRetry()
        }
    }

    /**
     * Forget everything a previous pass established — the shadow-state
     * recovery hook ([L1ShadowSyncService.recoverByRecreatingWallet])
     * calls this right after [DashSdkService.removeAppWallet] destroyed
     * the bound SDK wallet, so the NEXT [bindIfEnabled] pass runs the
     * full first-bind path again: the mnemonic dedup finds nothing (the
     * manager holds no wallets and the phrase was deleted from
     * `WalletStorage` by the removal cascade), `createWallet` re-derives
     * the SAME deterministic wallet id from the same seed — this time
     * with the checkpoint-mapped birth height — and identity discovery +
     * key healing re-attach the app identity to the fresh wallet rows.
     *
     * Serialized under the binder [mutex] so an in-flight pass finishes
     * (against the doomed wallet — harmless, it is removed after) before
     * the latch clears; the reset itself can never interleave with a
     * half-done pass.
     */
    internal suspend fun resetForWalletRecreation() {
        mutex.withLock {
            log.warn(
                "binder state reset for SDK wallet re-creation: bound wallet id and success " +
                    "latch cleared — the next binding trigger runs a full bind + discovery pass"
            )
            boundWalletIdHex = null
            boundWalletFingerprint = null
            completed = false
            // The re-created wallet's store starts empty: discovered again,
            // and not by a fetch still answering for the destroyed one.
            synchronized(discoveryLock) {
                contactStoreGeneration++
                contactDiscoveryWalletIdHex = null
            }
            // A re-created SDK wallet comes up at the default windows again.
            widenedWalletIdHex = null
            debtRecordedWalletIdHex = null
            // The re-created wallet has no in-memory rewind: an owed one is armed again.
            owedRescanArmedInProcess = null
            // Its identity has to be found again, with the retry's full budget.
            resetDiscoveryRetry()
        }
        // The old wallet's filled holes went with its rows, and the re-created
        // wallet scans from birth anyway: their owed rescan would only repeat it.
        try {
            dashPayConfig.remove(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("could not clear the pool-hole rescan token on wallet re-creation", t)
        }
    }

    /**
     * A cheap fingerprint of the CURRENTLY-LOADED app wallet's seed: the
     * dashj wallet's watching key (the public account-level xpub — already
     * derived in memory, no unlock, no scrypt; the same public material
     * `WalletApplication` logs at startup). It is a deterministic function
     * of the exact seed the bind pass feeds into the SDK's deterministic
     * wallet-id derivation ([DashSdkService.bindAppWallet]), so equal
     * fingerprints ⇔ same SDK binding — a restore of the SAME phrase keeps
     * the latch (correct: the deterministic id is unchanged), any other
     * wallet invalidates it. No new key-material handling: strictly public
     * bytes, never logged beyond a prefix. Null when no wallet is loaded
     * or the wallet cannot produce a watching key (treated as "no
     * evidence" — see [isBoundWalletStale]).
     */
    private fun currentWalletFingerprint(): String? = try {
        walletData.wallet?.watchingKey?.pubKeyHash?.joinToString("") { "%02x".format(it) }
    } catch (t: Throwable) {
        log.warn("failed to fingerprint the app wallet; keeping the current binder state", t)
        null
    }

    /**
     * Per-trigger latch revalidation (caller holds [mutex]): if the app
     * wallet was REPLACED IN-PROCESS since the bind (Reset Wallet →
     * restore-from-seed, no process restart — the live S21 incident),
     * everything the previous pass established is for the WRONG wallet.
     * Treat as unbound: clear the bound id + latch so THIS pass runs the
     * full bind (seed hand-off, orphan prune of the old SDK wallet,
     * discovery + key heal) against the new wallet.
     *
     * Wiring note: `WalletData.observeWalletChanged()` exists and
     * could push this eagerly, but subscribing would need an
     * always-running collector from construction — breaking the binder's
     * do-nothing-until-triggered posture — and adds no coverage:
     * binding triggers already fire on every platform-sync start and every
     * DashPay broadcast, and a stale binding only matters when something
     * is about to USE it, i.e. exactly at those triggers.
     */
    private fun revalidateBoundWallet() {
        if (boundWalletIdHex == null && !completed) return // nothing latched to revalidate
        val current = currentWalletFingerprint()
        if (!isBoundWalletStale(boundWalletFingerprint, current)) return
        log.warn(
            "app wallet replaced in-process (fingerprint {}… -> {}…): dropping bound SDK " +
                "wallet {}… and the success latch — this pass re-runs the full bind " +
                "(orphan prune + creation) against the current wallet",
            boundWalletFingerprint?.take(8) ?: "none", current?.take(8),
            boundWalletIdHex?.take(8) ?: "none"
        )
        boundWalletIdHex = null
        boundWalletFingerprint = null
        completed = false
        // "Settled" and the attempts used were the replaced wallet's.
        resetDiscoveryRetry()
    }

    /**
     * Fire-and-forget variant for call sites that must not wait (the
     * calling flow's latency is unaffected; failures are logged inside).
     * The [unlock] proof is captured until the background pass finishes —
     * pass the wallet-crypter [WalletUnlock.EncryptionKey] (which the app
     * already keeps in scope for the duration of any platform broadcast),
     * never raw seed material.
     */
    fun bindInBackground(unlock: WalletUnlock): Job = bindInBackground { unlock }

    /** Lazy fire-and-forget variant: [unlockProvider] runs only if the eligibility gate passes. */
    fun bindInBackground(unlockProvider: suspend () -> WalletUnlock?): Job =
        scope.launch { bindIfEnabled(unlockProvider) }

    /**
     * As [bindInBackground], for a write that only the SDK can make (the verification-link
     * publication). Its pass does not ask whether a Kotlin-SDK flag is on: with every flag off no
     * other trigger binds the wallet, and a write with no second client could then never be made.
     * The platform, identity and unlock checks still apply.
     */
    fun bindForSdkOnlyWriteInBackground(unlock: WalletUnlock): Job =
        scope.launch { runBindPass(flagsRequired = false) { unlock } }

    /**
     * Fire-and-forget DIP-15 friend-chain provisioning for the bound SDK
     * wallet ([DashSdkService.provisionDashPayContactAccounts]): drive the
     * SDK's contact-sync + account-drain so the SDK L1 wallet derives and
     * watches the addresses DashPay contacts pay us on — the gap the
     * dashj-only contact bookkeeping leaves (see that method's KDoc /
     * `scratchpad/txdiff/FINDINGS.md`). Gated by the SAME eligibility the
     * bind pass uses, single-flight, and throttled for non-[force] triggers.
     * Never throws into the caller.
     *
     * Independent of the bind success latch: provisioning must keep running
     * on later triggers (a drain registers accounts asynchronously, and the
     * follow-up sweep that re-scans their funding heights has to land on a
     * SUBSEQUENT pass), whereas the bind pass latches once and stops.
     *
     * @param force run even if the throttle window hasn't elapsed — use on
     *   bind completion and when a contact was just established. The
     *   single-flight guard still applies.
     */
    fun provisionContactAccountsInBackground(force: Boolean = false): Job =
        scope.launch { provisionContactAccountsIfEnabled(force) }

    /**
     * Watch for the armed rewind's durable drop until the gate has latched it.
     *
     * The gate's own logic is race-free — it recognises the rewind whenever it
     * sees the synced height below the armed target — but that is only true for
     * a bounded window, and the gate is otherwise consulted only when a
     * provisioning trigger happens to fire. On a wallet with many contacts the
     * window is minutes and the next trigger is half an hour away, so the
     * evidence expires unseen and every launch pays the full rescan again. This
     * loop closes that gap and costs one cheap signal read per minute, only
     * after a pass that actually armed a rewind, and only until it is latched.
     */
    private fun watchArmedBackfillRewind(walletId: String, identityId: ByteArray, userId: String) {
        if (!backfillWatchRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                repeat(BACKFILL_WATCH_MAX_POLLS) { poll ->
                    delay(backfillWatchIntervalMs)
                    try {
                        if (backfillGate.isRewindAccountedFor()) return@launch
                        // evaluate() persists the latch as a side effect. It
                        // cannot re-arm here: this process has provisioned, so
                        // the unaccounted-marker branch is not reachable.
                        backfillGate.evaluate(walletId, identityId, userId)
                        if (backfillGate.isRewindAccountedFor()) return@launch
                        // Still nothing accounted for after a sustained window
                        // of polling — and this loop would have exited the
                        // moment anything was. That is the evidence that no
                        // rewind is coming, which no single after-read can
                        // provide. Without concluding here, a wallet that
                        // needed no backfill re-provisions on every launch
                        // forever, because the settled-sweep path it would
                        // otherwise take is unreachable while the SDK
                        // re-enqueues every contact's account build per launch.
                        if (poll + 1 >= BACKFILL_NO_REWIND_CONCLUSION_POLLS &&
                            backfillGate.concludeNoRewindObserved(walletId, identityId, userId)
                        ) {
                            return@launch
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("DashPay backfill rewind watch poll failed; retrying", e)
                    }
                }
                log.info(
                    "DashPay backfill rewind watch gave up after {} polls; the armed marker " +
                        "stays, so the next launch provisions again",
                    BACKFILL_WATCH_MAX_POLLS
                )
            } finally {
                backfillWatchRunning.set(false)
            }
        }
    }

    /** As [provisionContactAccountsInBackground], but awaitable. Never throws. */
    suspend fun provisionContactAccountsIfEnabled(force: Boolean = false) {
        try {
            // Same posture as bind: inert unless a USE_KOTLIN_SDK_* flag is
            // on and platform is supported. Read failures are treated as off.
            if (!anyFlagEnabled() || !supportsPlatform()) return
            // A friend chain hangs off the bound wallet; until a bind pass
            // has produced a bound id there is nothing to provision (the
            // next bind trigger will, and then this).
            val walletId = boundWalletIdHex ?: return
            // Throttle non-forced heartbeat triggers BEFORE the identity read
            // so a rate-limited tick costs only the flag reads above.
            val nowMs = now()
            if (!force && nowMs - lastProvisionAtMs < PROVISION_MIN_INTERVAL_MS) return
            // No identity ⇒ no contacts ⇒ no friend chains. Mirrors the bind
            // identity gate; a config read failure falls through to "return".
            val userId = identityConfig.loadBase().userId ?: return
            // Single-flight: the sweep does network I/O and must not stack.
            if (!provisioning.compareAndSet(false, true)) return
            try {
                lastProvisionAtMs = nowMs

                // DIP-15 coreHeight-backfill gate. The sweep inside
                // provisionDashPayContactAccounts unconditionally lowers the
                // SPV synced_height (the SDK's "already backfilled" guard is
                // in-memory only), so on a wallet with many contacts every
                // launch restarts a ~25-minute re-scan and the initial sync
                // never finishes. Skip the pass entirely once the backfill
                // has PROVABLY completed and no contact has appeared since —
                // the gate logs the floor, the persisted coverage and the
                // decision. Any doubt resolves to running it.
                val identityId = try {
                    Identifier.from(userId).toBuffer()
                } catch (e: Exception) {
                    log.warn("DashPay backfill gate skipped: stored identity id is malformed")
                    null
                }
                var armedRewind = false
                if (identityId != null) {
                    val decision = backfillGate.evaluate(walletId, identityId, userId)
                    if (!decision.shouldRun) {
                        // The gate skips the SWEEP (it rewinds the SPV synced
                        // height), never the DRAIN. Those are separate: a
                        // contact's receiving account that is still queued has
                        // no addresses in the watched script set, so their
                        // payments never match a filter and the balance stays
                        // short — and before this, the queue was only ever
                        // drained on a pass the gate allowed through, i.e. on
                        // almost no launch after the first.
                        //
                        // Nor does it skip contact DISCOVERY: the sweep is the
                        // only other thing that confirms it, so a wallet whose
                        // coverage is already recorded would otherwise never
                        // confirm it in this process — and contact payments stay
                        // refused while it is unconfirmed (PR #1608 review,
                        // round 12). Fetched before the drain, so the drain
                        // registers any account a new contact needs.
                        confirmContactDiscoveryWithoutSweep(walletId, identityId)
                        val registeredNew = drainDeferredAccountBuilds(walletId, identityId)
                        // Post-drain follow-up sweep, at most ONE per cycle:
                        // accounts this drain just REGISTERED were not there
                        // when any sweep's rescan reconcile ran, so the SDK's
                        // per-contact rescan guard has never fired for them.
                        // The gate's registration signal is set (and its
                        // coverage durably invalidated) by the note inside
                        // the drain — consult it again and give the reconcile
                        // its second look NOW, in this same cycle, instead of
                        // leaving the money invisible until a relaunch.
                        if (registeredNew) {
                            val followUp = backfillGate.evaluate(walletId, identityId, userId)
                            if (followUp.shouldRun) {
                                if (followUp.armedToWrite != null) armedRewind = true
                                log.info(
                                    "DashPay follow-up sweep on {}…: the drain registered " +
                                        "receival account(s) no sweep's rescan reconcile has " +
                                        "seen — sweeping again in this cycle",
                                    walletId.take(8)
                                )
                                runProvisioningSweep(walletId, identityId)
                            } else {
                                // e.g. a backfill replay in flight, which a
                                // registration must never interrupt. The debt
                                // is recorded (durably invalidated coverage +
                                // the in-memory signal) for a later pass.
                                log.info(
                                    "DashPay follow-up sweep withheld on {}…: {} — the " +
                                        "registration debt stays recorded for a later pass",
                                    walletId.take(8), followUp.reason
                                )
                            }
                        }
                        if (armedRewind) {
                            watchArmedBackfillRewind(walletId, identityId, userId)
                        }
                        return
                    }
                    armedRewind = decision.armedToWrite != null
                }

                val registrationOutstanding = runProvisioningSweep(walletId, identityId)
                // Post-drain follow-up sweep (run path), at most ONE per
                // cycle: this pass's own step-2 drain registered receival
                // accounts AFTER its sweep reconciled the rewind — the exact
                // ordering defect behind the restored-wallet dark contacts
                // (sweep at 17:20:08 against zero accounts, 29 registered
                // 17:20:11–31, no rewind until a manual restart). The gate's
                // registration branches turn the signal recordPassOutcome
                // re-raised into a permitted, re-armed pass.
                if (registrationOutstanding && identityId != null) {
                    val followUp = backfillGate.evaluate(walletId, identityId, userId)
                    if (followUp.shouldRun) {
                        if (followUp.armedToWrite != null) armedRewind = true
                        log.info(
                            "DashPay follow-up sweep on {}…: this pass's drain registered " +
                                "receival account(s) after its sweep reconciled — sweeping " +
                                "again in this cycle",
                            walletId.take(8)
                        )
                        runProvisioningSweep(walletId, identityId)
                    }
                }
                // The pass we just armed rewinds the SPV synced height, but the
                // drop only becomes DURABLE ~9-60 s later, and it stays visible
                // only until the scan climbs back out of it. recordPassOutcome
                // reads once, immediately, and routinely loses that race; the
                // next consultation is driven by the provisioning trigger, which
                // in the field arrived ~32 min later — long after the evidence
                // was gone. The marker then went unaccounted for and the NEXT
                // launch re-ran the whole rewind, forever. Poll for it instead.
                if (armedRewind && identityId != null) {
                    watchArmedBackfillRewind(walletId, identityId, userId)
                }
                // DIAGNOSTIC ONLY (docs/upgrade-memory-and-sync-plan.md §17):
                // did this pass leave contact chains registered BELOW the
                // height the filter scan has already reached? That is the
                // "uncovered contact chain" condition — payments to those
                // addresses were passed over and nothing is known to rewind
                // for them. Reported, never acted on.
                if (identityId != null) logContactCoverageDebt(walletId, identityId)
            } finally {
                provisioning.set(false)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // Opportunistic by contract: dashj funds discovery is unaffected.
            log.warn(
                "DashPay friend-chain provisioning pass failed; SDK contact-payment " +
                    "discovery may lag until the next pass",
                t
            )
        }
    }

    /**
     * Report whether DIP-15 contact chains are registered at core heights the
     * filter scan has ALREADY passed — the "uncovered contact chain" condition
     * of docs/upgrade-memory-and-sync-plan.md §17.
     *
     * WHY THIS IS ONLY A LOG. The protection added in `1266edc1c` is ORDERING:
     * the SDK bring-up registers contact receival accounts before `startSpv`,
     * so a scan that starts afterwards covers them from its first block. Three
     * situations break that ordering — a restore whose contact discovery has
     * not finished, a locked device whose bring-up returns
     * `SEED_BINDING_UNVERIFIED` and derives nothing (§15.3), and a bring-up
     * that returns with accounts still pending, which the 20 s budget in item
     * 1b.10 makes reachable (Joel's logs: `PARTIAL_ACCOUNTS_PENDING drained=50
     * pending=94`). In those cases a payment to a contact address lands in a
     * block the scan walks straight past.
     *
     * Whether anything recovers it afterwards is UNRESOLVED, which is exactly
     * why this reports rather than acts. `wallets_behind` compares a
     * wallet-level `synced_height` that is false at the tip, `create_account`
     * only bumps a structural revision, and the app-side backfill rewind is
     * bound to the no-op `DashPayBackfillGate.ALWAYS_RUN`. Against that, the
     * sweep in `provisionDashPayContactAccounts` is documented to lower the
     * SPV synced height by itself — the very behavior the retired gate existed
     * to throttle. So a rewind may already happen here, may be suppressed, or
     * may not happen at all, and arming another one blind risks either leaving
     * funds invisible or restoring the every-launch re-scan that stopped
     * initial syncs from finishing.
     *
     * This line is what settles it, on a device, in one reading: a WARN means
     * the condition occurred, and the section 16 test can then check whether
     * the payment ever becomes visible.
     *
     * WHY THE LIVE SYNCED HEIGHT CANNOT ANSWER THIS. The condition is about
     * ORDERING — was the chain registered after the scan had already walked
     * its core height — and `syncedHeight > floor` is not that question. It
     * is true of every wallet that has finished syncing, because finishing
     * means the cursor ends above every contact's height. Compared live it
     * reported OK at bind (cursor 0) and DEBT after a full rescan from
     * genesis on the SAME wallet with the SAME coverage, which is the
     * clearest possible demonstration that it measures progress, not debt.
     * The verdict is therefore taken against
     * [DashPayConfig.DASHPAY_CONTACT_REGISTRATION_SYNCED_HEIGHT], written by
     * [recordContactRegistrationHeight] when a drain actually registers
     * accounts, and the live height is logged only as context.
     *
     * Never throws; a diagnostic must not affect a provisioning pass.
     */
    private suspend fun logContactCoverageDebt(walletId: String, identityId: ByteArray) {
        try {
            val signals = sdkService.readDashPayBackfillSignals(walletId, identityId)
            val synced = signals.syncedHeight
            val floor = signals.receivedContactCoreHeightFloor ?: signals.contactCoreHeightFloor
            val registeredAt = readContactRegistrationHeight(walletId)
            val contacts = signals.contactRequestCount
            when (ContactCoverageDecider.decide(synced, floor, registeredAt)) {
                ContactCoverageDecider.Verdict.NOT_DETERMINABLE -> log.info(
                    "DashPay contact coverage: not determinable on {}… (syncedHeight={}, " +
                        "receivedContactFloor={}, registeredAtHeight={}, contacts={}) — the " +
                        "live height alone cannot say whether the scan passed those chains " +
                        "before or after they were registered",
                    walletId.take(8), synced, floor, registeredAt, contacts
                )

                ContactCoverageDecider.Verdict.SWEEP_AHEAD_COVERS -> {
                    // The scan is below the floor and will walk those blocks
                    // with today's account set watched, so any ordering on
                    // record is repaid by the sweep in flight.
                    clearContactRegistrationHeight(walletId)
                    log.info(
                        "DashPay contact coverage OK on {}…: the scan is at {}, below the " +
                            "earliest received contact height {} ({} contact request(s)) — the " +
                            "sweep ahead covers those chains with the accounts registered now",
                        walletId.take(8), synced, floor, contacts
                    )
                }

                ContactCoverageDecider.Verdict.COVERED -> log.info(
                    "DashPay contact coverage OK on {}…: receival accounts were registered at " +
                        "scan height {}, at or below the earliest received contact height {} " +
                        "({} contact request(s); scan now at {})",
                    walletId.take(8), registeredAt, floor, contacts, synced
                )

                ContactCoverageDecider.Verdict.DEBT -> log.warn(
                    "DashPay contact coverage DEBT on {}…: receival accounts were registered " +
                        "with the filter scan already at {}, past the earliest received contact " +
                        "request at core height {} ({} blocks below, {} contact request(s); " +
                        "scan now at {}). Payments to those chains were scanned past. This is " +
                        "reported, not repaired — see §17 of the upgrade memory and sync plan",
                    walletId.take(8), registeredAt, floor,
                    (registeredAt ?: 0L) - (floor ?: 0L), contacts, synced
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.debug("DashPay contact coverage diagnostic failed: {}", t.toString())
        }
    }

    /**
     * Record the scan's position as the ordering evidence for the receival
     * accounts a drain has just registered
     * ([DashPayConfig.DASHPAY_CONTACT_REGISTRATION_SYNCED_HEIGHT]).
     *
     * Keeps the HIGHEST height seen for this wallet: a later registration
     * above the contact floor is a real debt regardless of an earlier one
     * that sat below it, and only the worst ordering can prove coverage.
     *
     * Never throws — this feeds a diagnostic, and a provisioning pass must
     * not fail because a preference write did.
     */
    private suspend fun recordContactRegistrationHeight(walletId: String, identityId: ByteArray) {
        try {
            val synced = sdkService.readDashPayBackfillSignals(walletId, identityId).syncedHeight
                ?: return
            val previous = readContactRegistrationHeight(walletId)
            if (previous != null && previous >= synced) return
            dashPayConfig.setContactRegistration(walletId, synced)
            log.info(
                "DashPay receival-account registration recorded on {}… at scan height {}" +
                    "{} — the §17 coverage verdict is taken against this, not the live height",
                walletId.take(8), synced,
                if (previous == null) "" else " (was $previous)"
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.debug("DashPay registration-height record failed: {}", t.toString())
        }
    }

    /**
     * The recorded registration height, or null when none belongs to this
     * wallet — including a record written for a DIFFERENT SDK wallet, whose
     * ordering says nothing about this one.
     */
    private suspend fun readContactRegistrationHeight(walletId: String): Long? {
        val owner = dashPayConfig.get(DashPayConfig.DASHPAY_CONTACT_REGISTRATION_WALLET)
        if (owner != walletId) return null
        return dashPayConfig.get(DashPayConfig.DASHPAY_CONTACT_REGISTRATION_SYNCED_HEIGHT)
    }

    /**
     * Reset the recorded ordering to 0 for this wallet, because a scan
     * running below the contact floor is about to re-walk those blocks with
     * today's accounts watched. 0 rather than absent: the accounts ARE
     * registered, and their effective ordering is now at/below the scan —
     * which is a coverage verdict of OK, not "not determinable".
     */
    private suspend fun clearContactRegistrationHeight(walletId: String) {
        try {
            dashPayConfig.setContactRegistration(walletId, 0L)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.debug("DashPay registration-height reset failed: {}", t.toString())
        }
    }

    /**
     * Confirm contact discovery for [walletId] on a pass the backfill gate
     * keeps from sweeping ([contactDiscoveryCompleted]): fetch the contact
     * requests from Platform without the sweep
     * ([DashSdkService.discoverDashPayContactRequests]), which never lowers
     * the SPV synced height, and check the store against what Platform held
     * just before ([recordVerifiedContactDiscovery]). Fails closed: a read or
     * fetch that throws or cannot run, or a store missing a request, leaves
     * discovery unconfirmed, and the next provisioning pass tries again.
     * Nothing to do once confirmed in this process. Never throws.
     */
    private suspend fun confirmContactDiscoveryWithoutSweep(walletId: String, identityId: ByteArray) {
        if (contactDiscoveryCompleted(walletId)) return
        val generation = contactStoreGeneration()
        try {
            // Read first: every request Platform holds now must be in the
            // store after the SDK's fetch, which starts later.
            val onPlatform = contactRequestDirectory.counterparties(identityId)
            if (!sdkService.discoverDashPayContactRequests(walletId, identityId)) {
                log.info(
                    "DashPay contact discovery on {}… not confirmed: the SDK wallet or the identity " +
                        "is not loaded yet; retried on the next pass",
                    walletId.take(8)
                )
            } else {
                recordVerifiedContactDiscovery(
                    walletId, identityId, onPlatform, generation,
                    "a fetch without the sweep (the backfill gate skipped it)"
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn(
                "DashPay contact discovery on {}… failed; contact payments stay refused until a later " +
                    "pass confirms it",
                walletId.take(8), t
            )
        }
    }

    /**
     * What Platform holds of [identityId]'s contact requests, for a sweep to
     * be checked against ([recordVerifiedContactDiscovery]); null when
     * discovery is already confirmed for [walletId], or when Platform could
     * not be read (logged — the sweep still runs, discovery stays
     * unconfirmed). Never throws, except cancellation.
     */
    private suspend fun platformContactRequestsForSweep(
        walletId: String,
        identityId: ByteArray
    ): ContactRequestCounterparties? {
        if (contactDiscoveryCompleted(walletId)) return null
        return try {
            contactRequestDirectory.counterparties(identityId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn(
                "DashPay contact discovery on {}…: reading the contact requests from Platform failed; " +
                    "this sweep cannot confirm discovery",
                walletId.take(8), t
            )
            null
        }
    }

    /**
     * Confirm contact discovery for [walletId] after an SDK fetch that began
     * in [generation] and after [onPlatform] was read — only when the SDK's
     * store now holds every one of those requests
     * ([contactDiscoveryUnverifiedBecause]). The SDK's own answer cannot tell
     * a complete fetch from one whose sent half failed (PR #1608 review,
     * round 13), and an omitted sent request leaves out both the request and
     * the receiving account the coverage check would have required. Returns
     * whether discovery was confirmed. Never throws, except cancellation.
     */
    private suspend fun recordVerifiedContactDiscovery(
        walletId: String,
        identityId: ByteArray,
        onPlatform: ContactRequestCounterparties,
        generation: Long,
        how: String
    ): Boolean {
        val stored = try {
            sdkService.readDashPayContactRequests(walletId, identityId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("DashPay contact discovery on {}…: reading the SDK's contact requests failed", walletId.take(8), t)
            null
        }
        if (stored == null) {
            log.info(
                "DashPay contact discovery on {}… not confirmed: the SDK's contact requests cannot be read; " +
                    "retried on the next pass",
                walletId.take(8)
            )
            return false
        }
        val missing = contactDiscoveryUnverifiedBecause(onPlatform, stored)
        if (missing != null) {
            log.warn(
                "DashPay contact discovery on {}… not confirmed after {}: {} (the SDK's fetch was incomplete); " +
                    "retried on the next pass",
                walletId.take(8), how, missing
            )
            return false
        }
        if (!markContactDiscoveryCompleted(walletId, generation)) {
            log.info("DashPay contact discovery on {}… ignored: the wallet was re-created", walletId.take(8))
            return false
        }
        log.info(
            "DashPay contact discovery confirmed on {}… by {}: the SDK's store holds all {} sent and {} " +
                "received request(s) on Platform",
            walletId.take(8), how, onPlatform.sentTo.size, onPlatform.receivedFrom.size
        )
        return true
    }

    /**
     * One provisioning pass — the SDK sweep + drain
     * ([DashSdkService.provisionDashPayContactAccounts]) with its gate
     * accounting, wallet.log lines and post-drain receival-coverage
     * diagnostics. Throws freely; the caller
     * ([provisionContactAccountsIfEnabled]) contains the fallout.
     *
     * @return whether the pass's own drain left a registration OUTSTANDING —
     *   the gate's signal, consumed and then re-raised from the pass's built
     *   count by [DashPayBackfillGate.recordPassOutcome] — i.e. whether a
     *   follow-up sweep is owed. Always false without an identity, and with
     *   a gate that records nothing ([DashPayBackfillGate.ALWAYS_RUN]).
     */
    private suspend fun runProvisioningSweep(walletId: String, identityId: ByteArray?): Boolean {
        val generation = contactStoreGeneration()
        // Read before the sweep: every request Platform holds now must be in
        // the store after the sweep's fetch, which starts later.
        val onPlatform = identityId?.let { platformContactRequestsForSweep(walletId, it) }
        val report = sdkService.provisionDashPayContactAccounts(walletId)
        if (identityId != null && onPlatform != null &&
            report.bound && report.syncSuccess > 0 && report.syncErrors == 0
        ) {
            recordVerifiedContactDiscovery(walletId, identityId, onPlatform, generation, "a sweep")
        }
        identityId?.let { backfillGate.recordPassOutcome(walletId, it, report) }
        // The sweep is a long native op: its SDK lines sat in the
        // logcat buffer until the bridge's next 30 s / 5 min poll and
        // were routinely rolled over before then. Pull them into
        // wallet.log NOW, while they are still there — cheap,
        // bounded, never throws, and we are on a background
        // coroutine, not the main thread.
        NativeLogBridge.drainNow()
        when {
            !report.bound -> log.debug(
                "DashPay friend-chain provisioning: SDK wallet {}… not loaded yet",
                walletId.take(8)
            )
            report.pendingBefore > 0 || report.drainScheduled -> log.info(
                "DashPay friend-chain provisioning on {}…: sweep ok={}/err={}, " +
                    "{} account build(s) queued, drainScheduled={}",
                walletId.take(8), report.syncSuccess, report.syncErrors,
                report.pendingBefore, report.drainScheduled
            )
            else -> log.debug(
                "DashPay friend-chain provisioning on {}…: steady " +
                    "(sweep ok={}/err={}, nothing queued)",
                walletId.take(8), report.syncSuccess, report.syncErrors
            )
        }
        if (identityId != null && report.bound) {
            logReceivalCoverageDiagnostics(walletId, identityId)
        }
        return identityId != null && backfillGate.readBackfillStatus().registrationOutstanding
    }

    /**
     * The dark-contact diagnostic, one line per drain: how many established
     * contacts have NO receival account. Such a contact's receiving addresses
     * are in no watched script set, and under the SDK's re-enqueue asymmetry
     * a build that keeps failing is re-enqueued forever without ever
     * registering — so a delta that persists across drains is the fingerprint
     * of a PERMANENTLY dark contact, and the sampled ids let a field log name
     * exactly which one is stuck. Never throws; an unavailable read logs
     * nothing (the drain line above it already proves the pass ran).
     */
    private suspend fun logReceivalCoverageDiagnostics(walletId: String, identityId: ByteArray) {
        try {
            val coverage = sdkService.readDashPayReceivalCoverage(walletId, identityId) ?: return
            val sample = if (coverage.darkContactIdSample.isEmpty()) {
                ""
            } else {
                coverage.darkContactIdSample.joinToString(
                    prefix = " [", separator = ", ",
                    postfix = if (coverage.darkContacts > coverage.darkContactIdSample.size) ", …]" else "]"
                ) { "${it.take(8)}…" }
            }
            log.info(
                "DashPay receival-account coverage on {}…: channelsWePublished={}, " +
                    "receivalAccounts={}, dark={}{} — a dark contact's receiving addresses " +
                    "are in no watched script set (permanently-dark candidate under the SDK's " +
                    "re-enqueue asymmetry)",
                walletId.take(8), coverage.establishedContacts, coverage.receivalAccounts,
                coverage.darkContacts, sample
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.debug("receival-coverage diagnostics unavailable: {}", t.message)
        }
    }

    /**
     * Drain the SDK's deferred DashPay account-build queue and say what
     * happened — queued / built / still queued. The counts are the only view
     * the app has of that queue: the SDK logs an enqueue per contact
     * ("Deferred DashPay account build: enqueued for the signer-backed
     * drain") and then nothing, so a queue that never drains is invisible
     * after the session that filled it.
     *
     * Reports on EVERY pass, at INFO, including the empty and unbound cases
     * ([describeContactDrain]) — wallet.log's appender is INFO+, so the
     * earlier debug-level "queue empty" / "not loaded yet" branches were
     * indistinguishable from the drain never running at all, which is exactly
     * the question a tester's log has to answer.
     *
     * Never throws: an unavailable drain (locked device, seed verify) is a
     * normal state and the queue survives for the next pass.
     *
     * @return whether the drain's registrations were accepted as NEW by the
     *   gate ([DashPayBackfillGate.noteAccountBuildsRegistered] — which has
     *   also durably invalidated any recorded coverage by the time it
     *   answers), i.e. whether a follow-up sweep is owed in THIS cycle.
     *   False for an empty/muted/failed drain.
     */
    private suspend fun drainDeferredAccountBuilds(walletId: String, identityId: ByteArray): Boolean {
        return try {
            val report = sdkService.drainDashPayContactAccountBuilds(walletId)
            log.info(
                "DashPay account-build drain on {}…: {}",
                walletId.take(8), describeContactDrain(report)
            )
            // Accounts that only exist NOW were not there when the last sweep
            // reconciled the DIP-15 rewind, so a sweep is owed for them; the
            // gate records that debt durably (coverage invalidation) and its
            // verdict lets THIS cycle pay it with a follow-up sweep instead
            // of leaving the money invisible until a relaunch.
            val registeredNew = backfillGate.noteAccountBuildsRegistered(report.built)
            // §17 ordering evidence: these accounts exist as of NOW, so the
            // scan's position NOW is the position they were registered at.
            // Recorded before the coverage diagnostic runs, so this pass's
            // own registrations are accounted for in this pass's verdict.
            if (report.built > 0) recordContactRegistrationHeight(walletId, identityId)
            if (report.bound) {
                logReceivalCoverageDiagnostics(walletId, identityId)
            }
            registeredNew
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn(
                "DashPay account-build drain failed; the contacts' receiving addresses stay " +
                    "unwatched until the next pass",
                t
            )
            false
        }
    }

    /**
     * Bind the app wallet into the SDK and attach its identity, if (and
     * only if) the eligibility gate passes. Never throws (see class KDoc).
     *
     * @param unlock proof of an already-completed wallet unlock; the
     *   caller owns authentication ([WalletUnlock] trust model).
     */
    suspend fun bindIfEnabled(unlock: WalletUnlock) = bindIfEnabled { unlock }

    /**
     * As [bindIfEnabled], but the unlock is produced lazily — only after
     * the flag/platform/identity eligibility checks pass — so providers
     * that derive the wallet key (scrypt, ~seconds) cost nothing while
     * the feature flags are off. A null from [unlockProvider] means "no
     * unlock available right now"; the pass is skipped and retried on the
     * next trigger.
     */
    suspend fun bindIfEnabled(unlockProvider: suspend () -> WalletUnlock?) =
        runBindPass(flagsRequired = true, unlockProvider)

    /**
     * One bind trigger; see [bindIfEnabled]. With [flagsRequired] false the pass runs even when
     * every Kotlin-SDK flag is off ([bindForSdkOnlyWriteInBackground]).
     */
    private suspend fun runBindPass(flagsRequired: Boolean, unlockProvider: suspend () -> WalletUnlock?) {
        try {
            mutex.withLock {
                // In-process wallet replacement check BEFORE honoring the
                // latch — a latch for a replaced wallet is worse than no
                // latch (it pins every consumer to the wrong SDK wallet).
                revalidateBoundWallet()
                if (completed) {
                    noteBindConfirmedForCurrentWallet()
                    // A recovery reset in this process can owe a rescan after
                    // the bind latched; the latch must not skip repaying it.
                    boundWalletIdHex?.let { repayOwedOnCompletedBind(it) }
                    return
                }
                try {
                    bindLocked(flagsRequired, unlockProvider)
                } catch (t: Throwable) {
                    if (t !is CancellationException) noteMissingMnemonic(t)
                    throw t
                } finally {
                    // Also when a LATER stage (discovery, key heal) threw: the
                    // binding itself may already match the loaded wallet, and
                    // the bind retry will not re-drive a bound wallet. After
                    // noteMissingMnemonic, which drops the bound id, this is a no-op.
                    noteBindConfirmedForCurrentWallet()
                }
            }
            // MO-995: a non-throwing pass that left the wallet bound clears
            // the retry pressure (a pass the eligibility gate skipped left
            // the id null and changes nothing either way).
            if (boundWalletIdHex != null) noteBindOutcome(failed = false)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // MO-995: a throw with no bound wallet is the stranding failure
            // class (e.g. the keystore denying the SDK's createWallet key);
            // arm the retry machinery. A throw AFTER the bind established
            // the wallet (discovery/heal) is not — those retry on their own
            // triggers and the L1 engine is not blocked on them.
            noteBindOutcome(failed = boundWalletIdHex == null, cause = t)
            // Opportunistic by contract: never break the calling flow.
            log.warn("SDK wallet binding pass failed; retry pending", t)
        }
    }

    /**
     * "no mnemonic stored" from any post-bind step means the bound SDK
     * wallet has no phrase in `WalletStorage` (an earlier bind pass died
     * between `createWallet` and the phrase persist). Retrying discovery
     * against that wallet can never succeed — the re-store lives in
     * [DashSdkService.bindAppWallet]'s already-exists recovery — so drop
     * the cached bound id, forcing the NEXT trigger through the full bind
     * pass (seed hand-off + mnemonic re-store) instead of re-failing
     * forever. The pass itself stays failed-but-retryable, never latched.
     * Caller holds [mutex].
     */
    private fun noteMissingMnemonic(t: Throwable) {
        if (!isMissingMnemonicError(t)) return
        val bound = boundWalletIdHex ?: return
        boundWalletIdHex = null
        boundWalletFingerprint = null
        log.warn(
            "SDK wallet {}… has no stored mnemonic — clearing the cached bind so the next " +
                "binding trigger re-runs the full bind pass (which re-stores the phrase)",
            bound.take(8)
        )
    }

    /**
     * The birth time handed to [DashSdkService.bindAppWallet]: the wallet
     * creation date the user picked during the restore (persisted in
     * [BlockchainServiceConfig], the same store dashj's own checkpointing
     * reads) combined with the dashj wallet's key time by
     * [sdkWalletBirthTimeSecs]. A config read failure degrades to the
     * wallet time alone — never to a value LATER than what we would
     * otherwise have used.
     */
    private suspend fun resolveBirthTimeSecs(): Long? {
        val configured = try {
            blockchainServiceConfig.getWalletCreationDate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("wallet creation date unreadable; falling back to the wallet's key time", e)
            null
        }
        return sdkWalletBirthTimeSecs(configured, walletData.wallet?.earliestKeyCreationTime)
    }

    /**
     * One pass; caller holds [mutex]. Throws freely — [runBindPass] contains the fallout. With
     * [flagsRequired] false the flag check is skipped: a write only the SDK can make binds
     * whatever the flags say ([bindForSdkOnlyWriteInBackground]).
     */
    private suspend fun bindLocked(flagsRequired: Boolean, unlockProvider: suspend () -> WalletUnlock?) {
        // 1. Flags. Read failure = off.
        if (flagsRequired && !anyFlagEnabled()) return

        // 2. Platform support is fixed per device/build.
        if (!supportsPlatform()) {
            log.info("SDK binding skipped: platform not supported on this device")
            return
        }

        // 3. Platform-user check: wire wallets that have (or are creating)
        //    an identity — OR any wallet when the shielded features are on,
        //    because shielding and the shielded-funded username creation
        //    both need a bound wallet BEFORE the first identity exists
        //    (the fresh-wallet path: fund → shield → create from pool).
        //    The L1 shadow widens the gate the same way: the shadow scan
        //    is read-only parity instrumentation over the bound seed and
        //    must run on wallets with no platform identity at all (the
        //    mainnet validation case: shadow flag on, everything else off).
        val identity = identityConfig.loadBase()
        val hasPlatformIdentity =
            identity.creationState != IdentityCreationState.NONE || identity.userId != null
        if (!hasPlatformIdentity && !shieldedFlagEnabled() && !l1ShadowFlagEnabled()) {
            log.info("SDK binding skipped: no platform identity on this wallet and shielded/L1-shadow features off")
            return
        }

        // 4. Bind the seed (skipped when a previous pass already bound it).
        val walletId = boundWalletIdHex ?: run {
            // First bind on this process: the SDK will createWallet under the
            // lock-bound master alias. Do not spend scrypt and a keystore call
            // to be told the device is locked — defer, and let the unlock
            // receiver / foreground edge run the pass (Phase 1a item 4). An
            // ALREADY bound wallet skips this: opening it needs no keystore.
            if (deviceProvablyLocked()) {
                log.info(
                    "SDK bind deferred: the device is locked and the SDK master alias is lock-bound; " +
                        "retrying on unlock / app foreground"
                )
                throw SdkBindDeferredWhileLockedException()
            }
            val unlock = unlockProvider()
            if (unlock == null) {
                log.info("SDK binding skipped: no wallet unlock available at this call site")
                return
            }
            // Record WHICH wallet this pass binds (same wallet the mnemonic
            // provider reads the seed from) so later triggers can detect an
            // in-process wallet replacement — see revalidateBoundWallet().
            val fingerprint = currentWalletFingerprint()
            // Decrypt + hand off; the words are function-local and the
            // reference dies with this call (see PlatformMnemonicProvider).
            val words = mnemonicProvider.getMnemonicWords(unlock)
            val birthTimeSecs = resolveBirthTimeSecs()
            sdkService.bindAppWallet(words, birthTimeSecs).also {
                boundWalletIdHex = it
                boundWalletFingerprint = fingerprint
            }
        }

        // 4b. Prune orphan SDK wallets. The app-side Reset Wallet clears the
        // app's own stores but NOT the SDK's Rust-side persistence, so after
        // a reset the manager can hold the OLD wallet next to the new one —
        // and every `singleOrNull()`-based bound-wallet lookup (shielded
        // runtime, L1 shadow, DashPay writes) then returns null forever
        // ("app wallet not bound to the SDK yet" observed live post-reset on
        // the S21). An orphan's seed no longer exists in this app, so it is
        // unusable by definition; removing it (removeWallet cascade) is the
        // self-heal. Best-effort: a prune failure must not fail the bind.
        // False when the first-sync record could not be checked, so no orphan was looked
        // for: the pass is then not latched as completed below, and the next trigger
        // runs the prune again (thepastaclaw on #1721).
        val orphansChecked = pruneOrphanSdkWallets(walletId)

        // 4c. One-shot migration heal: widen the SDK's address-pool windows
        // to the Rust max (1000) and invalidate the recorded backfill coverage so
        // the next gate pass REWINDS and re-matches history against the
        // widened script set. Heals the migrated-wallet frontier gap:
        // dashj (or any same-seed client) spending past the SDK's derived
        // window made the change — and every descendant transaction —
        // invisible to the scan. Best-effort and re-tried on the next bind
        // until it succeeds once; must never fail the bind.
        maybeWidenAddressWindows(walletId)

        // 5. Attach the existing on-chain identity so the SDK can derive
        //    its keys (identity index 0 — key-parity note in SdkDashPayWrites).
        val userId = identity.userId
        if (userId == null) {
            // Identity creation in flight but nothing registered on chain
            // yet — binding-only for now; a later pass (creation sets the
            // id) completes the attach. Deliberately NOT latched.
            log.info("SDK wallet bound; identity not yet registered — discovery deferred")
            return
        }
        val identityId = try {
            Identifier.from(userId).toBuffer()
        } catch (e: Exception) {
            log.warn("SDK identity discovery skipped: stored identity id is malformed")
            return
        }

        if (sdkService.isIdentityManaged(walletId, identityId)) {
            log.info("SDK wallet {}… already manages the app identity", walletId.take(8))
            // Managed is necessary but NOT sufficient: an earlier discovery
            // pass may have attached the identity while the Keystore auth
            // window was expired, leaving zero stored private keys (the
            // "no private key stored" FFI signing failure seen live). Heal
            // before latching so a later pass retries a transient failure.
            completed = healIdentityKeys(walletId, identityId) && orphansChecked
            return
        }

        // Full rescan from identity index 0 — the only index dashj creates.
        val found = sdkService.discoverIdentities(walletId, startIndex = 0)
        if (sdkService.isIdentityManaged(walletId, identityId)) {
            log.info(
                "SDK identity discovery attached the app identity to wallet {}… " +
                    "({} identity(ies) discovered)",
                walletId.take(8), found.size
            )
            // Discovery persists the PUBLIC keys; the private halves only
            // become signable once derived+stored (Phase 3f-b). Latch only
            // when nothing retryable is left.
            completed = healIdentityKeys(walletId, identityId) && orphansChecked
        } else {
            // Scan ran but did not attach our identity. This is not a key
            // mismatch: the scan looks an identity up by the key at identity
            // index 0, key index 0 (m/9'/coin'/5'/0'/0'/0'/0'), and that is
            // the key every shipped legacy client registered as the master
            // key and restored the identity by (the key-parity note in
            // SdkDashPayWrites). What is left is a lookup Platform did not
            // answer, or a stored identity id that is not this seed's. Not
            // retried in this pass: maybeRetryIdentityDiscovery and
            // rearmIdentityDiscovery scan again.
            log.warn(
                "SDK identity discovery did NOT find the app identity {}… on wallet {}… " +
                    "({} other identity(ies) discovered); SDK writes are refused, or fall back to dashj " +
                    "where a legacy writer remains",
                userId.take(8), walletId.take(8), found.size
            )
            completed = orphansChecked
        }
    }

    /**
     * Phase 3f-b: make the attached identity's private keys signable
     * ([DashSdkService.ensureIdentityKeysSignable] — the example app's
     * key-health Repair flow, run automatically). Returns whether the
     * binder may latch: true when the heal is settled (every key signable
     * or provably watch-only — deterministic, so retrying is pointless),
     * false on transient failures (expired Keystore auth window, FFI or
     * Room hiccup) so the NEXT trigger — e.g. the broadcast-service rebind
     * that runs right before a DashPay write — retries the heal without
     * re-running discovery. Never throws (binding stays non-fatal).
     */
    private suspend fun healIdentityKeys(walletId: String, identityId: ByteArray): Boolean = try {
        val report = sdkService.ensureIdentityKeysSignable(walletId, identityId)
        when {
            report.allSignable -> log.info(
                "app identity keys signable on SDK wallet {}… ({} healthy, {} repaired); " +
                    "SDK write preflight can now pass",
                walletId.take(8), report.healthy, report.repaired
            )
            report.settled -> log.warn(
                "app identity attached to SDK wallet {}… but {} of {} key(s) are watch-only " +
                    "(not derivable from this seed); SDK writes signing with those keys will " +
                    "fall back to dashj",
                walletId.take(8), report.watchOnly, report.keysChecked
            )
            else -> log.warn(
                "app identity key heal incomplete on SDK wallet {}… " +
                    "({} checked, {} failed transiently); will retry on the next binding trigger",
                walletId.take(8), report.keysChecked, report.failed
            )
        }
        report.settled
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        // A missing-mnemonic failure here needs the same full-rebind
        // treatment as one from discovery (heal derives via the resolver).
        noteMissingMnemonic(t)
        log.warn("app identity key heal failed; will retry on the next binding trigger", t)
        false
    }

    /**
     * The first-sync record ([DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET]) names one wallet,
     * the app's. One for any other wallet is removed at the bind: that wallet is about to be
     * deleted as an orphan, and the same seed restored later gets the same id and would inherit
     * the record of rows that are gone (pre-review, 2026-11-19). False when it could not be
     * read or removed.
     */
    private suspend fun dropForeignFirstSyncRecord(currentWalletId: String): Boolean = try {
        // Not get(): that answers a failed read with "nothing stored", and the orphan would then
        // be deleted with its record left behind.
        val recorded = dashPayConfig.getPreservingErrors(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET)
        if (recorded != null && recorded != currentWalletId) {
            dashPayConfig.remove(DashPayConfig.SDK_L1_FIRST_SYNC_DONE_WALLET)
            log.info("first-sync record of another SDK wallet ({}…) removed", recorded.take(8))
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not check the first-sync record against the bound wallet", t)
        false
    }

    /**
     * See step 4b in [bindLocked]. Never throws. False when the first-sync record could not
     * be checked and the orphans were therefore left alone.
     */
    private suspend fun pruneOrphanSdkWallets(currentWalletId: String): Boolean {
        // Before any orphan is deleted; without it nothing is, and the next bind tries again.
        if (!dropForeignFirstSyncRecord(currentWalletId)) return false
        val orphans = try {
            sdkService.loadedWalletIds().filter { it != currentWalletId }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("orphan-wallet scan failed; skipping prune", t)
            return true
        }
        for (orphan in orphans) {
            try {
                sdkService.removeAppWallet(orphan)
                log.warn(
                    "removed orphan SDK wallet {}… left behind by an earlier app wallet " +
                        "(reset/wipe does not clear SDK-side persistence)",
                    orphan.take(8)
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                log.warn("failed to remove orphan SDK wallet {}…; will retry next bind pass", orphan.take(8), t)
            }
        }
        return true
    }

    /**
     * Step 4c — the address-window widening, EVERY bind, plus the one-shot
     * migration heal on top of it.
     *
     * The widening ([DashSdkService.widenAddressWindows]) raises the SDK
     * wallet's standard-family gap limits (BIP44, BIP32, CoinJoin) to the Rust
     * max (1000). It is applied on
     * every bind because the Rust side keeps `gap_limit` in memory only —
     * no changeset, no persistence — so every fresh process, and every
     * re-created SDK wallet, comes up at the defaults (30 for BIP44, 100 for
     * CoinJoin). It used to run once per heal version; on 2026-09-23 and
     * 2026-09-25 (plan §39.10) a process killed mid-scan resumed at those
     * defaults, and the outputs paid to change addresses the killed session
     * had derived past `used + 30` were never rediscovered — a fund loss
     * that only the now-removed committed-range sweep (rust-dashcore#1016)
     * used to mask. Idempotent and cheap (three FFI calls, deriving only up
     * to the window), and it runs here, before the engine starts, so the
     * resumed scan runs at the same width as the killed one.
     *
     * The HEAL — the retroactive part — stays once per version: on the
     * first successful widening it arms the SPV watermark rewind to birth
     * and invalidates the recorded DIP-15 backfill coverage, so the re-scan
     * matches history against the widened script set (the same-seed-client
     * frontier gap observed in the field). Guarded by
     * [DashPayConfig.SDK_GAP_WIDENED_VERSION]; a failed attempt records
     * nothing and retries on the next bind. Never throws — the bind must
     * survive this step failing.
     *
     * A failed WIDENING leaves a debt (review, 2026-09-27): the bind goes on,
     * the engine scans that session at the default windows, and on a wallet
     * that healed long ago the next launch's successful widening would skip
     * the heal — so outputs beyond the default window in the blocks that
     * session scanned would never be looked at again. The failure is
     * recorded ([DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED]) and the next
     * successful widening arms the SPV rescan before clearing it. The rewind
     * target is the wallet's birth: the app does not know where the failed
     * session's scan began, and the Rust side never moves the watermark
     * forward, so over-arming costs a re-scan but never skips a block.
     */
    private suspend fun maybeWidenAddressWindows(walletIdHex: String) = wideningMutex.withLock {
        maybeWidenAddressWindowsLocked(walletIdHex)
    }

    private suspend fun maybeWidenAddressWindowsLocked(walletIdHex: String) {
        var widened = false
        try {
            widened = sdkService.widenAddressWindows(walletIdHex)
            if (!widened) {
                log.warn(
                    "address-window widening did not complete; this session scans at the default " +
                        "windows — a rescan is owed to the next successful widening"
                )
                noteWideningFailed(walletIdHex)
                // A recovery reset's rewind is mandatory: arm it now at the
                // default windows, keeping the widening's debt.
                repayBeforeScan(walletIdHex, widened = false)
                return
            }
            // Wide windows: nothing this session scans can be missed.
            widenedWalletIdHex = walletIdHex
            healAddressPoolHoles(walletIdHex)
            val done = dashPayConfig.get(DashPayConfig.SDK_GAP_WIDENED_VERSION) ?: 0
            if (done >= GAP_WIDEN_HEAL_VERSION) {
                // Windows re-applied; the heal already ran. Pay a rescan an
                // earlier session's failed widening or a recovery reset left
                // owed, if any.
                repayOwedRescans(walletIdHex, widened = true)
                return
            }
            // Retroactivity: rewind the SPV filter watermark to the wallet's
            // birth DIRECTLY, not only via the DashPay backfill gate — the
            // gate's rewind rides the contact-provisioning pass, which never
            // runs on a wallet without a platform identity, and the frontier
            // gap does not require one. Double-arming on identity wallets is
            // harmless: the Rust side never moves the watermark forward.
            //
            // The arm is only in SDK memory (review, 2026-10-02), and the
            // version recorded below suppresses another heal: the rewind is
            // owed DURABLY first, as a wide-window debt, and paid like any
            // other ([repayOwedRescans]), which keeps it, and any recovery
            // debt, until the rewind is known to have been persisted.
            if (!recordWidenRescanOwed()) {
                log.warn("address-window heal: its rescan could not be owed; will retry next bind")
                return
            }
            if (!repayOwedRescans(walletIdHex, widened = true)) {
                log.warn("address-window heal: rescan arm failed; will retry next bind")
                return
            }
            // Invalidate the coverage record LAST, only after the windows
            // provably widened: the forced rewind is only worth its ~full
            // re-scan when the wider script set is in place to profit.
            dashPayConfig.remove(DashPayConfig.DASHPAY_BACKFILL_COVERED_FLOOR)
            dashPayConfig.remove(DashPayConfig.DASHPAY_BACKFILL_COMPLETED_THROUGH)
            dashPayConfig.remove(DashPayConfig.DASHPAY_BACKFILL_CONTACT_FINGERPRINT)
            dashPayConfig.remove(DashPayConfig.DASHPAY_BACKFILL_COVERAGE_OBSERVED)
            dashPayConfig.set(DashPayConfig.SDK_GAP_WIDENED_VERSION, GAP_WIDEN_HEAL_VERSION)
            // The heal's rewind to birth, at wide windows, covers any owed
            // rescan too, a failed widening's and a recovery reset's; they
            // clear once that rewind is durable, not here.
            log.info(
                "address-window heal v{} applied on {}…: gaps widened, backfill coverage " +
                    "invalidated — next gate pass rewinds with the widened script set",
                GAP_WIDEN_HEAL_VERSION, walletIdHex.take(8)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("address-window heal failed; will retry next bind", t)
            if (!widened) {
                noteWideningFailed(walletIdHex)
                repayBeforeScan(walletIdHex, widened = false)
            }
        }
    }

    /**
     * The widening failed: record the owed rescan. If even that cannot be
     * persisted, nothing is noted, and [ensureScanMayAdvance] holds the SPV
     * scan until one of the two succeeds.
     */
    private suspend fun noteWideningFailed(walletIdHex: String) {
        if (recordWidenRescanOwed()) debtRecordedWalletIdHex = walletIdHex
    }

    /**
     * After a successful widening: persist the rows the widening derived in
     * memory only ([DashSdkService.backfillAddressPoolHoles]), and owe the
     * rescan that recovers payments to the holes those rows fill.
     *
     * The rows reach the engine only on its next load, so a rescan armed in
     * the process that filled them would scan with the same holed pool. The
     * process that fills holes records its token
     * ([DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING]); the first bind in a
     * later process finds no holes left, and turns the token into a widening
     * debt ([recordWidenRescanOwed]), which the caller's next repay arms as a
     * rewind to birth at the wide windows before the scan advances. Holes
     * found again re-record the token, so the rescan never runs against a
     * pool still missing rows.
     *
     * On a wallet created in this process, the SDK may not yet have written
     * its accounts' initial rows when this runs right after the widening:
     * the backfill finds no pool to extend
     * ([AddressPoolBackfillResult.poolsPending]), and the window would stay
     * unpersisted until the next launch found it as holes and owed a full
     * rescan for nothing. So a pending pool schedules
     * [retryAddressPoolBackfill] in this process. Caller holds
     * [wideningMutex]. Never throws except cancellation: a failed repair
     * retries on the next bind.
     */
    private suspend fun healAddressPoolHoles(walletIdHex: String) {
        val result = backfillAddressPoolOnce(walletIdHex) ?: return
        if (result.poolsPending > 0) retryAddressPoolBackfill(walletIdHex)
    }

    /**
     * One backfill pass and its rescan bookkeeping (see
     * [healAddressPoolHoles]). Null when the pass failed. Caller holds
     * [wideningMutex]. Never throws except cancellation.
     */
    private suspend fun backfillAddressPoolOnce(walletIdHex: String): AddressPoolBackfillResult? = try {
        val result = sdkService.backfillAddressPoolHoles(walletIdHex) { holes ->
            // Durable before the first hole is filled: a filled hole can never
            // be found again, so an obligation lost after the commit (process
            // death, a failed write) would be lost for good.
            try {
                dashPayConfig.set(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING, processToken)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.warn("address-pool backfill: could not owe the rescan for {} holes; leaving them unfilled", holes, t)
                false
            }
        }
        if (result != null) owePoolHolesRescan(walletIdHex, result)
        result
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("address-pool backfill failed; will retry next bind", t)
        null
    }

    private suspend fun owePoolHolesRescan(walletIdHex: String, result: AddressPoolBackfillResult) {
        if (result.holesFilled > 0) {
            // The token was recorded before the rows were written.
            log.warn(
                "address-pool backfill on {}…: {} rows inserted, {} of them holes the engine loaded " +
                    "without; a rescan is owed once the wallet reloads",
                walletIdHex.take(8), result.inserted, result.holesFilled
            )
            return
        }
        if (result.inserted > 0) {
            log.info(
                "address-pool backfill on {}…: persisted {} rows of the widened window",
                walletIdHex.take(8), result.inserted
            )
        }
        val pending = dashPayConfig.get(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING) ?: return
        if (pending == processToken) return
        if (!recordWidenRescanOwed()) {
            log.warn("address-pool backfill: could not owe the rescan for the filled holes; will retry next bind")
            return
        }
        dashPayConfig.remove(DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING)
        log.info(
            "address-pool backfill on {}…: the healed pool is loaded; rescan to birth owed to recover " +
                "payments to the filled holes",
            walletIdHex.take(8)
        )
    }

    /** The in-process retry [healAddressPoolHoles] schedules; one at a time. */
    @Volatile
    private var addressPoolBackfillRetry: Job? = null

    /**
     * Re-run the backfill every [backfillRetryDelayMs] until no widened pool
     * is pending, at most [ADDRESS_POOL_BACKFILL_RETRY_ATTEMPTS] times. It
     * stops early when the wallet it widened is no longer this process's
     * widened wallet (re-created or replaced). A pass that comes after the
     * scan has persisted rows above the window cannot owe a needless
     * rescan: the backfill counts holes only below the pool as the wallet
     * loaded it, which for a pool that had no rows is nothing.
     */
    private fun retryAddressPoolBackfill(walletIdHex: String) {
        if (addressPoolBackfillRetry?.isActive == true) return
        log.info("address-pool backfill on {}…: widened pools not stored yet; retrying", walletIdHex.take(8))
        addressPoolBackfillRetry = scope.launch {
            repeat(ADDRESS_POOL_BACKFILL_RETRY_ATTEMPTS) {
                delay(backfillRetryDelayMs)
                val result = wideningMutex.withLock {
                    if (widenedWalletIdHex != walletIdHex) {
                        log.info("address-pool backfill retry on {}…: wallet no longer widened; stopping", walletIdHex.take(8))
                        return@launch
                    }
                    backfillAddressPoolOnce(walletIdHex)
                }
                if (result != null && result.poolsPending == 0) {
                    log.info("address-pool backfill retry on {}…: every widened pool stored", walletIdHex.take(8))
                    return@launch
                }
            }
            log.warn(
                "address-pool backfill on {}…: widened pools still not stored after {} retries; the next " +
                    "bind backfills them",
                walletIdHex.take(8), ADDRESS_POOL_BACKFILL_RETRY_ATTEMPTS
            )
        }
    }

    /** Persist the owed-rescan flag; false (logged) when the write failed. Never throws except cancellation. */
    private suspend fun recordWidenRescanOwed(): Boolean = try {
        dashPayConfig.set(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED, true)
        // A wide-window arm made before this debt does not pay it: the debt
        // needs a fresh rewind with the wide script set.
        owedRescanArmedInProcess = owedRescanArmedInProcess?.copy(wide = false)
        readArmedOwedRescan()?.takeIf { it.wide }?.let { writeArmedOwedRescan(it.copy(wide = false)) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not record the owed address-window rescan", t)
        false
    }

    /**
     * Serializes the address-window widening with the SPV scan-start gate
     * (review, 2026-09-29): a start that arrives while a bind pass is still
     * widening waits for that outcome instead of slipping past it.
     */
    private val wideningMutex = Mutex()

    /**
     * The SDK wallet whose windows THIS process has widened. The Rust side
     * keeps gap limits in memory only, so a new process, or a re-created
     * wallet ([resetForWalletRecreation]), starts at the defaults again.
     */
    @Volatile
    private var widenedWalletIdHex: String? = null

    /**
     * The SDK wallet for which a failed widening's rescan debt is durably
     * recorded in this process, so its scan may advance at the default windows.
     */
    @Volatile
    private var debtRecordedWalletIdHex: String? = null

    /**
     * The SPV scan-start gate (review, 2026-09-28 and 2026-09-29). The scan may
     * advance only once, in this process, the wallet's windows are widened or a
     * failed widening's rescan debt is durably recorded; otherwise outputs
     * beyond the default windows in the blocks it scans could be lost for good.
     *
     * The gate does not wait for a bind pass: widening needs only the loaded
     * wallet, not the seed, so the gate widens here itself when nothing has
     * yet, and falls back to recording the debt. It shares [wideningMutex]
     * with the bind's own widening, so a start during that step sees its
     * outcome. False only when widening and the debt write both fail; the
     * engine start then retries later. Never throws except cancellation.
     *
     * Once the windows are wide, a recorded rescan debt (a recovery reset's,
     * or an earlier session's failed widening) is repaid here before the scan
     * may advance (review, 2026-10-02): a recovery reset in a process whose
     * wallet is already bound and widened has no later bind pass to pay it,
     * so a failed arm holds the scan instead of letting it resume from the
     * old watermark. At narrow windows a failed widening's own debt is left
     * to the next successful widening, as before, but a recovery reset's
     * rewind is mandatory (review, 2026-10-02, second pass): it is armed at
     * the default windows before the scan may advance, with the widening's
     * debt kept so a later successful widening rescans again with the wider
     * script set; a failed arm holds the scan.
     */
    suspend fun ensureScanMayAdvance(walletIdHex: String): Boolean = wideningMutex.withLock {
        if (widenedWalletIdHex == walletIdHex) {
            return@withLock repayBeforeScan(walletIdHex, widened = true)
        }
        if (debtRecordedWalletIdHex == walletIdHex) {
            return@withLock repayBeforeScan(walletIdHex, widened = false)
        }
        val widened = try {
            sdkService.widenAddressWindows(walletIdHex)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("scan gate: address-window widening failed", t)
            false
        }
        if (widened) {
            widenedWalletIdHex = walletIdHex
            log.info("scan gate: address windows widened on {}… before the SPV start", walletIdHex.take(8))
            healAddressPoolHoles(walletIdHex)
            return@withLock repayBeforeScan(walletIdHex, widened = true)
        }
        if (recordWidenRescanOwed()) {
            debtRecordedWalletIdHex = walletIdHex
            log.warn(
                "scan gate: widening failed on {}…; its rescan is owed and recorded, so the scan may " +
                    "advance at the default windows once any owed recovery rewind is armed",
                walletIdHex.take(8)
            )
            return@withLock repayBeforeScan(walletIdHex, widened = false)
        }
        log.warn(
            "scan gate: holding the SPV scan — the address windows are still narrow and the owed " +
                "rescan cannot be recorded, so advancing now could lose outputs beyond the default windows"
        )
        false
    }

    /**
     * The SDK half of a reset that must rewind the SPV filter watermark to
     * birth: a backup-recovered wallet's owed reset, and the user-facing
     * Settings → Rescan Blockchain. [DashSdkService.armSpvRescan] rewinds
     * only the in-memory checkpoint, and both resets are followed by a
     * teardown that stops the engines (and, for a rescan, clears databases
     * only the replay refills), so the rescan is owed durably
     * ([DashPayConfig.SDK_RECOVERY_RESCAN_OWED]): [ensureScanMayAdvance]
     * holds the scan until the rewind to birth is armed, and the bind's
     * widening step repays it too. It clears only once the rewind is durable
     * ([repayOwedRescans]), and any arm made before this call is discarded. When this process
     * already widened a bound wallet, it is paid at once. Every arm, now or
     * deferred, starts from [resolveBirthTimeSecs] (so a wallet-creation date
     * the user picked on the rescan dialog is honoured) and starts the
     * last-known-balance persist hold ([DashSdkService.spvRescanArmedWithin]).
     *
     * This debt is kept apart from a failed widening's best-effort
     * [DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED] (review, 2026-10-02, second
     * pass): sharing that flag let a scan at narrow windows advance from the
     * previous watermark with the recovery's rewind never armed.
     *
     * Returns whether the debt is recorded and, when this process already
     * widened the wallet, paid; false when the write failed or the immediate
     * arm failed (review, 2026-10-02). In the latter case the debt stays
     * recorded, so the caller keeps the reset pending (a rescan keeps its
     * databases), and [ensureScanMayAdvance] holds the scan until it is
     * repaid. Never throws except cancellation.
     */
    suspend fun oweSpvRescanForReset(): Boolean = wideningMutex.withLock {
        try {
            dashPayConfig.set(DashPayConfig.SDK_RECOVERY_RESCAN_OWED, true)
            // An arm made before this reset does not pay it.
            owedRescanArmedInProcess = null
            dashPayConfig.remove(DashPayConfig.SDK_OWED_RESCAN_ARMED)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("SDK reset: could not record the owed SDK rescan", t)
            return@withLock false
        }
        try {
            val walletIdHex = boundWalletIdHex ?: sdkService.loadedWalletIds().singleOrNull()
            if (walletIdHex != null && walletIdHex == widenedWalletIdHex) {
                repayOwedRescans(walletIdHex, widened = true)
            } else {
                // The scan gate arms it before any scan of this wallet.
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("SDK reset: immediate rescan arm failed; the debt stays owed", t)
            false
        }
    }

    /**
     * Repay recorded debts on the completed-bind fast path: everything on a
     * wallet this process widened, the recovery rewind (at the default
     * windows) on one whose widening failed. Never throws except cancellation.
     */
    private suspend fun repayOwedOnCompletedBind(walletIdHex: String) {
        wideningMutex.withLock {
            when (walletIdHex) {
                widenedWalletIdHex -> repayBeforeScan(walletIdHex, widened = true)
                debtRecordedWalletIdHex -> repayBeforeScan(walletIdHex, widened = false)
            }
        }
    }

    /** [repayOwedRescans] for the scan gate: false (hold) on any failure. Caller holds [wideningMutex]. */
    private suspend fun repayBeforeScan(walletIdHex: String, widened: Boolean): Boolean = try {
        repayOwedRescans(walletIdHex, widened).also { repaid ->
            if (!repaid) log.warn("scan gate: holding the SPV scan until the owed rescan is armed")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("scan gate: holding the SPV scan — the owed rescan could not be checked or armed", t)
        false
    }

    /**
     * Arm the owed rescan; a failed arm keeps every debt. True when nothing
     * payable was owed or the rescan is armed (now, or earlier in this
     * process).
     *
     * At wide windows ([widened]) one rewind to birth pays both debts. At the
     * default windows only the mandatory recovery rewind is armed, and a
     * failed widening's debt is recorded (or kept) first, so the next
     * successful widening rescans again with the wider script set; the
     * widening debt alone is left to that widening.
     *
     * A successful arm does NOT clear the debts (review, 2026-10-02):
     * [DashSdkService.armSpvRescan] rewinds the SDK's checkpoint in memory
     * only, and a process that dies before the filter loop persists progress
     * forgets the rewind. The debts stay set, with an [ArmedOwedRescan]
     * record of what the arm was measured against, until
     * [settleArmedOwedRescanIfDurable] sees the durable watermark at or below
     * the rewind target, or below where it stood at the arm. Until then:
     * - this process does not arm again (the in-memory rewind stands, and
     *   re-arming would restart a replay already under way and extend the
     *   last-known-balance hold);
     * - a later process finds the debts still owed and arms again.
     *
     * Only durable confirmation clears a debt (review, PR #1576): an arm count
     * measures arms that succeeded in memory, not replays that completed, so
     * giving up after N of them dropped a mandatory recovery that ten
     * terminated processes never made durable, and opened the scan at the old
     * watermark. Every start that owes a debt therefore arms it again, and
     * the scan never advances in a process where it is owed but not armed.
     * What is bounded is the noise: once the record shows
     * [OWED_RESCAN_ARMS_BEFORE_REPORT] unconfirmed arms, the next arm in each
     * process is reported once as a non-fatal ([reportUnconfirmedOwedRescan]).
     */
    private suspend fun repayOwedRescans(walletIdHex: String, widened: Boolean): Boolean {
        settleArmedOwedRescanIfDurable(walletIdHex)
        val recoveryOwed = dashPayConfig.get(DashPayConfig.SDK_RECOVERY_RESCAN_OWED) == true
        val wideningOwed = dashPayConfig.get(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED) == true
        if (widened) {
            if (!recoveryOwed && !wideningOwed) return true
        } else {
            if (!recoveryOwed) return true
            // Durable BEFORE the recovery rewind is armed: a rescan at the
            // default windows still owes one at the wider windows.
            if (!recordWidenRescanOwed()) return false
        }
        // What this arm must pay: the widening debt only at wide windows.
        val needsWide = widened && wideningOwed
        val inProcess = owedRescanArmedInProcess
        if (inProcess != null && inProcess.walletIdHex == walletIdHex && (inProcess.wide || !needsWide)) {
            return true
        }
        val previous = readArmedOwedRescan()?.takeIf { it.walletIdHex == walletIdHex }
        val birthTimeSecs = resolveBirthTimeSecs()
        val preArmHeight = sdkService.durableSpvSyncedHeight(walletIdHex)
        if (!sdkService.armSpvRescan(walletIdHex, birthTimeSecs)) {
            log.warn("owed SDK rescan: arm failed; the debt stays owed")
            return false
        }
        val armed = ArmedOwedRescan(
            walletIdHex = walletIdHex,
            preArmHeight = preArmHeight,
            targetHeight = sdkService.spvRescanTargetHeight(birthTimeSecs),
            wide = widened,
            arms = saturatingIncrement(previous?.arms ?: 0)
        )
        owedRescanArmedInProcess = armed
        writeArmedOwedRescan(armed)
        log.info(
            "owed SDK rescan armed on {}… at the {} windows ({}; durable watermark {}, target {}, arm {}): " +
                "the debt stays owed until the rewind is durable",
            walletIdHex.take(8),
            if (widened) "widened" else "default",
            if (recoveryOwed) "a recovery reset owed it" else "an earlier session scanned at the default windows",
            preArmHeight, armed.targetHeight, armed.arms
        )
        if (armed.arms > OWED_RESCAN_ARMS_BEFORE_REPORT) reportUnconfirmedOwedRescan(armed, recoveryOwed)
        if (!settleArmedOwedRescanIfDurable(walletIdHex)) watchArmedOwedRescan(walletIdHex)
        return true
    }

    /** One report per process of an owed rescan that keeps going unconfirmed. */
    private val unconfirmedOwedRescanReported = AtomicBoolean(false)

    /**
     * The debt stays owed and was armed again; this only makes a rewind that
     * never becomes durable visible, once per process, instead of giving the
     * debt up. Never throws.
     */
    private fun reportUnconfirmedOwedRescan(armed: ArmedOwedRescan, recoveryOwed: Boolean) {
        if (!unconfirmedOwedRescanReported.compareAndSet(false, true)) return
        val message = "owed SDK rescan on ${armed.walletIdHex.take(8)}… armed ${armed.arms} times without the " +
            "durable watermark confirming the rewind (pre-arm ${armed.preArmHeight}, target ${armed.targetHeight}, " +
            "${if (recoveryOwed) "recovery reset" else "widening"} debt); still owed and re-armed"
        log.error(message)
        try {
            reportNonFatal(UnconfirmedOwedRescanException(message))
        } catch (t: Throwable) {
            log.warn("could not report the unconfirmed owed rescan", t)
        }
    }

    /**
     * Clear the debts an armed rewind paid once the SDK's DURABLE watermark
     * proves the rewind survives a restart: at or below the rewind target
     * (the arm was a no-op or the persisted replay sits there), or below the
     * height it stood at when armed (the filter loop consumed the rewind and
     * persisted replay progress, which a restart resumes). Any other reading,
     * including an unknown one, keeps the debts. Caller holds [wideningMutex].
     * Never throws except cancellation.
     *
     * A watermark that climbed back ABOVE the pre-arm height is deliberately
     * not taken as proof: it cannot be told apart from an in-flight batch
     * persisting forward before the rewind was consumed. It only happens when
     * the replay is shorter than one watch interval, so re-arming it is cheap.
     */
    private suspend fun settleArmedOwedRescanIfDurable(walletIdHex: String): Boolean = try {
        val armed = readArmedOwedRescan()?.takeIf { it.walletIdHex == walletIdHex }
        val durable = armed?.let { sdkService.durableSpvSyncedHeight(walletIdHex) }
        if (armed == null || durable == null || !armed.isConfirmedBy(durable)) {
            false
        } else {
            clearPaidOwedRescans(paidWide = armed.wide)
            log.info(
                "owed SDK rescan on {}… is durable (watermark {}, pre-arm {}, target {}): debt cleared",
                walletIdHex.take(8), durable, armed.preArmHeight, armed.targetHeight
            )
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("owed SDK rescan: could not confirm the armed rewind; the debt stays owed", t)
        false
    }

    /** Clear what a durable rewind paid: the recovery debt, and the widening debt when wide. */
    private suspend fun clearPaidOwedRescans(paidWide: Boolean) {
        if (paidWide) dashPayConfig.remove(DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED)
        dashPayConfig.remove(DashPayConfig.SDK_RECOVERY_RESCAN_OWED)
        dashPayConfig.remove(DashPayConfig.SDK_OWED_RESCAN_ARMED)
        owedRescanArmedInProcess = null
    }

    /** The persisted arm record; null when absent or unreadable (both mean "arm again"). */
    private suspend fun readArmedOwedRescan(): ArmedOwedRescan? = try {
        ArmedOwedRescan.decode(dashPayConfig.get(DashPayConfig.SDK_OWED_RESCAN_ARMED))
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("could not read the armed owed-rescan record", t)
        null
    }

    /** Best effort: without the record, the debts stay owed and a later process arms again. */
    private suspend fun writeArmedOwedRescan(armed: ArmedOwedRescan) {
        try {
            dashPayConfig.set(DashPayConfig.SDK_OWED_RESCAN_ARMED, armed.encode())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("could not record the armed owed rescan; a later start arms it again", t)
        }
    }

    /**
     * The owed rescan armed in THIS process, so it is not armed again here.
     * In memory on purpose: it is exactly as durable as the SDK's rewind.
     */
    @Volatile
    private var owedRescanArmedInProcess: ArmedOwedRescan? = null

    private val owedRescanWatchRunning = AtomicBoolean(false)

    /**
     * Poll the durable watermark after an arm until the rewind is confirmed
     * durable and the debts clear. The SDK persists the rewound progress a
     * filter-loop tick and a changeset batch after the arm (9–60 s observed),
     * and nothing else would look again before the next start. Bounded; when
     * it gives up, the debts stay owed for the next start.
     */
    private fun watchArmedOwedRescan(walletIdHex: String) {
        if (!owedRescanWatchRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                repeat(OWED_RESCAN_WATCH_MAX_POLLS) {
                    delay(owedRescanWatchIntervalMs)
                    val settled = wideningMutex.withLock {
                        owedRescanArmedInProcess?.walletIdHex != walletIdHex ||
                            settleArmedOwedRescanIfDurable(walletIdHex)
                    }
                    if (settled) return@launch
                }
                log.info(
                    "owed SDK rescan watch on {}… gave up after {} polls; the debt stays owed for the next start",
                    walletIdHex.take(8), OWED_RESCAN_WATCH_MAX_POLLS
                )
            } finally {
                owedRescanWatchRunning.set(false)
            }
        }
    }

    // ── Bounded identity-discovery retry (restore safety net) ─────────

    /** Attempts made by [maybeRetryIdentityDiscovery] this process. */
    @Volatile
    private var discoveryRetryAttempts = 0

    /** Wall-clock ms before which [maybeRetryIdentityDiscovery] must not fire again. */
    @Volatile
    private var discoveryRetryNextAtMs = 0L

    /** One exhaustion WARN per process, not one per sync tick. */
    @Volatile
    private var discoveryRetryExhaustedLogged = false

    /** Latched once the identity is observed managed — the retry loop's clean stop. */
    @Volatile
    private var discoveryRetrySettled = false

    /**
     * A [rearmIdentityDiscovery] request not applied yet. The request is made while a bind pass
     * may hold [mutex] (a publication starts that pass just before it is refused), so it is kept
     * here and applied by whoever holds the lock next ([applyDiscoveryRearm]).
     */
    @Volatile
    private var discoveryRearmRequested = false

    /**
     * Starts the retry over for whatever wallet is bound next. Its state answers for one bound
     * wallet: "the identity is managed" and the attempts already spent say nothing about a wallet
     * that replaced it, or about the same wallet after its rows were re-created. Kept across such
     * a change, a stale "settled" would stop both [maybeRetryIdentityDiscovery] and
     * [rearmIdentityDiscovery] for good. Caller holds [mutex].
     */
    private fun resetDiscoveryRetry() {
        discoveryRetryAttempts = 0
        discoveryRetryNextAtMs = 0L
        discoveryRetryExhaustedLogged = false
        discoveryRetrySettled = false
        discoveryRearmRequested = false
    }

    /**
     * Bounded app-side retry for a FAILED registration-time identity
     * discovery — the restore incident's safety net.
     *
     * The Rust wallet registration runs a best-effort identity sync whose
     * failure is logged and swallowed ("Identity discovery failed during
     * wallet registration; callers can retry via
     * PlatformWallet::identity().discover()"). On the field restore it
     * failed with "External signable wallet has no private key" — the
     * signer was not attached yet at registration time — and NOTHING ever
     * retried: the app then polled REQUESTED_NAME_CHECKING for 44 minutes
     * with no contact sync, because the SDK wallet never managed the
     * identity. (The bind pass's own discovery can latch [completed] on a
     * not-found scan, so binding triggers do not recover this state
     * either.)
     *
     * Called on every platform-sync pass ([PlatformSyncService.updateContactRequests]).
     * Fires only while ALL of:
     * - a bind pass has handed the seed to the SDK ([boundWalletIdHex] set
     *   — the post-unlock condition: the mnemonic resolver / signer the
     *   registration-time discovery lacked is attached now);
     * - the app has a stored identity id;
     * - the SDK wallet does NOT manage it (the restored-but-undiscovered
     *   state);
     * - fewer than [DISCOVERY_RETRY_MAX_ATTEMPTS] attempts were made, and
     *   the capped-exponential backoff window has elapsed.
     *
     * Each attempt re-runs the full [DashSdkService.discoverIdentities]
     * scan from index 0 and, on attach, heals the identity keys the same
     * way the bind pass does. Bounded on purpose: a genuinely-absent
     * identity (deterministic scan miss) stops costing Platform queries
     * after the cap — the boundedness IS the permanent-error stop, since
     * the app cannot reliably tell a signer-gap miss from a real one.
     * Never throws; a thrown scan counts as an attempt and retries on the
     * next pass. Surgical safety net until the Rust-side ordering fix
     * (attach the signer before the registration-time sync) lands.
     *
     * @return whether THIS call attached the identity — the caller's cue to
     *   drive the work that was blocked on it (contact sync) immediately
     *   rather than on the next 15 s tick. False for every no-op, every
     *   still-unmanaged attempt and every failure.
     */
    suspend fun maybeRetryIdentityDiscovery(): Boolean {
        try {
            if (discoveryRetrySettled) return false
            // Everything below runs under the lock: which wallet is bound, whether it manages
            // the identity, and the state written from that answer. A reset for a re-created
            // or replaced wallet takes the same lock, so an answer about the old wallet is
            // never written over the reset. A bind pass owns the lock while it runs its own
            // discovery: don't pile a concurrent scan on top, the next sync tick re-checks.
            if (!mutex.tryLock()) return false
            try {
                val walletId = boundWalletIdHex ?: return false
                val userId = identityConfig.loadBase().userId ?: return false
                val identityId = try {
                    Identifier.from(userId).toBuffer()
                } catch (e: Exception) {
                    return false // malformed stored id — nothing a retry can do
                }
                if (sdkService.isIdentityManaged(walletId, identityId)) {
                    discoveryRetrySettled = true
                    discoveryRearmRequested = false
                    if (discoveryRetryAttempts > 0) {
                        log.info("identity-discovery retry: identity now managed; standing down")
                    }
                    return false
                }
                applyDiscoveryRearm()
                if (discoveryRetryAttempts >= DISCOVERY_RETRY_MAX_ATTEMPTS) {
                    if (!discoveryRetryExhaustedLogged) {
                        discoveryRetryExhaustedLogged = true
                        log.warn(
                            "identity-discovery retry exhausted after {} attempts: the SDK wallet " +
                                "still does not manage the app identity — SDK DashPay/contact " +
                                "features stay degraded until a refused SDK-only write asks for " +
                                "another scan, or the next process start",
                            DISCOVERY_RETRY_MAX_ATTEMPTS
                        )
                    }
                    return false
                }
                if (now() < discoveryRetryNextAtMs) return false
                val attempt = ++discoveryRetryAttempts
                discoveryRetryNextAtMs = now() + discoveryRetryDelayMs(attempt)
                log.info(
                    "identity-discovery retry {}/{}: registration-time discovery failed and the " +
                        "SDK wallet {}… does not manage identity {}…; re-running the scan " +
                        "(signer/resolver attached now)",
                    attempt, DISCOVERY_RETRY_MAX_ATTEMPTS, walletId.take(8), userId.take(8)
                )
                // From here the scan may attach the identity, and an attached identity signs
                // nothing until its keys are stored. Only a bind pass heals them afterwards, and
                // a latched pass does nothing. So the bind latch is dropped before the scan and
                // put back only once the outcome is settled: no identity attached, or its keys
                // stored. A pass that is cancelled or throws in the scan or in the heal, or
                // whose heal could not store the keys now (a locked device, an expired Keystore
                // window), leaves the latch dropped, and the next bind trigger heals. Otherwise
                // the identity would be managed and unable to sign until the next process start.
                val bindWasLatched = completed
                completed = false
                val found = sdkService.discoverIdentities(walletId, startIndex = 0)
                if (sdkService.isIdentityManaged(walletId, identityId)) {
                    log.info(
                        "identity-discovery retry {} SUCCEEDED: identity attached to wallet {}… " +
                            "({} identity(ies) discovered); healing keys",
                        attempt, walletId.take(8), found.size
                    )
                    if (healIdentityKeys(walletId, identityId)) {
                        completed = bindWasLatched
                    }
                    discoveryRetrySettled = true
                    discoveryRearmRequested = false
                    return true
                } else {
                    completed = bindWasLatched
                    log.warn(
                        "identity-discovery retry {}/{}: scan ran ({} identity(ies)) but the app " +
                            "identity is still not managed; next attempt in {}ms",
                        attempt, DISCOVERY_RETRY_MAX_ATTEMPTS, found.size,
                        discoveryRetryNextAtMs - now()
                    )
                }
            } finally {
                mutex.unlock()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("identity-discovery retry attempt failed; will retry on a later sync pass", t)
        }
        return false
    }

    /**
     * Gives [maybeRetryIdentityDiscovery] one more attempt after it used up its own.
     *
     * Called when a write that only the SDK can make was refused before it was sent. If the
     * reason is that the SDK wallet does not manage the app identity, and the bounded retry gave
     * up during an outage, nothing else in this process looks for the identity again: the write
     * would be refused until the next process start.
     *
     * The retry stays bounded. One refused write buys one scan, and that scan still waits for the
     * backoff window the last attempt set, so scans are never closer together than
     * [DISCOVERY_RETRY_MAX_DELAY_MS]. Nothing changes while attempts are left or once the
     * identity was seen managed.
     *
     * The request is not lost while a bind pass or a scan holds the lock. The publication that
     * is refused starts a bind pass just before, so the lock is often taken at this moment; the
     * request is kept and applied by the next [maybeRetryIdentityDiscovery].
     *
     * @return whether another attempt was granted by this call. False also when the request was
     *   only kept for later.
     */
    fun rearmIdentityDiscovery(): Boolean {
        if (discoveryRetrySettled) return false
        discoveryRearmRequested = true
        if (!mutex.tryLock()) return false
        try {
            return applyDiscoveryRearm()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Applies a kept [rearmIdentityDiscovery] request: one more attempt if the retry had used up
     * its own, nothing otherwise. Caller holds [mutex].
     */
    private fun applyDiscoveryRearm(): Boolean {
        if (!discoveryRearmRequested) return false
        discoveryRearmRequested = false
        if (discoveryRetryAttempts < DISCOVERY_RETRY_MAX_ATTEMPTS) return false
        discoveryRetryAttempts = DISCOVERY_RETRY_MAX_ATTEMPTS - 1
        discoveryRetryExhaustedLogged = false
        log.info(
            "identity-discovery retry re-armed for one attempt: an SDK-only write was refused " +
                "while the SDK wallet does not manage the app identity"
        )
        return true
    }

    /**
     * Capped exponential backoff between retry attempts: 30s, 1m, 2m, 4m,
     * 8m, then capped at [DISCOVERY_RETRY_MAX_DELAY_MS] — rides the 15s
     * platform-sync ticker, so the real spacing is "first tick after the
     * window opens". Eight attempts span roughly the 44-minute stall the
     * field incident sat in.
     */
    private fun discoveryRetryDelayMs(attempt: Int): Long =
        (DISCOVERY_RETRY_BASE_DELAY_MS shl (attempt - 1).coerceIn(0, 20))
            .coerceAtMost(DISCOVERY_RETRY_MAX_DELAY_MS)

    private suspend fun anyFlagEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) == true ||
            dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) == true ||
            dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) == true ||
            // The L1 shadow scan needs a bound wallet (L1ShadowSyncService's
            // "requires a bound wallet" contract) — a shadow flag that can't
            // cause a bind would silently never run when it is the ONLY
            // flag on (the read-only mainnet validation configuration).
            dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) == true
    } catch (e: Exception) {
        log.warn("failed to read Kotlin-SDK flags; treating as off", e)
        false
    }

    /** Shielded features widen the identity gate (fresh wallets bind too). Read failure = off. */
    private suspend fun shieldedFlagEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_SHIELDED; treating as off", e)
        false
    }

    /** The L1 shadow widens the identity gate too (binding-only, read-only scan). Read failure = off. */
    private suspend fun l1ShadowFlagEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_L1_SHADOW) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_L1_SHADOW; treating as off", e)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkWalletBinder::class.java)

        /**
         * Version of the one-shot address-window heal
         * ([maybeWidenAddressWindows]). Bump to re-run the widening + the
         * forced coverage rewind on wallets that already healed at a lower
         * version. v2 = v1 + the direct SPV watermark rewind
         * ([DashSdkService.armSpvRescan]) — v1 relied on the DashPay
         * backfill gate for retroactivity, which identity-less wallets
         * never run (v1 shipped only in local QA 11.10.78).
         */
        internal const val GAP_WIDEN_HEAL_VERSION = 2

        /** Unique per process; see [DashPayConfig.SDK_POOL_HOLES_RESCAN_PENDING]. */
        private val PROCESS_TOKEN: String = java.util.UUID.randomUUID().toString()

        /**
         * Bounds for [retryAddressPoolBackfill]: a new wallet's initial rows
         * are written within moments of its creation, so a minute of retries
         * covers it; past that the next bind backfills.
         */
        internal const val ADDRESS_POOL_BACKFILL_RETRY_DELAY_MS = 2_000L
        internal const val ADDRESS_POOL_BACKFILL_RETRY_ATTEMPTS = 30

        /**
         * Bounds for [maybeRetryIdentityDiscovery]. Eight attempts on a
         * 30s-base capped-exponential backoff span ~45 min — sized to the
         * field stall (44 min of REQUESTED_NAME_CHECKING with no contact
         * sync after the registration-time discovery failure). The cap is
         * the permanent stop: the app cannot reliably distinguish a
         * signer-gap miss from a genuinely-absent identity, so it stops
         * paying Platform queries instead of classifying errors.
         */
        internal const val DISCOVERY_RETRY_MAX_ATTEMPTS = 8
        internal const val DISCOVERY_RETRY_BASE_DELAY_MS = 30_000L
        internal const val DISCOVERY_RETRY_MAX_DELAY_MS = 10 * 60_000L

        /**
         * Cadence and budget for [watchArmedBackfillRewind]. The window the
         * watch has to catch is bounded by how long the re-scan takes to climb
         * back past the armed height — ~15 min on the field wallet that
         * exposed this (211 contacts, ~345k filters). 45 one-minute polls
         * covers that with room to spare on a slower device, and each poll is
         * a single cached signal read.
         */
        internal const val BACKFILL_WATCH_INTERVAL_MS = 60_000L

        /** Poll interval of [watchArmedOwedRescan]. */
        internal const val OWED_RESCAN_WATCH_INTERVAL_MS = 30_000L

        /** Polls before [watchArmedOwedRescan] leaves it to the next start (20 minutes). */
        internal const val OWED_RESCAN_WATCH_MAX_POLLS = 40

        /**
         * Unconfirmed arms of one owed rescan, across starts, after which the
         * next arm in each process is reported as a non-fatal. The debt is
         * never given up: only durable confirmation clears it.
         */
        internal const val OWED_RESCAN_ARMS_BEFORE_REPORT = 10

        /** [count] + 1, saturating at [Int.MAX_VALUE] so the persisted count never wraps. */
        internal fun saturatingIncrement(count: Int): Int = if (count >= Int.MAX_VALUE) Int.MAX_VALUE else count + 1

        internal const val BACKFILL_WATCH_MAX_POLLS = 45

        /**
         * Polls of quiet observation before the watch concludes the armed pass
         * needed no rewind. Must comfortably exceed how long the SDK takes to
         * make a rewind durable — 9–60 s by its own accounting, 102 s measured
         * on the wallet this was diagnosed against — because concluding early
         * would record coverage over a range that is about to be rewound.
         */
        internal const val BACKFILL_NO_REWIND_CONCLUSION_POLLS = 5

        /**
         * Floor between non-forced friend-chain provisioning passes. The
         * contact ticker fires every 15 s; a full DashPay sweep every tick
         * would waste network, but the pass must run often enough that the
         * post-drain rescan follow-up lands promptly. One minute balances
         * both — forced passes (bind completion, a new contact) bypass it,
         * and the underlying sweep is high-water-cursor incremental so
         * steady-state passes are cheap.
         */
        internal const val PROVISION_MIN_INTERVAL_MS = 60_000L
    }
}

/**
 * The §17 "uncovered contact chain" rule, as a pure function of three
 * numbers, so it can be proven without an SDK, a wallet or a DataStore.
 *
 * The rule the old comparison got wrong: debt is about ORDERING, not about
 * where the scan happens to be now. A DIP-15 receival chain is uncovered
 * when it was registered while the scan had ALREADY walked past its core
 * height — those blocks were filtered without its addresses in the match
 * set, and nothing is known to go back for them. Asking instead whether the
 * scan is now above the contact floor answers "has this wallet finished
 * syncing", which is true of every healthy wallet and of none that is still
 * catching up. It is the same verdict for opposite situations.
 */
internal object ContactCoverageDecider {
    enum class Verdict {
        /** No registration ordering is on record; refuse to guess. */
        NOT_DETERMINABLE,

        /**
         * The scan is below the contact floor and will sweep those blocks
         * with the accounts registered now — any recorded debt is repaid by
         * the sweep in flight, so the record resets.
         */
        SWEEP_AHEAD_COVERS,

        /** Accounts were registered at or below the floor. */
        COVERED,

        /** Accounts were registered above the floor: payments were missed. */
        DEBT
    }

    /**
     * @param syncedHeight durable filter-scan watermark, null when unknown.
     * @param floor earliest RECEIVED contact request's core height, null
     *   when the wallet holds none — in which case nothing can be uncovered.
     * @param registeredAt the scan height when receival accounts were last
     *   registered, null when no registration is on record for this wallet.
     */
    fun decide(syncedHeight: Long?, floor: Long?, registeredAt: Long?): Verdict = when {
        syncedHeight == null || floor == null -> Verdict.NOT_DETERMINABLE
        syncedHeight < floor -> Verdict.SWEEP_AHEAD_COVERS
        registeredAt == null -> Verdict.NOT_DETERMINABLE
        registeredAt > floor -> Verdict.DEBT
        else -> Verdict.COVERED
    }
}

/** The non-fatal [SdkWalletBinder] reports for an owed rescan that keeps going unconfirmed. */
internal class UnconfirmedOwedRescanException(message: String) : IllegalStateException(message)

/**
 * An owed SPV rewind that was armed, persisted as
 * [DashPayConfig.SDK_OWED_RESCAN_ARMED] until the rewind is durable.
 *
 * @property preArmHeight the durable watermark just before the arm; null when unknown.
 * @property targetHeight the height the arm rewound to; null when unknown.
 * @property wide whether the arm was at the widened windows, and so also pays
 *   [DashPayConfig.SDK_GAP_WIDEN_RESCAN_OWED].
 * @property arms how many starts have armed it without a confirmation;
 *   saturates at [Int.MAX_VALUE].
 */
internal data class ArmedOwedRescan(
    val walletIdHex: String,
    val preArmHeight: Long?,
    val targetHeight: Long?,
    val wide: Boolean,
    val arms: Int
) {
    /** Whether [durableHeight] shows the rewind persisted (see [SdkWalletBinder]'s settle rule). */
    fun isConfirmedBy(durableHeight: Long): Boolean =
        (targetHeight != null && durableHeight <= targetHeight) ||
            (preArmHeight != null && durableHeight < preArmHeight)

    fun encode(): String = listOf(walletIdHex, preArmHeight ?: "", targetHeight ?: "", wide, arms).joinToString("|")

    companion object {
        /** Null for an absent or malformed record. */
        fun decode(encoded: String?): ArmedOwedRescan? {
            val parts = encoded?.split("|")?.takeIf { it.size == 5 } ?: return null
            val walletIdHex = parts[0].takeIf { it.isNotEmpty() } ?: return null
            val arms = parts[4].toIntOrNull() ?: return null
            return ArmedOwedRescan(
                walletIdHex = walletIdHex,
                preArmHeight = parts[1].toLongOrNull(),
                targetHeight = parts[2].toLongOrNull(),
                wide = parts[3].toBooleanStrictOrNull() ?: return null,
                arms = arms
            )
        }
    }
}
