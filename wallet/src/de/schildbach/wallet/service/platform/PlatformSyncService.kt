/*
 * Copyright 2022 Dash Core Group.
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

import android.app.ActivityManager
import android.content.Intent
import android.text.format.DateUtils
import com.google.common.base.Stopwatch
import com.google.common.util.concurrent.SettableFuture
import com.google.zxing.BarcodeFormat
import de.schildbach.wallet.AppForegroundMonitor
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.dao.UsernameVoteDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityRecordKey
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.UsernameRequestStatus
import de.schildbach.wallet.database.entity.UsernameStatus
import de.schildbach.wallet.livedata.SeriousError
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.security.SecurityGuardException
import de.schildbach.wallet.service.BlockchainService
import de.schildbach.wallet.service.BlockchainServiceImpl
import de.schildbach.wallet.service.platform.sdk.LEGACY_CONTACT_QUERY_TIMEOUT_MS
import de.schildbach.wallet.service.platform.sdk.boundedLegacyPlatformQuery
import de.schildbach.wallet.service.platform.sdk.CutoverTxSeamService
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.SdkBlockchainStateService
import de.schildbach.wallet.service.platform.sdk.BindHealL1Starter
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.platform.sdk.NonInteractiveWalletUnlock
import de.schildbach.wallet.service.platform.sdk.PlatformAddressSyncService
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.SdkIdentityVerifyQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.work.RestoreIdentityOperation
import de.schildbach.wallet.ui.dashpay.OnContactsUpdated
import de.schildbach.wallet.ui.dashpay.OnPreBlockProgressListener
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.PreBlockStage
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.more.TxMetadataSaveFrequency
import de.schildbach.wallet.ui.payments.send.ExternalSendExecutor
import de.schildbach.wallet.ui.shielded.ShieldedTransferExecutor
import de.schildbach.wallet_test.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.bitcoinj.coinjoin.utils.CoinJoinTransactionType
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.crypto.KeyCrypterException
import org.bitcoinj.evolution.EvolutionContact
import org.bouncycastle.crypto.params.KeyParameter
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.transactions.TransactionCategory
import de.schildbach.wallet.transactions.WalletTransactionFilter
import org.dash.wallet.common.util.TickerFlow
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dashpay.ContactRequest
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.platform.DomainDocument
import org.dashj.platform.wallet.TxMetadataItem
import org.dash.wallet.common.data.TxId
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MarkerFactory
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import javax.inject.Inject
import kotlin.math.min
import kotlin.random.Random
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import de.schildbach.wallet.util.StartupBreadcrumbs
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

interface PlatformSyncService {
    fun init()
    suspend fun initSync(runFirstUpdateBlocking: Boolean = false)
    fun resume()
    suspend fun shutdown()

    /**
     * Unconditionally stop the platform sync machinery and (bounded) wait for
     * in-flight iterations to die. Called by the wallet reset/rescan path
     * BEFORE the persisted identity is cleared: a live sync iteration holds a
     * pre-clear [BlockchainIdentityData] and would re-persist ("resurrect") it
     * after the clear. Unlike [shutdown], this does not gate on an identity
     * being present — the reset path may already have nulled it, which is
     * exactly why [shutdown] used to leave the ticker running across a reset.
     * Sync restarts naturally with the next blockchain service start
     * (preBlockDownload → initSync).
     */
    suspend fun stopSync()

    /**
     * Unconditionally stop the Kotlin-SDK background engines (the L1 shadow
     * SPV, the shielded sync loop and the Platform-address balance sync
     * loop). Every stop is best-effort, a failure-contained no-op when not
     * running. [shutdown] calls it on
     * every build type (debug builds used to skip the engine stops on the
     * routine teardown; that exemption was removed on 2026-09-25). The
     * destructive paths (wallet wipe, before `finalizeWipe()` deletes app
     * data) also call it directly, so the engines are provably down before
     * the data goes whether or not a [shutdown] ran first.
     */
    suspend fun stopSdkEngines()

    fun updateSyncStatus(stage: PreBlockStage)
    fun preBlockDownload(future: SettableFuture<Boolean>)

    /**
     * Identity/username/contacts discovery + recovery, extracted from
     * [preBlockDownload] so it can be triggered from a post-cutover synced hook
     * (where the dashj peerGroup — and thus the PreBlocksDownloadListener that
     * used to call [preBlockDownload] — never starts). Idempotent and safe to
     * call repeatedly. Returns true when it enqueued a RestoreIdentityOperation
     * (the caller must NOT resume/finish its own sync — the worker drives the
     * rest), false otherwise.
     */
    suspend fun discoverAndRecoverIdentity(): Boolean

    suspend fun updateContactRequests(initialSync: Boolean = false)

    /**
     * Fire-and-forget [updateContactRequests] pass on the sync scope. For
     * callers that want local contact state reconciled soon but must not
     * block or fail on it — e.g. the post-send reconcile fallback in
     * [PlatformBroadcastService], which defers to contact sync when the
     * just-broadcast request cannot be fetched back promptly. No-ops into
     * the "already running" guard when a pass is in flight.
     */
    fun requestContactUpdate()
    fun postUpdateBloomFilters()
    suspend fun updateUsernameRequestsWithVotes()
    suspend fun updateUsernameRequestWithVotes(username: String)
    suspend fun checkUsernameVotingStatus()

    fun addContactsUpdatedListener(listener: OnContactsUpdated)
    fun removeContactsUpdatedListener(listener: OnContactsUpdated?)
    fun fireContactsUpdatedListeners()

    suspend fun triggerPreBlockDownloadComplete()

    fun addPreBlockProgressListener(listener: OnPreBlockProgressListener)
    fun removePreBlockProgressListener(listener: OnPreBlockProgressListener)

    suspend fun clearDatabases()
    suspend fun getUnsavedTransactions(): Pair<List<org.dash.wallet.common.transactions.TxInfo>, Long>
    suspend fun hasPendingTxMetadataToSave(): Boolean
}

/**
 * The txids a TxMetadata fetch will import, for the batch prefetch around the
 * import loop: the non-empty items of documents not yet held ([isHeld]).
 *
 * The fetch window overlaps the previous one by 10 minutes, so some documents are
 * already held; the import loop skips those, so they are left out here too. An
 * item whose txid is not 32 bytes is left out rather than converted:
 * `Sha256Hash.wrapReversed` throws on it, and that must not abort the whole fetch
 * before any document is processed.
 */
internal suspend fun <D> importableTxIds(
    items: Map<D, List<TxMetadataItem>>,
    isHeld: suspend (D) -> Boolean
): List<TxId> {
    val out = ArrayList<TxId>()
    for ((doc, list) in items) {
        if (isHeld(doc)) continue
        for (item in list) {
            if (item.isNotEmpty() && item.txId.size == Sha256Hash.LENGTH) {
                out += Sha256Hash.wrapReversed(item.txId).toTxId()
            }
        }
    }
    return out
}

class PlatformSynchronizationService @Inject constructor(
    private val platform: PlatformService,
    private val platformRepo: PlatformRepo,
    private val analytics: AnalyticsService,
    private val config: DashPayConfig,
    private val walletApplication: WalletApplication,
    private val transactionMetadataProvider: TransactionMetadataProvider,
    private val transactionMetadataChangeCacheDao: TransactionMetadataChangeCacheDao,
    private val transactionMetadataDocumentDao: TransactionMetadataDocumentDao,
    private val blockchainIdentityDataDao: BlockchainIdentityConfig,
    private val dashPayProfileDao: DashPayProfileDao,
    private val dashPayContactRequestDao: DashPayContactRequestDao,
    private val dashPayConfig: DashPayConfig,
    private val giftCardDao: GiftCardDao,
    private val invitationsDao: InvitationsDao,
    private val usernameRequestDao: UsernameRequestDao,
    private val usernameVoteDao: UsernameVoteDao,
    private val identityConfig: BlockchainIdentityConfig,
    private val topUpRepository: TopUpRepository,
    private val identityRepository: IdentityRepository,
    private val walletDataProvider: WalletData,
    private val walletSeam: org.dash.wallet.common.WalletDataProvider,
    private val sdkProfileQueries: SdkProfileQueries,
    private val sdkUsernameQueries: SdkUsernameQueries,
    private val sdkIdentityVerifyQueries: SdkIdentityVerifyQueries,
    private val sdkWalletBinder: SdkWalletBinder,
    private val nonInteractiveWalletUnlock: NonInteractiveWalletUnlock,
    private val l1ShadowSyncService: L1ShadowSyncService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val platformAddressSyncService: PlatformAddressSyncService,
    private val cutoverUiDataService: CutoverUiDataService,
    private val sdkBlockchainStateService: SdkBlockchainStateService,
    private val cutoverTxSeamService: CutoverTxSeamService,
    private val shieldedTransferExecutor: ShieldedTransferExecutor,
    // Lazy: the executor's service graph (ExternalSendServiceImpl → ShieldedBalanceService,
    // SdkL1SendService, …) is resolved only when a kick first reaches it, off the main thread,
    // and a dependency path back to this service can never become a construction cycle.
    private val externalSendExecutor: dagger.Lazy<ExternalSendExecutor>,
    private val contactRequestNotificationService: ContactRequestNotificationService,
    // The DashPay half of the user-facing "still syncing" state; this service
    // is the only component that knows whether DashPay applies at all.
    private val dashPaySyncStatus: de.schildbach.wallet.service.DashPaySyncStatus,
    // Lazy for the same reason as externalSendExecutor: resolved off the main thread on
    // the first SDK-engine kick, never while this service is being constructed.
    private val shieldedHistoryRowSync: dagger.Lazy<de.schildbach.wallet.service.platform.sdk.ShieldedHistoryRowSync>,
    // A Provider: only the identity reconcile below reads it.
    private val transparentUsernameCreation:
        javax.inject.Provider<de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation>,
) : PlatformSyncService {
    companion object {
        private val log: Logger = LoggerFactory.getLogger(PlatformSynchronizationService::class.java)
        private val random = Random(System.currentTimeMillis())

        val UPDATE_TIMER_DELAY = 15.seconds

        /**
         * Delay before re-running [updateContactRequests] after a FAILED run
         * (see [ContactUpdateRetryPolicy]): long enough not to hammer a broken
         * platform connection, short enough that a single transient crash
         * doesn't silence contact discovery until the next app-lifecycle
         * trigger (observed live: 16 minutes).
         */
        val CONTACT_UPDATE_RETRY_DELAY = 45.seconds
        val PUSH_PERIOD = if (BuildConfig.DEBUG || Constants.IS_TESTNET_BUILD) 3.minutes else 3.hours
        val WEEKLY_PUSH_PERIOD = 7.days.inWholeMilliseconds
        val CUTOFF_MIN = if (BuildConfig.DEBUG || Constants.IS_TESTNET_BUILD) 3.minutes else 3.hours
        val CUTOFF_MAX = if (BuildConfig.DEBUG || Constants.IS_TESTNET_BUILD) 6.minutes else 6.hours
        private val PUBLISH = MarkerFactory.getMarker("PUBLISH")
        val NON_CONTACTS_UPDATE_PERIOD = 1.minutes.inWholeMilliseconds
        val STOP_SYNC_JOIN_TIMEOUT = 5.seconds

        /**
         * How long the [updatingContacts] guard may be held before a new
         * [updateContactRequests] caller declares the holder hung, cancels it
         * and takes over. Generous on purpose: an initial sync on a large
         * wallet (hundreds of contacts, per-contact profile fetches) may
         * legitimately run for many minutes, and a healthy pass being
         * cancelled here would restart contact sync from scratch. The failure
         * this bounds was previously UNBOUNDED: a pass wedged inside a
         * platform call held the guard until app restart, with every later
         * attempt logging "already running" and returning.
         */
        const val CONTACT_SYNC_STALE_TAKEOVER_MS = 30 * 60 * 1000L

        /**
         * How long [identityDiscoveryInFlight] may be held before a new
         * [discoverAndRecoverIdentity] caller declares the holder wedged and
         * takes over.
         *
         * Sized against what a HEALTHY hold costs. The latch spans a single
         * DAPI identity lookup (seconds) plus, on success, the
         * RestoreIdentityWorker chain it enqueues — which on the worst
         * observed mainnet restore (the 728-name contested walk, before the
         * targeted narrowing) ran for tens of minutes. One hour is comfortably
         * beyond any of that while still being a small fraction of the TEN
         * HOURS the field wedge cost. Taking over early is cheap and safe
         * (the enqueue is unique-work KEEP, see [identityDiscoverySince]);
         * taking over late only delays recovery.
         */
        const val IDENTITY_DISCOVERY_STALE_TAKEOVER_MS = 60 * 60 * 1000L

        /**
         * Whether the dashpay DATA CONTRACT itself is loaded — a strictly
         * stronger condition than `hasApp("dashpay")`, which only checks the
         * app REGISTRATION (contract id) is configured. Rebuilding a
         * [org.dashj.platform.dashpay.ContactRequest] goes through
         * `Documents.create` -> `Contracts.get`, which returns the app
         * definition's cached contract — null until the contract document has
         * actually been fetched, and `Documents.create` NPEs on that null.
         * Guard any code that BUILDS dashpay documents with this, not with
         * hasApp.
         */
        @JvmStatic
        internal fun isDashPayContractLoaded(platform: org.dashj.platform.sdk.platform.Platform): Boolean =
            runCatching { platform.apps["dashpay"]?.contract != null }.getOrDefault(false)

        /**
         * Loads the dashpay data contract into `apps["dashpay"].contract` if it
         * is not there yet, so [isDashPayContractLoaded] can pass.
         *
         * Nothing in the sync path does this. The legacy client only fills
         * that field lazily, from `Contracts.get`, and the only callers of
         * `Contracts.get` for dashpay are document BUILDS (`Documents.create`:
         * sending a request, editing the profile, and
         * `DashPayContactRequest.toContactRequest`); every READ (contact
         * requests, profiles, names — legacy or SDK) goes by contract id and
         * never touches it. The integrity pass's own `toContactRequest` was
         * therefore the load, and the [isDashPayContractLoaded] guard put in
         * front of it (11.10.58) meant it could never run to do so — unless
         * the user happened to send a request or edit their profile first in
         * the same process. Field logs (12.0.0-qa28/qa30): 831
         * integrity passes, 831 skips, zero `getDataContract` calls.
         *
         * `Contracts.get` fetches with a proved `getDataContract`; when that
         * fails the legacy client returns null and `Contracts.get` NPEs on
         * it (the NPE the guard was added for). Every failure — that NPE, any
         * other exception, or a call that exceeds [timeoutMs] — is "not
         * loaded" here, never thrown.
         */
        internal suspend fun ensureDashPayContractLoaded(
            platform: org.dashj.platform.sdk.platform.Platform,
            timeoutMs: Long = LEGACY_CONTACT_QUERY_TIMEOUT_MS
        ): Boolean {
            if (isDashPayContractLoaded(platform)) {
                return true
            }
            val contractId = runCatching { platform.apps["dashpay"]?.contractId }.getOrNull()
            if (contractId == null) {
                log.warn("dashpay data contract: no dashpay app is registered; cannot load it")
                return false
            }
            return try {
                val fetched = boundedLegacyPlatformQuery("contracts.get(dashpay $contractId)", timeoutMs) {
                    platform.contracts.get(contractId)
                }
                val loaded = isDashPayContractLoaded(platform)
                log.info(
                    "dashpay data contract: load {}",
                    when {
                        loaded -> "succeeded"
                        fetched == null -> "timed out after ${timeoutMs}ms"
                        else -> "returned no contract"
                    }
                )
                loaded
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("dashpay data contract: load failed: {}", e.toString())
                false
            }
        }
    }

    private var platformSyncJob: Job? = null
    private var txMetadataJob: Job? = null

    /**
     * Bounded retry after a FAILED [updateContactRequests] run — see
     * [ContactUpdateRetryPolicy] for the live incident this fixes. The policy
     * is the pure decision seam; [contactUpdateRetryJob] is the one pending
     * delayed re-run (child of [syncScope], so it dies with the scope on
     * shutdown/reset).
     */
    private val contactUpdateRetryPolicy = ContactUpdateRetryPolicy()
    private var contactUpdateRetryJob: Job? = null

    /** Key-chain/profile repair of [checkDatabaseIntegrity], with its per-contact backoff. */
    private val contactIntegrityRepair = ContactIntegrityRepair()

    private val updatingContacts = AtomicBoolean(false)

    /** Ticks of the 15 s platform ticker since the last contact pass; seeded so the first tick runs. */
    @Volatile
    private var ticksSinceContactUpdate = BACKGROUND_CONTACT_TICKS

    /**
     * Owner ([Job]) and claim time of the in-flight [updateContactRequests]
     * pass. Together they make the [updatingContacts] guard recoverable and
     * release-safe: a caller that finds the guard held longer than
     * [CONTACT_SYNC_STALE_TAKEOVER_MS] cancels the recorded owner and takes
     * over, and the finally-block release CASes on the owner so a cancelled
     * pass's late unwind cannot clear the flag out from under its successor
     * (the same CAS also stops the first finisher of two RecoveryComplete-
     * overlapped passes from releasing the guard while the second still runs).
     */
    private val updatingContactsOwner = AtomicReference<Job?>(null)
    private val updatingContactsSince = AtomicLong(0L)

    /** Clock behind the [updatingContacts] staleness arithmetic — a test seam. */
    internal var contactSyncClock: () -> Long = { System.currentTimeMillis() }
    private val preDownloadBlocks = AtomicBoolean(false)
    private var preDownloadBlocksFuture: SettableFuture<Boolean>? = null

    /**
     * FIX 1 guard: at most one in-flight identity discovery ([getIdentityFromPublicKeyId]
     * is a network DAPI call). Latched only once an identity is actually found and a
     * [RestoreIdentityOperation] enqueued; reset when no identity is found so a later
     * caller (a subsequent peerGroup start pre-cutover, or the next SDK synced tick
     * post-cutover) may retry — i.e. "runs discovery at most once per process until an
     * identity is found".
     *
     * The latch must NEVER outlive the identity database it guards. This service is a
     * @Singleton (process-scoped) while BlockchainServiceImpl is destroyed and recreated,
     * so a Settings → Rescan blockchain — which cancels all work and wipes the identity
     * DB — used to leave the latch set from the pre-rescan recovery, and every later
     * discovery for the life of the PROCESS logged "discovery already in flight,
     * skipping" and returned false. Observed live on 11.10.84 mainnet: identity +
     * username recovered at 02:38, rescan at 02:44:28, and the post-cutover hook at
     * 03:14:29 was refused by this latch with the identity DB already empty. It is
     * therefore cleared by both [stopSync] and [clearDatabases].
     */
    private val identityDiscoveryInFlight = AtomicBoolean(false)

    /**
     * [contactSyncClock] reading at which [identityDiscoveryInFlight] was
     * claimed, 0 when it is free — the deadline that lets a WEDGED pass
     * self-heal.
     *
     * The .86 release-on-teardown fix only covers passes the app itself ends
     * (stopSync / clearDatabases). A pass that simply never returns is not
     * one of them: on 11.10.84 mainnet the latch was claimed at 02:38:05,
     * discovery found an identity at 02:38:07 and left it latched by design
     * ("recovery is under way"), the RestoreIdentityOperation then wedged
     * inside a Platform call — last getVoteContenders 02:45:41, then nothing
     * — and every later attempt logged "discovery already in flight,
     * skipping" (03:14:29, 03:35:41, 03:55:50, 11:57:31, 12:19:10, 12:41:21)
     * until a force-stop TEN HOURS later. Nothing in the process could
     * observe the wedge, because the holder never runs another line.
     *
     * Taking the latch over is safe precisely because of what it guards: the
     * enqueue is `RestoreIdentityOperation.create(...).enqueue()`, a
     * WorkManager `beginUniqueWork(..., ExistingWorkPolicy.KEEP)`. A second
     * enqueue while the original work is still alive is a NO-OP — WorkManager
     * keeps the existing chain — so a takeover cannot start a concurrent
     * restore. It can only re-run the (idempotent, read-only) discovery query
     * and re-assert the same unique work, which is exactly what recovers a
     * chain that died without reporting.
     */
    private val identityDiscoverySince = AtomicLong(0L)

    private val onContactsUpdatedListeners = arrayListOf<OnContactsUpdated>()
    private val onPreBlockContactListeners = arrayListOf<OnPreBlockProgressListener>()
    private var lastPreBlockStage: PreBlockStage = PreBlockStage.None
    // TODO: cancel these on shutdown?
    private val syncJob = SupervisorJob()
    private val syncScope = CoroutineScope(Dispatchers.IO + syncJob)

    /**
     * Review 2026-09-23: when the startup bind pass fails (device locked at
     * upgrade time) and a later retry heals it inside this service lifetime,
     * start the L1 engine — nothing else did. Armed by [kickSdkEngines] when
     * its one-shot start declines, cancelled by [shutdown]/[stopSdkEngines].
     */
    private val bindHealL1Starter = BindHealL1Starter(
        scope = syncScope,
        bindEstablished = sdkWalletBinder.bindEstablished,
        serviceTearingDown = { de.schildbach.wallet.service.BlockchainServiceImpl.isCleaningUpNow },
        stopGeneration = { l1ShadowSyncService.stopGeneration() },
        startL1 = { generation ->
            // Sampled BEFORE the liveness check: stopSdkEngines() cancels this
            // waiter before it bumps the Platform-address stop generation, so a
            // waiter still active here sampled the generation that stop moves.
            val platformAddressGeneration = platformAddressSyncService.stopGeneration()
            currentCoroutineContext().ensureActive()
            l1ShadowSyncService.startIfEnabled(expectedExternalStopGeneration = generation).also { started ->
                if (started) platformAddressSyncService.startIfReady(platformAddressGeneration)
            }
        }
    )
    private var lastTopupUpdateTime = 0L
    private var lastMetadataUpdateTime = 0L

    override fun init() {
        syncScope.launch {
            identityRepository.init()
        }
        // Phase 3f (docs/kotlin-sdk-migration-plan.md): bind the app wallet
        // into the Kotlin SDK and attach its identity — fire-and-forget so
        // platform-sync startup latency is unaffected, and provably inert
        // unless a USE_KOTLIN_SDK_* flag is on. The unlock provider runs
        // only after the binder's eligibility gate passes: it recovers the
        // wallet-crypter key non-interactively ([NonInteractiveWalletUnlock]
        // — the SecurityGuard-stored password, no user prompt; extracted so
        // the L1 shadow recovery path reuses the identical recipe).
        //
        // The L1 ENGINE is deliberately NOT started from here (emulator
        // finding 12, docs/upgrade-memory-and-sync-plan.md §10.4): init()
        // runs from WalletApplication.onCreate, which a WorkManager job or a
        // package-replaced broadcast can trigger in a plain background
        // process with no foreground service — and the cached-app freezer
        // suspended exactly such a scan nine seconds in. The engine starts
        // from resume(), which BlockchainServiceImpl calls after
        // startForeground().
        kickSdkEngines(startL1Engine = false)
        log.info("Starting the platform sync job")
    }

    // Phase 5a (docs/kotlin-sdk-migration-plan.md): after the bind pass
    // finishes (success or not — the service re-checks the bound state
    // itself), kick the L1 shadow-sync parity harness. Fire-and-forget,
    // provably inert unless USE_KOTLIN_SDK_L1_SHADOW is on (debug-only
    // instrumentation — it runs a second SPV engine), and failures are
    // logged+swallowed inside startIfEnabled(). Bind is single-flight and
    // startIfEnabled() is idempotent, so re-running the recipe is safe.
    /**
     * Review 2026-09-24: `isCleaningUpNow` says teardown is IN PROGRESS, not
     * whether the foreground-service lifetime that asked for a start still
     * exists. The startup kick below waits on the bind on the long-lived
     * [syncScope]; for a wallet without a DashPay identity [shutdown] skips
     * both identity-gated `cancelChildren` branches, so the kick survived the
     * teardown and — once the cleanup flags cleared — started L1 for a
     * service that was gone. [serviceLifetime] is bumped by [shutdown]; a kick
     * that outlives the lifetime it was issued in starts nothing, and
     * [shutdown] also cancels the kick outright.
     */
    private val serviceLifetime = AtomicLong(0)
    // Written by the kick (init/resume), read and cancelled by shutdown and
    // stopSdkEngines on other threads.
    @Volatile
    private var startupKickJob: Job? = null

    private fun kickSdkEngines(startL1Engine: Boolean) {
        StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_SDK_BIND_KICKED, "SDK_BIND_KICKED")
        val bindJob = sdkWalletBinder.bindInBackground(nonInteractiveWalletUnlock::unlockOrNull)
        val lifetime = serviceLifetime.get()
        // Sampled with the lifetime: an engine stop after this point (shutdown,
        // or the wipe's direct stopSdkEngines) refuses this kick's start.
        val platformAddressGeneration = platformAddressSyncService.stopGeneration()
        startupKickJob?.cancel()
        startupKickJob = syncScope.launch {
            bindJob.join()
            if (serviceLifetime.get() != lifetime) {
                log.info(
                    "SDK engine kick abandoned: the foreground service that requested it has shut down " +
                        "since; the next service start re-kicks"
                )
                return@launch
            }
            // Async-lane breadcrumbs around the NATIVE engine start: a
            // deterministic Rust/JNI crash on resume leaves no Java trace, so a
            // crash-looped install whose previous-launch trail repeatedly ends
            // at SDK_L1_ENGINE_STARTING is the fingerprint that convicts the
            // native engine (see StartupBreadcrumbs).
            if (!startL1Engine) {
                log.info(
                    "SDK L1 engine not started from Application init — it starts from the foreground " +
                        "blockchain service (resume())"
                )
            } else if (de.schildbach.wallet.service.BlockchainServiceImpl.isCleaningUpNow) {
                // Phase 1b item 12 (docs/upgrade-memory-and-sync-plan.md): the
                // blockchain service is tearing down — its shutdown() is about
                // to stopSdkEngines(). Starting the engine now only hands it a
                // teardown seconds later (three "started then torn down within
                // 15 s" cycles on the reference install on 2026-09-16, each a
                // watermark rewind). The next service start re-kicks it.
                log.info(
                    "SDK L1 engine start skipped: the blockchain service is tearing down; the next " +
                        "service start re-kicks the engine"
                )
            } else {
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_SDK_L1_ENGINE_STARTING, "SDK_L1_ENGINE_STARTING")
                val started = l1ShadowSyncService.startIfEnabled()
                StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_SDK_L1_ENGINE_STARTED, "SDK_L1_ENGINE_STARTED")
                // Declined — most often "no wallet bound" after a failed startup
                // bind pass. The unlock receiver and the retry ladder only bind;
                // this is what starts L1 when they succeed (review, 2026-09-23).
                // A shutdown and even the next service start can run between the
                // lifetime check above and this line (startIfEnabled() has
                // returned, and arm()/cancel() do not suspend, so cancelling this
                // kick does not stop it). Both calls therefore re-check the
                // lifetime under the starter's monitor, and the waiter re-checks
                // it after the heal: a kick of an ended lifetime can neither arm a
                // waiter that outlives its service nor replace or cancel the
                // waiter the current lifetime armed. A kick cancelled by stopSdkEngines()
                // counts as ended too: its arm after the stop, or its waiter after the
                // heal, must not start L1 while a wallet-manager reload is under way.
                val kick = coroutineContext.job
                val stillCurrent = { serviceLifetime.get() == lifetime && !kick.isCancelled }
                if (started) bindHealL1Starter.cancel(stillCurrent) else bindHealL1Starter.arm(stillCurrent)
                // Platform-address (BLAST) balance sync: without it credits other
                // wallets send to our Platform addresses never show up. Same
                // foreground-service lifetime as the L1 engine; it declines until
                // the SDK wallet is bound (the bind heal above retries it), and
                // stopSdkEngines() is its teardown. Not gated on Advanced mode:
                // it keeps the persisted Platform balances correct for every
                // reader (External Send, invite top-up).
                platformAddressSyncService.startIfReady(platformAddressGeneration)
            }
            // Phase 5d follow-up: the post-cutover UI data source (balance
            // header / tx list / coins-received detection served from the
            // SDK once the cutover is committed). Idempotent once-per-process
            // start; provably inert pre-cutover — see CutoverUiDataService.
            cutoverUiDataService.start()
            // The Home history's shielded-activity rows (a username paid from the
            // pool has no Core tx, so no L1 row). Idempotent once-per-process
            // start; writes nothing until a shielded wallet is ready.
            shieldedHistoryRowSync.get().start()
            // Kill-list Step B (sync-state track): post-cutover the app-wide
            // BlockchainState (sync %, best height/date, stage, stalled
            // NETWORK impediment) derives from the SDK SPV feed. Idempotent,
            // equality-gated, provably inert pre-cutover — see
            // SdkBlockchainStateService.
            sdkBlockchainStateService.start()
            // Step B7: the post-cutover wallet-data seam (WalletDataProvider
            // tx reads served from the SDK store). Same lifecycle and the
            // same provably-inert-pre-cutover contract as above.
            cutoverTxSeamService.start()
            // (The readiness-driven CutoverAutoCommitObserver used to start
            // here. Every install commits on its first launch now — fresh
            // wallets at setWallet, upgrades at finalizeInitialization — so
            // there is nothing left for a parity observer to decide.)
            // Bring the SHIELDED runtime up at startup too (Brian): it used
            // to start only when a shielded UI screen called
            // ensureShieldedReady(), so until the user visited More (or a
            // username/invite flow) every other surface read a NOT_READY
            // pool and "falsely thought there were no shielded funds" — and
            // cutover readiness stalled on an untouched launch. Idempotent,
            // self-gated (returns false unless USE_KOTLIN_SDK_SHIELDED is
            // on), and it kicks the pending-wallet-shield resume sweep;
            // syncNow() then lands fresh notes promptly. stopSdkEngines()
            // remains the symmetric teardown.
            // …and listen for what that sweep finishes BEFORE kicking it:
            // a wallet shield interrupted after its L1 asset lock broadcast
            // completes here, in the background, with no screen open — the
            // user was promised it "will finish automatically" and nothing
            // ever told them it had. Idempotent, once per process.
            StartupBreadcrumbs.mark(StartupBreadcrumbs.STAGE_CUTOVER_SERVICES_STARTED, "CUTOVER_SERVICES_STARTED")
            shieldedTransferExecutor.startObservingBackgroundShields()
            launch {
                runCatching {
                    if (shieldedBalanceService.ensureShieldedReady()) {
                        shieldedBalanceService.syncNow()
                    }
                }.onFailure { log.warn("startup shielded bring-up failed", it) }
            }
            // The External Send counterpart of the pending wallet-shield sweep
            // above: finish a Core → Platform send whose asset lock was built
            // but whose Platform funding never completed, without the user
            // opening External Send (a pending record means they already
            // confirmed that payment, so Advanced mode is not consulted). Same
            // trigger as that sweep: every kick, after the bind pass. The sweep
            // runs on the application scope, off the main thread, one at a time
            // and single-flight with sends (the service's inFlight); it no-ops
            // unless the cutover is committed and the record's wallet is bound.
            resumePendingExternalPlatformFunding()
            // DIP-15 friend-chain backfill (docs/kotlin-sdk-migration-plan.md;
            // scratchpad/txdiff/FINDINGS.md): the app keeps DashPay contacts on
            // dashj and never drives the SDK's contact-sync path, so the bound
            // SDK L1 wallet derives NONE of the m/9'/coin'/15' friend chains and
            // misses contact/username payments. Provision them now that the bind
            // pass has (attempted to) attach the identity. Forced so it runs
            // promptly on every service (re)start; fire-and-forget and provably
            // inert unless a USE_KOTLIN_SDK_* flag is on and a wallet is bound.
            sdkWalletBinder.provisionContactAccountsInBackground(force = true)
        }
    }

    /** Kick [ExternalSendExecutor.resumePendingPlatformFunding]; never throws into the kick. */
    private fun resumePendingExternalPlatformFunding() {
        try {
            externalSendExecutor.get().resumePendingPlatformFunding()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("startup pending external Platform funding sweep could not start", e)
        }
    }

    override fun resume() {
        // shutdown() stops the Kotlin-SDK background engines whenever the
        // blockchain service is torn down (unclean-kill corruption guard),
        // but this process outlives the service — so every service
        // (re)start must kick them again, or the shadow parity harness
        // stays down for the rest of the process lifetime and the shielded
        // transfer gate never reopens ("Verifying your balance" forever).
        //
        // Called by BlockchainServiceImpl after startForeground(): the only
        // path that starts the SDK L1 engine (see init()).
        kickSdkEngines(startL1Engine = true)
    }

    override suspend fun initSync(runFirstUpdateBlocking: Boolean) {
        if (runFirstUpdateBlocking) {
            updateContactRequests(true)
        }
        // Idempotent re-arm: initSync is reachable from several triggers (the
        // dashj preBlockDownload listener, identity creation, identity restore,
        // and the post-cutover synced hook in BlockchainServiceImpl). Cancel any
        // previous tickers first so a second trigger within one service lifetime
        // can never stack a duplicate poll.
        platformSyncJob?.cancel(CancellationException("re-arming the platform sync ticker"))
        txMetadataJob?.cancel(CancellationException("re-arming the tx metadata ticker"))
        platformSyncJob = TickerFlow(UPDATE_TIMER_DELAY)
            .onEach {
                // Every pass, not only discovery's (which runs once per service lifetime once an
                // identity exists): a reconcile deferred on an unreadable ownership read is
                // retried here. A DataStore read and nothing more when nothing is pending; off
                // this pass, and single-flight inside, so a slow Platform read never stacks.
                syncScope.launch { reconcileInterruptedNameRetry("sync tick") }
                // a contested name's pending verification link (single-flight and best effort
                // inside; nothing but a DataStore read when none is pending)
                syncScope.launch {
                    try {
                        transparentUsernameCreation.get().reconcileVerificationLink()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("sync tick: could not reconcile the verification link", e)
                    }
                }
                // Background-aware cadence (docs/upgrade-memory-and-sync-plan.md
                // §10.4, emulator finding 11): the full contact/profile/invite/
                // metadata cycle every 15 s is for a user looking at the app.
                // In a cached process it ran 54 cycles in 24 minutes and earned
                // an EXCESSIVE_RESOURCE_USAGE kill. Every [BACKGROUND_CONTACT_TICKS]
                // ticks (5 min) is plenty when nobody is watching;
                // requestContactUpdate() still forces a pass on demand.
                ticksSinceContactUpdate++
                if (contactTickDue(AppForegroundMonitor.isInBackground, ticksSinceContactUpdate)) {
                    ticksSinceContactUpdate = 0
                    updateContactRequests()
                }
            }
            .launchIn(syncScope)

        txMetadataJob = TickerFlow(PUSH_PERIOD)
            .onEach {
                maybePublishChangeCache()
            }
            .launchIn(syncScope)

        syncScope.launch { remergeStoredPlatformMetadataOnce() }

        // The EFFECTIVE metadata settings, once per arm. These live in this
        // install's DataStore and do NOT travel with the wallet, so a restore
        // onto another device silently starts from the defaults — including
        // saveToNetwork=false. Without this line the only way to know a device's
        // settings is a screenshot, which cannot be attributed to a device with
        // certainty. Booleans and enums only; no user content.
        syncScope.launch {
            try {
                val s = dashPayConfig.getTransactionMetadataSettings()
                log.info(
                    "TxMetadata settings: saveToNetwork={} frequency={} saveAfter={} " +
                        "paymentCategory={} taxCategory={} exchangeRates={} memos={} giftCards={} " +
                        "storedDocuments={}",
                    s.saveToNetwork, s.saveFrequency, s.saveAfterTimestamp,
                    s.savePaymentCategory, s.saveTaxCategory, s.saveExchangeRates,
                    s.savePrivateMemos, s.saveGiftcardInfo,
                    transactionMetadataDocumentDao.countAllRequests()
                )
            } catch (e: Exception) {
                log.info("TxMetadata settings: unavailable ({})", e.message)
            }
        }
    }

    /**
     * Last reason [maybePublishChangeCache] declined to publish. The ticker
     * fires every [PUSH_PERIOD] (3 MINUTES on debug/testnet builds), so logging
     * unconditionally would bury the log; logging only on CHANGE costs one line
     * per state transition while making silence unambiguous.
     *
     * Silence was the actual defect: the disabled branch returned with no log
     * at all, so a wallet that had never enabled network saving produced a log
     * identical to one where publishing was broken — which is exactly how a
     * field investigation stalled.
     */
    private var lastPublishSkipReason: String? = null

    private fun notePublishSkip(reason: String) {
        if (lastPublishSkipReason != reason) {
            lastPublishSkipReason = reason
            log.info("TxMetadata publish: not publishing — {}", reason)
        }
    }

    private suspend fun maybePublishChangeCache() {
        val saveSettings = dashPayConfig.getTransactionMetadataSettings()
        if (!saveSettings.saveToNetwork) {
            notePublishSkip(
                "saveToNetwork is OFF (per-device setting; the default for a new or " +
                    "restored install, and it does NOT travel with the wallet)"
            )
            return
        }
        val lastPush = config.get(DashPayConfig.LAST_METADATA_PUSH) ?: 0
        // maybe we don't need this
        // val lastTransactionTime = transactionMetadataChangeCacheDao.lastTransactionTime()
        val txIds = transactionMetadataChangeCacheDao.getAllTransactionIds()
        val now = System.currentTimeMillis()
        val everythingBeforeTimestamp = random.nextLong(
            now - CUTOFF_MAX.inWholeMilliseconds,
            now - CUTOFF_MIN.inWholeMilliseconds
        ) // Choose cutoff time between 3 and 6 hours ago

        // ensure that CUTOFF_MIN has elapsed since one or more tx timestamps with new metadata
        val timeStamps = txIds.map {
            transactionMetadataProvider.getTransactionMetadata(it)?.timestamp ?: Long.MAX_VALUE
        }.sortedByDescending { it }

        var newDataItems = txIds.size
        var newEverythingBeforeTimestamp = everythingBeforeTimestamp
        for (timestamp in timeStamps) {
            if (timestamp < everythingBeforeTimestamp) {
                newEverythingBeforeTimestamp = timestamp + 1
                break
            } else {
                newDataItems--
            }
        }
        log.info("maybe publish $newDataItems of ${txIds.size} with timestamps ${timeStamps.map { Date(it) } } < ${Date(newEverythingBeforeTimestamp)}")

        // determine how many transactions meet the cut off time
        // val newDataItems = transactionMetadataChangeCacheDao.countTransactions(newEverythingBeforeTimestamp)

        val meetsSaveFrequency = when (saveSettings.saveFrequency) {
            TxMetadataSaveFrequency.afterTenTransactions -> newDataItems >= 10
            TxMetadataSaveFrequency.afterEveryTransaction -> newDataItems >= 1
            TxMetadataSaveFrequency.oncePerWeek -> lastPush < now - WEEKLY_PUSH_PERIOD && newDataItems >= 1
        }
        // publish no more frequently than every 3 hours
        val shouldPushToNetwork = (lastPush < now - PUSH_PERIOD.inWholeMilliseconds)
        if (shouldPushToNetwork && meetsSaveFrequency) {
            lastPublishSkipReason = null
            log.info(
                "TxMetadata publish: proceeding — {} eligible item(s), frequency={}, " +
                    "last push {} ms ago",
                newDataItems, saveSettings.saveFrequency, now - lastPush
            )
            publishChangeCache(newEverythingBeforeTimestamp, saveAll = false)
        } else if (!shouldPushToNetwork) {
            notePublishSkip("throttled — last push ${now - lastPush} ms ago, minimum is $PUSH_PERIOD")
        } else {
            notePublishSkip(
                "frequency not met — $newDataItems eligible item(s), setting is " +
                    "${saveSettings.saveFrequency}"
            )
        }
    }

    override suspend fun shutdown() {
        // This service lifetime is over: a startup kick still waiting on its
        // bind, or a bind heal that lands after this point, must not start an
        // engine the service is tearing down.
        serviceLifetime.incrementAndGet()
        startupKickJob?.cancel()
        startupKickJob = null
        bindHealL1Starter.cancel()
        // Best-effort teardown of the Kotlin-SDK background engines. The
        // shadow SPV service had NO stop path before this (its Rust header
        // store was observed regressing after unclean kills — the suspected
        // trigger of the inflated-SDK parity corruption), so stop both it
        // and the shielded sync loop whenever the blockchain service is
        // torn down. Both stops are no-ops when not running and must never
        // block the rest of the cleanup.
        //
        //
        // DEBUG builds used to skip the engine stops here (warm SPV avoided
        // the asset-lock islock-verification delay after an idle restart).
        // That made a debug build's "close and reopen" a different event from
        // release: the engines never restarted, so a normal service teardown
        // could not exercise the engine-restart path — the int23 contact
        // rewind (`2026-09-25-topple-int23-run2-relaunch`) needed exactly that.
        // Debug now tears down like release.
        stopSdkEngines()

        if (platformSyncJob != null && identityRepository.hasBlockchainIdentity) {
            // A non-null-but-completed job is a NORMAL state here, not an
            // invariant violation: the job completes on its own when the sync
            // scope is cancelled by an earlier teardown step, and a service
            // restart (e.g. the post-seed-backup onboarding restart) reaches
            // this shutdown with the field still set. The old
            // `checkState(isActive)` crashed the whole process from
            // BlockchainServiceImpl.onDestroy's coroutine (no handler →
            // uncaught → CRASH) — the Mo-972 field crash on 11.10.87. Handle
            // it exactly like the txMetadataJob block below: cancel only if
            // still active, always clear the field.
            if (platformSyncJob!!.isActive) {
                log.info("Shutting down the platform sync job")
                syncScope.coroutineContext.cancelChildren(CancellationException("shutdown the platform sync"))
                platformSyncJob!!.cancel(null)
            } else {
                log.info("platform sync job already completed at shutdown — clearing without cancel")
            }
            platformSyncJob = null
        }
        if (txMetadataJob != null && identityRepository.hasIdentity()) {
            if (txMetadataJob!!.isActive) {
                log.info("Shutting down the txmetdata publish job")
                syncScope.coroutineContext.cancelChildren(CancellationException("shutdown the platform sync"))
                txMetadataJob!!.cancel(null)
            }
            txMetadataJob = null
        }
    }

    override suspend fun stopSdkEngines() {
        // Cancelled and waited for (bounded): a kick past its last suspension still arms the
        // bind-heal waiter after its start declined, and that waiter, armed after the cancel
        // below, would start L1 later (in the middle of a wallet-manager reload, say).
        startupKickJob?.let { kick ->
            kick.cancel()
            if (withTimeoutOrNull(STOP_SYNC_JOIN_TIMEOUT) { kick.join() } == null) {
                log.warn("the SDK engine start kick did not finish within {}", STOP_SYNC_JOIN_TIMEOUT)
            }
        }
        bindHealL1Starter.cancel()
        runCatching { l1ShadowSyncService.stop() }
            .onFailure { log.warn("failed to stop the L1 shadow sync on shutdown", it) }
        runCatching { shieldedBalanceService.stop() }
            .onFailure { log.warn("failed to stop the shielded runtime on shutdown", it) }
        // Last, and after bindHealL1Starter.cancel(): its stop-generation bump
        // must follow the heal's cancel (see bindHealL1Starter). Failure-contained.
        platformAddressSyncService.stop()
    }

    override suspend fun stopSync() {
        log.info("stopping the platform sync machinery for a wallet reset/rescan")
        platformSyncJob?.cancel(CancellationException("wallet reset"))
        platformSyncJob = null
        txMetadataJob?.cancel(CancellationException("wallet reset"))
        txMetadataJob = null

        // Cancel every in-flight child (an iteration may hold a pre-reset
        // BlockchainIdentityData) and wait for them, bounded: a thread parked
        // in a non-cancellable network call must not stall the wipe. Any
        // straggler that outlives this window is caught by the
        // no-resurrection guard in IdentityRepositoryImpl.updateBlockchainIdentityData.
        val children = syncJob.children.toList()
        children.forEach { it.cancel(CancellationException("wallet reset")) }
        if (children.isNotEmpty()) {
            val stopped = withTimeoutOrNull(STOP_SYNC_JOIN_TIMEOUT.inWholeMilliseconds) {
                children.joinAll()
            } != null
            if (!stopped) {
                log.warn(
                    "platform sync children did not stop within {} — relying on the no-resurrection guard",
                    STOP_SYNC_JOIN_TIMEOUT
                )
            }
        }

        // Reset the in-memory sync state so a post-reset restart starts clean.
        updatingContacts.set(false)
        updatingContactsOwner.set(null)
        updatingContactsSince.set(0L)
        preDownloadBlocks.set(false)
        lastPreBlockStage = PreBlockStage.None
        hasCheckedTopups = false
        lastTopupUpdateTime = 0L
        lastMetadataUpdateTime = 0L
        // The identity-discovery latch guards the identity DB that the caller is
        // about to wipe, and this @Singleton outlives the BlockchainServiceImpl
        // that drives discovery — leaving it latched permanently disabled identity
        // recovery for the rest of the process (see [identityDiscoveryInFlight]).
        // Safe here and not a re-entrancy hole: the recovery this latch was
        // protecting has just been cancelled along with every in-flight child
        // above (the caller also cancels all WorkManager work, including
        // RestoreIdentityWorker), so there is no discovery left to double up on;
        // and the enqueue it guards is a unique-work KEEP, so even an overlapping
        // caller cannot start a second restore.
        releaseIdentityDiscoveryLatch("wallet reset/rescan")
        // The DashPay sync latch describes a wallet that is about to be
        // replaced or wiped, so the NEXT full sync is an INITIAL sync again
        // and must show as one — a restore is exactly when the user needs to
        // see the indicator until their contacts are actually back.
        dashPaySyncStatus.resetForWalletReset()
        log.info("platform sync machinery stopped")
    }

    var counterForReport = 0

    /**
     * updateContactRequests will fetch new Contact Requests from the network
     * and verify that we have all requests and profiles in the local database
     *
     * This method should not use blockchainIdentity because in some cases
     * when the app starts, it has not yet been initialized
     */
    override suspend fun updateContactRequests(initialSync: Boolean) {

        // Restore safety net: a registration-time SDK identity discovery
        // that failed (signer not attached yet — "External signable wallet
        // has no private key") is never retried by the SDK itself; without
        // a managed identity every contact pass below yields nothing (the
        // field 44-minute REQUESTED_NAME_CHECKING stall). Bounded +
        // backoff'd inside; no-op once managed/exhausted.
        //
        // Driven from ABOVE the identity gate on purpose. The retry exists for
        // the state "the app has a stored identity id that the SDK wallet does
        // not manage", but [IdentityRepository.hasBlockchainIdentity] is the
        // IN-MEMORY wrapper, which only exists after identityRepository.init()
        // — the very step a stalled restore never reaches. Gating the heal for
        // a missing identity behind already having one meant it never fired in
        // the case it was written for (11.10.84 field restore). It re-gates
        // itself on everything it actually needs (a bound SDK wallet, a stored
        // user id, the not-managed check, an attempt cap and a backoff window),
        // so running it on every ticker pass — identity or not — is a cheap
        // no-op whenever it does not apply.
        //
        // Run it OFF this pass, and drive contact sync the moment it lands.
        // The retry's scan is a network round trip that took 36 s on the
        // field device (11.10.86: retry 1/8 logged at 17:13:21, "SUCCEEDED"
        // at 17:13:57), and it was awaited INLINE here — so contact sync,
        // and everything downstream of it, sat behind it for the whole 36 s
        // even though the pass could not use the identity until it finished
        // anyway. Launched instead: this pass returns at the identity gate
        // below, and the attempt itself re-enters contact sync as soon as it
        // attaches, rather than waiting out the 15 s ticker. Its own guards
        // (settled latch, attempt cap, backoff window, binder mutex) make a
        // launch per tick a no-op, so nothing stacks.
        syncScope.launch {
            if (sdkWalletBinder.maybeRetryIdentityDiscovery()) {
                log.info(
                    "identity-discovery retry attached the identity; running contact sync now " +
                        "instead of waiting for the next sync tick"
                )
                try {
                    updateContactRequests(initialSync = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("post-discovery contact sync failed; the ticker will retry", e)
                }
            }
        }

        // if there is no wallet or identity, then skip the remaining steps of the update
        if (!identityRepository.hasBlockchainIdentity || walletApplication.wallet == null) {
            // DashPay does not apply (yet): the user-facing sync state must
            // never wait on a subsystem this wallet has no part in.
            dashPaySyncStatus.setApplicable(false)
            return
        }
        // From here on the wallet HAS an identity, so the DashPay tail is a
        // real part of "finished syncing" — see [DashPaySyncStatus].
        dashPaySyncStatus.setApplicable(true)
        log.info("updateContactRequests($initialSync) checking if can run")
        // only allow this method to execute once at a time
        // allow it to continue if the last state was recovery complete
        if (updatingContacts.get() && lastPreBlockStage != PreBlockStage.RecoveryComplete) {
            val since = updatingContactsSince.get()
            val heldMs = contactSyncClock() - since
            if (since == 0L || heldMs <= CONTACT_SYNC_STALE_TAKEOVER_MS) {
                log.info("updateContactRequests is already running: {}", lastPreBlockStage)
                return
            }
            // The guard has been held far beyond any healthy pass: the holder
            // is hung (observed live: a pass wedged inside a platform call
            // held the guard until app restart — "already running: None" on
            // every later attempt). Cancel it and take over; the ownership
            // CAS in this function's finally keeps the hung pass's late
            // release from clobbering the claim made just below.
            log.warn(
                "updateContactRequests guard held for {} ms (stage {}); cancelling the stale pass and taking over",
                heldMs,
                lastPreBlockStage
            )
            updatingContactsOwner.get()?.cancel(
                CancellationException("contact sync pass held the guard past ${CONTACT_SYNC_STALE_TAKEOVER_MS} ms; taken over")
            )
        }
        val thisPass = coroutineContext[Job]

        if (!platform.hasApp("dashpay")) {
            log.info("update contacts not completed because there is no dashpay contract")
            return
        }
        log.info("updateContactRequests($initialSync) starting now")

        try {
            val blockchainIdentityData = blockchainIdentityDataDao.load() ?: return
            if (blockchainIdentityData.creationState < IdentityCreationState.DONE) {
                // Is the Voting Period complete?
                if (blockchainIdentityData.creationState == IdentityCreationState.VOTING) {
                    val timeWindow = UsernameRequest.VOTING_PERIOD_MILLIS
                    val votingPeriodStart = blockchainIdentityData.votingPeriodStart ?: 0L
                    if (System.currentTimeMillis() - votingPeriodStart >= timeWindow) {
                        val resource = platformRepo.getUsername(blockchainIdentityData.username!!)
                        if (resource.status == Status.SUCCESS && resource.data != null) {
                            val domainDocument = DomainDocument(resource.data)
                            if (domainDocument.dashUniqueIdentityId == blockchainIdentityData.identity?.id) {
                                // DONE, not DONE_AND_DISMISS: winning the vote is the
                                // completion the user has been waiting for, so the home
                                // card must render and THEY dismiss it. Same rule
                                // RestoreIdentityWorker's "Fix A" states — only a genuine
                                // device restore auto-advances past the tile.
                                //
                                // There is no creation-vs-restore ambiguity to resolve
                                // here: this branch is reachable only from VOTING (see the
                                // guard above), i.e. a wallet that watched a live vote. A
                                // restore of an ESTABLISHED name never enters VOTING — it
                                // resolves through the DPNS unique index and the worker
                                // takes it to DONE/DONE_AND_DISMISS directly.
                                //
                                // Observed live (emulator, testnet): contested
                                // `test-contested-1000` and `test-contested-1001` both
                                // went VOTING -> DONE_AND_DISMISS, so a contested-ONLY
                                // creation showed no card at any point — none during
                                // voting (deliberate: nothing is usable yet) and none on
                                // winning.
                                val loaded = IdentityRecordKey.of(blockchainIdentityData)
                                blockchainIdentityData.creationState =
                                    IdentityCreationState.DONE
                                updateIfUnchanged(loaded, blockchainIdentityData)
                            }
                        }
                    }
                }
                if (blockchainIdentityData.votingInProgress && !blockchainIdentityData.showSecondaryUsername) {
                    log.info("update contacts not completed username registration/recovery is not complete")
                    // if username creation or request is not complete, then allow the sync process to finish
                    if (preDownloadBlocks.get()) {
                        finishPreBlockDownload()
                    }
                    return
                }
            }

            if (blockchainIdentityData.username == null || blockchainIdentityData.userId == null) {
                return // this is here because the wallet is being reset without removing blockchainIdentityData
            }

            val userId = blockchainIdentityData.userId!!

            val userIdList = HashSet<String>()
            val watch = Stopwatch.createStarted()
            var addedContact = false
            /**
             * Whether this pass INSERTED a contact-request row, as opposed to
             * [addedContact], which is only true when a DIP-15 keychain was also
             * added to the wallet. The bell/badge must refresh on the former: a
             * request whose keychain already existed (or whose keychain add
             * failed) is still a brand new notification for the user, and gating
             * the listener fire on [addedContact] silently dropped it.
             */
            var insertedContactRequest = false
            /**
             * Whether [checkDatabaseIntegrity] re-added a key chain that an
             * earlier pass skipped. It posts its own bloom-filter update; this
             * only drives the listener fire and the SDK friend-account
             * provisioning below, which must learn of the repaired contact too.
             */
            var repairedKeyChains = false
            /** Received requests newly inserted by this pass, for the system notification. */
            val newReceivedRequests = mutableListOf<DashPayContactRequest>()
            Context.propagate(platformRepo.walletApplication.wallet!!.context)

            val lastContactRequestTimeToMe = if (dashPayContactRequestDao.countAllRequestsToUser(userId) > 0) {
                val lastTimeStamp = dashPayContactRequestDao.getLastTimestampToUser(userId)
                // if the last contact request was received in the past 10 minutes, then query for
                // contact requests that are 10 minutes before it.  If the last contact request was
                // more than 10 minutes ago, then query all contact requests that came after it.
                if (lastTimeStamp < System.currentTimeMillis() - DateUtils.MINUTE_IN_MILLIS * 10) {
                    lastTimeStamp
                } else {
                    lastTimeStamp - DateUtils.MINUTE_IN_MILLIS * 10
                }
            } else {
                0L
            }

            val lastContactRequestTimeFromMe = if (dashPayContactRequestDao.countAllRequestsFromUser(userId) > 0) {
                val lastTimeStamp = dashPayContactRequestDao.getLastTimestampFromUser(userId)
                // if the last contact request was received in the past 10 minutes, then query for
                // contact requests that are 10 minutes before it.  If the last contact request was
                // more than 10 minutes ago, then query all contact requests that came after it.
                if (lastTimeStamp < System.currentTimeMillis() - DateUtils.MINUTE_IN_MILLIS * 10) {
                    lastTimeStamp
                } else {
                    lastTimeStamp - DateUtils.MINUTE_IN_MILLIS * 10
                }
            } else {
                0L
            }

            updatingContactsOwner.set(thisPass)
            updatingContactsSince.set(contactSyncClock())
            dashPaySyncStatus.contactSyncStarted()
            updatingContacts.set(true)
            updateSyncStatus(PreBlockStage.Starting)
            updateSyncStatus(PreBlockStage.Initialization)
            if (!initialSync) {
                repairedKeyChains = checkDatabaseIntegrity(userId)
                updateSyncStatus(PreBlockStage.FixMissingProfiles)
            } else {
                // Refresh our own identity (revision/keys/balance) before the
                // full update. Non-fatal: this is a freshness optimization only,
                // and letting a failure here propagate previously aborted the
                // ENTIRE contact sync before the contact-request fetch below
                // ever ran (observed live, S21 2026-08-02: the legacy CBOR
                // identity-cache failure on our own contract-bound keys left an
                // iPhone acceptance undiscovered for ~16 minutes). The
                // repository call is itself cache-tolerant now (see
                // IdentityRepository.updateIdentity), so this guard only has to
                // absorb genuinely unexpected failures.
                try {
                    identityRepository.updateIdentity()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("could not refresh own identity before contact sync; continuing", e)
                }
            }

            // Get all out our contact requests
            val toContactDocuments = platform.contactRequests.get(
                userId,
                toUserId = false,
                afterTime = lastContactRequestTimeFromMe,
                retrieveAll = true
            )
            toContactDocuments.forEach {
                val contactRequest = ContactRequest(it)
                log.info("found accepted/sent request: ${contactRequest.toUserId}")
                val dashPayContactRequest = DashPayContactRequest.fromDocument(contactRequest)
                if (!dashPayContactRequestDao.exists(
                        dashPayContactRequest.userId,
                        dashPayContactRequest.toUserId,
                        contactRequest.accountReference
                    )
                ) {
                    log.info("adding accepted/send request to database: ${contactRequest.toUserId}")
                    userIdList.add(dashPayContactRequest.toUserId)
                    dashPayContactRequestDao.insert(dashPayContactRequest)
                    insertedContactRequest = true

                    // add our receiving from this contact keychain if it doesn't exist
                    addedContact = checkAndAddSentRequest(userId, contactRequest) || addedContact
                    log.info("contactRequest: added sent request from ${contactRequest.toUserId}")
                }
            }
            updateSyncStatus(PreBlockStage.GetReceivedRequests)
            // Get all contact requests where toUserId == userId, the users who have added me
            val fromContactDocuments = platform.contactRequests.get(
                userId,
                toUserId = true,
                afterTime = lastContactRequestTimeToMe,
                retrieveAll = true
            )
            fromContactDocuments.forEach {
                val dashPayContactRequest = DashPayContactRequest.fromDocument(it)
                val contactRequest = ContactRequest(it)
                log.info("found received request: ${dashPayContactRequest.userId}")
                if (!dashPayContactRequestDao.exists(
                        dashPayContactRequest.userId,
                        dashPayContactRequest.toUserId,
                        dashPayContactRequest.accountReference
                    )
                ) {
                    log.info("adding received request: ${dashPayContactRequest.userId} to database")
                    userIdList.add(dashPayContactRequest.userId)
                    dashPayContactRequestDao.insert(dashPayContactRequest)
                    insertedContactRequest = true
                    newReceivedRequests.add(dashPayContactRequest)

                    // add the sending to contact keychain if it doesn't exist
                    addedContact = checkAndAddReceivedRequest(userId, contactRequest) || addedContact
                    log.info("contactRequest: added received request from ${contactRequest.ownerId}")
                }
            }
            updateSyncStatus(PreBlockStage.GetSentRequests)

            if (!initialSync) {
                // If new keychains were added to the wallet, then update the bloom filters
                if (addedContact) {
                    postUpdateBloomFilters()
                }

                // obtain profiles from new contacts
                if (userIdList.isNotEmpty()) {
                    updateContactProfiles(userIdList.toList(), 0L)
                }

                updateSyncStatus(PreBlockStage.GetNewProfiles)

                coroutineScope {
                    try {
                        // One scrypt derivation (N=65536: ~0.9 s of CPU and a ~64 MB
                        // spike on a phone) shared by the secondary sync tasks below;
                        // upgradeIdentity used to derive its own copy. Repairing a
                        // missing contact keychain above still derives separately.
                        val myEncryptionKey = platformRepo.getWalletEncryptionKey()

                        awaitAll(
                            async {
                                identityRepository.upgradeIdentity(myEncryptionKey)
                            },
                            // fetch updated invitations
                            async {
                                if (Constants.SUPPORTS_INVITES) {
                                    topUpRepository.updateInvitations()
                                    // check for unused invites
                                    topUpRepository.checkInvites(myEncryptionKey)
                                    updateSyncStatus(PreBlockStage.GetInvites)
                                }
                            },
                            // fetch updated transaction metadata
                            async {
                                val shouldUpdate = System.currentTimeMillis() - lastMetadataUpdateTime >= NON_CONTACTS_UPDATE_PERIOD
                                if (shouldUpdate) {
                                    updateTransactionMetadata(myEncryptionKey)
                                    updateSyncStatus(PreBlockStage.TransactionMetadata)
                                    lastMetadataUpdateTime = System.currentTimeMillis()
                                }
                            }, // TODO: this is skipped in VOTING state, but shouldn't be
                            // fetch updated profiles from the network
                            async {
                                updateContactProfiles(userId, min(lastContactRequestTimeToMe, lastContactRequestTimeFromMe))
                                updateSyncStatus(PreBlockStage.GetUpdatedProfiles)
                            },
                            // check for unused topups
                            async {
                                val shouldUpdate = System.currentTimeMillis() - lastTopupUpdateTime >= NON_CONTACTS_UPDATE_PERIOD
                                if (shouldUpdate) {
                                    checkTopUps(myEncryptionKey)
                                    updateSyncStatus(PreBlockStage.Topups)
                                    lastTopupUpdateTime = System.currentTimeMillis()
                                }
                            }
                        )
                    } catch (e: Exception) {
                        log.error("error syncing secondary items: ", e)
                        return@coroutineScope
                    }
                }

            } else {
                if (config.get(DashPayConfig.FREQUENT_CONTACTS) == null) {
                    identityRepository.updateFrequentContacts()
                }
            }
            // Fire listeners if a contact request was inserted, whether or not a
            // keychain came with it. Gating this on `addedContact` alone meant a
            // received request whose sending keychain already existed never woke the
            // contacts/notification observers, so the home-screen bell stayed unlit.
            if (addedContact || insertedContactRequest || repairedKeyChains) {
                fireContactsUpdatedListeners()
                // Post-restore contact-attribution repair: display-cache rows planned
                // by CutoverUiDataService BEFORE the DIP-15 friendship keychains were
                // (re)established are cached with contactUsername=NULL and would stay
                // that way until the next ticker tick. A contact (or its keychain) was
                // just added, so re-run the idempotent sync/plan pass with fresh
                // contact resolution now. Fire-and-forget; inert pre-cutover.
                cutoverUiDataService.requestContactReResolution()
            }

            // Refresh the unseen-notification badge and (when warranted) post the
            // system notification. Deliberately NOT gated on `addedContact` or on an
            // active observer: ContactRequestNotificationService is application-scoped,
            // so the count is recomputed even when no screen is listening to the fire
            // above. Fail-soft — it swallows and logs its own errors.
            contactRequestNotificationService.onContactRequestsSynced(newReceivedRequests, initialSync)

            // Keep the SDK L1 wallet's DIP-15 friend chains in step with the
            // dashj contact set: this dashj sync just (re)built the DashPay
            // receiving/sending keychains, but the SDK wallet only learns of
            // contacts through its own contact-sync path (never driven here).
            // Provision them so contact/username payments are captured on the
            // SDK scan too. Forced when a contact was just (un)established so
            // the new friend account provisions immediately; otherwise
            // throttled — the binder no-ops unless a USE_KOTLIN_SDK_* flag is
            // on and a wallet is bound. Fire-and-forget (never blocks sync).
            sdkWalletBinder.provisionContactAccountsInBackground(force = addedContact || repairedKeyChains)

            // One-shot-per-process DIP-15 derivation evidence. The contact set
            // and its friendship keychains are established by the time this pass
            // reaches here, which is exactly what the line needs. Read-only and
            // failure-contained; see ContactDerivationFactsLogger.
            ContactDerivationFactsLogger.logOnce(
                ourIdentityId = userId,
                wallet = platformRepo.walletApplication.wallet!!,
                contactRequestDao = dashPayContactRequestDao,
                profileDao = dashPayProfileDao
            )

            updateSyncStatus(PreBlockStage.Complete)

            // A successful pass resets the failed-update retry budget and marks
            // any still-pending retry as redundant (it will no-op).
            contactUpdateRetryPolicy.onSuccess()

            log.info("updating contacts and profiles took $watch")
        } catch (_: CancellationException) {
            log.info("updating contacts canceled")
        } catch (e: Exception) {
            log.error(platformRepo.formatExceptionMessage("error updating contacts", e))
            // Don't go silent on failure: without this, a single crashed run
            // left contact discovery waiting for the next app-lifecycle
            // trigger (observed live: an acceptance undiscovered for ~16
            // minutes). Bounded — see scheduleContactUpdateRetry.
            scheduleContactUpdateRetry(initialSync)
        } finally {
            // Release only while this pass still owns the guard: after a
            // stale takeover (or a RecoveryComplete overlap) the guard
            // belongs to a newer pass, whose claim must survive this unwind.
            if (updatingContactsOwner.compareAndSet(thisPass, null)) {
                updatingContactsSince.set(0L)
                updatingContacts.set(false)
                // Settled on ANY ending, including a failed one: the pass is
                // over and the ticker retries, whereas counting only success
                // would pin "syncing" forever on a broken connection.
                dashPaySyncStatus.contactSyncFinished()
            }

            counterForReport++
            if (counterForReport % 8 == 0) {
                // record the report to the logs every 2 minutes
                log.info(platform.client.reportNetworkStatus())
            }
        }
        // This needs to be here to ensure that the pre-block download stage always completes
        // This block used to be the above finally block, but was moved here to fix some issues
        if (preDownloadBlocks.get()) {
            finishPreBlockDownload()
        }
    }

    /**
     * Schedule one bounded retry of a FAILED [updateContactRequests] run (see
     * [ContactUpdateRetryPolicy] for the incident and the budget semantics).
     * Scope-local — deliberately no WorkManager: the retry only matters while
     * this process (and [syncScope]) is alive, because a fresh process re-runs
     * the update from its own startup triggers anyway.
     *
     * Re-entrancy: a retry that fails again lands back here and consumes the
     * next unit of budget, so a persistent failure retries at most
     * [ContactUpdateRetryPolicy.DEFAULT_MAX_CONSECUTIVE_RETRIES] times
     * (~[CONTACT_UPDATE_RETRY_DELAY] apart) and then waits for an external
     * trigger. A success anywhere (including a concurrent ticker/resume run)
     * resets the budget and turns a pending retry into a no-op.
     */
    private fun scheduleContactUpdateRetry(initialSync: Boolean) {
        if (!contactUpdateRetryPolicy.onFailureShouldRetry()) {
            log.warn(
                "contact update failed {} consecutive times — retry budget exhausted; waiting for " +
                    "the next external trigger (ticker/resume/contacts screen)",
                contactUpdateRetryPolicy.failureCount
            )
            return
        }
        if (contactUpdateRetryJob?.isActive == true) {
            return
        }
        log.info(
            "contact update failed (consecutive failure {}) — retrying in {}",
            contactUpdateRetryPolicy.failureCount,
            CONTACT_UPDATE_RETRY_DELAY
        )
        contactUpdateRetryJob = syncScope.launch {
            delay(CONTACT_UPDATE_RETRY_DELAY)
            // A regular run (ticker / resume / contacts screen) may have
            // succeeded while this retry was pending — skip the redundant pass.
            if (!contactUpdateRetryPolicy.retryStillWarranted) {
                log.info("skipping contact-update retry: a later run already succeeded")
                return@launch
            }
            log.info("retrying contact update after earlier failure")
            updateContactRequests(initialSync)
        }
    }

    override fun requestContactUpdate() {
        syncScope.launch {
            try {
                updateContactRequests(initialSync = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Fire-and-forget by contract; the periodic sync will retry.
                log.warn("requested contact update failed", e)
            }
        }
    }

    override fun updateSyncStatus(stage: PreBlockStage) {
        log.info("updateSyncStatus: ${stage.name}")
        if (stage == PreBlockStage.Starting && lastPreBlockStage != PreBlockStage.None) {
            log.debug("skipping ${stage.name} because an identity was restored")
            return
        }
        if (preDownloadBlocks.get()) {
            firePreBlockProgressListeners(stage)
            lastPreBlockStage = stage
        } else {
            log.debug("skipping ${stage.name} because PREBLOCKS is OFF")
        }
    }

    private suspend fun checkAndAddSentRequest(
        userId: String,
        contactRequest: ContactRequest,
        encryptionKey: KeyParameter? = null
    ): Boolean {
        val contact = EvolutionContact(userId, contactRequest.toUserId.toString())
        try {
            if (!platformRepo.walletApplication.wallet!!.hasReceivingKeyChain(contact)) {
                Context.propagate(walletApplication.wallet!!.context)
                log.info("adding accepted/send request to wallet: ${contactRequest.toUserId}")
                // getContactIdentity tolerates the legacy identity cache being
                // unable to CBOR-serialize a v4.1 identity (e.g. an iOS contact);
                // identities.get would otherwise throw "No converter for ..."
                // and drop this reconciled contact.
                // Bounded: this legacy DapiClient fetch has no deadline of its
                // own and dominated the field contact sync (11.10.86: ~13
                // stalls of ~32-33 s inside "updating contacts and profiles
                // took 6.185 min"). A null answer takes the SAME path a fetch
                // failure already took — the contact is retried on the next
                // pass — so a slow-but-working node keeps working (see
                // LEGACY_CONTACT_QUERY_TIMEOUT_MS for why the bound is
                // generous rather than the SDK path's 6 s).
                val lookup = boundedLegacyPlatformQuery(
                    "getContactIdentity(sent request)"
                ) { platform.getContactIdentity(contactRequest.toUserId) }
                val contactIdentity = lookup?.orElse(null)
                if (contactIdentity == null) {
                    // The timeout (or a missing identity) used to fall through to
                    // `contactIdentity!!` and surface as an "Unknown error -
                    // NullPointerException" for this contact. Skip it instead:
                    // the request row is already in the database, so the next
                    // sync's database-integrity check retries the keychain.
                    log.info(
                        "adding accepted/sent request {} to wallet skipped for this pass: {}; " +
                            "the next sync retries it",
                        contactRequest.toUserId, contactIdentitySkipReason(lookup)
                    )
                    return false
                }
                var myEncryptionKey = encryptionKey
                if (encryptionKey == null && platformRepo.walletApplication.wallet!!.isEncrypted) {
                    val password = try {
                        // always create a SecurityGuard when it is required
                        val securityGuard = SecurityGuard.getInstance()
                        securityGuard.retrievePassword()
                    } catch (e: SecurityGuardException) {
                        log.error("There was an error retrieving the wallet password", e)
                        analytics.logError(e, "There was an error retrieving the wallet password")
                        platformRepo.fireSeriousErrorListeners(SeriousError.MissingEncryptionIV)
                        null
                    } ?: return false
                    // Don't bother with DeriveKeyTask here, just call deriveKey
                    myEncryptionKey =
                        platformRepo.walletApplication.wallet!!.keyCrypter!!.deriveKey(password)
                }
                identityRepository.blockchainIdentity!!.addPaymentKeyChainFromContact(
                    contactIdentity,
                    contactRequest,
                    myEncryptionKey!!
                )
                return true
            }
        } catch (e: KeyCrypterException) {
            // we can't send payments to this contact due to an invalid encryptedPublicKey
            log.info("ContactRequest: error ${e.message}", e)
        } catch (e: Exception) {
            platformRepo.formatExceptionMessage("check and add sent requests: error", e)
        }
        return false
    }

    private suspend fun checkAndAddReceivedRequest(
        userId: String,
        contactRequest: ContactRequest,
        encryptionKey: KeyParameter? = null
    ): Boolean {
        // add the sending to contact keychain if it doesn't exist
        val contact = EvolutionContact(
            userId,
            0,
            contactRequest.ownerId.toString(),
            contactRequest.accountReference
        )
        try {
            Context.propagate(platformRepo.walletApplication.wallet!!.context)
            if (!platformRepo.walletApplication.wallet!!.hasSendingKeyChain(contact)) {
                log.info("adding received request: ${contactRequest.ownerId} to wallet")
                // getContactIdentity tolerates the legacy identity cache being
                // unable to CBOR-serialize a v4.1 identity (e.g. an iOS contact);
                // identities.get would otherwise throw "No converter for ..." and
                // this received request would never be added to the wallet.
                // Bounded exactly like the sent-request path above.
                val lookup = boundedLegacyPlatformQuery(
                    "getContactIdentity(received request)"
                ) { platform.getContactIdentity(contactRequest.ownerId) }
                val contactIdentity = lookup?.orElse(null)
                if (contactIdentity == null) {
                    // Same as the sent-request path above.
                    log.info(
                        "adding received request {} to wallet skipped for this pass: {}; " +
                            "the next sync retries it",
                        contactRequest.ownerId, contactIdentitySkipReason(lookup)
                    )
                    return false
                }
                var myEncryptionKey = encryptionKey
                if (encryptionKey == null && platformRepo.walletApplication.wallet!!.isEncrypted) {
                    val password = try {
                        // always create a SecurityGuard when it is required
                        val securityGuard = SecurityGuard.getInstance()
                        securityGuard.retrievePassword()
                    } catch (e: SecurityGuardException) {
                        log.error("There was an error retrieving the wallet password", e)
                        analytics.logError(e, "There was an error retrieving the wallet password")
                        platformRepo.fireSeriousErrorListeners(SeriousError.MissingEncryptionIV)
                        null
                    } ?: return false
                    // Don't bother with DeriveKeyTask here, just call deriveKey
                    myEncryptionKey =
                        platformRepo.walletApplication.wallet!!.keyCrypter!!.deriveKey(password)
                }
                identityRepository.blockchainIdentity!!.addPaymentKeyChainToContact(
                    contactIdentity,
                    contactRequest,
                    myEncryptionKey!!
                )
                return true
            }
        } catch (e: KeyCrypterException) {
            // we can't send payments to this contact due to an invalid encryptedPublicKey
            log.info("ContactRequest: error ${e.message}", e)
        } catch (e: Exception) {
            platformRepo.formatExceptionMessage("check and add received requests: error", e)
        }
        return false
    }

    /**
     * Fetches updated profiles associated with contacts of userId after lastContactRequestTime
     */
    private suspend fun updateContactProfiles(userId: String, lastContactRequestTime: Long) {
        val watch = Stopwatch.createStarted()
        val userIdSet = hashSetOf<String>()

        val toContactDocuments = dashPayContactRequestDao.loadToOthers(userId)
        toContactDocuments.forEach {
            userIdSet.add(it.toUserId)
        }
        val fromContactDocuments = dashPayContactRequestDao.loadFromOthers(userId)
        fromContactDocuments.forEach {
            userIdSet.add(it.userId)
        }

        invitationsDao.loadAll().forEach {
            userIdSet.add(it.userId)
        }

        // Also add our ownerId to get our profile, in case it was updated on a different device
        userIdSet.add(userId)

        updateContactProfiles(userIdSet.toList(), lastContactRequestTime)
        log.info("updating contacts and profiles took $watch")
    }

    /**
     * Fetches updated profiles of users in userIdList after lastContactRequestTime
     *
     * if lastContactRequestTime is 0, then all profiles are retrieved
     *
     * Any size of userIdList is handled: the profile lookup batches the ids
     * by 100 and returns at most one document per id, and the name lookup
     * asks for each identity's names separately.
     */
    private suspend fun updateContactProfiles(
        userIdList: List<String>,
        lastContactRequestTime: Long,
        checkingIntegrity: Boolean = false
    ) {
        try {
            if (userIdList.isNotEmpty()) {
                val identifierList = userIdList.map { Identifier.from(it) }
                // Phase 3d (docs/kotlin-sdk-migration-plan.md): profile
                // retrieval via the Kotlin SDK behind USE_KOTLIN_SDK_DPNS_READS
                // (default off). Null means "flag off or SDK path failed" —
                // fall through to the unchanged dashj-platform query. dashj's
                // getList ignores lastContactRequestTime (getListHelper builds
                // only whereIn($ownerId) + orderBy), so parity needs no
                // $updatedAt clause on the SDK path.
                val profileDocuments = sdkProfileQueries.getProfileDocumentsOrNull(identifierList)
                    ?: platform.profiles.getList(
                        identifierList,
                        lastContactRequestTime
                    )
                val profileById = profileDocuments.associateBy({ it.ownerId }, { it })

                // The contacts' names through the Kotlin SDK, one query per identity. Null
                // is unknown for the whole batch, not "no names": it ends this pass (the
                // catch below) so stored names are not replaced from a partial answer.
                val nameDocuments = checkNotNull(
                    sdkUsernameQueries.getDomainDocumentsForIdentitiesOrNull(identifierList)
                ) { "DPNS lookup unavailable" }.map { DomainDocument(it) }
                val nameById = contactNameByIdentity(nameDocuments)

                preferOwnRecordPrimary(nameById, nameDocuments)

                for (id in profileById.keys) {
                    if (nameById.containsKey(id)) {
                        updateDashPayProfile(nameById, id, profileById, checkingIntegrity)
                    } else {
                        log.info("domain document for $id could not be found, though a profile exists")
                    }
                }
                // handle any domain documents without a profile
                val remainingNames = nameById.filter { !profileById.keys.contains(it.key) }
                for (id in remainingNames) {
                    updateDashPayProfile(nameById, id.key, mapOf(), checkingIntegrity)
                }

                // add a blank profile for any identity that is still missing a profile
                if (lastContactRequestTime == 0L) {
                    val remainingMissingProfiles = userIdList.filter {
                        !profileById.containsKey(
                            Identifier.from(it)
                        )
                    }
                    for (identityId in remainingMissingProfiles) {
                        val nameDocument = nameById[Identifier.from(identityId)]
                        // what happens if there is no username for the identity? crash
                        if (nameDocument != null) {
                            val username = nameDocument.label
                            val identityIdForName = platformRepo.getIdentityForName(nameDocument)
                            dashPayProfileDao.insert(
                                DashPayProfile(
                                    identityIdForName.toString(),
                                    username
                                )
                            )
                        } else {
                            log.info("no username found for $identityId")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            platformRepo.formatExceptionMessage("update contact profiles", e)
        }
    }

    /**
     * This wallet's own identity owns several names (a replacement registered next to the old
     * instant secondary): its profile carries the identity record's chosen primary, the same
     * rule profile recovery applies ([IdentityRepository.ownProfileUsername]), not whichever
     * name the heuristic above kept. Best effort: an unreadable record keeps that choice.
     */
    private suspend fun preferOwnRecordPrimary(
        nameById: HashMap<Identifier, DomainDocument>,
        nameDocuments: List<DomainDocument>
    ) {
        try {
            val ownUserId = identityRepository.loadBlockchainIdentityBaseData().userId ?: return
            val ownId = Identifier.from(ownUserId)
            val owned = nameDocuments.filter { it.namedIdentityId() == ownId }
            if (owned.isEmpty()) return
            val chosen = identityRepository.ownProfileUsername(owned.map { it.label }) ?: return
            val normalized = DpnsNames.normalizeLabel(chosen)
            owned.firstOrNull { DpnsNames.normalizeLabel(it.label) == normalized }?.let { nameById[ownId] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not apply the record's primary to the own profile name", e)
        }
    }

    private suspend fun updateDashPayProfile(
        nameById: HashMap<Identifier, DomainDocument>,
        id: Identifier,
        profileById: Map<Identifier, Document>,
        checkingIntegrity: Boolean
    ) {
        val nameDocument = nameById[id]!! // what happens if there is no username for the identity? crash
        val username = nameDocument.label
        val identityId = platformRepo.getIdentityForName(nameDocument)

        val profileDocument = profileById[id]

        val profile = if (profileDocument != null) {
            DashPayProfile.fromDocument(profileDocument, username)
        } else {
            DashPayProfile(identityId.toString(), username)
        }

        dashPayProfileDao.insert(profile)
        if (checkingIntegrity) {
            log.info("check database integrity: adding missing profile $username:$id")
        }
    }

    /**
     * Repairs what an earlier contact pass left half-done: re-adds DIP-15
     * friend key chains for stored request rows that are missing from the
     * wallet (a skipped `getContactIdentity` lookup), and re-fetches contacts
     * that have no profile. The incremental contact fetch never revisits a
     * stored row, so this pass is the only retry for both — see
     * [ContactIntegrityRepair] for the field incident and the bounds.
     *
     * Rebuilding a request document (`toContactRequest` -> `Documents.create`)
     * needs the dashpay data contract LOADED, and nothing in the sync path
     * loads it — the old "skip until loaded" guard therefore skipped every
     * pass. The contract is now loaded here ([ensureDashPayContractLoaded],
     * bounded and backed off), and only when a key chain is actually missing;
     * documents are still only built once it is loaded. Profile repair needs
     * no contract and runs regardless.
     *
     * @return true when a key chain was added to the wallet
     */
    private suspend fun checkDatabaseIntegrity(userId: String): Boolean {
        val watch = Stopwatch.createStarted()
        log.info("check database integrity: starting")
        return try {
            val wallet = platformRepo.walletApplication.wallet
            if (wallet == null) {
                log.warn("check database integrity: skipped — no wallet is loaded")
                return false
            }
            Context.propagate(wallet.context)
            val result = contactIntegrityRepair.run(
                sentRequests = dashPayContactRequestDao.loadToOthers(userId),
                receivedRequests = dashPayContactRequestDao.loadFromOthers(userId),
                hasKeyChain = { row, direction ->
                    when (direction) {
                        // the same checks checkAndAddSentRequest / checkAndAddReceivedRequest make
                        ContactIntegrityRepair.Direction.SENT ->
                            wallet.hasReceivingKeyChain(EvolutionContact(userId, row.toUserId))
                        ContactIntegrityRepair.Direction.RECEIVED ->
                            wallet.hasSendingKeyChain(EvolutionContact(userId, 0, row.userId, row.accountReference))
                    }
                },
                ensureContractLoaded = { ensureDashPayContractLoaded(platform.platform) },
                addKeyChain = { row, direction ->
                    when (direction) {
                        ContactIntegrityRepair.Direction.SENT ->
                            checkAndAddSentRequest(userId, row.toContactRequest(platform.platform))
                        ContactIntegrityRepair.Direction.RECEIVED ->
                            checkAndAddReceivedRequest(userId, row.toContactRequest(platform.platform))
                    }
                },
                hasProfile = { dashPayProfileDao.loadByUserId(it) != null },
                fetchProfiles = { updateContactProfiles(it, 0, true) }
            )
            log.info(
                "check database integrity: key chains missing={} added={} deferred={} contractUnavailable={}; " +
                    "profiles re-fetched={}",
                result.keyChainsMissing,
                result.keyChainsAdded,
                result.keyChainsDeferred,
                result.contractUnavailable,
                result.profilesRefetched.size
            )
            // If new keychains were added to the wallet, then update the bloom filters
            if (result.keyChainsAdded > 0) {
                postUpdateBloomFilters()
            }
            result.keyChainsAdded > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            platformRepo.formatExceptionMessage("check database integrity", e)
            false
        } finally {
            log.info("check database integrity complete in $watch")
        }
    }

    override fun postUpdateBloomFilters() {
        MainScope().launch {
            updateBloomFilters()
        }
    }

    /**
     * Fetches TxMetadata documents newer than the stored watermark (minus a
     * 10-minute overlap), decrypts them with [myEncryptionKey], and imports each
     * new document's items into the metadata table. Transactions only the SDK
     * store holds are resolved in one batch ([TransactionMetadataProvider.withBatchedImport]).
     */
    private suspend fun updateTransactionMetadata(myEncryptionKey: KeyParameter?) {
        val watch = Stopwatch.createStarted()

        val lastTxMetadataRequestTime = if (transactionMetadataDocumentDao.countAllRequests() > 0) {
            val lastTimeStamp = transactionMetadataDocumentDao.getLastTimestamp()
            // if the last txmetadata document was received in the past 10 minutes, then query for
            // documents that are 10 minutes before it.  If the tx metadata documented was
            // more than 10 minutes ago, then query all metadata documents that came after it.
            if (lastTimeStamp < System.currentTimeMillis() - DateUtils.MINUTE_IN_MILLIS * 10) {
                lastTimeStamp
            } else {
                lastTimeStamp - DateUtils.MINUTE_IN_MILLIS * 10
            }
        } else {
            0L
        }

        log.info("fetching TxMetadataDocuments from {}", lastTxMetadataRequestTime)

        val items = identityRepository.blockchainIdentity!!
            .getTxMetaData(lastTxMetadataRequestTime, myEncryptionKey)

        if (items.isEmpty()) {
            // Distinguish "the network has nothing newer" from "the fetch did
            // not happen": previously both looked identical (silence) in a
            // support log, which is exactly the ambiguity this diagnoses.
            log.info(
                "TxMetadata fetch: 0 documents newer than {} — nothing to apply " +
                    "(stored locally: {} documents)",
                lastTxMetadataRequestTime,
                transactionMetadataDocumentDao.countAllRequests()
            )
            return
        }
        log.info(
            "TxMetadata fetch: {} document(s) returned for watermark {}",
            items.size, lastTxMetadataRequestTime
        )

        // val lastItem = items.keys.last()
        // lastItem.createdAt?.let {
        //    configuration.txMetadataUpdateTime = it
        // }
        log.info("processing TxMetadataDocuments: {}", items.toString())

        var docsNew = 0
        var docsAlreadyHeld = 0
        // Every txid this fetch can import, so a transaction only the SDK store holds
        // is resolved in one batch instead of one wallet-wide walker pass per txid.
        val fetchedTxIds = importableTxIds(items) { doc -> transactionMetadataDocumentDao.count(doc.id) != 0 }
        transactionMetadataProvider.withBatchedImport(fetchedTxIds) {
            items.forEach { (doc, list) ->
                if (transactionMetadataDocumentDao.count(doc.id) == 0) {
                    docsNew++
                    val timestamp = doc.updatedAt!!
                    log.info("processing TxMetadata: ${doc.id} with ${list.size} items")
                    list.forEach { metadata ->
                        if (metadata.isNotEmpty()) {
                            val txIdAsHash = Sha256Hash.wrapReversed(metadata.txId)
                            val cachedItems = transactionMetadataChangeCacheDao.findAfter(
                                txIdAsHash.toTxId(), // tx hash is stored in LE
                                timestamp
                            )
                            log.info(
                                "processing TxMetadata: found ${cachedItems.size} related items in this document"
                            )

                            // what if the updates from platform are older

                            // if not change the main table

                            // we need to find a new way -- how can we know that we should change something?
                            // should we save to the DB table?
                            val metadataDocumentRecord = TransactionMetadataDocument(
                                doc.id,
                                doc.updatedAt!!,
                                txIdAsHash.toTxId()
                            )
                            val updatedMetadata = TransactionMetadata(txIdAsHash.toTxId(), 0, org.dash.wallet.common.money.Coin.ZERO, TransactionCategory.Invalid)
                            var iconUrl: String? = null
                            val giftCard = GiftCard(txIdAsHash.toTxId())

                            metadata.timestamp?.let { timestamp ->
                                metadataDocumentRecord.sentTimestamp = timestamp
                                log.info("processing TxMetadata: sent time stamp")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.sentTimestamp != null && it.sentTimestamp != timestamp
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: service change: changing timestamp")
                                    updatedMetadata.timestamp = timestamp
                                }
                            }
                            metadata.service?.let { service ->
                                metadataDocumentRecord.service = service
                                log.info("processing TxMetadata: service change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.service != null && it.service != service
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: service change: changing service")
                                    updatedMetadata.service = service
                                }
                            }
                            metadata.memo?.let { memo ->
                                metadataDocumentRecord.memo = memo
                                log.info(
                                    "processing TxMetadata: memo change: {}",
                                    cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.memo != null && it.memo != memo
                                    }
                                )
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.memo != null && it.memo != memo
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: memo change: changing memo")
                                    updatedMetadata.memo = memo
                                }
                            }
                            metadata.taxCategory?.let { taxCategoryAsString ->
                                TaxCategory.fromValue(taxCategoryAsString)?.let { taxCategory ->
                                    metadataDocumentRecord.taxCategory = taxCategory
                                    log.info("processing TxMetadata: tax category change")
                                    if (cachedItems.find {
                                            it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                                it.taxCategory != null && it.taxCategory?.name != taxCategoryAsString
                                        } == null
                                    ) {
                                        log.info("processing TxMetadata: tax category change: changing category")
                                        updatedMetadata.taxCategory = taxCategory
                                    }
                                }
                            }
                            if (metadata.exchangeRate != null && metadata.currencyCode != null) {
                                metadataDocumentRecord.rate = metadata.exchangeRate
                                metadataDocumentRecord.currencyCode = metadata.currencyCode

                                val prevItem = cachedItems.find {
                                    it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                        it.currencyCode != null && it.rate != null &&
                                        (
                                            it.currencyCode != metadata.currencyCode ||
                                                it.rate != metadata.exchangeRate.toString()
                                            )
                                }
                                log.info("processing TxMetadata: exchange rate change change: $prevItem")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.currencyCode != null && it.rate != null &&
                                            (
                                                it.currencyCode != metadata.currencyCode ||
                                                    it.rate != metadata.exchangeRate.toString()
                                                )
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: exchange rate change change: setting rate")
                                    updatedMetadata.currencyCode = metadata.currencyCode
                                    updatedMetadata.rate = metadata.exchangeRate.toString()
                                }
                            }
                            metadata.customIconUrl?.let { url ->
                                metadataDocumentRecord.customIconUrl = url
                                log.info("processing TxMetadata: custom icon url change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.customIconUrl != null && it.customIconUrl != url
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: custom icon url change: changing icon")
                                    iconUrl = url
                                }
                            }
                            metadata.giftCardNumber?.let { number ->
                                metadataDocumentRecord.giftCardNumber = number
                                log.info("processing TxMetadata: gift card number change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.giftCardNumber != null && it.giftCardNumber != number
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: gift card number change: changing number")
                                    giftCard.number = number
                                }
                            }
                            metadata.giftCardPin?.let { pin ->
                                metadataDocumentRecord.giftCardPin = pin
                                log.info("processing TxMetadata: gift card pin change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.giftCardPin != null && it.giftCardPin != pin
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: gift card pin change: changing pin")
                                    giftCard.pin = pin
                                }
                            }
                            metadata.merchantName?.let { name ->
                                metadataDocumentRecord.merchantName = name
                                log.info("processing TxMetadata: merchant name change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.merchantName != null && it.merchantName != name
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: merchant name change: changing name")
                                    giftCard.merchantName = name
                                }
                            }
                            metadata.originalPrice?.let { price ->
                                metadataDocumentRecord.originalPrice = price
                                log.info("processing TxMetadata: gift card price change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.createdAt!! &&
                                            it.originalPrice != null && it.originalPrice != price
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: gift card price change: changing price")
                                    giftCard.price = price
                                }
                            }
                            metadata.barcodeValue?.let { barcodeValue ->
                                metadataDocumentRecord.barcodeValue = barcodeValue
                                log.info("processing TxMetadata: barcode value change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.barcodeValue != null && it.barcodeValue != barcodeValue
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: barcode value change: changing value")
                                    giftCard.barcodeValue = barcodeValue
                                }
                            }
                            metadata.barcodeFormat?.let { barcodeFormat ->
                                metadataDocumentRecord.barcodeFormat = barcodeFormat
                                log.info("processing TxMetadata: barcode format change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.barcodeFormat != null && it.barcodeFormat != barcodeFormat
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: barcode value change: changing value")
                                    try {
                                        giftCard.barcodeFormat = BarcodeFormat.valueOf(barcodeFormat)
                                    } catch (e: IllegalArgumentException) {
                                        log.warn("Invalid barcode format: {}", barcodeFormat, e)
                                    }
                                }
                            }
                            metadata.merchantUrl?.let { url ->
                                metadataDocumentRecord.merchantUrl = url
                                log.info("processing TxMetadata: merchant url change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.merchantUrl != null && it.merchantUrl != url
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: merchant url change: changing url")
                                    giftCard.merchantUrl = url
                                }
                            }
                            metadata.order?.let { order ->
                                metadataDocumentRecord.order = order
                                log.info("processing TxMetadata: order change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.order != null && it.order != order
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: order change: changing order")
                                    giftCard.note = order
                                }
                            }
                            metadata.giftCardChallenge?.let { challenge ->
                                metadataDocumentRecord.giftCardChallenge = challenge
                                log.info("processing TxMetadata: gift card challenge change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.giftCardChallenge != null && it.giftCardChallenge != challenge
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: gift card challenge change: changing challenge")
                                    giftCard.redeemUrlChallenge = challenge
                                }
                            }
                            metadata.index?.let { index ->
                                metadataDocumentRecord.index = index
                                log.info("processing TxMetadata: gift card index change")
                                if (cachedItems.find {
                                        it.txId == txIdAsHash && it.cacheTimestamp > doc.updatedAt!! &&
                                            it.index != null && it.index != index
                                    } == null
                                ) {
                                    log.info("processing TxMetadata: gift card index change: changing index")
                                    giftCard.index = index
                                }
                            }

                            log.info("syncing metadata with platform updates: $updatedMetadata")
                            transactionMetadataProvider.syncPlatformMetadata(txIdAsHash.toTxId(), updatedMetadata, giftCard, iconUrl)
                            log.info("adding TxMetadataItem: {}", metadata)
                            transactionMetadataDocumentDao.insert(metadataDocumentRecord)
                        } else {
                            log.info("not adding TxMetadataItem: {} since it is empty", metadata)
                        }
                    }

                    // configuration.txMetadataUpdateTime = doc.createdAt!!
                } else {
                    docsAlreadyHeld++
                    log.info("TxMetadataDocument:  this item already exists ${doc.id}")
                }
            }
        }

        // One line that answers "did anything actually arrive and land?" — the
        // question a support log could not previously answer, because a fetch
        // that returned only already-held documents looked the same as one that
        // returned nothing at all.
        log.info(
            "TxMetadata fetch summary: {} document(s) returned, {} new (applied), {} already held; " +
                "{} document(s) now stored locally; took {}",
            items.size, docsNew, docsAlreadyHeld,
            transactionMetadataDocumentDao.countAllRequests(), watch
        )
    }

    /**
     * @param shouldStop checked before each document is submitted; the SDK
     *   publishes on this thread, so this and cancellation of the caller are
     *   the only ways to stop it part way (see [publishStoppingBetweenDocuments])
     */
    private suspend fun publishTransactionMetadata(
        txMetadataItems: List<TransactionMetadataCacheItem>,
        myEncryptionKey: KeyParameter?,
        shouldStop: () -> Boolean = { false },
        progressListener: (suspend (Int) -> Unit)? = null
    ): Int {
        if (!identityRepository.hasBlockchainIdentity) {
            return 0
        }
        progressListener?.invoke(0)
        log.info(PUBLISH, txMetadataItems.joinToString("\n") { it.toString() })
        val metadataList = txMetadataItems.map {
            TxMetadataItem(
                it.txId.bytes.reversedArray(), // tx hash is stored in LE
                it.sentTimestamp,
                it.memo,
                // Decimal form first: a rate an older writer stored in the smallest
                // unit would be published as billions per DASH (decimalRateString).
                it.rate?.let { rate -> de.schildbach.wallet.service.decimalRateString(rate).toDouble() },
                it.currencyCode,
                it.taxCategory?.name?.lowercase(),
                it.service,
                it.customIconUrl,
                it.giftCardNumber,
                it.giftCardPin,
                it.merchantName,
                it.originalPrice,
                it.barcodeValue,
                it.barcodeFormat,
                it.merchantUrl,
                null,
                it.order,
                it.giftCardChallenge,
                it.index
            )
        }
        progressListener?.invoke(10)
        //val walletEncryptionKey = platformRepo.getWalletEncryptionKey()
        val keyIndex = 1 + transactionMetadataDocumentDao.countAllRequests()
        publishStoppingBetweenDocuments(
            shouldStop,
            onProgress = { progress ->
                syncScope.launch(Dispatchers.IO) {
                    progressListener?.invoke(10 + progress * 90 / 100)
                }
            }
        ) { sdkProgressListener ->
            identityRepository.blockchainIdentity!!.publishTxMetaData(
                metadataList,
                myEncryptionKey,
                keyIndex,
                TxMetadataDocument.VERSION_PROTOBUF,
                sdkProgressListener
            )
        }
        return txMetadataItems.size
    }

    private fun mergeTransactionMetadataDocuments(txId: Sha256Hash, docs: List<TransactionMetadataDocument>): TransactionMetadataCacheItem {
        return TransactionMetadataCacheItem(
            cacheTimestamp = docs.lastOrNull()?.timestamp ?: 0,
            txId = txId.toTxId(),
            sentTimestamp = docs.lastOrNull { it.sentTimestamp != null }?.sentTimestamp,
            taxCategory = docs.lastOrNull { it.taxCategory != null }?.taxCategory,
            currencyCode = docs.lastOrNull { it.currencyCode != null }?.currencyCode,
            rate = docs.lastOrNull { it.rate != null }?.rate.toString(),
            memo = docs.lastOrNull { it.memo != null }?.memo,
            service = docs.lastOrNull { it.service != null }?.service,
            customIconUrl = docs.lastOrNull { it.customIconUrl != null }?.customIconUrl,
            giftCardNumber = docs.lastOrNull { it.giftCardNumber != null }?.giftCardNumber,
            giftCardPin = docs.lastOrNull { it.giftCardPin != null }?.giftCardPin,
            merchantName = docs.lastOrNull { it.merchantName != null }?.merchantName,
            originalPrice = docs.lastOrNull { it.originalPrice != null }?.originalPrice,
            barcodeValue = docs.lastOrNull { it.barcodeValue != null }?.barcodeValue,
            barcodeFormat = docs.lastOrNull { it.barcodeFormat != null }?.barcodeFormat,
            merchantUrl = docs.lastOrNull { it.merchantUrl != null }?.merchantUrl,
            order = docs.lastOrNull { it.order != null }?.order,
            giftCardChallenge = docs.lastOrNull { it.giftCardChallenge != null}?.giftCardChallenge,
            index = docs.lastOrNull { it.index != null }?.index
        )
    }

    /**
     * Re-merge platform metadata already on this device into the UI-visible
     * table, once.
     *
     * Documents fetched before the `syncPlatformMetadata` fallback fix were
     * stored in `transaction_metadata_platform` and then dropped before they
     * reached `transaction_metadata`, so a wallet could hold thousands of
     * fetched rows and display none of them. The fetch watermark means those
     * documents will never be delivered again, so without this the only repair
     * would be clearing the metadata store — and the documents already carry
     * every field, so no network round trip is needed.
     *
     * Idempotent and best-effort: guarded by a one-shot flag, and a failure
     * leaves the flag unset so the next launch retries.
     */
    private suspend fun remergeStoredPlatformMetadataOnce() {
        if (dashPayConfig.get(DashPayConfig.TRANSACTION_METADATA_REMERGE_DONE) == true) return
        val watch = Stopwatch.createStarted()
        try {
            val docs = transactionMetadataDocumentDao.load()
            if (docs.isEmpty()) {
                dashPayConfig.set(DashPayConfig.TRANSACTION_METADATA_REMERGE_DONE, true)
                return
            }
            val byTx = docs.groupBy { it.txId }
            log.info(
                "TxMetadata re-merge: {} stored document row(s) across {} transaction(s)",
                docs.size, byTx.size
            )
            var merged = 0
            // One SDK batch for the transactions only the SDK store holds; see withBatchedImport.
            transactionMetadataProvider.withBatchedImport(byTx.keys) {
                for ((txId, rows) in byTx) {
                    try {
                        val item = mergeTransactionMetadataDocuments(txId.toSha256Hash(), rows)
                        val metadata = TransactionMetadata(
                            txId,
                            item.sentTimestamp ?: 0,
                            org.dash.wallet.common.money.Coin.ZERO,
                            TransactionCategory.Invalid,
                            item.taxCategory,
                            item.currencyCode,
                            item.rate,
                            item.memo ?: "",
                            service = item.service
                        )
                        transactionMetadataProvider.syncPlatformMetadata(txId, metadata, null, null)
                        merged++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.info("TxMetadata re-merge: skipped {} ({})", txId, e.message)
                    }
                }
            }
            dashPayConfig.set(DashPayConfig.TRANSACTION_METADATA_REMERGE_DONE, true)
            log.info(
                "TxMetadata re-merge: merged {} of {} transaction(s) in {}",
                merged, byTx.size, watch
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Flag deliberately left unset — retry on the next launch.
            log.warn("TxMetadata re-merge failed; will retry next launch", e)
        }
    }

    override suspend fun hasPendingTxMetadataToSave(): Boolean {
        return transactionMetadataChangeCacheDao.count() > 0 || getUnsavedTransactions().first.isNotEmpty()
    }

    // this is a slow operation?
    /**
     * Historical transactions whose metadata has never been published, or whose
     * published copy is stale.
     *
     * Reads the CUTOVER SEAM, not the dashj wallet. The dashj wallet is held —
     * frozen at the cutover snapshot — for every SDK-owned wallet, so
     * enumerating it returned nothing and the settings screen concluded there
     * was no history to save, greying out the "Past" checkbox on exactly the
     * wallets that needed it most. Same defect class as the CSV exporter.
     */
    override suspend fun getUnsavedTransactions(): Pair<List<org.dash.wallet.common.transactions.TxInfo>, Long> {
        val watch = Stopwatch.createStarted()
        val start = dashPayConfig.get(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE) ?: 0L
        val end = System.currentTimeMillis()

        val listOfUnsaved = arrayListOf<org.dash.wallet.common.transactions.TxInfo>()
        var firstUnsavedTxDate = 0L
        // A CoinJoin MIXING round spends the wallet's own coins into its own
        // denominated outputs, so it is entirely-self; a CoinJoin SEND pays a
        // foreign address and is not. Excluding entirely-self therefore keeps
        // the same population the old CoinJoinTransactionType filter did,
        // without needing a dashj Transaction to classify.
        walletSeam.getTransactions().forEach { tx ->
            if (tx.isEntirelySelf) return@forEach
            if (tx.updateTimeMillis !in start..end) return@forEach
            val txId = Sha256Hash.wrap(tx.txId).toTxId()
            if (!transactionMetadataProvider.exists(txId)) {
                listOfUnsaved.add(tx)
                firstUnsavedTxDate = if (firstUnsavedTxDate != 0L) {
                    min(firstUnsavedTxDate, tx.updateTimeMillis)
                } else {
                    tx.updateTimeMillis
                }
            } else {
                val previouslySavedItems = transactionMetadataDocumentDao.getTransactionMetadata(txId)
                val previouslySaved = mergeTransactionMetadataDocuments(Sha256Hash.wrap(tx.txId), previouslySavedItems)
                val currentItem = transactionMetadataProvider.getTransactionMetadata(txId)!!
                val giftCard = giftCardDao.getCardForTransaction(Sha256Hash.wrap(tx.txId).bytes)

                if (!previouslySaved.compare(currentItem, giftCard.firstOrNull())) {
                    listOfUnsaved.add(tx)
                    firstUnsavedTxDate = if (firstUnsavedTxDate != 0L) {
                        min(firstUnsavedTxDate, tx.updateTimeMillis)
                    } else {
                        tx.updateTimeMillis
                    }
                }
            }
        }
        log.info("determining unsaved transactions: {}, {} txes", watch, listOfUnsaved.size)
        return Pair(listOfUnsaved, firstUnsavedTxDate)
    }

    /**
     * @param shouldStop checked before each metadata document is submitted;
     *   once it returns true nothing more is published and the change cache
     *   is left as it is
     */
    suspend fun publishPastTxMetadata(
        shouldStop: () -> Boolean = { false },
        progressListener: suspend (Int) -> Unit
    ): TxMetadataSaveInfo {
        // determine any changes that haven't been saved before [DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE]
        val alreadySaved = dashPayConfig.get(DashPayConfig.TRANSACTION_METADATA_LAST_PAST_SAVE) ?: 0L
        // add to those changes to the change cache
        //
        // Seam-sourced, not `walletApplication.wallet`: the dashj wallet is held
        // for every SDK-owned wallet, so this loop had nothing to iterate and a
        // "Past" upload silently published nothing even when it was reachable.
        val txes = walletSeam.getTransactions().toList()
        var itemsToSave = 0
        // One SDK batch for the transactions this upload reads that only the SDK
        // store holds; see TransactionMetadataProvider.withBatchedImport.
        val eligibleTxIds = txes.filter { it.updateTimeMillis >= alreadySaved }
            .map { Sha256Hash.wrap(it.txId).toTxId() }
        transactionMetadataProvider.withBatchedImport(eligibleTxIds) {
            txes.forEachIndexed { i, tx ->
                if (tx.updateTimeMillis >= alreadySaved) {
                    val txHash = Sha256Hash.wrap(tx.txId)
                    transactionMetadataProvider.getTransactionMetadata(txHash.toTxId())?.let { metadata ->
                        val giftCard = giftCardDao.getCardForTransaction(txHash.bytes)

                        // make sure it is not already saved?

                        val previouslySaved = transactionMetadataDocumentDao.getTransactionMetadata(txHash.toTxId())
                        log.info("publish: previously saved: {}", previouslySaved)

                        val saved = mergeTransactionMetadataDocuments(txHash, previouslySaved)
                        log.info("publish: merged saved: {}", saved)

                        val metadataItem = TransactionMetadataCacheItem(
                            metadata,
                            giftCard.firstOrNull()
                        )
                        log.info("publish: item: {}", metadataItem)
                        val diff = metadataItem - saved
                        log.info("publish: diff: {}", diff)
                        if (diff.isNotEmpty() && !transactionMetadataChangeCacheDao.has(diff)) {
                            transactionMetadataChangeCacheDao.insert(diff)
                        }
                        itemsToSave++
                    }
                    progressListener.invoke(i * 100 / txes.size.coerceAtLeast(1) / 2)
                }
            }
        }
        // call publishChangeCache
        val itemsSaved = publishChangeCache(System.currentTimeMillis(), saveAll = true, shouldStop) { progress ->
            progressListener.invoke(50 + progress / 2)
        }
        return itemsSaved
    }

    private suspend fun publishChangeCache(
        before: Long,
        saveAll: Boolean,
        shouldStop: () -> Boolean = { false },
        progressListener: (suspend (Int) -> Unit)? = null
    ): TxMetadataSaveInfo {
        if (!Constants.SUPPORTS_TXMETADATA) {
            return TxMetadataSaveInfo.NONE
        }
        log.info("publishing updates to tx metadata items before $before")
        val itemsToPublish = hashMapOf<org.dash.wallet.common.data.TxId, TransactionMetadataCacheItem>()
        val changedItems = transactionMetadataChangeCacheDao.getCachedItemsBefore(before)

        if (changedItems.isEmpty()) {
            log.info("no tx metadata changes before this time")
            return TxMetadataSaveInfo.NONE
        }
        val saveSettings = dashPayConfig.getTransactionMetadataSettings()

        log.info("preparing to [publish] ${changedItems.size} tx metadata changes to platform")

        for (changedItem in changedItems) {
            if (itemsToPublish.containsKey(changedItem.txId)) {
                val item = itemsToPublish[changedItem.txId]!!

                if (saveSettings.shouldSavePrivateMemos(saveAll)) {
                    changedItem.memo?.let { memo ->
                        item.memo = memo
                    }
                }
                if (saveSettings.shouldSaveExchangeRates(saveAll)) {
                    if (changedItem.rate != null && changedItem.currencyCode != null) {
                        item.rate = changedItem.rate
                        item.currencyCode = changedItem.currencyCode
                    }
                    changedItem.sentTimestamp?.let { timestamp ->
                        item.sentTimestamp = timestamp
                    }
                }
                if (saveSettings.shouldSaveTaxCategory(saveAll)) {
                    changedItem.taxCategory?.let { taxCategory ->
                        item.taxCategory = taxCategory
                    }
                }
                if (saveSettings.shouldSavePaymentCategory(saveAll)) {
                    changedItem.service?.let { service ->
                        item.service = service
                    }
                }
                if (saveSettings.shouldSaveGiftcardInfo(saveAll)) {
                    changedItem.customIconUrl?.let { customIconUrl ->
                        item.customIconUrl = customIconUrl
                    }
                    changedItem.giftCardNumber?.let { giftCardNumber ->
                        item.giftCardNumber = giftCardNumber
                    }
                    changedItem.giftCardPin?.let { giftCardPin ->
                        item.giftCardPin = giftCardPin
                    }
                    changedItem.merchantName?.let { merchantName ->
                        item.merchantName = merchantName
                    }
                    changedItem.originalPrice?.let { originalPrice ->
                        item.originalPrice = originalPrice
                    }
                    changedItem.barcodeValue?.let { barcodeValue ->
                        item.barcodeValue = barcodeValue
                    }
                    changedItem.barcodeFormat?.let { barcodeFormat ->
                        item.barcodeFormat = barcodeFormat
                    }
                    changedItem.merchantUrl?.let { merchantUrl ->
                        item.merchantUrl = merchantUrl
                    }
                    changedItem.order?.let { order ->
                        item.order = order
                    }
                    changedItem.giftCardChallenge?.let { giftCardChallenge ->
                        item.giftCardChallenge = giftCardChallenge
                    }
                }
            } else {
                itemsToPublish[changedItem.txId] = changedItem
            }
        }
        progressListener?.invoke(10)
        var itemsSaved = 0
        val itemsToSave = changedItems.size
        try {
            log.info("publishing ${itemsToPublish.values.size} tx metadata items to platform")

            // publish non-empty items
            val myEncryptionKey = platformRepo.getWalletEncryptionKey()
            publishTransactionMetadata(itemsToPublish.values.filter { it.isNotEmpty() }, myEncryptionKey, shouldStop) {
                progressListener?.invoke(10 + it * 90 / 100)
            }
            log.info("published ${itemsToPublish.values.size} tx metadata items to platform")

            // clear out published items from the cache table
            log.info("published and remove ${changedItems.map { it.id }} tx metadata items from cache")
            transactionMetadataChangeCacheDao.removeByIds(changedItems.map { it.id })
            config.set(DashPayConfig.LAST_METADATA_PUSH, System.currentTimeMillis())
            itemsSaved = changedItems.size

            updateTransactionMetadata(myEncryptionKey)
        } catch (_: CancellationException) {
            log.info("publishing updates canceled")
        } catch (e: Exception) {
            log.error("publishing exception caught", e)
        }

        log.info("publishing updates to tx metadata items complete")
        return TxMetadataSaveInfo(itemsSaved, itemsToSave)
    }

    // reads the open vote polls through the Kotlin SDK, but must check remaining
    // items in the username_requests table and remove them
    override suspend fun updateUsernameRequestsWithVotes() {
        checkUsernameVotingStatus()
        log.info("updateUsernameRequestsWithVotes starting")
        try {
            log.info("updateUsernameRequestsWithVotes: reading the open vote polls")
            // Throws when the list cannot be read, which ends this pass in the catch below: the
            // pruning further down must never run on a list that is merely unknown.
            val openPolls = platformRepo.openVotePollsOrThrow()
            val contestedNames = openPolls.names
            log.info(
                "updateUsernameRequestsWithVotes: {} open vote poll(s){}",
                contestedNames.size,
                if (openPolls.complete) "" else " (list incomplete)"
            )
            // usernameRequestDao.clear()
            // val myIdentifier = platformRepo.blockchainIdentity.uniqueIdentifier
            val currentRequestList = usernameRequestDao.getAll().toMutableList()
            val currentUsernames = arrayListOf<String>()
            val unreadablePolls = hashSetOf<String>()
            for (name in contestedNames) {
                try {
                    name.let { normalizedLabel ->
                        // The poll is listed as open. That alone keeps the votes recorded for it
                        // out of the pruning below: no read that fails further down, of the vote
                        // state or of a contender's verification link, makes the poll over.
                        currentUsernames.add(normalizedLabel)
                        val voteContender = platformRepo.getVoteContendersOrNull(normalizedLabel)
                        if (voteContender == null) {
                            // The vote state could not be read. Unknown is not "this poll is
                            // over": leave its stored requests as they are.
                            unreadablePolls.add(normalizedLabel)
                            return@let
                        }
                        val votes = usernameVoteDao.getVotes(name)
                        val pollRequests = arrayListOf<ContenderRequest>()

                        voteContender.map.forEach { (identifier, contender) ->

                            if (voteContender.winner.isEmpty) {
                                // The label as the contender typed it; null when Platform holds no request document.
                                val contestedLabel = contender.label

                                if (contestedLabel != null) {
                                    val requestId = UsernameRequest.getRequestId(identifier.toString(), normalizedLabel)
                                    val linkRead = sdkIdentityVerifyQueries.getVerificationUrl(identifier, name)
                                    val lastVote = votes.lastOrNull()
                                    val usernameRequest = UsernameRequest(
                                        requestId = requestId,
                                        username = contestedLabel,
                                        normalizedLabel = name,
                                        createdAt = contender.createdAt ?: -1L,
                                        identity = identifier.toString(),
                                        link = linkRead?.orElse(null),
                                        votes = contender.votes,
                                        lockVotes = voteContender.lockVoteTally,
                                        isApproved = lastVote?.let { it.identity == identifier.toString() } ?: false
                                    )
                                    pollRequests.add(ContenderRequest(usernameRequest, linkKnown = linkRead != null))
                                    currentRequestList.remove(usernameRequest)
                                } else {
                                    // No winner and no request document for this contender. A
                                    // finished poll carries a winner, so this is not one: leave
                                    // the stored request and the recorded votes as they are, as
                                    // updateUsernameRequestWithVotes does.
                                    log.warn(
                                        "updateUsernameRequestsWithVotes: {} has a contender without a request and no winner",
                                        normalizedLabel
                                    )
                                }
                            } else {
                                // there is a winner
                                usernameRequestDao.remove(
                                    UsernameRequest.getRequestId(identifier.toString(), name)
                                )
                                // remove related votes
                                usernameVoteDao.remove(name)
                            }
                        }
                        storePollRequests(normalizedLabel, pollRequests)
                    }
                } catch (e: Exception) {
                    log.warn("problem getting vote polls", e)
                }
            }

            // check the remaining items to ensure voting has ended. The vote state is read once
            // per name, not once per stored request, and a name whose vote state could not be
            // read above is not asked again in this pass: each failed read can take the full
            // read timeout.
            currentRequestList
                .filterNot { request -> request.normalizedLabel in unreadablePolls }
                .groupBy { request -> request.normalizedLabel }
                .forEach { (normalizedLabel, requests) ->
                    val voteContender = platformRepo.getVoteContenders(normalizedLabel)
                    if (voteContender.winner.isPresent) {
                        requests.forEach { request -> usernameRequestDao.remove(request.requestId) }
                        // remove related votes
                        usernameVoteDao.remove(normalizedLabel)
                    }
                }
            // check votes and remove those from previous vote polls. Only on a complete list:
            // when Platform could not list every open poll, a name missing from it may still be
            // one, and its recorded votes must stay.
            if (openPolls.complete) {
                usernameVoteDao.getAllVotes().forEach { vote ->
                    if (!currentUsernames.contains(vote.username)) {
                        usernameVoteDao.remove(vote.username)
                    }
                }
            } else {
                log.warn("updateUsernameRequestsWithVotes: open vote polls incomplete, recorded votes not pruned")
            }
        } catch (e: Exception) {
            log.info("problem obtaining votes:", e)
        } finally {
            log.info("updateUsernameRequestsWithVotes complete")
        }
    }

    /**
     * One contender's request as a refresh read it. [linkKnown] says whether its verification
     * link was answered, with a link or with none; without it the request's link is unknown, not
     * absent.
     */
    private class ContenderRequest(val request: UsernameRequest, val linkKnown: Boolean)

    /**
     * Stores the [requests] a refresh read for the open poll [normalizedLabel], whose verification
     * links come through the Kotlin SDK's document search (dashpay/platform#4088, the generic API).
     *
     * A request whose link is known replaces its stored row. One whose link is unknown never
     * writes the link column: its stored row is updated by one statement that leaves the link
     * alone, so a failed read cannot blank a link, not even one another refresh stored in the
     * meantime.
     *
     * The poll is stored whole or not at all. A contender whose link is unknown and who has no
     * stored row can neither be stored with "no link" nor be left out: Quick Vote picks the first
     * request among the stored ones, and the list hides a name with a single stored request. So
     * the unknown links are written first, and when one of them finds no row nothing more is
     * written for this poll in this pass. What was stored for it stays, and the next pass that
     * can read every link stores it.
     */
    private suspend fun storePollRequests(normalizedLabel: String, requests: List<ContenderRequest>) {
        for (contender in requests.filterNot { it.linkKnown }) {
            val request = contender.request
            val updated = usernameRequestDao.updateKeepingLink(
                requestId = request.requestId,
                username = request.username,
                createdAt = request.createdAt,
                votes = request.votes,
                lockVotes = request.lockVotes,
                isApproved = request.isApproved
            )
            if (updated == 0) {
                log.warn(
                    "a verification link for {} could not be read for a contender not stored yet: " +
                        "the poll is left as stored in this pass",
                    normalizedLabel
                )
                return
            }
        }
        requests.filter { it.linkKnown }.forEach { contender -> usernameRequestDao.insert(contender.request) }
    }

    /**
     * update databases for a single username (normalized)
     */
    override suspend fun updateUsernameRequestWithVotes(name: String) {
        try {
            val voteContender = platformRepo.getVoteContenders(name)
            val pollRequests = arrayListOf<ContenderRequest>()

            voteContender.map.forEach { (identifier, contender) ->
                // The label as the contender typed it; null when Platform holds no request document.
                val contestedLabel = contender.label
                val hasWinner = voteContender.winner.isPresent

                if (!hasWinner) {
                    if (contestedLabel != null) {
                        val requestId = UsernameRequest.getRequestId(identifier.toString(), name)
                        val linkRead = sdkIdentityVerifyQueries.getVerificationUrl(identifier, name)
                        val votes = usernameVoteDao.getVotes(name)
                        val lastVote = votes.lastOrNull()

                        val usernameRequest = UsernameRequest(
                            requestId = requestId,
                            username = contestedLabel,
                            normalizedLabel = name,
                            createdAt = contender.createdAt ?: -1L,
                            identity = identifier.toString(),
                            link = linkRead?.orElse(null),
                            votes = contender.votes,
                            lockVotes = voteContender.lockVoteTally,
                            isApproved = lastVote?.let { it.identity == identifier.toString() } ?: false
                        )
                        pollRequests.add(ContenderRequest(usernameRequest, linkKnown = linkRead != null))
                    }
                } else {
                    // voting is complete
                    usernameRequestDao.remove(
                        UsernameRequest.getRequestId(identifier.toString(), name)
                    )
                    // remove related votes
                    usernameVoteDao.remove(name)
                }
            }
            storePollRequests(name, pollRequests)
        } catch (e: Exception) {
            log.info("problem obtaining votes for {}:", name, e)
        }
    }

    override suspend fun triggerPreBlockDownloadComplete() {
        finishPreBlockDownload()
    }

    private suspend fun finishPreBlockDownload() {
        log.info("PreBlockDownload: complete")
        if (config.areNotificationsDisabled()) {
            // this will enable notifications, since platform information has been synced
            config.set(DashPayConfig.LAST_SEEN_NOTIFICATION_TIME, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7))
        }
        log.info("PreBlockDownload: $preDownloadBlocksFuture")
        preDownloadBlocksFuture?.set(true)
        preDownloadBlocks.set(false)
    }

    private fun isRunningInForeground(): Boolean {
        val appProcessInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(appProcessInfo)
        return appProcessInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            appProcessInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun updateBloomFilters() {
        // if we are not running in the foreground, don't try to start to update the bloom filters
        // This should be OK, since the blockchain shouldn't be syncing.

        // Nevertheless, platformSyncJob should be inactive when the BlockchainService is destroyed
        // Perhaps the updateContactRequests method is being run while the job is canceled
        if (platformSyncJob?.isActive == true) {
            if (isRunningInForeground()) {
                log.info("attempting to update bloom filters when the app is in the foreground")
                val intent = Intent(
                    BlockchainService.ACTION_RESET_BLOOMFILTERS,
                    null,
                    walletApplication,
                    BlockchainServiceImpl::class.java
                )
                walletApplication.startService(intent)
            } else {
                log.info("attempting to update bloom filters when the app is in the background")
            }
        }
    }

    /**
     * Called before DashJ starts synchronizing the blockchain,
     * Platform DAPI calls should be delayed until this function
     * is called because an updated Masternode and Quorun List is
     * required for proof verification
     */
    override fun preBlockDownload(future: SettableFuture<Boolean>) {
        syncScope.launch(Dispatchers.IO) {
            preDownloadBlocks.set(true)
            lastPreBlockStage = PreBlockStage.None
            preDownloadBlocksFuture = future
            log.info("preBlockDownload: starting")
            if (!Constants.SUPPORTS_PLATFORM) {
                finishPreBlockDownload()
                return@launch
            }

            // TODO: ideally we shoud do this, but there is not a good way
            // to determine if an EvoNode has Evolution
            // platform.setMasternodeListManager(walletApplication.wallet!!.context.masternodeListManager)


            // first check to see if there is a blockchain identity
            // or if the previous restore is incomplete
            val identityData = blockchainIdentityDataDao.load()

            // Identity discovery/recovery (+ contact refresh) is shared with the
            // post-cutover synced hook (FIX 1). When it enqueues a recovery, the
            // RestoreIdentityWorker drives the rest — do NOT resume/finish here,
            // matching the original early-return.
            // Discovery throws on every failure, an unreached Platform included. syncScope has
            // no exception handler, so an escape would crash the process and leave dashj's
            // pre-block future unset; a failed discovery lets block download proceed, as an
            // unreached Platform always did, and the next preBlockDownload tries again.
            val recoveryEnqueued = try {
                discoverAndRecoverIdentity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("preBlockDownload: identity discovery failed; continuing without it", e)
                false
            }
            if (recoveryEnqueued) {
                return@launch
            }

            if (identityData == null || identityData.restoring) {
                // resume Sync process, since there is no Platform data to sync
                finishPreBlockDownload()
            }
            initSync(true)
        }
    }

    /**
     * See [PlatformSyncService.discoverAndRecoverIdentity].
     *
     * This is the body that historically lived inline in [preBlockDownload]. It
     * is now callable from the post-cutover synced hook in
     * [de.schildbach.wallet.service.BlockchainServiceImpl], because once the
     * cutover is committed the dashj peerGroup never starts and its
     * PreBlocksDownloadListener never fires — so on a wallet RESTORE the
     * identity/username/contacts would otherwise never be recovered.
     *
     * Idempotence: the (network) discovery + [RestoreIdentityOperation] enqueue
     * is guarded by [identityDiscoveryInFlight], latched only once an identity is
     * found; if none is found the guard resets so a later caller can retry. The
     * else branch (contact refresh) is a no-op when a refresh is already running.
     */
    override suspend fun discoverAndRecoverIdentity(): Boolean {
        if (!Constants.SUPPORTS_PLATFORM) {
            return false
        }

        val identityData = blockchainIdentityDataDao.load()
        if (identityData == null || identityData.restoring) {
            // Only one discovery in flight; keep it latched only if we actually
            // find an identity (see [identityDiscoveryInFlight]) — but never
            // for longer than [IDENTITY_DISCOVERY_STALE_TAKEOVER_MS], so a
            // holder that wedged inside a Platform call self-heals instead of
            // disabling recovery for the life of the process.
            if (!claimIdentityDiscoveryLatch()) {
                return false
            }
            try {
                log.info("discoverAndRecoverIdentity: checking for existing associated identity")

                val identity = identityRepository.getIdentityFromPublicKeyId()

                return if (identity != null) {
                    log.info("discoverAndRecoverIdentity: initiate recovery of existing identity ${identity.id}")
                    RestoreIdentityOperation(walletApplication)
                        .create(identity.id.toString())
                        .enqueue()
                    // Leave the guard latched — recovery is under way. The
                    // deadline in claimIdentityDiscoveryLatch is what stops
                    // "under way" from meaning "forever".
                    true
                } else {
                    log.info("discoverAndRecoverIdentity: no existing identity found")
                    releaseIdentityDiscoveryLatch("no identity found") // allow a later retry
                    false
                }
            } catch (e: Exception) {
                releaseIdentityDiscoveryLatch("discovery failed")
                throw e
            }
        }
        // update contacts, profiles and other platform data
        else {
            // A name-only retry the process lost (killed during its registration) is finished
            // first; when it changed the record, the checks below wait for the next trigger
            // rather than act on the record read before it.
            if (!reconcileInterruptedNameRetry("discoverAndRecoverIdentity")) {
                checkVotingStatus(identityData)
                reconcileUsernameStatus(identityData)
            }

            if (!updatingContacts.get()) {
                updateContactRequests(initialSync = true)
            }
            return false
        }
    }

    /**
     * See [de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation.reconcileInterruptedNameRetry].
     * Never throws, except for cancellation.
     */
    private suspend fun reconcileInterruptedNameRetry(caller: String): Boolean = try {
        transparentUsernameCreation.get().reconcileInterruptedNameRetry()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("{}: could not reconcile an interrupted name-only retry", caller, e)
        false
    }

    override suspend fun checkUsernameVotingStatus() {
        identityConfig.load()?.let {
            checkVotingStatus(it)
            reconcileUsernameStatus(it)
        }
    }

    /**
     * Repair pass for the local username REGISTRATION status: when platform
     * truth shows a username registered to this identity but the local
     * status never reached CONFIRMED, adopt the platform truth (and finish
     * the stuck creation state machine).
     *
     * Why this exists (observed live: username test12345, identity
     * G2HnoKSdqpTzcfd1HcU1RYk3R7Zmrc7yPYExrS3bXiDf): a shielded-funded
     * creation registers the DPNS name on chain and hands the identity to
     * `RestoreIdentityWorker`; when that worker runs before Drive has
     * indexed the new domain document, `recoverUsernames` finds nothing and
     * the worker aborts with `restoring = false` and `creationState =
     * USERNAME_REGISTERING` — after which NOTHING ever re-checked platform:
     * [preBlockDownload]'s recovery discovery only fires while `identityData
     * == null || restoring`, and [checkVotingStatus] is gated on
     * `creationState == VOTING`. The local status then read NOT_PRESENT
     * forever while another device could find the name via search. This
     * pass runs from the same triggers as the voting checker and only ever
     * acts on POSITIVE platform evidence.
     */
    private suspend fun reconcileUsernameStatus(identityData: BlockchainIdentityData) {
        // VOTING has its own checker (checkVotingStatus); before
        // IDENTITY_REGISTERED there is no identity to own a name.
        if (identityData.creationState < IdentityCreationState.IDENTITY_REGISTERED ||
            identityData.creationState == IdentityCreationState.VOTING
        ) {
            return
        }
        val userId = identityData.userId ?: return
        val identityId = try {
            Identifier.from(userId)
        } catch (e: Exception) {
            return
        }
        val loaded = IdentityRecordKey.of(identityData)
        var confirmedName: String? = null
        var updated = false

        val username = identityData.username
        if (username != null && identityData.usernameStatus != UsernameStatus.CONFIRMED &&
            isUsernameRegisteredToIdentity(username, identityId)
        ) {
            log.info(
                "reconcile: platform shows username '{}' registered to {} — correcting local status {} -> CONFIRMED",
                username,
                userId,
                identityData.usernameStatus
            )
            identityData.usernameStatus = UsernameStatus.CONFIRMED
            confirmedName = username
            updated = true
        }

        val secondary = identityData.usernameSecondary
        if (secondary != null && identityData.usernameSecondaryStatus != UsernameStatus.CONFIRMED &&
            isUsernameRegisteredToIdentity(secondary, identityId)
        ) {
            log.info(
                "reconcile: platform shows secondary username '{}' registered to {} — " +
                    "correcting local status {} -> CONFIRMED",
                secondary,
                userId,
                identityData.usernameSecondaryStatus
            )
            identityData.usernameSecondaryStatus = UsernameStatus.CONFIRMED
            confirmedName = confirmedName ?: secondary
            updated = true
        }

        if (!updated) {
            return
        }

        if (identityData.creationState < IdentityCreationState.DONE) {
            // The interrupted flow can never finish its own state machine —
            // the name is already on chain, so a "retry" from the stuck
            // state would double-register. Complete it here.
            identityData.creationState = IdentityCreationState.DONE_AND_DISMISS
            identityData.creationStateErrorMessage = null
        }
        if (!updateIfUnchanged(loaded, identityData)) {
            return
        }

        // Same follow-up as the won-vote path: the local profile row must
        // carry the confirmed name.
        confirmedName?.let { name ->
            identityRepository.getLocalUserProfile()?.let { profile ->
                if (profile.username.isEmpty()) {
                    dashPayProfileDao.insert(profile.copy(username = name))
                }
            }
        }
    }

    /**
     * Platform truth for one label: SUCCESS + a domain document whose
     * identity record points at [identityId]. Errors and misses are false —
     * the reconcile only ever acts on positive evidence.
     */
    private fun isUsernameRegisteredToIdentity(username: String, identityId: Identifier): Boolean {
        return try {
            val resource = platformRepo.getUsername(username)
            val document = resource.data
            if (resource.status != Status.SUCCESS || document == null) {
                return false
            }
            val domain = DomainDocument(document)
            domain.dashUniqueIdentityId == identityId || domain.dashAliasIdentityId == identityId
        } catch (e: Exception) {
            log.warn("reconcile: username lookup failed for '{}'", username, e)
            false
        }
    }

    /**
     * Writes [identityData] back only while the stored record is still the one it was [loaded]
     * as: a name-only retry can replace the name, or record its error, during a lookup for the
     * old name, and this whole-record write would put the old name back. The compare and the
     * write are one store edit, so a retry cannot land between them. Returns true when it wrote.
     */
    private suspend fun updateIfUnchanged(loaded: IdentityRecordKey, identityData: BlockchainIdentityData): Boolean {
        val written = try {
            identityRepository.updateBlockchainIdentityDataIfUnchanged(identityData, loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not write the lookup's result for '{}'", loaded.username, e)
            return false
        }
        if (written) {
            return true
        }
        log.info(
            "the identity record changed during the lookup for '{}'; not writing its result",
            loaded.username
        )
        return false
    }

    private suspend fun checkVotingStatus(identityData: BlockchainIdentityData) {
        if (identityData.username != null && identityData.creationState == IdentityCreationState.VOTING) {
            log.info("checking the vote status of {}", identityData.username)
            val loaded = IdentityRecordKey.of(identityData)
            // query username first to load the data contract cache
            val resource = platformRepo.getUsername(identityData.username!!)
            val voteResults = platformRepo.getVoteContenders(identityData.username!!)
            if (voteResults.winner.isPresent) {
                val winner = voteResults.winner.get().first
                var changed = true
                var won = false
                when {
                    winner.isLocked -> identityData.usernameRequested = UsernameRequestStatus.LOCKED

                    winner.isWinner(Identifier.from(identityData.userId)) -> {
                        identityData.usernameRequested = UsernameRequestStatus.APPROVED
                        won = true
                    }

                    winner.noWinner -> changed = false

                    else -> identityData.usernameRequested = UsernameRequestStatus.LOST_VOTE
                }
                if (resource.status == Status.SUCCESS && resource.data != null) {
                    val domainDocument = DomainDocument(resource.data)
                    if (domainDocument.dashUniqueIdentityId == identityData.identity?.id) {
                        // DONE so the completion card renders — see the twin in
                        // checkUsernameVotingStatus. This branch is likewise reachable
                        // only from VOTING (guarded at the top of checkVotingStatus).
                        identityData.creationState = IdentityCreationState.DONE
                        changed = true
                    }
                }
                // The result and the completion in ONE conditional write: as two writes against
                // the same loaded key, the second was always refused (with the profile update
                // that followed it).
                if (!changed || !updateIfUnchanged(loaded, identityData)) return
                if (won) {
                    identityRepository.getLocalUserProfile()?.let {
                        dashPayProfileDao.insert(it.copy(username = identityData.username!!))
                    }
                }
            }
        }
    }

    override fun addContactsUpdatedListener(listener: OnContactsUpdated) {
        onContactsUpdatedListeners.add(listener)
    }

    override fun removeContactsUpdatedListener(listener: OnContactsUpdated?) {
        onContactsUpdatedListeners.remove(listener)
    }

    override fun fireContactsUpdatedListeners() {
        for (listener in onContactsUpdatedListeners) {
            listener.onContactsUpdated()
        }
    }

    override suspend fun clearDatabases() {
        // Push all changes to platform before clearing the database tables —
        // best-effort and time-bounded: this is a NETWORK + signing operation
        // running inside a wallet reset (the wallet may already be unloading),
        // and a hang or throw here must never block the wipe or prevent the
        // clears below (partially-cleared DashPay state resurrects the
        // DashPay UI on the next wallet).
        if (Constants.SUPPORTS_PLATFORM && dashPayConfig.shouldSaveOnReset()) {
            try {
                withTimeout(30_000) {
                    publishChangeCache(System.currentTimeMillis(), saveAll = true) // Before now - push everything
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                log.warn("pre-reset metadata publish failed/timed out; continuing with the clears", e)
            }
        }
        transactionMetadataChangeCacheDao.clear()
        transactionMetadataDocumentDao.clear()
        // Twin of the reset in [stopSync]: whoever clears the platform databases
        // invalidates the identity state this latch was standing guard over, so the
        // latch is cleared here too — it must never outlive the identity DB, on any
        // path that reaches the clears (see [identityDiscoveryInFlight]).
        releaseIdentityDiscoveryLatch("platform database clear")
        // Twin of the reset in [stopSync]: the contacts this latch attested to
        // have just been deleted.
        dashPaySyncStatus.resetForWalletReset()
    }

    /**
     * Clear [identityDiscoveryInFlight] so the next caller of
     * [discoverAndRecoverIdentity] actually runs a discovery instead of being
     * refused by a latch left over from a recovery that no longer exists.
     */
    private fun releaseIdentityDiscoveryLatch(reason: String) {
        identityDiscoverySince.set(0L)
        if (identityDiscoveryInFlight.getAndSet(false)) {
            log.info("identity-discovery guard released ({}) — a later discovery may run again", reason)
        }
    }

    /**
     * Claim [identityDiscoveryInFlight], taking it over from a holder that has
     * held it past [IDENTITY_DISCOVERY_STALE_TAKEOVER_MS]. Returns whether the
     * caller may proceed with a discovery.
     *
     * The takeover is the self-heal for a pass that wedged with no return and
     * no exception — see [identityDiscoverySince] for why re-running is safe
     * (the enqueue it guards is unique-work KEEP, so it cannot double up).
     * The claim timestamp is written under the same CAS that wins the latch,
     * so two racing callers cannot both take over.
     */
    private fun claimIdentityDiscoveryLatch(): Boolean {
        if (identityDiscoveryInFlight.compareAndSet(false, true)) {
            identityDiscoverySince.set(contactSyncClock())
            return true
        }
        val since = identityDiscoverySince.get()
        val heldMs = contactSyncClock() - since
        if (since == 0L || heldMs <= IDENTITY_DISCOVERY_STALE_TAKEOVER_MS) {
            log.info("discoverAndRecoverIdentity: discovery already in flight, skipping")
            return false
        }
        // Only the caller that swaps the recorded claim time takes over; a
        // loser sees a fresh timestamp and skips as usual.
        if (!identityDiscoverySince.compareAndSet(since, contactSyncClock())) {
            log.info("discoverAndRecoverIdentity: discovery already in flight, skipping")
            return false
        }
        log.warn(
            "discoverAndRecoverIdentity: the identity-discovery guard has been held for {} ms " +
                "(limit {} ms) — treating the holder as wedged and taking over; the restore " +
                "enqueue is unique-work KEEP, so this cannot start a second recovery",
            heldMs,
            IDENTITY_DISCOVERY_STALE_TAKEOVER_MS
        )
        return true
    }

    override fun addPreBlockProgressListener(listener: OnPreBlockProgressListener) {
        onPreBlockContactListeners.add(listener)
    }

    override fun removePreBlockProgressListener(listener: OnPreBlockProgressListener) {
        onPreBlockContactListeners.remove(listener)
    }

    private fun firePreBlockProgressListeners(stage: PreBlockStage) {
        for (listener in onPreBlockContactListeners) {
            listener.onPreBlockProgressUpdated(stage)
        }
    }

    // Once per sync session, unless the check put work off (a lock too new to credit, a failed lookup):
    // then it runs again on the next update period.
    private var hasCheckedTopups = false
    private suspend fun checkTopUps(myEncryptionKey: KeyParameter?) {
        if (!hasCheckedTopups) {
            hasCheckedTopups = topUpRepository.checkTopUps(myEncryptionKey)
        }
    }
}

/**
 * How many 15 s ticks of the platform ticker pass between contact passes
 * while the app is in the background: 20 = five minutes.
 */
internal const val BACKGROUND_CONTACT_TICKS = 20

/**
 * Whether this tick of the platform ticker runs the contact/profile/invite/
 * metadata cycle. Every tick in the foreground; every
 * [BACKGROUND_CONTACT_TICKS] ticks in the background (emulator finding 11:
 * 54 full cycles in a cached process, then an EXCESSIVE_RESOURCE_USAGE
 * kill). Pure — host-testable.
 */
internal fun contactTickDue(inBackground: Boolean, ticksSinceLastRun: Int): Boolean =
    !inBackground || ticksSinceLastRun >= BACKGROUND_CONTACT_TICKS

/**
 * Why a contact's keychain step is skipped for this pass, given what the
 * bounded `getContactIdentity` lookup ([boundedLegacyPlatformQuery]) returned —
 * or null when the identity is there and the step can run. The lookup is null
 * when the time budget expired and an empty [java.util.Optional] when Platform
 * returned no identity; either way the contact is retried on a later pass
 * rather than failing with a NullPointerException. Pure — host-testable.
 */
internal fun contactIdentitySkipReason(lookup: java.util.Optional<*>?): String? = when {
    lookup == null -> "the contact identity lookup timed out"
    !lookup.isPresent -> "the contact identity was not found on Platform"
    else -> null
}

/**
 * The identity a DPNS name stands for: the one in its `records`, which is what the name lookups
 * match on. For an ordinary registration it is also the document's owner, but the two differ once
 * the document has changed owner. A name is always attributed to this identity, never to the owner.
 */
internal fun DomainDocument.namedIdentityId(): Identifier = dashUniqueIdentityId ?: ownerId

/**
 * The one name to show for each identity among [nameDocuments], keyed by [namedIdentityId].
 *
 * An identity with a single name gets it. With several, every contestable name is a candidate, and
 * a non-contestable one is unless it contains another of the identity's names (the instant name
 * registered next to a contested one, such as `alice2` beside `alice`). Among the candidates the
 * last one in [nameDocuments] wins.
 */
internal fun contactNameByIdentity(nameDocuments: List<DomainDocument>): HashMap<Identifier, DomainDocument> {
    val documentsByName = nameDocuments.associateBy({ it.normalizedLabel }, { it })
    val idByNameMap = nameDocuments.associateBy({ it.normalizedLabel }, { it.namedIdentityId() })

    val nameById = hashMapOf<Identifier, DomainDocument>()

    idByNameMap.forEach { (name, identifier) ->
        val otherNames = idByNameMap.filter { it.value == identifier && name != it.key }

        val shouldAddName = when {
            otherNames.isEmpty() -> true
            DpnsNames.isUsernameContestable(name) -> true
            else -> {
                !otherNames.keys.any { name.contains(it) }
            }
        }
        if (shouldAddName) {
            documentsByName[name]?.let {
                nameById[it.namedIdentityId()] = it
            }
        }
    }
    return nameById
}
