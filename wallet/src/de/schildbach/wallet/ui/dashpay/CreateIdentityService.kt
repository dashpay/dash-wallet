package de.schildbach.wallet.ui.dashpay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.lifecycle.LifecycleService
import com.google.android.gms.common.internal.Preconditions.checkState
import com.google.common.base.Stopwatch
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.database.dao.UserAlertDao
import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.entity.BlockchainIdentityBaseData
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.security.SecurityFunctions
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.service.platform.uniqueIdStringOrNull
import de.schildbach.wallet.service.platform.TopUpRepository
import de.schildbach.wallet.service.platform.sdk.ContestedUsernameFees
import de.schildbach.wallet.service.platform.sdk.contestedTopUpFor
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.SdkL1InviteCreation
import de.schildbach.wallet.service.platform.sdk.SdkShieldedUsernameCreation
import de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation
import de.schildbach.wallet.service.platform.sdk.ShieldedInviteOverageTopUp
import de.schildbach.wallet.service.platform.sdk.ShieldedUsernameSubmitState
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.work.RestoreIdentityWorker
import de.schildbach.wallet.service.platform.work.ShieldedInviteOverageWorker
import de.schildbach.wallet.service.platform.work.contestedNameCandidates
import de.schildbach.wallet.service.platform.work.contestedNameListsCanMatch
import de.schildbach.wallet.service.platform.work.isOwnContestedCandidate
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.INVITE_ALREADY_USED_MESSAGE
import de.schildbach.wallet.ui.isInviteAlreadyUsedError
import de.schildbach.wallet.ui.main.needsNewName
import de.schildbach.wallet.ui.dashpay.UserAlert.Companion.INVITATION_NOTIFICATION_ICON
import de.schildbach.wallet.ui.dashpay.UserAlert.Companion.INVITATION_NOTIFICATION_TEXT
import de.schildbach.wallet.ui.dashpay.work.GetUsernameVotingResultOperation
import de.schildbach.wallet.ui.dashpay.work.SendContactRequestOperation
import de.schildbach.wallet.ui.username.UsernameType
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import org.bitcoinj.core.TransactionConfidence
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.bouncycastle.crypto.params.KeyParameter
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.services.analytics.AnalyticsTimer
import org.dashj.platform.dapiclient.model.GrpcExceptionInfo
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dashpay.UsernameInfo
import org.dashj.platform.dashpay.UsernameRequestStatus
import org.dashj.platform.dashpay.UsernameStatus
import org.dashj.platform.dashpay.callback.WalletSignerCallback
import org.dashj.platform.dpp.errors.ConcensusErrorMetadata
import org.dashj.platform.dpp.errors.concensus.ConcensusException
import org.dashj.platform.dpp.errors.concensus.basic.identity.IdentityAssetLockTransactionOutPointAlreadyExistsException
import org.dashj.platform.dpp.errors.concensus.basic.identity.InvalidInstantAssetLockProofSignatureException
import org.dashj.platform.dpp.identity.Identity
import org.dashj.platform.sdk.platform.DomainDocument
import org.dashj.platform.sdk.platform.Names
import org.dashj.platform.wallet.IdentityVerify
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * The per-username-type creation-state quartet [registerUsername] marches
 * through. Extracted so the SDK invite-DPNS routing decisions over these
 * states are host-JVM testable against real resumed-record shapes.
 */
internal data class UsernameRegistrationStates(
    val preorderRegistering: IdentityCreationState,
    val preorderRegistered: IdentityCreationState,
    val domainRegistering: IdentityCreationState,
    val domainRegistered: IdentityCreationState
)

internal fun usernameRegistrationStates(usernameType: UsernameType): UsernameRegistrationStates =
    when (usernameType) {
        UsernameType.Primary -> UsernameRegistrationStates(
            preorderRegistering = IdentityCreationState.PREORDER_REGISTERING,
            preorderRegistered = IdentityCreationState.PREORDER_REGISTERED,
            domainRegistering = IdentityCreationState.USERNAME_REGISTERING,
            domainRegistered = IdentityCreationState.USERNAME_REGISTERED
        )
        UsernameType.Secondary -> UsernameRegistrationStates(
            preorderRegistering = IdentityCreationState.PREORDER_SECONDARY_REGISTERING,
            preorderRegistered = IdentityCreationState.PREORDER_SECONDARY_REGISTERED,
            domainRegistering = IdentityCreationState.USERNAME_SECONDARY_REGISTERING,
            domainRegistered = IdentityCreationState.USERNAME_SECONDARY_REGISTERED
        )
    }

/**
 * Whether the SDK invite-DPNS branch must still REGISTER [usernameType]'s
 * name at [creationState], or skip it as already registered. Mirrors the
 * legacy tail's `<=` gate semantics per name: everything at or past that
 * name's domainRegistered state (including every later state — the OTHER
 * name's stages, profile, voting, DONE) is complete for this name. The
 * dual-name state machine runs SECONDARY (instant) first, so a record
 * resumed on the primary stages must skip the secondary re-register.
 */
internal fun sdkInviteDpnsShouldRegister(
    creationState: IdentityCreationState,
    usernameType: UsernameType
): Boolean = creationState < usernameRegistrationStates(usernameType).domainRegistered

/**
 * Resolve the SDK-claimed invite identity id for a DPNS registration, in
 * trust order: the in-flight claim result (set only when the claim ran in
 * THIS process), then the PERSISTED record's identityId (authoritative on a
 * resume after interruption/process death), then the rehydrated dashj
 * wrapper's uniqueId (may legitimately be null — it is a lateinit that
 * rehydration can leave unset). Null means no source knows the id — the
 * caller must fail retryably, never crash.
 */
internal fun resolveSdkInviteIdentityId(
    inFlightClaimId: String?,
    persistedIdentityId: String?,
    wrapperUniqueId: String?
): String? = inFlightClaimId ?: persistedIdentityId ?: wrapperUniqueId

/**
 * Whether a DUAL-username record's primary was overwritten with its own
 * instant secondary — the pre-11.10.52 clobber: mid-creation
 * `recoverUsernames` adopted the just-registered instant name into
 * `wrapper.primaryUsername`, and the wrapper-adoption persist copied it over
 * the record's requested primary (observed live on the S22: fhjf → fhjf-2).
 * A legitimate dual record can never have identical names: the dual flow
 * exists only for a CONTESTED primary plus a non-contested instant, and the
 * two tiers have disjoint character rules.
 *
 * KNOWN LIMITATION (accepted, 2026-08-03): this check runs INSIDE the
 * primary registration pass, which sits behind the state-based per-type
 * completion guard — so it only protects records whose primary stage is
 * still PENDING. A record damaged by the pre-11.10.52 clobber that ALSO had
 * its primary STATUS stamped CONFIRMED can be marched to DONE/
 * DONE_AND_DISMISS by the status-driven completion surfaces before any
 * registration pass consults this check (observed on the S22: the record
 * completed holding only the instant name). Such records are not repaired
 * retroactively — the lost primary is filed through the normal Request
 * Username flow instead. Post-11.10.52 the clobber cannot occur (the routed
 * arm no longer adopts wrapper names), so this check is purely a backstop.
 * Its ONLY production consumer is registerUsername's primary SDK branch —
 * healthy records (distinct names, single-name, empty) never trip it.
 */
internal fun isDualPrimaryClobbered(primary: String?, secondary: String?): Boolean =
    primary != null && secondary != null && (
        primary == secondary ||
            // The clobber can also arrive in NORMALIZED form: recoverUsernames
            // rewrites names to the DPNS normalized label, so a primary
            // overwritten with the secondary's normalized form ("br1m0ztest3"
            // vs "brimoztest3") passed the raw equality above unnoticed
            // (S21 2026-08-18). Compare normalized forms too.
            runCatching {
                Names.normalizeString(primary) == Names.normalizeString(secondary)
            }.getOrDefault(false)
        )

/**
 * The error for a contested name whose contenders do not list this identity. Platform's index can
 * lag the registration, so the first miss stays retryable; a miss after that retry asks for a new name.
 */
internal fun missingContenderMessage(username: String, identityId: String, retried: Boolean): String =
    if (retried) {
        "$username does not have $identityId as a contender"
    } else {
        "$username does not list $identityId as a contender yet; $MISSING_CONTENDER_RETRYABLE"
    }

private const val MISSING_CONTENDER_RETRYABLE = "a retry may find it"

/** The first miss of [missingContenderMessage]: the same name is retried, not replaced. */
internal fun isRetryableMissingContender(errorMessage: String?): Boolean =
    errorMessage?.endsWith(MISSING_CONTENDER_RETRYABLE) == true

/** Which identity and name a recorded first contender miss belongs to. */
internal fun missingContenderKey(identityId: String?, username: String?): String = "$identityId:$username"

/**
 * The invite was used or the name has to change, so a retry would only repeat the failure. A missing
 * domain document is not terminal: a retry rewinds it to the preorder.
 */
internal fun isTerminalIdentityCreationError(creationStateErrorMessage: String?): Boolean =
    isInviteAlreadyUsedError(creationStateErrorMessage) || (
        needsNewName(creationStateErrorMessage) &&
            creationStateErrorMessage?.contains("missing domain document for") != true
        )

/**
 * The record mutation for one SDK invite-DPNS Broadcast, with NO wrapper
 * adoption: only the per-type STATUS advances — the record's username fields
 * are the REQUESTED names and stay untouched (the invariant the S22 11.10.51
 * clobber broke). A CONTESTED primary is left unstamped: its request status
 * is owned by the voting tail (REQUESTED_NAME_* → VOTING), not CONFIRMED.
 */
/**
 * Whether CreateIdentityService publishes a contested name's verification link itself (the legacy
 * dashj creation). Not for an SDK-claimed invite: its names register through the SDK, which
 * records the obligation [de.schildbach.wallet.service.platform.sdk.VerifyLinkReconciler]
 * publishes, so a second, inline publisher would create the document twice.
 */
internal fun publishesVerifyLinkInline(sdkClaimedInvite: Boolean): Boolean = !sdkClaimedInvite

internal fun advanceRecordForSdkDpnsBroadcast(
    record: BlockchainIdentityData,
    usernameType: UsernameType,
    contestable: Boolean
) {
    when (usernameType) {
        UsernameType.Primary -> if (!contestable) {
            record.usernameStatus = UsernameStatus.CONFIRMED
        }
        UsernameType.Secondary -> record.usernameSecondaryStatus = UsernameStatus.CONFIRMED
    }
}

/**
 * Repair a CLAIMED invite record's requested names on a retry-with-new-
 * username, without ever resetting the record (the identity is on chain; a
 * reset would re-claim a consumed invitation at the wrong identity index):
 * - the PRIMARY is replaced by the user's re-entry — the recovery path for a
 *   record whose primary was clobbered to its own instant name (S22);
 * - the SECONDARY is only ever FILLED when absent, never overwritten: once
 *   the instant name is registered, its stages sit behind the per-type
 *   completion guard and the on-chain name cannot be renamed here.
 */
internal fun repairClaimedInviteRecordNames(
    record: BlockchainIdentityData,
    newPrimary: String?,
    newSecondary: String?
) {
    if (newPrimary != null && newPrimary != record.username) {
        record.username = newPrimary
        record.preorderSalt = null
    }
    if (newSecondary != null && record.usernameSecondary == null) {
        record.usernameSecondary = newSecondary
        record.preorderSaltSecondary = null
    }
}

@AndroidEntryPoint
class CreateIdentityService : LifecycleService() {
    companion object {
        private val log = LoggerFactory.getLogger(CreateIdentityService::class.java)

        private const val ACTION_CREATE_IDENTITY = "org.dash.dashpay.action.CREATE_IDENTITY"
        private const val ACTION_CREATE_IDENTITY_FROM_INVITATION = "org.dash.dashpay.action.CREATE_IDENTITY_FROM_INVITATION"

        private const val ACTION_RETRY_WITH_NEW_USERNAME = "org.dash.dashpay.action.ACTION_RETRY_WITH_NEW_USERNAME"
        private const val ACTION_RETRY_AFTER_INTERRUPTION = "org.dash.dashpay.action.ACTION_RETRY_AFTER_INTERRUPTION"

        private const val ACTION_RETRY_INVITE_WITH_NEW_USERNAME = "org.dash.dashpay.action.ACTION_RETRY_INVITE_WITH_NEW_USERNAME"
        private const val ACTION_RETRY_INVITE_AFTER_INTERRUPTION = "org.dash.dashpay.action.ACTION_RETRY_INVITE_AFTER_INTERRUPTION"

        /**
         * Post-cutover SDK (transparent) username creation runs on the
         * app-scoped [SdkTransparentUsernameCreation] executor, not this
         * service. This action carries NO funding: the service only holds the
         * process foreground (notification + wakelock, exactly like the dashj
         * path) so a screen lock cannot get the app reaped mid-proof, and
         * projects the executor's submit state onto the home identity tile. It
         * is self-contained and self-stopping — see [handleSdkForegroundHold].
         */
        private const val ACTION_HOLD_FOREGROUND_FOR_SDK_CREATE = "org.dash.dashpay.action.HOLD_FOREGROUND_FOR_SDK_CREATE"

        private const val EXTRA_USERNAME = "org.dash.dashpay.extra.USERNAME"
        private const val EXTRA_USERNAME_SECONDARY = "org.dash.dashpay.extra.USERNAME_SECONDARY"
        private const val EXTRA_START_FOREGROUND_PROMISED = "org.dash.dashpay.extra.EXTRA_START_FOREGROUND_PROMISED"
        private const val EXTRA_IDENTITY = "org.dash.dashpay.extra.IDENTITY"
        private const val EXTRA_INVITE = "org.dash.dashpay.extra.INVITE"
        private const val EXTRA_SHIELDED = "org.dash.dashpay.extra.SHIELDED"

        @JvmStatic
        fun createIntentForNewUsername(context: Context, username: String, usernameSecondary: String?): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_RETRY_WITH_NEW_USERNAME
                putExtra(EXTRA_USERNAME, username)
                usernameSecondary?.let {
                    putExtra(EXTRA_USERNAME_SECONDARY, it)
                }
            }
        }

        @JvmStatic
        fun createIntent(context: Context, username: String, usernameSecondary: String?): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_CREATE_IDENTITY
                putExtra(EXTRA_USERNAME, username)
                usernameSecondary?.let {
                    putExtra(EXTRA_USERNAME_SECONDARY, it)
                }
            }
        }

        @JvmStatic
        fun createIntentFromInvite(context: Context, username: String, usernameSecondary: String?, invite: InvitationLinkData): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_CREATE_IDENTITY_FROM_INVITATION
                putExtra(EXTRA_USERNAME, username)
                usernameSecondary?.let {
                    putExtra(EXTRA_USERNAME_SECONDARY, it)
                }
                putExtra(EXTRA_INVITE, invite)
            }
        }

        @JvmStatic
        fun createIntentFromInviteForNewUsername(context: Context, username: String, usernameSecondary: String?): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_RETRY_INVITE_WITH_NEW_USERNAME
                putExtra(EXTRA_USERNAME, username)
                usernameSecondary?.let {
                    putExtra(EXTRA_USERNAME_SECONDARY, it)
                }
            }
        }

        /**
         * Start the foreground hold for an app-scoped SDK (transparent)
         * username creation. Must be started from the Activity tap path (a
         * visible activity) to satisfy the Android 12+ FGS-start-from-background
         * rules — the caller is [de.schildbach.wallet.ui.username.request
         * .RequestUserNameViewModel.submit] right after the executor accepted
         * the submit. Does NOT trigger any funding. [shielded] selects which
         * executor's submit state the hold observes (shielded pool vs
         * transparent UTXO creation).
         */
        @JvmStatic
        fun createIntentForSdkForegroundHold(
            context: Context,
            username: String,
            usernameSecondary: String?,
            shielded: Boolean = false
        ): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_HOLD_FOREGROUND_FOR_SDK_CREATE
                putExtra(EXTRA_USERNAME, username)
                usernameSecondary?.let {
                    putExtra(EXTRA_USERNAME_SECONDARY, it)
                }
                putExtra(EXTRA_SHIELDED, shielded)
            }
        }

        @JvmStatic
        fun createIntentForRetry(context: Context, startForegroundPromised: Boolean = false): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_RETRY_AFTER_INTERRUPTION
                putExtra(EXTRA_START_FOREGROUND_PROMISED, startForegroundPromised)
            }
        }

        @JvmStatic
        fun createIntentForRetryFromInvite(context: Context, startForegroundPromised: Boolean = false): Intent {
            return Intent(context, CreateIdentityService::class.java).apply {
                action = ACTION_RETRY_INVITE_AFTER_INTERRUPTION
                putExtra(EXTRA_START_FOREGROUND_PROMISED, startForegroundPromised)
            }
        }
    }

    private val walletApplication by lazy { application as WalletApplication }
    @Inject lateinit var configuration: Configuration
    @Inject lateinit var identityRepository: IdentityRepository
    @Inject lateinit var platformRepo: PlatformRepo
    @Inject lateinit var platformSyncService: PlatformSyncService
    @Inject lateinit var topUpRepository: TopUpRepository
    @Inject lateinit var userAlertDao: UserAlertDao
    @Inject lateinit var blockchainIdentityDataDao: BlockchainIdentityConfig
    @Inject lateinit var securityFunctions: SecurityFunctions
    @Inject lateinit var usernameRequestDao: UsernameRequestDao
    @Inject lateinit var walletDataProvider: WalletData
    @Inject lateinit var identityCreationStatus: IdentityCreationStatusHolder
    @Inject lateinit var sdkShieldedUsernameCreation: SdkShieldedUsernameCreation
    @Inject lateinit var transparentUsernameCreation: SdkTransparentUsernameCreation
    @Inject lateinit var sdkL1InviteCreation: SdkL1InviteCreation
    @Inject lateinit var shieldedInviteOverageTopUp: ShieldedInviteOverageTopUp
    @Inject lateinit var dashSdkService: DashSdkService
    @Inject lateinit var dashPayConfig: DashPayConfig
    @Inject lateinit var secretWriteFence: de.schildbach.wallet.service.platform.sdk.WalletSecretWriteFence
    private lateinit var securityGuard: SecurityGuard

    /**
     * The on-chain identity id from an SDK-routed invite claim — SHIELDED
     * ([claimShieldedInvitation]) or L1 DIP-13 ([claimL1Invitation]). Used by
     * [registerUsername] to register the DPNS name through the SDK: an
     * SDK-created identity's keys live in the SDK keystore, not the dashj
     * identity keychain, so the legacy dashj signer returns 0. Null for the
     * legacy dashj invite claim (pre-cutover), where the dashj signer is correct.
     */
    private var sdkClaimedInviteIdentityId: String? = null

    /**
     * True once this service instance is running purely as an SDK-creation
     * foreground hold ([ACTION_HOLD_FOREGROUND_FOR_SDK_CREATE]). Gates the
     * [onStartCommand] restart contract to START_NOT_STICKY so a killed
     * process is never redelivered a null intent into the dashj
     * [handleCreateIdentityAction] state machine (which fails post-cutover).
     */
    private var sdkHoldMode = false
    
    private val walletWipeListener: suspend () -> Unit = {
        log.info("Wallet wipe detected, stopping CreateIdentityService")
        stopSelf()
    }

    private val wakeLock by lazy {
        val lockName = "$packageName create identity"
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, lockName)
    }

    private val createIdentityNotification by lazy {
        CreateIdentityNotification(this, blockchainIdentityDataDao)
    }

    private val serviceJob = Job()
    private var serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)

    lateinit var blockchainIdentity: BlockchainIdentity
    lateinit var blockchainIdentityData: BlockchainIdentityData

    @Inject
    lateinit var analytics: AnalyticsService

    private var workInProgress = false

    private val createIdentityExceptionHandler = CoroutineExceptionHandler { _, exception ->
        log.error(exception.message, exception)
        analytics.logError(exception, "Failed to create Identity")
        analytics.logEvent(AnalyticsConstants.UsersContacts.CREATE_USERNAME_ERROR, mapOf())
        // Terminal failure: keep the hint only when the error is one of
        // the KNOWN transient network shapes (its copy still explains
        // what the retry will wait on); anything unknown clears it —
        // the tile's error state covers the rest.
        identityCreationStatus.setHint(identityRetryStatusHint(exception))

        GlobalScope.launch {
            var isInvite = false
            var errorMessage = exception.message
            if (this@CreateIdentityService::blockchainIdentityData.isInitialized) {
                log.error("[${blockchainIdentityData.creationState}(error)]", exception)
                identityRepository.updateIdentityCreationState(blockchainIdentityData, blockchainIdentityData.creationState, exception)
                errorMessage = blockchainIdentityData.creationStateErrorMessage
                if (isRetryableMissingContender(errorMessage)) {
                    // best effort: without it the next miss only counts as a first miss again
                    try {
                        blockchainIdentityDataDao.set(
                            BlockchainIdentityConfig.MISSING_CONTENDER_NAME,
                            missingContenderKey(blockchainIdentityData.userId, blockchainIdentityData.username)
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.warn("could not record the first missing-contender error", e)
                    }
                }
                if (this@CreateIdentityService::blockchainIdentity.isInitialized) {
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
                }
                isInvite = blockchainIdentityData.usingInvite
            }
            val terminal = isTerminalIdentityCreationError(errorMessage)
            createIdentityNotification.displayErrorAndStopService(isInvite, terminal)
        }
        workInProgress = false
    }

    override fun onCreate() {
        super.onCreate()
        try {
            securityGuard = SecurityGuard.getInstance()
        } catch (e: Exception) {
            log.error("unable to instantiate SecurityGuard", e)
            stopSelf()
            return
        }
        
        // Add wallet wipe listener to stop service when wallet is wiped
        walletDataProvider.attachOnWalletWipedListener(walletWipeListener)
        // stopSelf() alone neither cancels nor waits for the invite claims
        // running on serviceScope, which persist identity keys into the SDK
        // store: register the scope's job so Reset Wallet cancels AND joins
        // it before it verifies/erases that store (cancelled at once if a
        // wipe is already running).
        secretWriteFence.track(serviceJob)
        
        createIdentityNotification.startServiceForeground()
        wakeLock.acquire(TimeUnit.MINUTES.toMillis(10))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent == null) {
            // the service has been restarted by the system
            val blockchainIdentityData = runBlocking {
                identityRepository.loadBlockchainIdentityBaseData()
            }
            when (restartResumeAction(blockchainIdentityData)) {
                RestartResumeAction.INVITE -> handleCreateIdentityFromInvitationAction(null, null, null)
                RestartResumeAction.IDENTITY -> handleCreateIdentityAction(null, null)
                RestartResumeAction.NONE -> {
                    // Nothing to resume (no record, finished, restoring, or an
                    // invite claim already at VOTING/DONE_AND_DISMISS). onCreate()
                    // has already gone foreground and taken a wake lock, and no
                    // handler will run to release them, so stop now rather than
                    // idle with a "processing" notification.
                    log.info(
                        "restarted by the system with nothing to resume " +
                            "(${blockchainIdentityData.creationState}); stopping"
                    )
                    stopSelf()
                }
            }
        } else if (!workInProgress) {

            when (intent.action) {
                ACTION_CREATE_IDENTITY,
                ACTION_RETRY_WITH_NEW_USERNAME -> {
                    val username = intent.getStringExtra(EXTRA_USERNAME)
                    val usernameSecondary = intent.getStringExtra(EXTRA_USERNAME_SECONDARY)
                    val retryWithNewUserName = intent.action == ACTION_RETRY_WITH_NEW_USERNAME
                    handleCreateIdentityAction(username, usernameSecondary, retryWithNewUserName)
                }
                ACTION_CREATE_IDENTITY_FROM_INVITATION,
                ACTION_RETRY_INVITE_WITH_NEW_USERNAME -> {
                    val username = intent.getStringExtra(EXTRA_USERNAME)
                    val usernameSecondary = intent.getStringExtra(EXTRA_USERNAME_SECONDARY)
                    val invitation = intent.getParcelableExtra<InvitationLinkData>(EXTRA_INVITE)
                    // Without this flag a retry-with-new-username hit the
                    // "existing record, different username" arm of
                    // createIdentityFromInvitation and failed with a bare
                    // IllegalStateException ("IllegalStateException: null").
                    val retryWithNewUserName = intent.action == ACTION_RETRY_INVITE_WITH_NEW_USERNAME

                    handleCreateIdentityFromInvitationAction(username, usernameSecondary, invitation, retryWithNewUserName)
                }
                ACTION_RETRY_AFTER_INTERRUPTION -> {
                    val startForegroundPromised = intent.getBooleanExtra(EXTRA_START_FOREGROUND_PROMISED, false)
                    if (startForegroundPromised) {
                        createIdentityNotification.startServiceForeground()
                    }
                    handleCreateIdentityAction(null, null)
                }
                ACTION_RETRY_INVITE_AFTER_INTERRUPTION -> {
                    val startForegroundPromised = intent.getBooleanExtra(EXTRA_START_FOREGROUND_PROMISED, false)
                    if (startForegroundPromised) {
                        createIdentityNotification.startServiceForeground()
                    }
                    handleCreateIdentityFromInvitationAction(null, null, null)
                }
                ACTION_HOLD_FOREGROUND_FOR_SDK_CREATE -> {
                    val username = intent.getStringExtra(EXTRA_USERNAME)
                    val usernameSecondary = intent.getStringExtra(EXTRA_USERNAME_SECONDARY)
                    val shielded = intent.getBooleanExtra(EXTRA_SHIELDED, false)
                    handleSdkForegroundHold(username, usernameSecondary, shielded)
                }
            }
        } else {
            log.info("work in progress, ignoring ${intent.action}")
        }

        // The SDK-creation hold must NOT be sticky: the funding runs on the
        // app-scoped executor, so a null-intent restart would only re-enter the
        // dashj handleCreateIdentityAction(null, null) state machine (line
        // above) — which fails on a committed cutover (dashj engine held).
        // START_NOT_STICKY guarantees no such redelivery for this action; the
        // executor's own resume gate handles re-entry after a process restart.
        return if (sdkHoldMode) Service.START_NOT_STICKY else Service.START_STICKY
    }

    private fun handleCreateIdentityAction(username: String?, usernameSecondary: String?, retryWithNewUserName: Boolean = false) {
        workInProgress = true
        identityCreationStatus.clear() // fresh run — drop any stale hint
        serviceScope.launch(createIdentityExceptionHandler) {
            createIdentity(username, usernameSecondary, retryWithNewUserName)
            workInProgress = false
            stopSelf()
        }
    }

    private suspend fun createIdentity(username: String?, usernameSecondary: String?, retryWithNewUserName: Boolean) {
        log.info("username registration starting($username, $retryWithNewUserName)")
        if (retryWithNewUserName) blockchainIdentityDataDao.remove(BlockchainIdentityConfig.MISSING_CONTENDER_NAME)
        org.bitcoinj.core.Context.propagate(walletApplication.wallet!!.context)
        val timerEntireProcess = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_USERNAME_CREATE)
        val timerStep1 = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_USERNAME_CREATE_STEP_1)

        val blockchainIdentityDataTmp = identityRepository.loadBlockchainIdentityData()
        val blockchainIdentityDataBase = identityRepository.loadBlockchainIdentityBaseData() // for other info
        when {
            (blockchainIdentityDataTmp != null && !retryWithNewUserName) -> {
                blockchainIdentityData = blockchainIdentityDataTmp
                if (username != null && blockchainIdentityData.username != username && !retryWithNewUserName) {
                    throw IllegalStateException()
                }

            }
            (username != null) -> {
                blockchainIdentityData = BlockchainIdentityData(
                    IdentityCreationState.NONE,
                    null,
                    username,
                    usernameSecondary,
                    null,
                    false,
                    verificationLink = blockchainIdentityDataBase?.verificationLink
                )
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
            }
            else -> {
                throw IllegalStateException()
            }
        }

        var isRetry = false
        checkState(!blockchainIdentityData.usingInvite, "use createIdentityFromInvite instead")
        if (blockchainIdentityData.creationState != IdentityCreationState.NONE || blockchainIdentityData.creationStateErrorMessage != null) {
            log.info("resuming identity creation process [${blockchainIdentityData.creationState}(${blockchainIdentityData.creationStateErrorMessage})]")

            // handle case of "InvalidIdentityAssetLockProofSignatureError", where we need to start over from scratch
            val isInvalidLockProof = try {
                val errorMetadata =
                    ConcensusErrorMetadata(blockchainIdentityData.getErrorMetadata()!!)
                val exception = ConcensusException.create(errorMetadata)
                exception is InvalidInstantAssetLockProofSignatureException
            } catch (e: IllegalArgumentException) {
                false
            } catch (e: Exception) {
                false
            }
            if (blockchainIdentityData.creationState == IdentityCreationState.IDENTITY_REGISTERING &&
                    isInvalidLockProof) {
                blockchainIdentityData.creationState = IdentityCreationState.NONE
                blockchainIdentityData.creditFundingTxId = null
                isRetry = true
            } else if (blockchainIdentityData.creationState >= IdentityCreationState.IDENTITY_REGISTERED) {
                isRetry = true
            }

            if (blockchainIdentityData.creationState == IdentityCreationState.USERNAME_REGISTERING) {
                val errorMessage = blockchainIdentityData.creationStateErrorMessage ?: ""
                if (errorMessage.contains("preorderDocument was not found with a salted domain hash") ||
                    errorMessage.contains("cannot find preorder document, though it should be somewhere") ||
                    // dash-sdk doesn't give us the above
                    errorMessage.contains("state transition broadcast error: Unknown error")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (errorMessage.contains("missing domain document for")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (retryWithNewUserName) {
                    // lets rewind the state to allow for a new username registration or request
                    // it may have failed later in the process
                    if (blockchainIdentityData.creationState > IdentityCreationState.USERNAME_REGISTERING) {
                        blockchainIdentityData.creationState = IdentityCreationState.USERNAME_REGISTERING
                    }
                }
            }

            if (blockchainIdentityData.creationState == IdentityCreationState.USERNAME_SECONDARY_REGISTERING) {
                val errorMessage = blockchainIdentityData.creationStateErrorMessage ?: ""
                if (errorMessage.contains("preorderDocument was not found with a salted domain hash") ||
                    errorMessage.contains("cannot find preorder document, though it should be somewhere") ||
                    // dash-sdk doesn't give us the above
                    errorMessage.contains("state transition broadcast error: Unknown error")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_SECONDARY_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (errorMessage.contains("missing domain document for")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_SECONDARY_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (retryWithNewUserName) {
                    // lets rewind the state to allow for a new username registration or request
                    // it may have failed later in the process
                    if (blockchainIdentityData.creationState > IdentityCreationState.USERNAME_SECONDARY_REGISTERING) {
                        blockchainIdentityData.creationState = IdentityCreationState.USERNAME_SECONDARY_REGISTERING
                    }
                }
            }
        }

        identityRepository.resetIdentityCreationStateError(blockchainIdentityData)

        val wallet = walletApplication.wallet!!

        val encryptionKey = platformRepo.getWalletEncryptionKey() ?: throw IllegalStateException("cannot obtain wallet encryption key")

        if (blockchainIdentityData.creationState <= IdentityCreationState.UPGRADING_WALLET) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.UPGRADING_WALLET)
            val seed = wallet.keyChainSeed ?: throw IllegalStateException("cannot obtain wallet seed")
            platformRepo.addWalletAuthenticationKeys(seed, encryptionKey)
        }

        val authenticationGroupExtension = wallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension
        val blockchainIdentity = identityRepository.initBlockchainIdentity(blockchainIdentityData, wallet)
        // look for the credit funding tx in case there was an error in the next step previously
        for (tx in authenticationGroupExtension.assetLockTransactions) {
            tx as AssetLockTransaction
            if (authenticationGroupExtension.identityFundingKeyChain.findKeyFromPubHash(tx.assetLockPublicKeyId.bytes) != null) {
                blockchainIdentity.initializeAssetLockTransaction(tx)
            }
        }
        var assetLockTransaction: AssetLockTransaction? = null
        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_CREATING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CREATING)
            //
            // Step 2: Create and send the credit funding transaction
            //
            // check to see if the funding transaction exists
            if (blockchainIdentity.assetLockTransaction == null) {
                if (blockchainIdentity.identity == null) {
                    topUpRepository.createAssetLockTransaction(
                        blockchainIdentity,
                        blockchainIdentityData.username!!,
                        encryptionKey
                    )
                    assetLockTransaction = blockchainIdentity.assetLockTransaction
                    walletApplication.broadcastTransaction(assetLockTransaction)
                }
            } else {
                // don't use platformRepo.getIdentityBalance() because platformRepo.blockchainIdentity is not initialized
                val balanceInfo = blockchainIdentityData.identity?.let { platformRepo.getIdentityBalance(it.id) }
                val contestable = Names.isUsernameContestable(blockchainIdentityData.username!!)
                // The protocol version is only consulted for a CONTESTED name, and strictly
                // (ContestedUsernameFees.resolved) only once a top-up is actually about to be
                // built: a non-contested resume has a fixed fee, and a resume whose identity
                // balance already covers the requirement constructs nothing — neither may be
                // aborted by an unavailable protocol read. The affordability check itself uses
                // the conservative (legacy on unknown) read, so it can only over-estimate the
                // requirement, never fund more than the live fee.
                val balanceRequirement = if (contestable) {
                    ContestedUsernameFees.current(dashSdkService).contested
                } else {
                    Constants.DASH_PAY_FEE
                }

                if (balanceInfo != null && balanceInfo.balance < balanceRequirement.value * 1000) {
                    // Inside the candidate branch the strictly resolved pair decides BOTH
                    // whether a top-up is still needed and how much: the conservative read
                    // above may have entered this branch on the legacy requirement while the
                    // live one is already covered (null→14, or a 13→14 activation between
                    // the reads) — constructing a top-up then moves wallet funds for nothing.
                    val topupValue = if (contestable) {
                        contestedTopUpFor(
                            balanceInfo.balance,
                            ContestedUsernameFees.resolved(dashSdkService)
                        )
                    } else {
                        Constants.DASH_PAY_FEE
                    }
                    if (topupValue != null) {
                        assetLockTransaction = topUpRepository.createTopupTransaction(
                            blockchainIdentity,
                            topupValue,
                            encryptionKey
                        )
                    }
                }
            }
        }

        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_SENDING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_SENDING)
            val timerIsLock = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_USERNAME_CREATE_ISLOCK)
            // check to see if the funding transaction has been sent previously
            org.bitcoinj.core.Context.propagate(wallet.context)
            if (assetLockTransaction != null) {
                val confidence = assetLockTransaction.getConfidence(wallet.context)
                val sent = confidence?.let {
                    it.isSent || it.isIX || it.numBroadcastPeers() > 0 || it.confidenceType == TransactionConfidence.ConfidenceType.BUILDING
                } ?: false

                if (!sent) {
                    // Transaction not sent yet, send it
                    log.info("Sending credit funding transaction: ${assetLockTransaction.txId}")
                    topUpRepository.sendTransaction(assetLockTransaction)
                } else {
                    // Transaction was sent, wait for confirmation (waitForTransaction handles already-confirmed transactions)
                    log.info("Credit funding transaction sent, waiting for confirmation: ${assetLockTransaction.txId}")
                    topUpRepository.waitForTransaction(confidence)
                }
            }
            timerIsLock.logTiming()
        }

        //TODO: check to see if the funding transaction has been been confirmed
        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_CONFIRMED) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CONFIRMED)
            // If the tx is in a block, seen by a peer, InstantSend lock, then it is considered confirmed
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        // did we fail in the previous attempt - lost the vote
        val retryAfterLostUsernameRequest = blockchainIdentityData.creationState == IdentityCreationState.VOTING &&
                blockchainIdentityData.usernameRequested == UsernameRequestStatus.LOST_VOTE ||
                blockchainIdentityData.usernameRequested == UsernameRequestStatus.LOCKED
        if (retryAfterLostUsernameRequest) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CONFIRMED)
        }

        timerStep1.logTiming()
        val timerStep2 = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_USERNAME_CREATE_STEP_2)

        if (blockchainIdentityData.creationState <= IdentityCreationState.IDENTITY_REGISTERING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.IDENTITY_REGISTERING)
            //
            // Step 3: Register the identity
            //
            val existingIdentity = identityRepository.getIdentityFromPublicKeyId()
            if (existingIdentity != null) {
                val firstIdentityKey = platformRepo.getBlockchainIdentityKey(0, encryptionKey)!!
                platformRepo.recoverIdentityAsync(blockchainIdentity, firstIdentityKey.pubKeyHash)
                if (assetLockTransaction != null) {
                    topUpRepository.topUpIdentity(assetLockTransaction, encryptionKey, blockchainIdentity)
                }
            } else {
                platformRepo.registerIdentity(blockchainIdentity, encryptionKey)
            }
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }
        timerStep2.logTiming()

        finishRegistration(blockchainIdentity, encryptionKey, usernameSecondary)
        timerEntireProcess.logTiming()
    }

    private fun handleCreateIdentityFromInvitationAction(
        username: String?,
        usernameSecondary: String?,
        invite: InvitationLinkData?,
        retryWithNewUserName: Boolean = false
    ) {
        workInProgress = true
        identityCreationStatus.clear() // fresh run — drop any stale hint
        serviceScope.launch(createIdentityExceptionHandler) {
            createIdentityFromInvitation(username, usernameSecondary, invite, retryWithNewUserName)
            workInProgress = false
            stopSelf()
        }
    }

    /**
     * Foreground hold for an app-scoped SDK (transparent) username creation.
     * This does NO funding — the single-flight spend lives on
     * [SdkTransparentUsernameCreation], the single source of truth. Here we
     * only:
     *  1. keep the process foreground (the notification + wakelock acquired in
     *     [onCreate]) so a screen lock cannot get the app reaped mid-proof, and
     *  2. project the executor's [ShieldedUsernameSubmitState] onto the
     *     home-screen identity tile through the same `creationState` seam the
     *     dashj path uses ([IdentityRepository.updateIdentityCreationState]).
     *
     * Self-stops on EVERY terminal executor outcome (success, not-sent,
     * unconfirmed, or an observer failure via the finally). Combined with
     * START_NOT_STICKY (see [onStartCommand]) the hold never leaks a service or
     * wakelock and never re-enters the dashj state machine.
     */
    private fun handleSdkForegroundHold(username: String?, usernameSecondary: String?, shielded: Boolean = false) {
        sdkHoldMode = true
        serviceScope.launch {
            try {
                seedSdkCreationInProgress(username, usernameSecondary)
                // The executor flipped submitState to Proving synchronously in
                // submit() before this service was started, so the first
                // observed value is Proving. Wait for the terminal outcome. The
                // (seenProving && Idle) arm is a defensive catch for the case
                // where a screen-scoped ViewModel already acknowledged the
                // terminal (resetting to Idle) before we observed it. The
                // [shielded] flag selects which executor's state we project —
                // the shielded-pool creation vs the transparent-UTXO one — so
                // the shielded path drives the same home tile the transparent
                // path does.
                var seenProving = false
                val submitStateFlow = if (shielded) {
                    sdkShieldedUsernameCreation.submitState
                } else {
                    transparentUsernameCreation.submitState
                }
                val terminal = submitStateFlow
                    .onEach { if (it == ShieldedUsernameSubmitState.Proving) seenProving = true }
                    .first { state ->
                        state is ShieldedUsernameSubmitState.Created ||
                            state is ShieldedUsernameSubmitState.NotSent ||
                            state == ShieldedUsernameSubmitState.MayHaveGoneThrough ||
                            (seenProving && state == ShieldedUsernameSubmitState.Idle)
                    }
                when (terminal) {
                    is ShieldedUsernameSubmitState.Created ->
                        // Identity is on chain; the executor already enqueued
                        // the RestoreIdentityOperation, whose worker advances
                        // the tile through its states to DONE. Leave the seed.
                        log.info("SDK username creation broadcast — restore worker will advance the identity tile")
                    is ShieldedUsernameSubmitState.NotSent -> {
                        // Retry-safe: retract the progress tile so the user
                        // can re-request. The ViewModel's own dialog surfaced
                        // the error when the request screen was open. Usually
                        // nothing was spent; for the "funds possibly
                        // committed" reasons the L1 asset lock may be on chain,
                        // but the next submit's resume gate resumes it (no
                        // second payment), so it is handled identically.
                        if (SdkTransparentUsernameCreation.isFundsPossiblyCommittedReason(terminal.reason)) {
                            log.warn(
                                "SDK username creation not sent ({}) — the asset lock may be committed; the next " +
                                    "submit resumes it. Retracting the progress tile",
                                terminal.reason
                            )
                        } else {
                            log.info("SDK username creation not sent ({}) — retracting the progress tile", terminal.reason)
                        }
                        clearSdkCreationIfUntouched()
                    }
                    ShieldedUsernameSubmitState.MayHaveGoneThrough -> {
                        // Unconfirmed outcome (sticky in the executor; never
                        // auto-retried). Retract the stuck progress card;
                        // platform-sync recovery repopulates the tile if the
                        // identity actually landed on chain.
                        log.warn("SDK username creation outcome unconfirmed — retracting the progress tile; sync recovery reconciles")
                        clearSdkCreationIfUntouched()
                    }
                    else -> {
                        // Idle after Proving — the terminal was surfaced and
                        // acknowledged elsewhere; retract only our own untouched
                        // seed (never stomp a racing advance).
                        clearSdkCreationIfUntouched()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("SDK foreground-hold observer failed", e)
            } finally {
                stopSdkHold()
            }
        }
    }

    /**
     * Seed the home identity tile with an in-progress card for the requested
     * name while the app-scoped SDK proof + funding runs. Mirrors the dashj
     * fresh-create seed (BlockchainIdentityData with the username +
     * CREDIT_FUNDING_TX_CREATING) so [HistoryHeaderAdapter] renders it
     * identically. No funds logic — the executor owns the spend.
     */
    private suspend fun seedSdkCreationInProgress(username: String?, usernameSecondary: String?) {
        val name = username?.trim()
        if (name.isNullOrEmpty()) {
            log.warn("SDK foreground-hold started without a username; not seeding the identity tile")
            return
        }
        val base = identityRepository.loadBlockchainIdentityBaseData()
        blockchainIdentityData = BlockchainIdentityData(
            IdentityCreationState.NONE,
            null,
            name,
            usernameSecondary?.trim()?.takeIf { it.isNotEmpty() },
            null,
            false,
            verificationLink = base.verificationLink
        )
        identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
        identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CREATING)
    }

    /**
     * Retract the in-progress seed [seedSdkCreationInProgress] wrote — but only
     * if nothing has advanced it. If the restore worker (on a Broadcast) has
     * already moved the state, an identity id was recorded, or an error was
     * stamped, leave it. Setting the state back to NONE hides the tile
     * ([helloCardEligible]) without wiping the requested-username pref.
     */
    private suspend fun clearSdkCreationIfUntouched() {
        val data = identityRepository.loadBlockchainIdentityData() ?: return
        if (data.creationState == IdentityCreationState.CREDIT_FUNDING_TX_CREATING &&
            data.userId == null &&
            data.creationStateErrorMessage == null
        ) {
            identityRepository.updateIdentityCreationState(data, IdentityCreationState.NONE)
        }
    }

    /** Release the foreground hold. onDestroy releases the wakelock + job. */
    private fun stopSdkHold() {
        stopForeground(true)
        stopSelf()
    }

    private suspend fun isShieldedEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_SHIELDED; treating as off", e)
        false
    }

    /**
     * Claim a SHIELDED (L2) invitation: create the identity directly from the
     * invite's one-time Orchard key (Type-20). The new identity is funded
     * with as much of the invite's note value as the allowed
     * exit-denomination set permits, regardless of which username tier the
     * claimer picked (`inviteClaimDenominationLadder`): the claim starts at
     * the largest allowed denomination the link's `amt`
     * ([InvitationLinkData.shieldedFundingCredits]) covers — for a legacy
     * 0.3 contested note that is 0.25, since 0.3 is retired from the v13 set
     * — and steps DOWN the ladder (0.25 → 0.1 → 0.03, never below the
     * username-derived floor) only on the fail-closed "no covering note"
     * refusal, so a claim never spends more than the note actually holds.
     * Links without a believable `amt` start from the largest denomination
     * any invite note could cover (0.25). Any PROVABLE remainder the exit
     * clamp left in the claimer's own pool (`inviteClaimOverageCredits` —
     * e.g. a legacy 0.3 note exits 0.25, leaving 0.05) is then moved onto
     * the new identity by [ShieldedInviteOverageTopUp] below (see
     * [SdkShieldedUsernameCreation.createIdentityFromInvitation]).
     *
     * On success the identity is on chain and the caller's existing recovery +
     * DPNS + contact-request tail runs. A double-claim (the note's nullifier
     * is already spent) maps to the same "Invite has already been used" state
     * the L1 outpoint-collision path throws; any other failure is surfaced as
     * a claim error.
     */
    private suspend fun claimShieldedInvitation(invite: InvitationLinkData, username: String) {
        when (val result = sdkShieldedUsernameCreation.createIdentityFromInvitation(
            oneTimeSkHex = invite.oneTimeKey,
            fundingHeight = invite.fundingHeight,
            label = username,
            fundingCredits = invite.shieldedFundingCredits
        )) {
            is SdkWriteResult.Broadcast -> {
                // Remember the on-chain identity id so registerUsername can
                // register the DPNS name through the SDK (its keys are in the
                // SDK keystore, not the dashj identity keychain).
                sdkClaimedInviteIdentityId = result.value
                log.info("shielded invite claimed — identity {} is on chain", result.value)
                // OVERAGE → identity: when the claim recorded a pending
                // overage (a legacy 0.3 note exited at 0.25; the 0.05 change
                // landed in the claimer's own pool), start the background
                // completion now. Non-blocking: the username registration
                // proceeds regardless, and the worker retries on its own
                // (MainActivity re-enqueues at launch while a record exists).
                try {
                    if (shieldedInviteOverageTopUp.hasPending()) {
                        ShieldedInviteOverageWorker.enqueue(walletApplication)
                    }
                } catch (e: Exception) {
                    log.warn("failed to enqueue the invite overage top-up; the launch re-enqueue will catch it", e)
                }
            }
            // The terminal already-claimed outcome is recognised from the TYPED
            // SDK error (ShieldedInviteAlreadyClaimed, native code 37) as well
            // as the app-owned reason, so every one of rs-platform-wallet's
            // already-claimed raise sites lands on the "Invite has already been
            // used" surface — including the ones whose reason text carries a
            // plain result-wait error rather than a nullifier quote, which the
            // old reason-only match let through as a generic claim failure.
            is SdkWriteResult.NotBroadcast ->
                if (SdkShieldedUsernameCreation.isInviteAlreadyUsedOutcome(result)) {
                    log.warn("shielded invite has already been used")
                    throw IllegalStateException(INVITE_ALREADY_USED_MESSAGE)
                } else {
                    throw IllegalStateException("shielded invite claim failed: ${result.reason}", result.cause)
                }
            is SdkWriteResult.Ambiguous ->
                if (SdkShieldedUsernameCreation.isInviteAlreadyUsedOutcome(result)) {
                    log.warn("shielded invite has already been used")
                    throw IllegalStateException(INVITE_ALREADY_USED_MESSAGE)
                } else {
                    throw IllegalStateException("shielded invite claim outcome unconfirmed", result.cause)
                }
        }
    }

    /**
     * Whether a STANDARD (L1) invitation claim should be routed through the
     * Kotlin SDK DIP-13 [SdkL1InviteCreation.claimL1Invite] path instead of the
     * dashj asset-lock claim ([TopUpRepository.obtainAssetLockTransaction] +
     * [PlatformRepo.registerIdentity]) — the L1-invite flag is on AND the
     * cutover is committed. A false result keeps the dashj claim, byte-identical
     * to before. Mirrors [isShieldedEnabled] for the shielded claim branch.
     */
    /** The invite was claimed by the SDK: its names register through the SDK (see registerUsername). */
    private suspend fun isSdkClaimedInvite(): Boolean = blockchainIdentityData.invite?.let {
        (it.isShielded && isShieldedEnabled()) || (!it.isShielded && isL1InviteSdkRoutable())
    } == true

    private suspend fun isL1InviteSdkRoutable(): Boolean = try {
        sdkL1InviteCreation.isEnabledAndCommitted()
    } catch (e: Exception) {
        log.warn("failed to read the L1-invite SDK routing state; treating as off", e)
        false
    }

    /**
     * Claim a STANDARD (L1) invitation through the Kotlin SDK DIP-13 path:
     * register the invitee's new identity funded by the invite's imported
     * asset-lock voucher (the bearer `dashpay://invite?…` link), replacing the
     * dashj asset-lock funding + legacy registerIdentity. On success the
     * identity is on chain and the caller's existing recovery + DPNS + contact
     * tail runs. A double-claim (the voucher is already spent) surfaces the same
     * "Invite has already been used" state the L1 outpoint-collision path
     * throws; any other failure is surfaced as a claim error. Mirrors
     * [claimShieldedInvitation].
     */
    private suspend fun claimL1Invitation(invite: InvitationLinkData, username: String) {
        when (val result = sdkL1InviteCreation.claimL1Invite(
            uri = invite.sdkClaimUri,
            label = username
        )) {
            is SdkWriteResult.Broadcast -> {
                // Same as the shielded claim: the L1 DIP-13 identity's keys are
                // in the SDK keystore, so registerUsername must route DPNS to the SDK.
                sdkClaimedInviteIdentityId = result.value
                log.info("L1 invite claimed — identity {} is on chain", result.value)
            }
            is SdkWriteResult.NotBroadcast ->
                throw IllegalStateException("L1 invite claim failed: ${result.reason}", result.cause)
            is SdkWriteResult.Ambiguous ->
                // Carry the cause's message: this string is what gets stored
                // as creationStateErrorMessage, and without it the reason
                // (stale IS lock and no ChainLock yet, a Platform rejection,
                // a DAPI failure) survived only in the logged stack trace.
                throw IllegalStateException(
                    "L1 invite claim outcome unconfirmed" + (result.cause.message?.let { ": $it" } ?: ""),
                    result.cause
                )
        }
    }

    private suspend fun createIdentityFromInvitation(username: String?, usernameSecondary: String?, invite: InvitationLinkData?, retryWithNewUserName: Boolean = false) {
        log.info("username registration starting from invitation")
        if (retryWithNewUserName) blockchainIdentityDataDao.remove(BlockchainIdentityConfig.MISSING_CONTENDER_NAME)
        val timerInviteProcess = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_INVITATION_CLAIM)

        val blockchainIdentityDataTmp = identityRepository.loadBlockchainIdentityData()

        when {
            (blockchainIdentityDataTmp != null && !retryWithNewUserName) -> {
                blockchainIdentityData = blockchainIdentityDataTmp
                if (username != null && blockchainIdentityData.username != username) {
                    throw IllegalStateException(
                        "invite claim already in progress for a different username"
                    )
                }
            }
            // Retry-with-new-username before the invite was claimed (no
            // identity yet): keep the record — it holds the invite link the
            // claim needs, which the retry intent does not carry — and only
            // swap in the newly requested names.
            (blockchainIdentityDataTmp != null && retryWithNewUserName && blockchainIdentityDataTmp.userId == null) -> {
                blockchainIdentityData = blockchainIdentityDataTmp
                if (username != null) {
                    log.info(
                        "unclaimed-invite retry: requested primary '{}' -> '{}'",
                        blockchainIdentityData.username,
                        username
                    )
                    blockchainIdentityData.username = username
                    blockchainIdentityData.usernameSecondary = usernameSecondary
                }
            }
            // Retry-with-new-username on a CLAIMED invite (identity already on
            // chain): NEVER reset the record — the old reset path rebuilt a
            // NONE record without the invite link and would try to re-claim a
            // consumed invitation (and re-derive keys at the wrong identity
            // index). Keep the claimed record and repair only the requested
            // names: the primary is the user's re-entry (this is also the
            // recovery path for a record whose primary was clobbered by the
            // pre-11.10.52 wrapper-adoption bug); the secondary is only ever
            // FILLED, never overwritten — its registration is already behind
            // the per-type completion guard when it landed on chain.
            (blockchainIdentityDataTmp != null && retryWithNewUserName && blockchainIdentityDataTmp.userId != null) -> {
                blockchainIdentityData = blockchainIdentityDataTmp
                if (username != null && username != blockchainIdentityData.username) {
                    log.info(
                        "claimed-invite retry: repairing requested primary '{}' -> '{}'",
                        blockchainIdentityData.username,
                        username
                    )
                }
                repairClaimedInviteRecordNames(blockchainIdentityData, username, usernameSecondary)
            }
            (username != null) -> {
                blockchainIdentityData = BlockchainIdentityData(IdentityCreationState.NONE,
                        null, username, usernameSecondary, null, false,
                        usingInvite = true, invite = invite)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
            }
            else -> {
                throw IllegalStateException()
            }
        }
        blockchainIdentityData.usingInvite = true
        identityRepository.updateBlockchainIdentityData(blockchainIdentityData)

        var isRetry = false
        if (blockchainIdentityData.creationState != IdentityCreationState.NONE || blockchainIdentityData.creationStateErrorMessage != null) {
            // if this happens, then the invite cannot be used
            log.info("resuming identity creation process from invitiation [${blockchainIdentityData.creationState}(${blockchainIdentityData.creationStateErrorMessage})]")

            // handle case of "InvalidIdentityAssetLockProofSignatureError", where we need to start over from scratch
            val isInvalidLockProof = try {
                val errorMetadata =
                    ConcensusErrorMetadata(blockchainIdentityData.getErrorMetadata()!!)
                val exception = ConcensusException.create(errorMetadata)
                exception is InvalidInstantAssetLockProofSignatureException
            } catch (e: IllegalArgumentException) {
                false
            } catch (e: Exception) {
                false
            }
            if (blockchainIdentityData.creationState == IdentityCreationState.IDENTITY_REGISTERING &&
                    isInvalidLockProof) {
                blockchainIdentityData.creationState = IdentityCreationState.NONE
                blockchainIdentityData.creditFundingTxId = null
                isRetry = true
            }

            if (blockchainIdentityData.creationState == IdentityCreationState.USERNAME_REGISTERING) {
                val errorMessage = blockchainIdentityData.creationStateErrorMessage ?: ""
                if (errorMessage.contains("preorderDocument was not found with a salted domain hash") ||
                    errorMessage.contains("cannot find preorder document, though it should be somewhere") ||
                    // dash-sdk doesn't give us the above
                    errorMessage.contains("state transition broadcast error: Unknown error")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (errorMessage.contains("missing domain document for")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (retryWithNewUserName) {
                    // lets rewind the state to allow for a new username registration or request
                    // it may have failed later in the process
                    if (blockchainIdentityData.creationState > IdentityCreationState.USERNAME_REGISTERING) {
                        blockchainIdentityData.creationState = IdentityCreationState.USERNAME_REGISTERING
                    }
                }
            }

            if (blockchainIdentityData.creationState == IdentityCreationState.USERNAME_SECONDARY_REGISTERING) {
                val errorMessage = blockchainIdentityData.creationStateErrorMessage ?: ""
                if (errorMessage.contains("preorderDocument was not found with a salted domain hash") ||
                    errorMessage.contains("cannot find preorder document, though it should be somewhere") ||
                    // dash-sdk doesn't give us the above
                    errorMessage.contains("state transition broadcast error: Unknown error")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_SECONDARY_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (errorMessage.contains("missing domain document for")) {
                    blockchainIdentityData.creationState = IdentityCreationState.PREORDER_SECONDARY_REGISTERING
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                } else if (retryWithNewUserName) {
                    // lets rewind the state to allow for a new username registration or request
                    // it may have failed later in the process
                    if (blockchainIdentityData.creationState > IdentityCreationState.USERNAME_SECONDARY_REGISTERING) {
                        blockchainIdentityData.creationState = IdentityCreationState.USERNAME_SECONDARY_REGISTERING
                    }
                }
            }
        }

        identityRepository.resetIdentityCreationStateError(blockchainIdentityData)

        val wallet = walletApplication.wallet!!

        val encryptionKey = platformRepo.getWalletEncryptionKey()  ?: throw IllegalStateException("cannot obtain wallet encryption key")

        if (blockchainIdentityData.creationState <= IdentityCreationState.UPGRADING_WALLET) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.UPGRADING_WALLET)
            val seed = wallet.keyChainSeed ?: throw IllegalStateException("cannot obtain wallet seed")
            platformRepo.addWalletAuthenticationKeys(seed, encryptionKey)
        }

        val blockchainIdentity = identityRepository.initBlockchainIdentity(blockchainIdentityData, wallet)

        // SHIELDED (L2) invitation claim: when the link carries a one-time
        // Orchard key (and the flag is on) the identity is funded DIRECTLY
        // from that key's note (Type-20 create-from-one-time-key), not an L1
        // asset lock. The whole asset-lock funding + legacy registerIdentity
        // is replaced by the SDK create below; the unchanged L1 claim runs
        // untouched when this is null.
        val shieldedInvite = blockchainIdentityData.invite
            ?.takeIf { it.isShielded && isShieldedEnabled() }

        // STANDARD (L1) invitation claim through the SDK DIP-13 path: when the
        // link is an L1 invite (NOT shielded) and the flag+cutover route, the
        // invitee's identity is registered directly from the invite's imported
        // asset-lock voucher (claimInvitation), replacing the dashj asset-lock
        // funding + legacy registerIdentity. Null (flag off / pre-cutover /
        // shielded) leaves the unchanged dashj L1 claim untouched.
        val l1SdkInvite = blockchainIdentityData.invite
            ?.takeIf { !it.isShielded && isL1InviteSdkRoutable() }

        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_CREATING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CREATING)
            //
            // Step 2: Create and send the credit funding transaction
            //
            if (shieldedInvite != null) {
                claimShieldedInvitation(shieldedInvite, blockchainIdentityData.username!!)
            } else if (l1SdkInvite != null) {
                claimL1Invitation(l1SdkInvite, blockchainIdentityData.username!!)
            } else {
                topUpRepository.obtainAssetLockTransaction(blockchainIdentity, blockchainIdentityData.invite!!)
            }
        } else if (shieldedInvite == null && l1SdkInvite == null) {
            // if we are retrying, then we need to initialize the credit funding tx
            // (an SDK claim — shielded or L1 — has no L1 asset lock to re-obtain;
            // the voucher was already spent creating the identity on chain).
            topUpRepository.obtainAssetLockTransaction(blockchainIdentity, blockchainIdentityData.invite!!)
        }

        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_SENDING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_SENDING)
            // invite transactions have already been sent
        }

        if (blockchainIdentityData.creationState <= IdentityCreationState.CREDIT_FUNDING_TX_CONFIRMED) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.CREDIT_FUNDING_TX_CONFIRMED)
            // If the tx is in a block, seen by a peer, InstantSend lock, then it is considered confirmed
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        // This step will fail because register identity
        if (blockchainIdentityData.creationState <= IdentityCreationState.IDENTITY_REGISTERING) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.IDENTITY_REGISTERING)
            //
            // Step 3: Register the identity
            //
            try {
                val existingIdentity = identityRepository.getIdentityFromPublicKeyId()
                if (existingIdentity != null) {
                    val encryptionKey = platformRepo.getWalletEncryptionKey()
                    val firstIdentityKey = platformRepo.getBlockchainIdentityKey(0, encryptionKey)!!
                    platformRepo.recoverIdentityAsync(blockchainIdentity, firstIdentityKey.pubKeyHash)
                } else if (shieldedInvite != null || l1SdkInvite != null) {
                    // The SDK claim (shielded Type-20 note OR L1 DIP-13 voucher)
                    // already put the identity on chain — there is no asset lock
                    // to registerIdentity with. Recover it by its slot-0 public
                    // key (SDK/dashj DIP-9 index-0 key parity), exactly as the
                    // existing-identity branch does.
                    val firstIdentityKey = platformRepo.getBlockchainIdentityKey(0, encryptionKey)!!
                    platformRepo.recoverIdentityAsync(blockchainIdentity, firstIdentityKey.pubKeyHash)
                } else {
                    platformRepo.registerIdentity(blockchainIdentity, encryptionKey)
                }
            } catch (e: StatusRuntimeException) {
                //2021-03-26 10:08:08.411 28005-28085/hashengineering.darkcoin.wallet_test W/DapiClient: [DefaultDispatcher-worker-2] RPC failed with 54.187.224.80: Status{code=INVALID_ARGUMENT, description=State Transition is invalid, cause=null}: Metadata(server=nginx/1.19.7,date=Fri, 26 Mar 2021 17:08:09 GMT,content-type=application/grpc,content-length=0,errors=[{"name":"IdentityAssetLockTransactionOutPointAlreadyExistsError","message":"Asset lock transaction outPoint already exists","outPoint":{"type":"Buffer","data":[55,69,23,188,75,149,231,235,207,70,187,182,129,183,150,17,229,10,161,32,78,107,54,101,131,27,181,254,197,4,167,134,1,0,0,0]}}])
                // did this fail because the invitation was already used?
                if (e.status.code == Status.INVALID_ARGUMENT.code) {
                    val exception = GrpcExceptionInfo(e).exception

                    if (exception is IdentityAssetLockTransactionOutPointAlreadyExistsException) {
                        log.warn("Invite has already been used")

                        // activate link or activity with the link (to show that the invite was used)
                        // and then, wipe all blockchain identity data and status (NONE)
                        //
                        throw IllegalStateException(INVITE_ALREADY_USED_MESSAGE, exception)
                    }

                    log.error(e.toString())
                    throw e
                }
                throw e
            }
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        // ORDERING DEPENDENCY — invite link cleared AFTER the overage record:
        // this is the FIRST point on any entry point (fresh, resumed,
        // recovered) where an invite-link copy is cleared, and it must stay
        // strictly after claimShieldedInvitation returned: the overage record
        // is persisted (awaited) INSIDE the claim call's success tail, and
        // the caller is suspended on that call, so the record provably lands
        // before this line can run. The record's own link copy
        // (BlockchainIdentityConfig.INVITE_LINK) is never cleared on
        // completion — it is the completed-claim reconcile's amt source.
        // Guarded by SdkShieldedUsernameCreationTest
        // .claim_overageRecordPersists_beforeAnyCallerSideLinkClear.
        topUpRepository.clearInvitation()

        finishRegistration(blockchainIdentity, encryptionKey, usernameSecondary)

        invite?.apply {
            val results = identityRepository.getUser(user)
            if (results.isNotEmpty()) {
                val inviterUserId = results[0].dashPayProfile.userId
                SendContactRequestOperation(walletApplication)
                        .create(inviterUserId)
                        .enqueue()
                configuration.apply {
                    inviter = inviterUserId
                    inviterContactRequestSentInfoShown = false
                }
            }
        }
        timerInviteProcess.logTiming()
        log.info("username registration with invite complete")
    }

    private suspend fun finishRegistration(blockchainIdentity: BlockchainIdentity, encryptionKey: KeyParameter, usernameSecondary: String?) {
        // This Step is obsolete, verification is handled by the previous block, lets leave it in for now
        if (blockchainIdentityData.creationState <= IdentityCreationState.IDENTITY_REGISTERED) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.IDENTITY_REGISTERED)
            //
            // Step 3: Verify that the identity was registered
            //
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }
        val timerStep3 = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_USERNAME_CREATE_STEP_3)

        // Capture BOTH requested names ONCE, before any registration pass:
        // registerUsername now receives its name EXPLICITLY per type instead
        // of re-reading the mutable record mid-flow. On the S22 (11.10.51)
        // the secondary pass's wrapper-adoption persist overwrote the
        // record's primary with the just-registered instant name, and the
        // primary stage then re-registered the secondary. The adoption is
        // also fixed at its source (see the routed branch), but the explicit
        // hand-off makes the name immune to any future record mutation.
        val requestedPrimary = blockchainIdentityData.username
        val requestedSecondary = usernameSecondary ?: blockchainIdentityData.usernameSecondary
        if (requestedSecondary != null) {
            blockchainIdentity.primaryUsername = requestedPrimary
            blockchainIdentity.secondaryUsername = requestedSecondary
            registerUsername(blockchainIdentity, encryptionKey, UsernameType.Secondary, requestedSecondary)
        }
        registerUsername(
            blockchainIdentity,
            encryptionKey,
            UsernameType.Primary,
            requestedPrimary ?: error("no primary username on the identity record")
        )

        addInviteUserAlert()

        // check for contested username
        if (Names.isUsernameContestable(blockchainIdentityData.username!!)) {
            // get the createdAt date to estimate 2 week voting period
            // check that this username is contested and up for a vote
            // save the verification link in a new document

            if (blockchainIdentityData.creationState <= IdentityCreationState.REQUESTED_NAME_CHECKING) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKING)


                val contenders = platformRepo.getVoteContenders(blockchainIdentityData.username!!)

                blockchainIdentity.currentVotingPeriodStarts = System.currentTimeMillis()
                blockchainIdentity.currentUsernameRequested = true

                if (contenders.isEmpty()) {
                    error("${blockchainIdentityData.username} not found because there are no contenders")
                }

                val documentWithVotes = contenders.map[blockchainIdentity.uniqueIdentifier] ?: run {
                    // the first miss is recorded with its error, by the exception handler
                    val retried = blockchainIdentityDataDao.get(BlockchainIdentityConfig.MISSING_CONTENDER_NAME) ==
                        missingContenderKey(blockchainIdentityData.userId, blockchainIdentityData.username)
                    error(
                        missingContenderMessage(
                            blockchainIdentityData.username!!,
                            blockchainIdentity.uniqueIdentifier.toString(),
                            retried
                        )
                    )
                }
                try {
                    blockchainIdentityDataDao.remove(BlockchainIdentityConfig.MISSING_CONTENDER_NAME)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("could not clear the missing-contender marker", e)
                }

                val document = DomainDocument(
                    platformRepo.platform.names.deserialize(documentWithVotes.serializedDocument!!)
                )

                usernameRequestDao.insert(
                    UsernameRequest(
                        UsernameRequest.getRequestId(blockchainIdentity.uniqueIdString, blockchainIdentityData.username!!),
                        blockchainIdentityData.username!!,
                        Names.normalizeString(blockchainIdentityData.username!!),
                        document.createdAt!!,
                        blockchainIdentity.uniqueIdString,
                        blockchainIdentityData.verificationLink,
                        documentWithVotes.votes,
                        contenders.lockVoteTally,
                        false
                    )
                )

                val usernameInfo = blockchainIdentity.usernameStatuses[blockchainIdentity.currentUsername!!]!!

                // determine when voting started by finding the minimum timestamp
                val earliestCreatedAt = contenders.map.values.minOf {
                    val document = platformRepo.platform.names.deserialize(documentWithVotes.serializedDocument!!)
                    document.createdAt ?: 0
                }

                usernameInfo.votingStartedAt = earliestCreatedAt
                usernameInfo.requestStatus = UsernameRequestStatus.VOTING

                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)

                // schedule work to check the status after voting has ended
                GetUsernameVotingResultOperation(walletApplication)
                    .create(
                        usernameInfo.username!!,
                        blockchainIdentity.uniqueIdentifier.toString(),
                        earliestCreatedAt
                    )
                    .enqueue()
            }


            if (blockchainIdentityData.creationState <= IdentityCreationState.REQUESTED_NAME_CHECKED) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_LINK_SAVING)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)

                // An SDK-claimed invite registered its name through the SDK, which recorded the
                // link's obligation: VerifyLinkReconciler is its one publisher.
                blockchainIdentityData.verificationLink?.takeIf { publishesVerifyLinkInline(isSdkClaimedInvite()) }?.let { verificationLink ->
                    if (verificationLink.matches(Regex("^https?:\\/\\/.+\$"))) {
                        IdentityVerify(platformRepo.platform.platform).createForDashDomain(
                            blockchainIdentityData.username!!,
                            verificationLink,
                            blockchainIdentity.identity!!,
                            WalletSignerCallback(walletApplication.wallet!!, encryptionKey)
                        )
                    }
                }
            }

            if (blockchainIdentityData.creationState <= IdentityCreationState.REQUESTED_NAME_LINK_SAVING) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_LINK_SAVED)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)

                // save the verification link
            }

            if (blockchainIdentityData.creationState <= IdentityCreationState.REQUESTED_NAME_LINK_SAVED) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKED)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
            }
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.VOTING)
        } else {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.DONE)
        }

        // Step 6: A profile will not be created, since the user has not yet specified
        //         a display name, public message (bio) or an avatarUrl
        //         However, a default empty profile will be saved to the local database.
        val emptyProfile = DashPayProfile(blockchainIdentity.uniqueIdString, blockchainIdentity.currentUsername!!)
        platformRepo.updateDashPayProfile(emptyProfile)
        analytics.logEvent(
            if (blockchainIdentityData.usingInvite) {
                AnalyticsConstants.UsersContacts.CREATE_USERNAME_INVITE_SUCCESS
            } else {
                AnalyticsConstants.UsersContacts.CREATE_USERNAME_SUCCESS
            }, mapOf()
        )
        identityRepository.init()
        platformSyncService.initSync()

        timerStep3.logTiming()
        identityCreationStatus.clear() // registration finished — no transient status left to explain
        // aaaand we're done :)
        log.info("username registration complete")
    }

    private suspend fun registerUsername(
        blockchainIdentity: BlockchainIdentity,
        encryptionKey: KeyParameter,
        usernameType: UsernameType,
        /**
         * The name to register, captured by [finishRegistration] BEFORE any
         * registration pass runs — never re-read from the mutable record
         * mid-flow. On the S22 (11.10.51) the record's primary was
         * overwritten during the secondary pass, and the primary stage then
         * re-registered the secondary name.
         */
        username: String
    ) {
        val states = usernameRegistrationStates(usernameType)
        val preorderRegistering = states.preorderRegistering
        val preorderRegistered = states.preorderRegistered
        val domainRegistering = states.domainRegistering
        val domainRegistered = states.domainRegistered

        if (!blockchainIdentity.getUsernames().contains(username)) {
            blockchainIdentity.addUsername(username)
        }

        when (usernameType) {
            UsernameType.Primary -> {
                blockchainIdentity.primaryUsername = username
                blockchainIdentity.currentUsername = username
            }
            UsernameType.Secondary-> blockchainIdentity.secondaryUsername = username
        }

        // SDK-claimed invite (shielded L2 or L1 DIP-13): the identity was created
        // by the SDK, so its keys live in the SDK keystore — the legacy dashj
        // preorderName/registerName below cannot sign it ("signer callback
        // returned 0"). Register the DPNS name through the SDK instead
        // (registerDpnsNameForExistingIdentity — no funding, no re-fund, and no
        // shielded-flag coupling), mirroring RestoreIdentityWorker's completion
        // step; then let the normal finishRegistration tail (contested check /
        // DONE / profile) run. EVERY username type routes here: the dual-name
        // invite flow registers the instant SECONDARY first, and the original
        // "invites are single-username, route only the primary" scoping sent
        // that branch into the legacy dashj signer, which died with "signer
        // callback returned 0" (observed live on the S22, 11.10.50, state
        // PREORDER_SECONDARY_REGISTERING). A NotBroadcast/Ambiguous leaves the
        // state at the type's registering state for a retryable tile /
        // RestoreIdentityWorker reconcile (never a re-fund).
        val sdkClaimedInvite = isSdkClaimedInvite()
        if (sdkClaimedInvite) {
            // Per-type completion guard, mirroring the legacy tail's `<=` gates:
            // finishRegistration calls this for BOTH names on every resume, and
            // the SDK primitive has no internal name pre-check — without this a
            // record resumed past this name's registration would re-register it
            // and transiently REGRESS the persisted state.
            if (!sdkInviteDpnsShouldRegister(blockchainIdentityData.creationState, usernameType)) {
                log.info(
                    "skipping SDK DPNS registration of '{}' — already registered (state {})",
                    username,
                    blockchainIdentityData.creationState
                )
                return
            }
            // Corrupted-dual repair gate: a record whose primary EQUALS its
            // instant secondary lost the real primary (the pre-11.10.52
            // wrapper-adoption clobber, observed live on the S22 — the record
            // held fhjf-2/fhjf-2 after the secondary pass). Registering it
            // would re-submit the already-owned instant name. Fail with the
            // distinctive retryable message the home/More retry surfaces match
            // (needsNewUsername), which routes the user to re-enter the
            // primary; the resume then repairs the record (see
            // createIdentityFromInvitation's claimed-record retry arm) and
            // completes without a reset.
            if (usernameType == UsernameType.Primary &&
                isDualPrimaryClobbered(username, blockchainIdentityData.usernameSecondary)
            ) {
                error(
                    "invite primary username was lost — an earlier build overwrote it with the " +
                        "instant username '$username'; request the primary username again"
                )
            }
            if (blockchainIdentityData.creationState <= preorderRegistering) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, preorderRegistering)
            }
            identityRepository.updateIdentityCreationState(blockchainIdentityData, domainRegistering)
            // The id must resolve from PERSISTED state on a resume:
            // sdkClaimedInviteIdentityId is an in-memory var set only when the
            // claim ran in THIS process — after an interruption it is null and
            // the record's persisted identityId (userId) is authoritative. The
            // wrapper's uniqueId is the last resort, read SAFELY: it is a
            // lateinit that rehydration can leave unset (observed live as
            // UninitializedPropertyAccessException on the S22 resume).
            val identityId = resolveSdkInviteIdentityId(
                inFlightClaimId = sdkClaimedInviteIdentityId,
                persistedIdentityId = blockchainIdentityData.userId,
                wrapperUniqueId = blockchainIdentity.uniqueIdStringOrNull()
            ) ?: error("invite username registration cannot resolve the claimed identity id (retryable)")
            log.info("registering DPNS name '{}' for SDK-claimed invite identity {} via the SDK", username, identityId)
            when (val result = transparentUsernameCreation.registerDpnsNameForExistingIdentity(identityId, username)) {
                is SdkWriteResult.Broadcast -> {
                    log.info("SDK DPNS registration of '{}' confirmed: {}", username, result.value)
                    // NO recoverUsernames + NO wrapper-adoption persist here.
                    // Mid-creation, recoverUsernames ADOPTS whatever is already
                    // on chain as primaryUsername/currentUsername (after the
                    // instant name lands that is the instant name; a contested
                    // primary in voting has nothing to recover at all), and the
                    // two-arg updateBlockchainIdentityData then copied that
                    // adopted value into the record — overwriting the requested
                    // primary and making the primary stage re-register the
                    // secondary (S22, 11.10.51). The record's username fields
                    // ARE the requested names; only the per-type STATUS
                    // advances here, on the record and the wrapper's own
                    // UsernameInfo (a contested primary's status is owned by
                    // the voting tail, not stamped CONFIRMED).
                    advanceRecordForSdkDpnsBroadcast(
                        blockchainIdentityData,
                        usernameType,
                        contestable = Names.isUsernameContestable(username)
                    )
                    blockchainIdentity.usernameStatuses[username]?.let { info ->
                        if (!Names.isUsernameContestable(username)) {
                            info.usernameStatus = UsernameStatus.CONFIRMED
                        }
                    }
                    identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                    identityRepository.updateIdentityCreationState(blockchainIdentityData, domainRegistered)
                }
                // MO-973: same cause-dropping as RestoreIdentityWorker — `error(...)`
                // throws without a cause, so the engine's message never reached the
                // log. The invite path is rarer, so it would have been even harder to
                // diagnose from a single report.
                is SdkWriteResult.NotBroadcast ->
                    throw IllegalStateException(
                        "invite username registration did not complete (retryable): ${result.reason}",
                        result.cause
                    )
                is SdkWriteResult.Ambiguous ->
                    throw IllegalStateException(
                        "invite username registration outcome unconfirmed (retryable): ${result.cause?.message}",
                        result.cause
                    )
            }
            return
        }

        if (blockchainIdentityData.creationState <= preorderRegistering) {
            val salt = blockchainIdentity.saltForUsername(username, false)
            when (usernameType) {
                UsernameType.Primary -> blockchainIdentityData.preorderSalt = salt
                UsernameType.Secondary -> blockchainIdentityData.preorderSaltSecondary = salt
            }
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
            identityRepository.updateIdentityCreationState(blockchainIdentityData, preorderRegistering)
            //
            // Step 4: Preorder the username

            platformRepo.preorderName(blockchainIdentity, encryptionKey, username)
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        // This Step is obsolete, verification is handled by the previous block, lets leave it in for now
        if (blockchainIdentityData.creationState <= preorderRegistered) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, preorderRegistered)
            //
            // Step 4: Verify that the username was preordered
            //
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        if (blockchainIdentityData.creationState <= domainRegistering) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, domainRegistering)
            //
            // Step 5: Register the username
            //
            platformRepo.registerName(blockchainIdentity, encryptionKey, username)
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
        }

        // This Step is obsolete, verification is handled by the previous block, lets leave it in for now
        if (blockchainIdentityData.creationState <= domainRegistered) {
            identityRepository.updateIdentityCreationState(blockchainIdentityData, domainRegistered)
            //
            // Step 5: Verify that the username was registered
            //
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
            when (usernameType) {
                UsernameType.Primary -> analytics.logEvent(AnalyticsConstants.UsersContacts.CREATE_USERNAME, mapOf())
                UsernameType.Secondary -> analytics.logEvent(AnalyticsConstants.UsersContacts.CREATE_USERNAME_INSTANT, mapOf())
            }
        }
    }

    private suspend fun addInviteUserAlert() {
        // this alert will be shown or not based on the current balance and will be
        // managed by NotificationsLiveData
        val userAlert = UserAlert(INVITATION_NOTIFICATION_TEXT, INVITATION_NOTIFICATION_ICON)
        userAlertDao.insert(userAlert)
    }

    /**
     * restores an identity using information from the wallet and platform
     */
    @Deprecated("Use RestoreIdentityWorker instead")
    private suspend fun restoreIdentity(identity: ByteArray) {
        log.info("Restoring identity and username")
        try {
            platformSyncService.updateSyncStatus(PreBlockStage.StartRecovery)

            // use an "empty" state for each
            blockchainIdentityData = BlockchainIdentityData(IdentityCreationState.NONE, null, null, null, null, true)

            val authExtension =
                walletApplication.wallet!!.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension
            //authExtension.setWallet(walletApplication.wallet!!) // why is the wallet not set?  we didn't deserialize it probably!
            val cftxs = authExtension.assetLockTransactions

            val creditFundingTransaction: AssetLockTransaction? =
                cftxs.find { it.identityId.bytes!!.contentEquals(identity) }

            val existingBlockchainIdentityData = blockchainIdentityDataDao.load()
            if (existingBlockchainIdentityData != null && !(existingBlockchainIdentityData.restoring /*&& existingCreationStateErrorMessage != null*/)) {
                log.info("Attempting restore of existing identity and username; save credit funding txid")
                val blockchainIdentity = identityRepository.blockchainIdentity!!
                blockchainIdentity.assetLockTransaction = creditFundingTransaction
                existingBlockchainIdentityData.creditFundingTxId = creditFundingTransaction!!.txId
                identityRepository.updateBlockchainIdentityData(existingBlockchainIdentityData)
                return
            }

            val loadingFromAssetLockTransaction = creditFundingTransaction != null
            val existingIdentity: Identity?

            if (!loadingFromAssetLockTransaction) {
                existingIdentity = identityRepository.getIdentityFromPublicKeyId()
                if (existingIdentity == null) {
                    throw IllegalArgumentException("identity $identity does not match a credit funding transaction or it doesn't exist on the network")
                }
            }

            val wallet = walletApplication.wallet!!
            val encryptionKey = platformRepo.getWalletEncryptionKey()
                ?: throw IllegalStateException("cannot obtain wallet encryption key")
            val seed = wallet.keyChainSeed ?: throw IllegalStateException("cannot obtain wallet seed")

            // create the Blockchain Identity object
            val blockchainIdentity = BlockchainIdentity(platformRepo.platform.platform, 0, wallet, authExtension)
            // this process should have been done already, otherwise the credit funding transaction
            // will not have the credit burn keys associated with it
            platformRepo.addWalletAuthenticationKeys(seed, encryptionKey)
            platformSyncService.updateSyncStatus(PreBlockStage.InitWallet)

            //
            // Step 2: The credit funding registration exists, no need to create it
            //

            //
            // Step 3: Find the identity
            //
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.IDENTITY_REGISTERING)
            if (loadingFromAssetLockTransaction) {
                platformRepo.recoverIdentityAsync(blockchainIdentity, creditFundingTransaction!!)
            } else {
                val firstIdentityKey = platformRepo.getBlockchainIdentityKey(0, encryptionKey)!!
                platformRepo.recoverIdentityAsync(
                    blockchainIdentity,
                    firstIdentityKey.pubKeyHash
                )
            }
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.IDENTITY_REGISTERED)
            platformSyncService.updateSyncStatus(PreBlockStage.GetIdentity)


            //
            // Step 4: We don't need to find the preorder documents
            //

            //
            // Step 5: Find the username
            //
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.USERNAME_REGISTERING)
            platformRepo.recoverUsernames(blockchainIdentity)
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
            identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.USERNAME_REGISTERED)
            platformSyncService.updateSyncStatus(PreBlockStage.GetName)

            if (blockchainIdentity.currentUsername == null) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKING)

                // This walk exists to answer ONE question: is THIS identity a
                // contender for a contested name, and with what status? The
                // inner body is gated on `blockchainIdentity.uniqueIdentifier
                // == identifier`, so a name this identity never requested
                // cannot produce any effect — its per-name `getVoteContenders`
                // network round trip is pure cost.
                //
                // Unnarrowed, that cost is unbounded: mainnet DAPI nodes serving
                // EXPIRED TLS CERTS make the Kotlin-SDK vote-state query burn
                // ~1.8 min before the ~0.5 s legacy-Platform fallback answers,
                // and there are ~728 contested names — the same multi-hour stall
                // that stranded the 11.10.84 mainnet restore (fixed in
                // RestoreIdentityWorker by f97baaa99). Apply the identical
                // narrowing here.
                //
                // SOURCE OF THE CANDIDATE NAME DIFFERS FROM THE RESTORE PATH:
                // this block is gated on `currentUsername == null`, so nothing
                // was recovered on chain and the recovered-name fields are all
                // empty. The name this identity could be a contender for is the
                // one it REQUESTED — the persisted creation record
                // (BlockchainIdentityConfig.USERNAME / USERNAME_SECONDARY, and
                // the same fields on the restoring row already loaded above).
                val ownCandidateNames = ownRequestedContestedCandidates(
                    blockchainIdentity,
                    existingBlockchainIdentityData
                )
                val targetedScan = ownCandidateNames.isNotEmpty()
                val scanWatch = Stopwatch.createStarted()

                // Same arithmetic as the restore path: the contested index
                // holds only CONTESTABLE names, so a targeted scan whose own
                // candidate names are all non-contestable cannot match
                // anything the fetch could return. See
                // [RestoreIdentityWorker]'s contestedNameListsCanMatch.
                val listsCanMatch = contestedNameListsCanMatch(targetedScan, ownCandidateNames)

                // check if the network has this name in the queue for voting
                val contestedNames = if (listsCanMatch) {
                    platformRepo.platform.names.getAllContestedNames()
                } else {
                    emptyList()
                }

                val contestedNamesToCheck = if (targetedScan) {
                    // `maybeDualUsernames`/`instantUsername` are the restore
                    // path's historic substring heuristic, which requires a
                    // RECOVERED non-contestable name. Under this `currentUsername
                    // == null` gate there is none, so the term is inert and is
                    // passed as its identity value rather than faked.
                    contestedNames.filter {
                        isOwnContestedCandidate(
                            name = it,
                            candidates = ownCandidateNames,
                            maybeDualUsernames = false,
                            instantUsername = null
                        )
                    }
                } else {
                    contestedNames
                }
                log.info(
                    "contested-name check (creation): {} scan — own candidate name(s)={}, " +
                        "listFetch={}; querying contenders for {} of {} contested name(s): {}",
                    if (targetedScan) "TARGETED" else "BROAD (no requested name known)",
                    ownCandidateNames,
                    if (listsCanMatch) "needed" else "SKIPPED (no candidate name is contestable)",
                    contestedNamesToCheck.size,
                    contestedNames.size,
                    if (targetedScan) contestedNamesToCheck.toString() else "(broad scan)"
                )

                for (name in contestedNamesToCheck) {
                    if (!targetedScan &&
                        scanWatch.elapsed(TimeUnit.MILLISECONDS) > RestoreIdentityWorker.BROAD_SCAN_BUDGET_MS
                    ) {
                        log.warn(
                            "contested-name check (creation): BROAD scan exceeded its {} ms budget after {} — " +
                                "stopping at '{}'; treating as no contested name so creation can finish",
                            RestoreIdentityWorker.BROAD_SCAN_BUDGET_MS, scanWatch, name
                        )
                        break
                    }
                    val voteContenders = platformRepo.getVoteContenders(name)
                    val winner = voteContenders.winner
                    voteContenders.map.forEach { (identifier, documentWithVotes) ->
                        if (blockchainIdentity.uniqueIdentifier == identifier) {
                            blockchainIdentity.currentUsername = name
                            // load the serialized doc to get voting period and status...
                            val usernameRequestStatus = if (winner.isEmpty) {
                                UsernameRequestStatus.VOTING
                            } else {
                                val winnerInfo = winner.get().first
                                when {
                                    winnerInfo.isLocked -> UsernameRequestStatus.LOCKED
                                    winnerInfo.isWinner(blockchainIdentity.uniqueIdentifier) -> UsernameRequestStatus.APPROVED
                                    else -> UsernameRequestStatus.LOST_VOTE
                                }
                            }

                            blockchainIdentity.usernameStatuses.apply {
                                clear()
                                val usernameInfo = UsernameInfo(
                                    null,
                                    UsernameStatus.CONFIRMED,
                                    blockchainIdentity.currentUsername!!,
                                    usernameRequestStatus,
                                    0
                                )
                                put(blockchainIdentity.currentUsername!!, usernameInfo)
                            }
                            var votingStartedAt = -1L
                            var label = name
                            if (winner.isEmpty) {
                                val contestedDocument = DomainDocument(
                                    platformRepo.platform.names.deserialize(documentWithVotes.serializedDocument!!)
                                )
                                blockchainIdentity.currentUsername = contestedDocument.label
                                votingStartedAt = contestedDocument.createdAt!!
                                label = contestedDocument.label
                            }
                            val verifyDocument = IdentityVerify(platformRepo.platform.platform).get(
                                blockchainIdentity.uniqueIdentifier,
                                name
                            )

                            usernameRequestDao.insert(
                                UsernameRequest(
                                    UsernameRequest.getRequestId(
                                        blockchainIdentity.uniqueIdString,
                                        blockchainIdentity.currentUsername!!
                                    ),
                                    label,
                                    name,
                                    votingStartedAt,
                                    blockchainIdentity.uniqueIdString,
                                    verifyDocument?.url, // get it from the document
                                    documentWithVotes.votes,
                                    voteContenders.lockVoteTally,
                                    false
                                )
                            )
                            // what if usernameInfo would have been null, we should create it.

                            var usernameInfo = blockchainIdentity.usernameStatuses[blockchainIdentity.currentUsername!!]
                            if (usernameInfo == null) {
                                usernameInfo = UsernameInfo(
                                    null,
                                    UsernameStatus.CONFIRMED,
                                    blockchainIdentity.currentUsername!!,
                                    UsernameRequestStatus.VOTING
                                )
                                blockchainIdentity.usernameStatuses[blockchainIdentity.currentUsername!!] = usernameInfo
                            }

                            // determine when voting started by finding the minimum timestamp
                            val earliestCreatedAt = voteContenders.map.values.minOf {
                                val document = documentWithVotes.serializedDocument?.let { platformRepo.platform.names.deserialize(it) }
                                document?.createdAt ?: 0
                            }

                            usernameInfo.votingStartedAt = earliestCreatedAt
                            usernameInfo.requestStatus = usernameRequestStatus

                            // schedule work to check the status after voting has ended
                            GetUsernameVotingResultOperation(walletApplication)
                                .create(
                                    usernameInfo.username!!,
                                    blockchainIdentity.uniqueIdentifier.toString(),
                                    earliestCreatedAt
                                )
                                .enqueue()
                        }
                    }
                    // The match body is the ONLY writer of currentUsername in
                    // this loop, so a non-null value here means "this identity
                    // is a contender for `name`" — the answer the walk exists
                    // to find. Bound the otherwise-unbounded BROAD scan with it.
                    // The TARGETED scan is deliberately NOT short-circuited: it
                    // enumerates every candidate exactly as before, so a
                    // multi-candidate identity resolves the same way it does
                    // today (last match wins).
                    if (!targetedScan && blockchainIdentity.currentUsername != null) {
                        log.info("contested-name check (creation): BROAD scan matched '{}' after {}", name, scanWatch)
                        break
                    }
                }
                log.info(
                    "contested-name check (creation) complete in {} (found={})",
                    scanWatch, blockchainIdentity.currentUsername != null
                )

                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKED)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
                
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKING)
                
                // recover the verification link

                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.REQUESTED_NAME_CHECKED)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)

                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.VOTING)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData, blockchainIdentity)
            }

            // At this point, let's see what has been recovered.  It is possible that only the identity was recovered.
            // In this case, we should require that the user enters in a new username.
            if (blockchainIdentity.identity != null && blockchainIdentity.currentUsername == null) {
                blockchainIdentityData.creationState = IdentityCreationState.USERNAME_REGISTERING
                blockchainIdentityData.restoring = false
                error("missing domain document for ${blockchainIdentity.uniqueIdStringOrNull()}")
            }

            //
            // Step 6: Find the profile
            //
            identityRepository.recoverDashPayProfile(blockchainIdentity)
            // blockchainIdentity hasn't changed
            platformSyncService.updateSyncStatus(PreBlockStage.GetProfile)

            addInviteUserAlert()

            // We are finished recovering
            blockchainIdentityData.finishRestoration()
            if (blockchainIdentityData.creationState != IdentityCreationState.VOTING) {
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.DONE)
                identityRepository.updateBlockchainIdentityData(blockchainIdentityData)
                // Complete the entire process
                identityRepository.updateIdentityCreationState(blockchainIdentityData, IdentityCreationState.DONE_AND_DISMISS)
            }
            identityRepository.updateBlockchainIdentityData(blockchainIdentityData)

            platformSyncService.updateSyncStatus(PreBlockStage.RecoveryComplete)
            identityRepository.init()
            platformSyncService.initSync()
        } catch (e: Exception) {
            platformSyncService.triggerPreBlockDownloadComplete()
            throw e
        }
    }

    /**
     * Every contested name this identity could be a CONTENDER for on the
     * CREATION path — the narrowing input for the `getAllContestedNames()`
     * walk, mirroring
     * [de.schildbach.wallet.service.platform.work.RestoreIdentityWorker]'s
     * `ownContestedCandidates` but reading the creation path's own sources.
     *
     * A contender document is created by the identity that REQUESTED the name,
     * and this walk runs under `currentUsername == null` — nothing was
     * recovered on chain — so the requested name is the whole answer. It is
     * read from the persisted creation record: the restoring row already
     * loaded in this flow, falling back to the
     * [BlockchainIdentityConfig.USERNAME] / [BlockchainIdentityConfig.USERNAME_SECONDARY]
     * prefs (same store, read directly in case the row failed to load). The
     * recovered fields are folded in anyway so the set stays correct if this
     * walk is ever reached with a partially recovered identity.
     *
     * EMPTY means "this wallet knows of no name it ever requested", the only
     * case where the caller falls back to the broad (time-budgeted) scan.
     */
    private suspend fun ownRequestedContestedCandidates(
        blockchainIdentity: BlockchainIdentity,
        existingBlockchainIdentityData: BlockchainIdentityData?
    ): Set<String> {
        val requestedPrimary = existingBlockchainIdentityData?.username
            ?: readRequestedLabel(BlockchainIdentityConfig.USERNAME)
        val requestedSecondary = existingBlockchainIdentityData?.usernameSecondary
            ?: readRequestedLabel(BlockchainIdentityConfig.USERNAME_SECONDARY)
        return requestedContestedCandidates(
            recoveredCurrentUsername = blockchainIdentity.currentUsername,
            recoveredPrimaryUsername = blockchainIdentity.primaryUsername,
            recoveredSecondaryUsername = blockchainIdentity.secondaryUsername,
            recoveredUsernameStatusKeys = blockchainIdentity.usernameStatuses.keys,
            requestedPrimary = requestedPrimary,
            requestedSecondary = requestedSecondary
        )
    }

    /** Never fatal: an unreadable pref degrades the scan to broad, not to a crash. */
    private suspend fun readRequestedLabel(key: androidx.datastore.preferences.core.Preferences.Key<String>): String? = try {
        blockchainIdentityDataDao.get(key)
    } catch (e: Exception) {
        log.warn("contested-name check (creation): could not read {}; continuing without it", key.name, e)
        null
    }

    override fun onDestroy() {
        super.onDestroy()
        log.info(".onDestroy()")
        serviceJob.cancel()

        // Detach wallet wipe listener to prevent memory leaks
        walletDataProvider.detachOnWalletWipedListener(walletWipeListener)

        if (wakeLock.isHeld) {
            log.debug("wakelock still held, releasing")
            wakeLock.release()
        }
    }
}

/**
 * Pure half of [CreateIdentityService.ownRequestedContestedCandidates] — see its
 * KDoc for why the candidate set is exactly this.
 *
 * Delegates the normalization/blank-filtering to
 * [de.schildbach.wallet.service.platform.work.contestedNameCandidates] (the
 * restore path's helper) so both paths fold names with the same real
 * `Names.normalizeString`; the second call exists only because the creation
 * path has TWO requested labels (primary + the dual-username secondary) where
 * the restore path has one.
 */
internal fun requestedContestedCandidates(
    recoveredCurrentUsername: String?,
    recoveredPrimaryUsername: String?,
    recoveredSecondaryUsername: String?,
    recoveredUsernameStatusKeys: Collection<String>,
    requestedPrimary: String?,
    requestedSecondary: String?
): Set<String> = contestedNameCandidates(
    currentUsername = recoveredCurrentUsername,
    primaryUsername = recoveredPrimaryUsername,
    secondaryUsername = recoveredSecondaryUsername,
    usernameStatusKeys = recoveredUsernameStatusKeys,
    requestedLabel = requestedPrimary
) + contestedNameCandidates(
    currentUsername = null,
    primaryUsername = null,
    secondaryUsername = null,
    usernameStatusKeys = emptySet(),
    requestedLabel = requestedSecondary
)

internal enum class RestartResumeAction { NONE, IDENTITY, INVITE }

/**
 * What a START_STICKY null-intent restart of [CreateIdentityService] should
 * resume for the stored identity record. An invite claim must resume on the
 * invite path: createIdentity() refuses invite records (checkState "use
 * createIdentityFromInvite instead"), so a system restart mid-claim used to
 * stamp that error on the home tile ("Error Upgrading"). Only a claim that has
 * not reached VOTING is resumed. [RestartResumeAction.NONE] means the service
 * has no work and must stop itself.
 */
internal fun restartResumeAction(identity: BlockchainIdentityBaseData?): RestartResumeAction =
    when {
        identity == null ||
            identity.creationState == IdentityCreationState.DONE ||
            identity.restoring -> RestartResumeAction.NONE
        !identity.usingInvite -> RestartResumeAction.IDENTITY
        identity.creationState < IdentityCreationState.VOTING -> RestartResumeAction.INVITE
        else -> RestartResumeAction.NONE
    }
